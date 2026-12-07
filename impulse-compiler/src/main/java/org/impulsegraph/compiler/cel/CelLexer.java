package org.impulsegraph.compiler.cel;

import java.util.Objects;

/**
 * Pure Java zero-dependency Lexer for Google Common Expression Language (CEL).
 * 1-to-1 equivalent with impulse-cpp Lexer.
 */
public final class CelLexer {
	private final String src;
	private int cursor;

	public CelLexer(String source) {
		this.src = Objects.requireNonNull(source, "source must not be null");
		this.cursor = 0;
	}

	public CelToken nextToken() {
		skipWhitespaceAndComments();
		if (cursor >= src.length()) {
			return new CelToken(CelTokenType.END_OF_FILE, "", 0, 0.0, false, cursor);
		}

		int start = cursor;
		char c = src.charAt(cursor++);

		return switch (c) {
			case '+' -> CelToken.of(CelTokenType.PLUS, "+", start);
			case '-' -> CelToken.of(CelTokenType.MINUS, "-", start);
			case '*' -> CelToken.of(CelTokenType.STAR, "*", start);
			case '/' -> CelToken.of(CelTokenType.SLASH, "/", start);
			case '%' -> CelToken.of(CelTokenType.PERCENT, "%", start);
			case '?' -> CelToken.of(CelTokenType.QUESTION, "?", start);
			case ':' -> CelToken.of(CelTokenType.COLON, ":", start);
			case '.' -> CelToken.of(CelTokenType.DOT, ".", start);
			case ',' -> CelToken.of(CelTokenType.COMMA, ",", start);
			case '(' -> CelToken.of(CelTokenType.LPAREN, "(", start);
			case ')' -> CelToken.of(CelTokenType.RPAREN, ")", start);
			case '[' -> CelToken.of(CelTokenType.LBRACKET, "[", start);
			case ']' -> CelToken.of(CelTokenType.RBRACKET, "]", start);
			case '{' -> CelToken.of(CelTokenType.LBRACE, "{", start);
			case '}' -> CelToken.of(CelTokenType.RBRACE, "}", start);

			case '=' -> {
				if (peek() == '=') {
					cursor++;
					yield CelToken.of(CelTokenType.EQ_EQ, "==", start);
				}
				throw new IllegalArgumentException("Unexpected '=' (did you mean '=='?) at position " + start);
			}
			case '!' -> {
				if (peek() == '=') {
					cursor++;
					yield CelToken.of(CelTokenType.BANG_EQ, "!=", start);
				}
				yield CelToken.of(CelTokenType.BANG, "!", start);
			}
			case '<' -> {
				if (peek() == '=') {
					cursor++;
					yield CelToken.of(CelTokenType.LT_EQ, "<=", start);
				}
				if (peek() == '<') {
					cursor++;
					yield CelToken.of(CelTokenType.LT_LT, "<<", start);
				}
				yield CelToken.of(CelTokenType.LT, "<", start);
			}
			case '>' -> {
				if (peek() == '=') {
					cursor++;
					yield CelToken.of(CelTokenType.GT_EQ, ">=", start);
				}
				if (peek() == '>') {
					cursor++;
					yield CelToken.of(CelTokenType.GT_GT, ">>", start);
				}
				yield CelToken.of(CelTokenType.GT, ">", start);
			}
			case '&' -> {
				if (peek() == '&') {
					cursor++;
					yield CelToken.of(CelTokenType.AMP_AMP, "&&", start);
				}
				yield CelToken.of(CelTokenType.AMP, "&", start);
			}
			case '|' -> {
				if (peek() == '|') {
					cursor++;
					yield CelToken.of(CelTokenType.PIPE_PIPE, "||", start);
				}
				yield CelToken.of(CelTokenType.PIPE, "|", start);
			}
			case '^' -> CelToken.of(CelTokenType.CARET, "^", start);
			case '~' -> CelToken.of(CelTokenType.TILDE, "~", start);

			case '@', '$' -> parseParam(start);

			case '"', '\'' -> parseString(c, start);

			default -> {
				if (Character.isDigit(c)) {
					yield parseNumber(c, start);
				}
				if (Character.isLetter(c) || c == '_') {
					yield parseIdent(start);
				}
				throw new IllegalArgumentException("Unexpected character '" + c + "' at position " + start);
			}
		};
	}

	private char peek() {
		return cursor < src.length() ? src.charAt(cursor) : '\0';
	}

	private void skipWhitespaceAndComments() {
		while (cursor < src.length()) {
			char c = src.charAt(cursor);
			if (Character.isWhitespace(c)) {
				cursor++;
			} else if (c == '/' && cursor + 1 < src.length() && src.charAt(cursor + 1) == '/') {
				cursor += 2;
				while (cursor < src.length() && src.charAt(cursor) != '\n') {
					cursor++;
				}
			} else {
				break;
			}
		}
	}

	private CelToken parseParam(int start) {
		StringBuilder sb = new StringBuilder();
		sb.append(src.charAt(start));
		while (cursor < src.length()) {
			char c = src.charAt(cursor);
			if (Character.isLetterOrDigit(c) || c == '_') {
				sb.append(c);
				cursor++;
			} else {
				break;
			}
		}
		if (sb.length() == 1) {
			throw new IllegalArgumentException(
					"Expected parameter identifier after '" + src.charAt(start) + "' at position " + start);
		}
		return CelToken.of(CelTokenType.PARAMETER_REF, sb.toString(), start);
	}

