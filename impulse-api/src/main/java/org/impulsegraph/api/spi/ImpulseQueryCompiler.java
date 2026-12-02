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
}
