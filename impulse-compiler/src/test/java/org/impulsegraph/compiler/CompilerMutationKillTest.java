package org.impulsegraph.compiler;

import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.compiler.ast.ScmCollect;
import org.impulsegraph.compiler.ast.ScmLaneFilterQuorum;
import org.impulsegraph.compiler.ast.ScmLaneInitGroups;
import org.impulsegraph.compiler.ast.ScmLaneInitSeeds;
import org.impulsegraph.compiler.ast.ScmLanePruneMask;
import org.impulsegraph.compiler.ast.ScmLaneReduceAnd;
import org.impulsegraph.compiler.ast.ScmLaneReduceAttr;
import org.impulsegraph.compiler.ast.ScmLaneSetCover;
import org.impulsegraph.compiler.ast.ScmLaneSetEdgeMask;
import org.impulsegraph.compiler.ast.ScmLaneWalk;
import org.impulsegraph.compiler.ast.ScmProgram;
import org.impulsegraph.compiler.ast.ScmReduce;
import org.impulsegraph.compiler.ast.ScmVectorAnnSearch;
import org.impulsegraph.compiler.ast.ScmVectorRerankDot;
import org.impulsegraph.compiler.ast.ScmWalk;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.cel.CelAstOptimizer;
import org.impulsegraph.compiler.impk.ImpKCompiler;
import org.impulsegraph.compiler.impk.ImpKOpType;
import org.impulsegraph.compiler.impk.ImpKStatement;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted mutation-killing unit tests for {@link CelAstOptimizer},
 * {@link ImpKCompiler}, and {@link ImpScmCompiler}.
 */
class CompilerMutationKillTest {

	private static final CelAstNode X = CelAstNode.makeIdent("x");
	private static final CelAstNode Y = CelAstNode.makeIdent("y");

	private static CelAstNode makeFunc(String name, List<CelAstNode> args) {
		return new CelAstNode(CelAstNode.Kind.FUNCTION_CALL, name, 0, 0.0, false, "", args);
	}

	private static final byte TYPE_I64 = 0x04;
	private static final byte TYPE_F64 = 0x07;
	private static final byte TYPE_U64 = 0x14;
	private static final byte TYPE_BOOL = 0x09;
	private static final byte TYPE_DECIMAL64 = 0x15;

	// =========================================================================
	// 1. CelAstOptimizer: foldUnary, foldBinary, foldFunctionCall,
	// tryEvalConstDouble
	// =========================================================================

	@Test
	void celFoldUnaryNonMatchingNestedUnaryStaysUnfolded() {
		// !(-x) must NOT fold as double negation
		CelAstNode notNegX = CelAstNode.makeUnary("!", CelAstNode.makeUnary("-", X));
		CelAstNode optNotNeg = CelAstOptimizer.optimize(notNegX);
		assertEquals(CelAstNode.Kind.UNARY_OP, optNotNeg.kind());
		assertEquals("!", optNotNeg.text());
		assertEquals("-", optNotNeg.children().get(0).text());

		// ~(-x) must NOT fold as double bitwise-not
		CelAstNode bitNotNegX = CelAstNode.makeUnary("~", CelAstNode.makeUnary("-", X));
		CelAstNode optBitNotNeg = CelAstOptimizer.optimize(bitNotNegX);
		assertEquals(CelAstNode.Kind.UNARY_OP, optBitNotNeg.kind());
		assertEquals("~", optBitNotNeg.text());
		assertEquals("-", optBitNotNeg.children().get(0).text());
	}

