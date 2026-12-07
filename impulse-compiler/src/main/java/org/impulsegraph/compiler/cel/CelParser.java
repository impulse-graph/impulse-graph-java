package org.impulsegraph.compiler.cel;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure Java Pratt Recursive Descent Parser for Google Common Expression
 * Language (CEL). 1-to-1 equivalent with impulse-cpp Pratt Parser.
 */
public final class CelParser {

	public enum Precedence {
		PREC_NONE, PREC_CONDITIONAL, // ? :
		PREC_OR, // ||
		PREC_AND, // &&
		PREC_NOT, // NOT (SQL/Cypher logical NOT: lower than comparisons, higher than AND/OR)
		PREC_COMPARE, // == != < <= > >= in
		PREC_BIT_OR, // |
		PREC_BIT_XOR, // ^
		PREC_BIT_AND, // &
		PREC_SHIFT, // << >>
		PREC_ADD_SUB, // + -
		PREC_MUL_DIV, // * / %
		PREC_UNARY, // ! - + ~
		PREC_CALL_MEMBER // . () []
	}

	private final CelLexer lexer;
	private final List<CelToken> lookahead = new ArrayList<>();
	private int pos = 0;
	private CelToken curr;

	public CelParser(String source) {
		this.lexer = new CelLexer(
				CelCompiler.normalizeSqlCast(Objects.requireNonNull(source, "source must not be null")));
		this.curr = tokenAt(0);
	}

	public static final int MAX_PARSE_DEPTH = 256;

	public static CelAstNode parse(String source) {
		CelParser parser = new CelParser(source);
		CelAstNode result = parser.parseExpression();
		if (parser.curr.type() != CelTokenType.END_OF_FILE) {
			throw new IllegalArgumentException("Unexpected trailing token '" + parser.curr.text() + "'");
		}
		return result;
	}

	public CelAstNode parseExpression() {
		return parseExpression(0);
	}

	public CelAstNode parseExpression(int depth) {
		if (depth > MAX_PARSE_DEPTH) {
			throw new IllegalArgumentException("CEL max nesting depth (256) exceeded");
		}
		return parsePrecedence(Precedence.PREC_CONDITIONAL, depth);
	}

	private CelToken tokenAt(int idx) {
		while (lookahead.size() <= idx) {
			CelToken next = lexer.nextToken();
			lookahead.add(next);
			if (next.type() == CelTokenType.END_OF_FILE) {
				break;
			}
		}
		return idx < lookahead.size() ? lookahead.get(idx) : lookahead.get(lookahead.size() - 1);
	}

	private void advance() {
		pos++;
		curr = tokenAt(pos);
	}

	private boolean match(CelTokenType type) {
		if (curr.type() == type) {
			advance();
			return true;
		}
		return false;
	}

	private Precedence getPrecedence(CelTokenType type) {
		return switch (type) {
			case QUESTION -> Precedence.PREC_CONDITIONAL;
			case PIPE_PIPE -> Precedence.PREC_OR;
			case AMP_AMP -> Precedence.PREC_AND;
			case EQ_EQ, BANG_EQ, LT, LT_EQ, GT, GT_EQ, KW_IN -> Precedence.PREC_COMPARE;
			case PIPE -> Precedence.PREC_BIT_OR;
			case CARET -> Precedence.PREC_BIT_XOR;
			case AMP -> Precedence.PREC_BIT_AND;
			case LT_LT, GT_GT -> Precedence.PREC_SHIFT;
			case PLUS, MINUS -> Precedence.PREC_ADD_SUB;
			case STAR, SLASH, PERCENT -> Precedence.PREC_MUL_DIV;
			case DOT, LPAREN, LBRACKET -> Precedence.PREC_CALL_MEMBER;
			default -> Precedence.PREC_NONE;
		};
	}

	private boolean isUnaryNotPrefix() {
		return switch (curr.type()) {
			case INT_LITERAL, FLOAT_LITERAL, DECIMAL_LITERAL, BOOL_LITERAL, STRING_LITERAL, IDENTIFIER, PARAMETER_REF,
					BANG, TILDE ->
				true;
			case LPAREN -> isUnaryNotParenthesized();
			default -> false;
		};
	}

	private boolean isUnaryNotParenthesized() {
		// curr == tokenAt(pos) == LPAREN.
		// Treat `not()` (0 args) and `not(a, b, ...)` (top-level comma) as a function
		// call on identifier `not`; treat a single parenthesized expression `not
		// (expr)`
		// as unary logical NOT.
		if (tokenAt(pos + 1).type() == CelTokenType.RPAREN) {
			return false;
		}
		int parenDepth = 1;
		int bracketDepth = 0;
		int braceDepth = 0;
		for (int i = pos + 1;; i++) {
			CelTokenType tt = tokenAt(i).type();
			if (tt == CelTokenType.END_OF_FILE) {
				return true;
			}
			if (tt == CelTokenType.LPAREN) {
				parenDepth++;
			} else if (tt == CelTokenType.RPAREN) {
				parenDepth--;
				if (parenDepth == 0) {
					return true;
				}
			} else if (tt == CelTokenType.LBRACKET) {
				bracketDepth++;
			} else if (tt == CelTokenType.RBRACKET) {
				bracketDepth = Math.max(0, bracketDepth - 1);
			} else if (tt == CelTokenType.LBRACE) {
				braceDepth++;
			} else if (tt == CelTokenType.RBRACE) {
				braceDepth = Math.max(0, braceDepth - 1);
			} else if (tt == CelTokenType.COMMA && parenDepth == 1 && bracketDepth == 0 && braceDepth == 0) {
				return false;
			}
		}
	}

