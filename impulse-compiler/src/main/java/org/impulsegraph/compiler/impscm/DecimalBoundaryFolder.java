package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.Decimal64;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;

/**
 * Compile-time literal comparison boundary folder for {@code DECIMAL(P, S)}
 * columns. Folds comparisons of a {@code DECIMAL(colP, colS)} column against a
 * constant literal {@code litUnscaled * 10^-litScale} into either an exact
 * integer boundary at {@code colS} (zero runtime rescale for
 * {@code OP_NODE_FILTER} / {@code OP_INDEX_SCAN}) or a constant
 * {@link FoldKind#ALWAYS_TRUE} / {@link FoldKind#ALWAYS_FALSE} predicate.
 */
public final class DecimalBoundaryFolder {

	public enum CmpOp {
		EQ, NE, LT, LE, GT, GE
	}

	public enum FoldKind {
		COMPARE, ALWAYS_TRUE, ALWAYS_FALSE
	}

	public record FoldedComparison(FoldKind kind, CmpOp op, long thresholdUnscaled) {
		public static FoldedComparison compare(CmpOp op, long thresholdUnscaled) {
			return new FoldedComparison(FoldKind.COMPARE, op, thresholdUnscaled);
		}

		public static FoldedComparison alwaysTrue() {
			return new FoldedComparison(FoldKind.ALWAYS_TRUE, CmpOp.NE, 0L);
		}

		public static FoldedComparison alwaysFalse() {
			return new FoldedComparison(FoldKind.ALWAYS_FALSE, CmpOp.EQ, 0L);
		}
	}

	private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
	private static final BigDecimal U64_MAX_DEC = new BigDecimal(U64_MAX);

	private DecimalBoundaryFolder() {
	}

	public static FoldedComparison foldComparison(CmpOp op, int colPrecision, int colScale, long litUnscaled,
			int litScale) {
		Decimal64.validatePrecisionScale(colPrecision, colScale);
		if (litScale < 0 || litScale > 18) {
			throw new IllegalArgumentException("Literal scale must be in [0, 18], got " + litScale);
		}
		long colMax = Decimal64.pow10(colPrecision) - 1L;
		long colMin = -colMax;
		return foldWithBounds(op, colScale, colMin, colMax, litUnscaled, litScale);
	}

	/**
	 * Folds a comparison between a signed 64-bit integer column ({@code INT64},
	 * full range {@code [Long.MIN_VALUE, Long.MAX_VALUE]}) and a constant
	 * {@code DECIMAL} literal {@code litUnscaled * 10^-litScale}.
	 */
	public static FoldedComparison foldInt64Comparison(CmpOp op, long litUnscaled, int litScale) {
		if (litScale < 0 || litScale > 18) {
			throw new IllegalArgumentException("Literal scale must be in [0, 18], got " + litScale);
		}
		return foldWithBounds(op, 0, Long.MIN_VALUE, Long.MAX_VALUE, litUnscaled, litScale);
	}

	/**
	 * Folds a comparison between an unsigned 64-bit integer column ({@code UINT64},
	 * full range {@code [0, 2^64 - 1]}) and an exact {@link BigDecimal} literal.
	 * Returned {@code thresholdUnscaled} stores the unsigned 64-bit bit pattern in
	 * a Java {@code long}.
	 */
	public static FoldedComparison foldUint64Comparison(CmpOp op, BigDecimal val) {
		Objects.requireNonNull(op, "op must not be null");
		Objects.requireNonNull(val, "val must not be null");
		if (val.signum() < 0) {
			return foldBelowMin(op);
		}
		if (val.compareTo(U64_MAX_DEC) > 0) {
			return foldAboveMax(op);
		}
		// 0 <= val <= 2^64 - 1, so toBigInteger() is exact floor(val).
		BigInteger floorInt = val.toBigInteger();
		if (val.compareTo(new BigDecimal(floorInt)) == 0) {
			long bits = floorInt.longValue();
			boolean isMin = floorInt.signum() == 0;
			boolean isMax = floorInt.equals(U64_MAX);
			return switch (op) {
				case GT -> isMax ? FoldedComparison.alwaysFalse() : FoldedComparison.compare(CmpOp.GT, bits);
				case LT -> isMin ? FoldedComparison.alwaysFalse() : FoldedComparison.compare(CmpOp.LT, bits);
				case GE -> isMin ? FoldedComparison.alwaysTrue() : FoldedComparison.compare(CmpOp.GE, bits);
				case LE -> isMax ? FoldedComparison.alwaysTrue() : FoldedComparison.compare(CmpOp.LE, bits);
				case EQ, NE -> FoldedComparison.compare(op, bits);
			};
		}
		// Strictly between floorInt and floorInt + 1, with 0 <= floorInt < 2^64 - 1.
		return switch (op) {
			case EQ -> FoldedComparison.alwaysFalse();
			case NE -> FoldedComparison.alwaysTrue();
			case GT, GE -> FoldedComparison.compare(CmpOp.GE, floorInt.add(BigInteger.ONE).longValue());
			case LT, LE -> FoldedComparison.compare(CmpOp.LE, floorInt.longValue());
		};
	}