	@Test
	void celFoldBinaryIntExhaustiveOperatorsAndBoundaries() {
		// Arithmetic with boundaries 0, -1, Long.MAX_VALUE
		assertEquals(CelAstNode.makeInt(0),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("+", CelAstNode.makeInt(-1), CelAstNode.makeInt(1))));
		assertEquals(CelAstNode.makeInt(Long.MAX_VALUE - 1), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("-", CelAstNode.makeInt(Long.MAX_VALUE), CelAstNode.makeInt(1))));
		assertEquals(CelAstNode.makeInt(0), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("*", CelAstNode.makeInt(Long.MAX_VALUE), CelAstNode.makeInt(0))));
		assertEquals(CelAstNode.makeInt(-Long.MAX_VALUE), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("/", CelAstNode.makeInt(Long.MAX_VALUE), CelAstNode.makeInt(-1))));
		assertEquals(CelAstNode.makeInt(0), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("%", CelAstNode.makeInt(Long.MAX_VALUE), CelAstNode.makeInt(-1))));

		// Division and modulo by zero must NOT fold
		CelAstNode divZero = CelAstNode.makeBinary("/", CelAstNode.makeInt(1), CelAstNode.makeInt(0));
		assertEquals(divZero, CelAstOptimizer.optimize(divZero));
		CelAstNode modZero = CelAstNode.makeBinary("%", CelAstNode.makeInt(1), CelAstNode.makeInt(0));
		assertEquals(modZero, CelAstOptimizer.optimize(modZero));

		// All 6 comparisons: true, equal boundary, and false cases
		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("==", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("==", CelAstNode.makeInt(5), CelAstNode.makeInt(6))));

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeInt(5), CelAstNode.makeInt(6))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<", CelAstNode.makeInt(4), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<", CelAstNode.makeInt(6), CelAstNode.makeInt(5))));

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<=", CelAstNode.makeInt(4), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<=", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("<=", CelAstNode.makeInt(6), CelAstNode.makeInt(5))));

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">", CelAstNode.makeInt(6), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">", CelAstNode.makeInt(4), CelAstNode.makeInt(5))));

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">=", CelAstNode.makeInt(6), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">=", CelAstNode.makeInt(5), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary(">=", CelAstNode.makeInt(4), CelAstNode.makeInt(5))));
	}

	@Test
	void celFoldBinaryFloatAndMixedIntFloatExhaustive() {
		// Mixed int/float and float/int
		assertEquals(CelAstNode.makeFloat(5.5),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("+", CelAstNode.makeInt(2), CelAstNode.makeFloat(3.5))));
		assertEquals(CelAstNode.makeFloat(-1.5),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("-", CelAstNode.makeInt(2), CelAstNode.makeFloat(3.5))));
		assertEquals(CelAstNode.makeFloat(7.0),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("*", CelAstNode.makeFloat(3.5), CelAstNode.makeInt(2))));
		assertEquals(CelAstNode.makeFloat(1.75),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("/", CelAstNode.makeFloat(3.5), CelAstNode.makeInt(2))));
		assertEquals(CelAstNode.makeFloat(1.5),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("%", CelAstNode.makeFloat(3.5), CelAstNode.makeInt(2))));

		// Division / modulo by 0.0 and non-finite overflow must NOT fold
		CelAstNode fDivZero = CelAstNode.makeBinary("/", CelAstNode.makeFloat(3.5), CelAstNode.makeFloat(0.0));
		assertEquals(fDivZero, CelAstOptimizer.optimize(fDivZero));
		CelAstNode fModZero = CelAstNode.makeBinary("%", CelAstNode.makeFloat(3.5), CelAstNode.makeFloat(0.0));
		assertEquals(fModZero, CelAstOptimizer.optimize(fModZero));
		CelAstNode fOverflow = CelAstNode.makeBinary("*", CelAstNode.makeFloat(1e308), CelAstNode.makeFloat(10.0));
		assertEquals(fOverflow, CelAstOptimizer.optimize(fOverflow));

		// All 6 float comparisons: true, equal boundary, false
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("==", CelAstNode.makeFloat(5.0), CelAstNode.makeInt(5))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("==", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(6.0))));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(6.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(5.0))));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", CelAstNode.makeFloat(4.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", CelAstNode.makeFloat(6.0), CelAstNode.makeFloat(5.0))));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<=", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<=", CelAstNode.makeFloat(6.0), CelAstNode.makeFloat(5.0))));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">", CelAstNode.makeFloat(6.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">", CelAstNode.makeFloat(4.0), CelAstNode.makeFloat(5.0))));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">=", CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(5.0))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">=", CelAstNode.makeFloat(4.0), CelAstNode.makeFloat(5.0))));
	}

	@Test
	void celFoldBinaryBoolStringAndAlgebraicIdentities() {
		// Full 2x2 truth tables for &&, ||, ==, !=
		for (boolean a : new boolean[]{true, false}) {
			for (boolean b : new boolean[]{true, false}) {
				assertEquals(CelAstNode.makeBool(a && b), CelAstOptimizer
						.optimize(CelAstNode.makeBinary("&&", CelAstNode.makeBool(a), CelAstNode.makeBool(b))));
				assertEquals(CelAstNode.makeBool(a || b), CelAstOptimizer
						.optimize(CelAstNode.makeBinary("||", CelAstNode.makeBool(a), CelAstNode.makeBool(b))));
				assertEquals(CelAstNode.makeBool(a == b), CelAstOptimizer
						.optimize(CelAstNode.makeBinary("==", CelAstNode.makeBool(a), CelAstNode.makeBool(b))));
				assertEquals(CelAstNode.makeBool(a != b), CelAstOptimizer
						.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeBool(a), CelAstNode.makeBool(b))));
			}
		}

		// String folding including false branches and mixed non-literal
		assertEquals(CelAstNode.makeString("ab"), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("+", CelAstNode.makeString("a"), CelAstNode.makeString("b"))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("==", CelAstNode.makeString("a"), CelAstNode.makeString("b"))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer
				.optimize(CelAstNode.makeBinary("!=", CelAstNode.makeString("a"), CelAstNode.makeString("a"))));
		CelAstNode strMixedL = CelAstNode.makeBinary("+", CelAstNode.makeString("a"), X);
		assertEquals(strMixedL, CelAstOptimizer.optimize(strMixedL));
		CelAstNode strMixedR = CelAstNode.makeBinary("+", X, CelAstNode.makeString("a"));
		assertEquals(strMixedR, CelAstOptimizer.optimize(strMixedR));

		// Algebraic identities & non-identities (kills isZero / isOne / short-circuit)
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("+", CelAstNode.makeInt(0), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("+", X, CelAstNode.makeInt(0))));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("+", CelAstNode.makeFloat(0.0), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("+", X, CelAstNode.makeFloat(0.0))));
		assertEquals(CelAstNode.Kind.BINARY_OP,
				CelAstOptimizer.optimize(CelAstNode.makeBinary("+", X, CelAstNode.makeInt(1))).kind());
		assertEquals(CelAstNode.Kind.BINARY_OP,
				CelAstOptimizer.optimize(CelAstNode.makeBinary("+", X, CelAstNode.makeFloat(1.5))).kind());

		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("-", X, CelAstNode.makeInt(0))));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("-", X, CelAstNode.makeFloat(0.0))));
		assertEquals(CelAstNode.Kind.BINARY_OP,
				CelAstOptimizer.optimize(CelAstNode.makeBinary("-", X, CelAstNode.makeInt(1))).kind());

		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("*", CelAstNode.makeInt(1), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("*", X, CelAstNode.makeInt(1))));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("*", CelAstNode.makeFloat(1.0), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("*", X, CelAstNode.makeFloat(1.0))));
		assertEquals(CelAstNode.Kind.BINARY_OP,
				CelAstOptimizer.optimize(CelAstNode.makeBinary("*", X, CelAstNode.makeFloat(2.0))).kind());

		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("/", X, CelAstNode.makeInt(1))));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("/", X, CelAstNode.makeFloat(1.0))));
		assertEquals(CelAstNode.Kind.BINARY_OP,
				CelAstOptimizer.optimize(CelAstNode.makeBinary("/", X, CelAstNode.makeFloat(2.0))).kind());

		// Short-circuit boolean folding on both sides + non-literal pair
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("&&", CelAstNode.makeBool(true), X)));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("&&", CelAstNode.makeBool(false), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("&&", X, CelAstNode.makeBool(true))));
		assertEquals(CelAstNode.makeBool(false),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("&&", X, CelAstNode.makeBool(false))));
		assertEquals(CelAstNode.Kind.BINARY_OP, CelAstOptimizer.optimize(CelAstNode.makeBinary("&&", X, Y)).kind());

		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("||", CelAstNode.makeBool(true), X)));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("||", CelAstNode.makeBool(false), X)));
		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(CelAstNode.makeBinary("||", X, CelAstNode.makeBool(true))));
		assertEquals(X, CelAstOptimizer.optimize(CelAstNode.makeBinary("||", X, CelAstNode.makeBool(false))));
		assertEquals(CelAstNode.Kind.BINARY_OP, CelAstOptimizer.optimize(CelAstNode.makeBinary("||", X, Y)).kind());
	}

	@Test
	void celFoldBinaryMonotonicInversePushdown() {
		CelAstNode sqrtX = makeFunc("sqrt", List.of(X));
		// sqrt(x) < 3 -> (x >= 0.0) && (x < 9.0)
		CelAstNode sLt = CelAstOptimizer.optimize(CelAstNode.makeBinary("<", sqrtX, CelAstNode.makeInt(3)));
		assertEquals("&&", sLt.text());
		assertEquals(9.0, sLt.children().get(1).children().get(1).floatVal(), 1e-12);

		// sqrt(x) <= 0.0 (boundary c == 0.0) -> folds!
		CelAstNode sLe0 = CelAstOptimizer.optimize(CelAstNode.makeBinary("<=", sqrtX, CelAstNode.makeFloat(0.0)));
		assertEquals("&&", sLe0.text());
		assertEquals(0.0, sLe0.children().get(1).children().get(1).floatVal(), 1e-12);

		// sqrt(x) > 3 -> x > 9.0; sqrt(x) >= 3 -> x >= 9.0; sqrt(x) == 3 -> x == 9.0
		assertEquals(9.0, CelAstOptimizer.optimize(CelAstNode.makeBinary(">", sqrtX, CelAstNode.makeInt(3))).children()
				.get(1).floatVal(), 1e-12);
		assertEquals(9.0, CelAstOptimizer.optimize(CelAstNode.makeBinary(">=", sqrtX, CelAstNode.makeInt(3))).children()
				.get(1).floatVal(), 1e-12);
		assertEquals(9.0, CelAstOptimizer.optimize(CelAstNode.makeBinary("==", sqrtX, CelAstNode.makeInt(3))).children()
				.get(1).floatVal(), 1e-12);

		// sqrt(x) != 3, sqrt(x) < -1, sqrt(x) < Inf, sqrt(x, y) < 3 must NOT push down
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary("!=", sqrtX, CelAstNode.makeInt(3))).children().get(0).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", sqrtX, CelAstNode.makeInt(-1))).children().get(0).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer
						.optimize(CelAstNode.makeBinary("<", sqrtX, CelAstNode.makeFloat(Double.POSITIVE_INFINITY)))
						.children().get(0).kind());
		CelAstNode sqrt2 = makeFunc("sqrt", List.of(X, Y));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", sqrt2, CelAstNode.makeInt(3))).children().get(0).kind());

		// cbrt(x) != 2 -> x != 8.0
		CelAstNode cbrtX = makeFunc("cbrt", List.of(X));
		CelAstNode cbNe = CelAstOptimizer.optimize(CelAstNode.makeBinary("!=", cbrtX, CelAstNode.makeInt(2)));
		assertEquals("!=", cbNe.text());
		assertEquals(8.0, cbNe.children().get(1).floatVal(), 1e-12);

		// log / log10
		CelAstNode logX = makeFunc("log", List.of(X));
		assertEquals("&&", CelAstOptimizer.optimize(CelAstNode.makeBinary("<", logX, CelAstNode.makeInt(2))).text());
		assertEquals(Math.exp(2.0), CelAstOptimizer.optimize(CelAstNode.makeBinary(">", logX, CelAstNode.makeInt(2)))
				.children().get(1).floatVal(), 1e-12);
		// log underflow (inv <= 0.0) must NOT fold
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary("<", logX, CelAstNode.makeInt(-1000))).children().get(0).kind());
		CelAstNode log10X = makeFunc("log10", List.of(X));
		assertEquals(100.0, CelAstOptimizer.optimize(CelAstNode.makeBinary(">", log10X, CelAstNode.makeInt(2)))
				.children().get(1).floatVal(), 1e-12);

		// exp / exp10: c > 0 folds, c == 0.0 and c < 0.0 do NOT fold
		CelAstNode expX = makeFunc("exp", List.of(X));
		assertEquals(Math.log(10.0), CelAstOptimizer.optimize(CelAstNode.makeBinary("<", expX, CelAstNode.makeInt(10)))
				.children().get(1).floatVal(), 1e-12);
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">", expX, CelAstNode.makeFloat(0.0))).children().get(0).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(CelAstNode.makeBinary(">", expX, CelAstNode.makeFloat(-1.0))).children().get(0).kind());

		CelAstNode exp10X = makeFunc("exp10", List.of(X));
		assertEquals(2.0, CelAstOptimizer.optimize(CelAstNode.makeBinary("<", exp10X, CelAstNode.makeInt(100)))
				.children().get(1).floatVal(), 1e-12);

		// Non-comparison op on function call does not enter inverse pushdown
		CelAstNode addFunc = CelAstNode.makeBinary("+", sqrtX, CelAstNode.makeInt(3));
		assertEquals(addFunc, CelAstOptimizer.optimize(addFunc));
	}

	@Test
	void celFoldFunctionCallAndTryEvalConstDouble() {
		// Arity-1 guards: binary/ternary-only math funcs called with 1 arg must NOT
		// fold
		for (String nonUnary : List.of("pow", "hypot", "lerp", "atan2", "clamp", "copysign", "fmod", "rotl", "rotr",
				"safe_div")) {
			CelAstNode call = makeFunc(nonUnary, List.of(CelAstNode.makeFloat(2.0)));
			assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer.optimize(call).kind(), nonUnary);
		}
		assertEquals(CelAstNode.makeFloat(180.0),
				CelAstOptimizer.optimize(makeFunc("rad2deg", List.of(CelAstNode.makeFloat(Math.PI)))));
		assertEquals(CelAstNode.makeFloat(Math.PI),
				CelAstOptimizer.optimize(makeFunc("deg2rad", List.of(CelAstNode.makeFloat(180.0)))));
		assertEquals(CelAstNode.makeFloat(-1.0),
				CelAstOptimizer.optimize(makeFunc("sign", List.of(CelAstNode.makeInt(-5)))));

		// Arity-2 folding & non-literal guards
		assertEquals(CelAstNode.makeFloat(8.0),
				CelAstOptimizer.optimize(makeFunc("pow", List.of(CelAstNode.makeInt(2), CelAstNode.makeInt(3)))));
		assertEquals(CelAstNode.makeFloat(5.0),
				CelAstOptimizer.optimize(makeFunc("hypot", List.of(CelAstNode.makeInt(3), CelAstNode.makeInt(4)))));
		assertEquals(CelAstNode.makeFloat(Math.atan2(1.0, 1.0)),
				CelAstOptimizer.optimize(makeFunc("atan2", List.of(CelAstNode.makeInt(1), CelAstNode.makeInt(1)))));
		assertEquals(CelAstNode.makeFloat(-5.0),
				CelAstOptimizer.optimize(makeFunc("copysign", List.of(CelAstNode.makeInt(5), CelAstNode.makeInt(-1)))));
		assertEquals(CelAstNode.makeFloat(1.0),
				CelAstOptimizer.optimize(makeFunc("fmod", List.of(CelAstNode.makeInt(7), CelAstNode.makeInt(3)))));
		assertEquals(CelAstNode.makeFloat(-0.2), CelAstOptimizer
				.optimize(makeFunc("leaky_relu", List.of(CelAstNode.makeFloat(-2.0), CelAstNode.makeFloat(0.1)))));
		assertEquals(CelAstNode.makeFloat(5.0),
				CelAstOptimizer.optimize(makeFunc("safe_div", List.of(CelAstNode.makeInt(10), CelAstNode.makeInt(2)))));
		assertEquals(CelAstNode.makeFloat(3.0),
				CelAstOptimizer.optimize(makeFunc("min", List.of(CelAstNode.makeInt(3), CelAstNode.makeInt(5)))));
		assertEquals(CelAstNode.makeFloat(5.0),
				CelAstOptimizer.optimize(makeFunc("max", List.of(CelAstNode.makeInt(3), CelAstNode.makeInt(5)))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer.optimize(makeFunc("min", List.of(X, CelAstNode.makeInt(5)))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer.optimize(makeFunc("min", List.of(CelAstNode.makeInt(3), Y))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("unknown2", List.of(CelAstNode.makeInt(1), CelAstNode.makeInt(2)))).kind());

		// Arity-3 folding & non-literal guards
		assertEquals(CelAstNode.makeFloat(5.0), CelAstOptimizer.optimize(
				makeFunc("lerp", List.of(CelAstNode.makeInt(0), CelAstNode.makeInt(10), CelAstNode.makeFloat(0.5)))));
		assertEquals(CelAstNode.makeFloat(10.0), CelAstOptimizer.optimize(
				makeFunc("clamp", List.of(CelAstNode.makeInt(15), CelAstNode.makeInt(0), CelAstNode.makeInt(10)))));
		assertEquals(CelAstNode.makeFloat(-1.0), CelAstOptimizer.optimize(
				makeFunc("safe_div", List.of(CelAstNode.makeInt(10), CelAstNode.makeInt(0), CelAstNode.makeInt(-1)))));
		assertEquals(CelAstNode.makeFloat(10.0), CelAstOptimizer.optimize(
				makeFunc("fma", List.of(CelAstNode.makeInt(2), CelAstNode.makeInt(3), CelAstNode.makeInt(4)))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("fma", List.of(X, CelAstNode.makeInt(3), CelAstNode.makeInt(4)))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("fma", List.of(CelAstNode.makeInt(2), Y, CelAstNode.makeInt(4)))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("fma", List.of(CelAstNode.makeInt(2), CelAstNode.makeInt(3), X))).kind());

		// tryEvalConstDouble via isnan / isinf / isfinite
		CelAstNode posInf = CelAstNode.makeBinary("/", CelAstNode.makeFloat(1.0), CelAstNode.makeFloat(0.0));
		CelAstNode nanDiv = CelAstNode.makeBinary("/", CelAstNode.makeFloat(0.0), CelAstNode.makeFloat(0.0));
		CelAstNode nanSub = CelAstNode.makeBinary("-", posInf, posInf);
		CelAstNode infAdd = CelAstNode.makeBinary("+", CelAstNode.makeFloat(1e308), CelAstNode.makeFloat(1e308));
		CelAstNode infMul = CelAstNode.makeBinary("*", CelAstNode.makeFloat(1e308), CelAstNode.makeFloat(10.0));
		CelAstNode nanMod = CelAstNode.makeBinary("%", CelAstNode.makeFloat(1.0), CelAstNode.makeFloat(0.0));

		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isinf", List.of(posInf))));
		assertEquals(CelAstNode.makeBool(false), CelAstOptimizer.optimize(makeFunc("isfinite", List.of(posInf))));
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isnan", List.of(nanDiv))));
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isnan", List.of(nanSub))));
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isinf", List.of(infAdd))));
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isinf", List.of(infMul))));
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isnan", List.of(nanMod))));

		// Unary +, -, and unknown unary inside tryEvalConstDouble
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(makeFunc("isfinite", List.of(CelAstNode.makeUnary("+", CelAstNode.makeFloat(5.0))))));
		assertEquals(CelAstNode.makeBool(true),
				CelAstOptimizer.optimize(makeFunc("isinf", List.of(CelAstNode.makeUnary("-", posInf)))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer.optimize(makeFunc("isnan", List.of(CelAstNode.makeUnary("~", X)))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer.optimize(makeFunc("isnan", List.of(CelAstNode.makeUnary("-", X)))).kind());

		// 1-arg, 2-arg, 3-arg function calls inside tryEvalConstDouble
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer
				.optimize(makeFunc("isnan", List.of(makeFunc("sqrt", List.of(CelAstNode.makeFloat(-1.0)))))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer.optimize(makeFunc("isnan", List.of(makeFunc("sqrt", List.of(X))))).kind());
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isnan",
				List.of(makeFunc("pow", List.of(CelAstNode.makeFloat(-1.0), CelAstNode.makeFloat(0.5)))))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("isnan", List.of(makeFunc("pow", List.of(X, CelAstNode.makeFloat(0.5)))))).kind());
		assertEquals(CelAstNode.makeBool(true), CelAstOptimizer.optimize(makeFunc("isfinite", List.of(makeFunc("clamp",
				List.of(CelAstNode.makeFloat(5.0), CelAstNode.makeFloat(0.0), CelAstNode.makeFloat(10.0)))))));
		assertEquals(CelAstNode.Kind.FUNCTION_CALL,
				CelAstOptimizer
						.optimize(
								makeFunc("isfinite",
										List.of(makeFunc("clamp",
												List.of(X, CelAstNode.makeFloat(0.0), CelAstNode.makeFloat(10.0))))))
						.kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("isnan", List.of(CelAstNode.makeBinary("+", X, CelAstNode.makeFloat(1.0))))).kind());
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, CelAstOptimizer
				.optimize(makeFunc("isnan", List.of(CelAstNode.makeBinary("+", CelAstNode.makeFloat(1.0), X)))).kind());
	}

	// =========================================================================
	// 2. ImpKCompiler: tokenize, parseAssignmentRhs, type annotations, lowering
	// =========================================================================

	@Test
	void impKTokenizeAllTokenClassesHexBoundariesAndErrors() {
		// Comments (# and //), strings (' and "), params, idents, numbers, floats, sci,
		// hex, decimals, ops
		String script = """
				# hash comment
				// slash comment
				a_1.b = "hello" + 'world' + $p_1
				x = .5 + 1_000.25 + 1e+2 + 2.5E-1 + 0x09afAF_0 + 0X10 + -0x1a
				y = -5 + (-3) + [-2]
				z = a - 5 + $p - 1 + 10 - 2 + 1.5d - 1 + (a) - 1 + [1] - 1
				d = 19.99d + 42D + 10dx @ 2 / 3 ; ~
				// eof comment without newline""";
		List<ImpKCompiler.Token> toks = ImpKCompiler.tokenize(script);
		assertEquals(ImpKCompiler.TokenType.END, toks.get(toks.size() - 1).type());

		// Verify key token types and values
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.IDENT && t.text().equals("a_1.b")));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.STRING && t.text().equals("hello")));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.STRING && t.text().equals("world")));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.PARAM && t.text().equals("$p_1")));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == 0.5));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == 1000.25));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == 100.0));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == 0.25));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == -26.0));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.NUMBER && t.value() == -5.0));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.DECIMAL && t.text().equals("19.99")));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.DECIMAL && t.text().equals("42")));
		// 10dx -> NUMBER 10 followed by IDENT dx
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.IDENT && t.text().equals("dx")));
		// '@' maps to STAR
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.STAR));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.SLASH));
		assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.SEMI));

		// Empty hex digits 0x -> 0.0
		List<ImpKCompiler.Token> emptyHex = ImpKCompiler.tokenize("0x ");
		assertEquals(ImpKCompiler.TokenType.NUMBER, emptyHex.get(0).type());
		assertEquals(0.0, emptyHex.get(0).value());

		// Non-hex boundary chars after 0x1 ('/', ':', '`', 'g', '@', 'G') stop hex
		// scanning
		List<ImpKCompiler.Token> hexStop = ImpKCompiler.tokenize("0x1g 0x1G");
		assertEquals(1.0, hexStop.get(0).value());
		assertEquals("g", hexStop.get(1).text());
		assertEquals(1.0, hexStop.get(2).value());
		assertEquals("G", hexStop.get(3).text());

		// Leading unary minus at very start of script
		List<ImpKCompiler.Token> negFirst = ImpKCompiler.tokenize("-42");
		assertEquals(ImpKCompiler.TokenType.NUMBER, negFirst.get(0).type());
		assertEquals(-42.0, negFirst.get(0).value());

		// Error cases: unterminated string & scientific notation on DECIMAL
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.tokenize("a = \"unterminated"));
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.tokenize("a = 'unterminated"));
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.tokenize("a = 1e5d"));
	}

	@Test
	void impKParseAssignmentRhsTypeAnnotationsAndExprClassification() {
		// Type annotations: DECIMAL(10, 2), FLOAT64, F64, INT64, I64
		List<ImpKStatement> typed = ImpKCompiler.parse("""
				a : DECIMAL(10, 2) = 19.99d;
				b : FLOAT64 = 1.5;
				c : F64 = 2.5;
				d : INT64 = 3;
				e : I64 = 4;
				""");
		assertEquals(5, typed.size());
		assertEquals("DECIMAL(10, 2)", typed.get(0).typeAnnotation());
		assertEquals("FLOAT64", typed.get(1).typeAnnotation());
		assertEquals("F64", typed.get(2).typeAnnotation());
		assertEquals("INT64", typed.get(3).typeAnnotation());
		assertEquals("I64", typed.get(4).typeAnnotation());

		// Legacy colon assignment `z : v + w;` and failed type annotation fallbacks
		List<ImpKStatement> legacyColon = ImpKCompiler.parse("""
				z : v + w;
				y : A * x;
				bad1 : DECIMAL = 1.0d;
				bad2 : DECIMAL(a, 2) = 1.0d;
				bad3 : DECIMAL(10 2) = 1.0d;
				bad4 : DECIMAL(10, b) = 1.0d;
				bad5 : DECIMAL(10, 2 = 1.0d;
				bad6 : UNKNOWN = 1.0d;
				empty1 = ;
				""");
		assertEquals(ImpKOpType.VECTOR_ADD, legacyColon.get(0).opType());
		assertEquals(ImpKOpType.MATRIX_VECTOR_MUL, legacyColon.get(1).opType());

		// Decimal calls + trailing binary ops (kills hasBinaryOpAfterMatchingParen)
		List<ImpKStatement> decCalls = ImpKCompiler.parse("""
				v = load("Item", "price");
				w = attr("Item", "qty");
				s = sum(v);
				mn = min(v);
				mx = max(v);
				c = cast(v, DECIMAL(10, 2));
				sd = safe_div(v, w);
				lg = log(v);
				ex = exp(v);
				sq = sqrt(v);
				ab = abs(v);
				dc = decimal("1.25", 10, 2);
				p1 = abs(v) + 1.0d;
				p2 = abs(v) - 1.0d;
				p3 = abs(v) * 2.0d;
				p4 = abs(v) / 2.0d;
				u = unknown_fn(1, (2 + 3), "abc");
				u2 = unknown_fn(1) + 2.0d;
				n = 42;
				""");
		assertEquals(ImpKOpType.LOAD_ATTR, decCalls.get(0).opType());
		assertEquals(ImpKOpType.LOAD_ATTR, decCalls.get(1).opType());
		assertEquals(ImpKOpType.REDUCE_SUM, decCalls.get(2).opType());
		assertEquals(ImpKOpType.REDUCE_MIN, decCalls.get(3).opType());
		assertEquals(ImpKOpType.REDUCE_MAX, decCalls.get(4).opType());
		assertEquals(ImpKOpType.CAST, decCalls.get(5).opType());
		assertEquals(ImpKOpType.VECTOR_SAFE_DIV, decCalls.get(6).opType());
		assertEquals(ImpKOpType.UNARY_MATH, decCalls.get(7).opType());
		assertEquals(ImpKOpType.UNARY_MATH, decCalls.get(8).opType());
		assertEquals(ImpKOpType.UNARY_MATH, decCalls.get(9).opType());
		assertEquals(ImpKOpType.UNARY_MATH, decCalls.get(10).opType());
		assertEquals(ImpKOpType.DECIMAL_EXPR, decCalls.get(11).opType());
		assertEquals(ImpKOpType.VECTOR_ADD, decCalls.get(12).opType());
		assertEquals(ImpKOpType.VECTOR_SUB, decCalls.get(13).opType());
		assertEquals(ImpKOpType.VECTOR_MUL, decCalls.get(14).opType());
		assertEquals(ImpKOpType.VECTOR_DIV, decCalls.get(15).opType());
		// unknown_fn(1, ...) is skipped; u2 has trailing binary op so parsed as
		// VECTOR_ADD
		assertEquals("u2", decCalls.get(16).targetVar());
		assertEquals(ImpKOpType.VECTOR_ADD, decCalls.get(16).opType());

		// Multi-statement without semicolons (exercises isStatementBoundary IDENT = /
		// IDENT :)
		List<ImpKStatement> noSemi = ImpKCompiler.parse("a = 1.0d\nb = a - 2.0d\nc : b / 3.0d");
		assertEquals(3, noSemi.size());
		assertEquals(ImpKOpType.DECIMAL_EXPR, noSemi.get(0).opType());
		assertEquals(ImpKOpType.VECTOR_SUB, noSemi.get(1).opType());
		assertEquals(ImpKOpType.VECTOR_DIV, noSemi.get(2).opType());

		// Unterminated paren in sum( throws
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("s = sum(v"));
	}

	@Test
	void impKParseFunctionCallsLowerToProgramAndLowerToImpScheme() {
		String script = """
				pr = pagerank(E, x, 0.85);
				cc = afforest(E);
				dg = degree(E);
				tk = topk(pr, 5);
				a1 = ann_search([0.1, 0.2], 5, 1, true);
				a2 = vector_ann_search(q, 5, 1, 0);
				r1 = rerank_dot(a1, [0.1, 0.2], cosine);
				r2 = rerank(a2, q, 2, l2);
				r3 = vector_rerank_dot(a2, q, 2, 3);
				s1 = lane_seeds([1, 2, 3]);
				s2 = lane_init_seeds(4, 5);
				s3 = lane_seeds([]);
				g1 = lane_groups([1, 0, 2, 1], 2);
				em = lane_edge_mask(E, [0, 1]);
				w1 = lane_spmm(E, s1, true);
				w2 = lane_walk_csr(E, fixpoint);
				w3 = lane_spmm_csc(E, w1, 1);
				w4 = lane_walk_csc(E, false);
				pm = lane_prune(w1, 1, 2, 3);
				qr = lane_quorum(pm, 2);
				ra = lane_reduce_and(qr);
				sc1 = lane_set_cover(ra, 7);
				sc2 = lane_set_cover(ra, 3, 7, 1);
				at = lane_reduce_attr(ra, 1, 2);
				""";
		List<ImpKStatement> stmts = ImpKCompiler.parse(script);
		assertEquals(24, stmts.size());

		ScmProgram prog = ImpKCompiler.lowerToProgram(stmts);
		assertNotNull(prog);
		assertFalse(ImpKCompiler.toImpScheme(stmts).isEmpty());
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmWalk));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmReduce));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmVectorAnnSearch));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmVectorRerankDot));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneInitSeeds));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneInitGroups));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneSetEdgeMask));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneWalk));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLanePruneMask));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneFilterQuorum));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneReduceAnd));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneSetCover));
		assertTrue(prog.steps().stream().anyMatch(s -> s instanceof ScmLaneReduceAttr));

		// Empty statements -> default forward walk + collect bitset
		ScmProgram emptyProg = ImpKCompiler.lowerToProgram(List.of());
		assertEquals(2, emptyProg.steps().size());
		assertInstanceOf(ScmWalk.class, emptyProg.steps().get(0));
		assertInstanceOf(ScmCollect.class, emptyProg.steps().get(1));

		// lowerToImpScheme: referencesAnyIdent boundary checks (x vs x1, _x) &
		// paramDecls
		String scm = ImpKCompiler.lowerToImpScheme("""
				x = load("Item", "price");
				x1 = 10.0d;
				y = x1 + 2.0d;
				z = x + y;
				t = sum(z);
				""", null, Map.of("rate", "DECIMAL(10, 2)", "$scale", "FLOAT64"));
		assertTrue(scm.contains("(param $rate (decimal 10 2))"));
		assertTrue(scm.contains("(param $scale f64)"));
		assertTrue(scm.contains("(collect :scalar \"t\" t)"));

		// lowerToImpScheme: last var is scalar when it only references x1 (not vector
		// x)
		String scmScalar = ImpKCompiler.lowerToImpScheme("""
				x = load("Item", "price");
				x1 = 10.0d;
				y = x1 + 2.0d;
				""", null);
		assertTrue(scmScalar.contains("(collect :scalar \"y\" y)"));

		// lowerToImpScheme error cases
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.lowerToImpScheme("   ", null));
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.lowerToImpScheme("cc = afforest(E);", null));
	}

	// =========================================================================
	// 3. ImpScmCompiler: Parser, compile, parseScalarTypeSpec, Ctx.eval
	// =========================================================================

	private static GraphSnapshot buildRichSnapshot(Arena arena, Path tempDir) throws Exception {
		// Domain 0: Item (3 nodes) with i64, u64, f64, bool, decimal(10,2)
		// Domain 1: Tag (2 nodes) with i64
		// Relation 0: HAS_TAG (0 -> 1), Relation 1: NEXT (0 -> 0)
		ByteBuffer i64Buf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN);
		i64Buf.putLong(10L).putLong(20L).putLong(30L);
		ByteBuffer u64Buf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN);
		u64Buf.putLong(1L).putLong(2L).putLong(3L);
		ByteBuffer f64Buf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN);
		f64Buf.putDouble(1.5).putDouble(2.5).putDouble(4.0);
		ByteBuffer boolBuf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN);
		boolBuf.putLong(1L).putLong(0L).putLong(1L);
		ByteBuffer decBuf = ByteBuffer.allocate(3 * 8).order(ByteOrder.LITTLE_ENDIAN);
		decBuf.putLong(1000L).putLong(2000L).putLong(3000L);
		ByteBuffer tagBuf = ByteBuffer.allocate(2 * 8).order(ByteOrder.LITTLE_ENDIAN);
		tagBuf.putLong(100L).putLong(200L);

		RelationSnapshot hasTag = new RelationSnapshot(arena, 3, 2, new int[]{0, 1, 2, 2}, new int[]{0, 1});
		hasTag.setCatalogMetadata(0, 0, 1, (byte) 1, 0L, null);
		RelationSnapshot next = new RelationSnapshot(arena, 3, 2, new int[]{0, 1, 2, 2}, new int[]{1, 2});
		next.setCatalogMetadata(1, 0, 0, (byte) 1, 0L, null);

		GraphSnapshot raw = new GraphSnapshot(arena, Map.of("HAS_TAG", hasTag, "NEXT", next));
		byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Item", (byte) 0x03, 3L)
				.withDomain(1, "Tag", (byte) 0x03, 2L)
				.withDomainAttribute(0, "cnt", TYPE_I64, 1, i64Buf.array(), null, null)
				.withDomainAttribute(0, "uid", TYPE_U64, 1, u64Buf.array(), null, null)
				.withDomainAttribute(0, "score", TYPE_F64, 1, f64Buf.array(), null, null)
				.withDomainAttribute(0, "active", TYPE_BOOL, 1, boolBuf.array(), null, null)
				.withDomainAttribute(0, "price", TYPE_DECIMAL64, 1, 10, 2, decBuf.array(), null, null)
				.withDomainAttribute(1, "code", TYPE_I64, 1, tagBuf.array(), null, null)
				.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(), Map.of(),
						Map.of(), Map.of()));
		Path path = tempDir.resolve("rich.imps");
		Files.write(path, bytes);
		GraphSnapshot loaded = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
		((RelationSnapshot) loaded.getRelationSnapshot("HAS_TAG")).setCatalogMetadata(0, 0, 1, (byte) 1, 0L, null);
		return loaded;
	}

	@Test
	void impScmParserEscapesLiteralsAndErrors() {
		// Comments, escapes (\n, \t, \r, \", \\), #t, #f, null, negative int/float,
		// scientific float
		String q = """
				; leading comment
				(query
				  (collect :scalar "s" "line1\\n\\t\\r\\"\\\\")
				  (collect :scalar "bt" #t)
				  (collect :scalar "bf" #f)
				  (collect :scalar "nl" null)
				  (collect :scalar "ni" -42)
				  (collect :scalar "nf" -3.5)
				  (collect :scalar "sf" 1.5e2)
				  (collect :scalar "sF" 2E-1))
				""";
		var cr = ImpScmCompiler.compile(q, null, true);
		assertEquals(8, cr.outputNames().size());
		assertEquals("STR", cr.outputSchema().get(0).logicalType());
		assertEquals("BOOL", cr.outputSchema().get(1).logicalType());
		assertEquals("BOOL", cr.outputSchema().get(2).logicalType());
		assertEquals("I64", cr.outputSchema().get(3).logicalType());
		assertEquals("I64", cr.outputSchema().get(4).logicalType());
		assertEquals("F64", cr.outputSchema().get(5).logicalType());
		assertEquals("F64", cr.outputSchema().get(6).logicalType());
		assertEquals("F64", cr.outputSchema().get(7).logicalType());

		// Parser & root errors
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("   ", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query \"unterm)", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(not-query 1)", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("42", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query ())", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (123))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (unknown-form 1))", null, true));
	}

	@Test
	void impScmParamsTypesCastAndScalarArithmeticErrors() {
		// All scalar param types + enableOptimizations=false (emits OP_NOP)
		String q = """
				(query
				  (param $i i64)
				  (param $u u64)
				  (param $f f64)
				  (param $b bool)
				  (param $s str)
				  (param $d (decimal 10 2))
				  (collect :scalar "ia" (+ $i 1))
				  (collect :scalar "is" (- $i 1))
				  (collect :scalar "im" (* $i 2))
				  (collect :scalar "id" (/ $i 2))
				  (collect :scalar "fa" (+ $f 1.5))
				  (collect :scalar "fs" (- $f 1.5))
				  (collect :scalar "fm" (* $f 2.0))
				  (collect :scalar "fd" (/ $f 2.0))
				  (collect :scalar "fa2" (abs $f))
				  (collect :scalar "fn" (neg $f))
				  (collect :scalar "fsq" (sqrt $f))
				  (collect :scalar "da" (abs $d))
				  (collect :scalar "dn" (neg $d))
				  (collect :scalar "ci" (cast $f i64))
				  (collect :scalar "cu" (cast $i u64))
				  (collect :scalar "cf" (cast $i f64)))
				""";
		var cr = ImpScmCompiler.compile(q, null, ImpScmCompiler.OPT_REGISTER_REUSE);
		assertEquals(6, cr.paramNameToId().size());
		assertEquals(16, cr.outputNames().size());

		// Also verify enableOptimizations=false (OPT_NONE) emits OP_NOP on a <=16-reg
		// query
		var crNoOpt = ImpScmCompiler.compile("(query (param $i i64) (collect :scalar \"ia\" (+ $i 1)))", null, false);
		assertTrue(crNoOpt.codeWords().length >= 3);

		// Execute scalar int/float arithmetic to verify bytecode correctness
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ws.params.put(0, new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_I64, true, 10L));
		ws.params.put(1, new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_U64, true, 5L));
		ws.params.put(2,
				new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_F64, true, Double.doubleToRawLongBits(4.0)));
		ws.params.put(3, new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_BOOL_3VL, true, 1L));
		ws.params.put(4, new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_STR_HANDLE, true, 0L));
		ws.params.put(5, new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_I64, true, -250L));
		ImpulseInterpreter.execute(cr.codeWords(), null, ws);
		assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
		assertEquals(11L, ws.outputs.get(0).i64Data[0]); // 10 + 1
		assertEquals(9L, ws.outputs.get(1).i64Data[0]); // 10 - 1
		assertEquals(20L, ws.outputs.get(2).i64Data[0]); // 10 * 2
		assertEquals(5L, ws.outputs.get(3).i64Data[0]); // 10 / 2
		assertEquals(250L, ws.outputs.get(11).i64Data[0]); // abs(-2.50)

		// Validation & error cases in eval / parseScalarTypeSpec / compile
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (param $x 123))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (collect :scalar \"x\" unbound))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (dec \"1.0\" 0 0))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (dec \"1.0\" 19 0))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (dec \"1.0\" 10 -1))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (dec \"1.0\" 10 11))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (dec 123 10 2))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (let ([x 1])))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (let (x) 1))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (let ([x 1]) x) x)", null, true)); // scope restored!
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 (decimal 0 0)))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 (decimal 19 0)))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 (decimal 10 -1)))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 (decimal 10 11)))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 (decimal \"a\" 2)))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (cast 1 bogus_type))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (cast 1 123))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (+ \"a\" \"b\"))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (+ #t #f))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (+ 1 1.5))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (abs 1))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (log (dec \"1.0\" 10 2)))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (log 1.5))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (collect :bogus \"x\" 1))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (edge-attr e \"w\"))", null, true));
		assertThrows(IllegalArgumentException.class,
				() -> ImpScmCompiler.compile("(query (attr u \"x\"))", null, true));
		assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (vec-at v u))", null, true));
	}

	@Test
	void impScmGraphVectorsWalksReductionsAndErrorGuards(@TempDir Path tempDir) throws Exception {
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = buildRichSnapshot(arena, tempDir);

			// Query 1: frontiers, walks
			// (:fwd/:rev/:both/:transitive+/:transitive*/:exclude), set ops, cardinality,
			// contains?
			String q1 = """
					(query
					  (param $u (id "Item"))
					  (param $f (frontier "Item"))
					  (let ([emptyF (seed "Item")]
					        [singleF (seed "Item" $u)]
					        [multiF (seed "Item" 0 1)]
					        [allF (domain-all "Item")]
					        [wFwd (walk :fwd "NEXT" multiF)]
					        [wFwdP (walk :fwd "NEXT" multiF :transitive+)]
					        [wFwdS (walk :fwd "NEXT" multiF :transitive* :exclude singleF)]
					        [wRev (walk :rev "NEXT" multiF)]
					        [wRevP (walk :rev "NEXT" multiF :transitive+)]
					        [wRevS (walk :rev "NEXT" multiF :transitive*)]
					        [wBoth (walk :both "NEXT" multiF)]
					        [su (set-union wFwd wRev)]
					        [si (set-intersect wFwd wBoth)]
					        [sd (set-diff allF singleF)]
					        [ss (set-sym-diff wFwd wRev)]
					        [card (cardinality su)]
					        [hasU (contains? allF $u)])
					    (collect :frontier-bitset "fb" su)
					    (collect :frontier-ids "fi" si)
					    (collect :scalar "cd" card)
					    (collect :scalar "hu" hasU)))
					""";
			var cr1 = ImpScmCompiler.compile(q1, snap, true);
			assertEquals(4, cr1.outputNames().size());
			assertEquals("FRONTIER", cr1.outputSchema().get(0).logicalType());

			// Query 2: load-node-attr (all types), vec-fill (i64/u64/f64/bool), and/or/not,
			// vec math, unary math, non-decimal reduce
			String q2 = """
					(query
					  (let ([allF (domain-all "Item")]
					        [vF (load-node-attr "Item" "score")]
					        [fF (vec-fill "Item" f64 2.0)]
					        [vMath (+ (- (* (/ vF fF) 2.0) 1.0) 0.5)]
					        [rSum (reduce :sum vF)]
					        [rMin (reduce :min vF :mask allF)]
					        [rMax (reduce :max vF)]
					        [rCnt (reduce :count-valid vF)]
					        [rAvg (reduce :avg vF)])
					    (collect :vec "vm" vMath :mask allF)
					    (collect :vec "va" (abs vF))
					    (collect :vec "vn" (neg vF))
					    (collect :vec "vl" (log vF))
					    (collect :vec "ve" (exp vF))
					    (collect :vec "vs" (sqrt vF))
					    (collect :scalar "rs" rSum)
					    (collect :scalar "rm" rMin)
					    (collect :scalar "rx" rMax)
					    (collect :scalar "rc" rCnt)
					    (collect :scalar "ra" rAvg)))
					""";
			var cr2 = ImpScmCompiler.compile(q2, snap, true);
			assertEquals(11, cr2.outputNames().size());
			assertEquals("F64", cr2.outputSchema().get(0).logicalType());

			// Query 3: i64/u64/bool vec-fill + 3VL and/or/not + decimal
			// vec-fill/abs/neg/sub/reduce
			String q3 = """
					(query
					  (let ([allF (domain-all "Item")]
					        [vI (load-node-attr "Item" "cnt")]
					        [vU (load-node-attr "Item" "uid")]
					        [vB (load-node-attr "Item" "active")]
					        [fI (vec-fill "Item" i64 5)]
					        [fU (vec-fill "Item" u64 1)]
					        [fB (vec-fill "Item" bool #t)])
					    (collect :vec "vi" (+ vI fI))
					    (collect :vec "ba" (and vB fB))
					    (collect :vec "bo" (or vB fB))
					    (collect :vec "bn" (not vB))))
					""";
			var cr3 = ImpScmCompiler.compile(q3, snap, true);
			assertEquals(4, cr3.outputNames().size());

			String q4 = """
					(query
					  (let ([allF (domain-all "Item")]
					        [vD (load-node-attr "Item" "price")]
					        [fD0 (vec-fill "Item" (decimal 10 2) 0)]
					        [fD1 (vec-fill "Item" (decimal 10 2) (dec "1.50" 10 2))]
					        [dSub (- (dec "100.00" 10 2) vD)]
					        [dSum (reduce :sum vD :mask allF)]
					        [dMin (reduce :min vD :mask allF)]
					        [dMax (reduce :max vD)]
					        [dCnt (reduce :count-valid vD)]
					        [dAvg (reduce :avg vD)])
					    (collect :vec "da" (abs vD))
					    (collect :vec "dn" (neg vD))
					    (collect :scalar "ds" dSum)
					    (collect :scalar "dm" dMin)
					    (collect :scalar "dx" dMax)
					    (collect :scalar "dc" dCnt)
					    (collect :scalar "dv" dAvg)))
					""";
			var cr4 = ImpScmCompiler.compile(q4, snap, true);
			assertEquals(7, cr4.outputNames().size());
			assertTrue(cr4.outputSchema().get(2).isDecimal());

			// Negative type/domain validation guards on graph forms
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (walk :fwd \"NEXT\" 1))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (walk :both \"HAS_TAG\" (domain-all \"Item\")))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (walk :fwd \"NEXT\" (domain-all \"Item\") :exclude (domain-all \"Tag\")))", snap,
							true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (set-union 1 (domain-all \"Item\")))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (set-union (domain-all \"Item\") (domain-all \"Tag\")))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (cardinality 1))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (contains? 1 0))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (param $t (id \"Tag\")) (contains? (domain-all \"Item\") $t))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (param $t (id \"Tag\")) (seed \"Item\" $t))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (vec-fill \"Item\" str \"hi\"))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (and 1 2))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile("(query (not 1))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (reduce :sum 1))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (reduce :sum (load-node-attr \"Item\" \"score\") :mask (domain-all \"Tag\")))",
							snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (reduce :bogus (load-node-attr \"Item\" \"price\")))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (reduce :bogus (load-node-attr \"Item\" \"score\")))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (load-node-attr \"NoDom\" \"x\"))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (load-node-attr \"Item\" \"noAttr\"))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (walk :fwd \"NO_REL\" (domain-all \"Item\")))", snap, true));
		}
	}
}
