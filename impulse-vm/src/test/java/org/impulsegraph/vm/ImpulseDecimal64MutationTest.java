package org.impulsegraph.vm;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

import static org.impulsegraph.vm.ImpulseIsaTables.IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW;
import static org.impulsegraph.vm.ImpulseIsaTables.IMPULSE_VM_ERR_DIV_BY_ZERO;
import static org.impulsegraph.vm.ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND;
import static org.impulsegraph.vm.ImpulseIsaTables.IMPULSE_VM_OK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive boundary and mutation-killing tests for {@link ImpulseDecimal64}.
 */
public final class ImpulseDecimal64MutationTest {

	private static ImpulseWorkspace ws() {
		ImpulseWorkspace w = new ImpulseWorkspace(16);
		w.decResult = 0x5A5A_5A5A_5A5A_5A5AL;
		w.decNull = false;
		return w;
	}

	@Test
	void roundHalfAwayF64BoundariesAndSpecialValues() {
		assertTrue(Double.isNaN(ImpulseDecimal64.roundHalfAwayF64(Double.NaN)));
		assertEquals(Double.POSITIVE_INFINITY, ImpulseDecimal64.roundHalfAwayF64(Double.POSITIVE_INFINITY));
		assertEquals(Double.NEGATIVE_INFINITY, ImpulseDecimal64.roundHalfAwayF64(Double.NEGATIVE_INFINITY));

		// Exact 2^52 boundary and above
		assertEquals(4503599627370496.0, ImpulseDecimal64.roundHalfAwayF64(4503599627370496.0));
		assertEquals(-4503599627370496.0, ImpulseDecimal64.roundHalfAwayF64(-4503599627370496.0));
		assertEquals(4503599627370497.0, ImpulseDecimal64.roundHalfAwayF64(4503599627370497.0));
		assertEquals(-4503599627370497.0, ImpulseDecimal64.roundHalfAwayF64(-4503599627370497.0));
		assertEquals(4503599627370496.0, ImpulseDecimal64.roundHalfAwayF64(4503599627370495.5));
		assertEquals(-4503599627370496.0, ImpulseDecimal64.roundHalfAwayF64(-4503599627370495.5));

		// Half-away-from-zero ties and double-rounding guard at nextDown(0.5)
		assertEquals(1.0, ImpulseDecimal64.roundHalfAwayF64(0.5));
		assertEquals(-1.0, ImpulseDecimal64.roundHalfAwayF64(-0.5));
		assertEquals(0.0, ImpulseDecimal64.roundHalfAwayF64(Math.nextDown(0.5)));
		assertEquals(Double.doubleToRawLongBits(-0.0),
				Double.doubleToRawLongBits(ImpulseDecimal64.roundHalfAwayF64(-Math.nextDown(0.5))));
		assertEquals(Double.doubleToRawLongBits(0.0),
				Double.doubleToRawLongBits(ImpulseDecimal64.roundHalfAwayF64(0.0)));
		assertEquals(Double.doubleToRawLongBits(-0.0),
				Double.doubleToRawLongBits(ImpulseDecimal64.roundHalfAwayF64(-0.0)));
		assertEquals(3.0, ImpulseDecimal64.roundHalfAwayF64(2.5));
		assertEquals(2.0, ImpulseDecimal64.roundHalfAwayF64(1.5));
		assertEquals(2.0, ImpulseDecimal64.roundHalfAwayF64(2.4));
		assertEquals(-2.0, ImpulseDecimal64.roundHalfAwayF64(-2.4));
		assertEquals(-3.0, ImpulseDecimal64.roundHalfAwayF64(-2.5));
	}

