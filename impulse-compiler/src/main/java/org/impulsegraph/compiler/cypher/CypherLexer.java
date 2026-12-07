package org.impulsegraph.compiler.cypher;

import java.util.Objects;

/**
 * Pure Java Lexical Scanner for the supported openCypher subset.
 */
public final class CypherLexer {

	private final String src;
	private int cursor = 0;
	private int line = 1;
	private int col = 1;

	public CypherLexer(String source) {
		this.src = Objects.requireNonNull(source, "source must not be null");
	}

	public CypherToken nextToken() {
		skipWhitespaceAndComments();

		if (isAtEnd()) {
			return new CypherToken(CypherTokenType.EOF, "", cursor, line, col);
		}

		int startPos = cursor;
		int startLine = line;
		int startCol = col;
		char c = advance();

		switch (c) {
			case '(' -> {
				return new CypherToken(CypherTokenType.LPAREN, "(", startPos, startLine, startCol);
			}
			case ')' -> {
				return new CypherToken(CypherTokenType.RPAREN, ")", startPos, startLine, startCol);
			}
			case '[' -> {
				return new CypherToken(CypherTokenType.LBRACKET, "[", startPos, startLine, startCol);
			}
			case ']' -> {
				return new CypherToken(CypherTokenType.RBRACKET, "]", startPos, startLine, startCol);
			}
			case ':' -> {
				return new CypherToken(CypherTokenType.COLON, ":", startPos, startLine, startCol);
			}
			case ',' -> {
				return new CypherToken(CypherTokenType.COMMA, ",", startPos, startLine, startCol);
			}
			case '.' -> {
				return new CypherToken(CypherTokenType.DOT, ".", startPos, startLine, startCol);
			}
			case '|' -> {
				return new CypherToken(CypherTokenType.PIPE, "|", startPos, startLine, startCol);
			}
			case '+' -> {
				return new CypherToken(CypherTokenType.PLUS, "+", startPos, startLine, startCol);
			}
			case '*' -> {
				return new CypherToken(CypherTokenType.STAR, "*", startPos, startLine, startCol);
			}
			case '/' -> {
				return new CypherToken(CypherTokenType.SLASH, "/", startPos, startLine, startCol);
			}

			case '-' -> {
				if (match('>')) {
					return new CypherToken(CypherTokenType.ARROW_RIGHT, "->", startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.DASH, "-", startPos, startLine, startCol);
			}

			case '<' -> {
				if (match('-')) {
					return new CypherToken(CypherTokenType.ARROW_LEFT, "<-", startPos, startLine, startCol);
				}
				if (match('>')) {
					return new CypherToken(CypherTokenType.NEQ, "<>", startPos, startLine, startCol);
				}
				if (match('=')) {
					return new CypherToken(CypherTokenType.LTE, "<=", startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.LT, "<", startPos, startLine, startCol);
			}

			case '>' -> {
				if (match('=')) {
					return new CypherToken(CypherTokenType.GTE, ">=", startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.GT, ">", startPos, startLine, startCol);
			}

			case '=' -> {
				if (match('=')) {
					return new CypherToken(CypherTokenType.EQ_EQ, "==", startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.EQ, "=", startPos, startLine, startCol);
			}

			case '!' -> {
				if (match('=')) {
					return new CypherToken(CypherTokenType.NEQ, "!=", startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.ERROR, "Unexpected '!'", startPos, startLine, startCol);
			}

			case '$' -> {
				return scanParameter(startPos, startLine, startCol);
			}

			case '`' -> {
				return scanBacktickedIdentifier(startPos, startLine, startCol);
			}

			case '\'', '"' -> {
				return scanString(c, startPos, startLine, startCol);
			}

			default -> {
				if (isDigit(c)) {
					return scanNumber(startPos, startLine, startCol);
				}
				if (isAlpha(c) || c == '_') {
					return scanIdentifierOrKeyword(startPos, startLine, startCol);
				}
				return new CypherToken(CypherTokenType.ERROR, "Unexpected character: " + c, startPos, startLine,
						startCol);
			}
		}
	}

	private CypherToken scanParameter(int startPos, int startLine, int startCol) {
		while (!isAtEnd() && (isAlphaNumeric(peek()) || peek() == '_')) {
			advance();
		}
		String lexeme = src.substring(startPos, cursor);
		if (lexeme.length() <= 1) {
			return new CypherToken(CypherTokenType.ERROR, "Empty parameter name '$'", startPos, startLine, startCol);
		}
		return new CypherToken(CypherTokenType.PARAM, lexeme, startPos, startLine, startCol);
	}

	private CypherToken scanBacktickedIdentifier(int startPos, int startLine, int startCol) {
		int contentStart = cursor;
		while (!isAtEnd() && peek() != '`') {
			if (peek() == '\n') {
				line++;
				col = 1;
			}
			advance();
		}
		if (isAtEnd()) {
			return new CypherToken(CypherTokenType.ERROR, "Unterminated backtick identifier", startPos, startLine,
					startCol);
		}
		String lexeme = src.substring(contentStart, cursor);
		advance(); // consume closing `
		return new CypherToken(CypherTokenType.IDENTIFIER, lexeme, startPos, startLine, startCol);
	}

	private CypherToken scanString(char quote, int startPos, int startLine, int startCol) {
		StringBuilder sb = new StringBuilder();
		while (!isAtEnd() && peek() != quote) {
			char c = advance();
			if (c == '\n') {
				line++;
				col = 1;
				sb.append(c);
			} else if (c == '\\') {
				if (isAtEnd()) {
					return new CypherToken(CypherTokenType.ERROR, "Unterminated escape sequence in string literal",
							startPos, startLine, startCol);
				}
				char esc = advance();
				switch (esc) {
					case '"' -> sb.append('"');
					case '\'' -> sb.append('\'');
					case '\\' -> sb.append('\\');
					case 'n' -> sb.append('\n');
					case 'r' -> sb.append('\r');
					case 't' -> sb.append('\t');
					case '\n' -> {
						line++;
						col = 1;
						sb.append('\\').append('\n');
					}
					default -> sb.append('\\').append(esc);
				}
			} else {
				sb.append(c);
			}
		}
		if (isAtEnd()) {
			return new CypherToken(CypherTokenType.ERROR, "Unterminated string literal", startPos, startLine, startCol);
		}
		advance(); // consume closing quote
		return new CypherToken(CypherTokenType.STRING_LITERAL, sb.toString(), startPos, startLine, startCol);
	}

	private CypherToken scanNumber(int startPos, int startLine, int startCol) {
		// Hex integer literal (e.g. 0x10d): trailing 'd' is a hex digit, NOT a decimal
		// suffix
		if (src.charAt(startPos) == '0' && !isAtEnd() && (peek() == 'x' || peek() == 'X')) {
			advance(); // consume x/X
			int hexDigits = 0;
			while (!isAtEnd() && (isHexDigit(peek()) || peek() == '_')) {
				if (isHexDigit(peek())) {
					hexDigits++;
				}
				advance();
			}
			String lexeme = src.substring(startPos, cursor);
			if (hexDigits == 0) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: incomplete hex literal '" + lexeme + "' at position " + startPos);
			}
			return new CypherToken(CypherTokenType.NUMBER_LITERAL, lexeme, startPos, startLine, startCol);
		}
		boolean hasExp = false;
		while (!isAtEnd() && (isDigit(peek()) || peek() == '_')) {
			advance();
		}
		if (!isAtEnd() && peek() == '.' && isDigit(peekNext())) {
			advance(); // consume .
			while (!isAtEnd() && (isDigit(peek()) || peek() == '_')) {
				advance();
			}
		}
		if (!isAtEnd() && (peek() == 'e' || peek() == 'E')) {
			hasExp = true;
			advance(); // consume e/E
			if (!isAtEnd() && (peek() == '+' || peek() == '-')) {
				advance();
			}
			int expDigits = 0;
			while (!isAtEnd() && (isDigit(peek()) || peek() == '_')) {
				if (isDigit(peek())) {
					expDigits++;
				}
				advance();
			}
			if (expDigits == 0) {
				throw new IllegalArgumentException("PARSE_ERROR: incomplete exponent in numeric literal '"
						+ src.substring(startPos, cursor) + "' at position " + startPos);
			}
		}
		String lexeme = src.substring(startPos, cursor).replace("_", "");
		// Exact base-10 DECIMAL literal suffix: 19.99d / 19.99D / 100d
		if (!isAtEnd() && (peek() == 'd' || peek() == 'D')
				&& (cursor + 1 >= src.length() || !(isAlphaNumeric(peekNext()) || peekNext() == '_'))) {
			advance(); // consume d/D
			if (hasExp) {
				throw new IllegalArgumentException("Scientific notation is not supported on DECIMAL literal '" + lexeme
						+ "d' at position " + startPos);
			}
			return new CypherToken(CypherTokenType.DECIMAL_LITERAL, lexeme, startPos, startLine, startCol);
		}
		return new CypherToken(CypherTokenType.NUMBER_LITERAL, lexeme, startPos, startLine, startCol);
	}

	private static boolean isHexDigit(char c) {
		return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
	}

	private CypherToken scanIdentifierOrKeyword(int startPos, int startLine, int startCol) {
		while (!isAtEnd() && (isAlphaNumeric(peek()) || peek() == '_')) {
			advance();
		}
		String lexeme = src.substring(startPos, cursor);
		String upper = lexeme.toUpperCase();

		CypherTokenType type = switch (upper) {
			case "MATCH" -> CypherTokenType.KW_MATCH;
			case "WHERE" -> CypherTokenType.KW_WHERE;
			case "WITH" -> CypherTokenType.KW_WITH;
			case "RETURN" -> CypherTokenType.KW_RETURN;
			case "AS" -> CypherTokenType.KW_AS;
			case "CAST" -> CypherTokenType.KW_CAST;
			case "AND" -> CypherTokenType.KW_AND;
			case "OR" -> CypherTokenType.KW_OR;
			case "NOT" -> CypherTokenType.KW_NOT;
			case "COUNT" -> CypherTokenType.KW_COUNT;
			case "IN" -> CypherTokenType.KW_IN;
			case "ORDER" -> CypherTokenType.KW_ORDER;
			case "BY" -> CypherTokenType.KW_BY;
			case "DESC" -> CypherTokenType.KW_DESC;
			case "ASC" -> CypherTokenType.KW_ASC;
			case "LIMIT" -> CypherTokenType.KW_LIMIT;
			default -> CypherTokenType.IDENTIFIER;
		};

		return new CypherToken(type, lexeme, startPos, startLine, startCol);
	}

	private void skipWhitespaceAndComments() {
		while (!isAtEnd()) {
			char c = peek();
			switch (c) {
				case ' ', '\r', '\t' -> advance();
				case '\n' -> {
					line++;
					col = 1;
					advance();
				}
				case '/' -> {
					if (peekNext() == '/') {
						while (!isAtEnd() && peek() != '\n') {
							advance();
						}
					} else {
						return;
					}
				}
				default -> {
					return;
				}
			}
		}
	}

	private boolean isAtEnd() {
		return cursor >= src.length();
	}

	private char advance() {
		char c = src.charAt(cursor++);
		col++;
		return c;
	}

	private boolean match(char expected) {
		if (isAtEnd() || src.charAt(cursor) != expected)
			return false;
		cursor++;
		col++;
		return true;
	}

	private char peek() {
		if (isAtEnd())
			return '\0';
		return src.charAt(cursor);
	}

	private char peekNext() {
		if (cursor + 1 >= src.length())
			return '\0';
		return src.charAt(cursor + 1);
	}

	private static boolean isDigit(char c) {
		return c >= '0' && c <= '9';
	}

	private static boolean isAlpha(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
	}

	private static boolean isAlphaNumeric(char c) {
		return isAlpha(c) || isDigit(c);
	}
}
