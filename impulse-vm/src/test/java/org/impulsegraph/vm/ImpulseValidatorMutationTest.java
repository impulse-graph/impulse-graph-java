package org.impulsegraph.vm;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Targeted mutation-killing tests for {@link ImpulseValidator}:
 * {@code validateWord}, {@code validateInto},
 * {@code hasUninitializedMorselVReadMask}, {@code writesBankInsideMorsel},
 * {@code checkJumpTarget}, and {@code isInCfgCycleInto}.
 */
public final class ImpulseValidatorMutationTest {

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, int imm32) {
		return ImpulseIsaTables.encode(op, flags, subop, dst, s1, s2, s3, imm32);
	}

	private static long halt() {
		return enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0);
	}

	private static long nop() {
		return enc(OP_NOP, 0, 0, 0, 0, 0, 0, 0);
	}

	private static void checkWalkMorselBody(long bodyOp, int expected) {
		long[] prog = {enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), bodyOp,
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
		assertEquals(expected, ImpulseValidator.validate(prog).status(), String.format("op=0x%02X sub=%d flg=%d",
				(int) (bodyOp & 0xFFL), (int) ((bodyOp >>> 8) & 0xFL), (int) ((bodyOp >>> 12) & 0xFL)));
	}

	@Test
	void validateWordUndefinedSubopFlagsAndMbzBoundaries() {
		// Undefined opcode (0x16)
		assertEquals(IMPULSE_VM_ERR_INVALID_OPCODE, ImpulseValidator.validateWord(enc(0x16, 0, 0, 0, 0, 0, 0, 0)));
		// Invalid subop on defined opcode (OP_HALT only allows subop 0)
		assertEquals(IMPULSE_VM_ERR_INVALID_OPCODE, ImpulseValidator.validateWord(enc(OP_HALT, 0, 1, 0, 0, 0, 0, 0)));
		// Disallowed flag on OP_HALT
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_HALT, FLAG_MASKED_S3, 0, 0, 0, 0, 0, 0)));

		// OP_EXTENSION_PAYLOAD MBZ (valid + each field non-zero)
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 12345)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_EXTENSION_PAYLOAD, 0, 0, 1, 0, 0, 0, 0)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 1, 0, 0, 0)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 1, 0, 0)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 1, 0)));

		// OP_VEC_DECIMAL_ALU: subop 3, 4, 15 -> !mask (s3 allowed without mask, scalar
		// allowed)
		for (int sub : new int[]{3, 4, 15}) {
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, 0, sub, 0, 0, 0, 1, 0)));
			assertEquals(IMPULSE_VM_OK,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, sub, 0, 0, 0, 0, 0)));
			assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_MASKED_S3, sub, 0, 0, 0, 0, 0)));
		}
		// OP_VEC_DECIMAL_ALU: subop 7..14 -> !scalar && (mask || s3 == 0)
		for (int sub : new int[]{7, 10, 14}) {
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, 0, sub, 0, 0, 0, 0, 0)));
			assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, sub, 0, 0, 0, 0, 0)));
			assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, 0, sub, 0, 0, 0, 1, 0)));
			assertEquals(IMPULSE_VM_OK,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_MASKED_S3, sub, 0, 0, 0, 1, 0)));
		}
		// OP_VEC_DECIMAL_ALU: default subops (0, 6) -> mask || s3 == 0 (scalar
		// allowed!)
		for (int sub : new int[]{0, 6}) {
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, 0, sub, 0, 0, 0, 0, 0)));
			assertEquals(IMPULSE_VM_OK,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, sub, 0, 0, 0, 0, 0)));
			assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, 0, sub, 0, 0, 0, 1, 0)));
			assertEquals(IMPULSE_VM_OK,
					ImpulseValidator.validateWord(enc(OP_VEC_DECIMAL_ALU, FLAG_MASKED_S3, sub, 0, 0, 0, 1, 0)));
		}

		// OP_VEC_INIT: s1 == 0
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_VEC_INIT, 0, 0, 0, 0, 0, 0, 0)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND,
				ImpulseValidator.validateWord(enc(OP_VEC_INIT, 0, 0, 0, 1, 0, 0, 0)));

		// Default isMaskS3Only vs non-isMaskS3Only
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_WALK, 0, 0, 0, 0, 0, 0, 0)));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ImpulseValidator.validateWord(enc(OP_WALK, 0, 0, 0, 0, 0, 1, 0)));
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_WALK, FLAG_MASKED_S3, 0, 0, 0, 0, 1, 0)));
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validateWord(enc(OP_SCALAR_FP_ALU, 0, 0, 0, 0, 0, 1, 0)));

		// ValidationResult.isOk()
		assertTrue(ImpulseValidator.validate(new long[]{halt()}).isOk());
		ImpulseValidator.ValidationResult bad = ImpulseValidator.validate(new long[]{enc(0x16, 0, 0, 0, 0, 0, 0, 0)});
		assertFalse(bad.isOk());
		assertEquals(IMPULSE_VM_ERR_INVALID_OPCODE, bad.status());
		assertEquals(0, bad.badPc());
	}

	@Test
	void pass1ExtensionPairingCapacityAndWorkspaceReuse() {
		// Ensure validator grows arena capacity for n > initial workspace capacity
		ImpulseWorkspace smallWs = new ImpulseWorkspace(8);
		long[] bigProg = new long[100];
		Arrays.fill(bigProg, nop());
		bigProg[99] = halt();
		assertTrue(ImpulseValidator.validateInto(bigProg, smallWs));

		// Pass 1: invalid extension payload word at pc + 1 reports badPc == pc + 1
		ImpulseWorkspace ws = new ImpulseWorkspace(32);
		long[] badExtWord = {nop(), enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0),
				enc(OP_NOP, 0, 0, 1, 0, 0, 0, 0), halt()};
		assertFalse(ImpulseValidator.validateInto(badExtWord, ws));
		assertEquals(IMPULSE_VM_ERR_INVALID_OPERAND, ws.status);
		assertEquals(2, ws.pc);

		// Pass 1: FLAG_EXTENDED followed by a valid NON-0xFF word reports
		// VALIDATION_FAILED at pc + 1
		long[] nonExtFollower = {nop(), enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0), nop(), halt()};
		assertFalse(ImpulseValidator.validateInto(nonExtFollower, ws));
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ws.status);
		assertEquals(2, ws.pc);

		// Reuse workspace: first validate a morsel (sets inMorselInterior[1..2]=true),
		// then validate a non-morsel program jumping to pc=1 (must succeed if
		// Arrays.fill cleared it!)
		long[] withMorsel = {enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), nop(),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
		assertTrue(ImpulseValidator.validateInto(withMorsel, ws));

		long[] jumpToPc1 = {enc(OP_JMP, 0, 0, 0, 0, 0, 0, 1), nop(), halt()};
		assertTrue(ImpulseValidator.validateInto(jumpToPc1, ws));

		// Pass 2 skips 2nd word of extended instruction
		long[] extThenHalt = {enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0),
				enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 0x37), halt()};
		assertTrue(ImpulseValidator.validateInto(extThenHalt, ws));
	}

	@Test
	void jumpTargetsOuterAndMorselInteriorProtection() {
		// Exact boundary targets in checkJumpTarget: tgt == 0 (OK), tgt == -1 (OOB),
		// tgt == n - 1 (OK), tgt == n (OOB)
		assertTrue(ImpulseValidator.validate(new long[]{nop(), enc(OP_JMP, 0, 0, 0, 0, 0, 0, -1), halt()}).isOk());
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS,
				ImpulseValidator.validate(new long[]{nop(), enc(OP_JMP, 0, 0, 0, 0, 0, 0, -2), halt()}).status());
		assertTrue(ImpulseValidator.validate(new long[]{enc(OP_JMP, 0, 0, 0, 0, 0, 0, 1), halt()}).isOk());
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS,
				ImpulseValidator.validate(new long[]{enc(OP_JMP, 0, 0, 0, 0, 0, 0, 2), halt()}).status());

		// All four outer branch opcodes checked in Pass 2
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS,
				ImpulseValidator.validate(new long[]{enc(OP_JCC, 0, 0, 0, 0, 0, 0, 5), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS,
				ImpulseValidator.validate(new long[]{enc(OP_LOOP_DECR, 0, 0, 0, 0, 0, 0, 5), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS,
				ImpulseValidator.validate(new long[]{enc(OP_CALL, 0, 0, 0, 0, 0, 0, 5), halt()}).status());

		// Pass 2b: outer JMP / JCC / LOOP_DECR / CALL into morsel interior (including
		// mEndPc!) must fail
		int[] branchOps = {OP_JMP, OP_JCC, OP_LOOP_DECR, OP_CALL};
		for (int bop : branchOps) {
			// pc 0: LOAD_CONST (ext) + pc 1: 0xFF, pc 2: branch to pc 4 (body) or pc 5
			// (mEndPc)
			long[] intoBody = {enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0),
					enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 0), enc(bop, 0, 0, 0, 0, 0, 0, 2),
					enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), nop(),
					enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
			assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator.validate(intoBody).status());

			long[] intoEnd = {enc(bop, 0, 0, 0, 0, 0, 0, 3), enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), nop(),
					enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
			assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator.validate(intoEnd).status());

			// Jumping to morsel header itself (pc 1) or past mEndPc (pc 4) is OK
			long[] toHeader = {enc(bop, 0, 0, 0, 0, 0, 0, 1), enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), nop(),
					enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
			assertTrue(ImpulseValidator.validate(toHeader).isOk());
		}
	}

	@Test
	void morselHeaderEndCommitJumpAndRoleValidation() {
		// Standalone OP_MORSEL_COMMIT and OP_MORSEL_END outside morsel
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_MORSEL_COMMIT, 0, 0, 0, 8, 0, 0, 0), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 1 << 16), halt()}).status());

		// Header bounds: endOff == 0, endOff == 1 (valid), endPc == n, endPc == n - 1
		// (valid)
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 0), halt()}).status());
		assertTrue(ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 1 << 16),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 1 << 16)}).isOk());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), halt()}).status());

		// Header s1 >= 8 and masked s3 >= 8 boundaries (7 OK, 8 FAIL)
		assertTrue(ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, FLAG_MASKED_S3, 0, 0, 7, 0, 7, 1 << 16),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 1 << 16), halt()}).isOk());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 8, 0, 0, 1 << 16),
						enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 1 << 16), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, FLAG_MASKED_S3, 0, 0, 0, 0, 8, 1 << 16),
						enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 1 << 16), halt()}).status());

		// End word mismatch: wrong opcode or mismatched endOff
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 1 << 16), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 1 << 16),
						enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()}).status());

		// Forbidden / nested header inside morsel
		checkWalkMorselBody(halt(), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 1 << 16), IMPULSE_VM_ERR_VALIDATION_FAILED);

		// Forward jumps inside morsel (OP_JMP and OP_JCC subop 5..9, s1 7 vs 8, imm32
		// <= 0, tgt > mEndPc)
		checkWalkMorselBody(enc(OP_JMP, 0, 0, 0, 0, 0, 0, 1), IMPULSE_VM_OK); // tgt == mEndPc
		checkWalkMorselBody(enc(OP_JMP, 0, 0, 0, 0, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_JMP, 0, 0, 0, 0, 0, 0, -1), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_JMP, 0, 0, 0, 0, 0, 0, 2), IMPULSE_VM_ERR_VALIDATION_FAILED); // tgt > mEndPc
		checkWalkMorselBody(enc(OP_JCC, 0, 5, 0, 0, 0, 0, 1), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_JCC, 0, 6, 0, 0, 0, 0, 1), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_JCC, 0, 7, 0, 0, 0, 0, 1), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_JCC, 0, 8, 0, 7, 0, 0, 1), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_JCC, 0, 8, 0, 8, 0, 0, 1), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_JCC, 0, 9, 0, 7, 0, 0, 1), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_JCC, 0, 9, 0, 8, 0, 0, 1), IMPULSE_VM_OK);

		// Multi-predecessor joinMask intersection (joinMask[rel] &= mWrittenMask) &
		// workspace hasJoin reset
		ImpulseWorkspace ws = new ImpulseWorkspace(32);
		long[] joinIntersectionFail = {enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 6 << 16), // pc 0
				enc(OP_JCC, 0, 6, 0, 0, 0, 0, 3), // pc 1 -> pc 4 (V12 NOT written)
				enc(OP_MOV, 0, 2, 12, 8, 0, 0, 0), // pc 2: write V12
				enc(OP_JCC, 0, 6, 0, 0, 0, 0, 1), // pc 3 -> pc 4 (V12 IS written; intersects with pc 1!)
				enc(OP_MOV, 0, 2, 13, 12, 0, 0, 0), // pc 4: read V12 -> MUST FAIL
				nop(), // pc 5
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 6 << 16), // pc 6
				halt()};
		assertFalse(ImpulseValidator.validateInto(joinIntersectionFail, ws));
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ws.status);
		assertEquals(4, ws.pc);

		// Same workspace: morsel without jumps writes V12 at pc 2 and reads V12 at pc 4
		// -> MUST SUCCEED
		// (kills missing Arrays.fill(hasJoin, 0, span, false))
		long[] noJumpAfterJoin = {enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 6 << 16), nop(),
				enc(OP_MOV, 0, 2, 12, 8, 0, 0, 0), nop(), enc(OP_MOV, 0, 2, 13, 12, 0, 0, 0), nop(),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 6 << 16), halt()};
		assertTrue(ImpulseValidator.validateInto(noJumpAfterJoin, ws));

		// MORSEL_COMMIT_ONLY: dst >= 8, s1Ok, s2Ok, s3Ok, aliasesOuterF (mOuterSrcF and
		// mOuterMaskF)
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 0, 7, 8, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 0, 8, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 0, 1, 7, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 2, 1, 8, 7, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, FLAG_MASKED_S3, 0, 1, 8, 0, 7, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, FLAG_MASKED_S3, 0, 1, 8, 0, 8, 0), IMPULSE_VM_OK);
		// aliasesOuterF: mOuterSrcF = 0 -> subop 0 & 1 fail on dst=0, subop 2 succeeds
		// on dst=0
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 0, 0, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 1, 0, 8, 9, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 2, 0, 8, 9, 0, 0), IMPULSE_VM_OK);
		// aliasesOuterF with mOuterMaskF: masked s3=2 -> dst=2 fails; unmasked s1=1,
		// s3=0 -> dst=0 OK!
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, FLAG_MASKED_S3, 0, 0, 1, 0, 2, 2 << 16),
						enc(OP_MORSEL_COMMIT, 0, 0, 2, 8, 0, 0, 0), enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16),
						halt()}).status());
		assertTrue(ImpulseValidator.validate(new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 1, 0, 0, 2 << 16),
				enc(OP_MORSEL_COMMIT, 0, 0, 0, 8, 0, 0, 0), enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()})
				.isOk());

		// MORSEL_BODY_V_ONLY: OP_SPILL / OP_RELOAD boundaries
		checkWalkMorselBody(enc(OP_SPILL, 0, 2, 0, 7, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_RELOAD, 0, 0, 8, 0, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_RELOAD, 0, 2, 7, 0, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		// OP_RELOAD marks dst written so subsequent read succeeds
		assertTrue(ImpulseValidator.validate(
				new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 3 << 16), enc(OP_RELOAD, 0, 2, 12, 0, 0, 0, 0),
						enc(OP_MOV, 0, 2, 13, 12, 0, 0, 0), enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 3 << 16), halt()})
				.isOk());

		// MORSEL_BODY_PAIR_ONLY, MORSEL_BODY_CAST_ONLY, mask && s3 < 8, WRITE_R /
		// WRITE_F / WRITE_V / WRITE_NONE
		checkWalkMorselBody(enc(OP_VECTOR_RERANK, 0, 3, 12, 8, 9, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_POINT, 0, 0, 12, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_CMP, FLAG_MASKED_S3, 0, 12, 8, 9, 7, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_CMP, FLAG_MASKED_S3, 0, 12, 8, 9, 8, 0), IMPULSE_VM_OK);
		// WRITE_R forbidden
		checkWalkMorselBody(enc(OP_MOV, 0, 0, 8, 0, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_GATHER_NODE_ATTR, 0, 2, 8, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_GATHER_EDGE_ATTR, 0, 1, 8, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		// WRITE_F bounds (dst < 8, SWAP s1 < 8, SET_CONVERT subop 1 & 2 vs 0)
		checkWalkMorselBody(enc(OP_MOV, 0, 1, 7, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_SWAP, 0, 1, 8, 7, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_SET_CONVERT, 0, 1, 7, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_SET_CONVERT, 0, 2, 7, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_SET_CONVERT, 0, 2, 8, 8, 0, 0, 0), IMPULSE_VM_OK);
		// SET_CONVERT subop 0 writes V (marks V12 written)
		assertTrue(ImpulseValidator.validate(
				new long[]{enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, 3 << 16), enc(OP_SET_CONVERT, 0, 0, 12, 8, 0, 0, 0),
						enc(OP_MOV, 0, 2, 13, 12, 0, 0, 0), enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 3 << 16), halt()})
				.isOk());
		// WRITE_V bounds (dst < 8, SWAP s1 < 8)
		checkWalkMorselBody(enc(OP_MOV, 0, 2, 7, 8, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_SWAP, 0, 2, 8, 7, 0, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		// VEC_3VL_OP subop 11 is WRITE_NONE (dst=0 OK) vs subop 0 is WRITE_V (dst=0
		// FAIL)
		checkWalkMorselBody(enc(OP_VEC_3VL_OP, 0, 11, 0, 8, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_3VL_OP, 0, 0, 0, 8, 9, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
	}

	@Test
	void uninitializedMorselVReadMaskExhaustiveBoundaries() {
		// OP_FILTER_MORSEL initializes M0 (V8) & M3 (V11) only; M1 (V9) & M2 (V10) are
		// uninitialized
		long[] filterOk = {enc(OP_FILTER_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), enc(OP_MOV, 0, 2, 12, 11, 0, 0, 0),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
		assertTrue(ImpulseValidator.validate(filterOk).isOk());
		long[] filterUninitM1 = {enc(OP_FILTER_MORSEL, 0, 0, 0, 0, 0, 0, 2 << 16), enc(OP_MOV, 0, 2, 12, 9, 0, 0, 0),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 2 << 16), halt()};
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator.validate(filterUninitM1).status());

		// Non-V subops must NOT trigger V-uninit check on s1=13
		checkWalkMorselBody(enc(OP_MOV, 0, 1, 8, 13, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_SWAP, 0, 1, 8, 13, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_SET_CONVERT, 0, 0, 12, 13, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_SET_CONVERT, 0, 3, 12, 13, 0, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_GATHER_NODE_ATTR, 0, 1, 12, 13, 0, 0, 0), IMPULSE_VM_OK);

		// OP_VEC_CMP subop 5 with masked s3=13 (F-reg, not V-reg) -> OK
		checkWalkMorselBody(enc(OP_VEC_CMP, FLAG_MASKED_S3, 5, 12, 8, 9, 13, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_CMP, 0, 6, 12, 8, 9, 10, 0), IMPULSE_VM_OK);

		// OP_VEC_MATH_ARITH boundary subop 7 (checks s2) vs 8 (unary)
		checkWalkMorselBody(enc(OP_VEC_MATH_ARITH, 0, 7, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_MATH_ARITH, 0, 7, 12, 8, 9, 0, 0), IMPULSE_VM_OK);

		// OP_VEC_INT_BITWISE boundaries: 2 (FAIL), 3 (OK), 4 (FAIL), 9 (FAIL), 10 (OK)
		checkWalkMorselBody(enc(OP_VEC_INT_BITWISE, 0, 2, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_INT_BITWISE, 0, 3, 12, 8, 13, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_INT_BITWISE, 0, 4, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_INT_BITWISE, 0, 9, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_INT_BITWISE, 0, 10, 12, 8, 13, 0, 0), IMPULSE_VM_OK);

		// OP_VEC_DECIMAL_ALU full matrix (s1, s2 for subop <= 6 & 15, s3 for subop 4,
		// scalar flag)
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 0, 12, 8, 9, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 0, 12, 13, 8, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 0, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, 0, 12, 8, 13, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 3, 12, 8, 9, 13, 0), IMPULSE_VM_OK); // non-4 allows s3=13
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 4, 12, 8, 9, 10, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 4, 12, 8, 9, 13, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, 4, 12, 8, 13, 10, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, 4, 12, 8, 13, 14, 0),
				IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 6, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 7, 12, 8, 13, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 14, 12, 8, 13, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, 0, 15, 12, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_VEC_DECIMAL_ALU, FLAG_SCALAR_RHS, 15, 12, 8, 13, 0, 0), IMPULSE_VM_OK);

		// OP_MORSEL_COMMIT boundaries: subop 0, 1, 7, 8, 9
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 0, 1, 8, 13, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 1, 1, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 1, 1, 8, 9, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 7, 1, 13, 8, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 7, 1, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 7, 1, 8, 9, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 9, 1, 13, 8, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 9, 1, 8, 13, 0, 0), IMPULSE_VM_ERR_VALIDATION_FAILED);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, 0, 9, 1, 8, 9, 0, 0), IMPULSE_VM_OK);
		checkWalkMorselBody(enc(OP_MORSEL_COMMIT, FLAG_SCALAR_RHS, 9, 1, 8, 13, 0, 0), IMPULSE_VM_OK);
	}

	@Test
	void sampleNeighborsCfgCycleDetectionAllControlFlowShapes() {
		long snVecWr = enc(OP_SAMPLE_NEIGHBORS, 0, 1, 0, 0, 0, 0, 0);
		long snSub0 = enc(OP_SAMPLE_NEIGHBORS, 0, 0, 0, 0, 0, 0, 0);

		// subop 0 inside a loop -> OK!
		assertTrue(ImpulseValidator.validate(new long[]{snSub0, enc(OP_JMP, 0, 0, 0, 0, 0, 0, -1), halt()}).isOk());

		// subop 1 at last pc (start == n) -> OK!
		assertTrue(ImpulseValidator.validate(new long[]{snVecWr}).isOk());

		// subop 1 straight-line to HALT / TRAP / THROW / RET -> OK!
		assertTrue(ImpulseValidator.validate(new long[]{snVecWr, halt()}).isOk());
		assertTrue(ImpulseValidator.validate(new long[]{snVecWr, enc(OP_TRAP, 0, 0, 0, 0, 0, 0, 0)}).isOk());
		assertTrue(ImpulseValidator.validate(new long[]{snVecWr, enc(OP_THROW, 0, 0, 0, 0, 0, 0, 1)}).isOk());
		assertTrue(ImpulseValidator.validate(new long[]{snVecWr, enc(OP_RET, 0, 0, 0, 0, 0, 0, 0)}).isOk());

		// subop 1 in cycle via direct OP_JMP back to targetPc -> FAIL!
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{snVecWr, enc(OP_JMP, 0, 0, 0, 0, 0, 0, -1), halt()}).status());

		// subop 1 in cycle via OP_JMP to pc before targetPc which falls through (nextPc
		// == targetPc) -> FAIL!
		// Also includes an extended instruction inside the cycle path to test ext ? 2 :
		// 1!
		long[] indirectJmpCycle = {nop(), // pc 0
				snVecWr, // pc 1 (targetPc)
				enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0), // pc 2 (ext)
				enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 0), // pc 3
				enc(OP_JMP, 0, 0, 0, 0, 0, 0, -4), // pc 4 -> pc 0 -> falls through to pc 1!
				halt()};
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator.validate(indirectJmpCycle).status());

		// subop 1 in cycle via OP_JCC (both direct hit and indirect fallthrough via
		// branch)
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{snVecWr, enc(OP_JCC, 0, 0, 0, 0, 0, 0, -1), halt()}).status());
		long[] indirectJccCycle = {nop(), snVecWr, nop(), enc(OP_JCC, 0, 0, 0, 0, 0, 0, -3), halt()};
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator.validate(indirectJccCycle).status());

		// subop 1 in cycle via OP_LOOP_DECR and OP_CALL
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ImpulseValidator
				.validate(new long[]{snVecWr, enc(OP_LOOP_DECR, 0, 0, 0, 0, 0, 0, -1), halt()}).status());
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED,
				ImpulseValidator.validate(new long[]{snVecWr, enc(OP_CALL, 0, 0, 0, 0, 0, 0, -1), halt()}).status());

		// Acyclic diamond DAG after subop 1 (JCC + JMP converging on HALT) -> OK!
		long[] acyclicDiamond = {enc(OP_LOAD_CONST, FLAG_EXTENDED, 4, 0, 0, 0, 0, 0),
				enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 0), snVecWr, enc(OP_JCC, 0, 0, 0, 0, 0, 0, 2),
				enc(OP_JMP, 0, 0, 0, 0, 0, 0, 2), nop(), halt()};
		assertTrue(ImpulseValidator.validate(acyclicDiamond).isOk());

		// Workspace reuse for visited[] reset: first call visits pc 0..2 without cycle,
		// second call has a cycle through pc 0..2 -> MUST FAIL!
		ImpulseWorkspace ws = new ImpulseWorkspace(32);
		assertTrue(ImpulseValidator.validateInto(new long[]{nop(), snVecWr, halt()}, ws));
		assertFalse(ImpulseValidator.validateInto(new long[]{nop(), snVecWr, enc(OP_JMP, 0, 0, 0, 0, 0, 0, -2), halt()},
				ws));
		assertEquals(IMPULSE_VM_ERR_VALIDATION_FAILED, ws.status);
		assertEquals(1, ws.pc);
	}
}