	@Test
	void addChkAndSubChkBoundaries() {
		ImpulseWorkspace w = ws();

		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.addChk(123L, 456L, w));
		assertEquals(579L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.addChk(Long.MAX_VALUE, 0L, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.addChk(Long.MIN_VALUE, 0L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.addChk(Long.MAX_VALUE, Long.MIN_VALUE, w));
		assertEquals(-1L, w.decResult);
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.addChk(Long.MAX_VALUE, 1L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.addChk(Long.MIN_VALUE, -1L, w));

		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.subChk(456L, 123L, w));
		assertEquals(333L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.subChk(Long.MAX_VALUE, 0L, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.subChk(Long.MIN_VALUE, 0L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.subChk(-1L, Long.MIN_VALUE, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.subChk(Long.MIN_VALUE, 1L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.subChk(Long.MAX_VALUE, -1L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.subChk(0L, Long.MIN_VALUE, w));
	}

	@Test
	void mulChkZeroSignsAndOverflowBoundaries() {
		ImpulseWorkspace w = ws();

		// Zero short-circuits (both sides, including Long.MIN_VALUE)
		w.decResult = 777L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(0L, 42L, w));
		assertEquals(0L, w.decResult);
		w.decResult = 777L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(42L, 0L, w));
		assertEquals(0L, w.decResult);
		w.decResult = 777L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(0L, Long.MIN_VALUE, w));
		assertEquals(0L, w.decResult);
		w.decResult = 777L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(Long.MIN_VALUE, 0L, w));
		assertEquals(0L, w.decResult);

		// All 4 sign combinations (non-trivial values so * vs / differs)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(7L, 11L, w));
		assertEquals(77L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(7L, -11L, w));
		assertEquals(-77L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(-7L, 11L, w));
		assertEquals(-77L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(-7L, -11L, w));
		assertEquals(77L, w.decResult);

		// Exact i64 boundaries
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(Long.MAX_VALUE, 1L, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(Long.MAX_VALUE, -1L, w));
		assertEquals(-Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(Long.MIN_VALUE, 1L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulChk(-2L, 0x4000_0000_0000_0000L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);

		// Overflows with hi == 0 (signedI64OfU64 positive & negative overflow)
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(Long.MIN_VALUE, -1L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(2L, 0x4000_0000_0000_0000L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(-3L, 0x4000_0000_0000_0000L, w));

		// Overflows with hi != 0
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(Long.MAX_VALUE, 2L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(Long.MIN_VALUE, 2L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulChk(Long.MIN_VALUE, Long.MIN_VALUE, w));
	}

	@Test
	void mulDivRoundAllPathsAnd128BitPrecision() {
		ImpulseWorkspace w = ws();

		// Div by zero
		assertEquals(IMPULSE_VM_ERR_DIV_BY_ZERO, ImpulseDecimal64.mulDivRound(10L, 20L, 0L, w));
		assertEquals(IMPULSE_VM_ERR_DIV_BY_ZERO, ImpulseDecimal64.mulDivRound(0L, 0L, 0L, w));

		// Zero short-circuits
		w.decResult = 999L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(0L, 20L, 3L, w));
		assertEquals(0L, w.decResult);
		w.decResult = 999L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(20L, 0L, 3L, w));
		assertEquals(0L, w.decResult);

		// All 8 sign combinations with half-up tie (3*5/2 = 7.5 -> 8)
		long[] signs = {1L, -1L};
		for (long sa : signs) {
			for (long sb : signs) {
				for (long sd : signs) {
					long expectedSign = sa * sb * sd;
					assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(sa * 3L, sb * 5L, sd * 2L, w));
					assertEquals(expectedSign * 8L, w.decResult);
				}
			}
		}

		// hi == ud exact boundary -> overflow, and hi > ud -> overflow
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulDivRound(1L << 32, 1L << 32, 1L, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulDivRound(1L << 33, 1L << 32, 1L, w));

		// hi == 0 with unsigned lo >= 2^63 (lo < 0) and ud >= 0
		// (2^32 - 1) * (2^32 + 1) = 2^64 - 1
		long a32 = (1L << 32) - 1L;
		long b32 = (1L << 32) + 1L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(a32, b32, 3L, w));
		assertEquals(6_148_914_691_236_517_205L, w.decResult);

		// Exact round-up overflow: (2^64 - 1) / 2 = Long.MAX_VALUE rem 1 -> rounds up
		// to 2^63 -> overflow for +
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.mulDivRound(a32, b32, 2L, w));
		// Same magnitude negative -> rounds to -2^63 = Long.MIN_VALUE -> OK!
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(-a32, b32, 2L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);

		// hi == 0 with ud < 0 (d = Long.MIN_VALUE)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(100L, 100L, Long.MIN_VALUE, w));
		assertEquals(0L, w.decResult);
		// lo = 2^62, ud = 2^63 -> exact 0.5 tie with negative sign -> -1
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(1L << 31, 1L << 31, Long.MIN_VALUE, w));
		assertEquals(-1L, w.decResult);
		// lo = 2^63 (lo < 0), ud = 2^63 (ud < 0) -> -1
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(1L << 32, 1L << 31, Long.MIN_VALUE, w));
		assertEquals(-1L, w.decResult);

		// hi != 0 128-bit long division path
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, w));
		assertEquals(Long.MIN_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK,
				ImpulseDecimal64.mulDivRound(1_000_000_000_000L, 1_000_000_000_000L, 3_000_000_000_000L, w));
		assertEquals(333_333_333_333L, w.decResult);
		assertEquals(IMPULSE_VM_OK,
				ImpulseDecimal64.mulDivRound(2_000_000_000_000L, 1_000_000_000_000L, 3_000_000_000_000L, w));
		assertEquals(666_666_666_667L, w.decResult);

		// General 128-bit values with mixed upper/lower bits verified against
		// BigInteger
		long x = 0x1234_5678_9ABC_DEF1L;
		long y = 0x0FED_CBA9_8765_4321L;
		long d = 0x1000_0000_0000_0003L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.mulDivRound(x, y, d, w));
		BigInteger[] qr = BigInteger.valueOf(x).multiply(BigInteger.valueOf(y))
				.divideAndRemainder(BigInteger.valueOf(d));
		BigInteger expected = qr[0];
		if (qr[1].shiftLeft(1).compareTo(BigInteger.valueOf(d)) >= 0) {
			expected = expected.add(BigInteger.ONE);
		}
		assertEquals(expected.longValueExact(), w.decResult);

		// q == -1L (2^64 - 1) with roundUp == true guard in roundHalfUpToI64:
		// ((2^62 - 1) * (2^62 + 1)) = 2^124 - 1; divided by 2^60 gives q = 2^64 - 1, r
		// = 2^60 - 1 (roundUp = true)
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW,
				ImpulseDecimal64.mulDivRound((1L << 62) - 1L, (1L << 62) + 1L, 1L << 60, w));
	}

	@Test
	void mulDivTruncAllPathsAndBoundaries() {
		ImpulseWorkspace w = ws();

		// Div by zero -> false
		assertFalse(ImpulseDecimal64.mulDivTrunc(10L, 20L, 0L, w));
		assertFalse(ImpulseDecimal64.mulDivTrunc(0L, 0L, 0L, w));

		// Zero short-circuits -> true, decResult = 0
		w.decResult = 888L;
		assertTrue(ImpulseDecimal64.mulDivTrunc(0L, 20L, 3L, w));
		assertEquals(0L, w.decResult);
		w.decResult = 888L;
		assertTrue(ImpulseDecimal64.mulDivTrunc(20L, 0L, 3L, w));
		assertEquals(0L, w.decResult);

		// All 8 sign combinations verifying truncation toward zero (7 * 5 / 4 = 8.75 ->
		// 8, NOT 9)
		long[] signs = {1L, -1L};
		for (long sa : signs) {
			for (long sb : signs) {
				for (long sd : signs) {
					long expectedSign = sa * sb * sd;
					assertTrue(ImpulseDecimal64.mulDivTrunc(sa * 7L, sb * 5L, sd * 4L, w));
					assertEquals(expectedSign * 8L, w.decResult);
				}
			}
		}

		// hi == ud exact boundary -> false, hi > ud -> false
		assertFalse(ImpulseDecimal64.mulDivTrunc(1L << 32, 1L << 32, 1L, w));
		assertFalse(ImpulseDecimal64.mulDivTrunc(1L << 33, 1L << 32, 1L, w));

		// hi == 0 fast path: lo < 0 & ud >= 0, lo >= 0 & ud < 0, lo < 0 & ud < 0
		long a32 = (1L << 32) - 1L;
		long b32 = (1L << 32) + 1L;
		assertTrue(ImpulseDecimal64.mulDivTrunc(a32, b32, 3L, w));
		assertEquals(6_148_914_691_236_517_205L, w.decResult);
		// (2^64 - 1) / 2 truncates to Long.MAX_VALUE (unlike mulDivRound which
		// overflows!)
		assertTrue(ImpulseDecimal64.mulDivTrunc(a32, b32, 2L, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		// lo = 2^62, ud = 2^63 -> truncates 0.5 to 0
		assertTrue(ImpulseDecimal64.mulDivTrunc(1L << 31, 1L << 31, Long.MIN_VALUE, w));
		assertEquals(0L, w.decResult);
		// lo = 2^63, ud = 2^63 -> -1
		assertTrue(ImpulseDecimal64.mulDivTrunc(1L << 32, 1L << 31, Long.MIN_VALUE, w));
		assertEquals(-1L, w.decResult);

		// hi != 0 128-bit long division path (truncates .666 -> 666_666_666_666L)
		assertTrue(ImpulseDecimal64.mulDivTrunc(2_000_000_000_000L, 1_000_000_000_000L, 3_000_000_000_000L, w));
		assertEquals(666_666_666_666L, w.decResult);
		assertTrue(ImpulseDecimal64.mulDivTrunc(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, w));
		assertEquals(Long.MAX_VALUE, w.decResult);
		assertTrue(ImpulseDecimal64.mulDivTrunc(Long.MIN_VALUE, 1L, 1L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);

		long x = 0x1234_5678_9ABC_DEF1L;
		long y = 0x0FED_CBA9_8765_4321L;
		long d = 0x1000_0000_0000_0003L;
		assertTrue(ImpulseDecimal64.mulDivTrunc(x, y, d, w));
		BigInteger expected = BigInteger.valueOf(x).multiply(BigInteger.valueOf(y)).divide(BigInteger.valueOf(d));
		assertEquals(expected.longValueExact(), w.decResult);

		// Signed i64 overflow on final conversion -> false
		assertFalse(ImpulseDecimal64.mulDivTrunc(Long.MIN_VALUE, -1L, 1L, w));
		assertFalse(ImpulseDecimal64.mulDivTrunc(-3L, 0x4000_0000_0000_0000L, 1L, w));
	}

	@Test
	void divRoundAndDivSafeBoundaries() {
		ImpulseWorkspace w = ws();

		assertEquals(IMPULSE_VM_ERR_DIV_BY_ZERO, ImpulseDecimal64.divRound(10L, 0L, w));
		w.decResult = 555L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(0L, 7L, w));
		assertEquals(0L, w.decResult);
		w.decResult = 555L;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(0L, -7L, w));
		assertEquals(0L, w.decResult);

		// Ties & non-ties across all 4 sign combinations
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(1L, 2L, w));
		assertEquals(1L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(-1L, 2L, w));
		assertEquals(-1L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(1L, -2L, w));
		assertEquals(-1L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(-1L, -2L, w));
		assertEquals(1L, w.decResult);

		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(1L, 3L, w));
		assertEquals(0L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(2L, 3L, w));
		assertEquals(1L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(-2L, 3L, w));
		assertEquals(-1L, w.decResult);

		// Long.MIN_VALUE boundaries
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.divRound(Long.MIN_VALUE, -1L, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(Long.MIN_VALUE, 1L, w));
		assertEquals(Long.MIN_VALUE, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divRound(Long.MAX_VALUE, -2L, w));
		assertEquals(-(1L << 62), w.decResult);

		// divSafe
		w.decNull = false;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divSafe(10L, 0L, w));
		assertTrue(w.decNull);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.divSafe(5L, 2L, w));
		assertFalse(w.decNull);
		assertEquals(3L, w.decResult);
	}

	@Test
	void rescaleBoundChkAbsChkNegChk() {
		ImpulseWorkspace w = ws();

		// rescale invalid args
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.rescale(10L, -1, 0, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.rescale(10L, 19, 0, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.rescale(10L, 2, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.rescale(10L, 2, 2, w));

		// rescale valid boundaries (deltaS = 0, 2, 18; dir = 0, 1)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(123L, 0, 0, w));
		assertEquals(123L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(123L, 0, 1, w));
		assertEquals(123L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(123L, 2, 0, w));
		assertEquals(12300L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(12350L, 2, 1, w));
		assertEquals(124L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(-12350L, 2, 1, w));
		assertEquals(-124L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(1L, 18, 0, w));
		assertEquals(1_000_000_000_000_000_000L, w.decResult);
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.rescale(10L, 18, 0, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.rescale(500_000_000_000_000_000L, 18, 1, w));
		assertEquals(1L, w.decResult);

		// boundChk
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.boundChk(0L, 0, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.boundChk(0L, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.boundChk(0L, 19, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.boundChk(9L, 1, w));
		assertEquals(9L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.boundChk(-9L, 1, w));
		assertEquals(-9L, w.decResult);
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.boundChk(10L, 1, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.boundChk(-10L, 1, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.boundChk(999_999_999_999_999_999L, 18, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.boundChk(-999_999_999_999_999_999L, 18, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.boundChk(1_000_000_000_000_000_000L, 18, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.boundChk(Long.MIN_VALUE, 18, w));

		// absChk
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.absChk(Long.MIN_VALUE, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.absChk(0L, w));
		assertEquals(0L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.absChk(42L, w));
		assertEquals(42L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.absChk(-42L, w));
		assertEquals(42L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.absChk(-Long.MAX_VALUE, w));
		assertEquals(Long.MAX_VALUE, w.decResult);

		// negChk
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.negChk(Long.MIN_VALUE, w));
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.negChk(0L, w));
		assertEquals(0L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.negChk(42L, w));
		assertEquals(-42L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.negChk(-42L, w));
		assertEquals(42L, w.decResult);
	}

	@Test
	void f64ToDecAndDecToF64Boundaries() {
		ImpulseWorkspace w = ws();

		// Invalid scale / prec
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.f64ToDec(1.0, -1, 5, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.f64ToDec(1.0, 19, 5, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.f64ToDec(1.0, 2, 0, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.f64ToDec(1.0, 2, 19, w));

		// NaN -> OK + decNull = true
		w.decNull = false;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.f64ToDec(Double.NaN, 2, 6, w));
		assertTrue(w.decNull);

		// Infinity -> OVERFLOW
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(Double.POSITIVE_INFINITY, 2, 6, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(Double.NEGATIVE_INFINITY, 2, 6, w));

		// Finite x overflowing to Inf when multiplied by POW10_F64[scale]
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(1e300, 18, 18, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(-1e300, 18, 18, w));

		// Exact +/- 2^63 boundary
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(9223372036854775808.0, 0, 18, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(-9223372036854775808.0, 0, 18, w));

		// Fails boundChk after rounding
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(10.0, 0, 1, w));
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, ImpulseDecimal64.f64ToDec(9.5, 0, 1, w));

		// Valid conversions (clears decNull, tests scale=0, 2, 18 and prec=1, 18)
		w.decNull = true;
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.f64ToDec(1.256, 2, 6, w));
		assertFalse(w.decNull);
		assertEquals(126L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.f64ToDec(-1.256, 2, 6, w));
		assertEquals(-126L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.f64ToDec(9.0, 0, 1, w));
		assertEquals(9L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.f64ToDec(0.5, 18, 18, w));
		assertEquals(500_000_000_000_000_000L, w.decResult);

		// decToF64
		assertEquals(123.45, ImpulseDecimal64.decToF64(12345L, 2));
		assertEquals(-123.45, ImpulseDecimal64.decToF64(-12345L, 2));
		assertEquals(0.0, ImpulseDecimal64.decToF64(0L, 0));
		assertEquals(1.0, ImpulseDecimal64.decToF64(1_000_000_000_000_000_000L, 18));
	}

	@Test
	void roundTruncFloorCeilScaleBoundaries() {
		ImpulseWorkspace w = ws();

		// Invalid deltaS for all four
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.roundScale(100L, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.roundScale(100L, 19, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.truncScale(100L, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.truncScale(100L, 19, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.floorScale(100L, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.floorScale(100L, 19, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.ceilScale(100L, -1, w));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseDecimal64.ceilScale(100L, 19, w));

		// roundScale (deltaS = 0, 1, 18)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.roundScale(125L, 0, w));
		assertEquals(125L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.roundScale(125L, 1, w));
		assertEquals(13L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.roundScale(-125L, 1, w));
		assertEquals(-13L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.roundScale(124L, 1, w));
		assertEquals(12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.roundScale(500_000_000_000_000_000L, 18, w));
		assertEquals(1L, w.decResult);

		// truncScale (deltaS = 0, 1, 18)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.truncScale(129L, 0, w));
		assertEquals(129L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.truncScale(129L, 1, w));
		assertEquals(12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.truncScale(-129L, 1, w));
		assertEquals(-12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.truncScale(1_500_000_000_000_000_000L, 18, w));
		assertEquals(1L, w.decResult);

		// floorScale (exact & non-exact, positive & negative, deltaS = 0, 1, 18)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(120L, 0, w));
		assertEquals(120L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(120L, 1, w));
		assertEquals(12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(121L, 1, w));
		assertEquals(12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(-120L, 1, w));
		assertEquals(-12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(-121L, 1, w));
		assertEquals(-13L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.floorScale(-1L, 18, w));
		assertEquals(-1L, w.decResult);

		// ceilScale (exact & non-exact, positive & negative, deltaS = 0, 1, 18)
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(120L, 0, w));
		assertEquals(120L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(120L, 1, w));
		assertEquals(12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(121L, 1, w));
		assertEquals(13L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(-120L, 1, w));
		assertEquals(-12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(-121L, 1, w));
		assertEquals(-12L, w.decResult);
		assertEquals(IMPULSE_VM_OK, ImpulseDecimal64.ceilScale(1L, 18, w));
		assertEquals(1L, w.decResult);
	}
}
