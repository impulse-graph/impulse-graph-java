package org.impulsegraph.compiler.spi;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.compiler.ast.ImpScmNode;
import org.impulsegraph.compiler.ast.ScmCollect;
import org.impulsegraph.compiler.ast.ScmProgram;
import org.impulsegraph.compiler.cypher.CypherCompiler;
import org.impulsegraph.compiler.cypher.CypherParser;
import org.impulsegraph.compiler.datalog.ImpLogCompiler;
import org.impulsegraph.compiler.emitter.ImpOpsBytecodeEmitter;
import org.impulsegraph.compiler.impk.ImpKCompiler;
import org.impulsegraph.compiler.impk.ImpKOpType;
import org.impulsegraph.compiler.impk.ImpKStatement;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Default {@link ImpulseQueryCompiler} SPI provider registered by
 * {@code impulse-compiler}. Dispatches explicitly by {@link QueryLanguage}
 * (zero string heuristics) and returns a uniform v0.11 {@code .impb}
 * {@link CompiledPlanSpec}.
 */
public final class DefaultImpulseQueryCompiler implements ImpulseQueryCompiler {

	@Override
	public CompiledPlanSpec compile(QueryLanguage language, String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		Objects.requireNonNull(language, "language must not be null");
		Objects.requireNonNull(source, "source must not be null");
		Objects.requireNonNull(snapshot, "snapshot must not be null");
		Map<String, String> paramTypes = explicitParamTypes != null ? explicitParamTypes : Map.of();

		return switch (language) {
			case IMPSCHEME -> fromScmResult(ImpScmCompiler.compile(source, snapshot));
			case IMP_CYPHER -> compileCypher(source, snapshot, paramTypes);
			case IMPK -> compileImpK(source, snapshot, paramTypes);
			case IMPLOG -> compileImpLog(source, snapshot, paramTypes);
		};
	}

	private static CompiledPlanSpec compileCypher(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		CypherParser.CypherQuery parsed = CypherParser.parse(source);
		if (requiresAstEmitterForCypher(parsed)) {
			CypherCompiler.CompilationResult res = CypherCompiler.compile(parsed);
			return emitAst(res.ast(), snapshot);
		}
		return fromScmResult(CypherCompiler.compileToBytecode(source, snapshot, paramTypes));
	}

	private static boolean requiresAstEmitterForCypher(CypherParser.CypherQuery query) {
		List<CypherParser.PathStep> steps = query.path().steps();
		if (steps.size() > 1) {
			return true;
		}
		if (steps.size() == 1) {
			CypherParser.EdgePattern edge = steps.get(0).edge();
			if (edge.isUnbounded() || edge.minHops() != 1 || edge.maxHops() != 1 || edge.isUndirected()
					|| edge.relationNames().size() > 1) {
				return true;
			}
		}
		for (CypherParser.WherePredicate pred : query.wherePredicates()) {
			if (!pred.inValues().isEmpty() || "quorum".equalsIgnoreCase(pred.field()) || !pred.vectorArg().isEmpty()) {
				return true;
			}
		}
		if (query.orderBy() != null) {
			return true;
		}
		return false;
	}

	private static CompiledPlanSpec compileImpK(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		List<ImpKStatement> stmts = ImpKCompiler.parse(source);
		boolean allSsaOps = !stmts.isEmpty();
		for (ImpKStatement s : stmts) {
			if (!isSsaImpKOp(s.opType())) {
				allSsaOps = false;
				break;
			}
		}
		if (allSsaOps) {
			return fromScmResult(ImpKCompiler.compileToBytecode(source, snapshot, paramTypes));
		}
		ScmProgram prog = ImpKCompiler.lowerToProgram(stmts);
		return emitAst(prog, snapshot);
	}

	private static boolean isSsaImpKOp(ImpKOpType op) {
		return switch (op) {
			case LOAD_ATTR, REDUCE_SUM, REDUCE_MIN, REDUCE_MAX, MATRIX_VECTOR_MUL, VECTOR_ADD, VECTOR_SUB, VECTOR_MUL,
					VECTOR_DIV, VECTOR_SAFE_DIV, DECIMAL_EXPR, CAST, UNARY_MATH ->
				true;
			default -> false;
		};
	}

	private static CompiledPlanSpec compileImpLog(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		List<ImpLogCompiler.ParsedRule> rules = ImpLogCompiler.parseRules(source);
		boolean hasComparison = false;
		for (ImpLogCompiler.ParsedRule r : rules) {
			if (!r.comparisons().isEmpty()) {
				hasComparison = true;
				break;
			}
		}
		if (hasComparison) {
			return fromScmResult(ImpLogCompiler.compileToBytecode(source, snapshot, paramTypes));
		}
		ScmProgram prog = ImpLogCompiler.compile(source);
		return emitAst(prog, snapshot);
	}

	private static CompiledPlanSpec fromScmResult(ImpScmCompiler.CompileResult cr) {
		boolean scalar = isSlot0ScalarCollect(cr.codeWords());
		return new CompiledPlanSpec(cr.impbBytes(), cr.paramNameToId(), cr.outputSchema(), 0, -1, scalar, false);
	}

	private static boolean isSlot0ScalarCollect(long[] codeWords) {
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			if (op == org.impulsegraph.vm.ImpulseIsaTables.OP_COLLECT) {
				int sub = (int) ((w >>> 8) & 0xFL);
				int imm = (int) (w >>> 32);
				int slot = imm & 0xFFFF;
				if (slot == 0) {
					return sub == org.impulsegraph.vm.ImpulseIsaTables.SUBOP_COLLECT_SCALAR;
				}
			}
			if (((w >>> 12) & org.impulsegraph.vm.ImpulseIsaTables.FLAG_EXTENDED) != 0L) {
				i++;
			}
		}
		return false;
	}

	private static CompiledPlanSpec emitAst(ScmProgram ast, ImpulseGraphSnapshot snapshot) {
		ImpOpsBytecodeEmitter.CompiledProgram emitted = ImpOpsBytecodeEmitter.emit(ast, snapshot, 0);
		for (String relName : emitted.relationIdMap().keySet()) {
			if (relName != null && !relName.isEmpty() && snapshot.getRelationSnapshot(relName) == null) {
				throw new IllegalArgumentException("Required relation '" + relName + "' not found in snapshot");
			}
		}
		boolean scalar = false;
		if (!ast.steps().isEmpty()) {
			ImpScmNode last = ast.steps().get(ast.steps().size() - 1);
			if (last instanceof ScmCollect collect) {
				scalar = (collect.format() == ScmCollect.Format.COUNT || collect.format() == ScmCollect.Format.SCALAR);
			}
		}
		return new CompiledPlanSpec(emitted.impbBytes(), emitted.paramNameToId(), List.of(), emitted.startDomainId(),
				emitted.finalFReg(), scalar, true);
	}
}
