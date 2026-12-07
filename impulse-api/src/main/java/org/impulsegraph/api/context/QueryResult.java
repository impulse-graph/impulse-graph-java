package org.impulsegraph.api.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.statement.RowReader;

import java.util.List;

/**
 * Self-contained, materialized result of a {@link GraphContext} or
 * {@link GraphSession} query execution.
 *
 * <p>
 * Because outputs are copied out of the pooled {@code ImpulseWorkspace} before
 * {@code execute(...)} returns, {@code QueryResult} does not hold a workspace
 * permit or pin an epoch and never needs to be closed.
 */
public interface QueryResult {

	/**
	 * Epoch generation of the snapshot on which this query executed.
	 */
	long epochGeneration();

	/**
	 * Output column metadata (including {@code DECIMAL(P, S)} precision/scale when
	 * applicable).
	 */
	List<OutputColumnMeta> schema();

	/**
	 * Returns the result as an epoch-tagged {@link FrontierHandle}.
	 */
	FrontierHandle toFrontier();

	/**
	 * Returns the result frontier as an {@link ImpulseBitSet}.
	 */
	ImpulseBitSet toBitSet();

	/**
	 * Returns the cardinality / row count / integer scalar value of the result.
	 */
	long count();

	/**
	 * Returns {@code true} when this result is a scalar Kleene {@code NULL}.
	 */
	default boolean isScalarNull() {
		return false;
	}

	/**
	 * Returns the scalar double value (or cardinality if frontier-backed).
	 */
	double toScalar();

	/**
	 * Returns the exact {@link Decimal64} scalar value using {@link #schema()}
	 * precision and scale metadata.
	 */
	Decimal64 toDecimal64();

	/**
	 * Returns dense node IDs as a {@code long[]}.
	 */
	long[] toNodeVector();

	/**
	 * Returns float vector output (e.g., from vector rerank / scoring queries).
	 */
	float[] toFloatArray();

	/**
	 * Returns double vector output.
	 */
	double[] toDoubleArray();

	/**
	 * Returns 64-bit integer vector output.
	 */
	long[] toLongArray();

	/**
	 * Returns string vector output (e.g., from {@code TAG_STR} columns).
	 */
	String[] toStringArray();

	/**
	 * Returns per-node 64-bit lane bitmasks for multi-lane SpMM results.
	 */
	long[] toLaneFrontier();

	/**
	 * Returns a cursor-style {@link RowReader} over the result rows.
	 */
	RowReader rows();
}
