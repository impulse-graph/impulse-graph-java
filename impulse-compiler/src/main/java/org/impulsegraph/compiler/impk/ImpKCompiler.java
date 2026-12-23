package org.impulsegraph.compiler.impk;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ImpK (.impk) Array, Vector & 64-Lane SpMM DSL Compiler lowering GraphBLAS
 * matrix math, PageRank, Connected Components, Vector ANN/Rerank (0xCA..0xCB),
 * and 64-lane boolean SpMM (0xC0..0xC9) into ImpScheme v0.11 SSA IR and
 * ImpulseVM bytecode.
 */
public final class ImpKCompiler {

	public enum TokenType {
		IDENT, PARAM, NUMBER, DECIMAL, STRING, EQUALS, COLON, PLUS, MINUS, STAR, AT, SLASH, LPAREN, RPAREN, LBRACKET, RBRACKET, COMMA, SEMI, END
	}

	public record Token(TokenType type, String text, double value) {
		/**
		 * Parses exact 64-bit integer value from {@link #text()} without double
		 * precision loss for integer literals (including {@code > 2^53} and hex
		 * literals).
		 */
		public long longValue() {
			if (type != TokenType.NUMBER) {
				throw new IllegalArgumentException("Expected numeric token, got " + type + " ('" + text + "')");
			}
			String clean = text.replace("_", "");
			boolean neg = clean.startsWith("-");
			String body = neg ? clean.substring(1) : clean;
			if (body.startsWith("0x") || body.startsWith("0X")) {
				long u = Long.parseUnsignedLong(body.substring(2), 16);
				return neg ? -u : u;
			}
			if (clean.indexOf('.') < 0 && clean.indexOf('e') < 0 && clean.indexOf('E') < 0) {
				return Long.parseLong(clean);
			}
			return (long) value;
		}
	}

	private enum ValKind {
		SCALAR, VEC, FRONTIER, LANE_FRONTIER
	}

	private static String q(String s) {
		return "\"" + ExprLowerer.escapeString(s) + "\"";
	}

	private ImpKCompiler() {
	}

