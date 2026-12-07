package org.impulsegraph.compiler.spi;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.compiler.cypher.CypherCompiler;
import org.impulsegraph.compiler.datalog.ImpLogCompiler;
import org.impulsegraph.compiler.impk.ImpKCompiler;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;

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
			case IMPSCHEME -> fromScmResult(ImpScmCompiler.compile(source, snapshot));
			case IMP_CYPHER -> fromScmResult(CypherCompiler.compileToBytecode(source, snapshot, paramTypes));
			case IMPK -> fromScmResult(ImpKCompiler.compileToBytecode(source, snapshot, paramTypes));
			case IMPLOG -> fromScmResult(ImpLogCompiler.compileToBytecode(source, snapshot, paramTypes));
		};
	}

	private static CompiledPlanSpec fromScmResult(ImpScmCompiler.CompileResult cr) {
		boolean scalar = isSlot0ScalarCollect(cr.codeWords());
		return new CompiledPlanSpec(cr.impbBytes(), cr.paramNameToId(), cr.outputSchema(), cr.primaryDomainId(), -1,
				scalar, false);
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