	/**
	 * Folds a comparison between an unsigned 64-bit integer column ({@code UINT64},
	 * full range {@code [0, 2^64 - 1]}) and a constant {@code DECIMAL} literal
	 * {@code litUnscaled * 10^-litScale}.
	 */
	public static FoldedComparison foldUint64Comparison(CmpOp op, long litUnscaled, int litScale) {
		if (litScale < 0 || litScale > 18) {
			throw new IllegalArgumentException("Literal scale must be in [0, 18], got " + litScale);
		}
		return foldUint64Comparison(op, BigDecimal.valueOf(litUnscaled, litScale));
	}

	private static FoldedComparison foldWithBounds(CmpOp op, int colScale, long colMin, long colMax, long litUnscaled,
			int litScale) {
		if (litScale <= colScale) {
			int delta = colScale - litScale;
			long mult = Decimal64.pow10(delta);
			if (litUnscaled > colMax / mult) {
				return foldAboveMax(op);
			}
			if (litUnscaled < colMin / mult) {
				return foldBelowMin(op);
			}
			long t = litUnscaled * mult;
			return foldExactAtColScale(op, t, colMin, colMax);
		}

		int delta = litScale - colScale;
		long d = Decimal64.pow10(delta);
		long q = Math.floorDiv(litUnscaled, d);
		long r = Math.floorMod(litUnscaled, d);

		if (r == 0L) {
			return foldExactAtColScale(op, q, colMin, colMax);
		}

		// Strictly between q and q + 1 at column scale: q < lit / d < q + 1
		return switch (op) {
			case EQ -> FoldedComparison.alwaysFalse();
			case NE -> FoldedComparison.alwaysTrue();
			case GT, GE -> {
				// X > L/d <=> X >= q + 1
				if (q >= colMax) {
					yield FoldedComparison.alwaysFalse();
				}
				long bound = q + 1L;
				if (bound <= colMin) {
					yield FoldedComparison.alwaysTrue();
				}
				yield FoldedComparison.compare(CmpOp.GE, bound);
			}
			case LT, LE -> {
				// X < L/d <=> X <= q
				if (q < colMin) {
					yield FoldedComparison.alwaysFalse();
				}
				if (q >= colMax) {
					yield FoldedComparison.alwaysTrue();
				}
				yield FoldedComparison.compare(CmpOp.LE, q);
			}
		};
	}

	private static FoldedComparison foldExactAtColScale(CmpOp op, long t, long colMin, long colMax) {
		if (t > colMax) {
			return foldAboveMax(op);
		}
		if (t < colMin) {
			return foldBelowMin(op);
		}
		return switch (op) {
			case GT -> (t == colMax) ? FoldedComparison.alwaysFalse() : FoldedComparison.compare(CmpOp.GT, t);
			case LT -> (t == colMin) ? FoldedComparison.alwaysFalse() : FoldedComparison.compare(CmpOp.LT, t);
			case GE -> (t == colMin) ? FoldedComparison.alwaysTrue() : FoldedComparison.compare(CmpOp.GE, t);
			case LE -> (t == colMax) ? FoldedComparison.alwaysTrue() : FoldedComparison.compare(CmpOp.LE, t);
			case EQ, NE -> FoldedComparison.compare(op, t);
		};
	}

	private static FoldedComparison foldAboveMax(CmpOp op) {
		return switch (op) {
			case EQ, GT, GE -> FoldedComparison.alwaysFalse();
			case NE, LT, LE -> FoldedComparison.alwaysTrue();
		};
	}

	private static FoldedComparison foldBelowMin(CmpOp op) {
		return switch (op) {
			case EQ, LT, LE -> FoldedComparison.alwaysFalse();
			case NE, GT, GE -> FoldedComparison.alwaysTrue();
		};
	}
}