	public static List<Token> tokenize(String script) {
		Objects.requireNonNull(script, "script must not be null");
		List<Token> tokens = new ArrayList<>();
		int i = 0;
		int n = script.length();
		while (i < n) {
			char c = script.charAt(i);
			if (c == ';') {
				tokens.add(new Token(TokenType.SEMI, ";", 0.0));
				i++;
				continue;
			}
			if (Character.isWhitespace(c)) {
				i++;
				continue;
			}
			if (c == '#' || (c == '/' && i + 1 < n && script.charAt(i + 1) == '/')) {
				while (i < n && script.charAt(i) != '\n') {
					i++;
				}
				continue;
			}
			if (c == '"' || c == '\'') {
				char quote = c;
				int startQuote = i;
				i++;
				StringBuilder sb = new StringBuilder();
				boolean closed = false;
				while (i < n) {
					char ch = script.charAt(i);
					if (ch == '\\') {
						if (i + 1 >= n) {
							throw new IllegalArgumentException(
									"Unterminated escape sequence in string literal at position " + startQuote);
						}
						char esc = script.charAt(i + 1);
						switch (esc) {
							case 'n' -> sb.append('\n');
							case 'r' -> sb.append('\r');
							case 't' -> sb.append('\t');
							case '\\' -> sb.append('\\');
							case '"' -> sb.append('"');
							case '\'' -> sb.append('\'');
							default -> throw new IllegalArgumentException(
									"Unknown escape sequence '\\" + esc + "' in string literal at position " + i);
						}
						i += 2;
						continue;
					}
					if (ch == quote) {
						i++; // consume closing quote
						closed = true;
						break;
					}
					sb.append(ch);
					i++;
				}
				if (!closed) {
					throw new IllegalArgumentException("Unterminated string literal at position " + startQuote);
				}
				tokens.add(new Token(TokenType.STRING, sb.toString(), 0.0));
			} else if (c == '$') {
				int start = i++;
				while (i < n && (Character.isLetterOrDigit(script.charAt(i)) || script.charAt(i) == '_')) {
					i++;
				}
				if (i == start + 1) {
					throw new IllegalArgumentException("Empty parameter name '$' at position " + start);
				}
				tokens.add(new Token(TokenType.PARAM, script.substring(start, i), 0.0));
			} else if (Character.isLetter(c) || c == '_') {
				int start = i;
				while (i < n && (Character.isLetterOrDigit(script.charAt(i)) || script.charAt(i) == '_'
						|| script.charAt(i) == '.')) {
					i++;
				}
				tokens.add(new Token(TokenType.IDENT, script.substring(start, i), 0.0));
			} else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(script.charAt(i + 1)))
					|| (c == '-' && i + 1 < n && Character.isDigit(script.charAt(i + 1))
							&& isUnarySignContext(tokens))) {
				int start = i;
				if (c == '-') {
					i++;
				}
				// Hex integer literal (e.g. 0x10d): trailing 'd' is a hex digit, NOT decimal
				if (i + 1 < n && script.charAt(i) == '0'
						&& (script.charAt(i + 1) == 'x' || script.charAt(i + 1) == 'X')) {
					i += 2;
					int hexStart = i;
					while (i < n && (isHexDigit(script.charAt(i)) || script.charAt(i) == '_')) {
						i++;
					}
					String raw = script.substring(start, i);
					String hexDigits = script.substring(hexStart, i).replace("_", "");
					if (hexDigits.isEmpty()) {
						throw new IllegalArgumentException("Malformed hex literal '" + raw + "' at position " + start);
					}
					long val;
					try {
						val = Long.parseUnsignedLong(hexDigits, 16);
					} catch (NumberFormatException ex) {
						throw new IllegalArgumentException("Hex literal overflow '" + raw + "' at position " + start,
								ex);
					}
					if (c == '-') {
						val = -val;
					}
					tokens.add(new Token(TokenType.NUMBER, raw, (double) val));
					continue;
				}
				boolean hasDot = false;
				boolean hasExp = false;
				while (i < n && (Character.isDigit(script.charAt(i)) || script.charAt(i) == '.'
						|| script.charAt(i) == '_')) {
					if (script.charAt(i) == '.') {
						if (hasDot) {
							throw new IllegalArgumentException(
									"Malformed numeric literal with multiple decimal points at position " + start);
						}
						hasDot = true;
					}
					i++;
				}
				if (i < n && (script.charAt(i) == 'e' || script.charAt(i) == 'E')) {
					hasExp = true;
					i++;
					if (i < n && (script.charAt(i) == '+' || script.charAt(i) == '-')) {
						i++;
					}
					int expDigits = 0;
					while (i < n && (Character.isDigit(script.charAt(i)) || script.charAt(i) == '_')) {
						if (Character.isDigit(script.charAt(i))) {
							expDigits++;
						}
						i++;
					}
					if (expDigits == 0) {
						throw new IllegalArgumentException(
								"Malformed exponent in numeric literal at position " + start);
					}
				}
				String num = script.substring(start, i).replace("_", "");
				if (i < n && (script.charAt(i) == 'd' || script.charAt(i) == 'D') && (i + 1 >= n
						|| !(Character.isLetterOrDigit(script.charAt(i + 1)) || script.charAt(i + 1) == '_'))) {
					i++;
					if (hasExp) {
						throw new IllegalArgumentException(
								"Scientific notation is not supported on DECIMAL literal '" + num + "d'");
					}
					tokens.add(new Token(TokenType.DECIMAL, num, 0.0));
				} else if (!hasDot && !hasExp) {
					// Parse integer literal with Long.parseLong to validate and preserve exact
					// 64-bit precision (no Double.parseDouble rounding for integers > 2^53)
					try {
						long lval = Long.parseLong(num);
						tokens.add(new Token(TokenType.NUMBER, num, (double) lval));
					} catch (NumberFormatException ex) {
						throw new IllegalArgumentException(
								"64-bit integer literal overflow '" + num + "' at position " + start, ex);
					}
				} else {
					try {
						tokens.add(new Token(TokenType.NUMBER, num, Double.parseDouble(num)));
					} catch (NumberFormatException ex) {
						throw new IllegalArgumentException(
								"Malformed numeric literal '" + num + "' at position " + start, ex);
					}
				}
			} else if (c == '=') {
				tokens.add(new Token(TokenType.EQUALS, "=", 0.0));
				i++;
			} else if (c == ':') {
				tokens.add(new Token(TokenType.COLON, ":", 0.0));
				i++;
			} else if (c == '+') {
				tokens.add(new Token(TokenType.PLUS, "+", 0.0));
				i++;
			} else if (c == '-') {
				tokens.add(new Token(TokenType.MINUS, "-", 0.0));
				i++;
			} else if (c == '*') {
				tokens.add(new Token(TokenType.STAR, "*", 0.0));
				i++;
			} else if (c == '@') {
				tokens.add(new Token(TokenType.AT, "@", 0.0));
				i++;
			} else if (c == '/') {
				tokens.add(new Token(TokenType.SLASH, "/", 0.0));
				i++;
			} else if (c == '(') {
				tokens.add(new Token(TokenType.LPAREN, "(", 0.0));
				i++;
			} else if (c == ')') {
				tokens.add(new Token(TokenType.RPAREN, ")", 0.0));
				i++;
			} else if (c == '[') {
				tokens.add(new Token(TokenType.LBRACKET, "[", 0.0));
				i++;
			} else if (c == ']') {
				tokens.add(new Token(TokenType.RBRACKET, "]", 0.0));
				i++;
			} else if (c == ',') {
				tokens.add(new Token(TokenType.COMMA, ",", 0.0));
				i++;
			} else {
				throw new IllegalArgumentException("Unrecognized character '" + c + "' (U+"
						+ String.format("%04X", (int) c) + ") at position " + i);
			}
		}
		tokens.add(new Token(TokenType.END, "", 0.0));
		return tokens;
	}

	private static boolean isUnarySignContext(List<Token> tokens) {
		if (tokens.isEmpty()) {
			return true;
		}
		TokenType prev = tokens.get(tokens.size() - 1).type();
		return prev != TokenType.IDENT && prev != TokenType.PARAM && prev != TokenType.NUMBER
				&& prev != TokenType.DECIMAL && prev != TokenType.RPAREN && prev != TokenType.RBRACKET;
	}

	private static boolean isHexDigit(char c) {
		return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
	}

	public static List<ImpKStatement> parse(String script) {
		Objects.requireNonNull(script, "script must not be null");
		List<ImpKStatement> statements = new ArrayList<>();
		List<Token> tokens = tokenize(script);
		int[] pos = {0};

		while (pos[0] < tokens.size() && tokens.get(pos[0]).type() != TokenType.END) {
			if (match(tokens, pos, TokenType.SEMI)) {
				continue;
			}
			if (tokens.get(pos[0]).type() == TokenType.IDENT) {
				String target = tokens.get(pos[0]).text();
				pos[0]++;
				String typeAnnotation = "";
				boolean assigned = false;
				if (match(tokens, pos, TokenType.COLON)) {
					// Check for type annotation `x : DECIMAL(10, 2) = ...` vs legacy `z : v + w;`
					int saved = pos[0];
					String candidateType = tryConsumeTypeAnnotation(tokens, pos);
					if (candidateType != null && match(tokens, pos, TokenType.EQUALS)) {
						typeAnnotation = candidateType;
						assigned = true;
					} else {
						pos[0] = saved;
						if (isMalformedTypeAnnotation(tokens, saved)) {
							throw new IllegalArgumentException(
									"PARSE_ERROR: malformed type annotation for '" + target + "'");
						}
						assigned = true;
					}
				} else if (match(tokens, pos, TokenType.EQUALS)) {
					assigned = true;
				}
				if (!assigned) {
					throw new IllegalArgumentException(
							"ImpK parse error: expected '=' or ':' after identifier '" + target + "'");
				}
				parseAssignmentRhs(target, typeAnnotation, tokens, pos, statements);
			} else {
				Token bad = tokens.get(pos[0]);
				throw new IllegalArgumentException(
						"ImpK parse error: unexpected token '" + bad.text() + "' (" + bad.type() + ")");
			}
		}
		return statements;
	}

	private static boolean isMalformedTypeAnnotation(List<Token> tokens, int start) {
		if (start >= tokens.size()) {
			return false;
		}
		TokenType first = tokens.get(start).type();
		if (first == TokenType.EQUALS) {
			return true;
		}
		if (first != TokenType.IDENT) {
			return false;
		}
		int i = start + 1;
		if (i < tokens.size() && tokens.get(i).type() == TokenType.EQUALS) {
			return true;
		}
		if (i < tokens.size() && tokens.get(i).type() == TokenType.LPAREN) {
			int depth = 0;
			while (i < tokens.size()) {
				TokenType t = tokens.get(i).type();
				if (t == TokenType.SEMI || t == TokenType.END) {
					return false;
				}
				if (t == TokenType.LPAREN) {
					depth++;
				} else if (t == TokenType.RPAREN) {
					depth--;
					if (depth == 0) {
						return i + 1 < tokens.size() && tokens.get(i + 1).type() == TokenType.EQUALS;
					}
				} else if (t == TokenType.EQUALS) {
					return true;
				}
				i++;
			}
		}
		return false;
	}

	private static String tryConsumeTypeAnnotation(List<Token> tokens, int[] pos) {
		if (pos[0] >= tokens.size() || tokens.get(pos[0]).type() != TokenType.IDENT) {
			return null;
		}
		String typeName = tokens.get(pos[0]).text();
		String upper = typeName.toUpperCase();
		if (upper.equals("DECIMAL")) {
			pos[0]++;
			if (!match(tokens, pos, TokenType.LPAREN)) {
				return null;
			}
			if (pos[0] >= tokens.size() || tokens.get(pos[0]).type() != TokenType.NUMBER) {
				return null;
			}
			String pText = tokens.get(pos[0]++).text();
			if (!match(tokens, pos, TokenType.COMMA)) {
				return null;
			}
			if (pos[0] >= tokens.size() || tokens.get(pos[0]).type() != TokenType.NUMBER) {
				return null;
			}
			String sText = tokens.get(pos[0]++).text();
			if (!match(tokens, pos, TokenType.RPAREN)) {
				return null;
			}
			if (!pText.matches("\\d+") || !sText.matches("\\d+")) {
				return null;
			}
			int pVal;
			int sVal;
			try {
				pVal = Integer.parseInt(pText);
				sVal = Integer.parseInt(sText);
			} catch (NumberFormatException ex) {
				return null;
			}
			Decimal64.validatePrecisionScale(pVal, sVal);
			return "DECIMAL(" + pVal + ", " + sVal + ")";
		}
		if (upper.equals("FLOAT64") || upper.equals("F64") || upper.equals("INT64") || upper.equals("I64")
				|| upper.equals("UINT64") || upper.equals("U64") || upper.equals("BOOL") || upper.equals("BOOLEAN")
				|| upper.equals("STR") || upper.equals("STRING")) {
			pos[0]++;
			return upper;
		}
		return null;
	}

	private static void parseAssignmentRhs(String target, String typeAnnotation, List<Token> tokens, int[] pos,
			List<ImpKStatement> statements) {
		if (pos[0] >= tokens.size() || tokens.get(pos[0]).type() == TokenType.END
				|| tokens.get(pos[0]).type() == TokenType.SEMI) {
			throw new IllegalArgumentException(
					"ImpK parse error: missing right-hand side for assignment to '" + target + "'");
		}
		Token first = tokens.get(pos[0]);
		// Built-in graph / vector / lane function call fast path
		if (first.type() == TokenType.IDENT && pos[0] + 1 < tokens.size()
				&& tokens.get(pos[0] + 1).type() == TokenType.LPAREN && isBuiltinFn(first.text())
				&& !hasBinaryOpAfterMatchingParen(tokens, pos[0] + 1)) {
			String fn = first.text();
			pos[0] += 2; // consume fn and '('
			parseFunctionCall(target, fn, tokens, pos, statements);
			return;
		}
		// Decimal/v11 built-in function calls: load/attr, sum, min, max, cast, decimal,
		// safe_div, log/exp/sqrt/abs
		if (first.type() == TokenType.IDENT && pos[0] + 1 < tokens.size()
				&& tokens.get(pos[0] + 1).type() == TokenType.LPAREN && isDecimalFn(first.text())
				&& !hasBinaryOpAfterMatchingParen(tokens, pos[0] + 1)) {
			parseDecimalCall(target, typeAnnotation, tokens, pos, statements);
			return;
		}
		// Reject unknown top-level function call (never silently skip!)
		if (first.type() == TokenType.IDENT && pos[0] + 1 < tokens.size()
				&& tokens.get(pos[0] + 1).type() == TokenType.LPAREN && !isDecimalFn(first.text())
				&& !isBuiltinFn(first.text())) {
			throw new IllegalArgumentException("Unsupported ImpK function: '" + first.text() + "'");
		}
		// Matrix/graph multiply fast path: y = A @ x (strictly '@' token, never '*')
		if (first.type() == TokenType.IDENT && pos[0] + 2 < tokens.size()
				&& tokens.get(pos[0] + 1).type() == TokenType.AT
				&& (tokens.get(pos[0] + 2).type() == TokenType.IDENT
						|| tokens.get(pos[0] + 2).type() == TokenType.PARAM)
				&& isStatementBoundary(tokens, pos[0] + 3) && typeAnnotation.isEmpty()) {
			String lhs = first.text();
			String rhs = tokens.get(pos[0] + 2).text();
			pos[0] += 3;
			statements.add(new ImpKStatement(target, ImpKOpType.MATRIX_VECTOR_MUL, lhs, rhs, "", 0.0, 10, 0, 0, false,
					List.of(), List.of(), lhs + " @ " + rhs, ""));
			return;
		}
		// Simple binary vector add form: z = v + w (check no further binary op)
		if (first.type() == TokenType.IDENT && pos[0] + 2 < tokens.size()
				&& tokens.get(pos[0] + 1).type() == TokenType.PLUS && tokens.get(pos[0] + 2).type() == TokenType.IDENT
				&& isStatementBoundary(tokens, pos[0] + 3) && typeAnnotation.isEmpty()) {
			String lhs = first.text();
			String rhs = tokens.get(pos[0] + 2).text();
			pos[0] += 3;
			statements.add(new ImpKStatement(target, ImpKOpType.VECTOR_ADD, "", lhs, rhs, 0.0, 10, 0, 0, false,
					List.of(), List.of(), lhs + " + " + rhs, ""));
			return;
		}
		// General expression RHS (preserves bare scalar assignments like `n = 42;`,
		// 19.99d, -19.99d, arithmetic +, -, *, /, cast(...), decimal(...), etc.)
		String exprText = consumeStatementExprText(tokens, pos);
		if (exprText.isEmpty()) {
			throw new IllegalArgumentException("ImpK parse error: empty expression for assignment to '" + target + "'");
		}
		ImpKOpType opType = classifyExprOpType(exprText);
		statements.add(ImpKStatement.expr(target, opType, exprText, typeAnnotation));
	}

	private static boolean isBuiltinFn(String fn) {
		return switch (fn.toLowerCase()) {
			case "pagerank", "pagerank_step", "pagerank_pull", "afforest", "connected_components", "cc", "kcore",
					"k_core", "kcore_frontier", "k_core_frontier", "triangles", "triangle_count", "triangles_vec",
					"triangle_count_vec", "bfs_levels", "bfs", "bfs_parent", "sssp_delta", "sssp", "scc",
					"scc_fb_color", "topo_sort", "topological_sort", "lpa", "label_propagation", "msf_boruvka", "msf",
					"mst", "ppr_acl", "ppr", "link_pred_cn", "common_neighbors", "link_pred_jaccard", "jaccard",
					"degree", "degree_norm", "topk", "top_k", "ann_search", "vector_ann_search", "vector_ann",
					"rerank_dot", "vector_rerank_dot", "rerank", "vector_rerank", "lane_seeds", "lane_init_seeds",
					"lane_groups", "lane_init_groups", "lane_edge_mask", "lane_set_edge_mask", "lane_spmm",
					"lane_walk_csr", "lane_spmm_csc", "lane_walk_csc", "lane_prune", "lane_prune_mask", "lane_quorum",
					"lane_filter_quorum", "lane_reduce_and", "lane_reduce_attr", "lane_set_cover" ->
				true;
			default -> false;
		};
	}

	private static boolean isDecimalFn(String fn) {
		return switch (fn.toLowerCase()) {
			case "load", "attr", "sum", "min", "max", "cast", "cast_decimal", "to_decimal", "cast_f64", "to_f64",
					"cast_i64", "to_i64", "decimal", "dec", "safe_div", "log", "ln", "exp", "sqrt", "abs" ->
				true;
			default -> false;
		};
	}

	private static boolean hasBinaryOpAfterMatchingParen(List<Token> tokens, int openIdx) {
		int depth = 0;
		for (int i = openIdx; i < tokens.size(); i++) {
			TokenType t = tokens.get(i).type();
			if (t == TokenType.LPAREN) {
				depth++;
			} else if (t == TokenType.RPAREN) {
				depth--;
				if (depth == 0) {
					int nextIdx = i + 1;
					if (nextIdx >= tokens.size()) {
						return false;
					}
					TokenType nt = tokens.get(nextIdx).type();
					return nt == TokenType.PLUS || nt == TokenType.MINUS || nt == TokenType.STAR
							|| nt == TokenType.SLASH;
				}
			}
		}
		return false;
	}

	private static boolean isStatementBoundary(List<Token> tokens, int idx) {
		if (idx >= tokens.size()) {
			return true;
		}
		TokenType t = tokens.get(idx).type();
		if (t == TokenType.END || t == TokenType.SEMI) {
			return true;
		}
		// Next statement starts with `IDENT =` or `IDENT :`
		if (t == TokenType.IDENT && idx + 1 < tokens.size()) {
			TokenType nt = tokens.get(idx + 1).type();
			return nt == TokenType.EQUALS || nt == TokenType.COLON;
		}
		return false;
	}

	private static void parseDecimalCall(String target, String typeAnnotation, List<Token> tokens, int[] pos,
			List<ImpKStatement> out) {
		String fn = tokens.get(pos[0]).text();
		String fnLower = fn.toLowerCase();
		if (fnLower.equals("load") || fnLower.equals("attr")) {
			pos[0] += 2; // consume fn and '('
			String dom = requireIdentOrString(tokens, pos, fn + " domain");
			expect(tokens, pos, TokenType.COMMA);
			String attrName = requireIdentOrString(tokens, pos, fn + " attribute");
			expect(tokens, pos, TokenType.RPAREN);
			out.add(new ImpKStatement(target, ImpKOpType.LOAD_ATTR, dom, attrName, "", 0.0, 0, 0, 0, false, List.of(),
					List.of(), fn + "(" + q(dom) + ", " + q(attrName) + ")", typeAnnotation));
			return;
		}
		if (fnLower.equals("sum") || fnLower.equals("min") || fnLower.equals("max")) {
			pos[0] += 2;
			String inner = consumeBalancedParenContent(tokens, pos);
			if (inner.isEmpty()) {
				throw new IllegalArgumentException("ImpK parse error: empty argument to " + fn + "()");
			}
			ImpKOpType op = switch (fnLower) {
				case "sum" -> ImpKOpType.REDUCE_SUM;
				case "min" -> ImpKOpType.REDUCE_MIN;
				default -> ImpKOpType.REDUCE_MAX;
			};
			out.add(new ImpKStatement(target, op, "", inner, "", 0.0, 0, 0, 0, false, List.of(), List.of(), inner,
					typeAnnotation));
			return;
		}
		String exprText = consumeStatementExprText(tokens, pos);
		ImpKOpType op = switch (fnLower) {
			case "cast", "cast_decimal", "to_decimal", "cast_f64", "to_f64", "cast_i64", "to_i64" -> ImpKOpType.CAST;
			case "safe_div" -> ImpKOpType.VECTOR_SAFE_DIV;
			case "log", "ln", "exp", "sqrt", "abs" -> ImpKOpType.UNARY_MATH;
			default -> ImpKOpType.DECIMAL_EXPR;
		};
		out.add(ImpKStatement.expr(target, op, exprText, typeAnnotation));
	}

	private static String consumeBalancedParenContent(List<Token> tokens, int[] pos) {
		StringBuilder sb = new StringBuilder();
		int depth = 1;
		while (pos[0] < tokens.size() && tokens.get(pos[0]).type() != TokenType.END) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() == TokenType.EQUALS || tok.type() == TokenType.COLON) {
				throw new IllegalArgumentException("PARSE_ERROR: unexpected '" + tok.text() + "' in ImpK expression");
			}
			if (tok.type() == TokenType.IDENT && pos[0] + 1 < tokens.size()
					&& tokens.get(pos[0] + 1).type() == TokenType.LPAREN && !isDecimalFn(tok.text())) {
				throw new IllegalArgumentException("Unsupported ImpK function: '" + tok.text() + "'");
			}
			pos[0]++;
			if (tok.type() == TokenType.LPAREN) {
				depth++;
			} else if (tok.type() == TokenType.RPAREN) {
				depth--;
				if (depth == 0) {
					return sb.toString().trim();
				}
			}
			appendTokenToExpr(sb, tok);
		}
		throw new IllegalArgumentException("ImpK parse error: expected RPAREN");
	}

	private static String consumeStatementExprText(List<Token> tokens, int[] pos) {
		StringBuilder sb = new StringBuilder();
		int parenDepth = 0;
		while (pos[0] < tokens.size()) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() == TokenType.END || (parenDepth == 0 && tok.type() == TokenType.SEMI)) {
				break;
			}
			if (parenDepth == 0 && sb.length() > 0 && isStatementBoundary(tokens, pos[0])) {
				break;
			}
			if (tok.type() == TokenType.EQUALS || tok.type() == TokenType.COLON) {
				throw new IllegalArgumentException("PARSE_ERROR: unexpected '" + tok.text() + "' in ImpK expression");
			}
			if (tok.type() == TokenType.IDENT && pos[0] + 1 < tokens.size()
					&& tokens.get(pos[0] + 1).type() == TokenType.LPAREN && !isDecimalFn(tok.text())) {
				throw new IllegalArgumentException("Unsupported ImpK function: '" + tok.text() + "'");
			}
			if (tok.type() == TokenType.LPAREN) {
				parenDepth++;
			} else if (tok.type() == TokenType.RPAREN) {
				if (parenDepth == 0) {
					throw new IllegalArgumentException("ImpK parse error: unexpected ')'");
				}
				parenDepth--;
			}
			appendTokenToExpr(sb, tok);
			pos[0]++;
		}
		if (parenDepth != 0) {
			throw new IllegalArgumentException("ImpK parse error: unclosed '(' in expression");
		}
		return sb.toString().trim();
	}

	private static void appendTokenToExpr(StringBuilder sb, Token tok) {
		if (sb.length() > 0 && tok.type() != TokenType.LPAREN && tok.type() != TokenType.RPAREN
				&& tok.type() != TokenType.COMMA && sb.charAt(sb.length() - 1) != '(') {
			sb.append(' ');
		}
		switch (tok.type()) {
			case DECIMAL -> sb.append(tok.text()).append('d');
			case STRING -> sb.append(q(tok.text()));
			default -> sb.append(tok.text());
		}
	}

	private static ImpKOpType classifyExprOpType(String expr) {
		String lower = expr.toLowerCase();
		if (lower.startsWith("cast(")) {
			return ImpKOpType.CAST;
		}
		if (lower.startsWith("safe_div(")) {
			return ImpKOpType.VECTOR_SAFE_DIV;
		}
		if (expr.contains(" - ")) {
			return ImpKOpType.VECTOR_SUB;
		}
		if (expr.contains(" / ")) {
			return ImpKOpType.VECTOR_DIV;
		}
		if (expr.contains(" * ")) {
			return ImpKOpType.VECTOR_MUL;
		}
		if (expr.contains(" + ")) {
			return ImpKOpType.VECTOR_ADD;
		}
		return ImpKOpType.DECIMAL_EXPR;
	}

	private static void parseFunctionCall(String target, String fn, List<Token> tokens, int[] pos,
			List<ImpKStatement> out) {
		String fnLower = fn.toLowerCase();
		switch (fnLower) {
			case "pagerank", "pagerank_step" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String vec = requireIdentParamOrString(tokens, pos, fn + " vector");
				double damp = 0.85;
				if (match(tokens, pos, TokenType.COMMA)) {
					damp = consumeNumber(tokens, pos, 0.85);
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.PAGERANK_STEP, mat, vec, "", damp, 10));
			}
			case "afforest", "connected_components", "cc" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.CONNECTED_COMPONENTS, mat, "", "", 0.0, 10));
			}
			case "kcore", "k_core" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.KCORE, mat, "", "", 0.0, 0));
			}
			case "kcore_frontier", "k_core_frontier" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				int k = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					k = consumeExactInt(tokens, pos, fn + " k");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.KCORE_FRONTIER, mat, "", "", 0.0, 0, k, 0, false,
						List.of(), List.of()));
			}
			case "triangles", "triangle_count" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.TRIANGLES, mat, "", "", 0.0, 0));
			}
			case "triangles_vec", "triangle_count_vec" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.TRIANGLES_VEC, mat, "", "", 0.0, 0));
			}
			case "bfs_levels", "bfs", "bfs_parent" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String seedVar = "";
				List<Long> seedIds = List.of();
				if (peekType(tokens, pos) == TokenType.LBRACKET) {
					seedIds = consumeLongBracketList(tokens, pos);
				} else if (peekType(tokens, pos) == TokenType.NUMBER) {
					seedIds = List.of(consumeExactLong(tokens, pos, fn + " seed"));
				} else {
					seedVar = requireIdentParamOrString(tokens, pos, fn + " seed");
				}
				int maxDepth = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					maxDepth = consumeExactInt(tokens, pos, fn + " maxDepth");
				}
				expect(tokens, pos, TokenType.RPAREN);
				ImpKOpType op = fnLower.equals("bfs_parent") ? ImpKOpType.BFS_PARENT : ImpKOpType.BFS_LEVELS;
				out.add(new ImpKStatement(target, op, mat, seedVar, "", 0.0, 0, maxDepth, 0, false, seedIds,
						List.of()));
			}
			case "sssp_delta", "sssp" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String seedVar = "";
				List<Long> seedIds = List.of();
				if (peekType(tokens, pos) == TokenType.LBRACKET) {
					seedIds = consumeLongBracketList(tokens, pos);
				} else if (peekType(tokens, pos) == TokenType.NUMBER) {
					seedIds = List.of(consumeExactLong(tokens, pos, fn + " seed"));
				} else {
					seedVar = requireIdentParamOrString(tokens, pos, fn + " seed");
				}
				String weightAttr = "";
				if (match(tokens, pos, TokenType.COMMA)) {
					weightAttr = requireIdentOrString(tokens, pos, fn + " weightAttr");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.SSSP_DELTA, mat, seedVar, weightAttr, 0.0, 0, 0, 0, false,
						seedIds, List.of()));
			}
			case "pagerank_pull" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String dampVar = "";
				double damp = 0.85;
				if (peekType(tokens, pos) == TokenType.NUMBER) {
					damp = consumeNumber(tokens, pos, 0.85);
				} else {
					dampVar = requireIdentParamOrString(tokens, pos, fn + " damping");
				}
				int iters = 20;
				if (match(tokens, pos, TokenType.COMMA)) {
					iters = consumeExactInt(tokens, pos, fn + " iters");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.PAGERANK_PULL, mat, dampVar, "", damp, 0, iters, 0, false,
						List.of(), List.of()));
			}
			case "scc", "scc_fb_color" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.SCC, mat, "", "", 0.0, 0));
			}
			case "topo_sort", "topological_sort" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.TOPO_SORT, mat, "", "", 0.0, 0));
			}
			case "lpa", "label_propagation" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				int iters = 10;
				if (match(tokens, pos, TokenType.COMMA)) {
					iters = consumeExactInt(tokens, pos, fn + " iters");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LPA, mat, "", "", 0.0, 0, iters, 0, false, List.of(),
						List.of()));
			}
			case "msf_boruvka", "msf", "mst" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				String weightAttr = "";
				if (match(tokens, pos, TokenType.COMMA)) {
					weightAttr = requireIdentOrString(tokens, pos, fn + " weightAttr");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.MSF_BORUVKA, mat, "", weightAttr, 0.0, 0, 0, 0, false,
						List.of(), List.of()));
			}
			case "ppr_acl", "ppr" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String seedVar = "";
				List<Long> seedIds = List.of();
				if (peekType(tokens, pos) == TokenType.LBRACKET) {
					seedIds = consumeLongBracketList(tokens, pos);
				} else if (peekType(tokens, pos) == TokenType.NUMBER) {
					seedIds = List.of(consumeExactLong(tokens, pos, fn + " seed"));
				} else {
					seedVar = requireIdentParamOrString(tokens, pos, fn + " seed");
				}
				expect(tokens, pos, TokenType.COMMA);
				String alphaVar = "";
				double alpha = 0.15;
				if (peekType(tokens, pos) == TokenType.NUMBER) {
					alpha = consumeNumber(tokens, pos, 0.15);
				} else {
					alphaVar = requireIdentParamOrString(tokens, pos, fn + " alpha");
				}
				int epsExp = 4;
				if (match(tokens, pos, TokenType.COMMA)) {
					epsExp = consumeExactInt(tokens, pos, fn + " epsExp");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.PPR_ACL, mat, seedVar, alphaVar, alpha, 0, epsExp, 0,
						false, seedIds, List.of()));
			}
			case "link_pred_cn", "common_neighbors", "link_pred_jaccard", "jaccard" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				String srcVar = "";
				List<Long> srcId = List.of();
				if (peekType(tokens, pos) == TokenType.NUMBER) {
					srcId = List.of(consumeExactLong(tokens, pos, fn + " srcNode"));
				} else {
					srcVar = requireIdentParamOrString(tokens, pos, fn + " srcNode");
				}
				expect(tokens, pos, TokenType.RPAREN);
				ImpKOpType op = (fnLower.equals("link_pred_jaccard") || fnLower.equals("jaccard"))
						? ImpKOpType.LINK_PRED_JACCARD
						: ImpKOpType.LINK_PRED_CN;
				out.add(new ImpKStatement(target, op, mat, srcVar, "", 0.0, 0, 0, 0, false, srcId, List.of()));
			}
			case "degree", "degree_norm" -> {
				String mat = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.DEGREE_NORM, mat, "", "", 0.0, 10));
			}
			case "topk", "top_k" -> {
				String vec = requireIdentParamOrString(tokens, pos, fn + " vector");
				expect(tokens, pos, TokenType.COMMA);
				int k = consumeExactInt(tokens, pos, fn + " k");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.TOP_K, "", vec, "", 0.0, k));
			}
			case "ann_search", "vector_ann_search", "vector_ann" -> {
				// Support both:
				// 1) vector_ann("Dom", "attr", qvec_or_var, k)
				// 2) ann_search(qvec_or_var, k [, attrId [, fusedLane]])
				String domName = "";
				String attrName = "";
				List<Float> qVec = List.of();
				String qVar = "";
				int k;
				int attrId = 0;
				boolean fusedLane = false;

				if (isExplicitDomAttrSignature(tokens, pos)) {
					domName = requireIdentOrString(tokens, pos, fn + " domain");
					expect(tokens, pos, TokenType.COMMA);
					attrName = requireIdentOrString(tokens, pos, fn + " attribute");
					expect(tokens, pos, TokenType.COMMA);
					if (peekType(tokens, pos) == TokenType.LBRACKET) {
						qVec = consumeFloatBracketList(tokens, pos);
					} else {
						qVar = requireIdentParamOrString(tokens, pos, fn + " query vector");
					}
					expect(tokens, pos, TokenType.COMMA);
					k = consumeExactInt(tokens, pos, fn + " k");
					if (match(tokens, pos, TokenType.COMMA)) {
						fusedLane = consumeBoolOrInt(tokens, pos);
					}
				} else {
					if (peekType(tokens, pos) == TokenType.LBRACKET) {
						qVec = consumeFloatBracketList(tokens, pos);
					} else {
						qVar = requireIdentParamOrString(tokens, pos, fn + " query vector");
					}
					expect(tokens, pos, TokenType.COMMA);
					k = consumeExactInt(tokens, pos, fn + " k");
					if (match(tokens, pos, TokenType.COMMA)) {
						attrId = consumeExactInt(tokens, pos, fn + " attrId");
					}
					if (match(tokens, pos, TokenType.COMMA)) {
						fusedLane = consumeBoolOrInt(tokens, pos);
					}
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.VECTOR_ANN_SEARCH, domName, qVar, attrName, 0.0, k, attrId,
						0, fusedLane, List.of(), qVec));
			}
			case "rerank_dot", "vector_rerank_dot", "rerank", "vector_rerank" -> {
				String frontierVar = requireIdentParamOrString(tokens, pos, fn + " ids vector");
				expect(tokens, pos, TokenType.COMMA);
				List<Float> qVec = List.of();
				String qVar = "";
				if (peekType(tokens, pos) == TokenType.LBRACKET) {
					qVec = consumeFloatBracketList(tokens, pos);
				} else {
					qVar = requireIdentParamOrString(tokens, pos, fn + " query vector");
				}
				int attrId = 0;
				int metric = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					if (peekType(tokens, pos) == TokenType.IDENT || peekType(tokens, pos) == TokenType.STRING) {
						metric = parseMetricName(requireIdentOrString(tokens, pos, fn + " metric"));
					} else {
						attrId = consumeExactInt(tokens, pos, fn + " attrId");
					}
				}
				if (match(tokens, pos, TokenType.COMMA)) {
					if (peekType(tokens, pos) == TokenType.IDENT || peekType(tokens, pos) == TokenType.STRING) {
						metric = parseMetricName(requireIdentOrString(tokens, pos, fn + " metric"));
					} else {
						metric = consumeExactInt(tokens, pos, fn + " metric");
					}
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.VECTOR_RERANK_DOT, "", frontierVar, qVar, 0.0, 10, attrId,
						metric, false, List.of(), qVec));
			}
			case "lane_seeds", "lane_init_seeds" -> {
				String domName = "";
				if ((peekType(tokens, pos) == TokenType.STRING || peekType(tokens, pos) == TokenType.IDENT)
						&& pos[0] + 1 < tokens.size() && tokens.get(pos[0] + 1).type() == TokenType.COMMA) {
					domName = tokens.get(pos[0]++).text();
					pos[0]++; // consume comma
				}
				List<Long> seeds = (peekType(tokens, pos) == TokenType.LBRACKET)
						? consumeLongBracketList(tokens, pos)
						: consumeRemainingLongArgs(tokens, pos);
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_INIT_SEEDS, domName, "", "", 0.0, seeds.size(), 0, 0,
						false, seeds, List.of()));
			}
			case "lane_groups", "lane_init_groups" -> {
				List<Long> pairs = consumeLongBracketList(tokens, pos);
				int numGroups = 1;
				if (match(tokens, pos, TokenType.COMMA)) {
					numGroups = consumeExactInt(tokens, pos, fn + " numGroups");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_INIT_GROUPS, "", "", "", 0.0, 0, numGroups, 0, false,
						pairs, List.of()));
			}
			case "lane_edge_mask", "lane_set_edge_mask" -> {
				String rel = requireIdentOrString(tokens, pos, fn + " relation");
				expect(tokens, pos, TokenType.COMMA);
				List<Long> pairs = consumeLongBracketList(tokens, pos);
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_SET_EDGE_MASK, rel, "", "", 0.0, 0, 0, 0, false,
						pairs, List.of()));
			}
			case "lane_spmm", "lane_walk_csr" -> {
				String rel = requireIdentOrString(tokens, pos, fn + " relation");
				String fVar = "";
				boolean fixpoint = false;
				if (match(tokens, pos, TokenType.COMMA)) {
					if (peekType(tokens, pos) == TokenType.IDENT || peekType(tokens, pos) == TokenType.STRING) {
						fVar = requireIdentOrString(tokens, pos, fn + " frontier");
					} else {
						fixpoint = consumeBoolOrInt(tokens, pos);
					}
				}
				if (match(tokens, pos, TokenType.COMMA)) {
					fixpoint = consumeBoolOrInt(tokens, pos);
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_SPMM_CSR, rel, fVar, "", 0.0, 0, 0, 0, fixpoint,
						List.of(), List.of()));
			}
			case "lane_spmm_csc", "lane_walk_csc" -> {
				String rel = requireIdentOrString(tokens, pos, fn + " relation");
				String fVar = "";
				boolean fixpoint = false;
				if (match(tokens, pos, TokenType.COMMA)) {
					if (peekType(tokens, pos) == TokenType.IDENT || peekType(tokens, pos) == TokenType.STRING) {
						fVar = requireIdentOrString(tokens, pos, fn + " frontier");
					} else {
						fixpoint = consumeBoolOrInt(tokens, pos);
					}
				}
				if (match(tokens, pos, TokenType.COMMA)) {
					fixpoint = consumeBoolOrInt(tokens, pos);
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_SPMM_CSC, rel, fVar, "", 0.0, 0, 0, 0, fixpoint,
						List.of(), List.of()));
			}
			case "lane_prune", "lane_prune_mask" -> {
				String fVar = requireIdentOrString(tokens, pos, fn + " frontier");
				expect(tokens, pos, TokenType.COMMA);
				int mode = consumeExactInt(tokens, pos, fn + " mode");
				int arg0 = 0;
				int arg1 = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					arg0 = consumeExactInt(tokens, pos, fn + " arg0");
				}
				if (match(tokens, pos, TokenType.COMMA)) {
					arg1 = consumeExactInt(tokens, pos, fn + " arg1");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_PRUNE_MASK, "", fVar, "", 0.0, 0, mode, arg0,
						arg1 != 0, List.of((long) arg1), List.of()));
			}
			case "lane_quorum", "lane_filter_quorum" -> {
				String fVar = requireIdentOrString(tokens, pos, fn + " frontier");
				expect(tokens, pos, TokenType.COMMA);
				int k = consumeExactInt(tokens, pos, fn + " k");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_FILTER_QUORUM, "", fVar, "", 0.0, k, 0, 0, false,
						List.of(), List.of()));
			}
			case "lane_reduce_and" -> {
				String fVar = requireIdentOrString(tokens, pos, fn + " frontier");
				expect(tokens, pos, TokenType.RPAREN);
				out.add(ImpKStatement.basic(target, ImpKOpType.LANE_REDUCE_AND, "", fVar, "", 0.0, 0));
			}
			case "lane_reduce_attr" -> {
				String fVar = requireIdentOrString(tokens, pos, fn + " frontier");
				expect(tokens, pos, TokenType.COMMA);
				int attrId = consumeExactInt(tokens, pos, fn + " attrId");
				int redOp = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					redOp = consumeExactInt(tokens, pos, fn + " redOp");
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_REDUCE_ATTR, "", fVar, "", 0.0, 0, attrId, redOp,
						false, List.of(), List.of()));
			}
			case "lane_set_cover" -> {
				String fVar = requireIdentOrString(tokens, pos, fn + " frontier");
				int maxNodes = 0;
				int targetMask = 0;
				int mode = 0;
				if (match(tokens, pos, TokenType.COMMA)) {
					int arg1 = consumeExactInt(tokens, pos, fn + " arg1");
					if (match(tokens, pos, TokenType.COMMA)) {
						maxNodes = arg1;
						targetMask = consumeExactInt(tokens, pos, fn + " targetMask");
						if (match(tokens, pos, TokenType.COMMA)) {
							mode = consumeExactInt(tokens, pos, fn + " mode");
						}
					} else {
						targetMask = arg1;
					}
				}
				expect(tokens, pos, TokenType.RPAREN);
				out.add(new ImpKStatement(target, ImpKOpType.LANE_SET_COVER, "", fVar, "", 0.0, maxNodes, targetMask,
						mode, false, List.of(), List.of()));
			}
			default -> throw new IllegalArgumentException("Unsupported ImpK function: '" + fn + "'");
		}
	}

	/**
	 * Checks whether the argument list starts with {@code "Dom", "attr", ...}
	 * rather than {@code qvec, k, ...}.
	 */
	private static boolean isExplicitDomAttrSignature(List<Token> tokens, int[] pos) {
		int p = pos[0];
		if (p + 3 >= tokens.size()) {
			return false;
		}
		TokenType t0 = tokens.get(p).type();
		TokenType t1 = tokens.get(p + 1).type();
		TokenType t2 = tokens.get(p + 2).type();
		TokenType t3 = tokens.get(p + 3).type();
		return (t0 == TokenType.STRING || t0 == TokenType.IDENT) && t1 == TokenType.COMMA
				&& (t2 == TokenType.STRING || t2 == TokenType.IDENT) && t3 == TokenType.COMMA;
	}

	/**
	 * Lowers an ImpK script into canonical ImpScheme v0.11 S-expression IR.
	 */
	public static String lowerToImpScheme(String script, ImpulseGraphSnapshot snapshot) {
		return lowerToImpScheme(script, snapshot, Map.of());
	}

	/**
	 * Lowers an ImpK script with optional explicit parameter types into canonical
	 * ImpScheme v0.11 S-expression IR.
	 */
	public static String lowerToImpScheme(String script, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		Objects.requireNonNull(script, "script must not be null");
		Map<String, String> paramDecls = new LinkedHashMap<>();
		Set<String> vectorParams = new LinkedHashSet<>();
		if (explicitParamTypes != null) {
			for (Map.Entry<String, String> e : explicitParamTypes.entrySet()) {
				String rawKey = e.getKey();
				if (rawKey == null || rawKey.isEmpty()) {
					throw new IllegalArgumentException("PARSE_ERROR: invalid parameter name '" + rawKey + "'");
				}
				String pname = rawKey.startsWith("$") ? rawKey : "$" + rawKey;
				ExprLowerer.validateParamName(pname);
				String canonTy = ExprLowerer.normalizeParamType(e.getValue());
				paramDecls.put(pname, canonTy);
				if (canonTy.startsWith("(vec ")) {
					vectorParams.add(pname);
				}
			}
		}

		// Pre-extract v1 directives & orthogonal forms (param, collect, spmv,
		// vec_fill, repeat, fixpoint, implog, impscm) while preserving statement order.
		List<String> rawLines = splitV1Lines(script);
		String explicitCollectVar = null;
		String explicitCollectMode = null;
		Map<String, String> v1DirectBindings = new LinkedHashMap<>();
		Map<String, ValKind> v1DirectKinds = new LinkedHashMap<>();
		StringBuilder filteredScript = new StringBuilder();
		int v1Idx = 0;
		for (String rawLine : rawLines) {
			String trimmed = rawLine.trim();
			if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
				continue;
			}
			if (trimmed.startsWith("param ")) {
				String rest = trimmed.substring(6).trim();
				int colon = rest.indexOf(':');
				if (colon <= 0) {
					throw new IllegalArgumentException("PARSE_ERROR: param expects 'param $name : type'");
				}
				String pname = rest.substring(0, colon).trim();
				if (!pname.startsWith("$"))
					pname = "$" + pname;
				ExprLowerer.validateParamName(pname);
				String ty = normalizeV1ParamType(rest.substring(colon + 1).trim());
				paramDecls.put(pname, ty);
				if (ty.startsWith("(vec "))
					vectorParams.add(pname);
				continue;
			}
			if (trimmed.startsWith("collect ")) {
				String rest = trimmed.substring(8).trim();
				while (rest.endsWith(";"))
					rest = rest.substring(0, rest.length() - 1).trim();
				String[] toks = rest.split("\\s+");
				explicitCollectVar = ExprLowerer.validateIdentifier(toks[0], "collect target");
				if (toks.length >= 2 && toks[1].startsWith(":")) {
					explicitCollectMode = toks[1];
				}
				continue;
			}
			V1ParsedLine v1 = tryLowerV1Assignment(trimmed, snapshot, paramDecls);
			if (v1 != null) {
				String marker = "__v1_" + (++v1Idx) + "_" + v1.target;
				v1DirectBindings.put(marker, v1.scmRhs);
				v1DirectKinds.put(marker, v1.kind);
				// Emit a harmless placeholder assignment so ordering with standard statements
				// is preserved 100%
				filteredScript.append(v1.target).append(" = ").append(marker).append('\n');
				continue;
			}
			filteredScript.append(trimmed).append('\n');
		}

		List<ImpKStatement> stmts = parse(filteredScript.toString());
		if (stmts.isEmpty()) {
			throw new IllegalArgumentException("PARSE_ERROR: empty ImpK script");
		}

		List<String> letBindings = new ArrayList<>();
		Map<String, ValKind> varKinds = new LinkedHashMap<>();
		Map<String, String> varDomains = new LinkedHashMap<>();
		Set<String> vectorVars = new LinkedHashSet<>();
		String lastTarget = null;
		ValKind lastKind = ValKind.SCALAR;
		String lastLaneFrontierVar = null;

		java.util.function.BiFunction<String, String, String> safeMemberResolver = (v, m) -> "(attr "
				+ ExprLowerer.validateIdentifier(v, "variable") + " " + q(m) + ")";

		for (int stmtIdx = 0; stmtIdx < stmts.size(); stmtIdx++) {
			ImpKStatement s = stmts.get(stmtIdx);
			String target = ExprLowerer.validateIdentifier(s.targetVar(), "variable");
			String loweredRhs;
			ValKind kind;
			String outDom = null;

			String v1Marker = (s.exprText() != null) ? s.exprText().trim() : "";
			if (v1DirectBindings.containsKey(v1Marker)) {
				loweredRhs = v1DirectBindings.get(v1Marker);
				kind = v1DirectKinds.get(v1Marker);
				letBindings.add("[" + target + " " + loweredRhs + "]");
				varKinds.put(target, kind);
				if (kind == ValKind.VEC) {
					vectorVars.add(target);
				}
				lastTarget = target;
				lastKind = kind;
				continue;
			}

			switch (s.opType()) {
				case LOAD_ATTR -> {
					loweredRhs = "(load-node-attr " + q(s.matrixVar()) + " " + q(s.vectorVar1()) + ")";
					kind = ValKind.VEC;
					outDom = s.matrixVar();
				}
				case REDUCE_SUM, REDUCE_MIN, REDUCE_MAX -> {
					String reduceKw = switch (s.opType()) {
						case REDUCE_SUM -> ":sum";
						case REDUCE_MIN -> ":min";
						default -> ":max";
					};
					String inner = ExprLowerer.lowerExpr(s.exprText(), id -> id, safeMemberResolver);
					loweredRhs = "(reduce " + reduceKw + " " + inner + ")";
					kind = ValKind.SCALAR;
				}
				case MATRIX_VECTOR_MUL -> {
					boolean explicitMatMul = s.exprText().contains(" @ ");
					if (explicitMatMul) {
						if (varKinds.containsKey(s.matrixVar())) {
							throw new IllegalArgumentException(
									"TYPE_MISMATCH: '@' matrix multiply requires a relation name on LHS, got local variable '"
											+ s.matrixVar() + "'");
						}
						String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
						String srcDom = resolveRelSrcDom(rel, snapshot);
						String tgtDom = resolveRelTgtDom(rel, snapshot);
						String vecArg = resolveVectorArg(s.vectorVar1(), srcDom, varKinds, paramDecls, vectorParams);
						loweredRhs = "(spmv :fwd " + q(rel) + " (domain-all " + q(srcDom) + ") " + vecArg + ")";
						kind = ValKind.VEC;
						outDom = tgtDom;
					} else {
						// Resolve bound local variables BEFORE checking snapshot relation names
						String matchedRel = varKinds.containsKey(s.matrixVar())
								? null
								: findMatchingRelation(s.matrixVar(), snapshot);
						if (matchedRel != null) {
							String srcDom = resolveRelSrcDom(matchedRel, snapshot);
							String tgtDom = resolveRelTgtDom(matchedRel, snapshot);
							String vecArg = resolveVectorArg(s.vectorVar1(), srcDom, varKinds, paramDecls,
									vectorParams);
							loweredRhs = "(spmv :fwd " + q(matchedRel) + " (domain-all " + q(srcDom) + ") " + vecArg
									+ ")";
							kind = ValKind.VEC;
							outDom = tgtDom;
						} else {
							String expr = !s.exprText().isEmpty()
									? s.exprText()
									: (s.matrixVar() + " * " + s.vectorVar1());
							CelAstNode ast = ExprLowerer.parseExpr(expr);
							loweredRhs = ExprLowerer.toImpScheme(ast, id -> id, safeMemberResolver);
							kind = astReferencesAnyVector(ast, vectorVars, vectorParams) ? ValKind.VEC : ValKind.SCALAR;
						}
					}
				}
				case PAGERANK_STEP -> {
					double d = s.scalarParam();
					if (!Double.isFinite(d) || d < 0.0 || d > 1.0) {
						throw new IllegalArgumentException("PageRank damping factor must be in [0.0, 1.0], got: " + d);
					}
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String tgtDom = resolveRelTgtDom(rel, snapshot);
					if (!srcDom.equals(tgtDom)) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: pagerank requires endo relation, got " + srcDom + " -> " + tgtDom);
					}
					String vecArg = resolveVectorArg(s.vectorVar1(), srcDom, varKinds, paramDecls, vectorParams);
					String allVar = "__pr_all_" + stmtIdx;
					String degVar = "__pr_deg_" + stmtIdx;
					String normVar = "__pr_norm_" + stmtIdx;
					String spmvVar = "__pr_spmv_" + stmtIdx;
					String baseVar = "__pr_base_" + stmtIdx;
					letBindings.add("[" + allVar + " (domain-all " + q(srcDom) + ")]");
					letBindings.add("[" + degVar + " (cast (degree :fwd " + q(rel) + ") f64)]");
					letBindings.add("[" + normVar + " (/ (cast " + vecArg + " f64) " + degVar + ")]");
					letBindings.add("[" + spmvVar + " (spmv :fwd " + q(rel) + " " + allVar + " " + normVar + ")]");
					letBindings.add("[" + baseVar + " (safe-div " + formatDoubleLit(1.0 - d) + " (cast (cardinality "
							+ allVar + ") f64))]");
					loweredRhs = "(+ " + baseVar + " (* " + formatDoubleLit(d) + " " + spmvVar + "))";
					kind = ValKind.VEC;
					outDom = tgtDom;
				}
				case DEGREE_NORM -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(degree :fwd " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case CONNECTED_COMPONENTS -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(graph-kernel :cc " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case KCORE -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(graph-kernel :kcore " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case KCORE_FRONTIER -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					if (s.intParam1() < 0 || s.intParam1() > 65535) {
						throw new IllegalArgumentException(
								"kcore_frontier k must be in [0, 65535], got: " + s.intParam1());
					}
					loweredRhs = "(graph-kernel :kcore-frontier " + q(rel) + " " + s.intParam1() + ")";
					kind = ValKind.FRONTIER;
					outDom = srcDom;
				}
				case TRIANGLES -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					loweredRhs = "(graph-kernel :triangles " + q(rel) + ")";
					kind = ValKind.SCALAR;
				}
				case TRIANGLES_VEC -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(graph-kernel :triangles-vec " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case BFS_LEVELS, BFS_PARENT -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String seedExpr = resolveKernelSeedExpr(s.vectorVar1(), s.intList(), srcDom, varKinds, paramDecls);
					if (s.intParam1() < 0 || s.intParam1() > 65535) {
						throw new IllegalArgumentException(
								"bfs max_depth must be in [0, 65535], got: " + s.intParam1());
					}
					String gkKind = (s.opType() == ImpKOpType.BFS_PARENT) ? ":bfs-parent" : ":bfs-levels";
					loweredRhs = "(graph-kernel " + gkKind + " " + q(rel) + " " + seedExpr
							+ (s.intParam1() > 0 ? (" " + s.intParam1()) : "") + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case SSSP_DELTA -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String seedExpr = resolveKernelSeedExpr(s.vectorVar1(), s.intList(), srcDom, varKinds, paramDecls);
					loweredRhs = "(graph-kernel :sssp-delta " + q(rel) + " " + seedExpr
							+ (!s.vectorVar2().isEmpty() ? (" " + q(s.vectorVar2())) : "") + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case PAGERANK_PULL -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String dampExpr = resolveKernelScalarF64Expr(s.vectorVar1(), s.scalarParam(), paramDecls);
					if (s.intParam1() < 0 || s.intParam1() > 65535) {
						throw new IllegalArgumentException(
								"pagerank_pull iters must be in [0, 65535], got: " + s.intParam1());
					}
					loweredRhs = "(graph-kernel :pagerank-pull " + q(rel) + " " + dampExpr + " " + s.intParam1() + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case SCC -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(graph-kernel :scc " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case TOPO_SORT -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					loweredRhs = "(graph-kernel :topo-sort " + q(rel) + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case LPA -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					if (s.intParam1() < 0 || s.intParam1() > 65535) {
						throw new IllegalArgumentException("lpa iters must be in [0, 65535], got: " + s.intParam1());
					}
					loweredRhs = "(graph-kernel :lpa " + q(rel) + " " + s.intParam1() + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case MSF_BORUVKA -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					loweredRhs = "(graph-kernel :msf-boruvka " + q(rel)
							+ (!s.vectorVar2().isEmpty() ? (" " + q(s.vectorVar2())) : "") + ")";
					kind = ValKind.SCALAR;
				}
				case PPR_ACL -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String seedExpr = resolveKernelSeedExpr(s.vectorVar1(), s.intList(), srcDom, varKinds, paramDecls);
					String alphaExpr = resolveKernelScalarF64Expr(s.vectorVar2(), s.scalarParam(), paramDecls);
					if (s.intParam1() < 0 || s.intParam1() > 12) {
						throw new IllegalArgumentException("ppr_acl eps_exp must be in [0, 12], got: " + s.intParam1());
					}
					loweredRhs = "(graph-kernel :ppr-acl " + q(rel) + " " + seedExpr + " " + alphaExpr + " "
							+ s.intParam1() + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case LINK_PRED_CN, LINK_PRED_JACCARD -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					String srcDom = resolveRelSrcDom(rel, snapshot);
					String srcExpr = resolveKernelNodeIdExpr(s.vectorVar1(), s.intList(), paramDecls);
					String gkKind = (s.opType() == ImpKOpType.LINK_PRED_JACCARD)
							? ":link-pred-jaccard"
							: ":link-pred-cn";
					loweredRhs = "(graph-kernel " + gkKind + " " + q(rel) + " " + srcExpr + ")";
					kind = ValKind.VEC;
					outDom = srcDom;
				}
				case TOP_K -> {
					if (s.topK() <= 0) {
						throw new IllegalArgumentException("topk k must be > 0, got: " + s.topK());
					}
					String vecArg = resolveVectorArg(s.vectorVar1(), varDomains.get(s.vectorVar1()), varKinds,
							paramDecls, vectorParams);
					loweredRhs = "(top-k :desc " + s.topK() + " " + vecArg + ")";
					kind = ValKind.VEC;
					outDom = varDomains.get(s.vectorVar1());
				}
				case VECTOR_ANN_SEARCH -> {
					if (s.topK() <= 0) {
						throw new IllegalArgumentException("vector_ann k must be > 0, got: " + s.topK());
					}
					String dom = !s.matrixVar().isEmpty() ? s.matrixVar() : resolveSoleDomain(snapshot, "vector_ann");
					String attrName = !s.vectorVar2().isEmpty()
							? s.vectorVar2()
							: resolveDomainAttrByIndex(snapshot, dom, s.intParam1());
					String qVecExpr = !s.floatList().isEmpty()
							? formatConstVecF64(s.floatList())
							: resolveVectorArg(s.vectorVar1(), dom, varKinds, paramDecls, vectorParams);
					String ann = "(vector-ann " + q(dom) + " " + q(attrName) + " " + qVecExpr + " " + s.topK() + ")";
					if (s.boolParam()) {
						loweredRhs = "(v2f-ids " + ann + " " + q(dom) + ")";
						kind = ValKind.FRONTIER;
					} else {
						loweredRhs = ann;
						kind = ValKind.VEC;
					}
					outDom = dom;
				}
				case VECTOR_RERANK_DOT -> {
					String idsRef = validateVarOrParam(s.vectorVar1(), "ids vector");
					String dom = varDomains.get(idsRef);
					if (dom == null || dom.isEmpty()) {
						dom = resolveSoleDomain(snapshot, "vector_rerank");
					}
					String attrName = resolveDomainAttrByIndex(snapshot, dom, s.intParam1());
					String qVecExpr = !s.floatList().isEmpty()
							? formatConstVecF64(s.floatList())
							: resolveVectorArg(s.vectorVar2(), dom, varKinds, paramDecls, vectorParams);
					String metricKw = switch (s.intParam2()) {
						case 0 -> ":dot";
						case 1 -> ":l2";
						case 2 -> ":cosine";
						case 4 -> ":neg-l2";
						default -> throw new UnsupportedOperationException(
								"Unsupported vector_rerank metric code " + s.intParam2() + " in ImpScm v0.11");
					};
					loweredRhs = "(vector-rerank " + q(dom) + " " + q(attrName) + " " + idsRef + " " + qVecExpr
							+ " :metric " + metricKw + ")";
					kind = ValKind.VEC;
					outDom = dom;
				}
				case LANE_INIT_SEEDS -> {
					String dom = !s.matrixVar().isEmpty()
							? s.matrixVar()
							: inferLaneSeedsDomain(target, stmts, stmtIdx, snapshot);
					if (s.intList().isEmpty()) {
						throw new IllegalArgumentException("lane_seeds requires at least one seed ID");
					}
					StringBuilder sb = new StringBuilder("(lane-init-seeds ").append(q(dom));
					for (long id : s.intList()) {
						sb.append(' ').append(id);
					}
					sb.append(')');
					loweredRhs = sb.toString();
					kind = ValKind.LANE_FRONTIER;
					outDom = dom;
				}
				case LANE_SPMM_CSR, LANE_SPMM_CSC -> {
					String rel = resolveRequiredRelation(s.matrixVar(), snapshot);
					boolean rev = (s.opType() == ImpKOpType.LANE_SPMM_CSC);
					String inF = !s.vectorVar1().isEmpty()
							? ExprLowerer.validateIdentifier(s.vectorVar1(), "frontier")
							: lastLaneFrontierVar;
					if (inF == null || inF.isEmpty()) {
						throw new IllegalArgumentException("lane_spmm requires an input lane frontier");
					}
					if (varKinds.containsKey(inF) && varKinds.get(inF) != ValKind.LANE_FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane_spmm expects lane frontier, got " + varKinds.get(inF));
					}
					loweredRhs = "(lane-walk " + (rev ? ":rev" : ":fwd") + " " + q(rel) + " " + inF
							+ (s.boolParam() ? " :transitive+" : "") + ")";
					kind = ValKind.LANE_FRONTIER;
					outDom = rev ? resolveRelSrcDom(rel, snapshot) : resolveRelTgtDom(rel, snapshot);
				}
				case LANE_FILTER_QUORUM -> {
					if (s.topK() < 1) {
						throw new IllegalArgumentException("lane_quorum threshold must be >= 1, got: " + s.topK());
					}
					String inF = !s.vectorVar1().isEmpty()
							? ExprLowerer.validateIdentifier(s.vectorVar1(), "frontier")
							: lastLaneFrontierVar;
					if (inF == null || inF.isEmpty()) {
						throw new IllegalArgumentException("lane_quorum requires an input lane frontier");
					}
					if (varKinds.containsKey(inF) && varKinds.get(inF) != ValKind.LANE_FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane_quorum expects lane frontier, got " + varKinds.get(inF));
					}
					loweredRhs = "(lane-filter-quorum " + inF + " " + s.topK() + ")";
					kind = ValKind.FRONTIER;
					outDom = varDomains.get(inF);
				}
				case LANE_REDUCE_AND -> {
					String inF = !s.vectorVar1().isEmpty()
							? ExprLowerer.validateIdentifier(s.vectorVar1(), "frontier")
							: lastLaneFrontierVar;
					if (inF == null || inF.isEmpty()) {
						throw new IllegalArgumentException("lane_reduce_and requires an input lane frontier");
					}
					if (varKinds.containsKey(inF) && varKinds.get(inF) != ValKind.LANE_FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane_reduce_and expects lane frontier, got " + varKinds.get(inF));
					}
					loweredRhs = "(lane-reduce-and " + inF + ")";
					kind = ValKind.FRONTIER;
					outDom = varDomains.get(inF);
				}
				case LANE_REDUCE_ATTR -> {
					String inF = !s.vectorVar1().isEmpty()
							? ExprLowerer.validateIdentifier(s.vectorVar1(), "frontier")
							: lastLaneFrontierVar;
					if (inF == null || inF.isEmpty()) {
						throw new IllegalArgumentException("lane_reduce_attr requires an input lane frontier");
					}
					if (varKinds.containsKey(inF) && varKinds.get(inF) != ValKind.LANE_FRONTIER) {
						throw new IllegalArgumentException(
								"TYPE_MISMATCH: lane_reduce_attr expects lane frontier, got " + varKinds.get(inF));
					}
					String dom = varDomains.get(inF);
					if (dom == null || dom.isEmpty()) {
						dom = resolveSoleDomain(snapshot, "lane_reduce_attr");
					}
					String attrName = resolveDomainAttrByIndex(snapshot, dom, s.intParam1());
					String redKw = switch (s.intParam2()) {
						case 0 -> ":sum";
						case 1 -> ":min";
						case 2 -> ":max";
						case 3 -> ":count";
						default -> throw new UnsupportedOperationException(
								"Unsupported lane_reduce_attr reduction op: " + s.intParam2());
					};
					loweredRhs = "(lane-reduce-attr " + inF + " (load-node-attr " + q(dom) + " " + q(attrName) + ") "
							+ redKw + ")";
					kind = ValKind.VEC;
					outDom = dom;
				}
				case VECTOR_ADD, VECTOR_SUB, VECTOR_MUL, VECTOR_DIV, VECTOR_SAFE_DIV, DECIMAL_EXPR, CAST,
						UNARY_MATH -> {
					String expr = !s.exprText().isEmpty() ? s.exprText() : (s.vectorVar1() + " + " + s.vectorVar2());
					CelAstNode exprAst = ExprLowerer.parseExpr(expr);
					loweredRhs = ExprLowerer.toImpScheme(exprAst, id -> id, safeMemberResolver);
					kind = astReferencesAnyVector(exprAst, vectorVars, vectorParams) ? ValKind.VEC : ValKind.SCALAR;
				}
				case LANE_INIT_GROUPS, LANE_SET_EDGE_MASK, LANE_PRUNE_MASK, LANE_SET_COVER ->
					throw new UnsupportedOperationException(
							"ImpK op " + s.opType() + " is not yet supported in ImpScm v0.11 lowering");
				default -> throw new UnsupportedOperationException(
						"ImpK op " + s.opType() + " is not supported in ImpScm v0.11 lowering");
			}

			// Apply explicit type annotation (e.g. `x : DECIMAL(18, 2) = ...`) via cast
			// unless the expression already has the exact target type
			if (!s.typeAnnotation().isEmpty()) {
				String canonType = ExprLowerer.normalizeParamType(s.typeAnnotation());
				boolean alreadyExactType = false;
				if (s.opType() == ImpKOpType.LOAD_ATTR && snapshot instanceof GraphSnapshot gs) {
					var ld = gs.getDomain(s.matrixVar());
					if (ld != null) {
						int idx = ld.getAttributeIndex(s.vectorVar1());
						if (idx >= 0) {
							var la = ld.getAttribute(idx);
							if ((la.typeCode() == 0x15 || la.typeCode() == (byte) 0x95)
									&& canonType.equals("(decimal " + la.precision() + " " + la.scale() + ")")) {
								alreadyExactType = true;
							}
						}
					}
				} else if (loweredRhs.startsWith("(cast ") && loweredRhs.endsWith(" " + canonType + ")")) {
					alreadyExactType = true;
				}
				if (!alreadyExactType) {
					loweredRhs = "(cast " + loweredRhs + " " + canonType + ")";
				}
			}

			letBindings.add("[" + target + " " + loweredRhs + "]");
			varKinds.put(target, kind);
			if (outDom != null) {
				varDomains.put(target, outDom);
			}
			if (kind == ValKind.VEC) {
				vectorVars.add(target);
			} else if (kind == ValKind.LANE_FRONTIER) {
				lastLaneFrontierVar = target;
			}
			lastTarget = target;
			lastKind = kind;
		}

		StringBuilder scm = new StringBuilder("(query\n");
		for (Map.Entry<String, String> p : paramDecls.entrySet()) {
			scm.append("  (param ").append(p.getKey()).append(' ').append(p.getValue()).append(")\n");
		}
		scm.append("  (let (");
		for (int i = 0; i < letBindings.size(); i++) {
			if (i > 0) {
				scm.append("\n        ");
			}
			scm.append(letBindings.get(i));
		}
		if (explicitCollectVar != null) {
			if (!varKinds.containsKey(explicitCollectVar)) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: collect target '" + explicitCollectVar + "' is not defined");
			}
			lastTarget = explicitCollectVar;
			lastKind = varKinds.get(explicitCollectVar);
		}
		if (lastKind == ValKind.LANE_FRONTIER) {
			// Return final LANE_FRONTIER directly without invalid 1-bit (collect ...);
			// ImpScmCompiler records finalFReg for DefaultQueryResult.
			scm.append(")\n    ").append(lastTarget).append("))");
		} else {
			String collectMode = (explicitCollectMode != null) ? explicitCollectMode : switch (lastKind) {
				case FRONTIER -> ":frontier-bitset";
				case VEC -> ":vec";
				case SCALAR -> ":scalar";
				case LANE_FRONTIER -> throw new AssertionError();
			};
			scm.append(")\n    (collect ").append(collectMode).append(' ').append(q(lastTarget)).append(' ')
					.append(lastTarget).append(")))");
		}
		return scm.toString();
	}

	private record V1ParsedLine(String target, String scmRhs, ValKind kind) {
	}

	private static List<String> splitV1Lines(String script) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		int paren = 0;
		boolean inStr = false;
		for (String line : script.split("\\r?\\n")) {
			if (cur.length() > 0)
				cur.append('\n');
			cur.append(line);
			for (int i = 0; i < line.length(); i++) {
				char c = line.charAt(i);
				if (c == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
					inStr = !inStr;
				} else if (!inStr) {
					if (c == '(')
						paren++;
					else if (c == ')' && paren > 0)
						paren--;
				}
			}
			if (!inStr && paren == 0) {
				out.add(cur.toString());
				cur.setLength(0);
			}
		}
		if (cur.length() > 0)
			out.add(cur.toString());
		return out;
	}

	private static String normalizeV1ParamType(String raw) {
		String t = raw.trim();
		if (t.startsWith("("))
			return t;
		if (t.startsWith("id(") && t.endsWith(")")) {
			String inner = t.substring(3, t.length() - 1).trim();
			return "(id " + (inner.startsWith("\"") ? inner : q(inner)) + ")";
		}
		if (t.startsWith("frontier(") && t.endsWith(")")) {
			String inner = t.substring(9, t.length() - 1).trim();
			return "(frontier " + (inner.startsWith("\"") ? inner : q(inner)) + ")";
		}
		if (t.startsWith("vec(") && t.endsWith(")")) {
			String inner = t.substring(4, t.length() - 1).trim();
			String[] parts = inner.split(",");
			if (parts.length == 2) {
				String a = parts[0].trim(), b = parts[1].trim();
				return "(vec " + a + " " + (b.startsWith("\"") ? b : q(b)) + ")";
			}
			return "(vec " + inner + ")";
		}
		return ExprLowerer.normalizeParamType(t);
	}

	private static List<String> splitV1Args(String s) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		int depth = 0;
		boolean inStr = false;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\'))
				inStr = !inStr;
			if (!inStr) {
				if (c == '(' || c == '[')
					depth++;
				else if ((c == ')' || c == ']') && depth > 0)
					depth--;
				else if ((c == ',' || c == ';') && depth == 0) {
					out.add(cur.toString().trim());
					cur.setLength(0);
					continue;
				}
			}
			cur.append(c);
		}
		if (cur.length() > 0)
			out.add(cur.toString().trim());
		return out;
	}

	private static String unquoteStr(String s) {
		String t = s.trim();
		if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
			StringBuilder out = new StringBuilder(t.length() - 2);
			for (int i = 1; i + 1 < t.length(); i++) {
				char c = t.charAt(i);
				if (c == '\\' && i + 2 < t.length()) {
					char esc = t.charAt(++i);
					switch (esc) {
						case 'n' -> out.append('\n');
						case 'r' -> out.append('\r');
						case 't' -> out.append('\t');
						default -> out.append(esc);
					}
				} else {
					out.append(c);
				}
			}
			return out.toString();
		}
		return t;
	}

	private static V1ParsedLine tryLowerV1Assignment(String line, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramDecls) {
		int eq = line.indexOf('=');
		if (eq <= 0 || (eq + 1 < line.length() && line.charAt(eq + 1) == '='))
			return null;
		String lhs = line.substring(0, eq).trim();
		if (lhs.contains(":") || lhs.contains(" ") || lhs.contains("("))
			return null;
		String rhs = line.substring(eq + 1).trim();
		while (rhs.endsWith(";"))
			rhs = rhs.substring(0, rhs.length() - 1).trim();
		int lp = rhs.indexOf('(');
		if (lp <= 0 || !rhs.endsWith(")"))
			return null;
		String fn = rhs.substring(0, lp).trim().toLowerCase(Locale.ROOT);
		String inner = rhs.substring(lp + 1, rhs.length() - 1).trim();

		if ("implog".equals(fn)) {
			String src = unquoteStr(inner);
			return new V1ParsedLine(lhs, "(implog " + q(src) + ")", ValKind.FRONTIER);
		}
		if ("impscm".equals(fn)) {
			String expr = unquoteStr(inner);
			ValKind k = expr.startsWith("(seed ") || expr.startsWith("(domain-all ") || expr.startsWith("(walk ")
					|| expr.startsWith("(set-") || expr.startsWith("(node-filter ") ? ValKind.FRONTIER : ValKind.VEC;
			return new V1ParsedLine(lhs, expr, k);
		}
		if ("vec_fill".equals(fn)) {
			List<String> args = splitV1Args(inner);
			if (args.size() != 3)
				throw new IllegalArgumentException("PARSE_ERROR: vec_fill(\"Dom\", type, val)");
			String dom = unquoteStr(args.get(0));
			return new V1ParsedLine(lhs, "(vec-fill " + q(dom) + " " + args.get(1) + " " + args.get(2) + ")",
					ValKind.VEC);
		}
		if ("spmv".equals(fn)) {
			List<String> args = splitV1Args(inner);
			if (args.size() < 2)
				throw new IllegalArgumentException("PARSE_ERROR: spmv(REL, vec, ...)");
			String rel = resolveRequiredRelation(unquoteStr(args.get(0)), snapshot);
			String vecArg = args.get(1).trim();
			String dir = ":fwd";
			String semiring = ":plus-times";
			String edgeAttr = null;
			String maskArg = null;
			String accumArg = null;
			boolean isDag = false;
			for (int i = 2; i < args.size(); i++) {
				String a = args.get(i);
				int aeq = a.indexOf('=');
				if (aeq > 0) {
					String k = a.substring(0, aeq).trim().toLowerCase(Locale.ROOT);
					String v = unquoteStr(a.substring(aeq + 1).trim());
					switch (k) {
						case "dir" -> dir = v.startsWith(":") ? v : ":" + v;
						case "semiring" -> semiring = ":" + v.replace('_', '-').replaceFirst("^:", "");
						case "edge_attr", "weight" -> edgeAttr = v;
						case "mask" -> maskArg = v;
						case "accum" -> accumArg = v;
						case "dag" -> isDag = "true".equalsIgnoreCase(v);
						default -> throw new IllegalArgumentException("PARSE_ERROR: unknown spmv option '" + k + "'");
					}
				}
			}
			String dom = ":rev".equals(dir) ? resolveRelTgtDom(rel, snapshot) : resolveRelSrcDom(rel, snapshot);
			StringBuilder sb = new StringBuilder("(spmv ").append(dir).append(' ').append(semiring).append(' ')
					.append(q(rel)).append(" (domain-all ").append(q(dom)).append(") ").append(vecArg);
			if (edgeAttr != null)
				sb.append(" :edge-attr ").append(q(edgeAttr));
			if (maskArg != null)
				sb.append(" :mask ").append(maskArg);
			if (accumArg != null)
				sb.append(" :accum ").append(accumArg);
			if (isDag)
				sb.append(" :dag");
			sb.append(')');
			return new V1ParsedLine(lhs, sb.toString(), ValKind.VEC);
		}
		if ("repeat".equals(fn)) {
			List<String> args = splitV1Args(inner);
			if (args.size() != 4)
				throw new IllegalArgumentException("PARSE_ERROR: repeat(count, var, init, body)");
			String countExpr = args.get(0);
			String vname = ExprLowerer.validateIdentifier(args.get(1), "loop var");
			String initExpr = lowerInlineV1Expr(args.get(2), snapshot, paramDecls);
			String bodyExpr = lowerInlineV1Expr(args.get(3), snapshot, paramDecls);
			return new V1ParsedLine(lhs, "(repeat " + countExpr + " (" + vname + " " + initExpr + ") " + bodyExpr + ")",
					ValKind.VEC);
		}
		if ("fixpoint".equals(fn)) {
			List<String> args = splitV1Args(inner);
			if (args.size() < 3)
				throw new IllegalArgumentException("PARSE_ERROR: fixpoint(var, init, body [, max_iters=N] [, eps=E])");
			String vname = ExprLowerer.validateIdentifier(args.get(0), "loop var");
			String initExpr = lowerInlineV1Expr(args.get(1), snapshot, paramDecls);
			String bodyExpr = lowerInlineV1Expr(args.get(2), snapshot, paramDecls);
			String maxIters = "100";
			String eps = null;
			for (int i = 3; i < args.size(); i++) {
				String a = args.get(i);
				int aeq = a.indexOf('=');
				if (aeq > 0) {
					String k = a.substring(0, aeq).trim().toLowerCase(Locale.ROOT);
					String v = a.substring(aeq + 1).trim();
					if ("max_iters".equals(k))
						maxIters = v;
					else if ("eps".equals(k))
						eps = v;
				}
			}
			StringBuilder sb = new StringBuilder("(fixpoint (").append(vname).append(' ').append(initExpr)
					.append(") :max-iters ").append(maxIters);
			if (eps != null)
				sb.append(" :eps ").append(eps);
			sb.append(' ').append(bodyExpr).append(')');
			return new V1ParsedLine(lhs, sb.toString(), ValKind.VEC);
		}
		return null;
	}

	private static String lowerInlineV1Expr(String expr, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramDecls) {
		String t = expr.trim();
		if (t.startsWith("(") && t.endsWith(")"))
			return t;
		V1ParsedLine nested = tryLowerV1Assignment("__tmp = " + t, snapshot, paramDecls);
		if (nested != null)
			return nested.scmRhs;
		return ExprLowerer.lowerExpr(t, id -> id, (v, m) -> "(attr " + v + " " + q(m) + ")");
	}

	private static String validateVarOrParam(String name, String kind) {
		if (name != null && name.startsWith("$")) {
			return ExprLowerer.validateParamName(name);
		}
		return ExprLowerer.validateIdentifier(name, kind);
	}

	private static String formatDoubleLit(double v) {
		String s = Double.toString(v);
		if (!s.contains(".") && !s.contains("e") && !s.contains("E")) {
			s += ".0";
		}
		return s;
	}

	private static String resolveKernelSeedExpr(String seedVar, List<Long> seedIds, String dom,
			Map<String, ValKind> varKinds, Map<String, String> paramDecls) {
		if (!seedIds.isEmpty()) {
			StringBuilder sb = new StringBuilder("(seed ").append(q(dom));
			for (long id : seedIds) {
				sb.append(' ').append(id);
			}
			sb.append(')');
			return sb.toString();
		}
		if (seedVar != null && seedVar.startsWith("$")) {
			ExprLowerer.validateParamName(seedVar);
			if (!paramDecls.containsKey(seedVar)) {
				paramDecls.put(seedVar, "(frontier " + q(dom) + ")");
			}
			return seedVar;
		}
		String id = ExprLowerer.validateIdentifier(seedVar, "seed frontier");
		if (varKinds.containsKey(id) && varKinds.get(id) != ValKind.FRONTIER) {
			throw new IllegalArgumentException(
					"TYPE_MISMATCH: graph kernel seed expects frontier, got " + varKinds.get(id));
		}
		return id;
	}

	private static String resolveKernelScalarF64Expr(String varOrParam, double litVal, Map<String, String> paramDecls) {
		if (varOrParam == null || varOrParam.isEmpty()) {
			if (!Double.isFinite(litVal)) {
				throw new IllegalArgumentException("Graph kernel scalar parameter must be finite, got: " + litVal);
			}
			return formatDoubleLit(litVal);
		}
		if (varOrParam.startsWith("$")) {
			ExprLowerer.validateParamName(varOrParam);
			if (!paramDecls.containsKey(varOrParam)) {
				paramDecls.put(varOrParam, "f64");
			}
			return varOrParam;
		}
		return ExprLowerer.validateIdentifier(varOrParam, "scalar variable");
	}

	private static String resolveKernelNodeIdExpr(String varOrParam, List<Long> srcIds,
			Map<String, String> paramDecls) {
		if (!srcIds.isEmpty()) {
			return Long.toString(srcIds.get(0));
		}
		if (varOrParam != null && varOrParam.startsWith("$")) {
			ExprLowerer.validateParamName(varOrParam);
			if (!paramDecls.containsKey(varOrParam)) {
				paramDecls.put(varOrParam, "u64");
			}
			return varOrParam;
		}
		return ExprLowerer.validateIdentifier(varOrParam, "node id variable");
	}

	private static String resolveVectorArg(String varName, String domHint, Map<String, ValKind> varKinds,
			Map<String, String> paramDecls, Set<String> vectorParams) {
		if (varName != null && varName.startsWith("$")) {
			ExprLowerer.validateParamName(varName);
			if (!paramDecls.containsKey(varName) && domHint != null && !domHint.isEmpty()) {
				paramDecls.put(varName, "(vec " + q(domHint) + " f64)");
				vectorParams.add(varName);
			}
			return varName;
		}
		return ExprLowerer.validateIdentifier(varName, "vector variable");
	}

	private static String formatConstVecF64(List<Float> floats) {
		StringBuilder sb = new StringBuilder("(const-vec-f64");
		for (float f : floats) {
			sb.append(' ').append(Double.toString(f));
		}
		sb.append(')');
		return sb.toString();
	}

	private static String inferLaneSeedsDomain(String seedVar, List<ImpKStatement> stmts, int startIdx,
			ImpulseGraphSnapshot snapshot) {
		for (int i = startIdx + 1; i < stmts.size(); i++) {
			ImpKStatement next = stmts.get(i);
			if (next.opType() == ImpKOpType.LANE_SPMM_CSR || next.opType() == ImpKOpType.LANE_SPMM_CSC) {
				if (next.vectorVar1().isEmpty() || next.vectorVar1().equals(seedVar)) {
					String rel = findMatchingRelation(next.matrixVar(), snapshot);
					if (rel != null) {
						return next.opType() == ImpKOpType.LANE_SPMM_CSC
								? resolveRelTgtDom(rel, snapshot)
								: resolveRelSrcDom(rel, snapshot);
					}
				}
			}
		}
		return resolveSoleDomain(snapshot, "lane_seeds");
	}

	private static String findMatchingRelation(String name, ImpulseGraphSnapshot snapshot) {
		if (snapshot == null || name == null || name.isEmpty() || snapshot.getRelationNames() == null) {
			return null;
		}
		for (String rel : snapshot.getRelationNames()) {
			if (rel.equalsIgnoreCase(name)) {
				return rel;
			}
		}
		return null;
	}

	private static String resolveRequiredRelation(String name, ImpulseGraphSnapshot snapshot) {
		String matched = findMatchingRelation(name, snapshot);
		if (matched != null) {
			return matched;
		}
		throw new IllegalArgumentException("Required relation '" + name + "' not found in snapshot");
	}

	private static String resolveRelSrcDom(String relName, ImpulseGraphSnapshot snapshot) {
		if (snapshot instanceof GraphSnapshot gs) {
			RelationSnapshot rs = gs.getRelationSnapshot(relName);
			if (rs != null) {
				String dn = domainNameById(gs, rs.getSrcDomainId());
				if (dn != null) {
					return dn;
				}
			}
		}
		return resolveSoleDomain(snapshot, "relation '" + relName + "'");
	}

	private static String resolveRelTgtDom(String relName, ImpulseGraphSnapshot snapshot) {
		if (snapshot instanceof GraphSnapshot gs) {
			RelationSnapshot rs = gs.getRelationSnapshot(relName);
			if (rs != null) {
				String dn = domainNameById(gs, rs.getTgtDomainId());
				if (dn != null) {
					return dn;
				}
			}
		}
		return resolveSoleDomain(snapshot, "relation '" + relName + "'");
	}

	private static String domainNameById(GraphSnapshot gs, int domId) {
		for (String dn : gs.getDomainNames()) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(dn);
			if (ld != null && ld.domainId() == domId) {
				return dn;
			}
		}
		return null;
	}

	private static String resolveSoleDomain(ImpulseGraphSnapshot snapshot, String context) {
		if (snapshot != null && snapshot.getDomainNames() != null && snapshot.getDomainNames().size() == 1) {
			return snapshot.getDomainNames().iterator().next();
		}
		throw new IllegalArgumentException(
				"Ambiguous or missing domain for " + context + " (specify explicit domain name)");
	}

	private static String resolveDomainAttrByIndex(ImpulseGraphSnapshot snapshot, String domName, int attrId) {
		if (snapshot instanceof GraphSnapshot gs) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domName);
			if (ld != null && attrId >= 0 && attrId < ld.attributes().size()) {
				return ld.attributes().get(attrId).name();
			}
		}
		throw new IllegalArgumentException("Attribute index " + attrId + " not found on domain '" + domName + "'");
	}

	/**
	 * Compiles an ImpK script directly to validated v0.11 bytecode via
	 * {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String script, ImpulseGraphSnapshot snapshot) {
		return compileToBytecode(script, snapshot, Map.of());
	}

	/**
	 * Compiles an ImpK script with explicit parameter types directly to validated
	 * v0.11 bytecode via {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String script, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		String scm = lowerToImpScheme(script, snapshot, paramTypes);
		return ImpScmCompiler.compile(scm, snapshot, true);
	}

	private static boolean astReferencesAnyVector(CelAstNode node, Set<String> vectorVars, Set<String> vectorParams) {
		if (node == null || (vectorVars.isEmpty() && vectorParams.isEmpty())) {
			return false;
		}
		return switch (node.kind()) {
			case IDENTIFIER -> vectorVars.contains(node.text());
			case PARAMETER_REF -> vectorParams.contains(node.text());
			case MEMBER_ACCESS ->
				!node.children().isEmpty() && astReferencesAnyVector(node.children().get(0), vectorVars, vectorParams);
			case FUNCTION_CALL, UNARY_OP, BINARY_OP, TERNARY_OP, LIST_LITERAL -> {
				for (CelAstNode child : node.children()) {
					if (astReferencesAnyVector(child, vectorVars, vectorParams)) {
						yield true;
					}
				}
				yield false;
			}
			case LITERAL_INT, LITERAL_FLOAT, LITERAL_DECIMAL, LITERAL_BOOL, LITERAL_STRING -> false;
		};
	}

	private static int parseMetricName(String name) {
		return switch (name.trim().toLowerCase()) {
			case "dot" -> 0;
			case "l2", "euclid" -> 1;
			case "cosine", "cos" -> 2;
			case "hamming", "bq1" -> 3;
			case "neg_l2" -> 4;
			default -> throw new IllegalArgumentException("Unknown vector rerank metric: '" + name + "'");
		};
	}

	private static TokenType peekType(List<Token> tokens, int[] pos) {
		return pos[0] < tokens.size() ? tokens.get(pos[0]).type() : TokenType.END;
	}

	private static boolean match(List<Token> tokens, int[] pos, TokenType t) {
		if (pos[0] < tokens.size() && tokens.get(pos[0]).type() == t) {
			pos[0]++;
			return true;
		}
		return false;
	}

	private static void expect(List<Token> tokens, int[] pos, TokenType t) {
		if (!match(tokens, pos, t)) {
			throw new IllegalArgumentException("ImpK parse error: expected " + t);
		}
	}

	private static String requireIdentOrString(List<Token> tokens, int[] pos, String context) {
		if (pos[0] < tokens.size()
				&& (tokens.get(pos[0]).type() == TokenType.IDENT || tokens.get(pos[0]).type() == TokenType.STRING)) {
			return tokens.get(pos[0]++).text();
		}
		throw new IllegalArgumentException("ImpK parse error: expected identifier or string for " + context);
	}

	private static String requireIdentParamOrString(List<Token> tokens, int[] pos, String context) {
		if (pos[0] < tokens.size() && (tokens.get(pos[0]).type() == TokenType.IDENT
				|| tokens.get(pos[0]).type() == TokenType.PARAM || tokens.get(pos[0]).type() == TokenType.STRING)) {
			return tokens.get(pos[0]++).text();
		}
		throw new IllegalArgumentException("ImpK parse error: expected identifier, param, or string for " + context);
	}

	private static double consumeNumber(List<Token> tokens, int[] pos, double fallback) {
		if (pos[0] < tokens.size() && tokens.get(pos[0]).type() == TokenType.NUMBER) {
			return tokens.get(pos[0]++).value();
		}
		throw new IllegalArgumentException("ImpK parse error: expected numeric literal");
	}

	private static int consumeExactInt(List<Token> tokens, int[] pos, String context) {
		long val = consumeExactLong(tokens, pos, context);
		if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
			throw new IllegalArgumentException(
					"PARSE_ERROR: integer argument out of 32-bit range for " + context + ": " + val);
		}
		return (int) val;
	}

	private static long consumeExactLong(List<Token> tokens, int[] pos, String context) {
		if (pos[0] < tokens.size() && tokens.get(pos[0]).type() == TokenType.NUMBER) {
			return tokens.get(pos[0]++).longValue();
		}
		throw new IllegalArgumentException("ImpK parse error: expected integer literal for " + context);
	}

	private static boolean consumeBoolOrInt(List<Token> tokens, int[] pos) {
		if (pos[0] < tokens.size()) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() == TokenType.IDENT) {
				String t = tok.text().toLowerCase();
				if (t.equals("true") || t.equals("fixpoint")) {
					pos[0]++;
					return true;
				}
				if (t.equals("false")) {
					pos[0]++;
					return false;
				}
				throw new IllegalArgumentException(
						"ImpK parse error: expected boolean or integer, got '" + tok.text() + "'");
			}
			if (tok.type() == TokenType.NUMBER) {
				pos[0]++;
				return tok.longValue() != 0L;
			}
		}
		throw new IllegalArgumentException("ImpK parse error: expected boolean or integer");
	}

	private static List<Float> consumeFloatBracketList(List<Token> tokens, int[] pos) {
		expect(tokens, pos, TokenType.LBRACKET);
		List<Float> list = new ArrayList<>();
		while (pos[0] < tokens.size() && tokens.get(pos[0]).type() != TokenType.RBRACKET
				&& tokens.get(pos[0]).type() != TokenType.END) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() != TokenType.NUMBER) {
				throw new IllegalArgumentException(
						"ImpK parse error: expected numeric literal in float list, got '" + tok.text() + "'");
			}
			list.add((float) tok.value());
			pos[0]++;
			if (peekType(tokens, pos) != TokenType.RBRACKET) {
				expect(tokens, pos, TokenType.COMMA);
			}
		}
		expect(tokens, pos, TokenType.RBRACKET);
		return list;
	}

	private static List<Long> consumeLongBracketList(List<Token> tokens, int[] pos) {
		expect(tokens, pos, TokenType.LBRACKET);
		List<Long> list = new ArrayList<>();
		while (pos[0] < tokens.size() && tokens.get(pos[0]).type() != TokenType.RBRACKET
				&& tokens.get(pos[0]).type() != TokenType.END) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() != TokenType.NUMBER) {
				throw new IllegalArgumentException(
						"ImpK parse error: expected integer literal in list, got '" + tok.text() + "'");
			}
			list.add(tok.longValue());
			pos[0]++;
			if (peekType(tokens, pos) != TokenType.RBRACKET) {
				expect(tokens, pos, TokenType.COMMA);
			}
		}
		expect(tokens, pos, TokenType.RBRACKET);
		return list;
	}

	private static List<Long> consumeRemainingLongArgs(List<Token> tokens, int[] pos) {
		List<Long> list = new ArrayList<>();
		while (pos[0] < tokens.size() && tokens.get(pos[0]).type() != TokenType.RPAREN
				&& tokens.get(pos[0]).type() != TokenType.END) {
			Token tok = tokens.get(pos[0]);
			if (tok.type() != TokenType.NUMBER) {
				throw new IllegalArgumentException(
						"ImpK parse error: expected integer literal argument, got '" + tok.text() + "'");
			}
			list.add(tok.longValue());
			pos[0]++;
			if (peekType(tokens, pos) != TokenType.RPAREN) {
				expect(tokens, pos, TokenType.COMMA);
			}
		}
		return list;
	}
}
