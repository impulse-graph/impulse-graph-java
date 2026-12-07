package org.impulsegraph.api.schema;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ImpulseQueryBuilder;
import org.impulsegraph.api.ReturnType;
import org.impulsegraph.api.bitset.ImpulseBitSet;

import java.util.Objects;

/**
 * Strongly-typed base class for generated query builders. Wraps an underlying
 * {@link ImpulseQueryBuilder} while providing type-safe methods and IDE
 * auto-complete.
 *
 * @param <E>
 *            Current entity type (e.g. User, Group)
 * @param <R>
 *            Target return type
 */
public class TypedQueryBuilder<E, R> {

	protected final ImpulseQueryBuilder<R> builder;

	public TypedQueryBuilder(ImpulseQueryBuilder<R> builder) {
		this.builder = Objects.requireNonNull(builder, "builder must not be null");
	}

	public TypedQueryBuilder(String entityType, ArgType argType) {
		this.builder = new ImpulseQueryBuilder<>();
		this.builder.input(entityType, argType);
	}

	public ImpulseQueryBuilder<R> getUnderlyingBuilder() {
		return builder;
	}

	public TypedQueryBuilder<E, R> filterWithCel(String celExpr) {
		builder.filterWithCel(celExpr);
		return this;
	}

	public TypedQueryBuilder<E, R> projectExpression(String nodeAttribute, String operator, String edgeAttribute) {
		builder.projectExpression(nodeAttribute, operator, edgeAttribute);
		return this;
	}

	public ImpulseGraphQuery<ImpulseBitSet> collectRoaringBitset() {
		return builder.collectRoaringBitset();
	}

	public ImpulseGraphQuery<Long> collectCount() {
		return builder.collectCount();
	}

	public ImpulseGraphQuery<Double> reduceSum() {
		return builder.reduceSum();
	}

	public ImpulseGraphQuery<Object> reduceFirst() {
		return builder.reduceFirst();
	}

	public String toImpScheme() {
		return builder.toImpScheme();
	}

	public String exportAst() {
		return builder.exportAst();
	}
}