	private CelToken parseString(char quote, int start) {
		StringBuilder sb = new StringBuilder();
		boolean closed = false;
		while (cursor < src.length()) {
			char c = src.charAt(cursor++);
			if (c == quote) {
				closed = true;
				break;
			}
			if (c == '\\' && cursor < src.length()) {
				char esc = src.charAt(cursor++);
				switch (esc) {
					case 'n' -> sb.append('\n');
					case 't' -> sb.append('\t');
					case 'r' -> sb.append('\r');
					case '\\' -> sb.append('\\');
					case '"' -> sb.append('"');
					case '\'' -> sb.append('\'');
					default -> sb.append(esc);
				}
			} else {
				sb.append(c);
			}
		}
		if (!closed) {
			throw new IllegalArgumentException("Unterminated string literal at position " + start);
		}
		return CelToken.ofString(sb.toString(), start);
	}

	private CelToken parseNumber(char firstDigit, int start) {
		if (firstDigit == '0' && cursor < src.length() && (src.charAt(cursor) == 'x' || src.charAt(cursor) == 'X')) {
			StringBuilder raw = new StringBuilder("0").append(src.charAt(cursor++));
			StringBuilder digits = new StringBuilder();
			while (cursor < src.length()) {
				char c = src.charAt(cursor);
				if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
					raw.append(c);
					digits.append(c);
					cursor++;
				} else if (c == '_') {
					raw.append(c);
					cursor++;
				} else {
					break;
				}
			}
			if (digits.isEmpty()) {
				throw new IllegalArgumentException("Invalid hex literal '" + raw + "' at position " + start);
			}
			long val = Long.parseUnsignedLong(digits.toString(), 16);
			return CelToken.ofInt(val, raw.toString(), start);
		}
		if (firstDigit == '0' && cursor < src.length() && (src.charAt(cursor) == 'b' || src.charAt(cursor) == 'B')) {
			StringBuilder raw = new StringBuilder("0").append(src.charAt(cursor++));
			StringBuilder digits = new StringBuilder();
			while (cursor < src.length()) {
				char c = src.charAt(cursor);
				if (c == '0' || c == '1') {
					raw.append(c);
					digits.append(c);
					cursor++;
				} else if (c == '_') {
					raw.append(c);
					cursor++;
				} else {
					break;
				}
			}
			if (digits.isEmpty()) {
				throw new IllegalArgumentException("Invalid binary literal '" + raw + "' at position " + start);
			}
			long val = Long.parseUnsignedLong(digits.toString(), 2);
			return CelToken.ofInt(val, raw.toString(), start);
		}

		StringBuilder sb = new StringBuilder();
		sb.append(firstDigit);
		boolean isFloat = false;

		while (cursor < src.length()) {
			char c = src.charAt(cursor);
			if (Character.isDigit(c)) {
				sb.append(c);
				cursor++;
			} else if (c == '_') {
				cursor++;
			} else if (c == '.' && !isFloat && cursor + 1 < src.length() && Character.isDigit(src.charAt(cursor + 1))) {
				isFloat = true;
				sb.append(c);
				cursor++;
			} else if (c == 'e' || c == 'E') {
				isFloat = true;
				sb.append(c);
				cursor++;
				if (cursor < src.length() && (src.charAt(cursor) == '+' || src.charAt(cursor) == '-')) {
					sb.append(src.charAt(cursor++));
				}
			} else {
				break;
			}
		}

		String text = sb.toString();
		// Exact base-10 decimal literal suffix: 19.99d / 19.99D (bare 19.99 remains
		// FLOAT_LITERAL)
		if (cursor < src.length() && (src.charAt(cursor) == 'd' || src.charAt(cursor) == 'D')
				&& (cursor + 1 >= src.length() || !Character.isLetterOrDigit(src.charAt(cursor + 1)))) {
			cursor++;
			if (text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
				throw new IllegalArgumentException(
						"Scientific notation is not supported on DECIMAL literal '" + text + "d' at position " + start);
			}
			return CelToken.ofDecimal(text, start);
		}
		if (isFloat) {
			double fVal = Double.parseDouble(text);
			return CelToken.ofFloat(fVal, text, start);
		} else {
			long iVal = Long.parseLong(text);
			return CelToken.ofInt(iVal, text, start);
		}
	}

	private CelToken parseIdent(int start) {
		StringBuilder sb = new StringBuilder();
		sb.append(src.charAt(start));

		while (cursor < src.length()) {
			char c = src.charAt(cursor);
			if (Character.isLetterOrDigit(c) || c == '_') {
				sb.append(c);
				cursor++;
			} else {
				break;
			}
		}

		String text = sb.toString();
		return switch (text) {
			case "true" -> CelToken.ofBool(true, text, start);
			case "false" -> CelToken.ofBool(false, text, start);
			case "in" -> CelToken.of(CelTokenType.KW_IN, text, start);
			case "as" -> CelToken.of(CelTokenType.KW_AS, text, start);
			default -> CelToken.of(CelTokenType.IDENTIFIER, text, start);
		};
	}
}
