package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.emitter.ProgramBuilder;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.vm.ImpulseDecimal64;
import org.impulsegraph.vm.ImpulseImpbContainer;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.impulsegraph.vm.ImpulseMath;
import org.impulsegraph.vm.ImpulseValidator;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;

import java.util.*;

/**
 * ImpScheme v0.11.0 SSA IR ({@code (query ...)}) Parser, Static Domain/Type
 * Validator ({@code IMPSCM_SPECIFICATION_v0_11.md} §7.1), and {@code .impb}
 * v0.11 Compiler with full {@code DECIMAL(P, S)} static typing, strict coercion
 * matrix, compile-time literal comparison boundary folding, and output schema
 * metadata. Mirrors C++ {@code impulse::compiler::v11::ImpScmCompiler}.
 */
public final class ImpScmCompiler {

	public static final long OPT_NONE = 0L;
	public static final long OPT_REGISTER_REUSE = 1L << 0;
	public static final long OPT_CSE_PEEPHOLE = 1L << 1;
	public static final long OPT_INDEX_PUSHDOWN = 1L << 2;
	public static final long OPT_CONJUNCTIVE_SPLIT = 1L << 3;
	public static final long OPT_DCE = 1L << 4;
	public static final long OPT_WALK_FILTER_FUSION = 1L << 5;
	public static final long OPT_COST_BASED_PLANNING = 1L << 6;
	public static final long OPT_DEFAULT = (1L << 7) - 1L;

	private static final byte TYPE_CODE_DECIMAL64 = 0x15;
	private static final byte TYPE_CODE_DECIMAL64_NULLABLE = (byte) 0x95;
	private static final double INDEX_SCAN_MAX_SELECTIVITY = 0.50;

	record AttrStats(boolean hasMinMax, double min, double max, boolean hasNdv, double ndv) {
	}

	private static int skipJsonWs(String s, int pos, int n) {
		while (pos < n) {
			char c = s.charAt(pos);
			if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
				pos++;
			} else {
				break;
			}
		}
		return pos;
	}

	private static int scanJsonStringEnd(String s, int openQuote, int n) {
		int pos = openQuote + 1;
		while (pos < n) {
			char c = s.charAt(pos);
			if (c == '\\') {
				pos += 2;
				if (pos > n) {
					return -1;
				}
			} else if (c == '"') {
				return pos;
			} else {
				pos++;
			}
		}
		return -1;
	}

	private static int skipJsonValue(String s, int pos, int n) {
		if (pos >= n) {
			return -1;
		}
		char c = s.charAt(pos);
		if (c == '"') {
			int end = scanJsonStringEnd(s, pos, n);
			return end < 0 ? -1 : end + 1;
		}
		if (c == '{' || c == '[') {
			int depth = 0;
			while (pos < n) {
				char ch = s.charAt(pos);
				if (ch == '"') {
					int end = scanJsonStringEnd(s, pos, n);
					if (end < 0) {
						return -1;
					}
					pos = end + 1;
					continue;
				}
				if (ch == '{' || ch == '[') {
					depth++;
					if (depth > 64) {
						return -1;
					}
				} else if (ch == '}' || ch == ']') {
					depth--;
					if (depth == 0) {
						return pos + 1;
					}
				}
				pos++;
			}
			return -1;
		}
		int start = pos;
		while (pos < n) {
			char ch = s.charAt(pos);
			if (ch == ',' || ch == '}' || ch == ']' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
				break;
			}
			pos++;
		}
		return pos > start ? pos : -1;
	}

	private static double parseJsonFiniteNumber(String s, int start, int end) {
		if (start >= end) {
			return Double.NaN;
		}
		char first = s.charAt(start);
		if (first != '-' && (first < '0' || first > '9')) {
			return Double.NaN;
		}
		for (int i = start; i < end; i++) {
			char c = s.charAt(i);
			if (!((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E')) {
				return Double.NaN;
			}
		}
		try {
			double v = Double.parseDouble(s.substring(start, end));
			return Double.isFinite(v) ? v : Double.NaN;
		} catch (NumberFormatException e) {
			return Double.NaN;
		}
	}

	static AttrStats parseAttrStatsJson(String json) {
		if (json == null || json.isEmpty()) {
			return null;
		}
		int n = json.length();
		int pos = skipJsonWs(json, 0, n);
		if (pos >= n || json.charAt(pos) != '{') {
			return null;
		}
		pos = skipJsonWs(json, pos + 1, n);
		if (pos >= n || json.charAt(pos) == '}') {
			return null;
		}

		boolean hasMin = false;
		boolean hasMax = false;
		boolean hasNdv = false;
		double minVal = 0.0;
		double maxVal = 0.0;
		double ndvVal = 0.0;

		while (pos < n) {
			if (json.charAt(pos) != '"') {
				return null;
			}
			int keyStart = pos + 1;
			int keyEnd = scanJsonStringEnd(json, pos, n);
			if (keyEnd < 0) {
				return null;
			}
			String key = json.substring(keyStart, keyEnd);
			pos = skipJsonWs(json, keyEnd + 1, n);
			if (pos >= n || json.charAt(pos) != ':') {
				return null;
			}
			pos = skipJsonWs(json, pos + 1, n);
			if (pos >= n) {
				return null;
			}
			int valStart = pos;
			int valEnd = skipJsonValue(json, pos, n);
			if (valEnd < 0) {
				return null;
			}
			if ("min".equals(key) || "max".equals(key) || "ndv".equals(key)) {
				double parsed = parseJsonFiniteNumber(json, valStart, valEnd);
				if (!Double.isNaN(parsed)) {
					if ("min".equals(key)) {
						hasMin = true;
						minVal = parsed;
					} else if ("max".equals(key)) {
						hasMax = true;
						maxVal = parsed;
					} else {
						hasNdv = true;
						ndvVal = parsed;
					}
				}
			}
			pos = skipJsonWs(json, valEnd, n);
			if (pos >= n) {
				return null;
			}
			char sep = json.charAt(pos);
			if (sep == ',') {
				pos = skipJsonWs(json, pos + 1, n);
				if (pos >= n || json.charAt(pos) == '}') {
					return null;
				}
				continue;
			}
			if (sep == '}') {
				pos = skipJsonWs(json, pos + 1, n);
				if (pos != n) {
					return null;
				}
				break;
			}
			return null;
		}

		boolean validMinMax = hasMin && hasMax && Double.isFinite(minVal) && Double.isFinite(maxVal)
				&& minVal <= maxVal;
		boolean validNdv = hasNdv && Double.isFinite(ndvVal) && ndvVal >= 1.0;
		if (!validMinMax && !validNdv) {
			return null;
		}
		return new AttrStats(validMinMax, validMinMax ? minVal : 0.0, validMinMax ? maxVal : 0.0, validNdv,
				validNdv ? ndvVal : 0.0);
	}

	private static double clamp01(double v) {
		if (Double.isNaN(v)) {
			return Double.NaN;
		}
		if (v <= 0.0) {
			return 0.0;
		}
		if (v >= 1.0) {
			return 1.0;
		}
		return v;
	}

	private static double extractConstNumeric(SExpr expr) {
		if (expr == null) {
			return Double.NaN;
		}
		if (expr.kind == Kind.INT) {
			return (double) expr.iVal;
		}
		if (expr.kind == Kind.FLOAT) {
			return Double.isFinite(expr.fVal) ? expr.fVal : Double.NaN;
		}
		if (expr.kind == Kind.LIST && expr.elems.size() == 2 && expr.elems.get(0).kind == Kind.SYMBOL
				&& "dec".equals(expr.elems.get(0).text) && expr.elems.get(1).kind == Kind.STRING) {
			try {
				double v = Double.parseDouble(expr.elems.get(1).text);
				return Double.isFinite(v) ? v : Double.NaN;
			} catch (NumberFormatException ignored) {
				return Double.NaN;
			}
		}
		return Double.NaN;
	}

	static double estimateScalarSelectivity(AttrStats st, DecimalBoundaryFolder.CmpOp op, double rhs) {
		if (st == null || op == null || !Double.isFinite(rhs)) {
			return Double.NaN;
		}
		return switch (op) {
			case EQ -> {
				if (st.hasNdv()) {
					yield clamp01(1.0 / st.ndv());
				}
				if (st.hasMinMax() && st.min() == st.max()) {
					yield (rhs == st.min()) ? 1.0 : 0.0;
				}
				yield Double.NaN;
			}
			case NE -> {
				if (st.hasNdv()) {
					yield clamp01(1.0 - 1.0 / st.ndv());
				}
				if (st.hasMinMax() && st.min() == st.max()) {
					yield (rhs != st.min()) ? 1.0 : 0.0;
				}
				yield Double.NaN;
			}
			case LT, LE -> {
				if (!st.hasMinMax()) {
					yield Double.NaN;
				}
				if (st.max() == st.min()) {
					yield ((op == DecimalBoundaryFolder.CmpOp.LT) ? (st.min() < rhs) : (st.min() <= rhs)) ? 1.0 : 0.0;
				}
				yield clamp01((rhs - st.min()) / (st.max() - st.min()));
			}
			case GT, GE -> {
				if (!st.hasMinMax()) {
					yield Double.NaN;
				}
				if (st.max() == st.min()) {
					yield ((op == DecimalBoundaryFolder.CmpOp.GT) ? (st.min() > rhs) : (st.min() >= rhs)) ? 1.0 : 0.0;
				}
				yield clamp01((st.max() - rhs) / (st.max() - st.min()));
			}
		};
	}

	static double estimateBetweenSelectivity(AttrStats st, double lo, double hi, boolean isCC) {
		if (st == null || !st.hasMinMax() || !Double.isFinite(lo) || !Double.isFinite(hi)) {
			return Double.NaN;
		}
		if (lo > hi) {
			return 0.0;
		}
		if (st.max() == st.min()) {
			return (st.min() >= lo && (isCC ? st.min() <= hi : st.min() < hi)) ? 1.0 : 0.0;
		}
		double cLo = Math.max(st.min(), Math.min(st.max(), lo));
		double cHi = Math.max(st.min(), Math.min(st.max(), hi));
		return clamp01((cHi - cLo) / (st.max() - st.min()));
	}

	private ImpScmCompiler() {
	}

	public record CompileResult(ImpulseImpbContainer container, Map<String, Integer> paramNameToId,
			List<String> outputNames, List<OutputColumnMeta> outputSchema, int primaryDomainId, int finalFReg) {

		public CompileResult(ImpulseImpbContainer container, Map<String, Integer> paramNameToId,
				List<String> outputNames, List<OutputColumnMeta> outputSchema, int primaryDomainId) {
			this(container, paramNameToId, outputNames, outputSchema, primaryDomainId, -1);
		}

		public CompileResult(ImpulseImpbContainer container, Map<String, Integer> paramNameToId,
				List<String> outputNames, List<OutputColumnMeta> outputSchema) {
			this(container, paramNameToId, outputNames, outputSchema, 0, -1);
		}

		public CompileResult(ImpulseImpbContainer container, Map<String, Integer> paramNameToId,
				List<String> outputNames) {
			this(container, paramNameToId, outputNames,
					outputNames.stream().map(n -> OutputColumnMeta.of(n, "UNKNOWN")).toList(), 0, -1);
		}

		public long[] codeWords() {
			return container.codeWords;
		}

		public byte[] impbBytes() {
			return container.rawBytes;
		}
	}

	private enum Kind {
		SYMBOL, KEYWORD, PARAM, STRING, INT, FLOAT, BOOL, NULL, LIST
	}

	private static final class SExpr {
		final Kind kind;
		final String text;
		final long iVal;
		final double fVal;
		final boolean bVal;
		final List<SExpr> elems;

		SExpr(Kind k, String t, long iv, double fv, boolean bv, List<SExpr> el) {
			this.kind = k;
			this.text = t;
			this.iVal = iv;
			this.fVal = fv;
			this.bVal = bv;
			this.elems = el;
		}
	}

	private static final class Parser {
		private static final int MAX_PARSE_DEPTH = 2048;
		final String src;
		int pos = 0;
		int depth = 0;

		Parser(String src) {
			this.src = src;
		}

		void expectEof() {
			skipWs();
			if (pos < src.length()) {
				throw new IllegalArgumentException("PARSE_ERROR: unexpected trailing input at position " + pos);
			}
		}

		void skipWs() {
			while (pos < src.length()) {
				char c = src.charAt(pos);
				if (Character.isWhitespace(c)) {
					pos++;
				} else if (c == ';') {
					while (pos < src.length() && src.charAt(pos) != '\n')
						pos++;
				} else {
					break;
				}
			}
		}

		SExpr parseOne() {
			if (depth >= MAX_PARSE_DEPTH) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: nesting depth exceeds maximum (" + MAX_PARSE_DEPTH + ")");
			}
			skipWs();
			if (pos >= src.length())
				throw new IllegalArgumentException("PARSE_ERROR: unexpected EOF");
			char c = src.charAt(pos);
			if (c == '(' || c == '[') {
				char close = (c == '(') ? ')' : ']';
				pos++;
				depth++;
				try {
					List<SExpr> elems = new ArrayList<>();
					while (true) {
						skipWs();
						if (pos >= src.length())
							throw new IllegalArgumentException("PARSE_ERROR: unterminated list");
						if (src.charAt(pos) == close) {
							pos++;
							break;
						}
						elems.add(parseOne());
					}
					return new SExpr(Kind.LIST, "", 0, 0, false, elems);
				} finally {
					depth--;
				}
			}
			if (c == '"') {
				pos++;
				StringBuilder sb = new StringBuilder();
				while (pos < src.length() && src.charAt(pos) != '"') {
					if (src.charAt(pos) == '\\' && pos + 1 < src.length()) {
						pos++;
						char esc = src.charAt(pos++);
						if (esc == 'n')
							sb.append('\n');
						else if (esc == 't')
							sb.append('\t');
						else if (esc == 'r')
							sb.append('\r');
						else if (esc == '0')
							sb.append('\0');
						else
							sb.append(esc);
					} else {
						sb.append(src.charAt(pos++));
					}
				}
				if (pos >= src.length() || src.charAt(pos) != '"')
					throw new IllegalArgumentException("PARSE_ERROR: unterminated string");
				pos++;
				return new SExpr(Kind.STRING, sb.toString(), 0, 0, false, List.of());
			}
			int start = pos;
			while (pos < src.length()) {
				char ch = src.charAt(pos);
				if (Character.isWhitespace(ch) || ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == ';')
					break;
				pos++;
			}
			String tok = src.substring(start, pos);
			if ("#t".equals(tok) || "true".equals(tok))
				return new SExpr(Kind.BOOL, tok, 0, 0, true, List.of());
			if ("#f".equals(tok) || "false".equals(tok))
				return new SExpr(Kind.BOOL, tok, 0, 0, false, List.of());
			if ("null".equals(tok))
				return new SExpr(Kind.NULL, tok, 0, 0, false, List.of());
			if (tok.startsWith(":"))
				return new SExpr(Kind.KEYWORD, tok, 0, 0, false, List.of());
			if (tok.startsWith("$"))
				return new SExpr(Kind.PARAM, tok, 0, 0, false, List.of());
			if (Character.isDigit(tok.charAt(0))
					|| (tok.length() > 1 && tok.charAt(0) == '-' && Character.isDigit(tok.charAt(1)))) {
				if (tok.indexOf('.') >= 0 || tok.indexOf('e') >= 0 || tok.indexOf('E') >= 0) {
					return new SExpr(Kind.FLOAT, tok, 0, Double.parseDouble(tok), false, List.of());
				}
				return new SExpr(Kind.INT, tok, Long.parseLong(tok), 0, false, List.of());
			}
			return new SExpr(Kind.SYMBOL, tok, 0, 0, false, List.of());
		}
	}

	private enum ValBank {
		SCALAR_I64, SCALAR_U64, SCALAR_F64, SCALAR_BOOL, SCALAR_STR, SCALAR_DECIMAL, FRONTIER, LANE_FRONTIER, VEC_I64, VEC_U64, VEC_F64, VEC_BOOL, VEC_STR, VEC_DECIMAL;

		boolean isScalar() {
			return switch (this) {
				case SCALAR_I64, SCALAR_U64, SCALAR_F64, SCALAR_BOOL, SCALAR_STR, SCALAR_DECIMAL -> true;
				default -> false;
			};
		}

		boolean isVec() {
			return switch (this) {
				case VEC_I64, VEC_U64, VEC_F64, VEC_BOOL, VEC_STR, VEC_DECIMAL -> true;
				default -> false;
			};
		}

		boolean isAnyFrontier() {
			return this == FRONTIER || this == LANE_FRONTIER;
		}

		boolean isDecimal() {
			return this == SCALAR_DECIMAL || this == VEC_DECIMAL;
		}

		boolean isInt() {
			return this == SCALAR_I64 || this == SCALAR_U64 || this == VEC_I64 || this == VEC_U64;
		}

		boolean isFloat() {
			return this == SCALAR_F64 || this == VEC_F64;
		}

		boolean isStr() {
			return this == SCALAR_STR || this == VEC_STR;
		}

		boolean isBool() {
			return this == SCALAR_BOOL || this == VEC_BOOL;
		}
	}

	private record TypedVal(ValBank bank, int reg, int domId, int precision, int scale, boolean isConst, long constVal,
			boolean knownEmpty, boolean isDomainAll, boolean isNullLit, boolean isSpilled, int spillSlot,
			boolean isLazyParam, int lazyParamId, int lazyParamTag) {

		TypedVal(ValBank bank, int reg, int domId, int precision, int scale, boolean isConst, long constVal,
				boolean knownEmpty, boolean isDomainAll, boolean isNullLit) {
			this(bank, reg, domId, precision, scale, isConst, constVal, knownEmpty, isDomainAll, isNullLit, false, 0,
					false, -1, 0);
		}

		TypedVal asSpilled(int slot) {
			return new TypedVal(bank, -1, domId, precision, scale, isConst, constVal, knownEmpty, isDomainAll,
					isNullLit, true, slot, false, -1, 0);
		}

		TypedVal asReloaded(int newReg) {
			return new TypedVal(bank, newReg, domId, precision, scale, isConst, constVal, knownEmpty, isDomainAll,
					isNullLit, false, 0, false, -1, 0);
		}

		TypedVal asLoadedLazyParam(int newReg) {
			return new TypedVal(bank, newReg, domId, precision, scale, isConst, constVal, knownEmpty, isDomainAll,
					isNullLit, false, 0, false, -1, 0);
		}

		static TypedVal scalar(ValBank bank, int reg) {
			return new TypedVal(bank, reg, 0xFFFF, 0, 0, false, 0L, false, false, false);
		}

		static TypedVal nullLit(int reg) {
			return new TypedVal(ValBank.SCALAR_I64, reg, 0xFFFF, 0, 0, false, 0L, false, false, true);
		}

		static TypedVal scalarWithDom(ValBank bank, int reg, int domId) {
			return new TypedVal(bank, reg, domId, 0, 0, false, 0L, false, false, false);
		}

		static TypedVal constInt(int reg, long val) {
			return new TypedVal(ValBank.SCALAR_I64, reg, 0xFFFF, 0, 0, true, val, false, false, false);
		}

		static TypedVal constFloat(int reg, double val) {
			return new TypedVal(ValBank.SCALAR_F64, reg, 0xFFFF, 0, 0, true, Double.doubleToRawLongBits(val), false,
					false, false);
		}

		static TypedVal constBool(int reg, boolean val) {
			return new TypedVal(ValBank.SCALAR_BOOL, reg, 0xFFFF, 0, 0, true, val ? 1L : 0L, false, false, false);
		}

		static TypedVal decimal(int reg, int precision, int scale) {
			return new TypedVal(ValBank.SCALAR_DECIMAL, reg, 0xFFFF, precision, scale, false, 0L, false, false, false);
		}

		static TypedVal constDecimal(int reg, int precision, int scale, long unscaled) {
			return new TypedVal(ValBank.SCALAR_DECIMAL, reg, 0xFFFF, precision, scale, true, unscaled, false, false,
					false);
		}

		static TypedVal frontier(int reg, int domId) {
			return new TypedVal(ValBank.FRONTIER, reg, domId, 0, 0, false, 0L, false, false, false);
		}

		static TypedVal laneFrontier(int reg, int domId) {
			return new TypedVal(ValBank.LANE_FRONTIER, reg, domId, 0, 0, false, 0L, false, false, false);
		}

		static TypedVal domainAllFrontier(int reg, int domId) {
			return new TypedVal(ValBank.FRONTIER, reg, domId, 0, 0, false, 0L, false, true, false);
		}

		static TypedVal emptyFrontier(int reg, int domId) {
			return new TypedVal(ValBank.FRONTIER, reg, domId, 0, 0, false, 0L, true, false, false);
		}

		static TypedVal vec(ValBank bank, int reg, int domId) {
			return new TypedVal(bank, reg, domId, 0, 0, false, 0L, false, false, false);
		}

		static TypedVal vecDecimal(int reg, int domId, int precision, int scale) {
			return new TypedVal(ValBank.VEC_DECIMAL, reg, domId, precision, scale, false, 0L, false, false, false);
		}

		static TypedVal lazyVecParam(ValBank bank, int domId, int pid, int vtag) {
			return new TypedVal(bank, -1, domId, 0, 0, false, 0L, false, false, false, false, 0, true, pid, vtag);
		}

		static TypedVal lazyVecDecimalParam(int domId, int precision, int scale, int pid, int vtag) {
			return new TypedVal(ValBank.VEC_DECIMAL, -1, domId, precision, scale, false, 0L, false, false, false, false,
					0, true, pid, vtag);
		}

		OutputColumnMeta toOutputMeta(String name) {
			if (bank.isDecimal()) {
				return OutputColumnMeta.decimal(name, precision, scale);
			}
			String ty = switch (bank) {
				case SCALAR_I64, VEC_I64 -> "I64";
				case SCALAR_U64, VEC_U64 -> "U64";
				case SCALAR_F64, VEC_F64 -> "F64";
				case SCALAR_BOOL, VEC_BOOL -> "BOOL";
				case SCALAR_STR, VEC_STR -> "STR";
				case FRONTIER -> "FRONTIER";
				case LANE_FRONTIER -> "LANE_FRONTIER";
				default -> "UNKNOWN";
			};
			return OutputColumnMeta.of(name, ty);
		}
	}

	private record RelInfo(int relId, int srcDom, int tgtDom, String name, boolean hasCsr, boolean hasCsc) {
	}

	private record AttrInfo(int attrId, byte typeCode, int precision, int scale, boolean nullable) {
		boolean isDecimal() {
			return typeCode == TYPE_CODE_DECIMAL64 || typeCode == TYPE_CODE_DECIMAL64_NULLABLE;
		}

		boolean isNullable() {
			return nullable || (typeCode & 0x80) != 0;
		}
	}

	private record TypeSpec(ValBank scalarBank, int precision, int scale) {
	}

	private static final class MorselScope {
		final RelInfo rel;
		final boolean isRev;
		final String srcVar;
		final String tgtVar;
		final String edgeVar;
		int predReg = -1;
		int nextMorselF = 9; // F8=active-lane mask, F9..F15=morsel-private scratch
		int nextMorselV = 12; // V8=rel.src, V9=rel.tgt, V10=edge, V11=pred, V12..V15=temps
		final Map<SExpr, TypedVal> hoistedConsts = new IdentityHashMap<>();
		final ProgramBuilder hoistedB = new ProgramBuilder();

		MorselScope(RelInfo rel, boolean isRev, String srcVar, String tgtVar, String edgeVar) {
			this.rel = rel;
			this.isRev = isRev;
			this.srcVar = srcVar;
			this.tgtVar = tgtVar;
			this.edgeVar = edgeVar;
		}

		/**
		 * Cursor V-register for a lambda parameter name (accounts for :rev swapping
		 * V8/V9).
		 */
		int cursorReg(String sym) {
			if (sym.equals(srcVar)) {
				return isRev ? 9 : 8;
			}
			if (sym.equals(tgtVar)) {
				return isRev ? 8 : 9;
			}
			return -1;
		}

		/** Domain ID for a lambda parameter name (accounts for :rev). */
		int cursorDom(String sym) {
			if (sym.equals(srcVar)) {
				return isRev ? rel.tgtDom : rel.srcDom;
			}
			if (sym.equals(tgtVar)) {
				return isRev ? rel.srcDom : rel.tgtDom;
			}
			return -1;
		}

		int outDom() {
			return isRev ? rel.srcDom : rel.tgtDom;
		}

		int allocTempV(int pinnedVMask, boolean reuse) {
			if (!reuse) {
				if (nextMorselV > 15) {
					throw new IllegalStateException("REGISTER_EXHAUSTION: morsel V12..V15");
				}
				return nextMorselV++;
			}
			for (int attempt = 0; attempt < 4; attempt++) {
				int r = nextMorselV++;
				if (nextMorselV > 15) {
					nextMorselV = 12;
				}
				if ((pinnedVMask & (1 << r)) != 0) {
					continue;
				}
				return r;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: morsel V12..V15");
		}
	}

	private static final class Ctx {
		final ImpulseGraphSnapshot snap;
		final long optFlags;
		final ProgramBuilder b = new ProgramBuilder();
		int nextR = 0, nextF = 0, nextV = 0;
		int nextParamId = 0, outputSlot = 0;
		int pinnedRMask = 0;
		int pinnedFMask = 0;
		int pinnedVMask = 0;
		int mutatedFrontierMask = 0;
		final int[] envRefR = new int[16];
		final int[] envRefF = new int[16];
		final int[] envRefV = new int[16];
		Map<String, TypedVal> env = new HashMap<>();
		final Map<String, Integer> paramMap = new LinkedHashMap<>();
		final Map<String, String> declaredParamTypes = new LinkedHashMap<>();
		final List<String> outputNames = new ArrayList<>();
		final List<OutputColumnMeta> outputSchema = new ArrayList<>();
		int primaryDomainId = -1;
		MorselScope morsel = null;
		String nodeFilterVar = null;
		int nodeFilterDom = -1;
		private ImpulseWorkspace foldWs;

		Ctx(ImpulseGraphSnapshot snap, long optFlags) {
			this.snap = snap;
			this.optFlags = optFlags;
		}

		boolean hasOpt(long flag) {
			return (optFlags & flag) != 0L;
		}

		ProgramBuilder scalarB() {
			return (morsel != null) ? morsel.hoistedB : b;
		}

		void pinHoistedR(int r) {
			if (morsel != null && r >= 0 && r < 16) {
				pinnedRMask |= (1 << r);
			}
		}

		ImpulseWorkspace foldWs() {
			if (foldWs == null) {
				foldWs = new ImpulseWorkspace(64);
			}
			return foldWs;
		}

		void retainEnv(TypedVal v) {
			if (v == null || v.reg < 0 || v.reg >= 16) {
				return;
			}
			if (v.bank.isScalar()) {
				envRefR[v.reg]++;
			} else if (v.bank.isAnyFrontier()) {
				envRefF[v.reg]++;
			} else if (v.bank.isVec()) {
				envRefV[v.reg]++;
			}
		}

		void releaseEnv(TypedVal v) {
			if (v == null || v.reg < 0 || v.reg >= 16) {
				return;
			}
			if (v.bank.isScalar() && envRefR[v.reg] > 0) {
				envRefR[v.reg]--;
			} else if (v.bank.isAnyFrontier() && envRefF[v.reg] > 0) {
				envRefF[v.reg]--;
			} else if (v.bank.isVec() && envRefV[v.reg] > 0) {
				envRefV[v.reg]--;
			}
		}

		int liveRMask() {
			int mask = pinnedRMask;
			for (int r = 0; r < 16; r++) {
				if (envRefR[r] > 0) {
					mask |= (1 << r);
				}
			}
			return mask;
		}

		int liveFMask() {
			int mask = pinnedFMask;
			for (int f = 0; f < 16; f++) {
				if (envRefF[f] > 0) {
					mask |= (1 << f);
				}
			}
			return mask;
		}

		int liveVMask() {
			int mask = pinnedVMask;
			for (int v = 0; v < 16; v++) {
				if (envRefV[v] > 0) {
					mask |= (1 << v);
				}
			}
			return mask;
		}

		int usedSpillMask = 0;
		boolean inTailPos = false;
		final Deque<Map<String, TypedVal>> enclosingSavedEnvs = new ArrayDeque<>();

		int allocSpillSlot() {
			for (int s = 0; s < 16; s++) {
				if ((usedSpillMask & (1 << s)) == 0) {
					usedSpillMask |= (1 << s);
					return s;
				}
			}
			return -1;
		}

		void freeSpillSlot(int s) {
			if (s >= 0 && s < 16) {
				usedSpillMask &= ~(1 << s);
			}
		}

		void freeSpillIfUnreferenced(int slot) {
			if (slot < 0 || slot >= 16) {
				return;
			}
			for (TypedVal tv : env.values()) {
				if (tv != null && tv.isSpilled && tv.spillSlot == slot) {
					return;
				}
			}
			for (Map<String, TypedVal> savedEnv : enclosingSavedEnvs) {
				for (TypedVal tv : savedEnv.values()) {
					if (tv != null && tv.isSpilled && tv.spillSlot == slot) {
						return;
					}
				}
			}
			freeSpillSlot(slot);
		}

		int spillOneEnvVar(int bankKind) {
			if (morsel != null) {
				return -1;
			}
			int pinned = (bankKind == 0) ? pinnedRMask : (bankKind == 1) ? pinnedFMask : pinnedVMask;
			int victimReg = -1;
			for (TypedVal tv : env.values()) {
				if (tv == null || tv.isSpilled || tv.reg < 0 || tv.reg >= 16) {
					continue;
				}
				boolean match = (bankKind == 0)
						? tv.bank.isScalar()
						: (bankKind == 1) ? tv.bank.isAnyFrontier() : tv.bank.isVec();
				if (!match) {
					continue;
				}
				if ((pinned & (1 << tv.reg)) != 0) {
					continue;
				}
				victimReg = tv.reg;
				break;
			}
			if (victimReg < 0) {
				return -1;
			}
			int slot = allocSpillSlot();
			if (slot < 0) {
				return -1;
			}
			b.emitU16(ImpulseIsaTables.OP_SPILL, bankKind, 0, 0, victimReg, 0, 0, slot, 0);
			for (Map.Entry<String, TypedVal> entry : env.entrySet()) {
				TypedVal tv = entry.getValue();
				if (tv == null || tv.isSpilled || tv.reg != victimReg) {
					continue;
				}
				boolean match = (bankKind == 0)
						? tv.bank.isScalar()
						: (bankKind == 1) ? tv.bank.isAnyFrontier() : tv.bank.isVec();
				if (match) {
					releaseEnv(tv);
					entry.setValue(tv.asSpilled(slot));
				}
			}
			for (Map<String, TypedVal> savedEnv : enclosingSavedEnvs) {
				for (Map.Entry<String, TypedVal> entry : savedEnv.entrySet()) {
					TypedVal tv = entry.getValue();
					if (tv == null || tv.isSpilled || tv.reg != victimReg) {
						continue;
					}
					boolean match = (bankKind == 0)
							? tv.bank.isScalar()
							: (bankKind == 1) ? tv.bank.isAnyFrontier() : tv.bank.isVec();
					if (match) {
						entry.setValue(tv.asSpilled(slot));
					}
				}
			}
			if (bankKind == 0) {
				envRefR[victimReg] = 0;
			} else if (bankKind == 1) {
				envRefF[victimReg] = 0;
			} else {
				envRefV[victimReg] = 0;
			}
			return victimReg;
		}

		int allocR() {
			if (!hasOpt(OPT_REGISTER_REUSE)) {
				if (nextR >= 16) {
					throw new IllegalStateException("REGISTER_EXHAUSTION: R0..R15");
				}
				return nextR++;
			}
			int live = liveRMask();
			for (int r = 0; r < 16; r++) {
				if ((live & (1 << r)) == 0) {
					return r;
				}
			}
			int spilled = spillOneEnvVar(0);
			if (spilled >= 0) {
				return spilled;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: R0..R15");
		}

		int allocF() {
			if (!hasOpt(OPT_REGISTER_REUSE)) {
				if (morsel != null) {
					if (morsel.nextMorselF >= 16) {
						throw new IllegalStateException("REGISTER_EXHAUSTION: morsel F9..F15");
					}
					int f = morsel.nextMorselF++;
					mutatedFrontierMask &= ~(1 << f);
					return f;
				}
				if (nextF >= 16) {
					throw new IllegalStateException("REGISTER_EXHAUSTION: F0..F15");
				}
				int f = nextF++;
				mutatedFrontierMask &= ~(1 << f);
				return f;
			}
			int live = liveFMask();
			if (morsel != null) {
				// F8 is the VM morsel active-lane mask; F9..F15 are morsel-private frontier
				// scratch registers. Prefer F9..F15 not in outer env, then any unpinned
				// F9..F15 (live outer F8..F15 are spilled/reloaded across edge-stream).
				for (int f = 9; f < 16; f++) {
					if ((live & (1 << f)) == 0) {
						mutatedFrontierMask &= ~(1 << f);
						return f;
					}
				}
				for (int f = 9; f < 16; f++) {
					if ((pinnedFMask & (1 << f)) == 0) {
						mutatedFrontierMask &= ~(1 << f);
						return f;
					}
				}
				throw new IllegalStateException("REGISTER_EXHAUSTION: morsel F9..F15");
			}
			for (int f = 0; f < 16; f++) {
				if ((live & (1 << f)) == 0) {
					mutatedFrontierMask &= ~(1 << f);
					return f;
				}
			}
			int spilled = spillOneEnvVar(1);
			if (spilled >= 0) {
				mutatedFrontierMask &= ~(1 << spilled);
				return spilled;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: F0..F15");
		}

		int allocV() {
			if (morsel != null) {
				return morsel.allocTempV(liveVMask(), hasOpt(OPT_REGISTER_REUSE));
			}
			if (!hasOpt(OPT_REGISTER_REUSE)) {
				if (nextV >= 16) {
					throw new IllegalStateException("REGISTER_EXHAUSTION: V0..V15");
				}
				return nextV++;
			}
			int live = liveVMask();
			for (int v = 0; v < 16; v++) {
				if ((live & (1 << v)) == 0) {
					return v;
				}
			}
			int spilled = spillOneEnvVar(2);
			if (spilled >= 0) {
				return spilled;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: V0..V15");
		}

		int pinR(TypedVal v) {
			int prev = pinnedRMask;
			if (v != null && v.bank.isScalar() && v.reg >= 0 && v.reg < 16) {
				pinnedRMask |= (1 << v.reg);
			}
			return prev;
		}

		int pinF(TypedVal v) {
			int prev = pinnedFMask;
			if (v != null && v.bank.isAnyFrontier() && v.reg >= 0 && v.reg < 16) {
				pinnedFMask |= (1 << v.reg);
			}
			return prev;
		}

		int pinV(TypedVal v) {
			int prev = pinnedVMask;
			if (v != null && v.bank.isVec() && v.reg >= 0 && v.reg < 16) {
				pinnedVMask |= (1 << v.reg);
			}
			return prev;
		}

		int allocPinnedR() {
			int r = allocR();
			pinnedRMask |= (1 << r);
			return r;
		}

		int allocPinnedF() {
			int f = allocF();
			pinnedFMask |= (1 << f);
			return f;
		}

		int allocPinnedV() {
			int v = allocV();
			pinnedVMask |= (1 << v);
			return v;
		}

		int allocDstR(TypedVal t1, TypedVal t2, int outerSavedR) {
			if (!hasOpt(OPT_REGISTER_REUSE)) {
				return allocR();
			}
			int live = liveRMask();
			if (t1 != null && t1.bank.isScalar() && t1.reg >= 0 && t1.reg < 16) {
				live |= (1 << t1.reg);
			}
			if (t2 != null && t2.bank.isScalar() && t2.reg >= 0 && t2.reg < 16) {
				live |= (1 << t2.reg);
			}
			for (int r = 0; r < 16; r++) {
				if ((live & (1 << r)) == 0) {
					return r;
				}
			}
			if (t1 != null && t1.bank.isScalar() && t1.reg >= 0 && t1.reg < 16 && (outerSavedR & (1 << t1.reg)) == 0
					&& envRefR[t1.reg] == 0) {
				return t1.reg;
			}
			if (t2 != null && t2.bank.isScalar() && t2.reg >= 0 && t2.reg < 16 && (outerSavedR & (1 << t2.reg)) == 0
					&& envRefR[t2.reg] == 0) {
				return t2.reg;
			}
			int spilled = spillOneEnvVar(0);
			if (spilled >= 0) {
				return spilled;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: R0..R15");
		}

		/**
		 * Allocates a destination vector register, allowing safe in-place reuse of a
		 * non-env, non-outer-pinned temporary operand register when all V0..V7 (or
		 * morsel V12..V15) slots are occupied (VM vector ops read inputs before writing
		 * {@code ws.vVectors[dst]}).
		 */
		int allocDstV(TypedVal t1, TypedVal t2, int outerSavedV) {
			if (!hasOpt(OPT_REGISTER_REUSE)) {
				return allocV();
			}
			if (morsel != null) {
				int live = liveVMask();
				if (t1 != null && t1.bank.isVec() && t1.reg >= 12 && t1.reg <= 15) {
					live |= (1 << t1.reg);
				}
				if (t2 != null && t2.bank.isVec() && t2.reg >= 12 && t2.reg <= 15) {
					live |= (1 << t2.reg);
				}
				for (int attempt = 0; attempt < 4; attempt++) {
					int r = morsel.nextMorselV++;
					if (morsel.nextMorselV > 15) {
						morsel.nextMorselV = 12;
					}
					if ((live & (1 << r)) != 0) {
						continue;
					}
					return r;
				}
				if (t1 != null && t1.bank.isVec() && t1.reg >= 12 && t1.reg <= 15 && (outerSavedV & (1 << t1.reg)) == 0
						&& envRefV[t1.reg] == 0) {
					return t1.reg;
				}
				if (t2 != null && t2.bank.isVec() && t2.reg >= 12 && t2.reg <= 15 && (outerSavedV & (1 << t2.reg)) == 0
						&& envRefV[t2.reg] == 0) {
					return t2.reg;
				}
				throw new IllegalStateException("REGISTER_EXHAUSTION: morsel V12..V15");
			}
			int live = liveVMask();
			if (t1 != null && t1.bank.isVec() && t1.reg >= 0 && t1.reg < 16) {
				live |= (1 << t1.reg);
			}
			if (t2 != null && t2.bank.isVec() && t2.reg >= 0 && t2.reg < 16) {
				live |= (1 << t2.reg);
			}
			for (int v = 0; v < 16; v++) {
				if ((live & (1 << v)) == 0) {
					return v;
				}
			}
			if (t1 != null && t1.bank.isVec() && t1.reg >= 0 && t1.reg < 16 && (outerSavedV & (1 << t1.reg)) == 0
					&& envRefV[t1.reg] == 0) {
				return t1.reg;
			}
			if (t2 != null && t2.bank.isVec() && t2.reg >= 0 && t2.reg < 16 && (outerSavedV & (1 << t2.reg)) == 0
					&& envRefV[t2.reg] == 0) {
				return t2.reg;
			}
			int spilled = spillOneEnvVar(2);
			if (spilled >= 0) {
				return spilled;
			}
			throw new IllegalStateException("REGISTER_EXHAUSTION: V0..V15");
		}

		int resolveDomain(String name) {
			if (snap == null)
				return 0;
			if (snap instanceof GraphSnapshot gs) {
				BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(name);
				if (ld != null)
					return ld.domainId();
			}
			java.util.Set<String> domainNames = snap.getDomainNames();
			if (domainNames == null || domainNames.isEmpty()) {
				return 0;
			}
			int idx = 0;
			for (String dn : domainNames) {
				if (dn.equals(name))
					return idx;
				idx++;
			}
			throw new IllegalArgumentException("UNKNOWN_SCHEMA_ENTITY: unknown domain '" + name + "'");
		}

		String resolveDomainName(int domId) {
			if (snap instanceof GraphSnapshot gs) {
				BinarySnapshotLoader.LoadedDomain direct = gs.getDomain(domId);
				if (direct != null) {
					return direct.name();
				}
				for (String dn : gs.getDomainNames()) {
					BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(dn);
					if (ld != null && ld.domainId() == domId) {
						return dn;
					}
				}
			}
			if (snap != null && snap.getDomainNames() != null) {
				int idx = 0;
				for (String dn : snap.getDomainNames()) {
					if (idx == domId)
						return dn;
					idx++;
				}
			}
			return null;
		}

		RelInfo resolveRel(String name) {
			if (snap == null)
				return new RelInfo(0, 0, 0, name, true, true);
			RelationSnapshot rs = snap.getRelationSnapshot(name);
			if (rs == null) {
				throw new IllegalArgumentException("UNKNOWN_SCHEMA_ENTITY: unknown relation '" + name + "'");
			}
			int rid = rs.getRelationId() >= 0 ? rs.getRelationId() : 0;
			boolean hasCsr = true;
			boolean hasCsc = true;
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				hasCsr = csrRel.hasCsr();
				hasCsc = csrRel.hasCsc();
			}
			return new RelInfo(rid, rs.getSrcDomainId(), rs.getTgtDomainId(), name, hasCsr, hasCsc);
		}

		void validateWalkTopology(RelInfo rel, String dir) {
			if (":fwd".equals(dir)) {
				if (!rel.hasCsr) {
					throw new IllegalArgumentException(
							"MISSING_TOPOLOGY: relation '" + rel.name + "' does not have forward CSR topology");
				}
			} else if (":rev".equals(dir)) {
				if (!rel.hasCsc) {
					throw new IllegalArgumentException(
							"MISSING_TOPOLOGY: relation '" + rel.name + "' does not have reverse CSC topology");
				}
			} else if (":both".equals(dir)) {
				if (!rel.hasCsr || !rel.hasCsc) {
					throw new IllegalArgumentException(
							"MISSING_TOPOLOGY: relation '" + rel.name + "' requires both CSR and CSC for :both walk");
				}
			} else {
				throw new IllegalArgumentException(
						"PARSE_ERROR: unknown walk direction '" + dir + "' (expected :fwd, :rev, or :both)");
			}
		}

		AttrInfo resolveNodeAttr(int domId, String attrName) {
			if (snap instanceof GraphSnapshot gs) {
				BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domId);
				if (ld == null) {
					String domName = resolveDomainName(domId);
					if (domName != null) {
						ld = gs.getDomain(domName);
					}
				}
				if (ld != null) {
					int idx = ld.getAttributeIndex(attrName);
					if (idx >= 0) {
						BinarySnapshotLoader.LoadedAttribute la = ld.getAttribute(idx);
						return new AttrInfo(idx, la.typeCode(), la.precision(), la.scale(), la.isNullable());
					}
				}
			}
			throw new IllegalArgumentException(
					"UNKNOWN_SCHEMA_ENTITY: unknown node attribute '" + attrName + "' on domain " + domId);
		}

		AttrInfo resolveEdgeAttr(String relName, String attrName) {
			if (snap != null) {
				RelationSnapshot rs = snap.getRelationSnapshot(relName);
				if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
					List<BinarySnapshotLoader.LoadedAttribute> attrs = csrRel.getLoadedAttributes();
					for (int i = 0; i < attrs.size(); i++) {
						BinarySnapshotLoader.LoadedAttribute la = attrs.get(i);
						if (la.name().equals(attrName)) {
							return new AttrInfo(i, la.typeCode(), la.precision(), la.scale(), la.isNullable());
						}
					}
					if (attrs.isEmpty()) {
						int idx = csrRel.findAttributeIndex(attrName);
						if (idx >= 0) {
							byte tc = csrRel.getAttributeTypeCode(idx);
							if ((tc & 0x7F) == TYPE_CODE_DECIMAL64) {
								throw new IllegalArgumentException(
										"UNKNOWN_SCHEMA_ENTITY: missing DECIMAL(P, S) metadata for edge attribute '"
												+ attrName + "' on relation '" + relName + "'");
							}
							byte resolvedTc = tc != 0 ? tc : (byte) 0x07;
							return new AttrInfo(idx, resolvedTc, 0, 0, (resolvedTc & 0x80) != 0);
						}
					}
				}
			}
			throw new IllegalArgumentException(
					"UNKNOWN_SCHEMA_ENTITY: unknown edge attribute '" + attrName + "' on relation '" + relName + "'");
		}

		ValBank attrTypeToVecBank(AttrInfo ai) {
			if (ai.isDecimal()) {
				return ValBank.VEC_DECIMAL;
			}
			int base = ai.typeCode & 0x7F;
			return switch (base) {
				case 0x05, 0x06, 0x07 -> ValBank.VEC_F64; // F16, F32, F64
				case 0x09, 0x0F -> ValBank.VEC_BOOL; // BOOL
				case 0x0A, 0x0B -> ValBank.VEC_STR; // STRING / VAR_STRING
				case 0x08, 0x11, 0x12, 0x13, 0x14 -> ValBank.VEC_U64; // UINT*
				default -> ValBank.VEC_I64;
			};
		}

		private static void requireArity(SExpr e, int exact, String form) {
			if (e.elems.size() != exact) {
				throw new IllegalArgumentException("PARSE_ERROR: " + form + " expects " + (exact - 1)
						+ " argument(s), got " + (e.elems.size() - 1));
			}
		}

		private static void requireMinArity(SExpr e, int min, String form) {
			if (e.elems.size() < min) {
				throw new IllegalArgumentException("PARSE_ERROR: " + form + " expects at least " + (min - 1)
						+ " argument(s), got " + (e.elems.size() - 1));
			}
		}

		private static void requireArityRange(SExpr e, int min, int max, String form) {
			if (e.elems.size() < min || e.elems.size() > max) {
				throw new IllegalArgumentException("PARSE_ERROR: " + form + " expects " + (min - 1) + ".." + (max - 1)
						+ " argument(s), got " + (e.elems.size() - 1));
			}
		}

		private static String requireString(SExpr node, String ctx) {
			if (node.kind != Kind.STRING) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: " + ctx + " requires string literal, got " + node.kind);
			}
			return node.text;
		}

		private static String requireKeyword(SExpr node, String ctx) {
			if (node.kind != Kind.KEYWORD) {
				throw new IllegalArgumentException("PARSE_ERROR: " + ctx + " requires keyword, got " + node.kind);
			}
			return node.text;
		}

		private static long requireInt(SExpr node, String ctx) {
			if (node.kind != Kind.INT) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: " + ctx + " requires integer literal, got " + node.kind);
			}
			return node.iVal;
		}

		private static int requireU16(long v, String ctx) {
			if (v < 0L || v > 65535L) {
				throw new IllegalArgumentException("PARSE_ERROR: " + ctx + " must be in [0, 65535], got " + v);
			}
			return (int) v;
		}

		/**
		 * Converts a scalar signed or unsigned 64-bit integer register to an IEEE 754
		 * {@code f64} register. For {@code SCALAR_U64}, performs exact unsigned
		 * 64-bit-to-f64 conversion (preserving values {@code >= 2^63}).
		 */
		private int emitScalarIntToF64(TypedVal v) {
			if (v.bank == ValBank.SCALAR_I64) {
				int dst = allocR();
				b.emit(ImpulseIsaTables.OP_SCALAR_FP_ALU, ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_I64_TO_F64, 0, dst,
						v.reg, 0, 0, 0);
				return dst;
			}
			if (v.isConst) {
				int dst = allocR();
				b.emitLoadConstF64(dst, ImpulseMath.u64ToF64(v.constVal));
				return dst;
			}
			if (morsel != null) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: scalar u64->f64 conversion is not supported inside edge-stream morsels");
			}
			int savedR = pinR(v);
			int savedV = pinnedVMask;
			try {
				int vTmp = allocPinnedV();
				b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_U64,
						ImpulseIsaTables.FLAG_SCALAR_RHS, vTmp, 0, v.reg, 0, 1, 0);
				int vF64 = allocPinnedV();
				b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, vF64, vTmp, 0, 0,
						4, 0);
				int rZero = allocPinnedR();
				b.emitLoadConstI64(rZero, 0L);
				int dst = allocR();
				b.emit(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET, 0, dst, vF64, rZero, 0,
						0);
				return dst;
			} finally {
				pinnedRMask = savedR;
				pinnedVMask = savedV;
			}
		}

		/**
		 * Converts a scalar {@code f64} register to an unsigned 64-bit integer register
		 * with runtime {@code SCALAR_U64} tag (matching {@code OP_VEC_POINT.VEC_CAST}
		 * unsigned clamping semantics across {@code [0, 2^64 - 1]}).
		 */
		private int emitScalarF64ToU64(TypedVal v) {
			if (morsel != null) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: scalar f64->u64 conversion is not supported inside edge-stream morsels");
			}
			int savedR = pinR(v);
			int savedV = pinnedVMask;
			try {
				int vTmp = allocPinnedV();
				b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_F64,
						ImpulseIsaTables.FLAG_SCALAR_RHS, vTmp, 0, v.reg, 0, 1, 0);
				int vU64 = allocPinnedV();
				b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, vU64, vTmp, 0, 0,
						1, 0);
				int rZero = allocPinnedR();
				b.emitLoadConstI64(rZero, 0L);
				int dst = allocR();
				b.emit(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET, 0, dst, vU64, rZero, 0,
						0);
				return dst;
			} finally {
				pinnedRMask = savedR;
				pinnedVMask = savedV;
			}
		}

		/**
		 * Re-tags a scalar integer register to runtime {@code SCALAR_U64} via
		 * {@code a >>> 0} ({@code SUBOP_SCALAR_INT_ALU_SHR_U}, immediate {@code 0}).
		 */
		private int emitScalarRetagU64(int srcReg) {
			int dst = allocR();
			b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_SHR_U, 0, dst, srcReg, 0,
					1, 0);
			return dst;
		}

		/**
		 * Re-tags a scalar integer register to runtime {@code SCALAR_I64} via
		 * {@code a + 0} ({@code SUBOP_SCALAR_INT_ALU_ADD}, immediate {@code 0}).
		 */
		private int emitScalarRetagI64(int srcReg) {
			int dst = allocR();
			b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_ADD, 0, dst, srcReg, 0, 1,
					0);
			return dst;
		}

		TypeSpec parseScalarTypeSpec(SExpr ty) {
			if (ty.kind == Kind.LIST && ty.elems.size() == 3 && "decimal".equals(ty.elems.get(0).text)) {
				if (ty.elems.get(1).kind != Kind.INT || ty.elems.get(2).kind != Kind.INT) {
					throw new IllegalArgumentException("PARSE_ERROR: (decimal P S) requires integer P and S");
				}
				long pRaw = ty.elems.get(1).iVal;
				long sRaw = ty.elems.get(2).iVal;
				if (pRaw < 1L || pRaw > 18L || sRaw < 0L || sRaw > pRaw) {
					throw new IllegalArgumentException("PARSE_ERROR: invalid DECIMAL(" + pRaw + ", " + sRaw + ")");
				}
				int p = (int) pRaw;
				int s = (int) sRaw;
				Decimal64.validatePrecisionScale(p, s);
				return new TypeSpec(ValBank.SCALAR_DECIMAL, p, s);
			}
			if (ty.kind == Kind.SYMBOL) {
				return switch (ty.text) {
					case "i64", "i32" -> new TypeSpec(ValBank.SCALAR_I64, 0, 0);
					case "u64", "u32" -> new TypeSpec(ValBank.SCALAR_U64, 0, 0);
					case "f64", "f32" -> new TypeSpec(ValBank.SCALAR_F64, 0, 0);
					case "bool" -> new TypeSpec(ValBank.SCALAR_BOOL, 0, 0);
					case "str" -> new TypeSpec(ValBank.SCALAR_STR, 0, 0);
					default -> throw new IllegalArgumentException("PARSE_ERROR: unknown type '" + ty.text + "'");
				};
			}
			throw new IllegalArgumentException("PARSE_ERROR: unsupported type expression");
		}

		private TypedVal ensureDecimal(TypedVal v, String opName) {
			if (v.bank.isDecimal()) {
				return v;
			}
			if (v.bank.isInt()) {
				// Exact implicit promotion: INT -> DECIMAL(18, 0)
				if (v.bank.isScalar()) {
					return v.isConst ? TypedVal.constDecimal(v.reg, 18, 0, v.constVal) : TypedVal.decimal(v.reg, 18, 0);
				}
				return TypedVal.vecDecimal(v.reg, v.domId, 18, 0);
			}
			throw new IllegalArgumentException("TYPE_MISMATCH: decimal operator '" + opName
					+ "' does not allow operand of type " + v.bank + "; use (cast ...)");
		}

		private TypedVal rescaleDecimalUp(TypedVal v, int targetScale) {
			int delta = targetScale - v.scale;
			if (delta == 0) {
				return v;
			}
			int newP = Math.min(18, v.precision + delta);
			if (v.bank.isScalar()) {
				ProgramBuilder sb = scalarB();
				if (v.isConst) {
					ImpulseWorkspace fws = foldWs();
					if (ImpulseDecimal64.rescale(v.constVal, delta, 0, fws) == ImpulseIsaTables.IMPULSE_VM_OK) {
						long res = fws.decResult;
						int dst = allocR();
						sb.emitLoadConstI64(dst, res);
						pinHoistedR(dst);
						return TypedVal.constDecimal(dst, newP, targetScale, res);
					}
				}
				int savedPin = pinR(v);
				int dst = allocR();
				pinnedRMask = savedPin;
				sb.emitScalarDecRescale(dst, v.reg, delta, false);
				pinHoistedR(dst);
				return TypedVal.decimal(dst, newP, targetScale);
			}
			int savedPinV = pinV(v);
			int dst = allocV();
			pinnedVMask = savedPinV;
			b.emitVecDecRescale(dst, v.reg, delta, false, 0, 0);
			return TypedVal.vecDecimal(dst, v.domId, newP, targetScale);
		}

		private TypedVal evalDecimalBinary(String head, TypedVal rawLhs, TypedVal rawRhs) {
			int savedPinR = pinR(rawLhs);
			int savedPinV = pinV(rawLhs);
			pinR(rawRhs);
			pinV(rawRhs);
			try {
				TypedVal lhs = ensureDecimal(rawLhs, head);
				TypedVal rhs = ensureDecimal(rawRhs, head);

				boolean lVec = lhs.bank.isVec();
				boolean rVec = rhs.bank.isVec();
				if (lVec && rVec && morsel == null && lhs.domId != rhs.domId && lhs.domId != 0xFFFF
						&& rhs.domId != 0xFFFF) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: vector decimal op domain mismatch");
				}
				int outDom = lVec ? lhs.domId : (rVec ? rhs.domId : 0xFFFF);

				if ("+".equals(head) || "-".equals(head)) {
					int s = Math.max(lhs.scale, rhs.scale);
					int p = Math.min(18, Math.max(lhs.precision - lhs.scale, rhs.precision - rhs.scale) + s + 1);
					if (!lVec && !rVec && lhs.isConst && rhs.isConst) {
						ImpulseWorkspace fws = foldWs();
						long aVal = lhs.constVal;
						long bValConst = rhs.constVal;
						int st = ImpulseIsaTables.IMPULSE_VM_OK;
						int deltaL = s - lhs.scale;
						if (deltaL > 0) {
							st = ImpulseDecimal64.rescale(aVal, deltaL, 0, fws);
							aVal = fws.decResult;
						}
						int deltaR = s - rhs.scale;
						if (st == ImpulseIsaTables.IMPULSE_VM_OK && deltaR > 0) {
							st = ImpulseDecimal64.rescale(bValConst, deltaR, 0, fws);
							bValConst = fws.decResult;
						}
						if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
							st = "+".equals(head)
									? ImpulseDecimal64.addChk(aVal, bValConst, fws)
									: ImpulseDecimal64.subChk(aVal, bValConst, fws);
						}
						if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
							long res = fws.decResult;
							int dst = allocR();
							b.emitLoadConstI64(dst, res);
							return TypedVal.constDecimal(dst, p, s, res);
						}
					}
					TypedVal a = rescaleDecimalUp(lhs, s);
					pinR(a);
					pinV(a);
					TypedVal bVal = rescaleDecimalUp(rhs, s);
					pinR(bVal);
					pinV(bVal);

					if (!lVec && !rVec) {
						int dst = allocDstR(a, bVal, savedPinR);
						if ("+".equals(head)) {
							b.emitScalarDecAddChk(dst, a.reg, bVal.reg);
						} else {
							b.emitScalarDecSubChk(dst, a.reg, bVal.reg);
						}
						return TypedVal.decimal(dst, p, s);
					}
					if (lVec && rVec) {
						int dst = allocDstV(a, bVal, savedPinV);
						if ("+".equals(head)) {
							b.emitVecDecAddChk(dst, a.reg, bVal.reg, 0, 0);
						} else {
							b.emitVecDecSubChk(dst, a.reg, bVal.reg, 0, 0);
						}
						return TypedVal.vecDecimal(dst, outDom, p, s);
					}
					if (lVec) {
						int dst = allocDstV(a, null, savedPinV);
						if ("+".equals(head)) {
							b.emitVecDecAddChk(dst, a.reg, bVal.reg, ImpulseIsaTables.FLAG_SCALAR_RHS, 0);
						} else {
							b.emitVecDecSubChk(dst, a.reg, bVal.reg, ImpulseIsaTables.FLAG_SCALAR_RHS, 0);
						}
						return TypedVal.vecDecimal(dst, outDom, p, s);
					}
					// scalar +/- vec
					if ("+".equals(head)) {
						int dst = allocDstV(bVal, null, savedPinV);
						b.emitVecDecAddChk(dst, bVal.reg, a.reg, ImpulseIsaTables.FLAG_SCALAR_RHS, 0);
						return TypedVal.vecDecimal(dst, outDom, p, s);
					}
					// scalar - vec => (-vec) + scalar
					int negV = allocPinnedV();
					b.emitVecDecNegChk(negV, bVal.reg, 0, 0);
					int dst = allocDstV(bVal, null, savedPinV);
					b.emitVecDecAddChk(dst, negV, a.reg, ImpulseIsaTables.FLAG_SCALAR_RHS, 0);
					return TypedVal.vecDecimal(dst, outDom, p, s);
				}

				if ("*".equals(head)) {
					int rawS = lhs.scale + rhs.scale;
					int s = Math.min(18, rawS);
					int p = Math.min(18, lhs.precision + rhs.precision);
					int divPow = rawS - s; // 0 when rawS <= 18, else 1..18

					if (!lVec && !rVec) {
						if (lhs.isConst && rhs.isConst) {
							ImpulseWorkspace fws = foldWs();
							int st = (divPow == 0)
									? ImpulseDecimal64.mulChk(lhs.constVal, rhs.constVal, fws)
									: ImpulseDecimal64.mulDivRound(lhs.constVal, rhs.constVal,
											ImpulseDecimal64.pow10(divPow), fws);
							if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
								long res = fws.decResult;
								int dst = allocR();
								b.emitLoadConstI64(dst, res);
								return TypedVal.constDecimal(dst, p, s, res);
							}
						}
						int dst = allocPinnedR();
						if (divPow == 0) {
							b.emitScalarDecMulChk(dst, lhs.reg, rhs.reg);
						} else {
							int rDiv = allocR();
							b.emitLoadConstI64(rDiv, Decimal64.pow10(divPow));
							b.emitScalarDecMulDivRound(dst, lhs.reg, rhs.reg, rDiv);
						}
						return TypedVal.decimal(dst, p, s);
					}
					// Vector * Vector, Vector * Scalar, or Scalar * Vector (commutative)
					TypedVal vOp = lVec ? lhs : rhs;
					TypedVal other = lVec ? rhs : lhs;
					boolean scalarRhs = !other.bank.isVec();
					int flags = scalarRhs ? ImpulseIsaTables.FLAG_SCALAR_RHS : 0;
					int dst = allocDstV(vOp, scalarRhs ? null : other, savedPinV);
					if (divPow == 0) {
						b.emitVecDecMulChk(dst, vOp.reg, other.reg, flags, 0);
					} else {
						int rDiv = allocR();
						scalarB().emitLoadConstI64(rDiv, Decimal64.pow10(divPow));
						pinHoistedR(rDiv);
						b.emitVecDecMulDivR(dst, vOp.reg, other.reg, rDiv, flags);
					}
					return TypedVal.vecDecimal(dst, outDom, p, s);
				}

				// "/" or "safe-div"
				boolean isSafe = "safe-div".equals(head);
				int s = Math.min(18, Math.max(6, lhs.scale));
				int p = 18;
				int rawK = s - lhs.scale + rhs.scale; // always >= 0

				if (!lVec && !rVec) {
					ProgramBuilder sb = scalarB();
					if (lhs.isConst && rhs.isConst && rhs.constVal != 0L) {
						ImpulseWorkspace fws = foldWs();
						long numVal = lhs.constVal;
						int k = rawK;
						int st = ImpulseIsaTables.IMPULSE_VM_OK;
						if (k > 18) {
							st = ImpulseDecimal64.rescale(numVal, k - 18, 0, fws);
							if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
								numVal = fws.decResult;
								k = 18;
							}
						}
						if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
							st = ImpulseDecimal64.mulDivRound(numVal, ImpulseDecimal64.pow10(k), rhs.constVal, fws);
						}
						if (st == ImpulseIsaTables.IMPULSE_VM_OK) {
							long res = fws.decResult;
							int dst = allocR();
							sb.emitLoadConstI64(dst, res);
							pinHoistedR(dst);
							return TypedVal.constDecimal(dst, p, s, res);
						}
					}
					int dst = allocPinnedR();
					if (!isSafe) {
						TypedVal num = lhs;
						int k = rawK;
						if (k > 18) {
							num = rescaleDecimalUp(lhs, lhs.scale + (k - 18));
							pinR(num);
							k = 18;
						}
						int rMul = allocR();
						sb.emitLoadConstI64(rMul, Decimal64.pow10(k));
						sb.emitScalarDecMulDivRound(dst, num.reg, rMul, rhs.reg);
					} else if (rawK == 0) {
						sb.emitScalarDecDivSafe(dst, lhs.reg, rhs.reg);
					} else {
						// Safe-div with 128-bit scaling: pre-allocate all branch temporaries BEFORE
						// OP_JCC
						// so register spills never execute inside a single branch.
						int rZero = allocPinnedR();
						int rIsZero = allocPinnedR();
						int rMul = allocPinnedR();
						int rPreNum = (rawK > 18) ? allocPinnedR() : -1;
						sb.emitLoadConstI64(rZero, 0L);
						sb.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_EQ_I64, 0,
								rIsZero, rhs.reg, rZero, 0, 0);
						int jccPc = sb.emit(ImpulseIsaTables.OP_JCC, 6, 0, 0, rIsZero, 0, 0, 0);
						int numReg = lhs.reg;
						int k = rawK;
						if (k > 18) {
							sb.emitScalarDecRescale(rPreNum, lhs.reg, k - 18, false);
							numReg = rPreNum;
							k = 18;
						}
						sb.emitLoadConstI64(rMul, Decimal64.pow10(k));
						sb.emitScalarDecMulDivRound(dst, numReg, rMul, rhs.reg);
						int jmpEndPc = sb.emit(ImpulseIsaTables.OP_JMP, 0, 0, 0, 0, 0, 0, 0);
						int nullPc = sb.pc();
						sb.patchImm32(jccPc, nullPc - jccPc);
						sb.emit(ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.SUBOP_LOAD_CONST_NULL, 0, dst, 0, 0, 0,
								0);
						int endPc = sb.pc();
						sb.patchImm32(jmpEndPc, endPc - jmpEndPc);
					}
					pinHoistedR(dst);
					return TypedVal.decimal(dst, p, s);
				}

				TypedVal num = lhs;
				if (!lVec) {
					if (morsel != null) {
						throw new IllegalArgumentException(
								"PARSE_ERROR: scalar / vector decimal division is not supported inside edge-stream morsels");
					}
					if (outDom == 0xFFFF) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: scalar / vector decimal division requires domain-bound vector");
					}
					// scalar / vec: materialize scalar into domain vector via OP_VEC_INIT
					int vNum = allocPinnedV();
					b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_DOM_I64,
							ImpulseIsaTables.FLAG_SCALAR_RHS, vNum, 0, num.reg, 0, outDom, 0);
					num = TypedVal.vecDecimal(vNum, outDom, num.precision, num.scale);
				}

				if (!rVec) {
					// vec / scalar
					int k = rawK;
					if (isSafe && k > 18) {
						if (morsel != null) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: high-scale safe-div is not supported inside edge-stream morsels");
						}
						if (outDom == 0xFFFF) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: high-scale safe-div requires domain-bound vector");
						}
						// Guard k > 18 pre-rescale against rhs == 0; pre-allocate all regs before
						// OP_JCC.
						int dst = allocPinnedV();
						int vPreNum = allocPinnedV();
						int rZero = allocPinnedR();
						int rIsZero = allocPinnedR();
						int rMul = allocPinnedR();
						int rNull = allocPinnedR();
						b.emitLoadConstI64(rZero, 0L);
						b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_EQ_I64, 0, rIsZero,
								rhs.reg, rZero, 0, 0);
						int jccPc = b.emit(ImpulseIsaTables.OP_JCC, 6, 0, 0, rIsZero, 0, 0, 0);
						b.emitVecDecRescale(vPreNum, num.reg, k - 18, false, 0, 0);
						b.emitLoadConstI64(rMul, Decimal64.pow10(18));
						b.emitVecDecMulDivSafeR(dst, vPreNum, rMul, rhs.reg, ImpulseIsaTables.FLAG_SCALAR_RHS);
						int jmpEndPc = b.emit(ImpulseIsaTables.OP_JMP, 0, 0, 0, 0, 0, 0, 0);
						int nullPc = b.pc();
						b.patchImm32(jccPc, nullPc - jccPc);
						b.emit(ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.SUBOP_LOAD_CONST_NULL, 0, rNull, 0, 0,
								0, 0);
						b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_DOM_I64,
								ImpulseIsaTables.FLAG_SCALAR_RHS, dst, 0, rNull, 0, outDom, 0);
						int endPc = b.pc();
						b.patchImm32(jmpEndPc, endPc - jmpEndPc);
						return TypedVal.vecDecimal(dst, outDom, p, s);
					}
					if (k > 18) {
						num = rescaleDecimalUp(num, num.scale + (k - 18));
						pinV(num);
						k = 18;
					}
					int dst = allocDstV(num, null, savedPinV);
					int rMul = allocR();
					scalarB().emitLoadConstI64(rMul, Decimal64.pow10(k));
					pinHoistedR(rMul);
					if (isSafe) {
						b.emitVecDecMulDivSafeR(dst, num.reg, rMul, rhs.reg, ImpulseIsaTables.FLAG_SCALAR_RHS);
					} else {
						b.emitVecDecMulDivR(dst, num.reg, rMul, rhs.reg, ImpulseIsaTables.FLAG_SCALAR_RHS);
					}
					return TypedVal.vecDecimal(dst, outDom, p, s);
				}

				// vec / vec
				if (isSafe) {
					// Zero-check blend + 128-bit mul_div_v:
					// 1) vNonZero = (rhs != 0)
					// 2) vSafeRhs = blend_kleene_vr(vNonZero, rhs, NULL) -> 0 lanes become NULL
					// 3) if k > 18: mask num with vNonZero before pre-rescale so 0-divisor lanes
					// never trap
					// 4) emit 128-bit OP_VEC_DECIMAL_ALU.mul_div_v(num, 10^k, vSafeRhs)
					int rZero = allocPinnedR();
					int rNull = allocPinnedR();
					scalarB().emitLoadConstI64(rZero, 0L);
					scalarB().emit(ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.SUBOP_LOAD_CONST_NULL, 0, rNull, 0,
							0, 0, 0);
					pinHoistedR(rZero);
					pinHoistedR(rNull);
					int vNonZero = allocPinnedV();
					b.emit(ImpulseIsaTables.OP_VEC_CMP, ImpulseIsaTables.SUBOP_VEC_CMP_NE,
							ImpulseIsaTables.FLAG_SCALAR_RHS, vNonZero, rhs.reg, rZero, 0, 0);
					int vSafeRhs = allocPinnedV();
					b.emit(ImpulseIsaTables.OP_VEC_BLEND, ImpulseIsaTables.SUBOP_VEC_BLEND_KLEENE_VR, 0, vSafeRhs,
							vNonZero, rhs.reg, rNull, 0);
					int k = rawK;
					if (k > 18) {
						int vSafeNum = allocPinnedV();
						b.emit(ImpulseIsaTables.OP_VEC_BLEND, ImpulseIsaTables.SUBOP_VEC_BLEND_KLEENE_VR, 0, vSafeNum,
								vNonZero, num.reg, rNull, 0);
						num = rescaleDecimalUp(TypedVal.vecDecimal(vSafeNum, outDom, num.precision, num.scale),
								num.scale + (k - 18));
						pinV(num);
						k = 18;
					}
					int rMul = allocR();
					scalarB().emitLoadConstI64(rMul, Decimal64.pow10(k));
					pinHoistedR(rMul);
					int dst = allocDstV(num, TypedVal.vecDecimal(vSafeRhs, outDom, rhs.precision, rhs.scale),
							savedPinV);
					b.emitVecDecMulDivV(dst, num.reg, rMul, vSafeRhs, ImpulseIsaTables.FLAG_SCALAR_RHS);
					return TypedVal.vecDecimal(dst, outDom, p, s);
				}
				int k = rawK;
				if (k > 18) {
					num = rescaleDecimalUp(num, num.scale + (k - 18));
					pinV(num);
					k = 18;
				}
				int dst = allocDstV(num, rhs, savedPinV);
				int rMul = allocR();
				scalarB().emitLoadConstI64(rMul, Decimal64.pow10(k));
				pinHoistedR(rMul);
				b.emitVecDecMulDivV(dst, num.reg, rMul, rhs.reg, ImpulseIsaTables.FLAG_SCALAR_RHS);
				return TypedVal.vecDecimal(dst, outDom, p, s);
			} finally {
				pinnedRMask = savedPinR;
				pinnedVMask = savedPinV;
			}
		}

		private TypedVal evalCast(TypedVal v, TypeSpec target) {
			int savedPinR = pinR(v);
			int savedPinV = pinV(v);
			try {
				boolean isVec = v.bank.isVec();
				if (target.scalarBank == ValBank.SCALAR_DECIMAL) {
					int tp = target.precision;
					int ts = target.scale;
					if (v.bank.isDecimal()) {
						// DECIMAL(P1, S1) -> DECIMAL(P2, S2)
						TypedVal cur = v;
						if (ts > v.scale) {
							int delta = ts - v.scale;
							if (!isVec) {
								int r1 = allocPinnedR();
								b.emitScalarDecRescale(r1, v.reg, delta, false);
								int r2 = allocR();
								b.emitScalarDecBoundChk(r2, r1, tp);
								return TypedVal.decimal(r2, tp, ts);
							}
							int v1 = allocPinnedV();
							b.emitVecDecRescale(v1, v.reg, delta, false, 0, 0);
							int v2 = allocV();
							b.emitVecDecBoundChk(v2, v1, tp, 0, 0);
							return TypedVal.vecDecimal(v2, v.domId, tp, ts);
						} else if (ts < v.scale) {
							int delta = v.scale - ts;
							if (!isVec) {
								int r1 = allocPinnedR();
								b.emitScalarDecRoundScale(r1, v.reg, delta);
								int r2 = allocR();
								b.emitScalarDecBoundChk(r2, r1, tp);
								return TypedVal.decimal(r2, tp, ts);
							}
							int v1 = allocPinnedV();
							b.emitVecDecRoundScale(v1, v.reg, delta, 0, 0);
							int v2 = allocV();
							b.emitVecDecBoundChk(v2, v1, tp, 0, 0);
							return TypedVal.vecDecimal(v2, v.domId, tp, ts);
						} else {
							if (tp < v.precision) {
								if (!isVec) {
									int r2 = allocR();
									b.emitScalarDecBoundChk(r2, v.reg, tp);
									return TypedVal.decimal(r2, tp, ts);
								}
								int v2 = allocV();
								b.emitVecDecBoundChk(v2, v.reg, tp, 0, 0);
								return TypedVal.vecDecimal(v2, v.domId, tp, ts);
							}
							return !isVec
									? TypedVal.decimal(v.reg, tp, ts)
									: TypedVal.vecDecimal(v.reg, v.domId, tp, ts);
						}
					}
					if (v.bank.isInt()) {
						// INT -> DECIMAL(P, S): rescale(x, S, mul) + bound_chk(P)
						if (!isVec) {
							int curR = v.reg;
							if (ts > 0) {
								int r1 = allocPinnedR();
								b.emitScalarDecRescale(r1, curR, ts, false);
								curR = r1;
							}
							int r2 = allocR();
							b.emitScalarDecBoundChk(r2, curR, tp);
							return TypedVal.decimal(r2, tp, ts);
						}
						int curV = v.reg;
						if (v.bank == ValBank.VEC_U64) {
							int vI64 = allocPinnedV();
							b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, vI64,
									curV, 0, 0, 0, 0);
							curV = vI64;
						}
						if (ts > 0) {
							int v1 = allocPinnedV();
							b.emitVecDecRescale(v1, curV, ts, false, 0, 0);
							curV = v1;
						}
						int v2 = allocV();
						b.emitVecDecBoundChk(v2, curV, tp, 0, 0);
						return TypedVal.vecDecimal(v2, v.domId, tp, ts);
					}
					if (v.bank.isFloat()) {
						// FLOAT64 -> DECIMAL(P, S): f64_to_dec(x, S, P)
						if (!isVec) {
							int dst = allocR();
							b.emitScalarDecF64ToDec(dst, v.reg, ts, tp);
							return TypedVal.decimal(dst, tp, ts);
						}
						int dst = allocV();
						b.emitVecDecF64ToDec(dst, v.reg, ts, tp, 0, 0);
						return TypedVal.vecDecimal(dst, v.domId, tp, ts);
					}
					throw new IllegalArgumentException("TYPE_MISMATCH: cannot cast " + v.bank + " to DECIMAL");
				}

				if (target.scalarBank == ValBank.SCALAR_F64) {
					if (v.bank == ValBank.SCALAR_F64 || v.bank == ValBank.VEC_F64) {
						return v;
					}
					if (v.bank.isDecimal()) {
						// DECIMAL(P, S) -> FLOAT64: dec_to_f64(x, S)
						if (!isVec) {
							int dst = allocR();
							b.emitScalarDecToF64(dst, v.reg, v.scale);
							return TypedVal.scalar(ValBank.SCALAR_F64, dst);
						}
						int dst = allocV();
						b.emitVecDecToF64(dst, v.reg, v.scale, 0, 0);
						return TypedVal.vec(ValBank.VEC_F64, dst, v.domId);
					}
					if (!v.bank.isInt()) {
						throw new IllegalArgumentException("TYPE_MISMATCH: cannot cast " + v.bank + " to FLOAT64");
					}
					if (!isVec) {
						int dst = emitScalarIntToF64(v);
						return TypedVal.scalar(ValBank.SCALAR_F64, dst);
					}
					int dst = allocV();
					b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, dst, v.reg,
							0, 0, 4, 0); // 4 = F64
					return TypedVal.vec(ValBank.VEC_F64, dst, v.domId);
				}

				if (target.scalarBank == ValBank.SCALAR_I64 || target.scalarBank == ValBank.SCALAR_U64) {
					ValBank expectedSame = isVec
							? (target.scalarBank == ValBank.SCALAR_U64 ? ValBank.VEC_U64 : ValBank.VEC_I64)
							: target.scalarBank;
					if (v.bank == expectedSame) {
						return v;
					}
					if (v.bank.isInt()) {
						if (!isVec) {
							if (v.isConst) {
								int dst = allocR();
								if (target.scalarBank == ValBank.SCALAR_U64) {
									b.emitLoadConstU64(dst, v.constVal);
								} else {
									b.emitLoadConstI64(dst, v.constVal);
								}
								return new TypedVal(target.scalarBank, dst, v.domId, 0, 0, true, v.constVal, false,
										false, false);
							}
							int dst = (target.scalarBank == ValBank.SCALAR_U64)
									? emitScalarRetagU64(v.reg)
									: emitScalarRetagI64(v.reg);
							return TypedVal.scalarWithDom(target.scalarBank, dst, v.domId);
						}
						int dst = allocV();
						int tyCode = (target.scalarBank == ValBank.SCALAR_U64) ? 1 : 0;
						b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, dst,
								v.reg, 0, 0, tyCode, 0);
						return TypedVal.vec(expectedSame, dst, v.domId);
					}
					if (v.bank.isDecimal()) {
						// DECIMAL(P, S) -> INT: trunc_scale(x, S), plus runtime tag conversion for u64
						if (!isVec) {
							int curR = v.reg;
							if (v.scale > 0) {
								curR = (target.scalarBank == ValBank.SCALAR_U64) ? allocPinnedR() : allocR();
								b.emitScalarDecTruncScale(curR, v.reg, v.scale);
							}
							if (target.scalarBank == ValBank.SCALAR_U64) {
								int dst = emitScalarRetagU64(curR);
								return TypedVal.scalar(ValBank.SCALAR_U64, dst);
							}
							return TypedVal.scalar(ValBank.SCALAR_I64, curR);
						}
						int curV = v.reg;
						if (v.scale > 0) {
							curV = (target.scalarBank == ValBank.SCALAR_U64) ? allocPinnedV() : allocV();
							b.emitVecDecTruncScale(curV, v.reg, v.scale, 0, 0);
						}
						if (target.scalarBank == ValBank.SCALAR_U64) {
							int dst = allocV();
							b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, dst,
									curV, 0, 0, 1, 0);
							return TypedVal.vec(ValBank.VEC_U64, dst, v.domId);
						}
						return TypedVal.vec(ValBank.VEC_I64, curV, v.domId);
					}
					if (!v.bank.isFloat()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: cannot cast " + v.bank + " to " + target.scalarBank);
					}
					if (!isVec) {
						if (target.scalarBank == ValBank.SCALAR_U64) {
							int dst = emitScalarF64ToU64(v);
							return TypedVal.scalar(ValBank.SCALAR_U64, dst);
						}
						int dst = allocR();
						b.emit(ImpulseIsaTables.OP_SCALAR_FP_ALU, ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_F64_TO_I64, 0,
								dst, v.reg, 0, 0, 0);
						return TypedVal.scalar(ValBank.SCALAR_I64, dst);
					}
					int dst = allocV();
					int tyCode = (target.scalarBank == ValBank.SCALAR_U64) ? 1 : 0;
					b.emitU16(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_CAST, 0, dst, v.reg,
							0, 0, tyCode, 0);
					return TypedVal.vec((tyCode == 1) ? ValBank.VEC_U64 : ValBank.VEC_I64, dst, v.domId);
				}
				throw new IllegalArgumentException("TYPE_MISMATCH: unsupported cast target " + target.scalarBank);
			} finally {
				pinnedRMask = savedPinR;
				pinnedVMask = savedPinV;
			}
		}

		private static DecimalBoundaryFolder.CmpOp parseCmpOp(String op) {
			return switch (op) {
				case "=" -> DecimalBoundaryFolder.CmpOp.EQ;
				case "!=" -> DecimalBoundaryFolder.CmpOp.NE;
				case "<" -> DecimalBoundaryFolder.CmpOp.LT;
				case "<=" -> DecimalBoundaryFolder.CmpOp.LE;
				case ">" -> DecimalBoundaryFolder.CmpOp.GT;
				case ">=" -> DecimalBoundaryFolder.CmpOp.GE;
				default -> null;
			};
		}

		private static int cmpOpToNodeFilterSubop(DecimalBoundaryFolder.CmpOp op) {
			return switch (op) {
				case EQ -> ImpulseIsaTables.SUBOP_NODE_FILTER_EQ;
				case NE -> ImpulseIsaTables.SUBOP_NODE_FILTER_NE;
				case LT -> ImpulseIsaTables.SUBOP_NODE_FILTER_LT;
				case LE -> ImpulseIsaTables.SUBOP_NODE_FILTER_LE;
				case GT -> ImpulseIsaTables.SUBOP_NODE_FILTER_GT;
				case GE -> ImpulseIsaTables.SUBOP_NODE_FILTER_GE;
			};
		}

		private static int cmpOpToIndexScanSubop(DecimalBoundaryFolder.CmpOp op) {
			return switch (op) {
				case EQ -> ImpulseIsaTables.SUBOP_INDEX_SCAN_EQ;
				case LT -> ImpulseIsaTables.SUBOP_INDEX_SCAN_LT;
				case LE -> ImpulseIsaTables.SUBOP_INDEX_SCAN_LE;
				case GT -> ImpulseIsaTables.SUBOP_INDEX_SCAN_GT;
				case GE -> ImpulseIsaTables.SUBOP_INDEX_SCAN_GE;
				case NE -> throw new IllegalArgumentException("OP_INDEX_SCAN does not support != operator");
			};
		}

		private static int cmpOpToVecCmpSubop(DecimalBoundaryFolder.CmpOp op) {
			return switch (op) {
				case EQ -> ImpulseIsaTables.SUBOP_VEC_CMP_EQ;
				case NE -> ImpulseIsaTables.SUBOP_VEC_CMP_NE;
				case LT -> ImpulseIsaTables.SUBOP_VEC_CMP_LT;
				case LE -> ImpulseIsaTables.SUBOP_VEC_CMP_LE;
				case GT -> ImpulseIsaTables.SUBOP_VEC_CMP_GT;
				case GE -> ImpulseIsaTables.SUBOP_VEC_CMP_GE;
			};
		}

		private static DecimalBoundaryFolder.CmpOp flipCmpOp(DecimalBoundaryFolder.CmpOp op) {
			return switch (op) {
				case LT -> DecimalBoundaryFolder.CmpOp.GT;
				case LE -> DecimalBoundaryFolder.CmpOp.GE;
				case GT -> DecimalBoundaryFolder.CmpOp.LT;
				case GE -> DecimalBoundaryFolder.CmpOp.LE;
				case EQ, NE -> op;
			};
		}

		private static String cmpOpToStr(DecimalBoundaryFolder.CmpOp op) {
			return switch (op) {
				case EQ -> "=";
				case NE -> "!=";
				case LT -> "<";
				case LE -> "<=";
				case GT -> ">";
				case GE -> ">=";
			};
		}

		private TypedVal emitFoldedVecCmp(DecimalBoundaryFolder.CmpOp op, ValBank origVecBank, TypedVal vecDec,
				TypedVal constLit, int outDom) {
			boolean isU64 = (origVecBank == ValBank.VEC_U64);
			DecimalBoundaryFolder.FoldedComparison fc;
			if (origVecBank == ValBank.VEC_DECIMAL) {
				fc = DecimalBoundaryFolder.foldComparison(op, vecDec.precision, vecDec.scale, constLit.constVal,
						constLit.scale);
			} else if (isU64) {
				fc = DecimalBoundaryFolder.foldUint64Comparison(op, constLit.constVal, constLit.scale);
			} else {
				fc = DecimalBoundaryFolder.foldInt64Comparison(op, constLit.constVal, constLit.scale);
			}
			if (fc.kind() == DecimalBoundaryFolder.FoldKind.COMPARE) {
				int rThresh;
				if (constLit.reg >= 0 && fc.thresholdUnscaled() == constLit.constVal
						&& (!isU64 || constLit.bank == ValBank.SCALAR_U64)) {
					rThresh = constLit.reg;
				} else {
					rThresh = allocR();
					if (isU64) {
						scalarB().emitLoadConstU64(rThresh, fc.thresholdUnscaled());
					} else {
						scalarB().emitLoadConstI64(rThresh, fc.thresholdUnscaled());
					}
					pinHoistedR(rThresh);
				}
				int dst = allocV();
				b.emit(ImpulseIsaTables.OP_VEC_CMP, cmpOpToVecCmpSubop(fc.op()), ImpulseIsaTables.FLAG_SCALAR_RHS, dst,
						vecDec.reg, rThresh, 0, 0);
				return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
			}
			int dst = allocV();
			if (fc.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE) {
				// All-false for valid lanes, NULL for NULL lanes: vecDec != vecDec
				b.emit(ImpulseIsaTables.OP_VEC_CMP, ImpulseIsaTables.SUBOP_VEC_CMP_NE, 0, dst, vecDec.reg, vecDec.reg,
						0, 0);
			} else {
				// All-true for valid lanes, NULL for NULL lanes: vecDec == vecDec
				b.emit(ImpulseIsaTables.OP_VEC_CMP, ImpulseIsaTables.SUBOP_VEC_CMP_EQ, 0, dst, vecDec.reg, vecDec.reg,
						0, 0);
			}
			return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
		}

		private static boolean evalCmpOrder(DecimalBoundaryFolder.CmpOp op, int cmp) {
			return switch (op) {
				case EQ -> cmp == 0;
				case NE -> cmp != 0;
				case LT -> cmp < 0;
				case LE -> cmp <= 0;
				case GT -> cmp > 0;
				case GE -> cmp >= 0;
			};
		}

		private TypedVal evalComparison(String head, TypedVal lhs, TypedVal rhs) {
			int savedPinR = pinR(lhs);
			int savedPinV = pinV(lhs);
			pinR(rhs);
			pinV(rhs);
			try {
				DecimalBoundaryFolder.CmpOp cmpOp = parseCmpOp(head);
				boolean anyDec = lhs.bank.isDecimal() || rhs.bank.isDecimal();
				if (anyDec) {
					TypedVal dl = ensureDecimal(lhs, head);
					TypedVal dr = ensureDecimal(rhs, head);
					boolean lVec = dl.bank.isVec();
					boolean rVec = dr.bank.isVec();
					if (lVec && rVec && morsel == null && dl.domId != dr.domId && dl.domId != 0xFFFF
							&& dr.domId != 0xFFFF) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: cannot compare decimal vectors from different domains (" + dl.domId
										+ " vs " + dr.domId + ")");
					}
					int outDom = lVec ? dl.domId : (rVec ? dr.domId : 0xFFFF);

					// Compile-time constant scalar decimal comparison folding
					if (!lVec && !rVec && dl.isConst && dr.isConst) {
						int cmp = java.math.BigDecimal.valueOf(dl.constVal, dl.scale)
								.compareTo(java.math.BigDecimal.valueOf(dr.constVal, dr.scale));
						boolean res = evalCmpOrder(cmpOp, cmp);
						int dst = allocR();
						b.emitLoadConstI64(dst, res ? 1L : 0L);
						return TypedVal.constBool(dst, res);
					}

					// Compile-time boundary folding (both vec <op> lit AND symmetric lit <op> vec)
					if (lVec && !rVec && dr.isConst) {
						return emitFoldedVecCmp(cmpOp, lhs.bank, dl, dr, outDom);
					}
					if (!lVec && rVec && dl.isConst) {
						return emitFoldedVecCmp(flipCmpOp(cmpOp), rhs.bank, dr, dl, outDom);
					}

					int s = Math.max(dl.scale, dr.scale);
					TypedVal a = rescaleDecimalUp(dl, s);
					pinR(a);
					pinV(a);
					TypedVal bVal = rescaleDecimalUp(dr, s);
					pinR(bVal);
					pinV(bVal);

					if (!lVec && !rVec) {
						int dst = allocR();
						emitScalarI64Cmp(cmpOp, dst, a.reg, bVal.reg);
						return TypedVal.scalar(ValBank.SCALAR_BOOL, dst);
					}
					if (lVec && rVec) {
						int dst = allocV();
						b.emit(ImpulseIsaTables.OP_VEC_CMP, cmpOpToVecCmpSubop(cmpOp), 0, dst, a.reg, bVal.reg, 0, 0);
						return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
					}
					if (lVec) {
						int dst = allocV();
						b.emit(ImpulseIsaTables.OP_VEC_CMP, cmpOpToVecCmpSubop(cmpOp), ImpulseIsaTables.FLAG_SCALAR_RHS,
								dst, a.reg, bVal.reg, 0, 0);
						return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
					}
					int dst = allocV();
					b.emit(ImpulseIsaTables.OP_VEC_CMP, cmpOpToVecCmpSubop(flipCmpOp(cmpOp)),
							ImpulseIsaTables.FLAG_SCALAR_RHS, dst, bVal.reg, a.reg, 0, 0);
					return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
				}

				// Non-decimal comparisons
				if (lhs.bank.isAnyFrontier() || rhs.bank.isAnyFrontier()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: comparison invalid on FRONTIER (" + lhs.bank + " vs " + rhs.bank + ")");
				}
				if (lhs.bank.isStr() != rhs.bank.isStr()) {
					throw new IllegalArgumentException("TYPE_MISMATCH: cannot compare string with non-string ("
							+ lhs.bank + " vs " + rhs.bank + ")");
				}
				if (lhs.bank.isBool() != rhs.bank.isBool() && !lhs.isNullLit && !rhs.isNullLit) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: cannot compare bool with non-bool (" + lhs.bank + " vs " + rhs.bank + ")");
				}
				if ((lhs.bank.isInt() && rhs.bank.isFloat()) || (lhs.bank.isFloat() && rhs.bank.isInt())) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: implicit int/float comparison forbidden; use (cast ...)");
				}
				if (lhs.bank.isVec() && rhs.bank.isVec() && morsel == null && lhs.domId != rhs.domId
						&& lhs.domId != 0xFFFF && rhs.domId != 0xFFFF) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: cannot compare vectors from different domains (" + lhs.domId + " vs "
									+ rhs.domId + ")");
				}
				// Exact unsigned boundary folding when comparing VEC_U64 against a signed const
				// SCALAR_I64 (e.g. negative threshold -5).
				if (lhs.bank == ValBank.VEC_U64 && rhs.bank == ValBank.SCALAR_I64 && rhs.isConst && rhs.constVal < 0L) {
					return emitFoldedVecCmp(cmpOp, ValBank.VEC_U64, lhs,
							TypedVal.constDecimal(rhs.reg, 18, 0, rhs.constVal), lhs.domId);
				}
				if (rhs.bank == ValBank.VEC_U64 && lhs.bank == ValBank.SCALAR_I64 && lhs.isConst && lhs.constVal < 0L) {
					return emitFoldedVecCmp(flipCmpOp(cmpOp), ValBank.VEC_U64, rhs,
							TypedVal.constDecimal(lhs.reg, 18, 0, lhs.constVal), rhs.domId);
				}
				if (!lhs.bank.isVec() && !rhs.bank.isVec()) {
					if (lhs.bank.isStr() || rhs.bank.isStr()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: scalar-scalar string comparison is not supported in ImpulseVM v0.11");
					}
					if (lhs.isConst && rhs.isConst) {
						boolean res;
						if (lhs.bank.isFloat() && rhs.bank.isFloat()) {
							double a = Double.longBitsToDouble(lhs.constVal);
							double bv = Double.longBitsToDouble(rhs.constVal);
							res = switch (cmpOp) {
								case EQ -> a == bv;
								case NE -> a != bv;
								case LT -> a < bv;
								case LE -> a <= bv;
								case GT -> a > bv;
								case GE -> a >= bv;
							};
						} else if (lhs.bank == ValBank.SCALAR_U64 && rhs.bank == ValBank.SCALAR_U64) {
							res = evalCmpOrder(cmpOp, Long.compareUnsigned(lhs.constVal, rhs.constVal));
						} else {
							res = evalCmpOrder(cmpOp, Long.compare(lhs.constVal, rhs.constVal));
						}
						int dst = allocR();
						b.emitLoadConstI64(dst, res ? 1L : 0L);
						return TypedVal.constBool(dst, res);
					}
					int dst = allocR();
					if (lhs.bank.isFloat()) {
						emitScalarF64Cmp(cmpOp, dst, lhs.reg, rhs.reg);
					} else if (lhs.bank == ValBank.SCALAR_U64 && rhs.bank == ValBank.SCALAR_U64) {
						emitScalarU64Cmp(cmpOp, dst, lhs.reg, rhs.reg);
					} else {
						emitScalarI64Cmp(cmpOp, dst, lhs.reg, rhs.reg);
					}
					return TypedVal.scalar(ValBank.SCALAR_BOOL, dst);
				}
				int outDom = lhs.bank.isVec() ? lhs.domId : rhs.domId;
				int dst = allocV();
				int cmpOpcode = lhs.bank.isStr() ? ImpulseIsaTables.OP_VEC_STR_PRED : ImpulseIsaTables.OP_VEC_CMP;
				if (lhs.bank.isVec() && rhs.bank.isVec()) {
					b.emit(cmpOpcode, cmpOpToVecCmpSubop(cmpOp), 0, dst, lhs.reg, rhs.reg, 0, 0);
				} else if (lhs.bank.isVec()) {
					b.emit(cmpOpcode, cmpOpToVecCmpSubop(cmpOp), ImpulseIsaTables.FLAG_SCALAR_RHS, dst, lhs.reg,
							rhs.reg, 0, 0);
				} else {
					b.emit(cmpOpcode, cmpOpToVecCmpSubop(flipCmpOp(cmpOp)), ImpulseIsaTables.FLAG_SCALAR_RHS, dst,
							rhs.reg, lhs.reg, 0, 0);
				}
				return TypedVal.vec(ValBank.VEC_BOOL, dst, outDom);
			} finally {
				pinnedRMask = savedPinR;
				pinnedVMask = savedPinV;
			}
		}

		private void emitScalarI64Cmp(DecimalBoundaryFolder.CmpOp op, int dst, int a, int bReg) {
			switch (op) {
				case EQ -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_EQ_I64, 0, dst,
						a, bReg, 0, 0);
				case NE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_NE_I64, 0, dst,
						a, bReg, 0, 0);
				case LT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_I64, 0, dst,
						a, bReg, 0, 0);
				case LE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_I64, 0, dst,
						a, bReg, 0, 0);
				case GT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_I64, 0, dst,
						bReg, a, 0, 0);
				case GE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_I64, 0, dst,
						bReg, a, 0, 0);
			}
		}

		private void emitScalarU64Cmp(DecimalBoundaryFolder.CmpOp op, int dst, int a, int bReg) {
			switch (op) {
				case EQ -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_EQ_I64, 0, dst,
						a, bReg, 0, 0);
				case NE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_NE_I64, 0, dst,
						a, bReg, 0, 0);
				case LT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_U64, 0, dst,
						a, bReg, 0, 0);
				case LE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_U64, 0, dst,
						a, bReg, 0, 0);
				case GT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_U64, 0, dst,
						bReg, a, 0, 0);
				case GE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_U64, 0, dst,
						bReg, a, 0, 0);
			}
		}

		private void emitScalarF64Cmp(DecimalBoundaryFolder.CmpOp op, int dst, int a, int bReg) {
			switch (op) {
				case EQ -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_EQ_F64, 0, dst,
						a, bReg, 0, 0);
				case NE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_NE_F64, 0, dst,
						a, bReg, 0, 0);
				case LT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_F64, 0, dst,
						a, bReg, 0, 0);
				case LE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_F64, 0, dst,
						a, bReg, 0, 0);
				case GT -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_F64, 0, dst,
						bReg, a, 0, 0);
				case GE -> b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LE_F64, 0, dst,
						bReg, a, 0, 0);
			}
		}

		private boolean hasRangeIndex(int domId, int attrId) {
			return (snap instanceof GraphSnapshot gs) && gs.hasRangeSecondaryIndex(domId, attrId);
		}

		private AttrStats loadAttrStats(int domId, int attrId) {
			if (snap == null) {
				return null;
			}
			return parseAttrStatsJson(snap.getMetadata("impulse.stats.attr." + domId + "." + attrId));
		}

		private boolean isNumericAttr(AttrInfo ai) {
			if (ai.isDecimal()) {
				return true;
			}
			ValBank vb = attrTypeToVecBank(ai);
			return vb.isInt() || vb.isFloat();
		}

		private record AttrCmp(String attrName, DecimalBoundaryFolder.CmpOp op, String opStr, SExpr rhsExpr) {
		}

		private sealed interface IndexPlan permits BetweenIndexPlan, SingleIndexPlan {
			double sortSel();
		}

		private record BetweenIndexPlan(String attrName, AttrInfo ai, boolean isBetweenCC, SExpr loExpr, SExpr hiExpr,
				SExpr origExpr1, SExpr origExpr2, double sortSel) implements IndexPlan {
		}

		private record SingleIndexPlan(String attrName, AttrInfo ai, String opStr, DecimalBoundaryFolder.CmpOp cmpOp,
				SExpr rhsExpr, SExpr origExpr, double sortSel) implements IndexPlan {
		}

		private static void flattenAndConjuncts(SExpr expr, List<SExpr> out) {
			if (expr == null) {
				return;
			}
			if (expr.kind == Kind.LIST && expr.elems.size() >= 3 && expr.elems.get(0).kind == Kind.SYMBOL
					&& "and".equals(expr.elems.get(0).text)) {
				for (int i = 1; i < expr.elems.size(); i++) {
					flattenAndConjuncts(expr.elems.get(i), out);
				}
			} else {
				out.add(expr);
			}
		}

		private static AttrCmp extractSimpleAttrCmp(SExpr expr, String lamVar) {
			if (expr == null || expr.kind != Kind.LIST || expr.elems.size() != 3) {
				return null;
			}
			String opStr = expr.elems.get(0).text;
			DecimalBoundaryFolder.CmpOp op = parseCmpOp(opStr);
			if (op == null) {
				return null;
			}
			SExpr lhsForm = expr.elems.get(1);
			SExpr rhsForm = expr.elems.get(2);
			if (lhsForm.kind == Kind.LIST && lhsForm.elems.size() == 3 && "attr".equals(lhsForm.elems.get(0).text)
					&& (lamVar.isEmpty() || lamVar.equals(lhsForm.elems.get(1).text))
					&& lhsForm.elems.get(2).kind == Kind.STRING
					&& (lamVar.isEmpty() || !exprUsesSymbol(rhsForm, lamVar))) {
				return new AttrCmp(lhsForm.elems.get(2).text, op, opStr, rhsForm);
			}
			if (rhsForm.kind == Kind.LIST && rhsForm.elems.size() == 3 && "attr".equals(rhsForm.elems.get(0).text)
					&& (lamVar.isEmpty() || lamVar.equals(rhsForm.elems.get(1).text))
					&& rhsForm.elems.get(2).kind == Kind.STRING
					&& (lamVar.isEmpty() || !exprUsesSymbol(lhsForm, lamVar))) {
				DecimalBoundaryFolder.CmpOp flipped = flipCmpOp(op);
				return new AttrCmp(rhsForm.elems.get(2).text, flipped, cmpOpToStr(flipped), lhsForm);
			}
			return null;
		}

		private TypedVal evalNodeFilter(SExpr e) {
			// Form 1: (node-filter f "attr" op val)
			// Form 2: (node-filter f (lambda (u) <expr>))
			if (e.elems.size() < 3) {
				throw new IllegalArgumentException("PARSE_ERROR: malformed node-filter");
			}
			int savedPinF = pinnedFMask;
			try {
				SExpr srcExpr = e.elems.get(1);
				if (hasOpt(OPT_WALK_FILTER_FUSION) && morsel == null && srcExpr.kind == Kind.LIST
						&& srcExpr.elems.size() == 4 && srcExpr.elems.get(0).kind == Kind.SYMBOL
						&& "walk".equals(srcExpr.elems.get(0).text)
						&& (":fwd".equals(srcExpr.elems.get(1).text) || ":rev".equals(srcExpr.elems.get(1).text))
						&& srcExpr.elems.get(2).kind == Kind.STRING) {
					TypedVal fused = tryEvalWalkFilterFusion(e, srcExpr, savedPinF);
					if (fused != null) {
						return fused;
					}
				}
				boolean inlineDomainAll = srcExpr.kind == Kind.LIST && srcExpr.elems.size() == 2
						&& srcExpr.elems.get(0).kind == Kind.SYMBOL && "domain-all".equals(srcExpr.elems.get(0).text)
						&& srcExpr.elems.get(1).kind == Kind.STRING;

				int domId;
				boolean isDomainAll;
				TypedVal[] srcHolder = new TypedVal[1];
				if (inlineDomainAll) {
					domId = resolveDomain(srcExpr.elems.get(1).text);
					isDomainAll = true;
				} else {
					TypedVal evaluated = eval(srcExpr);
					if (evaluated.bank != ValBank.FRONTIER) {
						throw new IllegalArgumentException("TYPE_MISMATCH: node-filter expects frontier");
					}
					pinF(evaluated);
					domId = evaluated.domId;
					isDomainAll = evaluated.isDomainAll;
					srcHolder[0] = evaluated;
				}
				return evalNodeFilterCore(e, domId, isDomainAll, srcHolder);
			} finally {
				pinnedFMask = savedPinF;
			}
		}

		private TypedVal tryEvalWalkFilterFusion(SExpr e, SExpr walkExpr, int savedPinF) {
			String attrName = null;
			String opStr = null;
			SExpr rhsExpr = null;
			String lamVar = null;
			if (e.elems.size() == 5 && e.elems.get(2).kind == Kind.STRING) {
				attrName = e.elems.get(2).text;
				opStr = e.elems.get(3).text;
				rhsExpr = e.elems.get(4);
			} else if (e.elems.size() == 3 && e.elems.get(2).kind == Kind.LIST && !e.elems.get(2).elems.isEmpty()
					&& "lambda".equals(e.elems.get(2).elems.get(0).text)) {
				SExpr lam = e.elems.get(2);
				if (lam.elems.size() >= 3 && lam.elems.get(1).kind == Kind.LIST && !lam.elems.get(1).elems.isEmpty()) {
					lamVar = lam.elems.get(1).elems.get(0).text;
					AttrCmp simple = extractSimpleAttrCmp(lam.elems.get(2), lamVar);
					if (simple != null) {
						attrName = simple.attrName();
						opStr = simple.opStr();
						rhsExpr = simple.rhsExpr();
					}
				}
			}
			if (attrName == null) {
				return null;
			}

			String dir = walkExpr.elems.get(1).text;
			String relName = walkExpr.elems.get(2).text;
			RelInfo rel = resolveRel(relName);
			validateWalkTopology(rel, dir);
			boolean isRev = ":rev".equals(dir);
			int expectedSrcDom = isRev ? rel.tgtDom : rel.srcDom;
			int tgtDom = isRev ? rel.srcDom : rel.tgtDom;

			TypedVal srcF = eval(walkExpr.elems.get(3));
			if (srcF.bank != ValBank.FRONTIER) {
				throw new IllegalArgumentException("TYPE_MISMATCH: walk expects frontier");
			}
			if (srcF.domId != expectedSrcDom) {
				throw new IllegalArgumentException(
						"DOMAIN_MISMATCH: walk source frontier domain mismatch on '" + relName + "'");
			}
			DecimalBoundaryFolder.CmpOp cmpOp = parseCmpOp(opStr);
			if (cmpOp == null) {
				throw new IllegalArgumentException("PARSE_ERROR: unsupported node-filter op '" + opStr + "'");
			}
			AttrInfo ai = resolveNodeAttr(tgtDom, attrName);
			if (srcF.knownEmpty) {
				int dstF = allocF();
				b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0, 0, tgtDom);
				return TypedVal.emptyFrontier(dstF, tgtDom);
			}

			pinF(srcF);
			TypedVal rhsVal = eval(rhsExpr);
			int savedPinR = pinR(rhsVal);
			int savedPinV = pinV(rhsVal);
			try {
				boolean numericEligible = !ai.isDecimal() && !rhsVal.bank.isDecimal() && !rhsVal.bank.isVec()
						&& isNumericAttr(ai);
				boolean bankCompatible = false;
				if (numericEligible) {
					ValBank colBank = attrTypeToVecBank(ai);
					if ((colBank.isInt() && rhsVal.bank.isFloat()) || (colBank.isFloat() && rhsVal.bank.isInt())) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: implicit int/float node-filter comparison forbidden; use (cast ...)");
					}
					bankCompatible = (colBank == ValBank.VEC_I64 && rhsVal.bank == ValBank.SCALAR_I64)
							|| (colBank == ValBank.VEC_U64 && rhsVal.bank == ValBank.SCALAR_U64)
							|| (colBank.isFloat() && rhsVal.bank.isFloat());
				}

				boolean canAllocLowF;
				if (!hasOpt(OPT_REGISTER_REUSE)) {
					canAllocLowF = nextF < 8;
				} else {
					int live = liveFMask();
					canAllocLowF = false;
					for (int f = 0; f < 8; f++) {
						if ((live & (1 << f)) == 0) {
							canAllocLowF = true;
							break;
						}
					}
				}

				if (bankCompatible && srcF.reg < 8 && canAllocLowF && (liveVMask() & 0xFF00) == 0
						&& usedSpillMask == 0) {
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0, 0,
							tgtDom);
					int outerLiveHighF = liveFMask() & 0xFF00;
					for (int f = 8; f < 16; f++) {
						if ((outerLiveHighF & (1 << f)) != 0) {
							b.emitU16(ImpulseIsaTables.OP_SPILL, ImpulseIsaTables.SUBOP_SPILL_F, 0, 0, f, 0, 0, f - 8,
									0);
						}
					}
					int wSub = isRev ? ImpulseIsaTables.SUBOP_WALK_MORSEL_REV : ImpulseIsaTables.SUBOP_WALK_MORSEL_FWD;
					int tgtVecReg = isRev ? 8 : 9;
					int bodyLen = 5;
					b.emitU16(ImpulseIsaTables.OP_WALK_MORSEL, wSub, 0, 0, srcF.reg, 0, 0, rel.relId, bodyLen);
					b.emitU16(ImpulseIsaTables.OP_GATHER_NODE_ATTR, ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_VEC, 0, 12,
							tgtVecReg, 0, 0, tgtDom, ai.attrId);
					b.emit(ImpulseIsaTables.OP_VEC_CMP, cmpOpToVecCmpSubop(cmpOp), ImpulseIsaTables.FLAG_SCALAR_RHS, 13,
							12, rhsVal.reg, 0, 0);
					b.emit(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_B2F, 0, 9, 13, 0, 0, 0);
					b.emitU16(ImpulseIsaTables.OP_MORSEL_COMMIT, ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_FRONTIER,
							ImpulseIsaTables.FLAG_MASKED_S3, dstF, tgtVecReg, 0, 9, tgtDom, 0);
					b.emitU16(ImpulseIsaTables.OP_MORSEL_END, 0, 0, 0, 0, 0, 0, rel.relId, bodyLen);
					for (int f = 8; f < 16; f++) {
						if ((outerLiveHighF & (1 << f)) != 0) {
							b.emitU16(ImpulseIsaTables.OP_RELOAD, ImpulseIsaTables.SUBOP_RELOAD_F, 0, f, 0, 0, 0, f - 8,
									0);
						}
					}
					return TypedVal.frontier(dstF, tgtDom);
				}

				int fMid = allocF();
				int wSub = isRev ? ImpulseIsaTables.SUBOP_WALK_REV : ImpulseIsaTables.SUBOP_WALK_FWD;
				b.emitU16(ImpulseIsaTables.OP_WALK, wSub, 0, fMid, srcF.reg, 0, 0, rel.relId, 0);
				TypedVal midF = TypedVal.frontier(fMid, tgtDom);
				pinnedFMask = savedPinF;
				pinF(midF);
				TypedVal[] midHolder = new TypedVal[]{midF};
				return emitSingleNodeFilterWithRhs(tgtDom, false, midHolder, attrName, ai, opStr, cmpOp, rhsVal, lamVar,
						false);
			} finally {
				pinnedRMask = savedPinR;
				pinnedVMask = savedPinV;
			}
		}

		private TypedVal ensureSrcF(int domId, TypedVal[] srcHolder) {
			if (srcHolder[0] == null) {
				int fAll = allocPinnedF();
				b.emitU16(ImpulseIsaTables.OP_INIT_DOMAIN_SPAN, ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN, 0,
						fAll, 0, 0, 0, domId, 0);
				srcHolder[0] = TypedVal.domainAllFrontier(fAll, domId);
			}
			return srcHolder[0];
		}

		private TypedVal evalNodeFilterCore(SExpr e, int domId, boolean isDomainAll, TypedVal[] srcHolder) {
			String attrName = null;
			String opStr = null;
			DecimalBoundaryFolder.CmpOp fastCmpOp = null;
			SExpr rhsExpr = null;
			boolean fastPath = false;
			String lamVar = null;
			SExpr lamBody = null;

			if (e.elems.size() == 5 && e.elems.get(2).kind == Kind.STRING) {
				attrName = e.elems.get(2).text;
				opStr = e.elems.get(3).text;
				fastCmpOp = parseCmpOp(opStr);
				rhsExpr = e.elems.get(4);
				fastPath = true;
			} else if (e.elems.size() == 3 && e.elems.get(2).kind == Kind.LIST
					&& "lambda".equals(e.elems.get(2).elems.get(0).text)) {
				SExpr lam = e.elems.get(2);
				if (lam.elems.size() < 3 || lam.elems.get(1).kind != Kind.LIST || lam.elems.get(1).elems.isEmpty()) {
					throw new IllegalArgumentException("PARSE_ERROR: malformed node-filter lambda");
				}
				lamVar = lam.elems.get(1).elems.get(0).text;
				lamBody = lam.elems.get(2);
				// Fast OP_NODE_FILTER / OP_INDEX_SCAN pushdown for simple (cmpOp (attr u
				// "name") scalarRhs)
				AttrCmp simple = extractSimpleAttrCmp(lamBody, lamVar);
				if (simple != null) {
					attrName = simple.attrName();
					opStr = simple.opStr();
					fastCmpOp = simple.op();
					rhsExpr = simple.rhsExpr();
					fastPath = true;
				}
			} else {
				throw new IllegalArgumentException("PARSE_ERROR: malformed node-filter");
			}

			if (srcHolder[0] != null && srcHolder[0].knownEmpty) {
				if (fastPath) {
					if (fastCmpOp == null) {
						throw new IllegalArgumentException("PARSE_ERROR: unsupported node-filter op '" + opStr + "'");
					}
					resolveNodeAttr(domId, attrName);
				}
				return srcHolder[0];
			}

			// Conjunctive Filter Splitting: flatten nested (and ...), push down indexed
			// BETWEEN ranges and single indexed predicates (on domain-all), then chain
			// residual simple predicates via OP_NODE_FILTER and any remaining general
			// vector predicates via OP_SET_CONVERT.b2f + OP_SET_OP.intersect.
			if (hasOpt(OPT_CONJUNCTIVE_SPLIT) && !fastPath && lamBody != null && lamBody.kind == Kind.LIST
					&& lamBody.elems.size() >= 3 && lamBody.elems.get(0).kind == Kind.SYMBOL
					&& "and".equals(lamBody.elems.get(0).text)) {
				List<SExpr> conjuncts = new ArrayList<>();
				flattenAndConjuncts(lamBody, conjuncts);
				if (conjuncts.size() >= 2) {
					int m = conjuncts.size();
					AttrCmp[] simple = new AttrCmp[m];
					boolean anySimple = false;
					for (int i = 0; i < m; i++) {
						simple[i] = extractSimpleAttrCmp(conjuncts.get(i), lamVar);
						if (simple[i] != null) {
							anySimple = true;
						}
					}
					if (anySimple) {
						return evalSplitConjunctiveFilter(domId, isDomainAll, srcHolder, lamVar, conjuncts, simple);
					}
				}
			}

			if (!fastPath) {
				// General fallback: evaluate lambda body over domain vectors -> BOOL_3VL ->
				// OP_SET_CONVERT.b2f -> OP_SET_OP.intersect with srcF
				TypedVal sf = ensureSrcF(domId, srcHolder);
				if (sf.knownEmpty) {
					return sf;
				}
				return evalGeneralVectorFilter(sf, lamVar, lamBody);
			}

			if (fastCmpOp == null) {
				throw new IllegalArgumentException("PARSE_ERROR: unsupported node-filter op '" + opStr + "'");
			}
			return emitSingleNodeFilter(domId, isDomainAll, srcHolder, attrName, opStr, fastCmpOp, rhsExpr, lamVar,
					true);
		}

		private TypedVal evalSplitConjunctiveFilter(int domId, boolean isDomainAll, TypedVal[] srcHolder, String lamVar,
				List<SExpr> conjuncts, AttrCmp[] simple) {
			int m = conjuncts.size();
			boolean[] consumed = new boolean[m];
			List<IndexPlan> indexPlans = new ArrayList<>();

			// Step A — Identify indexed plans (only when isDomainAll and OPT_INDEX_PUSHDOWN
			// are enabled)
			if (isDomainAll && hasOpt(OPT_INDEX_PUSHDOWN)) {
				// A1: Pair indexed BETWEEN ranges
				for (int i = 0; i < m; i++) {
					if (consumed[i] || simple[i] == null) {
						continue;
					}
					AttrInfo ai = resolveNodeAttr(domId, simple[i].attrName());
					if (!isNumericAttr(ai) || !hasRangeIndex(domId, ai.attrId)) {
						continue;
					}
					DecimalBoundaryFolder.CmpOp opI = simple[i].op();
					if (opI == DecimalBoundaryFolder.CmpOp.GE) {
						for (int j = i + 1; j < m; j++) {
							if (!consumed[j] && simple[j] != null && simple[j].attrName().equals(simple[i].attrName())
									&& (simple[j].op() == DecimalBoundaryFolder.CmpOp.LE
											|| simple[j].op() == DecimalBoundaryFolder.CmpOp.LT)) {
								boolean isCC = simple[j].op() == DecimalBoundaryFolder.CmpOp.LE;
								double sortSel = INDEX_SCAN_MAX_SELECTIVITY;
								if (hasOpt(OPT_COST_BASED_PLANNING)) {
									double loNum = extractConstNumeric(simple[i].rhsExpr());
									double hiNum = extractConstNumeric(simple[j].rhsExpr());
									if (!Double.isNaN(loNum) && !Double.isNaN(hiNum)) {
										double sel = estimateBetweenSelectivity(loadAttrStats(domId, ai.attrId), loNum,
												hiNum, isCC);
										if (!Double.isNaN(sel)) {
											if (sel > INDEX_SCAN_MAX_SELECTIVITY) {
												continue;
											}
											sortSel = sel;
										}
									}
								}
								consumed[i] = true;
								consumed[j] = true;
								indexPlans.add(new BetweenIndexPlan(simple[i].attrName(), ai, isCC, simple[i].rhsExpr(),
										simple[j].rhsExpr(), conjuncts.get(i), conjuncts.get(j), sortSel));
								break;
							}
						}
					} else if (opI == DecimalBoundaryFolder.CmpOp.LE || opI == DecimalBoundaryFolder.CmpOp.LT) {
						for (int j = i + 1; j < m; j++) {
							if (!consumed[j] && simple[j] != null && simple[j].attrName().equals(simple[i].attrName())
									&& simple[j].op() == DecimalBoundaryFolder.CmpOp.GE) {
								boolean isCC = opI == DecimalBoundaryFolder.CmpOp.LE;
								double sortSel = INDEX_SCAN_MAX_SELECTIVITY;
								if (hasOpt(OPT_COST_BASED_PLANNING)) {
									double loNum = extractConstNumeric(simple[j].rhsExpr());
									double hiNum = extractConstNumeric(simple[i].rhsExpr());
									if (!Double.isNaN(loNum) && !Double.isNaN(hiNum)) {
										double sel = estimateBetweenSelectivity(loadAttrStats(domId, ai.attrId), loNum,
												hiNum, isCC);
										if (!Double.isNaN(sel)) {
											if (sel > INDEX_SCAN_MAX_SELECTIVITY) {
												continue;
											}
											sortSel = sel;
										}
									}
								}
								consumed[i] = true;
								consumed[j] = true;
								indexPlans.add(new BetweenIndexPlan(simple[i].attrName(), ai, isCC, simple[j].rhsExpr(),
										simple[i].rhsExpr(), conjuncts.get(i), conjuncts.get(j), sortSel));
								break;
							}
						}
					}
				}
				// A2: Single indexed predicates
				for (int i = 0; i < m; i++) {
					if (consumed[i] || simple[i] == null || simple[i].op() == DecimalBoundaryFolder.CmpOp.NE) {
						continue;
					}
					AttrInfo ai = resolveNodeAttr(domId, simple[i].attrName());
					if (isNumericAttr(ai) && hasRangeIndex(domId, ai.attrId)) {
						double sortSel = INDEX_SCAN_MAX_SELECTIVITY;
						if (hasOpt(OPT_COST_BASED_PLANNING)) {
							double rhsNum = extractConstNumeric(simple[i].rhsExpr());
							if (!Double.isNaN(rhsNum)) {
								double sel = estimateScalarSelectivity(loadAttrStats(domId, ai.attrId), simple[i].op(),
										rhsNum);
								if (!Double.isNaN(sel)) {
									if (sel > INDEX_SCAN_MAX_SELECTIVITY) {
										continue;
									}
									sortSel = sel;
								}
							}
						}
						consumed[i] = true;
						indexPlans.add(new SingleIndexPlan(simple[i].attrName(), ai, simple[i].opStr(), simple[i].op(),
								simple[i].rhsExpr(), conjuncts.get(i), sortSel));
					}
				}
				if (hasOpt(OPT_COST_BASED_PLANNING) && indexPlans.size() > 1) {
					indexPlans.sort(Comparator.comparingDouble(IndexPlan::sortSel));
				}
			}

			// Step B — Collect residual conjuncts in original left-to-right order
			List<AttrCmp> residualSimple = new ArrayList<>();
			List<SExpr> residualGeneral = new ArrayList<>();
			for (int i = 0; i < m; i++) {
				if (!consumed[i]) {
					if (simple[i] != null) {
						residualSimple.add(simple[i]);
					} else {
						residualGeneral.add(conjuncts.get(i));
					}
				}
			}

			// Step C — Emit frontiers & intersect
			TypedVal curF = null;
			int basePinF = pinnedFMask;

			// C1: Emit indexPlans
			for (IndexPlan plan : indexPlans) {
				if (curF != null) {
					pinF(curF);
				}
				try {
					TypedVal nextF;
					if (plan instanceof BetweenIndexPlan bp) {
						TypedVal loVal = eval(bp.loExpr());
						int savedPinR = pinR(loVal);
						TypedVal hiVal;
						try {
							hiVal = eval(bp.hiExpr());
						} finally {
							pinnedRMask = savedPinR;
						}
						if (loVal.bank.isVec() || hiVal.bank.isVec()) {
							residualGeneral.add(bp.origExpr1());
							residualGeneral.add(bp.origExpr2());
							continue;
						}
						nextF = emitBetweenIndexScan(domId, bp.attrName(), bp.ai(),
								bp.isBetweenCC() ? "between" : "between-co", bp.isBetweenCC(), loVal, hiVal);
					} else {
						SingleIndexPlan sp = (SingleIndexPlan) plan;
						TypedVal rhsVal = eval(sp.rhsExpr());
						if (rhsVal.bank.isVec()) {
							residualGeneral.add(sp.origExpr());
							continue;
						}
						nextF = emitSingleIndexScan(domId, sp.attrName(), sp.ai(), sp.opStr(), sp.cmpOp(), rhsVal,
								srcHolder[0], true);
						if (nextF == null) {
							continue;
						}
					}
					if (nextF.knownEmpty) {
						return nextF;
					}
					if (curF == null) {
						curF = nextF;
					} else {
						pinF(nextF);
						int mergedF = allocF();
						b.emit(ImpulseIsaTables.OP_SET_OP, ImpulseIsaTables.SUBOP_SET_OP_INTERSECT, 0, mergedF,
								curF.reg, nextF.reg, 0, 0);
						curF = TypedVal.frontier(mergedF, domId);
					}
				} finally {
					pinnedFMask = basePinF;
				}
			}

			// C2: If no index plan materialized a frontier, materialize srcF now
			if (curF == null) {
				curF = ensureSrcF(domId, srcHolder);
			}

			// C3: Emit residualSimple sequentially via OP_NODE_FILTER
			if (hasOpt(OPT_COST_BASED_PLANNING) && residualSimple.size() > 1 && !curF.knownEmpty) {
				record ScoredResidual(AttrCmp cmp, double sortSel) {
				}
				List<ScoredResidual> scored = new ArrayList<>(residualSimple.size());
				for (AttrCmp sc : residualSimple) {
					double sortSel = INDEX_SCAN_MAX_SELECTIVITY;
					double rhsNum = extractConstNumeric(sc.rhsExpr());
					if (!Double.isNaN(rhsNum)) {
						AttrInfo ai = resolveNodeAttr(domId, sc.attrName());
						double sel = estimateScalarSelectivity(loadAttrStats(domId, ai.attrId), sc.op(), rhsNum);
						if (!Double.isNaN(sel)) {
							sortSel = sel;
						}
					}
					scored.add(new ScoredResidual(sc, sortSel));
				}
				scored.sort(Comparator.comparingDouble(ScoredResidual::sortSel));
				for (int i = 0; i < scored.size(); i++) {
					residualSimple.set(i, scored.get(i).cmp());
				}
			}
			for (AttrCmp sc : residualSimple) {
				if (curF.knownEmpty) {
					return curF;
				}
				int stepPinF = pinF(curF);
				try {
					TypedVal[] curHolder = new TypedVal[]{curF};
					curF = emitSingleNodeFilter(domId, false, curHolder, sc.attrName(), sc.opStr(), sc.op(),
							sc.rhsExpr(), lamVar, false);
				} finally {
					pinnedFMask = stepPinF;
				}
			}

			// C4: Emit residualGeneral if non-empty
			if (!residualGeneral.isEmpty()) {
				if (curF.knownEmpty) {
					return curF;
				}
				SExpr remExpr;
				if (residualGeneral.size() == 1) {
					remExpr = residualGeneral.get(0);
				} else {
					List<SExpr> andElems = new ArrayList<>(residualGeneral.size() + 1);
					andElems.add(new SExpr(Kind.SYMBOL, "and", 0L, 0.0, false, null));
					andElems.addAll(residualGeneral);
					remExpr = new SExpr(Kind.LIST, "", 0L, 0.0, false, andElems);
				}
				int stepPinF = pinF(curF);
				try {
					curF = evalGeneralVectorFilter(curF, lamVar, remExpr);
				} finally {
					pinnedFMask = stepPinF;
				}
			}

			return curF;
		}

		private TypedVal evalGeneralVectorFilter(TypedVal inputF, String lamVar, SExpr predExpr) {
			int savedPinInputF = pinF(inputF);
			try {
				String prevVar = this.nodeFilterVar;
				int prevDom = this.nodeFilterDom;
				this.nodeFilterVar = lamVar;
				this.nodeFilterDom = inputF.domId;
				TypedVal predVec;
				try {
					predVec = eval(predExpr);
				} finally {
					this.nodeFilterVar = prevVar;
					this.nodeFilterDom = prevDom;
				}
				if (predVec.isNullLit) {
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0, 0,
							inputF.domId);
					return TypedVal.emptyFrontier(dstF, inputF.domId);
				}
				if (predVec.bank == ValBank.SCALAR_BOOL) {
					if (predVec.isConst) {
						if (predVec.constVal == 0L) {
							int dstF = allocF();
							b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0,
									0, inputF.domId);
							return TypedVal.emptyFrontier(dstF, inputF.domId);
						}
						return inputF;
					}
					int vBroad = allocV();
					b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_DOM_BOOL_3VL,
							ImpulseIsaTables.FLAG_SCALAR_RHS, vBroad, 0, predVec.reg, 0, inputF.domId, 0);
					predVec = TypedVal.vec(ValBank.VEC_BOOL, vBroad, inputF.domId);
				}
				if (predVec.bank != ValBank.VEC_BOOL) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: node-filter predicate must evaluate to BOOL vector, got " + predVec.bank);
				}
				int fPred = allocPinnedF();
				b.emitU16(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_B2F, 0, fPred,
						predVec.reg, 0, 0, inputF.domId, 0);
				int dstF = allocF();
				b.emit(ImpulseIsaTables.OP_SET_OP, ImpulseIsaTables.SUBOP_SET_OP_INTERSECT, 0, dstF, inputF.reg, fPred,
						0, 0);
				return TypedVal.frontier(dstF, inputF.domId);
			} finally {
				pinnedFMask = savedPinInputF;
			}
		}

		private TypedVal emitSingleNodeFilter(int domId, boolean isDomainAll, TypedVal[] srcHolder, String attrName,
				String opStr, DecimalBoundaryFolder.CmpOp cmpOp, SExpr rhsExpr, String lamVar,
				boolean allowIndexPushdown) {
			AttrInfo ai = resolveNodeAttr(domId, attrName);
			boolean effectiveIndexPushdown = allowIndexPushdown;
			if (effectiveIndexPushdown && hasOpt(OPT_INDEX_PUSHDOWN) && hasOpt(OPT_COST_BASED_PLANNING) && isDomainAll
					&& cmpOp != DecimalBoundaryFolder.CmpOp.NE && isNumericAttr(ai)
					&& hasRangeIndex(domId, ai.attrId)) {
				double rhsNum = extractConstNumeric(rhsExpr);
				if (!Double.isNaN(rhsNum)) {
					double sel = estimateScalarSelectivity(loadAttrStats(domId, ai.attrId), cmpOp, rhsNum);
					if (!Double.isNaN(sel) && sel > INDEX_SCAN_MAX_SELECTIVITY) {
						effectiveIndexPushdown = false;
					}
				}
			}
			TypedVal rhsVal = eval(rhsExpr);
			return emitSingleNodeFilterWithRhs(domId, isDomainAll, srcHolder, attrName, ai, opStr, cmpOp, rhsVal,
					lamVar, effectiveIndexPushdown);
		}

		private TypedVal emitSingleNodeFilterWithRhs(int domId, boolean isDomainAll, TypedVal[] srcHolder,
				String attrName, AttrInfo ai, String opStr, DecimalBoundaryFolder.CmpOp cmpOp, TypedVal rhsVal,
				String lamVar, boolean allowIndexPushdown) {
			if (rhsVal.bank.isVec()) {
				// If RHS evaluated to a vector (e.g. a WITH alias), use general vector path
				TypedVal sf = ensureSrcF(domId, srcHolder);
				int savedPinF = pinF(sf);
				int savedPinV = pinV(rhsVal);
				try {
					TypedVal predVec;
					String prevVar = this.nodeFilterVar;
					int prevDom = this.nodeFilterDom;
					this.nodeFilterVar = lamVar != null ? lamVar : "__u";
					this.nodeFilterDom = domId;
					TypedVal colVec;
					try {
						int vCol = allocV();
						b.emitU16(ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.SUBOP_LOAD_COLUMN_NODE_ATTR, 0,
								vCol, 0, 0, 0, domId, ai.attrId);
						colVec = ai.isDecimal()
								? TypedVal.vecDecimal(vCol, domId, ai.precision, ai.scale)
								: TypedVal.vec(attrTypeToVecBank(ai), vCol, domId);
					} finally {
						this.nodeFilterVar = prevVar;
						this.nodeFilterDom = prevDom;
					}
					predVec = evalComparison(opStr, colVec, rhsVal);
					int fPred = allocPinnedF();
					b.emitU16(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_B2F, 0, fPred,
							predVec.reg, 0, 0, domId, 0);
					int dstF = allocF();
					b.emit(ImpulseIsaTables.OP_SET_OP, ImpulseIsaTables.SUBOP_SET_OP_INTERSECT, 0, dstF, sf.reg, fPred,
							0, 0);
					return TypedVal.frontier(dstF, domId);
				} finally {
					pinnedVMask = savedPinV;
					pinnedFMask = savedPinF;
				}
			}

			// Single-predicate auto-pushdown from (node-filter (domain-all "Dom") ...) to
			// OP_INDEX_SCAN when a range secondary index (0x01 Permutation or 0x02 ZoneMap)
			// exists on a numeric column.
			if (allowIndexPushdown && hasOpt(OPT_INDEX_PUSHDOWN) && isDomainAll
					&& cmpOp != DecimalBoundaryFolder.CmpOp.NE && isNumericAttr(ai)
					&& hasRangeIndex(domId, ai.attrId)) {
				return emitSingleIndexScan(domId, attrName, ai, opStr, cmpOp, rhsVal, srcHolder[0], false);
			}

			int savedPinR = pinR(rhsVal);
			int savedPinF = pinF(srcHolder[0]);
			try {
				ValBank colBank = attrTypeToVecBank(ai);
				boolean isU64Col = !ai.isDecimal() && colBank == ValBank.VEC_U64;
				if (ai.isDecimal() || rhsVal.bank.isDecimal()
						|| (isU64Col && rhsVal.bank == ValBank.SCALAR_I64 && rhsVal.isConst && rhsVal.constVal < 0L)) {
					int colPrec;
					int colScale;
					if (ai.isDecimal()) {
						colPrec = ai.precision;
						colScale = ai.scale;
					} else {
						if (!colBank.isInt()) {
							throw new IllegalArgumentException("TYPE_MISMATCH: cannot compare non-decimal column '"
									+ attrName + "' (" + colBank + ") with DECIMAL; use (cast ...)");
						}
						// Exact promotion of INT column to DECIMAL(18, 0)
						colPrec = 18;
						colScale = 0;
					}
					TypedVal decRhs = ensureDecimal(rhsVal, opStr);
					if (decRhs.isConst) {
						// Compile-time boundary folding: zero runtime rescale!
						DecimalBoundaryFolder.FoldedComparison fc;
						if (ai.isDecimal()) {
							fc = DecimalBoundaryFolder.foldComparison(cmpOp, colPrec, colScale, decRhs.constVal,
									decRhs.scale);
						} else if (isU64Col) {
							fc = DecimalBoundaryFolder.foldUint64Comparison(cmpOp, decRhs.constVal, decRhs.scale);
						} else {
							fc = DecimalBoundaryFolder.foldInt64Comparison(cmpOp, decRhs.constVal, decRhs.scale);
						}
						if (fc.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE) {
							int dstF = allocF();
							b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0,
									0, domId);
							return TypedVal.emptyFrontier(dstF, domId);
						}
						if (fc.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE) {
							TypedVal sf = ensureSrcF(domId, srcHolder);
							pinF(sf);
							if (!ai.isNullable()) {
								return sf;
							}
							int dstF = allocF();
							b.emitU16(ImpulseIsaTables.OP_NODE_FILTER, ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NOT_NULL,
									0, dstF, sf.reg, 0, 0, domId, ai.attrId);
							return TypedVal.frontier(dstF, domId);
						}
						int rThresh = allocR();
						if (isU64Col) {
							b.emitLoadConstU64(rThresh, fc.thresholdUnscaled());
						} else {
							b.emitLoadConstI64(rThresh, fc.thresholdUnscaled());
						}
						TypedVal sf = ensureSrcF(domId, srcHolder);
						pinF(sf);
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_NODE_FILTER, cmpOpToNodeFilterSubop(fc.op()),
								ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, sf.reg, rThresh, 0, domId, ai.attrId);
						return TypedVal.frontier(dstF, domId);
					}
					// Dynamic scalar decimal param: rescale if decRhs.scale < colScale
					int rCmp = decRhs.reg;
					if (decRhs.scale < colScale) {
						rCmp = rescaleDecimalUp(decRhs, colScale).reg;
					} else if (decRhs.scale > colScale) {
						throw new IllegalArgumentException("TYPE_MISMATCH: dynamic node-filter parameter scale ("
								+ decRhs.scale + ") exceeds column scale (" + colScale + "); cast parameter first");
					}
					TypedVal sf = ensureSrcF(domId, srcHolder);
					pinF(sf);
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_NODE_FILTER, cmpOpToNodeFilterSubop(cmpOp),
							ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, sf.reg, rCmp, 0, domId, ai.attrId);
					return TypedVal.frontier(dstF, domId);
				}

				if ((colBank.isInt() && rhsVal.bank.isFloat()) || (colBank.isFloat() && rhsVal.bank.isInt())) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: implicit int/float node-filter comparison forbidden; use (cast ...)");
				}
				TypedVal sf = ensureSrcF(domId, srcHolder);
				pinF(sf);
				int dstF = allocF();
				b.emitU16(ImpulseIsaTables.OP_NODE_FILTER, cmpOpToNodeFilterSubop(cmpOp),
						ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, sf.reg, rhsVal.reg, 0, domId, ai.attrId);
				return TypedVal.frontier(dstF, domId);
			} finally {
				pinnedRMask = savedPinR;
				pinnedFMask = savedPinF;
			}
		}

		private TypedVal evalIndexScan(SExpr e) {
			// (index-scan "Domain" "attr" op lo [hi])
			if (e.elems.size() < 5 || e.elems.size() > 6) {
				throw new IllegalArgumentException("PARSE_ERROR: (index-scan \"Domain\" \"attr\" op lo [hi]) expected");
			}
			int domId = resolveDomain(e.elems.get(1).text);
			String attrName = e.elems.get(2).text;
			AttrInfo ai = resolveNodeAttr(domId, attrName);
			String opStr = e.elems.get(3).text;
			boolean isBetweenCC = "between".equals(opStr) || "between_cc".equals(opStr);
			boolean isBetweenCO = "between-co".equals(opStr) || "between_co".equals(opStr);

			if (isBetweenCC || isBetweenCO) {
				if (e.elems.size() != 6) {
					throw new IllegalArgumentException("PARSE_ERROR: index-scan " + opStr + " requires lo and hi");
				}
				TypedVal loVal = eval(e.elems.get(4));
				int savedPin = pinR(loVal);
				TypedVal hiVal;
				try {
					hiVal = eval(e.elems.get(5));
				} finally {
					pinnedRMask = savedPin;
				}
				return emitBetweenIndexScan(domId, attrName, ai, opStr, isBetweenCC, loVal, hiVal);
			}

			DecimalBoundaryFolder.CmpOp cmpOp = parseCmpOp(opStr);
			if (cmpOp == null || cmpOp == DecimalBoundaryFolder.CmpOp.NE) {
				throw new IllegalArgumentException("PARSE_ERROR: unsupported index-scan op '" + opStr + "'");
			}
			TypedVal loVal = eval(e.elems.get(4));
			return emitSingleIndexScan(domId, attrName, ai, opStr, cmpOp, loVal, null, false);
		}

		private TypedVal emitBetweenIndexScan(int domId, String attrName, AttrInfo ai, String opStr,
				boolean isBetweenCC, TypedVal loVal, TypedVal hiVal) {
			int savedPinR = pinR(loVal);
			pinR(hiVal);
			try {
				return emitBetweenIndexScanPinned(domId, attrName, ai, opStr, isBetweenCC, loVal, hiVal);
			} finally {
				pinnedRMask = savedPinR;
			}
		}

		private TypedVal emitBetweenIndexScanPinned(int domId, String attrName, AttrInfo ai, String opStr,
				boolean isBetweenCC, TypedVal loVal, TypedVal hiVal) {
			int dstF = allocF();
			ValBank colBank = attrTypeToVecBank(ai);
			boolean isU64Col = !ai.isDecimal() && colBank == ValBank.VEC_U64;
			if (ai.isDecimal() || loVal.bank.isDecimal() || hiVal.bank.isDecimal()
					|| (isU64Col && ((loVal.bank == ValBank.SCALAR_I64 && loVal.isConst && loVal.constVal < 0L)
							|| (hiVal.bank == ValBank.SCALAR_I64 && hiVal.isConst && hiVal.constVal < 0L)))) {
				int colPrec;
				int colScale;
				if (ai.isDecimal()) {
					colPrec = ai.precision;
					colScale = ai.scale;
				} else {
					if (!colBank.isInt()) {
						throw new IllegalArgumentException("TYPE_MISMATCH: cannot index-scan non-decimal column '"
								+ attrName + "' (" + colBank + ") with DECIMAL; use (cast ...)");
					}
					colPrec = 18;
					colScale = 0;
				}
				TypedVal decLo = ensureDecimal(loVal, opStr);
				TypedVal decHi = ensureDecimal(hiVal, opStr);
				int rLo;
				if (decLo.isConst) {
					DecimalBoundaryFolder.FoldedComparison fcLo;
					if (ai.isDecimal()) {
						fcLo = DecimalBoundaryFolder.foldComparison(DecimalBoundaryFolder.CmpOp.GE, colPrec, colScale,
								decLo.constVal, decLo.scale);
					} else if (isU64Col) {
						fcLo = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.GE,
								decLo.constVal, decLo.scale);
					} else {
						fcLo = DecimalBoundaryFolder.foldInt64Comparison(DecimalBoundaryFolder.CmpOp.GE, decLo.constVal,
								decLo.scale);
					}
					if (fcLo.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE) {
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0, 0,
								domId);
						return TypedVal.emptyFrontier(dstF, domId);
					}
					long loThresh = (fcLo.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE)
							? (ai.isDecimal() ? -(Decimal64.pow10(colPrec) - 1L) : (isU64Col ? 0L : Long.MIN_VALUE))
							: fcLo.thresholdUnscaled();
					if (decLo.reg >= 0 && loThresh == decLo.constVal
							&& (!isU64Col || (decLo.scale == 0 && decLo.constVal >= 0L))) {
						rLo = decLo.reg;
					} else {
						rLo = allocR();
						if (isU64Col) {
							b.emitLoadConstU64(rLo, loThresh);
						} else {
							b.emitLoadConstI64(rLo, loThresh);
						}
					}
				} else {
					if (decLo.scale > colScale) {
						throw new IllegalArgumentException("TYPE_MISMATCH: dynamic index-scan lo scale (" + decLo.scale
								+ ") exceeds column scale (" + colScale + ")");
					}
					rLo = (decLo.scale < colScale) ? rescaleDecimalUp(decLo, colScale).reg : decLo.reg;
				}
				int savedPinLo = pinnedRMask;
				pinnedRMask |= (1 << rLo);
				int rHi;
				int subop = isBetweenCC
						? ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC
						: ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO;
				try {
					if (decHi.isConst) {
						DecimalBoundaryFolder.CmpOp hiCmp = isBetweenCC
								? DecimalBoundaryFolder.CmpOp.LE
								: DecimalBoundaryFolder.CmpOp.LT;
						DecimalBoundaryFolder.FoldedComparison fcHi;
						if (ai.isDecimal()) {
							fcHi = DecimalBoundaryFolder.foldComparison(hiCmp, colPrec, colScale, decHi.constVal,
									decHi.scale);
						} else if (isU64Col) {
							fcHi = DecimalBoundaryFolder.foldUint64Comparison(hiCmp, decHi.constVal, decHi.scale);
						} else {
							fcHi = DecimalBoundaryFolder.foldInt64Comparison(hiCmp, decHi.constVal, decHi.scale);
						}
						if (fcHi.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE) {
							b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0,
									0, domId);
							return TypedVal.emptyFrontier(dstF, domId);
						}
						long hiThresh;
						if (fcHi.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE) {
							hiThresh = ai.isDecimal()
									? (Decimal64.pow10(colPrec) - 1L)
									: (isU64Col ? -1L : Long.MAX_VALUE);
							subop = ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC;
						} else {
							hiThresh = fcHi.thresholdUnscaled();
							subop = (fcHi.op() == DecimalBoundaryFolder.CmpOp.LT)
									? ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO
									: ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC;
						}
						if (decHi.reg >= 0 && hiThresh == decHi.constVal
								&& (!isU64Col || (decHi.scale == 0 && decHi.constVal >= 0L))) {
							rHi = decHi.reg;
						} else {
							rHi = allocR();
							if (isU64Col) {
								b.emitLoadConstU64(rHi, hiThresh);
							} else {
								b.emitLoadConstI64(rHi, hiThresh);
							}
						}
					} else {
						if (decHi.scale > colScale) {
							throw new IllegalArgumentException("TYPE_MISMATCH: dynamic index-scan hi scale ("
									+ decHi.scale + ") exceeds column scale (" + colScale + ")");
						}
						rHi = (decHi.scale < colScale) ? rescaleDecimalUp(decHi, colScale).reg : decHi.reg;
					}
				} finally {
					pinnedRMask = savedPinLo;
				}
				b.emitU16(ImpulseIsaTables.OP_INDEX_SCAN, subop, 0, dstF, 0, rLo, rHi, domId, ai.attrId);
				return TypedVal.frontier(dstF, domId);
			}
			if ((colBank.isInt() && (loVal.bank.isFloat() || hiVal.bank.isFloat()))
					|| (colBank.isFloat() && (loVal.bank.isInt() || hiVal.bank.isInt()))) {
				throw new IllegalArgumentException(
						"TYPE_MISMATCH: implicit int/float index-scan comparison forbidden; use (cast ...)");
			}
			int subop = isBetweenCC
					? ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC
					: ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO;
			b.emitU16(ImpulseIsaTables.OP_INDEX_SCAN, subop, 0, dstF, 0, loVal.reg, hiVal.reg, domId, ai.attrId);
			return TypedVal.frontier(dstF, domId);
		}

		private TypedVal emitSingleIndexScan(int domId, String attrName, AttrInfo ai, String opStr,
				DecimalBoundaryFolder.CmpOp cmpOp, TypedVal loVal, TypedVal existingAllF, boolean allowAlwaysTrueNoOp) {
			int savedPinR = pinR(loVal);
			int savedPinF = pinF(existingAllF);
			try {
				return emitSingleIndexScanPinned(domId, attrName, ai, opStr, cmpOp, loVal, existingAllF,
						allowAlwaysTrueNoOp);
			} finally {
				pinnedRMask = savedPinR;
				pinnedFMask = savedPinF;
			}
		}

		private TypedVal emitSingleIndexScanPinned(int domId, String attrName, AttrInfo ai, String opStr,
				DecimalBoundaryFolder.CmpOp cmpOp, TypedVal loVal, TypedVal existingAllF, boolean allowAlwaysTrueNoOp) {
			ValBank colBank = attrTypeToVecBank(ai);
			boolean isU64Col = !ai.isDecimal() && colBank == ValBank.VEC_U64;
			if (ai.isDecimal() || loVal.bank.isDecimal()
					|| (isU64Col && loVal.bank == ValBank.SCALAR_I64 && loVal.isConst && loVal.constVal < 0L)) {
				int colPrec;
				int colScale;
				if (ai.isDecimal()) {
					colPrec = ai.precision;
					colScale = ai.scale;
				} else {
					if (!colBank.isInt()) {
						throw new IllegalArgumentException("TYPE_MISMATCH: cannot index-scan non-decimal column '"
								+ attrName + "' (" + colBank + ") with DECIMAL; use (cast ...)");
					}
					colPrec = 18;
					colScale = 0;
				}
				TypedVal decLo = ensureDecimal(loVal, opStr);
				if (decLo.isConst) {
					DecimalBoundaryFolder.FoldedComparison fc;
					if (ai.isDecimal()) {
						fc = DecimalBoundaryFolder.foldComparison(cmpOp, colPrec, colScale, decLo.constVal,
								decLo.scale);
					} else if (isU64Col) {
						fc = DecimalBoundaryFolder.foldUint64Comparison(cmpOp, decLo.constVal, decLo.scale);
					} else {
						fc = DecimalBoundaryFolder.foldInt64Comparison(cmpOp, decLo.constVal, decLo.scale);
					}
					if (fc.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE) {
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dstF, 0, 0, 0, 0,
								domId);
						return TypedVal.emptyFrontier(dstF, domId);
					}
					if (fc.kind() == DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE) {
						if (!ai.isNullable()) {
							if (allowAlwaysTrueNoOp) {
								return null;
							}
							if (existingAllF != null) {
								return existingAllF;
							}
							int dstF = allocF();
							b.emitU16(ImpulseIsaTables.OP_INIT_DOMAIN_SPAN,
									ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN, 0, dstF, 0, 0, 0, domId, 0);
							return TypedVal.domainAllFrontier(dstF, domId);
						}
						int fAll;
						if (existingAllF != null) {
							fAll = existingAllF.reg;
						} else {
							fAll = allocPinnedF();
							b.emitU16(ImpulseIsaTables.OP_INIT_DOMAIN_SPAN,
									ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN, 0, fAll, 0, 0, 0, domId, 0);
						}
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_NODE_FILTER, ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NOT_NULL, 0,
								dstF, fAll, 0, 0, domId, ai.attrId);
						return TypedVal.frontier(dstF, domId);
					}
					int rThresh;
					if (decLo.reg >= 0 && fc.thresholdUnscaled() == decLo.constVal
							&& (!isU64Col || (decLo.scale == 0 && decLo.constVal >= 0L))) {
						rThresh = decLo.reg;
					} else {
						rThresh = allocR();
						if (isU64Col) {
							b.emitLoadConstU64(rThresh, fc.thresholdUnscaled());
						} else {
							b.emitLoadConstI64(rThresh, fc.thresholdUnscaled());
						}
					}
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_INDEX_SCAN, cmpOpToIndexScanSubop(fc.op()), 0, dstF, 0, rThresh, 0,
							domId, ai.attrId);
					return TypedVal.frontier(dstF, domId);
				}
				int rCmp = decLo.reg;
				if (decLo.scale < colScale) {
					rCmp = rescaleDecimalUp(decLo, colScale).reg;
				} else if (decLo.scale > colScale) {
					throw new IllegalArgumentException("TYPE_MISMATCH: dynamic index-scan parameter scale ("
							+ decLo.scale + ") exceeds column scale (" + colScale + "); cast parameter first");
				}
				int dstF = allocF();
				b.emitU16(ImpulseIsaTables.OP_INDEX_SCAN, cmpOpToIndexScanSubop(cmpOp), 0, dstF, 0, rCmp, 0, domId,
						ai.attrId);
				return TypedVal.frontier(dstF, domId);
			}

			if ((colBank.isInt() && loVal.bank.isFloat()) || (colBank.isFloat() && loVal.bank.isInt())) {
				throw new IllegalArgumentException(
						"TYPE_MISMATCH: implicit int/float index-scan comparison forbidden; use (cast ...)");
			}
			int dstF = allocF();
			b.emitU16(ImpulseIsaTables.OP_INDEX_SCAN, cmpOpToIndexScanSubop(cmpOp), 0, dstF, 0, loVal.reg, 0, domId,
					ai.attrId);
			return TypedVal.frontier(dstF, domId);
		}

		private TypedVal evalEdgeStream(SExpr e) {
			// (edge-stream :fwd|:rev "REL" f (lambda (src tgt edge) stmt...))
			String dir = e.elems.get(1).text;
			if (!":fwd".equals(dir) && !":rev".equals(dir)) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: edge-stream direction must be :fwd or :rev, got '" + dir + "'");
			}
			boolean isRev = ":rev".equals(dir);
			String relName = e.elems.get(2).text;
			RelInfo rel = resolveRel(relName);
			validateWalkTopology(rel, dir);
			TypedVal srcF = eval(e.elems.get(3));
			if (srcF.bank != ValBank.FRONTIER) {
				throw new IllegalArgumentException("TYPE_MISMATCH: edge-stream expects frontier");
			}
			if (srcF.reg >= 8) {
				throw new IllegalStateException(
						"REGISTER_EXHAUSTION: edge-stream source frontier must be in F0..F7, got F" + srcF.reg);
			}
			int expectedSrc = isRev ? rel.tgtDom : rel.srcDom;
			if (srcF.domId != expectedSrc) {
				throw new IllegalArgumentException(
						"DOMAIN_MISMATCH: edge-stream source frontier domain mismatch on '" + relName + "'");
			}
			SExpr lam = e.elems.get(4);
			if (lam.kind != Kind.LIST || lam.elems.size() < 3 || !"lambda".equals(lam.elems.get(0).text)) {
				throw new IllegalArgumentException("PARSE_ERROR: edge-stream expects (lambda (src tgt edge) ...)");
			}
			List<SExpr> params = lam.elems.get(1).elems;
			if (params.size() != 3) {
				throw new IllegalArgumentException("PARSE_ERROR: edge-stream lambda requires 3 params (src tgt edge)");
			}
			String srcVar = params.get(0).text;
			String tgtVar = params.get(1).text;
			String edgeVar = params.get(2).text;

			int wSub = isRev ? ImpulseIsaTables.SUBOP_WALK_MORSEL_REV : ImpulseIsaTables.SUBOP_WALK_MORSEL_FWD;
			int savedPinF = pinF(srcF);
			int savedPinV = pinnedVMask;
			int savedPinR = pinnedRMask;
			MorselScope nextMorsel = new MorselScope(rel, isRev, srcVar, tgtVar, edgeVar);
			MorselScope prevMorsel = this.morsel;
			TypedVal result = srcF;
			try {
				// Pre-hoist inline scalar literals / (dec ...) inside the morsel body BEFORE
				// OP_WALK_MORSEL so no OP_LOAD_CONST writes R0..R15 inside the morsel.
				Map<String, TypedVal> dedupHoist = new HashMap<>();
				for (int i = 2; i < lam.elems.size(); i++) {
					SExpr stmt = lam.elems.get(i);
					if (stmt.kind == Kind.LIST && !stmt.elems.isEmpty()) {
						String sh = stmt.elems.get(0).text;
						if ("where".equals(sh) && stmt.elems.size() >= 2) {
							preHoistMorselExpr(stmt.elems.get(1), nextMorsel, dedupHoist);
						} else if ("scatter-add".equals(sh) && stmt.elems.size() >= 4) {
							preHoistMorselExpr(stmt.elems.get(3), nextMorsel, dedupHoist);
						}
					}
				}
				// OP_WALK_MORSEL clears morsel-private F8..F15 and V8..V15 at morsel exit,
				// so spill/reload any live outer high regs around the morsel.
				int outerLiveHighF = liveFMask() & 0xFF00;
				int outerLiveHighV = liveVMask() & 0xFF00;
				int[] fSpillSlots = new int[]{-1, -1, -1, -1, -1, -1, -1, -1};
				int[] vSpillSlots = new int[]{-1, -1, -1, -1, -1, -1, -1, -1};
				for (int f = 8; f < 16; f++) {
					if ((outerLiveHighF & (1 << f)) != 0) {
						int sl = allocSpillSlot();
						if (sl < 0) {
							throw new IllegalStateException("REGISTER_EXHAUSTION: morsel F8..F15 spill slots");
						}
						fSpillSlots[f - 8] = sl;
						b.emitU16(ImpulseIsaTables.OP_SPILL, ImpulseIsaTables.SUBOP_SPILL_F, 0, 0, f, 0, 0, sl, 0);
					}
				}
				for (int v = 8; v < 16; v++) {
					if ((outerLiveHighV & (1 << v)) != 0) {
						int sl = allocSpillSlot();
						if (sl < 0) {
							throw new IllegalStateException("REGISTER_EXHAUSTION: morsel V8..V15 spill slots");
						}
						vSpillSlots[v - 8] = sl;
						b.emitU16(ImpulseIsaTables.OP_SPILL, ImpulseIsaTables.SUBOP_SPILL_V, 0, 0, v, 0, 0, sl, 0);
					}
				}
				int startPc = b.emitU16(ImpulseIsaTables.OP_WALK_MORSEL, wSub, 0, 0, srcF.reg, 0, 0, rel.relId, 0);

				this.morsel = nextMorsel;
				try {
					for (int i = 2; i < lam.elems.size(); i++) {
						SExpr stmt = lam.elems.get(i);
						if (stmt.kind != Kind.LIST || stmt.elems.isEmpty()) {
							throw new IllegalArgumentException("PARSE_ERROR: malformed edge-stream statement");
						}
						String sh = stmt.elems.get(0).text;
						if ("where".equals(sh)) {
							TypedVal pred = eval(stmt.elems.get(1));
							if (pred.bank != ValBank.VEC_BOOL) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: where requires bool vector predicate");
							}
							// Dynamically allocate morsel-local F8..F15 predicate frontier register(s)
							// without colliding with live outer F registers.
							if (this.morsel.predReg < 0) {
								int predF = allocPinnedF();
								b.emit(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_B2F, 0,
										predF, pred.reg, 0, 0, 0);
								this.morsel.predReg = predF;
							} else {
								int tmpF = allocF();
								b.emit(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_B2F, 0, tmpF,
										pred.reg, 0, 0, 0);
								b.emit(ImpulseIsaTables.OP_SET_OP, ImpulseIsaTables.SUBOP_SET_OP_INTERSECT, 0,
										this.morsel.predReg, this.morsel.predReg, tmpF, 0, 0);
							}
						} else if ("scatter-add".equals(sh)) {
							// (scatter-add out_vec tgt val_expr)
							int savedStmtPinV = pinnedVMask;
							try {
								TypedVal outVec = eval(stmt.elems.get(1));
								if (outVec.reg >= 8) {
									throw new IllegalStateException(
											"REGISTER_EXHAUSTION: scatter-add destination must be in V0..V7");
								}
								pinV(outVec);
								String idxSym = stmt.elems.get(2).text;
								int idxReg = this.morsel.cursorReg(idxSym);
								int idxDom = this.morsel.cursorDom(idxSym);
								if (idxReg < 0) {
									throw new IllegalArgumentException(
											"PARSE_ERROR: scatter-add target must be src or tgt cursor, got '" + idxSym
													+ "'");
								}
								if (outVec.domId != 0xFFFF && outVec.domId != idxDom) {
									throw new IllegalArgumentException(
											"DOMAIN_MISMATCH: scatter-add output vector domain (" + outVec.domId
													+ ") does not match cursor '" + idxSym + "' domain (" + idxDom
													+ ")");
								}
								TypedVal valExpr = eval(stmt.elems.get(3));
								int flags = ImpulseIsaTables.FLAG_ACCUM
										| ((this.morsel.predReg >= 0) ? ImpulseIsaTables.FLAG_MASKED_S3 : 0);
								int predR = (this.morsel.predReg >= 0) ? this.morsel.predReg : 0;
								if (outVec.bank.isDecimal() || valExpr.bank.isDecimal()) {
									TypedVal decVal = ensureDecimal(valExpr, "scatter-add");
									if (!outVec.bank.isDecimal()) {
										throw new IllegalArgumentException(
												"TYPE_MISMATCH: scatter-add decimal value into non-decimal accumulator");
									}
									if (decVal.scale < outVec.scale) {
										decVal = rescaleDecimalUp(decVal, outVec.scale);
									} else if (decVal.scale > outVec.scale) {
										// Cast/round down to accumulator scale
										int savedDecPin = pinV(decVal);
										int vRound = allocV();
										pinnedVMask = savedDecPin;
										b.emitVecDecRoundScale(vRound, decVal.reg, decVal.scale - outVec.scale, 0, 0);
										decVal = TypedVal.vecDecimal(vRound, outVec.domId, outVec.precision,
												outVec.scale);
									}
									b.emitMorselCommitScatterAddChk(outVec.reg, idxReg, decVal.reg, flags, predR);
								} else if (outVec.bank == ValBank.VEC_I64 && valExpr.bank == ValBank.VEC_I64) {
									b.emitMorselCommitScatterAddChk(outVec.reg, idxReg, valExpr.reg, flags, predR);
								} else if (outVec.bank == ValBank.VEC_F64 && valExpr.bank == ValBank.VEC_F64) {
									b.emit(ImpulseIsaTables.OP_MORSEL_COMMIT,
											ImpulseIsaTables.SUBOP_MORSEL_COMMIT_SCATTER_ADD, flags, outVec.reg, idxReg,
											valExpr.reg, predR, 0);
								} else {
									throw new IllegalArgumentException(
											"TYPE_MISMATCH: scatter-add requires matching VEC_F64, VEC_I64, or VEC_DECIMAL accumulator and value vectors (got "
													+ outVec.bank + " and " + valExpr.bank + ")");
								}
								result = outVec;
							} finally {
								pinnedVMask = savedStmtPinV;
							}
						} else if ("yield-frontier".equals(sh)) {
							TypedVal outF = eval(stmt.elems.get(1));
							if (outF.bank != ValBank.FRONTIER) {
								throw new IllegalArgumentException("TYPE_MISMATCH: yield-frontier expects frontier");
							}
							if (outF.reg >= 8) {
								throw new IllegalStateException(
										"REGISTER_EXHAUSTION: yield-frontier target must be in F0..F7, got F"
												+ outF.reg);
							}
							pinF(outF);
							mutatedFrontierMask |= (1 << outF.reg);
							String idxSym = stmt.elems.get(2).text;
							int idxReg = this.morsel.cursorReg(idxSym);
							int idxDom = this.morsel.cursorDom(idxSym);
							if (idxReg < 0) {
								throw new IllegalArgumentException(
										"PARSE_ERROR: yield-frontier cursor must be src or tgt cursor, got '" + idxSym
												+ "'");
							}
							if (outF.domId != 0xFFFF && outF.domId != idxDom) {
								throw new IllegalArgumentException(
										"DOMAIN_MISMATCH: yield-frontier output domain (" + outF.domId
												+ ") does not match cursor '" + idxSym + "' domain (" + idxDom + ")");
							}
							int flags = ImpulseIsaTables.FLAG_ACCUM
									| ((this.morsel.predReg >= 0) ? ImpulseIsaTables.FLAG_MASKED_S3 : 0);
							int predR = (this.morsel.predReg >= 0) ? this.morsel.predReg : 0;
							b.emitU16(ImpulseIsaTables.OP_MORSEL_COMMIT,
									ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_FRONTIER, flags, outF.reg, idxReg, 0,
									predR, outF.domId, 0);
							result = TypedVal.frontier(outF.reg, outF.domId);
						} else {
							result = eval(stmt);
						}
					}
				} finally {
					this.morsel = prevMorsel;
				}
				int endPc = b.pc();
				int bodyLen = endPc - startPc;
				b.patchImm16Hi(startPc, bodyLen);
				b.emitU16(ImpulseIsaTables.OP_MORSEL_END, 0, 0, 0, 0, 0, 0, rel.relId, bodyLen);
				b.insertWordsBefore(startPc, nextMorsel.hoistedB);
				for (int v = 8; v < 16; v++) {
					if (vSpillSlots[v - 8] >= 0) {
						b.emitU16(ImpulseIsaTables.OP_RELOAD, ImpulseIsaTables.SUBOP_RELOAD_V, 0, v, 0, 0, 0,
								vSpillSlots[v - 8], 0);
						freeSpillSlot(vSpillSlots[v - 8]);
					}
				}
				for (int f = 8; f < 16; f++) {
					if (fSpillSlots[f - 8] >= 0) {
						b.emitU16(ImpulseIsaTables.OP_RELOAD, ImpulseIsaTables.SUBOP_RELOAD_F, 0, f, 0, 0, 0,
								fSpillSlots[f - 8], 0);
						freeSpillSlot(fSpillSlots[f - 8]);
					}
				}
				return result;
			} finally {
				pinnedFMask = savedPinF;
				pinnedVMask = savedPinV;
				pinnedRMask = savedPinR;
			}
		}

		private boolean isMorselScalarOnly(SExpr node, MorselScope scope) {
			if (node == null) {
				return false;
			}
			return switch (node.kind) {
				case INT, FLOAT, BOOL, STRING, NULL -> true;
				case SYMBOL, PARAM -> {
					if (node.text.equals(scope.srcVar) || node.text.equals(scope.tgtVar)
							|| node.text.equals(scope.edgeVar)) {
						yield false;
					}
					TypedVal tv = env.get(node.text);
					yield tv != null && tv.bank.isScalar();
				}
				case LIST -> {
					if (node.elems.isEmpty() || node.elems.get(0).kind != Kind.SYMBOL) {
						yield false;
					}
					String head = node.elems.get(0).text;
					if ("dec".equals(head)) {
						yield true;
					}
					if ("cast".equals(head) && node.elems.size() == 3) {
						yield isMorselScalarOnly(node.elems.get(1), scope);
					}
					yield switch (head) {
						case "+", "-", "*", "/", "safe-div", "neg", "abs", "sqrt", "min", "max", "=", "!=", "<", "<=",
								">", ">=", "and", "or", "not" -> {
							if (node.elems.size() < 2) {
								yield false;
							}
							boolean allScalar = true;
							for (int i = 1; i < node.elems.size(); i++) {
								if (!isMorselScalarOnly(node.elems.get(i), scope)) {
									allScalar = false;
									break;
								}
							}
							yield allScalar;
						}
						default -> false;
					};
				}
				default -> false;
			};
		}

		private static String hoistedConstKey(SExpr node) {
			return switch (node.kind) {
				case INT -> "I:" + node.iVal;
				case FLOAT -> "F:" + Double.doubleToRawLongBits(node.fVal);
				case BOOL -> "B:" + node.bVal;
				case STRING -> "S:" + node.text;
				case NULL -> "N";
				default -> null;
			};
		}

		private void preHoistMorselExpr(SExpr node, MorselScope scope, Map<String, TypedVal> dedup) {
			if (node == null || node.kind == Kind.SYMBOL || node.kind == Kind.PARAM) {
				return;
			}
			if (isMorselScalarOnly(node, scope)) {
				String key = hoistedConstKey(node);
				TypedVal tv = (key != null) ? dedup.get(key) : null;
				if (tv == null) {
					tv = eval(node);
					pinR(tv);
					if (key != null) {
						dedup.put(key, tv);
					}
				}
				scope.hoistedConsts.put(node, tv);
				return;
			}
			if (node.kind != Kind.LIST || node.elems.isEmpty()) {
				return;
			}
			String head = node.elems.get(0).text;
			if ("attr".equals(head) || "edge-attr".equals(head) || "vec-at".equals(head) || "edge-stream".equals(head)
					|| "let".equals(head)) {
				return;
			}
			if ("cast".equals(head) && node.elems.size() >= 2) {
				preHoistMorselExpr(node.elems.get(1), scope, dedup);
				return;
			}
			for (int i = 1; i < node.elems.size(); i++) {
				preHoistMorselExpr(node.elems.get(i), scope, dedup);
			}
		}

		private static boolean exprUsesSymbol(SExpr expr, String sym) {
			if (expr == null) {
				return false;
			}
			if (expr.kind == Kind.SYMBOL || expr.kind == Kind.PARAM) {
				return sym.equals(expr.text);
			}
			if (expr.kind == Kind.LIST && !expr.elems.isEmpty()) {
				SExpr headExpr = expr.elems.get(0);
				if (headExpr.kind == Kind.SYMBOL && "let".equals(headExpr.text) && expr.elems.size() >= 3
						&& expr.elems.get(1).kind == Kind.LIST) {
					for (SExpr bind : expr.elems.get(1).elems) {
						if (bind.kind == Kind.LIST && bind.elems.size() == 2) {
							if (exprUsesSymbol(bind.elems.get(1), sym)) {
								return true;
							}
							if (bind.elems.get(0).kind == Kind.SYMBOL && sym.equals(bind.elems.get(0).text)) {
								return false;
							}
						}
					}
					for (int i = 2; i < expr.elems.size(); i++) {
						if (exprUsesSymbol(expr.elems.get(i), sym)) {
							return true;
						}
					}
					return false;
				}
				if (headExpr.kind == Kind.SYMBOL && "lambda".equals(headExpr.text) && expr.elems.size() >= 3
						&& expr.elems.get(1).kind == Kind.LIST) {
					for (SExpr param : expr.elems.get(1).elems) {
						if (param.kind == Kind.SYMBOL && sym.equals(param.text)) {
							return false;
						}
					}
					for (int i = 2; i < expr.elems.size(); i++) {
						if (exprUsesSymbol(expr.elems.get(i), sym)) {
							return true;
						}
					}
					return false;
				}
				for (SExpr ch : expr.elems) {
					if (exprUsesSymbol(ch, sym)) {
						return true;
					}
				}
			}
			return false;
		}

		private static boolean isUsedAfter(String sym, List<SExpr> bindings, int nextBindIdx, List<SExpr> bodyForms,
				int nextBodyIdx) {
			if (bindings != null) {
				for (int j = nextBindIdx; j < bindings.size(); j++) {
					SExpr bj = bindings.get(j);
					if (bj.kind == Kind.LIST && bj.elems.size() == 2) {
						if (exprUsesSymbol(bj.elems.get(1), sym)) {
							return true;
						}
						if (bj.elems.get(0).kind == Kind.SYMBOL && sym.equals(bj.elems.get(0).text)) {
							return false;
						}
					}
				}
			}
			for (int j = nextBodyIdx; j < bodyForms.size(); j++) {
				if (exprUsesSymbol(bodyForms.get(j), sym)) {
					return true;
				}
			}
			return false;
		}

		private void pruneDeadLocals(Map<String, TypedVal> scopeLocal, List<SExpr> bindings, int nextBindIdx,
				List<SExpr> bodyForms, int nextBodyIdx) {
			Iterator<Map.Entry<String, TypedVal>> it = scopeLocal.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, TypedVal> entry = it.next();
				String sym = entry.getKey();
				if (!isUsedAfter(sym, bindings, nextBindIdx, bodyForms, nextBodyIdx)) {
					releaseEnv(entry.getValue());
					env.remove(sym);
					it.remove();
				}
			}
		}

		private static void recordSymbolLastUse(SExpr node, int stepIdx, Map<String, Integer> lastUse,
				Set<String> shadowed) {
			if (node == null) {
				return;
			}
			if (node.kind == Kind.SYMBOL || node.kind == Kind.PARAM) {
				if (shadowed != null && shadowed.contains(node.text)) {
					return;
				}
				Integer cur = lastUse.get(node.text);
				if (cur == null || stepIdx > cur) {
					lastUse.put(node.text, stepIdx);
				}
				return;
			}
			if (node.kind != Kind.LIST || node.elems.isEmpty()) {
				return;
			}
			SExpr h = node.elems.get(0);
			if (h.kind == Kind.SYMBOL && "let".equals(h.text) && node.elems.size() >= 3
					&& node.elems.get(1).kind == Kind.LIST) {
				Set<String> inner = (shadowed == null) ? new HashSet<>() : new HashSet<>(shadowed);
				for (SExpr bnd : node.elems.get(1).elems) {
					if (bnd.kind == Kind.LIST && bnd.elems.size() == 2) {
						recordSymbolLastUse(bnd.elems.get(1), stepIdx, lastUse, inner);
						if (bnd.elems.get(0).kind == Kind.SYMBOL) {
							inner.add(bnd.elems.get(0).text);
						}
					}
				}
				for (int i = 2; i < node.elems.size(); i++) {
					recordSymbolLastUse(node.elems.get(i), stepIdx, lastUse, inner);
				}
				return;
			}
			if (h.kind == Kind.SYMBOL && "repeat".equals(h.text) && node.elems.size() == 4
					&& node.elems.get(2).kind == Kind.LIST && node.elems.get(2).elems.size() == 2) {
				recordSymbolLastUse(node.elems.get(1), stepIdx, lastUse, shadowed);
				recordSymbolLastUse(node.elems.get(2).elems.get(1), stepIdx, lastUse, shadowed);
				Set<String> inner = (shadowed == null) ? new HashSet<>() : new HashSet<>(shadowed);
				if (node.elems.get(2).elems.get(0).kind == Kind.SYMBOL) {
					inner.add(node.elems.get(2).elems.get(0).text);
				}
				recordSymbolLastUse(node.elems.get(3), stepIdx, lastUse, inner);
				return;
			}
			if (h.kind == Kind.SYMBOL && "fixpoint".equals(h.text) && node.elems.size() >= 3
					&& node.elems.get(1).kind == Kind.LIST && node.elems.get(1).elems.size() == 2) {
				recordSymbolLastUse(node.elems.get(1).elems.get(1), stepIdx, lastUse, shadowed);
				Set<String> inner = (shadowed == null) ? new HashSet<>() : new HashSet<>(shadowed);
				if (node.elems.get(1).elems.get(0).kind == Kind.SYMBOL) {
					inner.add(node.elems.get(1).elems.get(0).text);
				}
				for (int i = 2; i < node.elems.size(); i++) {
					recordSymbolLastUse(node.elems.get(i), stepIdx, lastUse, inner);
				}
				return;
			}
			if (h.kind == Kind.SYMBOL && "fixpoint-multi".equals(h.text) && node.elems.size() >= 4
					&& node.elems.get(1).kind == Kind.LIST) {
				Set<String> inner = (shadowed == null) ? new HashSet<>() : new HashSet<>(shadowed);
				for (SExpr bnd : node.elems.get(1).elems) {
					if (bnd.kind == Kind.LIST && bnd.elems.size() == 2) {
						recordSymbolLastUse(bnd.elems.get(1), stepIdx, lastUse, shadowed);
						if (bnd.elems.get(0).kind == Kind.SYMBOL) {
							inner.add(bnd.elems.get(0).text);
						}
					}
				}
				for (int i = 2; i < node.elems.size(); i++) {
					recordSymbolLastUse(node.elems.get(i), stepIdx, lastUse, inner);
				}
				return;
			}
			if (h.kind == Kind.SYMBOL && "lambda".equals(h.text) && node.elems.size() >= 3
					&& node.elems.get(1).kind == Kind.LIST) {
				Set<String> inner = (shadowed == null) ? new HashSet<>() : new HashSet<>(shadowed);
				for (SExpr p : node.elems.get(1).elems) {
					if (p.kind == Kind.SYMBOL) {
						inner.add(p.text);
					}
				}
				for (int i = 2; i < node.elems.size(); i++) {
					recordSymbolLastUse(node.elems.get(i), stepIdx, lastUse, inner);
				}
				return;
			}
			for (int i = 1; i < node.elems.size(); i++) {
				recordSymbolLastUse(node.elems.get(i), stepIdx, lastUse, shadowed);
			}
		}

		TypedVal eval(SExpr e) {
			final boolean curTail = inTailPos;
			inTailPos = false;
			if (morsel != null) {
				TypedVal hoisted = morsel.hoistedConsts.get(e);
				if (hoisted != null) {
					return hoisted;
				}
			}
			if (e.kind == Kind.INT) {
				int r = allocR();
				b.emitLoadConstI64(r, e.iVal);
				return TypedVal.constInt(r, e.iVal);
			}
			if (e.kind == Kind.FLOAT) {
				int r = allocR();
				b.emitLoadConstF64(r, e.fVal);
				return TypedVal.constFloat(r, e.fVal);
			}
			if (e.kind == Kind.BOOL) {
				int r = allocR();
				b.emitLoadConstI64(r, e.bVal ? 1L : 0L);
				return TypedVal.constBool(r, e.bVal);
			}
			if (e.kind == Kind.STRING) {
				int r = allocR();
				int cpId = b.addConstPoolStr(e.text);
				b.emit(ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_STR, 0, r, 0, 0, 0,
						cpId);
				return TypedVal.scalar(ValBank.SCALAR_STR, r);
			}
			if (e.kind == Kind.NULL) {
				int r = allocR();
				b.emit(ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.SUBOP_LOAD_CONST_NULL, 0, r, 0, 0, 0, 0);
				return TypedVal.nullLit(r);
			}
			if (e.kind == Kind.SYMBOL || e.kind == Kind.PARAM) {
				TypedVal v = env.get(e.text);
				if (v == null)
					throw new IllegalArgumentException("UNBOUND_SYMBOL: '" + e.text + "'");
				if (v.isLazyParam) {
					int newReg = allocV();
					b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_VEC, 0, newReg, 0, 0, 0,
							v.lazyParamId, v.lazyParamTag);
					return v.asLoadedLazyParam(newReg);
				}
				if (v.isSpilled) {
					if (morsel != null) {
						throw new IllegalStateException("REGISTER_EXHAUSTION: cannot reload spilled outer variable '"
								+ e.text + "' inside edge-stream morsel");
					}
					int slot = v.spillSlot;
					int sub = v.bank.isAnyFrontier() ? 1 : v.bank.isVec() ? 2 : 0;
					int newReg = (sub == 1) ? allocF() : (sub == 2) ? allocV() : allocR();
					b.emitU16(ImpulseIsaTables.OP_RELOAD, sub, 0, newReg, 0, 0, 0, slot, 0);
					TypedVal reloaded = v.asReloaded(newReg);
					Set<String> reloadedNames = new HashSet<>();
					for (Map.Entry<String, TypedVal> entry : env.entrySet()) {
						TypedVal tv = entry.getValue();
						if (tv != null && tv.isSpilled && tv.spillSlot == slot) {
							TypedVal rtv = tv.asReloaded(newReg);
							entry.setValue(rtv);
							retainEnv(rtv);
							reloadedNames.add(entry.getKey());
						}
					}
					for (Map<String, TypedVal> savedEnv : enclosingSavedEnvs) {
						for (String sym : reloadedNames) {
							TypedVal stv = savedEnv.get(sym);
							if (stv != null && stv.isSpilled && stv.spillSlot == slot) {
								savedEnv.put(sym, stv.asReloaded(newReg));
							}
						}
					}
					freeSpillIfUnreferenced(slot);
					v = reloaded;
				}
				if (morsel != null && (v.bank.isAnyFrontier() || v.bank.isVec()) && v.reg >= 8) {
					throw new IllegalStateException("REGISTER_EXHAUSTION: outer variable '" + e.text
							+ "' in high register " + (v.bank.isAnyFrontier() ? "F" : "V") + v.reg
							+ " was spilled around edge-stream morsel and cannot be referenced inside it");
				}
				if (v.bank == ValBank.FRONTIER && v.knownEmpty && (mutatedFrontierMask & (1 << v.reg)) != 0) {
					return TypedVal.frontier(v.reg, v.domId);
				}
				return v;
			}
			if (e.kind != Kind.LIST || e.elems.isEmpty() || e.elems.get(0).kind != Kind.SYMBOL) {
				throw new IllegalArgumentException("PARSE_ERROR: expected form");
			}
			String head = e.elems.get(0).text;

			// Exact decimal literal: (dec "123.45" P S)
			if ("dec".equals(head)) {
				if (e.elems.size() != 4 || e.elems.get(1).kind != Kind.STRING || e.elems.get(2).kind != Kind.INT
						|| e.elems.get(3).kind != Kind.INT) {
					throw new IllegalArgumentException("PARSE_ERROR: (dec \"digits\" P S) expected");
				}
				long pRaw = e.elems.get(2).iVal;
				long sRaw = e.elems.get(3).iVal;
				if (pRaw < 1L || pRaw > 18L || sRaw < 0L || sRaw > pRaw) {
					throw new IllegalArgumentException("PARSE_ERROR: invalid DECIMAL(" + pRaw + ", " + sRaw + ")");
				}
				int p = (int) pRaw;
				int s = (int) sRaw;
				long unscaled = Decimal64.parseUnscaledExact(e.elems.get(1).text, p, s);
				int r = allocR();
				b.emitLoadConstI64(r, unscaled);
				return TypedVal.constDecimal(r, p, s, unscaled);
			}

			if ("let".equals(head)) {
				if (e.elems.size() < 3 || e.elems.get(1).kind != Kind.LIST)
					throw new IllegalArgumentException("PARSE_ERROR: malformed let");
				List<SExpr> bindings = e.elems.get(1).elems;
				int nBinds = bindings.size();
				boolean isTailLet = curTail;
				Map<String, TypedVal> saved = new HashMap<>(env);
				enclosingSavedEnvs.push(saved);
				Set<String> localNames = new LinkedHashSet<>();
				Map<String, TypedVal> releasedOuter = new HashMap<>();

				// O(N) single-pass reverse liveness scan
				int[] bindLastUse = new int[nBinds];
				int totalSteps = nBinds + (e.elems.size() - 2);
				@SuppressWarnings("unchecked")
				List<String>[] expireAtStep = new List[totalSteps];
				Map<String, Integer> activeLocalLastUse = new HashMap<>();
				if (hasOpt(OPT_REGISTER_REUSE)) {
					Map<String, Integer> nextUse = new HashMap<>();
					for (int bi = e.elems.size() - 1; bi >= 2; bi--) {
						int step = nBinds + (bi - 2);
						recordSymbolLastUse(e.elems.get(bi), step, nextUse, null);
					}
					for (int i = nBinds - 1; i >= 0; i--) {
						SExpr bind = bindings.get(i);
						if (bind.kind == Kind.LIST && bind.elems.size() == 2 && bind.elems.get(0).kind == Kind.SYMBOL) {
							String bname = bind.elems.get(0).text;
							Integer lu = nextUse.get(bname);
							bindLastUse[i] = (lu != null) ? lu : 0;
							nextUse.remove(bname);
							recordSymbolLastUse(bind.elems.get(1), i, nextUse, null);
						}
					}
				}

				try {
					for (int i = 0; i < nBinds; i++) {
						SExpr bind = bindings.get(i);
						if (bind.kind != Kind.LIST || bind.elems.size() != 2 || bind.elems.get(0).kind != Kind.SYMBOL)
							throw new IllegalArgumentException("PARSE_ERROR: malformed let binding");
						String bname = bind.elems.get(0).text;
						inTailPos = false;
						TypedVal bval = eval(bind.elems.get(1));

						// Expire any locals whose last use was step i
						if (hasOpt(OPT_REGISTER_REUSE) && expireAtStep[i] != null) {
							for (String sym : expireAtStep[i]) {
								Integer lu = activeLocalLastUse.get(sym);
								if (lu != null && lu <= i) {
									TypedVal cur = env.remove(sym);
									if (cur != null) {
										if (cur.isSpilled) {
											freeSpillIfUnreferenced(cur.spillSlot);
										} else {
											releaseEnv(cur);
										}
									}
									activeLocalLastUse.remove(sym);
									localNames.remove(sym);
								}
							}
						}

						// In tail-position let, release shadowed outer binding's refcount immediately
						if (isTailLet && !localNames.contains(bname) && saved.containsKey(bname)
								&& !releasedOuter.containsKey(bname)) {
							TypedVal outerCur = env.get(bname);
							if (outerCur != null) {
								if (!outerCur.isSpilled) {
									releaseEnv(outerCur);
								}
								releasedOuter.put(bname, outerCur);
							}
						}

						if (!hasOpt(OPT_REGISTER_REUSE) || bindLastUse[i] > i) {
							if (localNames.contains(bname)) {
								TypedVal prev = env.remove(bname);
								if (prev != null) {
									if (prev.isSpilled) {
										freeSpillIfUnreferenced(prev.spillSlot);
									} else {
										releaseEnv(prev);
									}
								}
							}
							retainEnv(bval);
							localNames.add(bname);
							env.put(bname, bval);
							if (hasOpt(OPT_REGISTER_REUSE)) {
								int lu = bindLastUse[i];
								activeLocalLastUse.put(bname, lu);
								if (lu < totalSteps) {
									if (expireAtStep[lu] == null) {
										expireAtStep[lu] = new ArrayList<>();
									}
									expireAtStep[lu].add(bname);
								}
							}
						} else {
							if (localNames.remove(bname)) {
								TypedVal prev = env.remove(bname);
								if (prev != null) {
									if (prev.isSpilled) {
										freeSpillIfUnreferenced(prev.spillSlot);
									} else {
										releaseEnv(prev);
									}
								}
							} else {
								env.remove(bname);
							}
							activeLocalLastUse.remove(bname);
						}
					}
					TypedVal last = null;
					for (int i = 2; i < e.elems.size(); i++) {
						int step = nBinds + (i - 2);
						inTailPos = isTailLet && (i + 1 == e.elems.size());
						last = eval(e.elems.get(i));
						if (hasOpt(OPT_REGISTER_REUSE) && expireAtStep[step] != null) {
							for (String sym : expireAtStep[step]) {
								Integer lu = activeLocalLastUse.get(sym);
								if (lu != null && lu <= step) {
									TypedVal cur = env.remove(sym);
									if (cur != null) {
										if (cur.isSpilled) {
											freeSpillIfUnreferenced(cur.spillSlot);
										} else {
											releaseEnv(cur);
										}
									}
									activeLocalLastUse.remove(sym);
									localNames.remove(sym);
								}
							}
						}
					}
					return last;
				} finally {
					inTailPos = isTailLet;
					for (String sym : localNames) {
						TypedVal cur = env.remove(sym);
						if (cur != null) {
							if (cur.isSpilled) {
								freeSpillIfUnreferenced(cur.spillSlot);
							} else {
								releaseEnv(cur);
							}
						}
					}
					for (String sym : releasedOuter.keySet()) {
						TypedVal outerVal = saved.get(sym);
						if (outerVal != null && !outerVal.isSpilled) {
							retainEnv(outerVal);
						}
					}
					enclosingSavedEnvs.pop();
					env = saved;
				}
			}
			if ("domain-all".equals(head)) {
				int dom = resolveDomain(e.elems.get(1).text);
				int dst = allocF();
				b.emitU16(ImpulseIsaTables.OP_INIT_DOMAIN_SPAN, ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN, 0,
						dst, 0, 0, 0, dom, 0);
				return TypedVal.domainAllFrontier(dst, dom);
			}
			if ("empty-frontier".equals(head)) {
				int dom = resolveDomain(e.elems.get(1).text);
				int dst = allocF();
				b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dst, 0, 0, 0, 0, dom);
				return TypedVal.emptyFrontier(dst, dom);
			}
			if ("seed".equals(head)) {
				int dom = resolveDomain(e.elems.get(1).text);
				int savedPinF = pinnedFMask;
				int dst = allocPinnedF();
				try {
					if (e.elems.size() == 2) {
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dst, 0, 0, 0, 0,
								dom);
						return TypedVal.emptyFrontier(dst, dom);
					}
					TypedVal id0 = eval(e.elems.get(2));
					if (id0.domId != 0xFFFF && id0.domId != dom)
						throw new IllegalArgumentException("DOMAIN_MISMATCH: seed id domain mismatch");
					b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_SINGLE_REG, 0, dst, id0.reg, 0, 0,
							0, dom);
					for (int i = 3; i < e.elems.size(); i++) {
						TypedVal idi = eval(e.elems.get(i));
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_INSERT_REG, 0, dst, idi.reg,
								0, 0, 0, dom);
					}
					return TypedVal.frontier(dst, dom);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("walk".equals(head)) {
				String dir = e.elems.get(1).text;
				String relName = e.elems.get(2).text;
				RelInfo rel = resolveRel(relName);
				validateWalkTopology(rel, dir);
				TypedVal srcF = eval(e.elems.get(3));
				if (srcF.bank != ValBank.FRONTIER)
					throw new IllegalArgumentException("TYPE_MISMATCH: walk expects frontier");

				int savedPinF = pinF(srcF);
				try {
					boolean transPlus = false, transStar = false, hasExcl = false;
					TypedVal exclF = null;
					for (int i = 4; i < e.elems.size(); i++) {
						if (e.elems.get(i).kind == Kind.KEYWORD) {
							String kw = e.elems.get(i).text;
							if (":transitive+".equals(kw))
								transPlus = true;
							else if (":transitive*".equals(kw))
								transStar = true;
							else if (":exclude".equals(kw) && i + 1 < e.elems.size()) {
								exclF = eval(e.elems.get(++i));
								pinF(exclF);
								hasExcl = true;
							}
						}
					}
					if (":both".equals(dir) && (transPlus || transStar)) {
						throw new IllegalArgumentException(
								"PARSE_ERROR: (walk :both ...) does not support :transitive+ or :transitive* directly");
					}
					int expectedSrc = ":rev".equals(dir) ? rel.tgtDom : rel.srcDom;
					int outDom = ":rev".equals(dir) ? rel.srcDom : rel.tgtDom;
					if ((":both".equals(dir) || transPlus || transStar) && rel.srcDom != rel.tgtDom) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: non-endo relation '" + relName + "'");
					}
					if (srcF.domId != expectedSrc) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: walk source frontier domain mismatch on '" + relName + "'");
					}
					if (hasExcl && exclF.domId != outDom) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: walk :exclude frontier domain mismatch");
					}
					if (srcF.knownEmpty) {
						if (outDom == srcF.domId) {
							return srcF;
						}
						int dst = allocF();
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, dst, 0, 0, 0, 0,
								outDom);
						return TypedVal.emptyFrontier(dst, outDom);
					}
					int wsub = ImpulseIsaTables.SUBOP_WALK_FWD;
					if (":fwd".equals(dir)) {
						wsub = transStar
								? ImpulseIsaTables.SUBOP_WALK_FWD_FIXPOINT_STAR
								: (transPlus
										? ImpulseIsaTables.SUBOP_WALK_FWD_FIXPOINT_PLUS
										: ImpulseIsaTables.SUBOP_WALK_FWD);
					} else if (":rev".equals(dir)) {
						wsub = transStar
								? ImpulseIsaTables.SUBOP_WALK_REV_FIXPOINT_STAR
								: (transPlus
										? ImpulseIsaTables.SUBOP_WALK_REV_FIXPOINT_PLUS
										: ImpulseIsaTables.SUBOP_WALK_REV);
					} else if (":both".equals(dir)) {
						wsub = ImpulseIsaTables.SUBOP_WALK_BOTH;
					}
					int dst = allocF();
					int flags = hasExcl ? ImpulseIsaTables.FLAG_MASKED_S3 : 0;
					int s3 = hasExcl ? exclF.reg : 0;
					b.emitU16(ImpulseIsaTables.OP_WALK, wsub, flags, dst, srcF.reg, 0, s3, rel.relId, 0);
					return TypedVal.frontier(dst, outDom);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("set-union".equals(head) || "set-intersect".equals(head) || "set-diff".equals(head)
					|| "set-sym-diff".equals(head)) {
				requireArity(e, 3, head);
				TypedVal a = eval(e.elems.get(1));
				int savedPinF = pinF(a);
				try {
					TypedVal bv = eval(e.elems.get(2));
					pinF(bv);
					if (!a.bank.isAnyFrontier() || !bv.bank.isAnyFrontier())
						throw new IllegalArgumentException("TYPE_MISMATCH: " + head + " requires frontiers");
					if (a.bank != bv.bank)
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: " + head + " cannot mix " + a.bank + " and " + bv.bank);
					if (a.domId != bv.domId)
						throw new IllegalArgumentException("DOMAIN_MISMATCH: set-op domain mismatch");
					if (a.bank == ValBank.FRONTIER) {
						if ("set-intersect".equals(head)) {
							if (a.knownEmpty) {
								return a;
							}
							if (bv.knownEmpty) {
								return bv;
							}
						} else if ("set-diff".equals(head)) {
							if (a.knownEmpty || bv.knownEmpty) {
								return a;
							}
						} else if ("set-union".equals(head)) {
							if (a.knownEmpty) {
								return bv;
							}
							if (bv.knownEmpty) {
								return a;
							}
						}
					}
					int ssub = switch (head) {
						case "set-intersect" -> ImpulseIsaTables.SUBOP_SET_OP_INTERSECT;
						case "set-diff" -> ImpulseIsaTables.SUBOP_SET_OP_DIFF;
						case "set-sym-diff" -> ImpulseIsaTables.SUBOP_SET_OP_SYM_DIFF;
						default -> ImpulseIsaTables.SUBOP_SET_OP_UNION;
					};
					int dst = allocF();
					b.emit(ImpulseIsaTables.OP_SET_OP, ssub, 0, dst, a.reg, bv.reg, 0, 0);
					return a.bank == ValBank.LANE_FRONTIER
							? TypedVal.laneFrontier(dst, a.domId)
							: TypedVal.frontier(dst, a.domId);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("cardinality".equals(head)) {
				TypedVal f = eval(e.elems.get(1));
				if (f.bank != ValBank.FRONTIER)
					throw new IllegalArgumentException("TYPE_MISMATCH: cardinality requires frontier");
				int dst = allocR();
				b.emit(ImpulseIsaTables.OP_SET_CARDINALITY, ImpulseIsaTables.SUBOP_SET_CARDINALITY_CARD_1BIT, 0, dst,
						f.reg, 0, 0, 0);
				return TypedVal.scalar(ValBank.SCALAR_U64, dst);
			}
			if ("contains?".equals(head)) {
				TypedVal f = eval(e.elems.get(1));
				int savedPinF = pinF(f);
				TypedVal id;
				try {
					id = eval(e.elems.get(2));
				} finally {
					pinnedFMask = savedPinF;
				}
				if (f.bank != ValBank.FRONTIER)
					throw new IllegalArgumentException("TYPE_MISMATCH: contains? requires frontier");
				if (id.domId != 0xFFFF && id.domId != f.domId)
					throw new IllegalArgumentException("DOMAIN_MISMATCH: contains? id domain mismatch");
				int savedPinR = pinR(id);
				int dst;
				try {
					dst = allocR();
				} finally {
					pinnedRMask = savedPinR;
				}
				b.emit(ImpulseIsaTables.OP_SET_CONTAINS, ImpulseIsaTables.SUBOP_SET_CONTAINS_CONTAINS_1BIT, 0, dst,
						f.reg, id.reg, 0, 0);
				return TypedVal.scalar(ValBank.SCALAR_BOOL, dst);
			}

			// Columnar attributes & vectors
			if ("load-node-attr".equals(head)) {
				int dom = resolveDomain(e.elems.get(1).text);
				String attrName = e.elems.get(2).text;
				AttrInfo ai = resolveNodeAttr(dom, attrName);
				int dstV = allocV();
				b.emitU16(ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.SUBOP_LOAD_COLUMN_NODE_ATTR, 0, dstV, 0, 0,
						0, dom, ai.attrId);
				if (ai.isDecimal()) {
					return TypedVal.vecDecimal(dstV, dom, ai.precision, ai.scale);
				}
				return TypedVal.vec(attrTypeToVecBank(ai), dstV, dom);
			}
			if ("vec-fill".equals(head)) {
				// (vec-fill "Dom" type val)
				int dom = resolveDomain(e.elems.get(1).text);
				TypeSpec ts = parseScalarTypeSpec(e.elems.get(2));
				TypedVal initVal = eval(e.elems.get(3));
				int dstV = allocV();
				int sub = switch (ts.scalarBank) {
					case SCALAR_I64, SCALAR_DECIMAL -> ImpulseIsaTables.SUBOP_VEC_INIT_DOM_I64;
					case SCALAR_U64 -> ImpulseIsaTables.SUBOP_VEC_INIT_DOM_U64;
					case SCALAR_F64 -> ImpulseIsaTables.SUBOP_VEC_INIT_DOM_F64;
					case SCALAR_BOOL -> ImpulseIsaTables.SUBOP_VEC_INIT_DOM_BOOL_3VL;
					default -> throw new IllegalArgumentException("TYPE_MISMATCH: unsupported vec-fill type");
				};
				if (ts.scalarBank == ValBank.SCALAR_DECIMAL) {
					TypedVal dv = ensureDecimal(initVal, "vec-fill");
					if (dv.isConst && dv.constVal == 0L) {
						b.emitU16(ImpulseIsaTables.OP_VEC_INIT, sub, 0, dstV, 0, 0, 0, dom, 0);
					} else {
						TypedVal castVal = evalCast(dv, ts);
						b.emitU16(ImpulseIsaTables.OP_VEC_INIT, sub, ImpulseIsaTables.FLAG_SCALAR_RHS, dstV, 0,
								castVal.reg, 0, dom, 0);
					}
					return TypedVal.vecDecimal(dstV, dom, ts.precision, ts.scale);
				}
				if (!initVal.bank.isScalar()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: vec-fill initial value must be scalar, got " + initVal.bank);
				}
				TypedVal fillVal = initVal;
				if (ts.scalarBank == ValBank.SCALAR_F64 && initVal.bank.isInt()) {
					fillVal = evalCast(initVal, ts);
				} else if ((ts.scalarBank == ValBank.SCALAR_I64 || ts.scalarBank == ValBank.SCALAR_U64)
						&& initVal.bank.isFloat()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: vec-fill integer vector forbids float initializer; use (cast ...)");
				} else if (ts.scalarBank == ValBank.SCALAR_BOOL && !initVal.bank.isBool() && !initVal.isNullLit) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: vec-fill bool vector requires bool initializer, got " + initVal.bank);
				}
				b.emitU16(ImpulseIsaTables.OP_VEC_INIT, sub, ImpulseIsaTables.FLAG_SCALAR_RHS, dstV, 0, fillVal.reg, 0,
						dom, 0);
				ValBank vb = switch (ts.scalarBank) {
					case SCALAR_U64 -> ValBank.VEC_U64;
					case SCALAR_F64 -> ValBank.VEC_F64;
					case SCALAR_BOOL -> ValBank.VEC_BOOL;
					default -> ValBank.VEC_I64;
				};
				return TypedVal.vec(vb, dstV, dom);
			}
			if ("node-filter".equals(head)) {
				return evalNodeFilter(e);
			}
			if ("index-scan".equals(head)) {
				return evalIndexScan(e);
			}
			if ("edge-stream".equals(head)) {
				return evalEdgeStream(e);
			}
			if ("edge-attr".equals(head)) {
				if (morsel == null) {
					throw new IllegalArgumentException("PARSE_ERROR: edge-attr only valid inside edge-stream");
				}
				String attrName = e.elems.get(2).text;
				AttrInfo ai = resolveEdgeAttr(morsel.rel.name, attrName);
				int dstV = allocV();
				b.emitU16(ImpulseIsaTables.OP_GATHER_EDGE_ATTR, ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_VEC, 0, dstV,
						10, 0, 0, morsel.rel.relId, ai.attrId);
				int edgeDom = morsel.outDom();
				if (ai.isDecimal()) {
					return TypedVal.vecDecimal(dstV, edgeDom, ai.precision, ai.scale);
				}
				return TypedVal.vec(attrTypeToVecBank(ai), dstV, edgeDom);
			}
			if ("attr".equals(head)) {
				String cursor = e.elems.get(1).text;
				String attrName = e.elems.get(2).text;
				if (morsel == null && nodeFilterVar != null && cursor.equals(nodeFilterVar)) {
					AttrInfo ai = resolveNodeAttr(nodeFilterDom, attrName);
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.SUBOP_LOAD_COLUMN_NODE_ATTR, 0, dstV, 0,
							0, 0, nodeFilterDom, ai.attrId);
					if (ai.isDecimal()) {
						return TypedVal.vecDecimal(dstV, nodeFilterDom, ai.precision, ai.scale);
					}
					return TypedVal.vec(attrTypeToVecBank(ai), dstV, nodeFilterDom);
				}
				if (morsel == null) {
					throw new IllegalArgumentException("PARSE_ERROR: attr only valid inside edge-stream/node-filter");
				}
				int idxV = morsel.cursorReg(cursor);
				int domId = morsel.cursorDom(cursor);
				if (idxV < 0) {
					throw new IllegalArgumentException("UNBOUND_SYMBOL: unknown morsel cursor '" + cursor + "'");
				}
				AttrInfo ai = resolveNodeAttr(domId, attrName);
				int dstV = allocV();
				b.emitU16(ImpulseIsaTables.OP_GATHER_NODE_ATTR, ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_VEC, 0, dstV,
						idxV, 0, 0, domId, ai.attrId);
				if (ai.isDecimal()) {
					return TypedVal.vecDecimal(dstV, domId, ai.precision, ai.scale);
				}
				return TypedVal.vec(attrTypeToVecBank(ai), dstV, domId);
			}
			if ("and".equals(head) || "or".equals(head)) {
				if (e.elems.size() < 3) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: (" + head + " a b ...) requires at least 2 operands");
				}
				TypedVal acc = eval(e.elems.get(1));
				for (int i = 2; i < e.elems.size(); i++) {
					int savedPinR = pinR(acc);
					int savedPinV = pinV(acc);
					try {
						TypedVal rhs = eval(e.elems.get(i));
						pinR(rhs);
						pinV(rhs);
						boolean lVec = (acc.bank == ValBank.VEC_BOOL);
						boolean rVec = (rhs.bank == ValBank.VEC_BOOL);
						boolean lSc = (acc.bank == ValBank.SCALAR_BOOL || acc.isNullLit);
						boolean rSc = (rhs.bank == ValBank.SCALAR_BOOL || rhs.isNullLit);
						if (lVec && rVec) {
							if (morsel == null && acc.domId != rhs.domId && acc.domId != 0xFFFF
									&& rhs.domId != 0xFFFF) {
								throw new IllegalArgumentException("DOMAIN_MISMATCH: " + head
										+ " vector domain mismatch (" + acc.domId + " vs " + rhs.domId + ")");
							}
							int dst = allocDstV(acc, rhs, savedPinV);
							int sub = "and".equals(head)
									? ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND
									: ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR;
							b.emit(ImpulseIsaTables.OP_VEC_3VL_OP, sub, 0, dst, acc.reg, rhs.reg, 0, 0);
							acc = TypedVal.vec(ValBank.VEC_BOOL, dst, acc.domId);
						} else if (lVec && rSc) {
							int dst = allocDstV(acc, null, savedPinV);
							int sub = "and".equals(head)
									? ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND
									: ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR;
							b.emit(ImpulseIsaTables.OP_VEC_3VL_OP, sub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst, acc.reg,
									rhs.reg, 0, 0);
							acc = TypedVal.vec(ValBank.VEC_BOOL, dst, acc.domId);
						} else if (lSc && rVec) {
							int dst = allocDstV(rhs, null, savedPinV);
							int sub = "and".equals(head)
									? ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND
									: ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR;
							b.emit(ImpulseIsaTables.OP_VEC_3VL_OP, sub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst, rhs.reg,
									acc.reg, 0, 0);
							acc = TypedVal.vec(ValBank.VEC_BOOL, dst, rhs.domId);
						} else if (lSc && rSc) {
							if (acc.bank == ValBank.SCALAR_BOOL && rhs.bank == ValBank.SCALAR_BOOL && acc.isConst
									&& rhs.isConst && !acc.isNullLit && !rhs.isNullLit) {
								boolean lVal = acc.constVal != 0L;
								boolean rVal = rhs.constVal != 0L;
								boolean res = "and".equals(head) ? (lVal && rVal) : (lVal || rVal);
								int dst = allocDstR(acc, rhs, savedPinR);
								b.emitLoadConstI64(dst, res ? 1L : 0L);
								acc = TypedVal.constBool(dst, res);
							} else {
								int dst = allocDstR(acc, rhs, savedPinR);
								int sub = "and".equals(head)
										? ImpulseIsaTables.SUBOP_SCALAR_3VL_AND
										: ImpulseIsaTables.SUBOP_SCALAR_3VL_OR;
								b.emit(ImpulseIsaTables.OP_SCALAR_3VL, sub, 0, dst, acc.reg, rhs.reg, 0, 0);
								acc = TypedVal.scalar(ValBank.SCALAR_BOOL, dst);
							}
						} else {
							throw new IllegalArgumentException("TYPE_MISMATCH: " + head
									+ " expects BOOL vectors or scalars, got " + acc.bank + " and " + rhs.bank);
						}
					} finally {
						pinnedRMask = savedPinR;
						pinnedVMask = savedPinV;
					}
				}
				return acc;
			}
			if ("not".equals(head)) {
				TypedVal v = eval(e.elems.get(1));
				if (v.bank == ValBank.VEC_BOOL) {
					int dst = allocDstV(v, null, pinnedVMask);
					b.emit(ImpulseIsaTables.OP_VEC_3VL_OP, ImpulseIsaTables.SUBOP_VEC_3VL_OP_NOT, 0, dst, v.reg, 0, 0,
							0);
					return TypedVal.vec(ValBank.VEC_BOOL, dst, v.domId);
				}
				if (v.bank == ValBank.SCALAR_BOOL || v.isNullLit) {
					int dst = allocDstR(v, null, pinnedRMask);
					b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_NOT, 0, dst, v.reg, 0, 0,
							0);
					return TypedVal.scalar(ValBank.SCALAR_BOOL, dst);
				}
				throw new IllegalArgumentException("TYPE_MISMATCH: not expects BOOL vector or scalar, got " + v.bank);
			}
			if ("vec-at".equals(head)) {
				if (morsel == null) {
					throw new IllegalArgumentException("PARSE_ERROR: vec-at only valid inside edge-stream");
				}
				TypedVal vec = eval(e.elems.get(1));
				String cursor = e.elems.get(2).text;
				int idxV = morsel.cursorReg(cursor);
				int cursorDom = morsel.cursorDom(cursor);
				if (idxV < 0) {
					throw new IllegalArgumentException("UNBOUND_SYMBOL: unknown morsel cursor '" + cursor + "'");
				}
				if (vec.domId != 0xFFFF && vec.domId != cursorDom) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: vec-at vector domain (" + vec.domId
							+ ") does not match cursor '" + cursor + "' domain (" + cursorDom + ")");
				}
				int savedPinV = pinV(vec);
				int dstV;
				try {
					dstV = allocV();
				} finally {
					pinnedVMask = savedPinV;
				}
				b.emit(ImpulseIsaTables.OP_GATHER_VEC, ImpulseIsaTables.SUBOP_GATHER_VEC_GATHER, 0, dstV, vec.reg, idxV,
						0, 0);
				return vec.bank.isDecimal()
						? TypedVal.vecDecimal(dstV, vec.domId, vec.precision, vec.scale)
						: TypedVal.vec(vec.bank, dstV, vec.domId);
			}

			// Reductions: (reduce :sum|:min|:max|:avg|:count-valid v [:mask f])
			if ("reduce".equals(head)) {
				String kind = e.elems.get(1).text;
				TypedVal v = eval(e.elems.get(2));
				if (!v.bank.isVec()) {
					throw new IllegalArgumentException("TYPE_MISMATCH: reduce expects vector");
				}
				int savedPinV = pinV(v);
				int savedPinF = pinnedFMask;
				try {
					int flags = 0;
					int maskF = 0;
					if (e.elems.size() >= 5 && ":mask".equals(e.elems.get(3).text)) {
						TypedVal mf = eval(e.elems.get(4));
						if (mf.bank != ValBank.FRONTIER || mf.domId != v.domId) {
							throw new IllegalArgumentException("DOMAIN_MISMATCH: reduce :mask frontier mismatch");
						}
						pinF(mf);
						flags = ImpulseIsaTables.FLAG_MASKED_S3;
						maskF = mf.reg;
					}
					if (v.bank == ValBank.VEC_DECIMAL) {
						if (":sum".equals(kind)) {
							int dst = allocR();
							b.emitVecReduceSumI64Chk(dst, v.reg, flags, maskF);
							return TypedVal.decimal(dst, 18, v.scale);
						}
						if (":min".equals(kind) || ":max".equals(kind)) {
							// Exact signed 64-bit integer min/max loop over active valid lanes (zero f64
							// precision loss above 2^53, 100% 4-way C++/Java/OCaml parity).
							boolean isMin = ":min".equals(kind);
							int savedPinR = pinnedRMask;
							try {
								int rAcc = allocPinnedR();
								int rIdx = allocPinnedR();
								int rLen = allocPinnedR();
								int rOne = allocPinnedR();
								int rCur = allocPinnedR();
								int rTmp = allocPinnedR();

								b.emit(ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.SUBOP_LOAD_CONST_NULL, 0, rAcc,
										0, 0, 0, 0);
								b.emitLoadConstI64(rIdx, 0L);
								b.emitLoadConstI64(rOne, 1L);
								b.emit(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_LEN, 0, rLen,
										v.reg, 0, 0, 0);

								int loopPc = b.pc();
								b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_I64, 0,
										rTmp, rIdx, rLen, 0, 0);
								int jccEndPc = b.emit(ImpulseIsaTables.OP_JCC, 7, 0, 0, rTmp, 0, 0, 0);

								int jccSkipMaskPc = -1;
								if ((flags & ImpulseIsaTables.FLAG_MASKED_S3) != 0) {
									b.emit(ImpulseIsaTables.OP_SET_CONTAINS,
											ImpulseIsaTables.SUBOP_SET_CONTAINS_CONTAINS_1BIT, 0, rTmp, maskF, rIdx, 0,
											0);
									jccSkipMaskPc = b.emit(ImpulseIsaTables.OP_JCC, 7, 0, 0, rTmp, 0, 0, 0);
								}

								b.emit(ImpulseIsaTables.OP_VEC_POINT, ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET, 0, rCur,
										v.reg, rIdx, 0, 0);
								b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NULL, 0,
										rTmp, rCur, 0, 0, 0);
								int jccSkipNullPc = b.emit(ImpulseIsaTables.OP_JCC, 6, 0, 0, rTmp, 0, 0, 0);

								b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NULL, 0,
										rTmp, rAcc, 0, 0, 0);
								int jccTakeFirstPc = b.emit(ImpulseIsaTables.OP_JCC, 6, 0, 0, rTmp, 0, 0, 0);

								if (isMin) {
									b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_I64,
											0, rTmp, rCur, rAcc, 0, 0);
								} else {
									b.emit(ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.SUBOP_SCALAR_3VL_CMP_LT_I64,
											0, rTmp, rAcc, rCur, 0, 0);
								}
								int jccNotBetterPc = b.emit(ImpulseIsaTables.OP_JCC, 7, 0, 0, rTmp, 0, 0, 0);

								int takePc = b.pc();
								b.patchImm32(jccTakeFirstPc, takePc - jccTakeFirstPc);
								b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_R, 0, rAcc, rCur, 0, 0, 0);

								int nextPc = b.pc();
								if (jccSkipMaskPc >= 0) {
									b.patchImm32(jccSkipMaskPc, nextPc - jccSkipMaskPc);
								}
								b.patchImm32(jccSkipNullPc, nextPc - jccSkipNullPc);
								b.patchImm32(jccNotBetterPc, nextPc - jccNotBetterPc);
								b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_ADD, 0,
										rIdx, rIdx, rOne, 0, 0);
								int jmpLoopPc = b.emit(ImpulseIsaTables.OP_JMP, 0, 0, 0, 0, 0, 0, 0);
								b.patchImm32(jmpLoopPc, loopPc - jmpLoopPc);

								int endPc = b.pc();
								b.patchImm32(jccEndPc, endPc - jccEndPc);
								return TypedVal.decimal(rAcc, v.precision, v.scale);
							} finally {
								pinnedRMask = savedPinR;
							}
						}
						if (":count-valid".equals(kind)) {
							int dst = allocR();
							b.emit(ImpulseIsaTables.OP_VEC_REDUCE, ImpulseIsaTables.SUBOP_VEC_REDUCE_COUNT_VALID, flags,
									dst, v.reg, 0, maskF, 0);
							return TypedVal.scalar(ValBank.SCALAR_U64, dst);
						}
						if (":avg".equals(kind) || ":mean".equals(kind)) {
							int rSum = allocR();
							int savedPin = pinnedRMask;
							pinnedRMask |= (1 << rSum);
							int rCnt = allocR();
							pinnedRMask |= (1 << rCnt);
							b.emitVecReduceSumI64Chk(rSum, v.reg, flags, maskF);
							b.emit(ImpulseIsaTables.OP_VEC_REDUCE, ImpulseIsaTables.SUBOP_VEC_REDUCE_COUNT_VALID, flags,
									rCnt, v.reg, 0, maskF, 0);
							int dst = allocR();
							pinnedRMask = savedPin;
							b.emitScalarDecDivSafe(dst, rSum, rCnt);
							return TypedVal.decimal(dst, 18, v.scale);
						}
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: unsupported decimal reduction '" + kind + "'");
					}
					int rsub = switch (kind) {
						case ":sum" -> ImpulseIsaTables.SUBOP_VEC_REDUCE_SUM;
						case ":min" -> ImpulseIsaTables.SUBOP_VEC_REDUCE_MIN;
						case ":max" -> ImpulseIsaTables.SUBOP_VEC_REDUCE_MAX;
						case ":count-valid" -> ImpulseIsaTables.SUBOP_VEC_REDUCE_COUNT_VALID;
						case ":mean", ":avg" -> ImpulseIsaTables.SUBOP_VEC_REDUCE_MEAN;
						default ->
							throw new IllegalArgumentException("PARSE_ERROR: unknown reduce kind '" + kind + "'");
					};
					int dst = allocR();
					b.emit(ImpulseIsaTables.OP_VEC_REDUCE, rsub, flags, dst, v.reg, 0, maskF, 0);
					ValBank outB = ":count-valid".equals(kind) ? ValBank.SCALAR_U64 : ValBank.SCALAR_F64;
					return TypedVal.scalar(outB, dst);
				} finally {
					pinnedVMask = savedPinV;
					pinnedFMask = savedPinF;
				}
			}

			// Unary math & decimal ops
			if ("abs".equals(head) || "neg".equals(head)) {
				TypedVal v = eval(e.elems.get(1));
				if (v.bank.isDecimal()) {
					if (v.bank.isScalar()) {
						int dst = allocDstR(v, null, pinnedRMask);
						if ("abs".equals(head)) {
							b.emitScalarDecAbsChk(dst, v.reg);
						} else {
							b.emitScalarDecNegChk(dst, v.reg);
						}
						return TypedVal.decimal(dst, v.precision, v.scale);
					}
					int dst = allocDstV(v, null, pinnedVMask);
					if ("abs".equals(head)) {
						b.emitVecDecAbsChk(dst, v.reg, 0, 0);
					} else {
						b.emitVecDecNegChk(dst, v.reg, 0, 0);
					}
					return TypedVal.vecDecimal(dst, v.domId, v.precision, v.scale);
				}
				if (v.bank == ValBank.SCALAR_I64) {
					int savedPinR = pinR(v);
					try {
						int rZero = allocPinnedR();
						b.emitLoadConstI64(rZero, 0L);
						if ("neg".equals(head)) {
							int dst = allocR();
							b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_SUB, 0,
									dst, rZero, v.reg, 0, 0);
							return TypedVal.scalar(ValBank.SCALAR_I64, dst);
						} else {
							int rNeg = allocPinnedR();
							b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_SUB, 0,
									rNeg, rZero, v.reg, 0, 0);
							int dst = allocR();
							b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_MAX_S, 0,
									dst, v.reg, rNeg, 0, 0);
							return TypedVal.scalar(ValBank.SCALAR_I64, dst);
						}
					} finally {
						pinnedRMask = savedPinR;
					}
				}
				if (v.bank == ValBank.SCALAR_F64) {
					int dst = allocDstR(v, null, pinnedRMask);
					b.emit(ImpulseIsaTables.OP_SCALAR_FP_ALU,
							"abs".equals(head)
									? ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_ABS
									: ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_NEG,
							0, dst, v.reg, 0, 0, 0);
					return TypedVal.scalar(ValBank.SCALAR_F64, dst);
				}
				if (v.bank == ValBank.VEC_I64) {
					int dst = allocDstV(v, null, pinnedVMask);
					if ("abs".equals(head)) {
						b.emitVecDecAbsChk(dst, v.reg, 0, 0);
					} else {
						b.emitVecDecNegChk(dst, v.reg, 0, 0);
					}
					return TypedVal.vec(ValBank.VEC_I64, dst, v.domId);
				}
				if (v.bank == ValBank.VEC_F64) {
					int dst = allocDstV(v, null, pinnedVMask);
					b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH,
							"abs".equals(head)
									? ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_ABS
									: ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_NEG,
							0, dst, v.reg, 0, 0, 0);
					return TypedVal.vec(ValBank.VEC_F64, dst, v.domId);
				}
				throw new IllegalArgumentException("TYPE_MISMATCH: " + head + " unsupported on " + v.bank);
			}
			if ("log".equals(head) || "exp".equals(head) || "sqrt".equals(head)) {
				TypedVal v = eval(e.elems.get(1));
				if (v.bank.isDecimal()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: transcendental math '" + head + "' forbids DECIMAL; use (cast expr f64)");
				}
				if (v.bank == ValBank.VEC_F64) {
					int dst = allocDstV(v, null, pinnedVMask);
					if ("sqrt".equals(head)) {
						b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_SQRT, 0, dst,
								v.reg, 0, 0, 0);
					} else {
						int esub = "log".equals(head)
								? ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_LOG
								: ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_EXP;
						b.emit(ImpulseIsaTables.OP_VEC_MATH_EXP_LOG, esub, 0, dst, v.reg, 0, 0, 0);
					}
					return TypedVal.vec(ValBank.VEC_F64, dst, v.domId);
				}
				if (v.bank == ValBank.SCALAR_F64 && "sqrt".equals(head)) {
					int dst = allocDstR(v, null, pinnedRMask);
					b.emit(ImpulseIsaTables.OP_SCALAR_FP_ALU, ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SQRT, 0, dst, v.reg,
							0, 0, 0);
					return TypedVal.scalar(ValBank.SCALAR_F64, dst);
				}
				throw new IllegalArgumentException("TYPE_MISMATCH: " + head + " requires f64 vector, got " + v.bank);
			}

			// Binary arithmetic (+, -, *, /, safe-div)
			if ("+".equals(head) || "-".equals(head) || "*".equals(head) || "/".equals(head)
					|| "safe-div".equals(head)) {
				requireArity(e, 3, head);
				TypedVal lhs = eval(e.elems.get(1));
				int savedPinR = pinR(lhs);
				int savedPinV = pinV(lhs);
				TypedVal rhs;
				try {
					rhs = eval(e.elems.get(2));
				} finally {
					pinnedRMask = savedPinR;
					pinnedVMask = savedPinV;
				}
				if (lhs.bank.isDecimal() || rhs.bank.isDecimal()) {
					return evalDecimalBinary(head, lhs, rhs);
				}
				if (lhs.bank.isAnyFrontier() || rhs.bank.isAnyFrontier() || lhs.bank.isStr() || rhs.bank.isStr()
						|| lhs.bank.isBool() || rhs.bank.isBool()) {
					throw new IllegalArgumentException("TYPE_MISMATCH: arithmetic operator '" + head + "' invalid on "
							+ lhs.bank + " and " + rhs.bank);
				}
				boolean li = lhs.bank.isInt();
				boolean ri = rhs.bank.isInt();
				boolean lf = lhs.bank.isFloat();
				boolean rf = rhs.bank.isFloat();
				if ((li && rf) || (lf && ri)) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: implicit int/float mixing forbidden; use (cast ...)");
				}
				if (!lhs.bank.isVec() && !rhs.bank.isVec()) {
					int savedScalarPinR = pinR(lhs);
					pinR(rhs);
					try {
						int dst = allocDstR(lhs, rhs, savedScalarPinR);
						if (li && ri) {
							boolean bothU64 = (lhs.bank == ValBank.SCALAR_U64 && rhs.bank == ValBank.SCALAR_U64);
							if ("safe-div".equals(head)) {
								int divSub = bothU64
										? ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_U
										: ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_S;
								b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, divSub, 0, dst, lhs.reg, rhs.reg, 0, 0);
								return TypedVal.scalar(bothU64 ? ValBank.SCALAR_U64 : ValBank.SCALAR_I64, dst);
							}
							int asub = switch (head) {
								case "-" -> ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_SUB;
								case "*" -> ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_MUL;
								case "/" -> bothU64
										? ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_U
										: ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_S;
								default -> ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_ADD;
							};
							b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, asub, 0, dst, lhs.reg, rhs.reg, 0, 0);
							if (bothU64 && !"/".equals(head)) {
								b.emit(ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_SHR_U,
										0, dst, dst, 0, 1, 0);
							}
							return TypedVal.scalar(bothU64 ? ValBank.SCALAR_U64 : ValBank.SCALAR_I64, dst);
						}
						// OP_SCALAR_FP_ALU.DIV already returns NULL on /0; SAFE_DIV is 3-operand
						// fallback (a/b)??s3.
						int fsub = switch (head) {
							case "-" -> ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SUB;
							case "*" -> ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MUL;
							case "/", "safe-div" -> ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_DIV;
							default -> ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_ADD;
						};
						b.emit(ImpulseIsaTables.OP_SCALAR_FP_ALU, fsub, 0, dst, lhs.reg, rhs.reg, 0, 0);
						return TypedVal.scalar(ValBank.SCALAR_F64, dst);
					} finally {
						pinnedRMask = savedScalarPinR;
					}
				}
				if (lhs.bank.isVec() && rhs.bank.isVec() && morsel == null && lhs.domId != rhs.domId
						&& lhs.domId != 0xFFFF && rhs.domId != 0xFFFF) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: arithmetic operator '" + head
							+ "' vector domain mismatch (" + lhs.domId + " vs " + rhs.domId + ")");
				}
				int outDom = lhs.bank.isVec() ? lhs.domId : rhs.domId;

				// Signed 64-bit integer vector arithmetic: preserve exact TAG_I64 via
				// OP_VEC_DECIMAL_ALU (MORSEL_BODY_OK, zero f64 coercion / precision loss).
				if (li && ri && lhs.bank != ValBank.VEC_U64 && rhs.bank != ValBank.VEC_U64) {
					int savedIntPinR = pinR(lhs);
					int savedIntPinV = pinV(lhs);
					pinR(rhs);
					pinV(rhs);
					try {
						int isub = switch (head) {
							case "-" -> ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_SUB_CHK;
							case "*" -> ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_CHK;
							case "/" -> ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_DIV_ROUND;
							case "safe-div" -> ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_DIV_SAFE;
							default -> ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_ADD_CHK;
						};
						if (lhs.bank.isVec() && rhs.bank.isVec()) {
							int dst = allocDstV(lhs, rhs, savedIntPinV);
							b.emit(ImpulseIsaTables.OP_VEC_DECIMAL_ALU, isub, 0, dst, lhs.reg, rhs.reg, 0, 0);
							return TypedVal.vec(ValBank.VEC_I64, dst, outDom);
						}
						if (lhs.bank.isVec()) {
							int dst = allocDstV(lhs, null, savedIntPinV);
							b.emit(ImpulseIsaTables.OP_VEC_DECIMAL_ALU, isub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst,
									lhs.reg, rhs.reg, 0, 0);
							return TypedVal.vec(ValBank.VEC_I64, dst, outDom);
						}
						// scalar op vecI64
						if ("+".equals(head) || "*".equals(head)) {
							int dst = allocDstV(rhs, null, savedIntPinV);
							b.emit(ImpulseIsaTables.OP_VEC_DECIMAL_ALU, isub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst,
									rhs.reg, lhs.reg, 0, 0);
							return TypedVal.vec(ValBank.VEC_I64, dst, outDom);
						}
						if ("-".equals(head)) {
							// scalar - vecI64 => (-vecI64) + scalar (MORSEL_BODY_OK, no OP_VEC_INIT)
							int negV = allocPinnedV();
							b.emitVecDecNegChk(negV, rhs.reg, 0, 0);
							int dst = allocDstV(rhs, null, savedIntPinV);
							b.emitVecDecAddChk(dst, negV, lhs.reg, ImpulseIsaTables.FLAG_SCALAR_RHS, 0);
							return TypedVal.vec(ValBank.VEC_I64, dst, outDom);
						}
						if (morsel != null) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: scalar / vector integer division is not supported inside edge-stream morsels");
						}
						if (outDom == 0xFFFF) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: scalar / vector integer division requires domain-bound vector");
						}
						int vLhs = allocPinnedV();
						b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_DOM_I64,
								ImpulseIsaTables.FLAG_SCALAR_RHS, vLhs, 0, lhs.reg, 0, outDom, 0);
						int dst = allocDstV(rhs, null, savedIntPinV);
						b.emit(ImpulseIsaTables.OP_VEC_DECIMAL_ALU, isub, 0, dst, vLhs, rhs.reg, 0, 0);
						return TypedVal.vec(ValBank.VEC_I64, dst, outDom);
					} finally {
						pinnedRMask = savedIntPinR;
						pinnedVMask = savedIntPinV;
					}
				}

				int msub = switch (head) {
					case "-" -> ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_SUB;
					case "*" -> ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_MUL;
					case "/", "safe-div" -> ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_DIV;
					default -> ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_ADD;
				};
				if (lhs.bank.isVec() && !rhs.bank.isVec()) {
					int rhsReg = rhs.reg;
					int savedArithPinR = pinR(rhs);
					int savedArithPinV = pinV(lhs);
					try {
						if (rhs.bank.isInt()) {
							rhsReg = emitScalarIntToF64(rhs);
							pinnedRMask |= (1 << rhsReg);
						}
						int dst = allocDstV(lhs, null, savedArithPinV);
						b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, msub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst, lhs.reg,
								rhsReg, 0, 0);
						return TypedVal.vec(ValBank.VEC_F64, dst, outDom);
					} finally {
						pinnedRMask = savedArithPinR;
						pinnedVMask = savedArithPinV;
					}
				}
				if (!lhs.bank.isVec() && rhs.bank.isVec()) {
					int savedArithPinR = pinR(lhs);
					int savedArithPinV = pinV(rhs);
					try {
						int lhsF64Reg = lhs.reg;
						if (lhs.bank.isInt()) {
							lhsF64Reg = emitScalarIntToF64(lhs);
							pinnedRMask |= (1 << lhsF64Reg);
						}
						if ("+".equals(head) || "*".equals(head)) {
							int dst = allocDstV(rhs, null, savedArithPinV);
							b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, msub, ImpulseIsaTables.FLAG_SCALAR_RHS, dst,
									rhs.reg, lhsF64Reg, 0, 0);
							return TypedVal.vec(ValBank.VEC_F64, dst, outDom);
						}
						if ("-".equals(head)) {
							// scalar - vec => (-vec) + scalar (MORSEL_BODY_OK, avoids OP_VEC_INIT)
							int negV = allocPinnedV();
							b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_NEG, 0,
									negV, rhs.reg, 0, 0, 0);
							int dst = allocDstV(rhs, null, savedArithPinV);
							b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, ImpulseIsaTables.SUBOP_VEC_MATH_ARITH_ADD,
									ImpulseIsaTables.FLAG_SCALAR_RHS, dst, negV, lhsF64Reg, 0, 0);
							return TypedVal.vec(ValBank.VEC_F64, dst, outDom);
						}
						if (morsel != null) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: scalar / vector division is not supported inside edge-stream morsels");
						}
						if (outDom == 0xFFFF) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: scalar / vector division requires domain-bound vector");
						}
						int vLhs = allocPinnedV();
						b.emitU16(ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.SUBOP_VEC_INIT_DOM_F64,
								ImpulseIsaTables.FLAG_SCALAR_RHS, vLhs, 0, lhsF64Reg, 0, outDom, 0);
						int dst = allocDstV(rhs, null, savedArithPinV);
						b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, msub, 0, dst, vLhs, rhs.reg, 0, 0);
						return TypedVal.vec(ValBank.VEC_F64, dst, outDom);
					} finally {
						pinnedRMask = savedArithPinR;
						pinnedVMask = savedArithPinV;
					}
				}
				int dst = allocDstV(lhs, rhs, savedPinV);
				b.emit(ImpulseIsaTables.OP_VEC_MATH_ARITH, msub, 0, dst, lhs.reg, rhs.reg, 0, 0);
				return TypedVal.vec(ValBank.VEC_F64, dst, outDom);
			}

			// Comparisons (=, !=, <, <=, >, >=)
			if ("=".equals(head) || "!=".equals(head) || "<".equals(head) || "<=".equals(head) || ">".equals(head)
					|| ">=".equals(head)) {
				TypedVal lhs = eval(e.elems.get(1));
				int savedPinR = pinR(lhs);
				int savedPinV = pinV(lhs);
				TypedVal rhs;
				try {
					rhs = eval(e.elems.get(2));
				} finally {
					pinnedRMask = savedPinR;
					pinnedVMask = savedPinV;
				}
				return evalComparison(head, lhs, rhs);
			}

			if ("cast".equals(head)) {
				TypedVal v = eval(e.elems.get(1));
				TypeSpec target = parseScalarTypeSpec(e.elems.get(2));
				return evalCast(v, target);
			}

			if ("collect".equals(head)) {
				requireMinArity(e, 4, "collect");
				String kind = requireKeyword(e.elems.get(1), "collect kind");
				String cname = requireString(e.elems.get(2), "collect name");
				TypedVal v = eval(e.elems.get(3));
				int savedPinR = pinR(v);
				int savedPinF = pinF(v);
				int savedPinV = pinV(v);
				try {
					int csub = switch (kind) {
						case ":frontier-bitset" -> {
							if (v.bank != ValBank.FRONTIER) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: collect :frontier-bitset expects 1-bit FRONTIER, got "
												+ v.bank);
							}
							yield ImpulseIsaTables.SUBOP_COLLECT_FRONTIER_BITSET;
						}
						case ":frontier-ids" -> {
							if (v.bank != ValBank.FRONTIER) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: collect :frontier-ids expects 1-bit FRONTIER, got " + v.bank);
							}
							yield ImpulseIsaTables.SUBOP_COLLECT_FRONTIER_IDS;
						}
						case ":vec" -> {
							if (!v.bank.isVec()) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: collect :vec expects vector, got " + v.bank);
							}
							yield ImpulseIsaTables.SUBOP_COLLECT_VEC;
						}
						case ":scalar" -> {
							if (!v.bank.isScalar()) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: collect :scalar expects scalar, got " + v.bank);
							}
							yield ImpulseIsaTables.SUBOP_COLLECT_SCALAR;
						}
						default ->
							throw new IllegalArgumentException("PARSE_ERROR: unknown collect kind '" + kind + "'");
					};
					int slot = outputSlot++;
					outputNames.add(cname);
					outputSchema.add(v.toOutputMeta(cname));
					if (primaryDomainId < 0 && v.domId >= 0 && v.domId != 0xFFFF) {
						primaryDomainId = v.domId;
					}
					int flags = 0;
					int maskF = 0;
					if (e.elems.size() == 6 && ":mask".equals(e.elems.get(4).text)) {
						TypedVal mf = eval(e.elems.get(5));
						if (mf.bank != ValBank.FRONTIER) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: collect :mask expects frontier, got " + mf.bank);
						}
						if (v.domId != 0xFFFF && mf.domId != 0xFFFF && v.domId != mf.domId) {
							throw new IllegalArgumentException("DOMAIN_MISMATCH: collect :mask domain (" + mf.domId
									+ ") does not match value domain (" + v.domId + ")");
						}
						flags = ImpulseIsaTables.FLAG_MASKED_S3;
						maskF = mf.reg;
					} else if (e.elems.size() != 4) {
						throw new IllegalArgumentException(
								"PARSE_ERROR: malformed collect options (expected optional :mask frontier)");
					}
					b.emitU16(ImpulseIsaTables.OP_COLLECT, csub, flags, 0, v.reg, 0, maskF, slot, 0);
					return v;
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
					pinnedVMask = savedPinV;
				}
			}
			if ("walk-bounded".equals(head)) {
				// (walk-bounded :fwd|:rev|:both "REL" f minHops maxHops)
				requireArity(e, 6, "walk-bounded");
				String dir = requireKeyword(e.elems.get(1), "walk-bounded direction");
				String relName = requireString(e.elems.get(2), "walk-bounded relation");
				RelInfo rel = resolveRel(relName);
				validateWalkTopology(rel, dir);
				requireU16(rel.relId, "walk-bounded relId");
				if (rel.srcDom != rel.tgtDom) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: walk-bounded requires endo relation '" + relName + "'");
				}
				TypedVal srcF = eval(e.elems.get(3));
				if (srcF.bank != ValBank.FRONTIER) {
					throw new IllegalArgumentException("TYPE_MISMATCH: walk-bounded expects frontier");
				}
				if (srcF.domId != rel.srcDom) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: walk-bounded source frontier domain mismatch on '" + relName + "'");
				}
				long minHopsRaw = requireInt(e.elems.get(4), "walk-bounded minHops");
				long maxHopsRaw = requireInt(e.elems.get(5), "walk-bounded maxHops");
				if (minHopsRaw < 0L || maxHopsRaw < minHopsRaw || maxHopsRaw > 64L) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: walk-bounded hops must satisfy 0 <= min <= max <= 64");
				}
				int minHops = (int) minHopsRaw;
				int maxHops = (int) maxHopsRaw;
				if (srcF.knownEmpty) {
					return srcF;
				}
				int wsub = ":rev".equals(dir)
						? ImpulseIsaTables.SUBOP_WALK_REV
						: (":both".equals(dir) ? ImpulseIsaTables.SUBOP_WALK_BOTH : ImpulseIsaTables.SUBOP_WALK_FWD);
				int savedPinF = pinF(srcF);
				try {
					int accF = allocPinnedF();
					if (minHops == 0) {
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, accF, srcF.reg, 0, 0, 0);
					} else {
						b.emitU16(ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.SUBOP_FSEED_EMPTY, 0, accF, 0, 0, 0, 0,
								rel.srcDom);
					}
					int curF = srcF.reg;
					int hopF = (maxHops > 0) ? allocPinnedF() : -1;
					for (int h = 1; h <= maxHops; h++) {
						b.emitU16(ImpulseIsaTables.OP_WALK, wsub, 0, hopF, curF, 0, 0, rel.relId, 0);
						if (h >= minHops) {
							b.emit(ImpulseIsaTables.OP_SET_OP, ImpulseIsaTables.SUBOP_SET_OP_UNION, 0, accF, accF, hopF,
									0, 0);
						}
						curF = hopF;
					}
					return TypedVal.frontier(accF, rel.srcDom);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("set-complement".equals(head)) {
				requireArity(e, 2, "set-complement");
				TypedVal a = eval(e.elems.get(1));
				if (a.bank != ValBank.FRONTIER) {
					throw new IllegalArgumentException("TYPE_MISMATCH: set-complement requires 1-bit FRONTIER");
				}
				int savedPinF = pinF(a);
				try {
					int dst = allocF();
					b.emit(ImpulseIsaTables.OP_SET_COMPLEMENT, 0, 0, dst, a.reg, 0, 0, 0);
					return TypedVal.frontier(dst, a.domId);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("v2f-ids".equals(head)) {
				requireArityRange(e, 2, 3, "v2f-ids");
				TypedVal v = eval(e.elems.get(1));
				if (!v.bank.isVec() || !v.bank.isInt()) {
					throw new IllegalArgumentException("TYPE_MISMATCH: v2f-ids requires integer vector");
				}
				int dom = (e.elems.size() == 3)
						? resolveDomain(requireString(e.elems.get(2), "v2f-ids domain"))
						: v.domId;
				if (dom < 0 || dom == 0xFFFF) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: v2f-ids requires explicit target domain for unaligned ID vector");
				}
				requireU16(dom, "v2f-ids domainId");
				int savedPinV = pinV(v);
				try {
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_V2F_IDS, 0, dstF,
							v.reg, 0, 0, dom, 0);
					return TypedVal.frontier(dstF, dom);
				} finally {
					pinnedVMask = savedPinV;
				}
			}
			if ("f2v-ids".equals(head)) {
				requireArity(e, 2, "f2v-ids");
				TypedVal f = eval(e.elems.get(1));
				if (f.bank != ValBank.FRONTIER) {
					throw new IllegalArgumentException("TYPE_MISMATCH: f2v-ids requires 1-bit FRONTIER");
				}
				int savedPinF = pinF(f);
				try {
					int dstV = allocV();
					b.emit(ImpulseIsaTables.OP_SET_CONVERT, ImpulseIsaTables.SUBOP_SET_CONVERT_F2V_IDS, 0, dstV, f.reg,
							0, 0, 0);
					return TypedVal.vec(ValBank.VEC_U64, dstV, 0xFFFF);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("gather-vec".equals(head)) {
				// (gather-vec vec idxVec)
				requireArity(e, 3, "gather-vec");
				TypedVal vec = eval(e.elems.get(1));
				if (!vec.bank.isVec()) {
					throw new IllegalArgumentException("TYPE_MISMATCH: gather-vec requires vector, got " + vec.bank);
				}
				int savedPinV = pinV(vec);
				try {
					TypedVal idxVec = eval(e.elems.get(2));
					if (!idxVec.bank.isVec() || !idxVec.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: gather-vec index must be integer vector, got " + idxVec.bank);
					}
					pinV(idxVec);
					int dstV = allocV();
					b.emit(ImpulseIsaTables.OP_GATHER_VEC, ImpulseIsaTables.SUBOP_GATHER_VEC_GATHER, 0, dstV, vec.reg,
							idxVec.reg, 0, 0);
					return vec.bank.isDecimal()
							? TypedVal.vecDecimal(dstV, 0xFFFF, vec.precision, vec.scale)
							: TypedVal.vec(vec.bank, dstV, 0xFFFF);
				} finally {
					pinnedVMask = savedPinV;
				}
			}
			if ("const-vec-f64".equals(head)) {
				int n = e.elems.size() - 1;
				double[] vals = new double[n];
				for (int i = 0; i < n; i++) {
					SExpr el = e.elems.get(i + 1);
					if (el.kind == Kind.FLOAT) {
						vals[i] = el.fVal;
					} else if (el.kind == Kind.INT) {
						vals[i] = (double) el.iVal;
					} else {
						throw new IllegalArgumentException(
								"PARSE_ERROR: const-vec-f64 elements must be numeric literals, got " + el.kind);
					}
				}
				int cpId = b.addConstPoolVec(ImpulseVector.ofF64(vals, null));
				int dstV = allocV();
				b.emit(ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_VEC, 0, dstV, 0, 0,
						0, cpId);
				return TypedVal.vec(ValBank.VEC_F64, dstV, 0xFFFF);
			}
			if ("const-vec-u64".equals(head)) {
				int n = e.elems.size() - 1;
				long[] vals = new long[n];
				for (int i = 0; i < n; i++) {
					vals[i] = requireInt(e.elems.get(i + 1), "const-vec-u64 element");
				}
				int cpId = b.addConstPoolVec(ImpulseVector.ofU64(vals, null));
				int dstV = allocV();
				b.emit(ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_VEC, 0, dstV, 0, 0,
						0, cpId);
				return TypedVal.vec(ValBank.VEC_U64, dstV, 0xFFFF);
			}
			if ("top-k".equals(head)) {
				// (top-k :desc|:asc k vec [:mask f] [:scores])
				requireMinArity(e, 4, "top-k");
				String ord = requireKeyword(e.elems.get(1), "top-k order");
				boolean asc = ":asc".equals(ord);
				if (!asc && !":desc".equals(ord)) {
					throw new IllegalArgumentException("PARSE_ERROR: top-k expects :desc or :asc");
				}
				SExpr kExpr = e.elems.get(2);
				TypedVal vec = eval(e.elems.get(3));
				if (!vec.bank.isVec() || (!vec.bank.isFloat() && !vec.bank.isInt() && !vec.bank.isDecimal())) {
					throw new IllegalArgumentException("TYPE_MISMATCH: top-k expects numeric vector, got " + vec.bank);
				}
				int savedPinV = pinV(vec);
				int savedPinF = pinnedFMask;
				int savedPinR = pinnedRMask;
				try {
					TypedVal maskF = null;
					boolean scores = false;
					for (int i = 4; i < e.elems.size(); i++) {
						String kw = requireKeyword(e.elems.get(i), "top-k option");
						if (":mask".equals(kw)) {
							if (i + 1 >= e.elems.size() || maskF != null) {
								throw new IllegalArgumentException("PARSE_ERROR: malformed top-k :mask option");
							}
							maskF = eval(e.elems.get(++i));
							if (maskF.bank != ValBank.FRONTIER) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: top-k :mask expects 1-bit FRONTIER, got " + maskF.bank);
							}
							if (vec.domId != 0xFFFF && maskF.domId != vec.domId) {
								throw new IllegalArgumentException("DOMAIN_MISMATCH: top-k :mask domain (" + maskF.domId
										+ ") does not match vector domain (" + vec.domId + ")");
							}
							pinF(maskF);
						} else if (":scores".equals(kw)) {
							scores = true;
						} else {
							throw new IllegalArgumentException("PARSE_ERROR: unknown top-k option '" + kw + "'");
						}
					}
					int sub = scores
							? (asc ? ImpulseIsaTables.SUBOP_TOP_K_ASC_SCORES : ImpulseIsaTables.SUBOP_TOP_K_DESC_SCORES)
							: (asc ? ImpulseIsaTables.SUBOP_TOP_K_ASC_IDS : ImpulseIsaTables.SUBOP_TOP_K_DESC_IDS);
					int flags = (maskF != null) ? ImpulseIsaTables.FLAG_MASKED_S3 : 0;
					int s3 = (maskF != null) ? maskF.reg : 0;
					if (kExpr.kind == Kind.INT) {
						int kImm = requireU16(kExpr.iVal, "top-k k");
						int dstV = allocV();
						b.emitU16(ImpulseIsaTables.OP_TOP_K, sub, flags, dstV, vec.reg, 0, s3, kImm, 0);
						return TypedVal.vec(scores ? ValBank.VEC_F64 : ValBank.VEC_U64, dstV, 0xFFFF);
					}
					TypedVal kVal = eval(kExpr);
					if (!kVal.bank.isScalar() || !kVal.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: top-k k must be scalar integer, got " + kVal.bank);
					}
					pinR(kVal);
					int dstV = allocV();
					b.emit(ImpulseIsaTables.OP_TOP_K, sub, flags | ImpulseIsaTables.FLAG_SCALAR_RHS, dstV, vec.reg,
							kVal.reg, s3, 0);
					return TypedVal.vec(scores ? ValBank.VEC_F64 : ValBank.VEC_U64, dstV, 0xFFFF);
				} finally {
					pinnedVMask = savedPinV;
					pinnedFMask = savedPinF;
					pinnedRMask = savedPinR;
				}
			}
			if ("spmv".equals(head)) {
				// Canonical: (spmv :fwd|:rev semiring "REL" f [rhs] [:edge-attr "w"] [:mask m]
				// [:accum init] [:fixpoint|:dag])
				// Legacy ImpK shorthand: (spmv :fwd|:rev "REL" f rhs ["edge-attr"])
				if (e.elems.size() < 5) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: spmv expects (spmv :fwd|:rev [semiring] \"REL\" f [rhs] [options...])");
				}
				String dir = requireKeyword(e.elems.get(1), "spmv direction");
				boolean isRev = ":rev".equals(dir);
				if (!isRev && !":fwd".equals(dir)) {
					throw new IllegalArgumentException("PARSE_ERROR: spmv expects :fwd or :rev");
				}
				String semiring;
				String relName;
				SExpr srcFExpr;
				SExpr rhsExpr = null;
				String edgeAttrName = null;
				SExpr weightVecExpr = null;
				SExpr maskExpr = null;
				SExpr accumExpr = null;
				boolean isFixpoint = false;
				boolean isDag = false;

				SExpr arg2 = e.elems.get(2);
				if (arg2.kind == Kind.KEYWORD) {
					semiring = arg2.text;
					if (e.elems.size() < 5) {
						throw new IllegalArgumentException("PARSE_ERROR: spmv missing relation/frontier arguments");
					}
					relName = requireString(e.elems.get(3), "spmv relation");
					srcFExpr = e.elems.get(4);
					int optIdx;
					if (":first-src".equals(semiring)) {
						optIdx = 5;
					} else {
						if (e.elems.size() < 6) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: spmv '" + semiring + "' requires rhs argument");
						}
						rhsExpr = e.elems.get(5);
						optIdx = 6;
					}
					for (int i = optIdx; i < e.elems.size(); i++) {
						String kw = requireKeyword(e.elems.get(i), "spmv option");
						switch (kw) {
							case ":edge-attr" -> {
								if (i + 1 >= e.elems.size()) {
									throw new IllegalArgumentException(
											"PARSE_ERROR: spmv :edge-attr requires attribute name");
								}
								if (edgeAttrName != null) {
									throw new IllegalArgumentException("PARSE_ERROR: duplicate spmv :edge-attr");
								}
								edgeAttrName = requireString(e.elems.get(++i), "spmv edge attr");
							}
							case ":weight-vec" -> {
								if (i + 1 >= e.elems.size()) {
									throw new IllegalArgumentException(
											"PARSE_ERROR: spmv :weight-vec requires vector expression");
								}
								if (weightVecExpr != null) {
									throw new IllegalArgumentException("PARSE_ERROR: duplicate spmv :weight-vec");
								}
								weightVecExpr = e.elems.get(++i);
							}
							case ":mask" -> {
								if (i + 1 >= e.elems.size()) {
									throw new IllegalArgumentException(
											"PARSE_ERROR: spmv :mask requires frontier argument");
								}
								if (maskExpr != null) {
									throw new IllegalArgumentException("PARSE_ERROR: duplicate spmv :mask");
								}
								maskExpr = e.elems.get(++i);
							}
							case ":accum" -> {
								if (i + 1 >= e.elems.size()) {
									throw new IllegalArgumentException(
											"PARSE_ERROR: spmv :accum requires vector argument");
								}
								if (accumExpr != null) {
									throw new IllegalArgumentException("PARSE_ERROR: duplicate spmv :accum");
								}
								accumExpr = e.elems.get(++i);
							}
							case ":fixpoint" -> isFixpoint = true;
							case ":dag" -> isDag = true;
							default ->
								throw new IllegalArgumentException("PARSE_ERROR: unknown spmv option '" + kw + "'");
						}
					}
				} else if (arg2.kind == Kind.STRING) {
					// Backward-compatible ImpK shorthand: (spmv :fwd|:rev "REL" f rhs
					// ["edge-attr"])
					requireArityRange(e, 5, 6, "spmv");
					semiring = ":plus-times";
					relName = arg2.text;
					srcFExpr = e.elems.get(3);
					rhsExpr = e.elems.get(4);
					if (e.elems.size() == 6) {
						edgeAttrName = requireString(e.elems.get(5), "spmv edge attr");
					}
				} else {
					throw new IllegalArgumentException(
							"PARSE_ERROR: spmv expects semiring keyword or relation string as 2nd argument");
				}

				if (isFixpoint && isDag) {
					throw new IllegalArgumentException("PARSE_ERROR: spmv :fixpoint and :dag are mutually exclusive");
				}

				int sub;
				if (isDag) {
					if (!isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MIN_PLUS_DAG;
					} else if (isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_REV_MIN_PLUS_DAG;
					} else if (!isRev && ":max-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MAX_PLUS_DAG;
					} else {
						throw new IllegalArgumentException(
								"PARSE_ERROR: unsupported spmv :dag combination (" + dir + " " + semiring + ")");
					}
				} else if (isFixpoint) {
					if (!isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MIN_PLUS_FIXPOINT;
					} else if (isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_REV_MIN_PLUS_FIXPOINT;
					} else if (!isRev && ":max-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MAX_PLUS_FIXPOINT;
					} else if (isRev && ":max-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_REV_MAX_PLUS_FIXPOINT;
					} else {
						throw new IllegalArgumentException(
								"PARSE_ERROR: unsupported spmv :fixpoint combination (" + dir + " " + semiring + ")");
					}
				} else {
					if (!isRev && ":plus-times".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_PLUS_TIMES;
					} else if (isRev && ":plus-times".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_REV_PLUS_TIMES;
					} else if (!isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MIN_PLUS;
					} else if (isRev && ":min-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_REV_MIN_PLUS;
					} else if (!isRev && ":max-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MAX_PLUS;
					} else if (!isRev && ":max-times".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MAX_TIMES;
					} else if (!isRev && ":min-max".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_MIN_MAX;
					} else if (!isRev && ":first-src".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC;
					} else if (!isRev && ":argmin-plus".equals(semiring)) {
						sub = ImpulseIsaTables.SUBOP_SPMV_FWD_ARGMIN_PLUS;
					} else {
						throw new IllegalArgumentException(
								"PARSE_ERROR: unsupported spmv combination (" + dir + " " + semiring + ")");
					}
				}

				if (accumExpr != null && sub >= ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: spmv :accum is forbidden on :first-src, :argmin-plus, :fixpoint, and :dag");
				}
				if (edgeAttrName != null && weightVecExpr != null) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: spmv :edge-attr and :weight-vec are mutually exclusive");
				}
				if ((edgeAttrName != null || weightVecExpr != null)
						&& sub == ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC) {
					throw new IllegalArgumentException("PARSE_ERROR: spmv :first-src forbids :edge-attr / :weight-vec");
				}

				RelInfo rel = resolveRel(relName);
				if ((isFixpoint || isDag) && rel.srcDom != rel.tgtDom) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: spmv " + (isDag ? ":dag" : ":fixpoint")
							+ " requires endo-relation (src_dom == tgt_dom) on '" + relName + "'");
				}
				// Note: rev_min_plus_dag (subop 14) executes via CSR pull (zero CSC required).
				boolean usesCsc = isRev && sub != ImpulseIsaTables.SUBOP_SPMV_REV_MIN_PLUS_DAG;
				validateWalkTopology(rel, usesCsc ? ":rev" : ":fwd");
				requireU16(rel.relId, "spmv relId");

				int expectedSrcDom = isRev ? rel.tgtDom : rel.srcDom;
				int outDom = isRev ? rel.srcDom : rel.tgtDom;

				int attrId = 0xFFFF;
				if (edgeAttrName != null) {
					AttrInfo ai = resolveEdgeAttr(relName, edgeAttrName);
					attrId = requireU16(ai.attrId, "spmv attrId");
				}

				int savedPinR = pinnedRMask;
				int savedPinF = pinnedFMask;
				int savedPinV = pinnedVMask;
				try {
					if (weightVecExpr != null) {
						TypedVal wv = eval(weightVecExpr);
						if (wv.bank != ValBank.VEC_F64 && wv.bank != ValBank.VEC_I64 && wv.bank != ValBank.VEC_U64) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: spmv :weight-vec expects numeric non-decimal vector");
						}
						pinV(wv);
						attrId = 0xFFE0 | (wv.reg & 0xF);
					}
					TypedVal srcF = eval(srcFExpr);
					if (srcF.bank != ValBank.FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: spmv expects 1-bit FRONTIER, got " + srcF.bank);
					}
					if (srcF.domId != expectedSrcDom) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: spmv source frontier domain mismatch on '" + relName + "'");
					}
					pinF(srcF);

					int flags = 0;
					int s2 = 0;
					if (rhsExpr != null) {
						TypedVal rhs = eval(rhsExpr);
						if (rhs.bank.isVec()) {
							if (rhs.bank == ValBank.VEC_DECIMAL || (!rhs.bank.isFloat() && !rhs.bank.isInt())) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: spmv expects numeric non-decimal vector, got " + rhs.bank);
							}
							if (rhs.domId != 0xFFFF && rhs.domId != expectedSrcDom) {
								throw new IllegalArgumentException(
										"DOMAIN_MISMATCH: spmv vector domain mismatch on '" + relName + "'");
							}
							pinV(rhs);
							s2 = rhs.reg;
						} else if (rhs.bank == ValBank.SCALAR_F64) {
							pinR(rhs);
							s2 = rhs.reg;
							flags |= ImpulseIsaTables.FLAG_SCALAR_RHS;
						} else {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: spmv expects numeric vector or f64 scalar rhs, got " + rhs.bank);
						}
					}

					int s3 = 0;
					if (maskExpr != null) {
						TypedVal maskF = eval(maskExpr);
						if (maskF.bank != ValBank.FRONTIER) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: spmv :mask expects 1-bit FRONTIER, got " + maskF.bank);
						}
						if (maskF.domId != outDom) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: spmv :mask domain mismatch on '" + relName + "'");
						}
						pinF(maskF);
						s3 = maskF.reg;
						flags |= ImpulseIsaTables.FLAG_MASKED_S3;
					}

					TypedVal accumV = null;
					if (accumExpr != null) {
						accumV = eval(accumExpr);
						if (!accumV.bank.isVec() || accumV.bank == ValBank.VEC_DECIMAL
								|| (!accumV.bank.isFloat() && !accumV.bank.isInt())) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: spmv :accum expects numeric non-decimal vector, got "
											+ accumV.bank);
						}
						if (accumV.domId != 0xFFFF && accumV.domId != outDom) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: spmv :accum domain mismatch on '" + relName + "'");
						}
						pinV(accumV);
						flags |= ImpulseIsaTables.FLAG_ACCUM;
					}

					int dstV = allocV();
					if (accumV != null) {
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_V, 0, dstV, accumV.reg, 0, 0, 0);
					}
					b.emitU16(ImpulseIsaTables.OP_SPMV, sub, flags, dstV, srcF.reg, s2, s3, rel.relId, attrId);
					ValBank outBank = (sub == ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC
							|| sub == ImpulseIsaTables.SUBOP_SPMV_FWD_ARGMIN_PLUS) ? ValBank.VEC_U64 : ValBank.VEC_F64;
					return TypedVal.vec(outBank, dstV, outDom);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
					pinnedVMask = savedPinV;
				}
			}
			if ("degree".equals(head)) {
				// (degree :fwd|:rev "REL" [frontier])
				requireArityRange(e, 3, 4, "degree");
				String dir = requireKeyword(e.elems.get(1), "degree direction");
				boolean isRev = ":rev".equals(dir);
				if (!isRev && !":fwd".equals(dir)) {
					throw new IllegalArgumentException("PARSE_ERROR: degree expects :fwd or :rev");
				}
				RelInfo rel = resolveRel(requireString(e.elems.get(2), "degree relation"));
				validateWalkTopology(rel, dir);
				requireU16(rel.relId, "degree relId");
				int dom = isRev ? rel.tgtDom : rel.srcDom;
				if (e.elems.size() == 4) {
					TypedVal f = eval(e.elems.get(3));
					if (f.bank != ValBank.FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: degree frontier argument must be 1-bit FRONTIER, got " + f.bank);
					}
					if (f.domId != dom) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: degree frontier domain mismatch");
					}
					int savedPinF = pinF(f);
					try {
						int dstR = allocR();
						int sub = isRev
								? ImpulseIsaTables.SUBOP_DEGREE_SUM_REV_R
								: ImpulseIsaTables.SUBOP_DEGREE_SUM_FWD_R;
						b.emitU16(ImpulseIsaTables.OP_DEGREE, sub, 0, dstR, f.reg, 0, 0, rel.relId, 0);
						return TypedVal.scalar(ValBank.SCALAR_U64, dstR);
					} finally {
						pinnedFMask = savedPinF;
					}
				}
				int dstV = allocV();
				int sub = isRev ? ImpulseIsaTables.SUBOP_DEGREE_VEC_REV_V : ImpulseIsaTables.SUBOP_DEGREE_VEC_FWD_V;
				b.emitU16(ImpulseIsaTables.OP_DEGREE, sub, 0, dstV, 0, 0, 0, rel.relId, 0);
				return TypedVal.vec(ValBank.VEC_U64, dstV, dom);
			}
			if ("graph-kernel".equals(head)) {
				// (graph-kernel :cc|:kcore|:kcore-frontier|:triangles|:triangles-vec
				// |:bfs-levels|:bfs-parent|:sssp-delta|:pagerank-pull "REL" ...)
				requireArityRange(e, 3, 6, "graph-kernel");
				String kind = requireKeyword(e.elems.get(1), "graph-kernel kind");
				String relName = requireString(e.elems.get(2), "graph-kernel relation");
				RelInfo rel = resolveRel(relName);
				requireU16(rel.relId, "graph-kernel relId");
				if (!rel.hasCsr) {
					throw new IllegalArgumentException(
							"MISSING_TOPOLOGY: graph-kernel requires CSR topology on '" + relName + "'");
				}
				if (rel.srcDom != rel.tgtDom) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: graph-kernel requires endo relation '" + relName + "'");
				}
				if (":bfs-levels".equals(kind) || ":bfs-parent".equals(kind)) {
					requireArityRange(e, 4, 5, "graph-kernel " + kind);
					TypedVal seedF = eval(e.elems.get(3));
					if (seedF.bank != ValBank.FRONTIER) {
						throw new IllegalArgumentException("TYPE_MISMATCH: " + kind + " requires a frontier seed");
					}
					if (seedF.domId != rel.srcDom) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: " + kind + " seed domain mismatch");
					}
					int maxDepth = (e.elems.size() == 5)
							? requireU16(requireInt(e.elems.get(4), kind + " max-depth"), kind + " max-depth")
							: 0;
					int prevF = pinF(seedF);
					int dstV = allocV();
					pinnedFMask = prevF;
					int sub = ":bfs-levels".equals(kind)
							? ImpulseIsaTables.SUBOP_GRAPH_KERNEL_BFS_LEVELS
							: ImpulseIsaTables.SUBOP_GRAPH_KERNEL_BFS_PARENT;
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, sub, 0, dstV, seedF.reg, 0, 0, rel.relId, maxDepth);
					return TypedVal.vec(ValBank.VEC_I64, dstV, rel.srcDom);
				}
				if (":sssp-delta".equals(kind)) {
					requireArityRange(e, 4, 5, "graph-kernel :sssp-delta");
					TypedVal seedF = eval(e.elems.get(3));
					if (seedF.bank != ValBank.FRONTIER) {
						throw new IllegalArgumentException("TYPE_MISMATCH: :sssp-delta requires a frontier seed");
					}
					if (seedF.domId != rel.srcDom) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: :sssp-delta seed domain mismatch");
					}
					int attrId = 0xFFFF;
					if (e.elems.size() == 5) {
						String attrName = requireString(e.elems.get(4), ":sssp-delta weight attr");
						AttrInfo am = resolveEdgeAttr(relName, attrName);
						attrId = requireU16(am.attrId, ":sssp-delta attrId");
					}
					int prevF = pinF(seedF);
					int dstV = allocV();
					pinnedFMask = prevF;
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_SSSP_DELTA, 0, dstV,
							seedF.reg, 0, 0, rel.relId, attrId);
					return TypedVal.vec(ValBank.VEC_F64, dstV, rel.srcDom);
				}
				if (":pagerank-pull".equals(kind)) {
					requireArityRange(e, 4, 5, "graph-kernel :pagerank-pull");
					TypedVal dampR = eval(e.elems.get(3));
					if (dampR.bank != ValBank.SCALAR_F64) {
						throw new IllegalArgumentException("TYPE_MISMATCH: :pagerank-pull requires f64 damping scalar");
					}
					int iters = (e.elems.size() == 5)
							? requireU16(requireInt(e.elems.get(4), ":pagerank-pull iters"), ":pagerank-pull iters")
							: 20;
					int prevR = pinR(dampR);
					int dstV = allocV();
					pinnedRMask = prevR;
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PAGERANK_PULL, 0,
							dstV, dampR.reg, 0, 0, rel.relId, iters);
					return TypedVal.vec(ValBank.VEC_F64, dstV, rel.srcDom);
				}
				if (":scc".equals(kind)) {
					requireArityRange(e, 3, 3, "graph-kernel :scc");
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_SCC_FB_COLOR, 0,
							dstV, 0, 0, 0, rel.relId, 0);
					return TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
				}
				if (":topo-sort".equals(kind)) {
					requireArityRange(e, 3, 3, "graph-kernel :topo-sort");
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_TOPO_SORT, 0, dstV,
							0, 0, 0, rel.relId, 0);
					return TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
				}
				if (":lpa".equals(kind)) {
					requireArityRange(e, 3, 4, "graph-kernel :lpa");
					int iters = (e.elems.size() == 4)
							? requireU16(requireInt(e.elems.get(3), ":lpa iters"), ":lpa iters")
							: 10;
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LPA, 0, dstV, 0, 0,
							0, rel.relId, iters);
					return TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
				}
				if (":msf-boruvka".equals(kind)) {
					requireArityRange(e, 3, 4, "graph-kernel :msf-boruvka");
					int attrId = 0xFFFF;
					if (e.elems.size() == 4) {
						String attrName = requireString(e.elems.get(3), ":msf-boruvka weight attr");
						AttrInfo am = resolveEdgeAttr(relName, attrName);
						attrId = requireU16(am.attrId, ":msf-boruvka attrId");
					}
					int dstR = allocR();
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_MSF_BORUVKA, 0,
							dstR, 0, 0, 0, rel.relId, attrId);
					return TypedVal.scalar(ValBank.SCALAR_F64, dstR);
				}
				if (":ppr-acl".equals(kind)) {
					requireArityRange(e, 5, 6, "graph-kernel :ppr-acl");
					TypedVal seedF = eval(e.elems.get(3));
					int prevF = pinF(seedF);
					TypedVal alphaR = eval(e.elems.get(4));
					int prevR = pinR(alphaR);
					if (seedF.bank != ValBank.FRONTIER || seedF.domId != rel.srcDom) {
						pinnedFMask = prevF;
						pinnedRMask = prevR;
						throw new IllegalArgumentException("DOMAIN_MISMATCH: :ppr-acl seed frontier mismatch");
					}
					if (alphaR.bank != ValBank.SCALAR_F64) {
						pinnedFMask = prevF;
						pinnedRMask = prevR;
						throw new IllegalArgumentException("TYPE_MISMATCH: :ppr-acl alpha must be f64");
					}
					int epsExp = (e.elems.size() == 6)
							? requireU16(requireInt(e.elems.get(5), ":ppr-acl eps-exp"), ":ppr-acl eps-exp")
							: 4;
					int dstV = allocV();
					pinnedFMask = prevF;
					pinnedRMask = prevR;
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PPR_ACL, 0, dstV,
							seedF.reg, alphaR.reg, 0, rel.relId, epsExp);
					return TypedVal.vec(ValBank.VEC_F64, dstV, rel.srcDom);
				}
				if (":link-pred-cn".equals(kind) || ":link-pred-jaccard".equals(kind)) {
					requireArityRange(e, 4, 4, "graph-kernel " + kind);
					TypedVal srcR = eval(e.elems.get(3));
					if (srcR.bank != ValBank.SCALAR_I64 && srcR.bank != ValBank.SCALAR_U64) {
						throw new IllegalArgumentException("TYPE_MISMATCH: " + kind + " requires integer node id");
					}
					int prevR = pinR(srcR);
					int dstV = allocV();
					pinnedRMask = prevR;
					int sub = ":link-pred-cn".equals(kind)
							? ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_CN
							: ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_JACCARD;
					b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, sub, 0, dstV, srcR.reg, 0, 0, rel.relId, 0);
					return TypedVal.vec(":link-pred-cn".equals(kind) ? ValBank.VEC_U64 : ValBank.VEC_F64, dstV,
							rel.srcDom);
				}
				if (!":kcore-frontier".equals(kind) && e.elems.size() != 3) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: graph-kernel " + kind + " does not accept extra arguments");
				}
				int kArg = (e.elems.size() == 4)
						? requireU16(requireInt(e.elems.get(3), "graph-kernel k"), "graph-kernel k")
						: 0;
				return switch (kind) {
					case ":cc" -> {
						int dstV = allocV();
						b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_CC_AFFOREST, 0,
								dstV, 0, 0, 0, rel.relId, 0);
						yield TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
					}
					case ":kcore" -> {
						int dstV = allocV();
						b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_KCORE_NUMS, 0,
								dstV, 0, 0, 0, rel.relId, 0);
						yield TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
					}
					case ":kcore-frontier" -> {
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_KCORE_FRONTIER,
								0, dstF, 0, 0, 0, rel.relId, kArg);
						yield TypedVal.frontier(dstF, rel.srcDom);
					}
					case ":triangles" -> {
						int dstR = allocR();
						b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_TRI_COUNT_TOTAL,
								0, dstR, 0, 0, 0, rel.relId, 0);
						yield TypedVal.scalar(ValBank.SCALAR_U64, dstR);
					}
					case ":triangles-vec" -> {
						int dstV = allocV();
						b.emitU16(ImpulseIsaTables.OP_GRAPH_KERNEL, ImpulseIsaTables.SUBOP_GRAPH_KERNEL_TRI_COUNT_VEC,
								0, dstV, 0, 0, 0, rel.relId, 0);
						yield TypedVal.vec(ValBank.VEC_U64, dstV, rel.srcDom);
					}
					default ->
						throw new IllegalArgumentException("PARSE_ERROR: unknown graph-kernel kind '" + kind + "'");
				};
			}
			if ("vector-ann".equals(head)) {
				// (vector-ann "Dom" "attr" query-vec k [:mask f])
				if (e.elems.size() != 5 && e.elems.size() != 7) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: (vector-ann \"Dom\" \"attr\" query-vec k [:mask f]) expected");
				}
				int dom = resolveDomain(requireString(e.elems.get(1), "vector-ann domain"));
				requireU16(dom, "vector-ann domainId");
				AttrInfo ai = resolveNodeAttr(dom, requireString(e.elems.get(2), "vector-ann attribute"));
				requireU16(ai.attrId, "vector-ann attrId");
				TypedVal qv = eval(e.elems.get(3));
				if (!qv.bank.isVec() || (!qv.bank.isFloat() && !qv.bank.isInt())) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: vector-ann query must be numeric vector, got " + qv.bank);
				}
				int savedPinV = pinV(qv);
				int savedPinR = pinnedRMask;
				int savedPinF = pinnedFMask;
				try {
					TypedVal kv = eval(e.elems.get(4));
					if (!kv.bank.isScalar() || !kv.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: vector-ann k must be scalar integer, got " + kv.bank);
					}
					pinR(kv);
					TypedVal maskF = null;
					if (e.elems.size() == 7) {
						String kw = requireKeyword(e.elems.get(5), "vector-ann option");
						if (!":mask".equals(kw)) {
							throw new IllegalArgumentException("PARSE_ERROR: unknown vector-ann option '" + kw + "'");
						}
						maskF = eval(e.elems.get(6));
						if (maskF.bank != ValBank.FRONTIER) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: vector-ann :mask expects 1-bit FRONTIER, got " + maskF.bank);
						}
						if (maskF.domId != dom) {
							throw new IllegalArgumentException("DOMAIN_MISMATCH: vector-ann :mask domain mismatch");
						}
						pinF(maskF);
					}
					int flags = (maskF != null) ? ImpulseIsaTables.FLAG_MASKED_S3 : 0;
					int s3 = (maskF != null) ? maskF.reg : 0;
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_VECTOR_ANN_SEARCH, ImpulseIsaTables.SUBOP_VECTOR_ANN_SEARCH_IDS,
							flags, dstV, qv.reg, kv.reg, s3, dom, ai.attrId);
					return TypedVal.vec(ValBank.VEC_U64, dstV, 0xFFFF);
				} finally {
					pinnedVMask = savedPinV;
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("vector-rerank".equals(head)) {
				// (vector-rerank "Dom" "attr" ids-vec query-vec [:metric
				// :dot|:cosine|:neg-l2|:l2])
				if (e.elems.size() != 5 && e.elems.size() != 7) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: (vector-rerank \"Dom\" \"attr\" ids-vec query-vec [:metric ...]) expected");
				}
				int dom = resolveDomain(requireString(e.elems.get(1), "vector-rerank domain"));
				requireU16(dom, "vector-rerank domainId");
				AttrInfo ai = resolveNodeAttr(dom, requireString(e.elems.get(2), "vector-rerank attribute"));
				requireU16(ai.attrId, "vector-rerank attrId");
				TypedVal idsV = eval(e.elems.get(3));
				if (!idsV.bank.isVec() || !idsV.bank.isInt()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: vector-rerank ids must be integer vector, got " + idsV.bank);
				}
				int savedPinV = pinV(idsV);
				try {
					TypedVal qv = eval(e.elems.get(4));
					if (!qv.bank.isVec() || (!qv.bank.isFloat() && !qv.bank.isInt())) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: vector-rerank query must be numeric vector, got " + qv.bank);
					}
					pinV(qv);
					int sub = ImpulseIsaTables.SUBOP_VECTOR_RERANK_DOT;
					if (e.elems.size() == 7) {
						String kw = requireKeyword(e.elems.get(5), "vector-rerank option");
						if (!":metric".equals(kw)) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: unknown vector-rerank option '" + kw + "'");
						}
						String metric = requireKeyword(e.elems.get(6), "vector-rerank metric");
						sub = switch (metric) {
							case ":dot" -> ImpulseIsaTables.SUBOP_VECTOR_RERANK_DOT;
							case ":cosine" -> ImpulseIsaTables.SUBOP_VECTOR_RERANK_COSINE;
							case ":neg-l2" -> ImpulseIsaTables.SUBOP_VECTOR_RERANK_NEG_L2_SQ;
							case ":l2" -> ImpulseIsaTables.SUBOP_VECTOR_RERANK_L2_SQ;
							default -> throw new IllegalArgumentException(
									"PARSE_ERROR: unknown vector-rerank metric '" + metric + "'");
						};
					}
					int dstV = allocV();
					b.emitU16(ImpulseIsaTables.OP_VECTOR_RERANK, sub, 0, dstV, idsV.reg, qv.reg, 0, dom, ai.attrId);
					return TypedVal.vec(ValBank.VEC_F64, dstV, 0xFFFF);
				} finally {
					pinnedVMask = savedPinV;
				}
			}
			if ("lane-init-seeds".equals(head)) {
				// (lane-init-seeds "Dom" id0 id1 ...) or (lane-init-seeds "Dom" vec-expr)
				requireMinArity(e, 3, "lane-init-seeds");
				int dom = resolveDomain(requireString(e.elems.get(1), "lane-init-seeds domain"));
				requireU16(dom, "lane-init-seeds domainId");
				int seedV;
				int savedPinV = pinnedVMask;
				try {
					if (e.elems.size() == 3 && e.elems.get(2).kind != Kind.INT) {
						TypedVal sv = eval(e.elems.get(2));
						if (!sv.bank.isVec() || !sv.bank.isInt()) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: lane-init-seeds expects integer vector, got " + sv.bank);
						}
						seedV = sv.reg;
						pinV(sv);
					} else {
						int n = e.elems.size() - 2;
						if (n > 64) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: lane-init-seeds supports at most 64 seeds, got " + n);
						}
						long[] seeds = new long[n];
						for (int i = 0; i < n; i++) {
							long seedId = requireInt(e.elems.get(i + 2), "lane-init-seeds node id");
							if (seedId < 0L) {
								throw new IllegalArgumentException(
										"PARSE_ERROR: lane-init-seeds node id must be >= 0, got " + seedId);
							}
							seeds[i] = seedId;
						}
						int cpId = b.addConstPoolVec(ImpulseVector.ofU64(seeds, null));
						seedV = allocPinnedV();
						b.emit(ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_VEC, 0,
								seedV, 0, 0, 0, cpId);
					}
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_LANE_INIT_SEEDS, ImpulseIsaTables.SUBOP_LANE_INIT_SEEDS_AUTO_WIDTH, 0,
							dstF, seedV, 0, 0, dom, 0);
					return TypedVal.laneFrontier(dstF, dom);
				} finally {
					pinnedVMask = savedPinV;
				}
			}
			if ("lane-init-groups".equals(head)) {
				// (lane-init-groups "Dom" nodesVec lanesVec)
				requireArity(e, 4, "lane-init-groups");
				int dom = resolveDomain(requireString(e.elems.get(1), "lane-init-groups domain"));
				requireU16(dom, "lane-init-groups domainId");
				TypedVal nodesVec = eval(e.elems.get(2));
				if (!nodesVec.bank.isVec() || !nodesVec.bank.isInt()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-init-groups nodes must be integer vector, got " + nodesVec.bank);
				}
				int savedPinV = pinV(nodesVec);
				try {
					TypedVal lanesVec = eval(e.elems.get(3));
					if (!lanesVec.bank.isVec() || !lanesVec.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-init-groups lanes must be integer vector, got " + lanesVec.bank);
					}
					pinV(lanesVec);
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_LANE_INIT_GROUPS, ImpulseIsaTables.SUBOP_LANE_INIT_GROUPS_GROUPS, 0,
							dstF, nodesVec.reg, lanesVec.reg, 0, dom, 0);
					return TypedVal.laneFrontier(dstF, dom);
				} finally {
					pinnedVMask = savedPinV;
				}
			}
			if ("lane-walk".equals(head)) {
				// (lane-walk :fwd|:rev|:both "REL" lf [:transitive+|:transitive*])
				requireMinArity(e, 4, "lane-walk");
				String dir = requireKeyword(e.elems.get(1), "lane-walk direction");
				String relName = requireString(e.elems.get(2), "lane-walk relation");
				RelInfo rel = resolveRel(relName);
				validateWalkTopology(rel, dir);
				requireU16(rel.relId, "lane-walk relId");
				TypedVal lf = eval(e.elems.get(3));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-walk expects LANE_FRONTIER, got " + lf.bank);
				}
				boolean transPlus = false, transStar = false;
				for (int i = 4; i < e.elems.size(); i++) {
					String kw = requireKeyword(e.elems.get(i), "lane-walk option");
					if (":transitive+".equals(kw)) {
						transPlus = true;
					} else if (":transitive*".equals(kw)) {
						transStar = true;
					} else {
						throw new IllegalArgumentException("PARSE_ERROR: unknown lane-walk option '" + kw + "'");
					}
				}
				if (transPlus && transStar) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: lane-walk cannot combine :transitive+ and :transitive*");
				}
				int expectedSrc = ":rev".equals(dir) ? rel.tgtDom : rel.srcDom;
				int outDom = ":rev".equals(dir) ? rel.srcDom : rel.tgtDom;
				if ((":both".equals(dir) || transPlus || transStar) && rel.srcDom != rel.tgtDom) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: lane-walk requires endo relation '" + relName + "'");
				}
				if (lf.domId != expectedSrc) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: lane-walk source domain mismatch on '" + relName + "'");
				}
				int savedPinF = pinF(lf);
				try {
					if (":both".equals(dir) && transPlus) {
						// Exact R_both^+ = R_both^* o R_both (strict 1+ hop semantics; no 0-hop
						// disconnected seeds).
						int hopF = allocPinnedF();
						b.emitU16(ImpulseIsaTables.OP_LANE_WALK, ImpulseIsaTables.SUBOP_LANE_WALK_BOTH, 0, hopF, lf.reg,
								0, 0, rel.relId, 0);
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_LANE_WALK, ImpulseIsaTables.SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR, 0,
								dstF, hopF, 0, 0, rel.relId, 0);
						return TypedVal.laneFrontier(dstF, outDom);
					}
					int sub;
					if (":fwd".equals(dir)) {
						sub = transStar
								? ImpulseIsaTables.SUBOP_LANE_WALK_FWD_FIXPOINT_STAR
								: (transPlus
										? ImpulseIsaTables.SUBOP_LANE_WALK_FWD_FIXPOINT_PLUS
										: ImpulseIsaTables.SUBOP_LANE_WALK_FWD);
					} else if (":rev".equals(dir)) {
						sub = transStar
								? ImpulseIsaTables.SUBOP_LANE_WALK_REV_FIXPOINT_STAR
								: (transPlus
										? ImpulseIsaTables.SUBOP_LANE_WALK_REV_FIXPOINT_PLUS
										: ImpulseIsaTables.SUBOP_LANE_WALK_REV);
					} else {
						sub = transStar
								? ImpulseIsaTables.SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR
								: ImpulseIsaTables.SUBOP_LANE_WALK_BOTH;
					}
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_LANE_WALK, sub, 0, dstF, lf.reg, 0, 0, rel.relId, 0);
					return TypedVal.laneFrontier(dstF, outDom);
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-walk-edge-masked".equals(head)) {
				// (lane-walk-edge-masked "REL" lf edgeMaskVec)
				requireArity(e, 4, "lane-walk-edge-masked");
				String relName = requireString(e.elems.get(1), "lane-walk-edge-masked relation");
				RelInfo rel = resolveRel(relName);
				validateWalkTopology(rel, ":fwd");
				requireU16(rel.relId, "lane-walk-edge-masked relId");
				TypedVal lf = eval(e.elems.get(2));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-walk-edge-masked expects LANE_FRONTIER, got " + lf.bank);
				}
				if (lf.domId != rel.srcDom) {
					throw new IllegalArgumentException(
							"DOMAIN_MISMATCH: lane-walk-edge-masked source domain mismatch on '" + relName + "'");
				}
				int savedPinF = pinF(lf);
				int savedPinV = pinnedVMask;
				try {
					TypedVal edgeMaskVec = eval(e.elems.get(3));
					if (!edgeMaskVec.bank.isVec() || !edgeMaskVec.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-walk-edge-masked edge mask must be integer vector, got "
										+ edgeMaskVec.bank);
					}
					pinV(edgeMaskVec);
					int dstF = allocF();
					b.emitU16(ImpulseIsaTables.OP_LANE_WALK, ImpulseIsaTables.SUBOP_LANE_WALK_FWD_EDGE_MASKED, 0, dstF,
							lf.reg, edgeMaskVec.reg, 0, rel.relId, 0);
					return TypedVal.laneFrontier(dstF, rel.tgtDom);
				} finally {
					pinnedVMask = savedPinV;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-filter-quorum".equals(head)) {
				// (lane-filter-quorum lf k [:exact|:at-most])
				requireArityRange(e, 3, 4, "lane-filter-quorum");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-filter-quorum expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				int savedPinR = pinnedRMask;
				try {
					SExpr kExpr = e.elems.get(2);
					int sub = ImpulseIsaTables.SUBOP_LANE_FILTER_QUORUM_AT_LEAST;
					if (e.elems.size() == 4) {
						String mode = requireKeyword(e.elems.get(3), "lane-filter-quorum mode");
						sub = switch (mode) {
							case ":at-least" -> ImpulseIsaTables.SUBOP_LANE_FILTER_QUORUM_AT_LEAST;
							case ":exact" -> ImpulseIsaTables.SUBOP_LANE_FILTER_QUORUM_EXACT;
							case ":at-most" -> ImpulseIsaTables.SUBOP_LANE_FILTER_QUORUM_AT_MOST_NONZERO;
							default -> throw new IllegalArgumentException(
									"PARSE_ERROR: unknown lane-filter-quorum mode '" + mode + "'");
						};
					}
					if (kExpr.kind == Kind.INT) {
						int kImm = requireU16(kExpr.iVal, "lane-filter-quorum k");
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_LANE_FILTER_QUORUM, sub, 0, dstF, lf.reg, 0, 0, kImm, 0);
						return TypedVal.frontier(dstF, lf.domId);
					}
					TypedVal kv = eval(kExpr);
					if (!kv.bank.isScalar() || !kv.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-filter-quorum k must be scalar integer, got " + kv.bank);
					}
					pinR(kv);
					int dstF = allocF();
					b.emit(ImpulseIsaTables.OP_LANE_FILTER_QUORUM, sub, ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, lf.reg,
							kv.reg, 0, 0);
					return TypedVal.frontier(dstF, lf.domId);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-reduce-and".equals(head)) {
				requireArityRange(e, 2, 3, "lane-reduce-and");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-reduce-and expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				int savedPinR = pinnedRMask;
				try {
					if (e.elems.size() == 3) {
						TypedVal req = eval(e.elems.get(2));
						if (!req.bank.isScalar() || !req.bank.isInt()) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: lane-reduce-and mask must be scalar integer, got " + req.bank);
						}
						pinR(req);
						int dstF = allocF();
						b.emit(ImpulseIsaTables.OP_LANE_REDUCE_AND, ImpulseIsaTables.SUBOP_LANE_REDUCE_AND_REDUCE_AND,
								ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, lf.reg, req.reg, 0, 0);
						return TypedVal.frontier(dstF, lf.domId);
					}
					int dstF = allocF();
					b.emit(ImpulseIsaTables.OP_LANE_REDUCE_AND, ImpulseIsaTables.SUBOP_LANE_REDUCE_AND_REDUCE_AND, 0,
							dstF, lf.reg, 0, 0, 0);
					return TypedVal.frontier(dstF, lf.domId);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-prune-mask".equals(head)) {
				requireArity(e, 3, "lane-prune-mask");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-prune-mask expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				int savedPinR = pinnedRMask;
				try {
					TypedVal mask = eval(e.elems.get(2));
					if (mask.bank == ValBank.LANE_FRONTIER) {
						if (mask.domId != lf.domId) {
							throw new IllegalArgumentException(
									"DOMAIN_MISMATCH: lane-prune-mask lane frontier domain mismatch (" + mask.domId
											+ " vs " + lf.domId + ")");
						}
						pinF(mask);
						int dstF = allocF();
						b.emit(ImpulseIsaTables.OP_LANE_BITWISE, ImpulseIsaTables.SUBOP_LANE_BITWISE_AND_NOT_LANES, 0,
								dstF, lf.reg, mask.reg, 0, 0);
						return TypedVal.laneFrontier(dstF, lf.domId);
					}
					if (mask.bank == ValBank.SCALAR_I64 || mask.bank == ValBank.SCALAR_U64) {
						pinR(mask);
						int dstF = allocF();
						b.emit(ImpulseIsaTables.OP_LANE_BITWISE, ImpulseIsaTables.SUBOP_LANE_BITWISE_PRUNE_MASK,
								ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, lf.reg, mask.reg, 0, 0);
						return TypedVal.laneFrontier(dstF, lf.domId);
					}
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-prune-mask expects LANE_FRONTIER or scalar integer mask, got "
									+ mask.bank);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-keep-mask".equals(head)) {
				// (lane-keep-mask lf maskScalar)
				requireArity(e, 3, "lane-keep-mask");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-keep-mask expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				int savedPinR = pinnedRMask;
				try {
					TypedVal maskScalar = eval(e.elems.get(2));
					if (maskScalar.bank != ValBank.SCALAR_I64 && maskScalar.bank != ValBank.SCALAR_U64) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-keep-mask expects scalar integer mask, got " + maskScalar.bank);
					}
					pinR(maskScalar);
					int dstF = allocF();
					b.emit(ImpulseIsaTables.OP_LANE_BITWISE, ImpulseIsaTables.SUBOP_LANE_BITWISE_KEEP_MASK,
							ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, lf.reg, maskScalar.reg, 0, 0);
					return TypedVal.laneFrontier(dstF, lf.domId);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-extract-lane".equals(head)) {
				// (lane-extract-lane lf laneExpr)
				requireArity(e, 3, "lane-extract-lane");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-extract-lane expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				int savedPinR = pinnedRMask;
				try {
					SExpr laneExpr = e.elems.get(2);
					if (laneExpr.kind == Kind.INT) {
						if (laneExpr.iVal < 0L || laneExpr.iVal >= 64L) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: lane-extract-lane index must be in [0, 63], got " + laneExpr.iVal);
						}
						int dstF = allocF();
						b.emitU16(ImpulseIsaTables.OP_LANE_BITWISE, ImpulseIsaTables.SUBOP_LANE_BITWISE_EXTRACT_LANE, 0,
								dstF, lf.reg, 0, 0, (int) laneExpr.iVal, 0);
						return TypedVal.frontier(dstF, lf.domId);
					}
					TypedVal lv = eval(laneExpr);
					if (!lv.bank.isScalar() || !lv.bank.isInt()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-extract-lane index must be scalar integer, got " + lv.bank);
					}
					pinR(lv);
					int dstF = allocF();
					b.emit(ImpulseIsaTables.OP_LANE_BITWISE, ImpulseIsaTables.SUBOP_LANE_BITWISE_EXTRACT_LANE,
							ImpulseIsaTables.FLAG_SCALAR_RHS, dstF, lf.reg, lv.reg, 0, 0);
					return TypedVal.frontier(dstF, lf.domId);
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
				}
			}
			if ("lane-reduce-attr".equals(head)) {
				// (lane-reduce-attr lf vec :sum|:min|:max|:count)
				requireArity(e, 4, "lane-reduce-attr");
				TypedVal lf = eval(e.elems.get(1));
				if (lf.bank != ValBank.LANE_FRONTIER) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: lane-reduce-attr expects LANE_FRONTIER, got " + lf.bank);
				}
				int savedPinF = pinF(lf);
				try {
					TypedVal vec = eval(e.elems.get(2));
					if (!vec.bank.isVec()) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane-reduce-attr expects vector, got " + vec.bank);
					}
					if (vec.domId != 0xFFFF && vec.domId != lf.domId) {
						throw new IllegalArgumentException("DOMAIN_MISMATCH: lane-reduce-attr vector domain ("
								+ vec.domId + ") does not match lane frontier domain (" + lf.domId + ")");
					}
					int savedPinV = pinV(vec);
					try {
						String kind = requireKeyword(e.elems.get(3), "lane-reduce-attr kind");
						int sub = switch (kind) {
							case ":sum" -> ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_SUM;
							case ":min" -> ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_MIN;
							case ":max" -> ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_MAX;
							case ":count" -> ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT;
							default -> throw new IllegalArgumentException(
									"PARSE_ERROR: unknown lane-reduce-attr kind '" + kind + "'");
						};
						if (sub != ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT && !vec.bank.isFloat()
								&& !vec.bank.isInt() && !vec.bank.isDecimal()) {
							throw new IllegalArgumentException("TYPE_MISMATCH: lane-reduce-attr " + kind
									+ " requires numeric vector, got " + vec.bank);
						}
						int dstV = allocV();
						b.emit(ImpulseIsaTables.OP_LANE_REDUCE_ATTR, sub, 0, dstV, lf.reg, vec.reg, 0, 0);
						ValBank outBank = (sub == ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT)
								? ValBank.VEC_U64
								: ValBank.VEC_F64;
						return TypedVal.vec(outBank, dstV, 0xFFFF);
					} finally {
						pinnedVMask = savedPinV;
					}
				} finally {
					pinnedFMask = savedPinF;
				}
			}
			if ("repeat".equals(head)) {
				// (repeat count (var init-expr) body-expr)
				requireArity(e, 4, "repeat");
				SExpr bind = e.elems.get(2);
				if (bind.kind != Kind.LIST || bind.elems.size() != 2 || bind.elems.get(0).kind != Kind.SYMBOL) {
					throw new IllegalArgumentException("PARSE_ERROR: (repeat count (var init-expr) body-expr)");
				}
				String vname = bind.elems.get(0).text;
				int savedPinR = pinnedRMask, savedPinF = pinnedFMask, savedPinV = pinnedVMask;
				try {
					TypedVal initV = eval(bind.elems.get(1));
					if (e.elems.get(1).kind == Kind.INT && e.elems.get(1).iVal == 0L) {
						return initV;
					}
					if (initV.bank.isAnyFrontier())
						pinF(initV);
					else if (initV.bank.isVec())
						pinV(initV);
					else
						pinR(initV);
					TypedVal stateV;
					if (initV.bank.isAnyFrontier()) {
						int sr = allocPinnedF();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, sr, initV.reg, 0, 0, 0);
						stateV = (initV.bank == ValBank.LANE_FRONTIER)
								? TypedVal.laneFrontier(sr, initV.domId)
								: TypedVal.frontier(sr, initV.domId);
					} else if (initV.bank.isVec()) {
						int sr = allocPinnedV();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_V, 0, sr, initV.reg, 0, 0, 0);
						stateV = initV.bank.isDecimal()
								? TypedVal.vecDecimal(sr, initV.domId, initV.precision, initV.scale)
								: TypedVal.vec(initV.bank, sr, initV.domId);
					} else {
						int sr = allocPinnedR();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_R, 0, sr, initV.reg, 0, 0, 0);
						stateV = initV.bank.isDecimal()
								? TypedVal.decimal(sr, initV.precision, initV.scale)
								: TypedVal.scalar(initV.bank, sr);
					}
					int cntR = allocPinnedR();
					int jccSkipPc = -1;
					if (e.elems.get(1).kind == Kind.INT) {
						if (e.elems.get(1).iVal < 0L) {
							throw new IllegalArgumentException("PARSE_ERROR: repeat count must be >= 0");
						}
						b.emitLoadConstI64(cntR, e.elems.get(1).iVal);
					} else {
						TypedVal cv = eval(e.elems.get(1));
						if (!cv.bank.isScalar() || !cv.bank.isInt()) {
							throw new IllegalArgumentException("TYPE_MISMATCH: repeat count must be scalar integer");
						}
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_R, 0, cntR, cv.reg, 0, 0, 0);
						jccSkipPc = b.pc();
						b.emit(ImpulseIsaTables.OP_JCC, ImpulseIsaTables.SUBOP_JCC_JFALSE_OR_NULL_R, 0, 0, cntR, 0, 0,
								0);
					}
					int loopHead = b.pc();
					TypedVal prev = env.put(vname, stateV);
					TypedVal nextV;
					try {
						nextV = eval(e.elems.get(3));
					} finally {
						if (prev != null)
							env.put(vname, prev);
						else
							env.remove(vname);
					}
					if (nextV.bank != stateV.bank || nextV.domId != stateV.domId) {
						throw new IllegalArgumentException("TYPE_MISMATCH: repeat body type/domain must match state");
					}
					int movSub = stateV.bank.isAnyFrontier()
							? ImpulseIsaTables.SUBOP_MOV_F
							: (stateV.bank.isVec() ? ImpulseIsaTables.SUBOP_MOV_V : ImpulseIsaTables.SUBOP_MOV_R);
					b.emit(ImpulseIsaTables.OP_MOV, movSub, 0, stateV.reg, nextV.reg, 0, 0, 0);
					int decrPc = b.pc();
					b.emit(ImpulseIsaTables.OP_LOOP_DECR, ImpulseIsaTables.SUBOP_LOOP_DECR_DECR, 0, cntR, 0, 0, 0,
							loopHead - decrPc);
					if (jccSkipPc >= 0) {
						b.patchImm32(jccSkipPc, b.pc() - jccSkipPc);
					}
					return stateV;
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
					pinnedVMask = savedPinV;
				}
			}
			if ("fixpoint".equals(head)) {
				// (fixpoint (var init-expr) [:max-iters N] [:eps E] body-expr)
				requireMinArity(e, 3, "fixpoint");
				SExpr bind = e.elems.get(1);
				if (bind.kind != Kind.LIST || bind.elems.size() != 2 || bind.elems.get(0).kind != Kind.SYMBOL) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: (fixpoint (var init-expr) [:max-iters N] [:eps E] body-expr)");
				}
				String vname = bind.elems.get(0).text;
				long maxIters = 100L;
				double eps = 0.0;
				int idx = 2;
				while (idx + 2 < e.elems.size() && e.elems.get(idx).kind == Kind.KEYWORD) {
					String kw = e.elems.get(idx).text;
					if (":max-iters".equals(kw)) {
						maxIters = requireInt(e.elems.get(idx + 1), "fixpoint :max-iters");
						if (maxIters <= 0L) {
							throw new IllegalArgumentException("PARSE_ERROR: :max-iters must be positive");
						}
						idx += 2;
					} else if (":eps".equals(kw)) {
						SExpr ev = e.elems.get(idx + 1);
						if (ev.kind == Kind.FLOAT)
							eps = ev.fVal;
						else if (ev.kind == Kind.INT)
							eps = (double) ev.iVal;
						else
							throw new IllegalArgumentException("PARSE_ERROR: :eps must be numeric literal");
						idx += 2;
					} else {
						throw new IllegalArgumentException("PARSE_ERROR: unknown fixpoint option '" + kw + "'");
					}
				}
				if (idx + 1 != e.elems.size()) {
					throw new IllegalArgumentException("PARSE_ERROR: fixpoint expects single body expression");
				}
				int savedPinR = pinnedRMask, savedPinF = pinnedFMask, savedPinV = pinnedVMask;
				try {
					TypedVal initV = eval(bind.elems.get(1));
					if (initV.bank.isAnyFrontier())
						pinF(initV);
					else if (initV.bank.isVec())
						pinV(initV);
					else
						pinR(initV);
					boolean isF = initV.bank.isAnyFrontier();
					boolean isV = initV.bank.isVec()
							&& (initV.bank.isFloat() || initV.bank.isInt() || initV.bank.isDecimal());
					if (!isF && !isV) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: fixpoint state must be frontier, lane-frontier, or numeric vector");
					}
					TypedVal stateV;
					if (isF) {
						int sr = allocPinnedF();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, sr, initV.reg, 0, 0, 0);
						stateV = (initV.bank == ValBank.LANE_FRONTIER)
								? TypedVal.laneFrontier(sr, initV.domId)
								: TypedVal.frontier(sr, initV.domId);
					} else {
						int sr = allocPinnedV();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_V, 0, sr, initV.reg, 0, 0, 0);
						stateV = initV.bank.isDecimal()
								? TypedVal.vecDecimal(sr, initV.domId, initV.precision, initV.scale)
								: TypedVal.vec(initV.bank, sr, initV.domId);
					}
					int cntR = allocPinnedR();
					b.emitLoadConstI64(cntR, maxIters);
					int epsR = 0, l1R = 0;
					if (isV) {
						epsR = allocPinnedR();
						l1R = allocPinnedR();
						b.emitLoadConstF64(epsR, eps);
					}
					int loopHead = b.pc();
					TypedVal prev = env.put(vname, stateV);
					TypedVal nextV;
					try {
						nextV = eval(e.elems.get(idx));
					} finally {
						if (prev != null)
							env.put(vname, prev);
						else
							env.remove(vname);
					}
					if (nextV.bank != stateV.bank || nextV.domId != stateV.domId) {
						throw new IllegalArgumentException("TYPE_MISMATCH: fixpoint body type/domain must match state");
					}
					if (isF) {
						b.emit(ImpulseIsaTables.OP_STABLE_CHECK, ImpulseIsaTables.SUBOP_STABLE_CHECK_FRONTIER_EQ, 0, 0,
								stateV.reg, nextV.reg, 0, 0);
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, stateV.reg, nextV.reg, 0, 0,
								0);
					} else {
						b.emit(ImpulseIsaTables.OP_STABLE_CHECK, ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1, 0, l1R,
								stateV.reg, nextV.reg, epsR, 0);
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_V, 0, stateV.reg, nextV.reg, 0, 0,
								0);
					}
					int jccExitPc = b.pc();
					b.emit(ImpulseIsaTables.OP_JCC, ImpulseIsaTables.SUBOP_JCC_JST, 0, 0, 0, 0, 0, 0);
					int decrPc = b.pc();
					b.emit(ImpulseIsaTables.OP_LOOP_DECR, ImpulseIsaTables.SUBOP_LOOP_DECR_DECR, 0, cntR, 0, 0, 0,
							loopHead - decrPc);
					b.patchImm32(jccExitPc, b.pc() - jccExitPc);
					return stateV;
				} finally {
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
					pinnedVMask = savedPinV;
				}
			}
			if ("fixpoint-multi".equals(head)) {
				// (fixpoint-multi ((v1 init1) ...) [:max-iters N] (step next1 ...) result-expr)
				requireMinArity(e, 4, "fixpoint-multi");
				SExpr bindsNode = e.elems.get(1);
				if (bindsNode.kind != Kind.LIST || bindsNode.elems.isEmpty()) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: (fixpoint-multi ((v1 init1) ...) [:max-iters N] (step next1 ...) result)");
				}
				long maxIters = 100L;
				int idx = 2;
				if (idx + 2 < e.elems.size() && e.elems.get(idx).kind == Kind.KEYWORD
						&& ":max-iters".equals(e.elems.get(idx).text)) {
					maxIters = requireInt(e.elems.get(idx + 1), "fixpoint-multi :max-iters");
					if (maxIters <= 0L) {
						throw new IllegalArgumentException("PARSE_ERROR: :max-iters must be positive");
					}
					idx += 2;
				}
				if (idx + 2 != e.elems.size() || e.elems.get(idx).kind != Kind.LIST || e.elems.get(idx).elems.isEmpty()
						|| e.elems.get(idx).elems.get(0).kind != Kind.SYMBOL
						|| !"step".equals(e.elems.get(idx).elems.get(0).text)) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: fixpoint-multi expects (step next1 ...) and result-expr");
				}
				List<SExpr> binds = bindsNode.elems;
				List<SExpr> stepElems = e.elems.get(idx).elems;
				if (stepElems.size() != binds.size() + 1) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: fixpoint-multi step count must match binding count");
				}
				int savedPinR = pinnedRMask, savedPinF = pinnedFMask, savedPinV = pinnedVMask;
				String[] names = new String[binds.size()];
				TypedVal[] states = new TypedVal[binds.size()];
				TypedVal[] prevs = new TypedVal[binds.size()];
				try {
					for (int i = 0; i < binds.size(); i++) {
						SExpr bind = binds.get(i);
						if (bind.kind != Kind.LIST || bind.elems.size() != 2 || bind.elems.get(0).kind != Kind.SYMBOL) {
							throw new IllegalArgumentException("PARSE_ERROR: malformed fixpoint-multi binding");
						}
						names[i] = bind.elems.get(0).text;
						TypedVal iv = eval(bind.elems.get(1));
						if (!iv.bank.isAnyFrontier()) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: fixpoint-multi bindings must be frontiers");
						}
						int sr = allocPinnedF();
						b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, sr, iv.reg, 0, 0, 0);
						states[i] = (iv.bank == ValBank.LANE_FRONTIER)
								? TypedVal.laneFrontier(sr, iv.domId)
								: TypedVal.frontier(sr, iv.domId);
					}
					int cntR = allocPinnedR();
					b.emitLoadConstI64(cntR, maxIters);
					int chgR = allocPinnedR();
					for (int i = 0; i < names.length; i++) {
						prevs[i] = env.put(names[i], states[i]);
					}
					int loopHead = b.pc();
					b.emitLoadConstI64(chgR, 0L);
					int stepPinR = pinnedRMask, stepPinF = pinnedFMask, stepPinV = pinnedVMask;
					try {
						TypedVal[] nexts = new TypedVal[names.length];
						for (int i = 0; i < names.length; i++) {
							TypedVal nv = eval(stepElems.get(i + 1));
							if (nv.bank != states[i].bank || nv.domId != states[i].domId) {
								throw new IllegalArgumentException(
										"TYPE_MISMATCH: fixpoint-multi step type/domain mismatch");
							}
							pinF(nv);
							nexts[i] = nv;
						}
						for (int i = 0; i < names.length; i++) {
							b.emit(ImpulseIsaTables.OP_STABLE_CHECK, ImpulseIsaTables.SUBOP_STABLE_CHECK_FRONTIER_EQ, 0,
									0, states[i].reg, nexts[i].reg, 0, 0);
							b.emit(ImpulseIsaTables.OP_MOV, ImpulseIsaTables.SUBOP_MOV_F, 0, states[i].reg,
									nexts[i].reg, 0, 0, 0);
							int jstPc = b.pc();
							b.emit(ImpulseIsaTables.OP_JCC, ImpulseIsaTables.SUBOP_JCC_JST, 0, 0, 0, 0, 0, 0);
							b.emitLoadConstI64(chgR, 1L);
							b.patchImm32(jstPc, b.pc() - jstPc);
						}
					} finally {
						pinnedRMask = stepPinR;
						pinnedFMask = stepPinF;
						pinnedVMask = stepPinV;
					}
					int jccExitPc = b.pc();
					b.emit(ImpulseIsaTables.OP_JCC, ImpulseIsaTables.SUBOP_JCC_JFALSE_OR_NULL_R, 0, 0, chgR, 0, 0, 0);
					int decrPc = b.pc();
					b.emit(ImpulseIsaTables.OP_LOOP_DECR, ImpulseIsaTables.SUBOP_LOOP_DECR_DECR, 0, cntR, 0, 0, 0,
							loopHead - decrPc);
					b.patchImm32(jccExitPc, b.pc() - jccExitPc);
					return eval(e.elems.get(idx + 1));
				} finally {
					for (int i = 0; i < names.length; i++) {
						if (names[i] != null) {
							if (prevs[i] != null)
								env.put(names[i], prevs[i]);
							else
								env.remove(names[i]);
						}
					}
					pinnedRMask = savedPinR;
					pinnedFMask = savedPinF;
					pinnedVMask = savedPinV;
				}
			}
			if ("implog".equals(head) || "impk".equals(head)) {
				// Cross-DSL inline splicing: (implog "...") or (impk "...")
				requireArity(e, 2, head);
				String src = requireString(e.elems.get(1), head + " source");
				String lowered = "implog".equals(head)
						? org.impulsegraph.compiler.datalog.ImpLogCompiler.lowerToImpScheme(src, snap)
						: org.impulsegraph.compiler.impk.ImpKCompiler.lowerToImpScheme(src, snap);
				Parser p = new Parser(lowered);
				SExpr parsed = p.parseOne();
				p.expectEof();
				if (parsed.kind != Kind.LIST || parsed.elems.isEmpty() || !"query".equals(parsed.elems.get(0).text)) {
					throw new IllegalArgumentException(
							"PARSE_ERROR: embedded " + head + " did not lower to (query ...)");
				}
				SExpr bodyExpr = parsed.elems.get(parsed.elems.size() - 1);
				return evalEmbeddedQueryBody(bodyExpr);
			}
			throw new IllegalArgumentException("PARSE_ERROR: unsupported ImpScheme v0.11 form '" + head + "'");
		}

		private TypedVal evalEmbeddedQueryBody(SExpr node) {
			if (node.kind == Kind.LIST && !node.elems.isEmpty() && node.elems.get(0).kind == Kind.SYMBOL) {
				String h = node.elems.get(0).text;
				if ("let".equals(h) && node.elems.size() == 3) {
					SExpr binds = node.elems.get(1);
					Map<String, TypedVal> saved = new LinkedHashMap<>();
					List<String> added = new ArrayList<>();
					try {
						for (SExpr bnd : binds.elems) {
							String vn = bnd.elems.get(0).text;
							TypedVal vv = eval(bnd.elems.get(1));
							if (env.containsKey(vn))
								saved.put(vn, env.get(vn));
							else
								added.add(vn);
							env.put(vn, vv);
						}
						return evalEmbeddedQueryBody(node.elems.get(2));
					} finally {
						for (String vn : added)
							env.remove(vn);
						env.putAll(saved);
					}
				}
				if ("collect".equals(h) && node.elems.size() >= 2) {
					return eval(node.elems.get(node.elems.size() - 1));
				}
			}
			return eval(node);
		}
	}

	public static CompileResult compile(String source, ImpulseGraphSnapshot snapshot) {
		return compile(source, snapshot, OPT_DEFAULT, null);
	}

	public static CompileResult compile(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		return compile(source, snapshot, OPT_DEFAULT, explicitParamTypes);
	}

	public static CompileResult compile(String source, ImpulseGraphSnapshot snapshot, boolean enableOptimizations) {
		return compile(source, snapshot, enableOptimizations ? OPT_DEFAULT : OPT_NONE, null);
	}

	public static CompileResult compile(String source, ImpulseGraphSnapshot snapshot, long optFlags) {
		return compile(source, snapshot, optFlags, null);
	}

	public static CompileResult compile(String source, ImpulseGraphSnapshot snapshot, long optFlags,
			Map<String, String> explicitParamTypes) {
		Parser parser = new Parser(source);
		SExpr root = parser.parseOne();
		parser.expectEof();
		if (root.kind != Kind.LIST || root.elems.isEmpty() || !"query".equals(root.elems.get(0).text)) {
			throw new IllegalArgumentException("PARSE_ERROR: expected (query ...) root");
		}
		Ctx ctx = new Ctx(snapshot, optFlags);
		TypedVal lastVal = null;
		for (int i = 1; i < root.elems.size(); i++) {
			SExpr form = root.elems.get(i);
			if (form.kind == Kind.LIST && !form.elems.isEmpty() && "param".equals(form.elems.get(0).text)) {
				if (form.elems.size() != 3) {
					throw new IllegalArgumentException("PARSE_ERROR: (param $name type) expected");
				}
				String pname = form.elems.get(1).text;
				if (ctx.paramMap.containsKey(pname)) {
					throw new IllegalArgumentException("PARSE_ERROR: duplicate parameter '" + pname + "'");
				}
				int pid = ctx.nextParamId++;
				ctx.paramMap.put(pname, pid);
				SExpr ty = form.elems.get(2);
				if (ty.kind == Kind.LIST && ty.elems.size() == 2 && "id".equals(ty.elems.get(0).text)) {
					int dom = ctx.resolveDomain(Ctx.requireString(ty.elems.get(1), "id param domain"));
					int r = ctx.allocR();
					ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_SCALAR, 0, r, 0, 0,
							0, pid, ImpulseIsaTables.SCALAR_U64);
					TypedVal tv = TypedVal.scalarWithDom(ValBank.SCALAR_U64, r, dom);
					ctx.retainEnv(tv);
					ctx.env.put(pname, tv);
					ctx.declaredParamTypes.put(pname, "node");
				} else if (ty.kind == Kind.LIST && ty.elems.size() == 2 && "frontier".equals(ty.elems.get(0).text)) {
					int dom = ctx.resolveDomain(Ctx.requireString(ty.elems.get(1), "frontier param domain"));
					int f = ctx.allocF();
					ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_FRONTIER, 0, f, 0,
							0, 0, pid, dom);
					TypedVal tv = TypedVal.frontier(f, dom);
					ctx.retainEnv(tv);
					ctx.env.put(pname, tv);
					ctx.declaredParamTypes.put(pname, "frontier");
				} else if (ty.kind == Kind.LIST && ty.elems.size() == 2
						&& "lane-frontier".equals(ty.elems.get(0).text)) {
					int dom = ctx.resolveDomain(Ctx.requireString(ty.elems.get(1), "lane-frontier param domain"));
					int f = ctx.allocF();
					ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_FRONTIER, 0, f, 0,
							0, 0, pid, dom);
					TypedVal tv = TypedVal.laneFrontier(f, dom);
					ctx.retainEnv(tv);
					ctx.env.put(pname, tv);
					ctx.declaredParamTypes.put(pname, "lane-frontier");
				} else if (ty.kind == Kind.LIST && (ty.elems.size() == 2 || ty.elems.size() == 3)
						&& "vec".equals(ty.elems.get(0).text)) {
					int dom = 0xFFFF;
					SExpr elemTypeExpr;
					if (ty.elems.size() == 2) {
						elemTypeExpr = ty.elems.get(1);
					} else if (ty.elems.get(1).kind == Kind.STRING) {
						dom = ctx.resolveDomain(ty.elems.get(1).text);
						elemTypeExpr = ty.elems.get(2);
					} else if (ty.elems.get(2).kind == Kind.STRING) {
						dom = ctx.resolveDomain(ty.elems.get(2).text);
						elemTypeExpr = ty.elems.get(1);
					} else {
						throw new IllegalArgumentException("PARSE_ERROR: malformed (vec elem_type \"Domain\")");
					}
					TypeSpec ts = ctx.parseScalarTypeSpec(elemTypeExpr);
					ValBank vb = switch (ts.scalarBank) {
						case SCALAR_I64 -> ValBank.VEC_I64;
						case SCALAR_U64 -> ValBank.VEC_U64;
						case SCALAR_F64 -> ValBank.VEC_F64;
						case SCALAR_BOOL -> ValBank.VEC_BOOL;
						case SCALAR_STR -> ValBank.VEC_STR;
						case SCALAR_DECIMAL -> ValBank.VEC_DECIMAL;
						default -> throw new IllegalArgumentException(
								"PARSE_ERROR: unsupported vector param element type " + ts.scalarBank);
					};
					// ImpulseVector.matchesExpectedParamTag expects SCALAR_* tags (1..5), not
					// domain IDs or raw ImpulseVector.TAG_* ordinals.
					int vtag = switch (vb) {
						case VEC_I64, VEC_DECIMAL -> ImpulseIsaTables.SCALAR_I64;
						case VEC_U64 -> ImpulseIsaTables.SCALAR_U64;
						case VEC_F64 -> ImpulseIsaTables.SCALAR_F64;
						case VEC_BOOL -> ImpulseIsaTables.SCALAR_BOOL_3VL;
						case VEC_STR -> ImpulseIsaTables.SCALAR_STR_HANDLE;
						default -> 0xFFFF;
					};
					String declElem = switch (vb) {
						case VEC_I64 -> "i64";
						case VEC_U64 -> "u64";
						case VEC_F64 -> "f64";
						case VEC_BOOL -> "bool";
						case VEC_STR -> "str";
						case VEC_DECIMAL -> "(decimal " + ts.precision + " " + ts.scale + ")";
						default -> "unknown";
					};
					if (ctx.hasOpt(OPT_REGISTER_REUSE)) {
						TypedVal tv = (vb == ValBank.VEC_DECIMAL)
								? TypedVal.lazyVecDecimalParam(dom, ts.precision, ts.scale, pid, vtag)
								: TypedVal.lazyVecParam(vb, dom, pid, vtag);
						ctx.env.put(pname, tv);
					} else {
						int v = ctx.allocV();
						ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_VEC, 0, v, 0, 0,
								0, pid, vtag);
						TypedVal tv = (vb == ValBank.VEC_DECIMAL)
								? TypedVal.vecDecimal(v, dom, ts.precision, ts.scale)
								: TypedVal.vec(vb, v, dom);
						ctx.retainEnv(tv);
						ctx.env.put(pname, tv);
					}
					ctx.declaredParamTypes.put(pname, "(vec " + declElem + ")");
				} else if (ty.kind == Kind.LIST && ty.elems.size() == 3 && "decimal".equals(ty.elems.get(0).text)) {
					TypeSpec ts = ctx.parseScalarTypeSpec(ty);
					int r = ctx.allocR();
					ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_SCALAR, 0, r, 0, 0,
							0, pid, ImpulseIsaTables.SCALAR_I64);
					TypedVal tv = TypedVal.decimal(r, ts.precision, ts.scale);
					ctx.retainEnv(tv);
					ctx.env.put(pname, tv);
					ctx.declaredParamTypes.put(pname, "(decimal " + ts.precision + " " + ts.scale + ")");
				} else if (ty.kind == Kind.SYMBOL) {
					ValBank vb = switch (ty.text) {
						case "i64", "i32" -> ValBank.SCALAR_I64;
						case "u64", "u32" -> ValBank.SCALAR_U64;
						case "f64", "f32" -> ValBank.SCALAR_F64;
						case "bool" -> ValBank.SCALAR_BOOL;
						case "str" -> ValBank.SCALAR_STR;
						default -> throw new IllegalArgumentException(
								"PARSE_ERROR: unknown scalar param type '" + ty.text + "'");
					};
					int r = ctx.allocR();
					int stag = switch (vb) {
						case SCALAR_U64 -> ImpulseIsaTables.SCALAR_U64;
						case SCALAR_F64 -> ImpulseIsaTables.SCALAR_F64;
						case SCALAR_BOOL -> ImpulseIsaTables.SCALAR_BOOL_3VL;
						case SCALAR_STR -> ImpulseIsaTables.SCALAR_STR_HANDLE;
						default -> ImpulseIsaTables.SCALAR_I64;
					};
					String declType = switch (vb) {
						case SCALAR_U64 -> "u64";
						case SCALAR_F64 -> "f64";
						case SCALAR_BOOL -> "bool";
						case SCALAR_STR -> "str";
						default -> "i64";
					};
					ctx.b.emitU16(ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.SUBOP_LOAD_PARAM_SCALAR, 0, r, 0, 0,
							0, pid, stag);
					TypedVal tv = TypedVal.scalar(vb, r);
					ctx.retainEnv(tv);
					ctx.env.put(pname, tv);
					ctx.declaredParamTypes.put(pname, declType);
				} else {
					throw new IllegalArgumentException("PARSE_ERROR: unsupported param type");
				}
			} else {
				ctx.inTailPos = (i + 1 == root.elems.size());
				lastVal = ctx.eval(form);
			}
		}
		if (explicitParamTypes != null && !explicitParamTypes.isEmpty()) {
			validateExplicitParamTypes(ctx.declaredParamTypes, explicitParamTypes);
		}
		int finalFReg = -1;
		if (ctx.outputSlot == 0 && lastVal != null && lastVal.bank.isAnyFrontier() && lastVal.reg >= 0
				&& lastVal.reg < 16) {
			finalFReg = lastVal.reg;
			if (ctx.primaryDomainId < 0 && lastVal.domId >= 0 && lastVal.domId != 0xFFFF) {
				ctx.primaryDomainId = lastVal.domId;
			}
		}
		if (optFlags == OPT_NONE) {
			ctx.b.emit(ImpulseIsaTables.OP_NOP, 0, 0, 0, 0, 0, 0, 0);
		}
		ctx.b.emit(ImpulseIsaTables.OP_HALT, ImpulseIsaTables.SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		if (ctx.hasOpt(OPT_CSE_PEEPHOLE)) {
			ctx.b.replaceWords(deduplicateStraightLine(ctx.b.toWordArray()));
		}
		if (ctx.hasOpt(OPT_DCE)) {
			ctx.b.replaceWords(eliminateDeadCode(ctx.b.toWordArray(), finalFReg));
		}

		int reqDoms = (snapshot != null && snapshot.getDomainNames() != null) ? snapshot.getDomainNames().size() : 0;
		ImpulseImpbContainer container = ctx.b.buildImpb(0, 0, reqDoms);
		ImpulseValidator.ValidationResult vr = ImpulseValidator.validate(container.codeWords);
		if (vr.status() != ImpulseIsaTables.IMPULSE_VM_OK) {
			throw new IllegalStateException("VALIDATION_ERROR: invalid v0.11 bytecode at pc=" + vr.badPc());
		}
		return new CompileResult(container, ctx.paramMap, ctx.outputNames, List.copyOf(ctx.outputSchema),
				Math.max(0, ctx.primaryDomainId), finalFReg);
	}

	private static void validateExplicitParamTypes(Map<String, String> declaredParamTypes,
			Map<String, String> explicitParamTypes) {
		for (Map.Entry<String, String> entry : explicitParamTypes.entrySet()) {
			String rawKey = entry.getKey();
			String rawType = entry.getValue();
			if (rawKey == null || rawKey.isBlank()) {
				throw new IllegalArgumentException("PARSE_ERROR: explicit parameter name must not be blank");
			}
			String key = rawKey.startsWith("$")
					? rawKey
					: (rawKey.startsWith("@") ? "$" + rawKey.substring(1) : "$" + rawKey);
			ExprLowerer.validateParamName(key);
			if (rawType == null || rawType.isBlank()) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: explicit parameter type for '" + key + "' must not be blank");
			}
			String upper = rawType.trim().toUpperCase();
			String normType = switch (upper) {
				case "NODE", "ID" -> "node";
				case "FRONTIER" -> "frontier";
				case "LANE_FRONTIER", "LANE-FRONTIER" -> "lane-frontier";
				default -> ExprLowerer.normalizeParamType(rawType);
			};
			String declared = declaredParamTypes.get(key);
			if (declared != null && !isCompatibleExplicitParamType(declared, normType)) {
				throw new IllegalArgumentException("TYPE_MISMATCH: explicit parameter type '" + rawType + "' for '"
						+ key + "' conflicts with declared ImpScheme type '" + declared + "'");
			}
		}
	}

	private static boolean isCompatibleExplicitParamType(String declared, String explicit) {
		if (declared.equals(explicit)) {
			return true;
		}
		if ("node".equals(declared) && ("u64".equals(explicit) || "i64".equals(explicit))) {
			return true;
		}
		if ("lane-frontier".equals(declared) && "frontier".equals(explicit)) {
			return true;
		}
		if ("u64".equals(declared) && "i64".equals(explicit)) {
			return true;
		}
		if ("(vec u64)".equals(declared) && "(vec i64)".equals(explicit)) {
			return true;
		}
		return false;
	}

	private record ConstKey(int subop, int imm16Lo, int imm16Hi, boolean hasExt, long extWord) {
	}

	private record ColKey(int subop, int imm16Lo, int imm16Hi) {
	}

	/**
	 * Post-lowering forward straight-line Common Subexpression Elimination (CSE)
	 * and peephole deduplication pass over {@code impOps} v0.11 bytecode:
	 * <ol>
	 * <li>Deduplicates identical {@code OP_LOAD_CONST} scalar loads across
	 * {@code R0..R15} with alias-based source-operand rewriting.</li>
	 * <li>Deduplicates identical {@code OP_LOAD_COLUMN} vector column loads across
	 * {@code V0..V15} with alias-based source-operand rewriting.</li>
	 * <li>Eliminates redundant self-moves ({@code OP_MOV} copy with
	 * {@code dst == s1}).</li>
	 * </ol>
	 * Safely bails out unchanged on any program containing control-flow jumps,
	 * calls, morsel blocks, stack spills, or unknown opcodes.
	 */
	static long[] deduplicateStraightLine(long[] words) {
		if (words.length == 0) {
			return words;
		}
		// 1. Parse instruction spans, verify straight-line known opcodes, record write
		// targets, and pre-scan in-place accumulator targets.
		int[] starts = new int[words.length];
		int[] lens = new int[words.length];
		int[] writeBank = new int[words.length];
		int[] writeReg = new int[words.length];
		int[] readRMask = new int[words.length];
		int[] readVMask = new int[words.length];
		boolean[] isRawSelfMove = new boolean[words.length];
		int accumRMask = 0;
		int accumVMask = 0;
		int nInsns = 0;

		for (int i = 0; i < words.length;) {
			long w = words[i];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			int s1 = (int) ((w >>> 16) & 0x0FL);
			int dst = (int) ((w >>> 20) & 0x0FL);
			boolean hasExt = (flags & ImpulseIsaTables.FLAG_EXTENDED) != 0;
			if (hasExt && i + 1 >= words.length) {
				return words;
			}
			int len = hasExt ? 2 : 1;
			if (isCseBailoutOp(op)) {
				return words;
			}
			if (op == ImpulseIsaTables.OP_ASSERT
					&& (subop == ImpulseIsaTables.SUBOP_ASSERT_ZF_SET || subop == ImpulseIsaTables.SUBOP_ASSERT_ZF_CLEAR
							|| subop == ImpulseIsaTables.SUBOP_ASSERT_ST_SET)) {
				return words;
			}
			int wBank;
			if (isSideEffectRootOp(op, subop)) {
				wBank = (op == ImpulseIsaTables.OP_STABLE_CHECK && subop == ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1)
						? 0
						: -1;
			} else {
				wBank = pureDstBank(op, subop);
				if (wBank < 0) {
					return words;
				}
			}
			if (wBank == 0 && (flags & ImpulseIsaTables.FLAG_ACCUM) != 0) {
				accumRMask |= (1 << dst);
			} else if (wBank == 2 && ((flags & ImpulseIsaTables.FLAG_ACCUM) != 0
					|| (op == ImpulseIsaTables.OP_VEC_POINT && subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_SET))) {
				accumVMask |= (1 << dst);
			}
			int packedReads = readRVMasks(w);
			starts[nInsns] = i;
			lens[nInsns] = len;
			writeBank[nInsns] = wBank;
			writeReg[nInsns] = dst;
			readRMask[nInsns] = packedReads & 0xFFFF;
			readVMask[nInsns] = (packedReads >>> 16) & 0xFFFF;
			isRawSelfMove[nInsns] = (op == ImpulseIsaTables.OP_MOV && (subop == ImpulseIsaTables.SUBOP_MOV_R
					|| subop == ImpulseIsaTables.SUBOP_MOV_F || subop == ImpulseIsaTables.SUBOP_MOV_V) && flags == 0
					&& dst == s1);
			nInsns++;
			i += len;
		}

		// 2. Forward single pass with alias rewriting, self-move removal, and CSE.
		int[] aliasR = new int[16];
		int[] aliasV = new int[16];
		Arrays.fill(aliasR, -1);
		Arrays.fill(aliasV, -1);
		ConstKey[] constVals = new ConstKey[16];
		ColKey[] colVals = new ColKey[16];

		long[] out = new long[words.length];
		int outPos = 0;
		boolean changed = false;

		for (int idx = 0; idx < nInsns; idx++) {
			int start = starts[idx];
			int len = lens[idx];
			long w = words[start];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			int dst = (int) ((w >>> 20) & 0x0FL);

			// Rewrite read-only source R and V operands through active aliases.
			long rw = rewriteSourceOperands(w, aliasR, aliasV);
			if (rw != w) {
				w = rw;
				changed = true;
			}

			// Peephole: redundant self-move elimination (copy with dst == s1).
			if (op == ImpulseIsaTables.OP_MOV && (subop == ImpulseIsaTables.SUBOP_MOV_R
					|| subop == ImpulseIsaTables.SUBOP_MOV_F || subop == ImpulseIsaTables.SUBOP_MOV_V) && flags == 0) {
				int s1 = (int) ((w >>> 16) & 0x0FL);
				if (dst == s1) {
					changed = true;
					continue;
				}
			}

			// CSE: OP_LOAD_CONST
			if (op == ImpulseIsaTables.OP_LOAD_CONST && (flags == 0 || flags == ImpulseIsaTables.FLAG_EXTENDED)
					&& ((accumRMask & (1 << dst)) == 0)) {
				boolean hasExt = (flags & ImpulseIsaTables.FLAG_EXTENDED) != 0 && len == 2;
				long extWord = hasExt ? words[start + 1] : 0L;
				int immLo = (int) ((w >>> 32) & 0xFFFFL);
				int immHi = (int) ((w >>> 48) & 0xFFFFL);
				ConstKey key = new ConstKey(subop, immLo, immHi, hasExt, extWord);

				int existing = -1;
				if (key.equals(constVals[dst])) {
					existing = dst;
				} else {
					for (int r = 0; r < 16; r++) {
						if (key.equals(constVals[r])
								&& isAliasSafe(idx, 0, dst, r, writeBank, writeReg, readRMask, isRawSelfMove, nInsns)) {
							existing = r;
							break;
						}
					}
				}
				if (existing >= 0) {
					if (existing != dst) {
						invalidateBankReg(dst, constVals, aliasR);
						aliasR[dst] = existing;
					}
					changed = true;
					continue;
				}
				// Keep instruction and record key in dst
				out[outPos++] = w;
				if (len == 2) {
					out[outPos++] = words[start + 1];
				}
				invalidateBankReg(dst, constVals, aliasR);
				constVals[dst] = key;
				continue;
			}

			// CSE: OP_LOAD_COLUMN
			if (op == ImpulseIsaTables.OP_LOAD_COLUMN && flags == 0 && ((accumVMask & (1 << dst)) == 0)) {
				int immLo = (int) ((w >>> 32) & 0xFFFFL);
				int immHi = (int) ((w >>> 48) & 0xFFFFL);
				ColKey key = new ColKey(subop, immLo, immHi);

				int existing = -1;
				if (key.equals(colVals[dst])) {
					existing = dst;
				} else {
					for (int v = 0; v < 16; v++) {
						if (key.equals(colVals[v])
								&& isAliasSafe(idx, 2, dst, v, writeBank, writeReg, readVMask, isRawSelfMove, nInsns)) {
							existing = v;
							break;
						}
					}
				}
				if (existing >= 0) {
					if (existing != dst) {
						invalidateBankReg(dst, colVals, aliasV);
						aliasV[dst] = existing;
					}
					changed = true;
					continue;
				}
				// Keep instruction and record key in dst
				out[outPos++] = w;
				if (len == 2) {
					out[outPos++] = words[start + 1];
				}
				invalidateBankReg(dst, colVals, aliasV);
				colVals[dst] = key;
				continue;
			}

			// Emit kept instruction
			out[outPos++] = w;
			if (len == 2) {
				out[outPos++] = words[start + 1];
			}

			// Invalidate written R or V register
			int wBank = writeBank[idx];
			if (wBank == 0) {
				invalidateBankReg(dst, constVals, aliasR);
			} else if (wBank == 2) {
				invalidateBankReg(dst, colVals, aliasV);
			}
		}

		if (!changed) {
			return words;
		}
		return Arrays.copyOf(out, outPos);
	}

	private static boolean isSideEffectRootOp(int op, int subop) {
		return switch (op) {
			case ImpulseIsaTables.OP_HALT, ImpulseIsaTables.OP_NOP, ImpulseIsaTables.OP_TRAP, ImpulseIsaTables.OP_THROW,
					ImpulseIsaTables.OP_SET_MAX_DOP, ImpulseIsaTables.OP_ASSERT, ImpulseIsaTables.OP_STABLE_CHECK,
					ImpulseIsaTables.OP_COLLECT ->
				true;
			case ImpulseIsaTables.OP_VEC_3VL_OP -> subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_ASSERT_FINITE;
			default -> false;
		};
	}

	private static <T> void invalidateBankReg(int reg, T[] vals, int[] alias) {
		vals[reg] = null;
		alias[reg] = -1;
		for (int k = 0; k < 16; k++) {
			if (alias[k] == reg) {
				alias[k] = -1;
			}
		}
	}

	/**
	 * Verifies that aliasing {@code dst -> existing} in {@code bank} is sound:
	 * {@code dst} must not be read after {@code existing} is overwritten (before
	 * {@code dst} is redefined or the end of the straight-line program).
	 */
	private static boolean isAliasSafe(int idx, int bank, int dst, int existing, int[] writeBank, int[] writeReg,
			int[] readMask, boolean[] isRawSelfMove, int nInsns) {
		if (existing == dst) {
			return true;
		}
		int dstBit = 1 << dst;
		boolean existingClobbered = false;
		for (int j = idx + 1; j < nInsns; j++) {
			if (isRawSelfMove[j]) {
				continue;
			}
			if (existingClobbered && (readMask[j] & dstBit) != 0) {
				return false;
			}
			if (writeBank[j] == bank) {
				if (writeReg[j] == dst) {
					return true;
				}
				if (writeReg[j] == existing) {
					existingClobbered = true;
				}
			}
		}
		return true;
	}

	/**
	 * Returns a packed 32-bit mask of source registers read by instruction word
	 * {@code w}: bits {@code 0..15} are {@code R0..R15} and bits {@code 16..31} are
	 * {@code V0..V15}.
	 */
	private static int readRVMasks(long w) {
		int op = (int) (w & 0xFFL);
		int subop = (int) ((w >>> 8) & 0x0FL);
		int flags = (int) ((w >>> 12) & 0x0FL);
		int s1 = (int) ((w >>> 16) & 0x0FL);
		int s3 = (int) ((w >>> 24) & 0x0FL);
		int s2 = (int) ((w >>> 28) & 0x0FL);
		boolean scalarRhs = (flags & ImpulseIsaTables.FLAG_SCALAR_RHS) != 0;
		int rMask = 0;
		int vMask = 0;

		switch (op) {
			case ImpulseIsaTables.OP_HALT, ImpulseIsaTables.OP_NOP, ImpulseIsaTables.OP_TRAP,
					ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.OP_LOAD_PARAM,
					ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.OP_HAS_TOPOLOGY, ImpulseIsaTables.OP_SET_OP,
					ImpulseIsaTables.OP_SET_COMPLEMENT, ImpulseIsaTables.OP_SET_CARDINALITY, ImpulseIsaTables.OP_WALK ->
				{
				}
			case ImpulseIsaTables.OP_GRAPH_KERNEL -> {
				if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PAGERANK_PULL
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_CN
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_JACCARD) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PPR_ACL) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_THROW -> {
				if (subop == ImpulseIsaTables.SUBOP_THROW_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_SET_MAX_DOP -> {
				if (subop == ImpulseIsaTables.SUBOP_SET_MAX_DOP_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_STABLE_CHECK -> {
				if (subop == ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1) {
					vMask |= (1 << s1) | (1 << s2);
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_DEGREE -> {
				if (subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_FWD_R
						|| subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_REV_R) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_ASSERT -> {
				if (subop == ImpulseIsaTables.SUBOP_ASSERT_TRUE_R || subop == ImpulseIsaTables.SUBOP_ASSERT_NOT_NULL_R
						|| subop == ImpulseIsaTables.SUBOP_ASSERT_IS_NULL_R) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_COLLECT -> {
				if (subop == ImpulseIsaTables.SUBOP_COLLECT_VEC || subop == ImpulseIsaTables.SUBOP_COLLECT_TABLE_COL) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_COLLECT_SCALAR) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_INIT_DOMAIN_SPAN -> {
				if (subop != ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN) {
					rMask |= (1 << s1) | (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_FSEED -> {
				if (subop == ImpulseIsaTables.SUBOP_FSEED_SINGLE_REG || subop == ImpulseIsaTables.SUBOP_FSEED_INSERT_REG
						|| subop == ImpulseIsaTables.SUBOP_FSEED_REMOVE_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_MOV -> {
				if (subop == ImpulseIsaTables.SUBOP_MOV_R) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_MOV_V) {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_INT_ALU -> {
				rMask |= (1 << s1);
				if (s3 == 0 && subop != ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_NOT) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_FP_ALU -> {
				rMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_DIV
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MIN
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MAX
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					rMask |= (1 << s2);
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_3VL -> {
				rMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_NOT && subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NOT_NULL) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_DECIMAL_ALU -> {
				rMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_ROUND
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_SAFE) {
					rMask |= (1 << s2);
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_MUL_DIV_ROUND) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_SET_CONTAINS -> rMask |= (1 << s2);
			case ImpulseIsaTables.OP_SET_CONVERT -> {
				if (subop != ImpulseIsaTables.SUBOP_SET_CONVERT_F2V_IDS
						&& subop != ImpulseIsaTables.SUBOP_SET_CONVERT_F2B) {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_WALK_FILTERED -> {
				if ((subop & 7) <= 5) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_SPMV -> {
				if (subop != ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_GATHER_NODE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_VEC) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_SCALAR) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_GATHER_EDGE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_VEC) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_SCALAR) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_GATHER_VEC -> vMask |= (1 << s1) | (1 << s2);
			case ImpulseIsaTables.OP_NODE_FILTER -> {
				if (subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NOT_NULL) {
					if (scalarRhs) {
						rMask |= (1 << s2);
						if (subop == ImpulseIsaTables.SUBOP_NODE_FILTER_BETWEEN) {
							rMask |= (1 << s3);
						}
					} else {
						vMask |= (1 << s2);
						if (subop == ImpulseIsaTables.SUBOP_NODE_FILTER_BETWEEN) {
							vMask |= (1 << s3);
						}
					}
				}
			}
			case ImpulseIsaTables.OP_INDEX_SCAN -> {
				rMask |= (1 << s2);
				if (subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC
						|| subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_CMP -> {
				vMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_VEC_CMP_IN_SET) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_CMP_BETWEEN) {
					if (scalarRhs) {
						rMask |= (1 << s3);
					} else {
						vMask |= (1 << s3);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_3VL_OP -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND || subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR
						|| subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_XOR) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_STR_PRED, ImpulseIsaTables.OP_COALESCE -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_ARITH -> {
				vMask |= (1 << s1);
				if (subop <= 7) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_EXP_LOG -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_POW
						|| subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_HYPOT) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_TRIG_HYP -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_TRIG_HYP_ATAN2) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_ACT -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_ACT_LEAKY_RELU) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_INT_BITWISE -> {
				vMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_NOT
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_POPCOUNT
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CLZ
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CTZ
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_BSWAP) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
			}
			case ImpulseIsaTables.OP_VEC_TERNARY -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if (subop == 0 || subop == 2 || subop == 4 || subop == 6) {
					vMask |= (1 << s3);
				} else if (subop == 1 || subop == 3 || subop == 5 || subop == 7 || subop == 8 || subop == 9) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_BLEND -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if ((subop & 1) != 0) {
					rMask |= (1 << s3);
				} else {
					vMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_INIT -> {
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VEC_POINT -> {
				if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET) {
					vMask |= (1 << s1);
					rMask |= (1 << s2);
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_SET) {
					rMask |= (1 << s1) | (1 << s2);
				} else {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_VEC_REDUCE -> vMask |= (1 << s1);
			case ImpulseIsaTables.OP_TOP_K -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VECTOR_ANN_SEARCH -> {
				vMask |= (1 << s1);
				rMask |= (1 << s2);
			}
			case ImpulseIsaTables.OP_VECTOR_RERANK -> vMask |= (1 << s1) | (1 << s2);
			case ImpulseIsaTables.OP_LANE_INIT_SEEDS -> vMask |= (1 << s1);
			case ImpulseIsaTables.OP_LANE_INIT_GROUPS -> vMask |= (1 << s1) | (1 << s2);
			case ImpulseIsaTables.OP_LANE_WALK -> {
				if (subop == ImpulseIsaTables.SUBOP_LANE_WALK_FWD_EDGE_MASKED
						|| subop == ImpulseIsaTables.SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR_MASKED) {
					vMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_LANE_BITWISE -> {
				if (subop != ImpulseIsaTables.SUBOP_LANE_BITWISE_AND_NOT_LANES && scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_LANE_FILTER_QUORUM, ImpulseIsaTables.OP_LANE_REDUCE_AND -> {
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_LANE_REDUCE_ATTR -> {
				if (subop != ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT) {
					vMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VEC_DECIMAL_ALU -> {
				vMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_DIV_SAFE
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_R
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					rMask |= (1 << s3);
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_V) {
					vMask |= (1 << s3);
				}
			}
			default -> {
			}
		}
		return (rMask & 0xFFFF) | ((vMask & 0xFFFF) << 16);
	}

	private static long rewriteS1(long w, int newReg) {
		return (w & ~(0x0FL << 16)) | ((newReg & 0x0FL) << 16);
	}

	private static long rewriteS3(long w, int newReg) {
		return (w & ~(0x0FL << 24)) | ((newReg & 0x0FL) << 24);
	}

	private static long rewriteS2(long w, int newReg) {
		return (w & ~(0x0FL << 28)) | ((newReg & 0x0FL) << 28);
	}

	private static int mapAlias(int reg, int[] alias) {
		int m = alias[reg];
		return m >= 0 ? m : reg;
	}

	private static long rewriteSourceOperands(long w, int[] aliasR, int[] aliasV) {
		int op = (int) (w & 0xFFL);
		int subop = (int) ((w >>> 8) & 0x0FL);
		int flags = (int) ((w >>> 12) & 0x0FL);
		int s1 = (int) ((w >>> 16) & 0x0FL);
		int s3 = (int) ((w >>> 24) & 0x0FL);
		int s2 = (int) ((w >>> 28) & 0x0FL);
		boolean scalarRhs = (flags & ImpulseIsaTables.FLAG_SCALAR_RHS) != 0;

		switch (op) {
			case ImpulseIsaTables.OP_HALT, ImpulseIsaTables.OP_NOP, ImpulseIsaTables.OP_TRAP,
					ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.OP_LOAD_PARAM,
					ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.OP_HAS_TOPOLOGY, ImpulseIsaTables.OP_SET_OP,
					ImpulseIsaTables.OP_SET_COMPLEMENT, ImpulseIsaTables.OP_SET_CARDINALITY,
					ImpulseIsaTables.OP_WALK -> {
				return w;
			}
			case ImpulseIsaTables.OP_GRAPH_KERNEL -> {
				if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PAGERANK_PULL
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_CN
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_JACCARD) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				} else if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PPR_ACL) {
					return rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_THROW -> {
				if (subop == ImpulseIsaTables.SUBOP_THROW_REG) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SET_MAX_DOP -> {
				if (subop == ImpulseIsaTables.SUBOP_SET_MAX_DOP_REG) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_STABLE_CHECK -> {
				if (subop == ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1) {
					w = rewriteS1(w, mapAlias(s1, aliasV));
					w = rewriteS2(w, mapAlias(s2, aliasV));
					w = rewriteS3(w, mapAlias(s3, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_DEGREE -> {
				if (subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_FWD_R
						|| subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_REV_R) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_ASSERT -> {
				if (subop == ImpulseIsaTables.SUBOP_ASSERT_TRUE_R || subop == ImpulseIsaTables.SUBOP_ASSERT_NOT_NULL_R
						|| subop == ImpulseIsaTables.SUBOP_ASSERT_IS_NULL_R) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_COLLECT -> {
				if (subop == ImpulseIsaTables.SUBOP_COLLECT_VEC || subop == ImpulseIsaTables.SUBOP_COLLECT_TABLE_COL) {
					return rewriteS1(w, mapAlias(s1, aliasV));
				}
				if (subop == ImpulseIsaTables.SUBOP_COLLECT_SCALAR) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_INIT_DOMAIN_SPAN -> {
				if (subop != ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN) {
					w = rewriteS1(w, mapAlias(s1, aliasR));
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_FSEED -> {
				if (subop == ImpulseIsaTables.SUBOP_FSEED_SINGLE_REG || subop == ImpulseIsaTables.SUBOP_FSEED_INSERT_REG
						|| subop == ImpulseIsaTables.SUBOP_FSEED_REMOVE_REG) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_MOV -> {
				if (subop == ImpulseIsaTables.SUBOP_MOV_R) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				if (subop == ImpulseIsaTables.SUBOP_MOV_V) {
					return rewriteS1(w, mapAlias(s1, aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SCALAR_INT_ALU -> {
				w = rewriteS1(w, mapAlias(s1, aliasR));
				if (s3 == 0 && subop != ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_NOT) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SCALAR_FP_ALU -> {
				w = rewriteS1(w, mapAlias(s1, aliasR));
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_DIV
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MIN
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MAX
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					w = rewriteS3(w, mapAlias(s3, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SCALAR_3VL -> {
				w = rewriteS1(w, mapAlias(s1, aliasR));
				if (subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_NOT && subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NOT_NULL) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SCALAR_DECIMAL_ALU -> {
				w = rewriteS1(w, mapAlias(s1, aliasR));
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_ROUND
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_SAFE) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_MUL_DIV_ROUND) {
					w = rewriteS3(w, mapAlias(s3, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SET_CONTAINS -> {
				return rewriteS2(w, mapAlias(s2, aliasR));
			}
			case ImpulseIsaTables.OP_SET_CONVERT -> {
				if (subop != ImpulseIsaTables.SUBOP_SET_CONVERT_F2V_IDS
						&& subop != ImpulseIsaTables.SUBOP_SET_CONVERT_F2B) {
					return rewriteS1(w, mapAlias(s1, aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_WALK_FILTERED -> {
				if ((subop & 7) <= 5) {
					return rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_SPMV -> {
				if (subop != ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_GATHER_NODE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_VEC) {
					return rewriteS1(w, mapAlias(s1, aliasV));
				}
				if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_SCALAR) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_GATHER_EDGE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_VEC) {
					return rewriteS1(w, mapAlias(s1, aliasV));
				}
				if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_SCALAR) {
					return rewriteS1(w, mapAlias(s1, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_GATHER_VEC -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, aliasV));
				return w;
			}
			case ImpulseIsaTables.OP_NODE_FILTER -> {
				if (subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NOT_NULL) {
					int[] rhsAlias = scalarRhs ? aliasR : aliasV;
					w = rewriteS2(w, mapAlias(s2, rhsAlias));
					if (subop == ImpulseIsaTables.SUBOP_NODE_FILTER_BETWEEN) {
						w = rewriteS3(w, mapAlias(s3, rhsAlias));
					}
				}
				return w;
			}
			case ImpulseIsaTables.OP_INDEX_SCAN -> {
				w = rewriteS2(w, mapAlias(s2, aliasR));
				if (subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC
						|| subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO) {
					w = rewriteS3(w, mapAlias(s3, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_CMP -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop != ImpulseIsaTables.SUBOP_VEC_CMP_IN_SET) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_CMP_BETWEEN) {
					w = rewriteS3(w, mapAlias(s3, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_3VL_OP -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND || subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR
						|| subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_XOR) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_STR_PRED, ImpulseIsaTables.OP_COALESCE -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				return w;
			}
			case ImpulseIsaTables.OP_VEC_MATH_ARITH -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop <= 7) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_MATH_EXP_LOG -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_POW
						|| subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_HYPOT) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_MATH_TRIG_HYP -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_TRIG_HYP_ATAN2) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_MATH_ACT -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop == ImpulseIsaTables.SUBOP_VEC_MATH_ACT_LEAKY_RELU) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_INT_BITWISE -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_NOT
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_POPCOUNT
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CLZ
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CTZ
						&& subop != ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_BSWAP) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_TERNARY -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				if (subop == 0 || subop == 2 || subop == 4 || subop == 6) {
					w = rewriteS3(w, mapAlias(s3, aliasV));
				} else if (subop == 1 || subop == 3 || subop == 5 || subop == 7 || subop == 8 || subop == 9) {
					w = rewriteS3(w, mapAlias(s3, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_BLEND -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				w = rewriteS3(w, mapAlias(s3, (subop & 1) != 0 ? aliasR : aliasV));
				return w;
			}
			case ImpulseIsaTables.OP_VEC_INIT -> {
				if (scalarRhs) {
					return rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_POINT -> {
				if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET) {
					w = rewriteS1(w, mapAlias(s1, aliasV));
					w = rewriteS2(w, mapAlias(s2, aliasR));
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_SET) {
					w = rewriteS1(w, mapAlias(s1, aliasR));
					w = rewriteS2(w, mapAlias(s2, aliasR));
				} else {
					w = rewriteS1(w, mapAlias(s1, aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_REDUCE -> {
				return rewriteS1(w, mapAlias(s1, aliasV));
			}
			case ImpulseIsaTables.OP_TOP_K -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (scalarRhs) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VECTOR_ANN_SEARCH -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, aliasR));
				return w;
			}
			case ImpulseIsaTables.OP_VECTOR_RERANK -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, aliasV));
				return w;
			}
			case ImpulseIsaTables.OP_LANE_INIT_SEEDS -> {
				return rewriteS1(w, mapAlias(s1, aliasV));
			}
			case ImpulseIsaTables.OP_LANE_INIT_GROUPS -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				w = rewriteS2(w, mapAlias(s2, aliasV));
				return w;
			}
			case ImpulseIsaTables.OP_LANE_WALK -> {
				if (subop == ImpulseIsaTables.SUBOP_LANE_WALK_FWD_EDGE_MASKED
						|| subop == ImpulseIsaTables.SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR_MASKED) {
					w = rewriteS2(w, mapAlias(s2, aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_LANE_BITWISE -> {
				if (subop != ImpulseIsaTables.SUBOP_LANE_BITWISE_AND_NOT_LANES && scalarRhs) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_LANE_FILTER_QUORUM, ImpulseIsaTables.OP_LANE_REDUCE_AND -> {
				if (scalarRhs) {
					w = rewriteS2(w, mapAlias(s2, aliasR));
				}
				return w;
			}
			case ImpulseIsaTables.OP_LANE_REDUCE_ATTR -> {
				if (subop != ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT) {
					w = rewriteS2(w, mapAlias(s2, aliasV));
				}
				return w;
			}
			case ImpulseIsaTables.OP_VEC_DECIMAL_ALU -> {
				w = rewriteS1(w, mapAlias(s1, aliasV));
				if (subop <= ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_DIV_SAFE
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					w = rewriteS2(w, mapAlias(s2, scalarRhs ? aliasR : aliasV));
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_R
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					w = rewriteS3(w, mapAlias(s3, aliasR));
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_V) {
					w = rewriteS3(w, mapAlias(s3, aliasV));
				}
				return w;
			}
			default -> {
				return w;
			}
		}
	}

	/**
	 * Post-lowering backward register-liveness Dead Code Elimination (DCE) pass
	 * over straight-line {@code impOps} v0.11 bytecode, including atomic morsel
	 * blocks ({@code OP_WALK_MORSEL}/{@code OP_FILTER_MORSEL} ..
	 * {@code OP_MORSEL_END}) and spill/reload pairs ({@code OP_SPILL} /
	 * {@code OP_RELOAD}). Preserves {@code (word, extWord)} pairs when
	 * {@code FLAG_EXTENDED} ({@code 0x08}) is set, and safely bails out on any
	 * program containing control-flow jumps, calls, swaps, malformed morsels, or
	 * out-of-range spills.
	 */
	static long[] eliminateDeadCode(long[] words) {
		return eliminateDeadCode(words, -1);
	}

	static long[] eliminateDeadCode(long[] words, int finalFReg) {
		if (words.length == 0) {
			return words;
		}
		// 1. Parse words into instruction spans [startIdx, len], match morsel blocks,
		// and check for bailout ops.
		int[] starts = new int[words.length];
		int[] lens = new int[words.length];
		int[] morselStart = new int[words.length];
		int nInsns = 0;
		int activeMorselStart = -1;
		for (int i = 0; i < words.length;) {
			long w = words[i];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			boolean hasExt = (flags & ImpulseIsaTables.FLAG_EXTENDED) != 0;
			if (hasExt && i + 1 >= words.length) {
				return words;
			}
			int len = hasExt ? 2 : 1;
			if (isDceControlFlowBailoutOp(op)) {
				return words;
			}
			if (op == ImpulseIsaTables.OP_ASSERT
					&& (subop == ImpulseIsaTables.SUBOP_ASSERT_ZF_SET || subop == ImpulseIsaTables.SUBOP_ASSERT_ZF_CLEAR
							|| subop == ImpulseIsaTables.SUBOP_ASSERT_ST_SET)) {
				return words;
			}
			morselStart[nInsns] = -1;
			if (op == ImpulseIsaTables.OP_WALK_MORSEL || op == ImpulseIsaTables.OP_FILTER_MORSEL) {
				if (activeMorselStart >= 0) {
					return words;
				}
				activeMorselStart = nInsns;
			} else if (op == ImpulseIsaTables.OP_MORSEL_END) {
				if (activeMorselStart < 0) {
					return words;
				}
				morselStart[nInsns] = activeMorselStart;
				activeMorselStart = -1;
			} else if (op == ImpulseIsaTables.OP_MORSEL_COMMIT) {
				if (activeMorselStart < 0) {
					return words;
				}
			} else if (op == ImpulseIsaTables.OP_SPILL || op == ImpulseIsaTables.OP_RELOAD) {
				if (activeMorselStart >= 0) {
					return words;
				}
				int immLo = (int) ((w >>> 32) & 0xFFFFL);
				if (subop > 2 || immLo >= 16) {
					return words;
				}
			} else if (activeMorselStart >= 0) {
				if (!isSideEffectRootOp(op, subop) && pureDstBank(op, subop) < 0) {
					return words;
				}
			}
			starts[nInsns] = i;
			lens[nInsns] = len;
			nInsns++;
			i += len;
		}
		if (activeMorselStart >= 0) {
			return words;
		}

		// 2. Walk instructions backwards tracking 16-bit live masks for R, F, V banks
		// and 16-bit live masks for spill slots 0..15 in each bank.
		boolean[] keep = new boolean[nInsns];
		int liveR = 0;
		int liveF = (finalFReg >= 0 && finalFReg < 16) ? (1 << finalFReg) : 0;
		int liveV = 0;
		int liveSpillR = 0;
		int liveSpillF = 0;
		int liveSpillV = 0;
		int keptWordCount = 0;
		int[] readMasks = new int[3];

		for (int idx = nInsns - 1; idx >= 0; idx--) {
			long w = words[starts[idx]];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			int s1 = (int) ((w >>> 16) & 0x0FL);
			int dst = (int) ((w >>> 20) & 0x0FL);
			boolean accum = (flags & ImpulseIsaTables.FLAG_ACCUM) != 0;

			// Case 1: Atomic morsel block [startIdx .. idx]
			if (op == ImpulseIsaTables.OP_MORSEL_END) {
				int startIdx = morselStart[idx];
				boolean morselLive = false;
				for (int k = startIdx + 1; k < idx; k++) {
					long wk = words[starts[k]];
					int opK = (int) (wk & 0xFFL);
					int subopK = (int) ((wk >>> 8) & 0x0FL);
					int dstK = (int) ((wk >>> 20) & 0x0FL);
					if (isSideEffectRootOp(opK, subopK) || canTrapOp(opK, subopK)) {
						morselLive = true;
						break;
					}
					if (opK == ImpulseIsaTables.OP_MORSEL_COMMIT) {
						if (subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_FRONTIER
								|| subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_LANE_OR) {
							if ((liveF & (1 << dstK)) != 0) {
								morselLive = true;
								break;
							}
						} else if (subopK >= 2 && subopK <= 7) {
							if ((liveV & (1 << dstK)) != 0) {
								morselLive = true;
								break;
							}
						} else if (subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_COUNT_ADD_R) {
							if ((liveR & (1 << dstK)) != 0) {
								morselLive = true;
								break;
							}
						} else {
							// subop == 9 (SCATTER_ADD_CHK, can trap on decimal overflow) or subop >= 10
							morselLive = true;
							break;
						}
					} else if (pureDstBank(opK, subopK) == 0 && (liveR & (1 << dstK)) != 0) {
						morselLive = true;
						break;
					}
				}

				if (morselLive) {
					for (int k = startIdx; k <= idx; k++) {
						keep[k] = true;
						keptWordCount += lens[k];
					}
					// Header outer reads
					long wh = words[starts[startIdx]];
					int headerOp = (int) (wh & 0xFFL);
					int headerFlags = (int) ((wh >>> 12) & 0x0FL);
					int headerS1 = (int) ((wh >>> 16) & 0x0FL);
					int headerS3 = (int) ((wh >>> 24) & 0x0FL);
					liveF |= (1 << headerS1);
					if (headerOp == ImpulseIsaTables.OP_WALK_MORSEL
							&& (headerFlags & ImpulseIsaTables.FLAG_MASKED_S3) != 0) {
						liveF |= (1 << headerS3);
					}
					// Body outer reads
					for (int k = startIdx + 1; k < idx; k++) {
						long wk = words[starts[k]];
						int opK = (int) (wk & 0xFFL);
						int subopK = (int) ((wk >>> 8) & 0x0FL);
						if (opK == ImpulseIsaTables.OP_MORSEL_COMMIT) {
							int flagsK = (int) ((wk >>> 12) & 0x0FL);
							int s1K = (int) ((wk >>> 16) & 0x0FL);
							int dstK = (int) ((wk >>> 20) & 0x0FL);
							int s3K = (int) ((wk >>> 24) & 0x0FL);
							int s2K = (int) ((wk >>> 28) & 0x0FL);
							boolean maskedK = (flagsK & ImpulseIsaTables.FLAG_MASKED_S3) != 0;
							boolean scalarRhsK = (flagsK & ImpulseIsaTables.FLAG_SCALAR_RHS) != 0;
							// Target register (in-place accumulator) stays live
							if (subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_FRONTIER
									|| subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_YIELD_LANE_OR) {
								liveF |= (1 << dstK);
							} else if (subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_COUNT_ADD_R) {
								liveR |= (1 << dstK);
							} else if ((subopK >= 2 && subopK <= 7)
									|| subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_SCATTER_ADD_CHK) {
								liveV |= (1 << dstK);
							}
							// Source operands (outer banks only)
							if (subopK != ImpulseIsaTables.SUBOP_MORSEL_COMMIT_COUNT_ADD_R && s1K < 8) {
								liveV |= (1 << s1K);
							}
							if ((subopK >= 1 && subopK <= 7)
									|| subopK == ImpulseIsaTables.SUBOP_MORSEL_COMMIT_SCATTER_ADD_CHK) {
								if (scalarRhsK) {
									liveR |= (1 << s2K);
								} else if (s2K < 8) {
									liveV |= (1 << s2K);
								}
							}
							if (maskedK && s3K < 8) {
								liveF |= (1 << s3K);
							}
						} else {
							if (!markInstructionReads(wk, readMasks)) {
								return words;
							}
							liveR |= readMasks[0];
							liveF |= (readMasks[1] & 0x00FF);
							liveV |= (readMasks[2] & 0x00FF);
						}
					}
				}
				idx = startIdx;
				continue;
			}

			// Case 2: OP_RELOAD (bank=subop: 0=R, 1=F, 2=V; slot=immLo)
			if (op == ImpulseIsaTables.OP_RELOAD) {
				int slot = (int) ((w >>> 32) & 0xFFFFL);
				int dstBit = 1 << dst;
				int slotBit = 1 << slot;
				if (subop == 0) {
					if ((liveR & dstBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveR &= ~dstBit;
						liveSpillR |= slotBit;
					}
				} else if (subop == 1) {
					if ((liveF & dstBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveF &= ~dstBit;
						liveSpillF |= slotBit;
					}
				} else {
					if ((liveV & dstBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveV &= ~dstBit;
						liveSpillV |= slotBit;
					}
				}
				continue;
			}

			// Case 3: OP_SPILL (bank=subop: 0=R, 1=F, 2=V; slot=immLo)
			if (op == ImpulseIsaTables.OP_SPILL) {
				int slot = (int) ((w >>> 32) & 0xFFFFL);
				int s1Bit = 1 << s1;
				int slotBit = 1 << slot;
				if (subop == 0) {
					if ((liveSpillR & slotBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveSpillR &= ~slotBit;
						liveR |= s1Bit;
					}
				} else if (subop == 1) {
					if ((liveSpillF & slotBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveSpillF &= ~slotBit;
						liveF |= s1Bit;
					}
				} else {
					if ((liveSpillV & slotBit) != 0) {
						keep[idx] = true;
						keptWordCount += lens[idx];
						liveSpillV &= ~slotBit;
						liveV |= s1Bit;
					}
				}
				continue;
			}

			// Case 4a: Side-effecting / root ops: always keep
			if (isSideEffectRootOp(op, subop)) {
				keep[idx] = true;
				keptWordCount += lens[idx];
				if (op == ImpulseIsaTables.OP_STABLE_CHECK && subop == ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1) {
					liveR &= ~(1 << dst);
				}
				if (!markInstructionReads(w, readMasks)) {
					return words;
				}
				liveR |= readMasks[0];
				liveF |= readMasks[1];
				liveV |= readMasks[2];
				continue;
			}

			// Case 4b: Pure register-producing ops: determine destination bank (0=R, 1=F,
			// 2=V, -1=unknown)
			int dstBank = pureDstBank(op, subop);
			if (dstBank < 0) {
				// Unknown / unhandled op: bail out conservatively
				return words;
			}

			int dstBit = 1 << dst;
			boolean dstLive = canTrapOp(op, subop) || switch (dstBank) {
				case 0 -> (liveR & dstBit) != 0;
				case 1 -> (liveF & dstBit) != 0;
				default -> (liveV & dstBit) != 0;
			};
			if (!dstLive) {
				// Dead instruction — drop (including its 0xFF extension payload word if any)
				continue;
			}

			keep[idx] = true;
			keptWordCount += lens[idx];

			// Clear dst from live mask unless instruction accumulates / mutates dst
			// in-place
			boolean inPlace = accum
					|| (op == ImpulseIsaTables.OP_FSEED && (subop == ImpulseIsaTables.SUBOP_FSEED_INSERT_REG
							|| subop == ImpulseIsaTables.SUBOP_FSEED_REMOVE_REG))
					|| (op == ImpulseIsaTables.OP_VEC_POINT && subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_SET);
			if (!inPlace) {
				if (dstBank == 0) {
					liveR &= ~dstBit;
				} else if (dstBank == 1) {
					liveF &= ~dstBit;
				} else {
					liveV &= ~dstBit;
				}
			}

			// Mark all source registers live
			if (!markInstructionReads(w, readMasks)) {
				return words;
			}
			liveR |= readMasks[0];
			liveF |= readMasks[1];
			liveV |= readMasks[2];
		}

		if (keptWordCount == words.length) {
			return words;
		}
		long[] out = new long[keptWordCount];
		int pos = 0;
		for (int idx = 0; idx < nInsns; idx++) {
			if (!keep[idx]) {
				continue;
			}
			int start = starts[idx];
			int len = lens[idx];
			out[pos++] = words[start];
			if (len == 2) {
				out[pos++] = words[start + 1];
			}
		}
		return out;
	}

	/**
	 * Computes the 16-bit source register read masks for instruction word {@code w}
	 * into {@code outMasks} ({@code [0]=R, [1]=F, [2]=V}). Returns {@code false} if
	 * {@code op} is unknown/unhandled.
	 */
	private static boolean markInstructionReads(long w, int[] outMasks) {
		int op = (int) (w & 0xFFL);
		int subop = (int) ((w >>> 8) & 0x0FL);
		int flags = (int) ((w >>> 12) & 0x0FL);
		int s1 = (int) ((w >>> 16) & 0x0FL);
		int s3 = (int) ((w >>> 24) & 0x0FL);
		int s2 = (int) ((w >>> 28) & 0x0FL);
		boolean masked = (flags & ImpulseIsaTables.FLAG_MASKED_S3) != 0;
		boolean scalarRhs = (flags & ImpulseIsaTables.FLAG_SCALAR_RHS) != 0;

		int rMask = 0;
		int fMask = 0;
		int vMask = 0;

		switch (op) {
			case ImpulseIsaTables.OP_HALT, ImpulseIsaTables.OP_NOP, ImpulseIsaTables.OP_TRAP,
					ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.OP_LOAD_CONST_POOL, ImpulseIsaTables.OP_LOAD_PARAM,
					ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.OP_HAS_TOPOLOGY -> {
				// No register inputs
			}
			case ImpulseIsaTables.OP_THROW -> {
				if (subop == ImpulseIsaTables.SUBOP_THROW_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_SET_MAX_DOP -> {
				if (subop == ImpulseIsaTables.SUBOP_SET_MAX_DOP_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_ASSERT -> {
				if (subop == ImpulseIsaTables.SUBOP_ASSERT_TRUE_R || subop == ImpulseIsaTables.SUBOP_ASSERT_NOT_NULL_R
						|| subop == ImpulseIsaTables.SUBOP_ASSERT_IS_NULL_R) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_ASSERT_NONEMPTY_F
						|| subop == ImpulseIsaTables.SUBOP_ASSERT_EMPTY_F) {
					fMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_STABLE_CHECK -> {
				if (subop == ImpulseIsaTables.SUBOP_STABLE_CHECK_VEC_L1) {
					vMask |= (1 << s1) | (1 << s2);
					rMask |= (1 << s3);
				} else {
					fMask |= (1 << s1) | (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_COLLECT -> {
				if (subop == ImpulseIsaTables.SUBOP_COLLECT_FRONTIER_BITSET
						|| subop == ImpulseIsaTables.SUBOP_COLLECT_FRONTIER_IDS) {
					fMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_COLLECT_VEC
						|| subop == ImpulseIsaTables.SUBOP_COLLECT_TABLE_COL) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_COLLECT_SCALAR) {
					rMask |= (1 << s1);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_INIT_DOMAIN_SPAN -> {
				if (subop != ImpulseIsaTables.SUBOP_INIT_DOMAIN_SPAN_ALL_SPAN) {
					rMask |= (1 << s1) | (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_FSEED -> {
				if (subop == ImpulseIsaTables.SUBOP_FSEED_SINGLE_REG || subop == ImpulseIsaTables.SUBOP_FSEED_INSERT_REG
						|| subop == ImpulseIsaTables.SUBOP_FSEED_REMOVE_REG) {
					rMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_MOV -> {
				if (subop == ImpulseIsaTables.SUBOP_MOV_R) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_MOV_F) {
					fMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_MOV_V) {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_INT_ALU -> {
				rMask |= (1 << s1);
				if (s3 == 0 && subop != ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_NOT) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_FP_ALU -> {
				rMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_DIV
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MIN
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_MAX
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					rMask |= (1 << s2);
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_FMA
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_FP_ALU_SAFE_DIV) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_3VL -> {
				rMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_NOT && subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_SCALAR_3VL_IS_NOT_NULL) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_SCALAR_DECIMAL_ALU -> {
				rMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_ROUND
						|| subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_DIV_SAFE) {
					rMask |= (1 << s2);
				}
				if (subop == ImpulseIsaTables.SUBOP_SCALAR_DECIMAL_ALU_MUL_DIV_ROUND) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_SET_OP -> fMask |= (1 << s1) | (1 << s2);
			case ImpulseIsaTables.OP_SET_COMPLEMENT, ImpulseIsaTables.OP_SET_CARDINALITY -> fMask |= (1 << s1);
			case ImpulseIsaTables.OP_SET_CONTAINS -> {
				fMask |= (1 << s1);
				rMask |= (1 << s2);
			}
			case ImpulseIsaTables.OP_SET_CONVERT -> {
				if (subop == ImpulseIsaTables.SUBOP_SET_CONVERT_F2V_IDS
						|| subop == ImpulseIsaTables.SUBOP_SET_CONVERT_F2B) {
					fMask |= (1 << s1);
				} else {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_WALK -> {
				fMask |= (1 << s1);
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_WALK_FILTERED -> {
				fMask |= (1 << s1);
				if ((subop & 7) <= 5) {
					rMask |= (1 << s2);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_DEGREE -> {
				if (subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_FWD_R
						|| subop == ImpulseIsaTables.SUBOP_DEGREE_NODE_REV_R) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_DEGREE_SUM_FWD_R
						|| subop == ImpulseIsaTables.SUBOP_DEGREE_SUM_REV_R) {
					fMask |= (1 << s1);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_SPMV -> {
				fMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_SPMV_FWD_FIRST_SRC) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				int spmvAttr = (int) ((w >>> 48) & 0xFFFFL);
				if (spmvAttr >= 0xFFE0 && spmvAttr <= 0xFFEF) {
					vMask |= (1 << (spmvAttr & 0xF));
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_GATHER_NODE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_VEC) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_SCALAR) {
					rMask |= (1 << s1);
				} else {
					fMask |= (1 << s1);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_GATHER_EDGE_ATTR -> {
				if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_VEC) {
					vMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_SCALAR) {
					rMask |= (1 << s1);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_GATHER_VEC -> {
				vMask |= (1 << s1) | (1 << s2);
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_NODE_FILTER -> {
				fMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NULL
						&& subop != ImpulseIsaTables.SUBOP_NODE_FILTER_IS_NOT_NULL) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
					if (subop == ImpulseIsaTables.SUBOP_NODE_FILTER_BETWEEN) {
						if (scalarRhs) {
							rMask |= (1 << s3);
						} else {
							vMask |= (1 << s3);
						}
					}
				}
			}
			case ImpulseIsaTables.OP_INDEX_SCAN -> {
				rMask |= (1 << s2);
				if (subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CC
						|| subop == ImpulseIsaTables.SUBOP_INDEX_SCAN_BETWEEN_CO) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_CMP -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_CMP_IN_SET) {
					fMask |= (1 << s2);
				} else if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_CMP_BETWEEN) {
					if (scalarRhs) {
						rMask |= (1 << s3);
					} else {
						vMask |= (1 << s3);
					}
				} else if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_3VL_OP -> {
				vMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_AND || subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_OR
						|| subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_XOR) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_STR_PRED, ImpulseIsaTables.OP_COALESCE -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_ARITH -> {
				vMask |= (1 << s1);
				if (subop <= 7) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_EXP_LOG -> {
				vMask |= (1 << s1);
				boolean isBinary = (subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_POW
						|| subop == ImpulseIsaTables.SUBOP_VEC_MATH_EXP_LOG_HYPOT);
				if (isBinary) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_TRIG_HYP -> {
				vMask |= (1 << s1);
				boolean isBinary = (subop == ImpulseIsaTables.SUBOP_VEC_MATH_TRIG_HYP_ATAN2);
				if (isBinary) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_MATH_ACT -> {
				vMask |= (1 << s1);
				boolean isBinary = (subop == ImpulseIsaTables.SUBOP_VEC_MATH_ACT_LEAKY_RELU);
				if (isBinary) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_INT_BITWISE -> {
				vMask |= (1 << s1);
				boolean isUnary = (subop == ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_NOT
						|| subop == ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_POPCOUNT
						|| subop == ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CLZ
						|| subop == ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_CTZ
						|| subop == ImpulseIsaTables.SUBOP_VEC_INT_BITWISE_BSWAP);
				if (!isUnary) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_TERNARY -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if (subop == 0 || subop == 2 || subop == 4 || subop == 6) {
					vMask |= (1 << s3);
				} else if (subop == 1 || subop == 3 || subop == 5 || subop == 7 || subop == 8 || subop == 9) {
					rMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_BLEND -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				} else {
					vMask |= (1 << s2);
				}
				if ((subop & 1) != 0) {
					rMask |= (1 << s3);
				} else {
					vMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VEC_INIT -> {
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VEC_POINT -> {
				if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET) {
					vMask |= (1 << s1);
					rMask |= (1 << s2);
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_SET) {
					rMask |= (1 << s1) | (1 << s2);
				} else {
					vMask |= (1 << s1);
				}
			}
			case ImpulseIsaTables.OP_VEC_REDUCE -> {
				vMask |= (1 << s1);
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_TOP_K -> {
				vMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_GRAPH_KERNEL -> {
				if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_BFS_LEVELS
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_BFS_PARENT
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_SSSP_DELTA) {
					fMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PAGERANK_PULL
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_CN
						|| subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_LINK_PRED_JACCARD) {
					rMask |= (1 << s1);
				} else if (subop == ImpulseIsaTables.SUBOP_GRAPH_KERNEL_PPR_ACL) {
					fMask |= (1 << s1);
					rMask |= (1 << s2);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VECTOR_ANN_SEARCH -> {
				vMask |= (1 << s1);
				rMask |= (1 << s2);
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_VECTOR_RERANK -> {
				vMask |= (1 << s1) | (1 << s2);
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_LANE_INIT_SEEDS -> vMask |= (1 << s1);
			case ImpulseIsaTables.OP_LANE_INIT_GROUPS -> vMask |= (1 << s1) | (1 << s2);
			case ImpulseIsaTables.OP_LANE_WALK -> {
				fMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_LANE_WALK_FWD_EDGE_MASKED
						|| subop == ImpulseIsaTables.SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR_MASKED) {
					vMask |= (1 << s2);
				}
				if (masked) {
					fMask |= (1 << s3);
				}
			}
			case ImpulseIsaTables.OP_LANE_BITWISE -> {
				fMask |= (1 << s1);
				if (subop == ImpulseIsaTables.SUBOP_LANE_BITWISE_AND_NOT_LANES) {
					fMask |= (1 << s2);
				} else if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_LANE_FILTER_QUORUM, ImpulseIsaTables.OP_LANE_REDUCE_AND -> {
				fMask |= (1 << s1);
				if (scalarRhs) {
					rMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_LANE_REDUCE_ATTR -> {
				fMask |= (1 << s1);
				if (subop != ImpulseIsaTables.SUBOP_LANE_REDUCE_ATTR_COUNT) {
					vMask |= (1 << s2);
				}
			}
			case ImpulseIsaTables.OP_VEC_DECIMAL_ALU -> {
				vMask |= (1 << s1);
				if (subop <= ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_DIV_SAFE
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					if (scalarRhs) {
						rMask |= (1 << s2);
					} else {
						vMask |= (1 << s2);
					}
				}
				if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_R
						|| subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_SAFE_R) {
					rMask |= (1 << s3);
				} else if (subop == ImpulseIsaTables.SUBOP_VEC_DECIMAL_ALU_MUL_DIV_V) {
					vMask |= (1 << s3);
				} else if (masked) {
					fMask |= (1 << s3);
				}
			}
			default -> {
				return false;
			}
		}

		outMasks[0] = rMask;
		outMasks[1] = fMask;
		outMasks[2] = vMask;
		return true;
	}

	private static boolean isCseBailoutOp(int op) {
		return switch (op) {
			case ImpulseIsaTables.OP_JMP, ImpulseIsaTables.OP_JCC, ImpulseIsaTables.OP_LOOP_DECR,
					ImpulseIsaTables.OP_CALL, ImpulseIsaTables.OP_RET, ImpulseIsaTables.OP_WALK_MORSEL,
					ImpulseIsaTables.OP_FILTER_MORSEL, ImpulseIsaTables.OP_MORSEL_COMMIT,
					ImpulseIsaTables.OP_MORSEL_END, ImpulseIsaTables.OP_SPILL, ImpulseIsaTables.OP_RELOAD,
					ImpulseIsaTables.OP_SWAP ->
				true;
			default -> false;
		};
	}

	private static boolean isDceControlFlowBailoutOp(int op) {
		return switch (op) {
			case ImpulseIsaTables.OP_JMP, ImpulseIsaTables.OP_JCC, ImpulseIsaTables.OP_LOOP_DECR,
					ImpulseIsaTables.OP_CALL, ImpulseIsaTables.OP_RET, ImpulseIsaTables.OP_SWAP ->
				true;
			default -> false;
		};
	}

	private static boolean canTrapOp(int op, int subop) {
		return switch (op) {
			case ImpulseIsaTables.OP_LOAD_PARAM, ImpulseIsaTables.OP_SCALAR_DECIMAL_ALU,
					ImpulseIsaTables.OP_VEC_DECIMAL_ALU ->
				true;
			case ImpulseIsaTables.OP_SCALAR_INT_ALU -> subop == ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_S
					|| subop == ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_DIV_U
					|| subop == ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_REM_S
					|| subop == ImpulseIsaTables.SUBOP_SCALAR_INT_ALU_REM_U;
			case ImpulseIsaTables.OP_VEC_REDUCE -> subop == ImpulseIsaTables.SUBOP_VEC_REDUCE_SUM_I64_CHK;
			default -> false;
		};
	}

	private static int pureDstBank(int op, int subop) {
		return switch (op) {
			case ImpulseIsaTables.OP_LOAD_CONST, ImpulseIsaTables.OP_SCALAR_INT_ALU, ImpulseIsaTables.OP_SCALAR_FP_ALU,
					ImpulseIsaTables.OP_SCALAR_3VL, ImpulseIsaTables.OP_SCALAR_DECIMAL_ALU,
					ImpulseIsaTables.OP_SET_CARDINALITY, ImpulseIsaTables.OP_SET_CONTAINS,
					ImpulseIsaTables.OP_VEC_REDUCE, ImpulseIsaTables.OP_HAS_TOPOLOGY ->
				0; // R
			case ImpulseIsaTables.OP_FSEED, ImpulseIsaTables.OP_INIT_DOMAIN_SPAN, ImpulseIsaTables.OP_SET_OP,
					ImpulseIsaTables.OP_SET_COMPLEMENT, ImpulseIsaTables.OP_WALK, ImpulseIsaTables.OP_WALK_FILTERED,
					ImpulseIsaTables.OP_NODE_FILTER, ImpulseIsaTables.OP_INDEX_SCAN,
					ImpulseIsaTables.OP_LANE_INIT_SEEDS, ImpulseIsaTables.OP_LANE_INIT_GROUPS,
					ImpulseIsaTables.OP_LANE_WALK, ImpulseIsaTables.OP_LANE_BITWISE,
					ImpulseIsaTables.OP_LANE_FILTER_QUORUM, ImpulseIsaTables.OP_LANE_REDUCE_AND ->
				1; // F
			case ImpulseIsaTables.OP_SPMV, ImpulseIsaTables.OP_LOAD_COLUMN, ImpulseIsaTables.OP_GATHER_VEC,
					ImpulseIsaTables.OP_VEC_CMP, ImpulseIsaTables.OP_VEC_STR_PRED, ImpulseIsaTables.OP_VEC_MATH_ARITH,
					ImpulseIsaTables.OP_VEC_MATH_EXP_LOG, ImpulseIsaTables.OP_VEC_MATH_TRIG_HYP,
					ImpulseIsaTables.OP_VEC_MATH_ACT, ImpulseIsaTables.OP_VEC_INT_BITWISE,
					ImpulseIsaTables.OP_VEC_TERNARY, ImpulseIsaTables.OP_VEC_BLEND, ImpulseIsaTables.OP_COALESCE,
					ImpulseIsaTables.OP_VEC_INIT, ImpulseIsaTables.OP_VEC_DECIMAL_ALU, ImpulseIsaTables.OP_TOP_K,
					ImpulseIsaTables.OP_VECTOR_ANN_SEARCH, ImpulseIsaTables.OP_VECTOR_RERANK,
					ImpulseIsaTables.OP_LANE_REDUCE_ATTR ->
				2; // V
			case ImpulseIsaTables.OP_GRAPH_KERNEL -> switch (subop) {
				case ImpulseIsaTables.SUBOP_GRAPH_KERNEL_TRI_COUNT_TOTAL,
						ImpulseIsaTables.SUBOP_GRAPH_KERNEL_MSF_BORUVKA ->
					0;
				case ImpulseIsaTables.SUBOP_GRAPH_KERNEL_KCORE_FRONTIER -> 1;
				default -> (subop >= 0 && subop <= 15) ? 2 : -1;
			};
			case ImpulseIsaTables.OP_VEC_3VL_OP -> (subop == ImpulseIsaTables.SUBOP_VEC_3VL_OP_ASSERT_FINITE) ? -1 : 2;
			case ImpulseIsaTables.OP_DEGREE -> switch (subop) {
				case ImpulseIsaTables.SUBOP_DEGREE_SUM_FWD_R, ImpulseIsaTables.SUBOP_DEGREE_SUM_REV_R,
						ImpulseIsaTables.SUBOP_DEGREE_NODE_FWD_R, ImpulseIsaTables.SUBOP_DEGREE_NODE_REV_R ->
					0;
				case ImpulseIsaTables.SUBOP_DEGREE_VEC_FWD_V, ImpulseIsaTables.SUBOP_DEGREE_VEC_REV_V -> 2;
				default -> -1;
			};
			case ImpulseIsaTables.OP_GATHER_NODE_ATTR ->
				(subop == ImpulseIsaTables.SUBOP_GATHER_NODE_ATTR_SCALAR) ? 0 : 2;
			case ImpulseIsaTables.OP_GATHER_EDGE_ATTR ->
				(subop == ImpulseIsaTables.SUBOP_GATHER_EDGE_ATTR_SCALAR) ? 0 : 2;
			case ImpulseIsaTables.OP_LOAD_CONST_POOL -> switch (subop) {
				case ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_VEC -> 2;
				case ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_FRONTIER -> 1;
				case ImpulseIsaTables.SUBOP_LOAD_CONST_POOL_STR -> 0;
				default -> -1;
			};
			case ImpulseIsaTables.OP_LOAD_PARAM -> (subop == 0) ? 0 : (subop == 1 ? 1 : 2);
			case ImpulseIsaTables.OP_MOV -> switch (subop) {
				case ImpulseIsaTables.SUBOP_MOV_R, ImpulseIsaTables.SUBOP_MOV_CLEAR_R -> 0;
				case ImpulseIsaTables.SUBOP_MOV_F, ImpulseIsaTables.SUBOP_MOV_CLEAR_F -> 1;
				case ImpulseIsaTables.SUBOP_MOV_V, ImpulseIsaTables.SUBOP_MOV_CLEAR_V -> 2;
				default -> -1;
			};
			case ImpulseIsaTables.OP_SET_CONVERT ->
				(subop == ImpulseIsaTables.SUBOP_SET_CONVERT_V2F_IDS || subop == ImpulseIsaTables.SUBOP_SET_CONVERT_B2F)
						? 1
						: 2;
			case ImpulseIsaTables.OP_VEC_POINT ->
				(subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_GET || subop == ImpulseIsaTables.SUBOP_VEC_POINT_VEC_LEN)
						? 0
						: 2;
			default -> -1;
		};
	}
}
