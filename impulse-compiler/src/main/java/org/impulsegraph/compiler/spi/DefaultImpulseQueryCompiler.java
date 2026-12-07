package org.impulsegraph.compiler.spi;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.cypher.CypherCompiler;
import org.impulsegraph.compiler.datalog.ImpLogCompiler;
import org.impulsegraph.compiler.disasm.ImpAsmDisassembler;
import org.impulsegraph.compiler.impk.ImpKCompiler;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Default {@link ImpulseQueryCompiler} SPI provider registered by
 * {@code impulse-compiler}. Dispatches explicitly by {@link QueryLanguage}
 * (zero string heuristics) and routes 100% of queries through the unified v0.11
 * SSA {@link ImpScmCompiler}, returning a uniform {@link CompiledPlanSpec}.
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
			case IMPSCHEME -> fromScmResult(ImpScmCompiler.compile(source, snapshot, paramTypes));
			case IMP_CYPHER -> fromScmResult(CypherCompiler.compileToBytecode(source, snapshot, paramTypes));
			case IMPK -> fromScmResult(ImpKCompiler.compileToBytecode(source, snapshot, paramTypes));
			case IMPLOG -> fromScmResult(ImpLogCompiler.compileToBytecode(source, snapshot, paramTypes));
		};
	}

	@Override
	public String disassemble(byte[] impbBytes) {
		return ImpAsmDisassembler.disassemble(impbBytes);
	}

	@Override
	public String lowerCelExpr(String celExpr, String mode, String cursorOrDom) {
		Objects.requireNonNull(celExpr, "celExpr must not be null");
		Objects.requireNonNull(mode, "mode must not be null");
		CelAstNode ast = normalizeParamsToDollar(ExprLowerer.parseExpr(celExpr));
		return switch (mode) {
			case "node" -> {
				String cursor = ExprLowerer.validateIdentifier(
						cursorOrDom != null && !cursorOrDom.isBlank() ? cursorOrDom : "u", "cursor");
				yield ExprLowerer.toImpScheme(ast,
						ident -> "(attr " + cursor + " \"" + ExprLowerer.escapeString(ident) + "\")", (obj, member) -> {
							if ("node".equals(obj) || "this".equals(obj) || cursor.equals(obj)) {
								return "(attr " + cursor + " \"" + ExprLowerer.escapeString(member) + "\")";
							}
							throw new IllegalArgumentException("Unsupported CEL receiver '" + obj
									+ "' in node mode (expected '" + cursor + "' or 'node')");
						});
			}
			case "node-col" -> {
				if (cursorOrDom == null || cursorOrDom.isBlank()) {
					throw new IllegalArgumentException("node-col mode requires a non-blank domain name");
				}
				String escapedDom = ExprLowerer.escapeString(cursorOrDom);
				yield ExprLowerer.toImpScheme(ast,
						ident -> "(load-node-attr \"" + escapedDom + "\" \"" + ExprLowerer.escapeString(ident) + "\")",
						(obj, member) -> {
							if ("node".equals(obj) || "this".equals(obj) || cursorOrDom.equals(obj)) {
								return "(load-node-attr \"" + escapedDom + "\" \"" + ExprLowerer.escapeString(member)
										+ "\")";
							}
							throw new IllegalArgumentException("Unsupported CEL receiver '" + obj
									+ "' in node-col mode (expected 'node' or '" + cursorOrDom + "')");
						});
			}
			case "edge" ->
				ExprLowerer.toImpScheme(ast, ident -> "(edge-attr edge \"" + ExprLowerer.escapeString(ident) + "\")",
						(obj, member) -> switch (obj) {
							case "edge", "e", "r" -> "(edge-attr edge \"" + ExprLowerer.escapeString(member) + "\")";
							case "src", "source", "u" -> "(attr src \"" + ExprLowerer.escapeString(member) + "\")";
							case "tgt", "target", "dst", "v" ->
								"(attr tgt \"" + ExprLowerer.escapeString(member) + "\")";
							default -> throw new IllegalArgumentException("Unsupported CEL receiver '" + obj
									+ "' in edge mode (expected 'edge', 'src', or 'tgt')");
						});
			default -> throw new IllegalArgumentException(
					"Unsupported CEL lowering mode '" + mode + "' (expected 'node', 'node-col', or 'edge')");
		};
	}

	private static CelAstNode normalizeParamsToDollar(CelAstNode node) {
		if (node == null) {
			return null;
		}
		if (node.kind() == CelAstNode.Kind.PARAMETER_REF) {
			String text = ExprLowerer.validateParamName(node.text());
			if (text.startsWith("@")) {
				return CelAstNode.makeParam("$" + text.substring(1));
			}
			return node;
		}
		List<CelAstNode> children = node.children();
		if (children.isEmpty()) {
			return node;
		}
		List<CelAstNode> updated = null;
		for (int i = 0; i < children.size(); i++) {
			CelAstNode c = children.get(i);
			CelAstNode nc = normalizeParamsToDollar(c);
			if (nc != c && updated == null) {
				updated = new ArrayList<>(children);
			}
			if (updated != null) {
				updated.set(i, nc);
			}
		}
		return updated != null ? node.withChildren(updated) : node;
	}

	private static CompiledPlanSpec fromScmResult(ImpScmCompiler.CompileResult cr) {
		boolean scalar = isSlot0ScalarCollect(cr.codeWords());
		return new CompiledPlanSpec(cr.impbBytes(), cr.paramNameToId(), cr.outputSchema(), cr.primaryDomainId(),
				cr.finalFReg(), scalar, false);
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
}
