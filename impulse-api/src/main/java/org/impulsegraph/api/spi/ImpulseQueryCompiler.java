package org.impulsegraph.api.spi;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.context.QueryLanguage;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Service Provider Interface (SPI) decoupling {@code impulse-vm}'s
 * {@code GraphContext} runtime from {@code impulse-compiler}'s frontend
 * compilers ({@code CypherCompiler}, {@code ImpKCompiler},
 * {@code ImpLogCompiler}, {@code ImpScmCompiler}).
 */
public interface ImpulseQueryCompiler {

	/**
	 * Uniform compiled v0.11 execution artifact returned by all frontends.
	 */
	record CompiledPlanSpec(byte[] impbBytes, Map<String, Integer> paramNameToId, List<OutputColumnMeta> outputSchema,
			int startDomainId, int finalFReg, boolean scalarResult, boolean allowLegacySeedSlot0) {

		public CompiledPlanSpec {
			Objects.requireNonNull(impbBytes, "impbBytes must not be null");
			paramNameToId = paramNameToId != null ? Map.copyOf(paramNameToId) : Map.of();
			outputSchema = outputSchema != null ? List.copyOf(outputSchema) : List.of();
		}
	}

	CompiledPlanSpec compile(QueryLanguage language, String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes);

	/**
	 * Disassembles compiled v0.11 {@code .impb} container bytes into human-readable
	 * ImpAsm ({@code .impas}) text.
	 */
	default String disassemble(byte[] impbBytes) {
		throw new UnsupportedOperationException("Disassembly is not supported by this ImpulseQueryCompiler");
	}

	/**
	 * Lowers a CEL predicate/expression into a canonical v0.11 ImpScheme expression
	 * string.
	 *
	 * @param celExpr
	 *            CEL expression text
	 * @param mode
	 *            lowering mode: {@code "node"} (node filter lambda variable
	 *            {@code cursorOrDom}), {@code "node-col"} (top-level domain
	 *            attribute column on domain {@code cursorOrDom}), or {@code "edge"}
	 *            (inside {@code edge-stream} lambda with cursors
	 *            {@code (src tgt edge)})
	 * @param cursorOrDom
	 *            lambda variable name (for {@code "node"}) or domain name (for
	 *            {@code "node-col"})
	 * @return ImpScheme v0.11 expression string
	 */
	default String lowerCelExpr(String celExpr, String mode, String cursorOrDom) {
		throw new UnsupportedOperationException(
				"CEL expression lowering is not supported by this ImpulseQueryCompiler");
	}
}