	private CelAstNode parsePrefix(int depth) {
		if (depth > MAX_PARSE_DEPTH) {
			throw new IllegalArgumentException("CEL max nesting depth (256) exceeded");
		}
		CelToken t = curr;
		advance();

		return switch (t.type()) {
			case INT_LITERAL -> CelAstNode.makeInt(t.intVal());
			case FLOAT_LITERAL -> CelAstNode.makeFloat(t.floatVal());
			case DECIMAL_LITERAL -> CelAstNode.makeDecimal(t.text());
			case BOOL_LITERAL -> CelAstNode.makeBool(t.boolVal());
			case STRING_LITERAL -> CelAstNode.makeString(t.text());
			case IDENTIFIER -> {
				if (t.text().equalsIgnoreCase("not") && isUnaryNotPrefix()) {
					CelAstNode operand = parsePrecedence(Precedence.PREC_NOT, depth + 1);
					yield CelAstNode.makeUnary("!", operand);
				}
				yield CelAstNode.makeIdent(t.text());
			}
			case PARAMETER_REF -> CelAstNode.makeParam(t.text());
			case BANG, MINUS, PLUS, TILDE -> {
				CelAstNode operand = parsePrecedence(Precedence.PREC_UNARY, depth + 1);
				yield CelAstNode.makeUnary(t.text(), operand);
			}
			case LPAREN -> {
				CelAstNode expr = parseExpression(depth + 1);
				if (!match(CelTokenType.RPAREN)) {
					throw new IllegalArgumentException("Expected ')' in CEL expression");
				}
				yield expr;
			}
			case LBRACKET -> {
				List<CelAstNode> elements = new ArrayList<>();
				if (curr.type() != CelTokenType.RBRACKET) {
					elements.add(parseExpression(depth + 1));
					while (match(CelTokenType.COMMA)) {
						elements.add(parseExpression(depth + 1));
					}
				}
				if (!match(CelTokenType.RBRACKET)) {
					throw new IllegalArgumentException("Expected ']' in CEL list literal");
				}
				yield CelAstNode.makeList(elements);
			}
			default -> throw new IllegalArgumentException("Unexpected token '" + t.text() + "' in CEL expression");
		};
	}

	private CelAstNode parsePrecedence(Precedence prec, int depth) {
		if (depth > MAX_PARSE_DEPTH) {
			throw new IllegalArgumentException("CEL max nesting depth (256) exceeded");
		}
		CelAstNode left = parsePrefix(depth);

		while (prec.ordinal() <= getPrecedence(curr.type()).ordinal()) {
			CelToken op = curr;
			advance();

			if (op.type() == CelTokenType.QUESTION) {
				// Ternary conditional ? :
				CelAstNode thenBranch = parseExpression(depth + 1);
				if (!match(CelTokenType.COLON)) {
					throw new IllegalArgumentException("Expected ':' in ternary conditional expression");
				}
				CelAstNode elseBranch = parsePrecedence(Precedence.PREC_CONDITIONAL, depth + 1);
				left = CelAstNode.makeTernary(left, thenBranch, elseBranch);
			} else if (op.type() == CelTokenType.DOT) {
				// Field access target.field
				if (curr.type() != CelTokenType.IDENTIFIER) {
					throw new IllegalArgumentException(
							"Expected field identifier after '.' (found '" + curr.text() + "')");
				}
				String field = curr.text();
				advance();
				// Check if member call: target.func(args)
				if (match(CelTokenType.LPAREN)) {
					List<CelAstNode> args = new ArrayList<>();
					args.add(left); // receiver is first arg
					if (curr.type() != CelTokenType.RPAREN) {
						args.add(parseExpression(depth + 1));
						while (match(CelTokenType.COMMA)) {
							args.add(parseExpression(depth + 1));
						}
					}
					if (!match(CelTokenType.RPAREN)) {
						throw new IllegalArgumentException("Expected ')' after member call arguments");
					}
					left = CelAstNode.makeCall(field, args);
				} else {
					left = CelAstNode.makeMember(left, field);
				}
			} else if (op.type() == CelTokenType.LPAREN) {
				// Function call ident(args)
				List<CelAstNode> args = new ArrayList<>();
				if (curr.type() != CelTokenType.RPAREN) {
					args.add(parseExpression(depth + 1));
					while (match(CelTokenType.COMMA)) {
						args.add(parseExpression(depth + 1));
					}
				}
				if (!match(CelTokenType.RPAREN)) {
					throw new IllegalArgumentException("Expected ')' after function call arguments");
				}
				if (left.kind() != CelAstNode.Kind.IDENTIFIER) {
					throw new IllegalArgumentException(
							"Cannot invoke non-identifier expression of kind " + left.kind() + " as a function");
				}
				left = CelAstNode.makeCall(left.text(), args);
			} else if (op.type() == CelTokenType.LBRACKET) {
				CelAstNode index = parseExpression(depth + 1);
				if (!match(CelTokenType.RBRACKET)) {
					throw new IllegalArgumentException("Expected ']' after index expression");
				}
				left = CelAstNode.makeBinary("[]", left, index);
			} else {
				// Binary operator
				int nextPrecOrd = getPrecedence(op.type()).ordinal() + 1;
				Precedence nextPrec = nextPrecOrd < Precedence.values().length
						? Precedence.values()[nextPrecOrd]
						: Precedence.PREC_CALL_MEMBER;
				CelAstNode right = parsePrecedence(nextPrec, depth + 1);
				left = CelAstNode.makeBinary(op.text(), left, right);
			}
		}

		return left;
	}
}
