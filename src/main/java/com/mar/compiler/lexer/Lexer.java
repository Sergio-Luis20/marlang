package com.mar.compiler.lexer;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UProperty;
import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.parser.DocumentationParser;
import lombok.extern.slf4j.Slf4j;

import java.io.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

@Slf4j
public class Lexer implements AutoCloseable {

    private final Reader reader;

    private int pendingChar = -1;
    private int current;
    private int next;
    private int third;

    private int row;
    private int col;

    private static final class InterpFrame {
        final boolean multiline;
        int braceDepth;

        InterpFrame(boolean multiline) {
            this.multiline = multiline;
            this.braceDepth = 0;
        }
    }

    private final Deque<InterpFrame> interpStack = new ArrayDeque<>();
    private final List<DocumentationParser.RawDocComment> pendingDocs = new ArrayList<>();
    private final Map<Token, List<DocumentationParser.RawDocComment>> leadingDocsByToken = new IdentityHashMap<>();
    private final List<DocumentationParser.RawDocComment> moduleDocs = new ArrayList<>();

    public Map<Token, List<DocumentationParser.RawDocComment>> getLeadingDocComments() {
        return leadingDocsByToken;
    }

    public List<DocumentationParser.RawDocComment> getModuleDocComments() {
        return Collections.unmodifiableList(moduleDocs);
    }

    public Lexer(Reader reader) {
        this.reader = reader;
        this.row = 1;
        this.col = 1;
        this.current = readNextCodePoint();
        this.next = readNextCodePoint();
        this.third = readNextCodePoint();
    }

    public Lexer(InputStream in) {
        this(new InputStreamReader(in));
    }

    public Lexer(String src) {
        this(new StringReader(src));
    }

    private int readNextCodePoint() {
        try {
            int first;
            if (pendingChar != -1) {
                first = pendingChar;
                pendingChar = -1;
            } else {
                first = reader.read();
            }

            if (first == -1) {
                return 0;
            }

            char firstChar = (char) first;
            if (Character.isHighSurrogate(firstChar)) {
                int second = reader.read();
                if (second == -1) {
                    return first;
                }
                char secondChar = (char) second;
                if (Character.isLowSurrogate(secondChar)) {
                    return Character.toCodePoint(firstChar, secondChar);
                }
                pendingChar = second;
            }
            return first;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public boolean isEof() {
        return current == 0;
    }

    public int peek() {
        return current;
    }

    public int peekNext() {
        return next;
    }

    public int peekThird() {
        return third;
    }

    private void consume(int n) {
        for (int i = 0; i < n; i++) {
            if (advance() == 0) {
                break;
            }
        }
    }

    private int advance() {
        int c = peek();
        if (c != 0) {
            if (c == '\n') {
                row++;
                col = 1;
            } else {
                col++;
            }
            current = next;
            next = third;
            third = readNextCodePoint();
        }
        return c;
    }

    private boolean match(int c) {
        if (peek() == c) {
            advance();
            return true;
        }
        return false;
    }

    private void skipWhitespacesAndComments() throws LexicalException {
        while (true) {
            int c = peek();

            if (Character.isWhitespace(c)) {
                advance();
                continue;
            }

            if (c == '/') {
                int next = peekNext();
                if (next == '/') {
                    // Line comment "//"
                    consume(2);
                    int p;
                    while ((p = peek()) != '\n' && p != 0) {
                        advance();
                    }
                } else if (next == '*') {
                    // Multi line comment "/*" or doc comment "/**" / "/**module"
                    int docStartRow = row;
                    int docStartCol = col;
                    consume(2); // consume "/*"
                    boolean isDocComment = (peek() == '*' && peekNext() != '/' && peekNext() != '*');
                    StringBuilder docBuf = null;
                    if (isDocComment) {
                        advance(); // consume second '*'
                        docBuf = new StringBuilder();
                    }
                    int p;
                    boolean closed = false;
                    while ((p = peek()) != 0) {
                        if (p == '*' && peekNext() == '/') {
                            consume(2);
                            closed = true;
                            break;
                        }
                        int ch = advance();
                        if (docBuf != null) {
                            docBuf.appendCodePoint(ch);
                        }
                    }
                    if (!closed) {
                        throw lexicalError("Unclosed multi-line comment.");
                    }
                    if (docBuf != null) {
                        Position docPos = new Position(docStartRow, docStartCol, row, col);
                        String rawBody = docBuf.toString();
                        boolean isModuleDoc = rawBody.startsWith("module")
                                && (rawBody.length() == 6
                                || (!Character.isLetterOrDigit(rawBody.charAt(6)) && rawBody.charAt(6) != '_'));
                        if (isModuleDoc) {
                            moduleDocs.add(new DocumentationParser.RawDocComment(rawBody.substring(6), true, docPos));
                            pendingDocs.clear();
                        } else {
                            pendingDocs.add(new DocumentationParser.RawDocComment(rawBody, false, docPos));
                        }
                    }
                } else {
                    break;
                }
                continue;
            }

            break;
        }
    }

    public List<Token> getTokens() throws LexicalException {
        List<Token> tokens = new ArrayList<>();
        while (true) {
            Token token = nextToken();
            tokens.add(token);
            if (token.type() == TokenType.EOF) {
                break;
            }
        }
        return tokens;
    }

    public Token nextToken() throws LexicalException {
        skipWhitespacesAndComments();

        int startRow = row;
        int startCol = col;
        Position pos = new Position(startRow, startCol);

        int c = peek();
        Token tok;

        if (c == 0) {
            tok = new Token(TokenType.EOF, pos);
        } else if (c == '\'') {
            tok = charLit(pos);
        } else if (c == '"'
                || ((c == 'c' || c == 'r') && peekNext() == '"')
                || (c == 'c' && peekNext() == 'r' && peekThird() == '"')) {
            tok = string(c, pos);
        } else if (c == '_' && Character.isDigit(peekNext())) {
            throw lexicalError("An identifier cannot start with an underscore followed by a digit.");
        } else if (c == '_' || UCharacter.hasBinaryProperty(c, UProperty.XID_START)) {
            // Strict UAX #31 check for identifier start using ICU4J
            tok = letterOrUnderscore(pos);
        } else if (c == '.' && isDecimalDigit(peekNext())) {
            tok = digit(c, pos);
        } else if (Character.isDigit(c)) {
            tok = digit(c, pos);
        } else {
            tok = symbol(c, pos);
        }

        Position span = (tok.type() == TokenType.EOF)
                ? new Position(startRow, startCol, startRow, startCol)
                : new Position(startRow, startCol, row, col);
        Token finalTok = new Token(tok.type(), tok.lexeme(), span);

        if (!pendingDocs.isEmpty()) {
            if (finalTok.type() != TokenType.EOF
                    && finalTok.type() != TokenType.CLOSE_BRACE
                    && finalTok.type() != TokenType.SEMICOLON) {
                leadingDocsByToken.put(finalTok, List.copyOf(pendingDocs));
            }
            pendingDocs.clear();
        }
        return finalTok;
    }

    private Token symbol(int c, Position pos) throws LexicalException {
        switch (c) {
            case '+' -> {
                advance();
                return switch (peek()) {
                    case '+' -> {
                        advance();
                        yield new Token(TokenType.INC, pos);
                    }
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.PLUS_EQ, pos);
                    }
                    default -> new Token(TokenType.PLUS, pos);
                };
            }
            case '-' -> {
                advance();
                return switch (peek()) {
                    case '>' -> {
                        advance();
                        yield new Token(TokenType.ARROW, pos);
                    }
                    case '-' -> {
                        advance();
                        yield new Token(TokenType.DEC, pos);
                    }
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.DASH_EQ, pos);
                    }
                    default -> new Token(TokenType.DASH, pos);
                };
            }
            case '*' -> {
                advance();
                if (match('=')) {
                    return new Token(TokenType.STAR_EQ, pos);
                }
                return new Token(TokenType.STAR, pos);
            }
            case '/' -> {
                advance();
                if (match('=')) {
                    return new Token(TokenType.SLASH_EQ, pos);
                }
                return new Token(TokenType.SLASH, pos);
            }
            case '%' -> {
                advance();
                if (match('=')) {
                    return new Token(TokenType.PERCENT_EQ, pos);
                }
                return new Token(TokenType.PERCENT, pos);
            }
            case '(' -> {
                advance();
                return new Token(TokenType.OPEN_PAREN, pos);
            }
            case ')' -> {
                advance();
                return new Token(TokenType.CLOSE_PAREN, pos);
            }
            case '[' -> {
                advance();
                return new Token(TokenType.OPEN_BRACKET, pos);
            }
            case ']' -> {
                advance();
                return new Token(TokenType.CLOSE_BRACKET, pos);
            }
            case '{' -> {
                advance();
                if (!interpStack.isEmpty()) {
                    interpStack.peek().braceDepth++;
                }
                return new Token(TokenType.OPEN_BRACE, pos);
            }
            case '}' -> {
                if (!interpStack.isEmpty()) {
                    InterpFrame frame = interpStack.peek();
                    if (frame.braceDepth > 0) {
                        frame.braceDepth--;
                        advance();
                        return new Token(TokenType.CLOSE_BRACE, pos);
                    }
                    return resumeInterpolatedString(pos);
                }
                advance();
                return new Token(TokenType.CLOSE_BRACE, pos);
            }
            case '.' -> {
                advance();
                if (match('.')) {
                    if (match('.')) {
                        return new Token(TokenType.ELLIPSIS, pos);
                    }
                    return new Token(TokenType.DOT_DOT, pos);
                }
                return new Token(TokenType.DOT, pos);
            }
            case ',' -> {
                advance();
                return new Token(TokenType.COMMA, pos);
            }
            case ':' -> {
                advance();
                if (match(':')) {
                    return new Token(TokenType.DOUBLE_COLON, pos);
                }
                return new Token(TokenType.COLON, pos);
            }
            case ';' -> {
                advance();
                return new Token(TokenType.SEMICOLON, pos);
            }
            case '=' -> {
                advance();
                return switch (peek()) {
                    case '=' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.STRICT_EQ, pos);
                        }
                        yield new Token(TokenType.EQ, pos);
                    }
                    case '>' -> {
                        advance();
                        yield new Token(TokenType.THICK_ARROW, pos);
                    }
                    default -> new Token(TokenType.ASSIGN, pos);
                };
            }
            case '!' -> {
                advance();
                return switch (peek()) {
                    case '!' -> {
                        advance();
                        yield new Token(TokenType.DOUBLE_BANG, pos);
                    }
                    case '=' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.STRICT_DIFF, pos);
                        }
                        yield new Token(TokenType.DIFF, pos);
                    }
                    default -> new Token(TokenType.BANG, pos);
                };
            }
            case '?' -> {
                advance();
                return switch (peek()) {
                    case '?' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.DOUBLE_QUESTION_EQ, pos);
                        }
                        yield new Token(TokenType.DOUBLE_QUESTION, pos);
                    }
                    case '.' -> {
                        advance();
                        yield new Token(TokenType.QUESTION_DOT, pos);
                    }
                    default -> new Token(TokenType.QUESTION, pos);
                };
            }
            case '<' -> {
                advance();
                return switch (peek()) {
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.LE, pos);
                    }
                    case '<' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.BIT_LSHIFT_EQ, pos);
                        }
                        yield new Token(TokenType.BIT_LSHIFT, pos);
                    }
                    default -> new Token(TokenType.LT, pos);
                };
            }
            case '>' -> {
                advance();
                return switch (peek()) {
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.GE, pos);
                    }
                    case '>' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.BIT_RSHIFT_EQ, pos);
                        }
                        yield new Token(TokenType.BIT_RSHIFT, pos);
                    }
                    default -> new Token(TokenType.GT, pos);
                };
            }
            case '&' -> {
                advance();
                return switch (peek()) {
                    case '&' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.AND_EQ, pos);
                        }
                        yield new Token(TokenType.AND, pos);
                    }
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.AMPERSAND_EQ, pos);
                    }
                    default -> new Token(TokenType.AMPERSAND, pos);
                };
            }
            case '|' -> {
                advance();
                return switch (peek()) {
                    case '|' -> {
                        advance();
                        if (match('=')) {
                            yield new Token(TokenType.OR_EQ, pos);
                        }
                        yield new Token(TokenType.OR, pos);
                    }
                    case '>' -> {
                        advance();
                        yield new Token(TokenType.PIPE, pos);
                    }
                    case '=' -> {
                        advance();
                        yield new Token(TokenType.BAR_EQ, pos);
                    }
                    default -> new Token(TokenType.BAR, pos);
                };
            }
            case '^' -> {
                advance();
                if (match('=')) {
                    return new Token(TokenType.XOR_EQ, pos);
                }
                return new Token(TokenType.XOR, pos);
            }
            case '~' -> {
                advance();
                if (match('=')) {
                    return new Token(TokenType.NOT_EQ, pos);
                }
                return new Token(TokenType.BIT_NOT, pos);
            }
            case '@' -> {
                advance();
                return new Token(TokenType.AT, pos);
            }
            default -> {
                return new Token(TokenType.UNKNOWN, Character.toString(advance()), pos);
            }
        }
    }

    private Token charLit(Position pos) throws LexicalException {
        StringBuilder sb = new StringBuilder();
        TokenType type = TokenType.CHAR_LIT;

        // Opening quote
        sb.appendCodePoint(advance());

        int c = peek();

        if (c == 0 || c == '\n' || c == '\r') {
            throw lexicalError("Char literal not closed.");
        }

        if (c == '\'') {
            throw lexicalError("Empty char literal.");
        }

        if (c == '\\') {
            sb.appendCodePoint(advance());

            int escape = peek();

            if (escape == 0 || escape == '\n' || escape == '\r') {
                throw lexicalError("Incomplete escape sequence in char literal.");
            }

            // Unicode escape: \\u..., \\u{...}, or \\UXXXXXXXX
            if (escape == 'u') {
                type = TokenType.CHAR_UNICODE_LIT;
                sb.appendCodePoint(advance());

                boolean braced = (peek() == '{');
                if (braced) {
                    sb.appendCodePoint(advance());
                }

                int hexCount = 0;
                while (isHexDigit(peek()) && hexCount < 8) {
                    sb.appendCodePoint(advance());
                    hexCount++;
                }

                if (hexCount == 0) {
                    throw lexicalError("Empty Unicode escape sequence.");
                }

                if (isHexDigit(peek())) {
                    throw lexicalError("Unicode escape sequence cannot exceed 8 hexadecimal digits.");
                }

                if (braced) {
                    if (peek() != '}') {
                        throw lexicalError("Expected '}' to close Unicode escape sequence.");
                    }
                    sb.appendCodePoint(advance());
                }
            } else if (escape == 'U') {
                type = TokenType.CHAR_UNICODE_LIT;
                sb.appendCodePoint(advance());

                int hexCount = 0;
                while (isHexDigit(peek()) && hexCount < 8) {
                    sb.appendCodePoint(advance());
                    hexCount++;
                }

                if (hexCount != 8) {
                    throw lexicalError("Expected 8 hexadecimal digits after '\\U' in char literal.");
                }
            } else {
                // Common escape sequence like \n, \t, \\, \', \0
                sb.appendCodePoint(advance());
            }
        } else {
            // Any single character or supplementary code point
            sb.appendCodePoint(advance());
        }

        // Closing quote required
        if (peek() != '\'') {
            throw lexicalError("Char literal not closed or contains multiple characters.");
        }

        sb.appendCodePoint(advance());

        return new Token(type, sb.toString(), pos);
    }

    private Token string(int c, Position pos) throws LexicalException {
        StringBuilder sb = new StringBuilder();
        boolean isRaw = false;
        boolean isCString = false;

        // Capture prefix: 'cr' (raw C string), 'c' (null-terminated C string), or 'r' (raw string)
        if (c == 'c' && peekNext() == 'r' && peekThird() == '"') {
            isRaw = true;
            isCString = true;
            sb.appendCodePoint(advance()); // 'c'
            sb.appendCodePoint(advance()); // 'r'
        } else if (c == 'c') {
            isCString = true;
            sb.appendCodePoint(advance()); // 'c'
        } else if (c == 'r') {
            isRaw = true;
            sb.appendCodePoint(advance()); // 'r'
        }

        boolean allowInterpolation = !isRaw && !isCString;

        // Check if a multiline text block (""") follows
        if (peek() == '"' && peekNext() == '"' && peekThird() == '"') {
            sb.appendCodePoint(advance());
            sb.appendCodePoint(advance());
            sb.appendCodePoint(advance());
            return scanStringBody(sb, pos, true, isRaw, allowInterpolation, false);
        }

        // Normal single-line string
        sb.appendCodePoint(advance());
        return scanStringBody(sb, pos, false, isRaw, allowInterpolation, false);
    }

    private Token resumeInterpolatedString(Position pos) throws LexicalException {
        InterpFrame frame = interpStack.peek();
        StringBuilder sb = new StringBuilder();
        sb.appendCodePoint(advance()); // consume '}'
        return scanStringBody(sb, pos, frame.multiline, false, true, true);
    }

    private Token scanStringBody(
            StringBuilder sb,
            Position pos,
            boolean multiline,
            boolean isRaw,
            boolean allowInterpolation,
            boolean resuming
    ) throws LexicalException {
        while (true) {
            int p = peek();
            if (p == 0) {
                throw lexicalErrorAt(pos, multiline ? "multiline string literal not closed." : "string literal not closed.");
            }

            if (multiline) {
                if (p == '"' && peekNext() == '"' && peekThird() == '"') {
                    sb.appendCodePoint(advance());
                    sb.appendCodePoint(advance());
                    sb.appendCodePoint(advance());
                    if (resuming) {
                        interpStack.pop();
                        return new Token(TokenType.STRING_INTERP_END, sb.toString(), pos);
                    }
                    return new Token(TokenType.STRING_LIT, sb.toString(), pos);
                }
            } else {
                if (p == '"') {
                    sb.appendCodePoint(advance());
                    if (resuming) {
                        interpStack.pop();
                        return new Token(TokenType.STRING_INTERP_END, sb.toString(), pos);
                    }
                    return new Token(TokenType.STRING_LIT, sb.toString(), pos);
                }
            }

            if (!isRaw && p == '\\') {
                if (allowInterpolation && peekNext() == '{') {
                    sb.appendCodePoint(advance()); // '\\'
                    sb.appendCodePoint(advance()); // '{'
                    if (!resuming) {
                        interpStack.push(new InterpFrame(multiline));
                        return new Token(TokenType.STRING_INTERP_START, sb.toString(), pos);
                    }
                    return new Token(TokenType.STRING_INTERP_MID, sb.toString(), pos);
                }
                sb.appendCodePoint(advance());
                if (peek() == 0) {
                    throw lexicalErrorAt(pos, multiline ? "multiline string literal not closed." : "string literal not closed.");
                }
            }

            sb.appendCodePoint(advance());
        }
    }

    private Token letterOrUnderscore(Position pos) {
        StringBuilder sb = new StringBuilder();

        while (true) {
            int c = peek();
            if (c == '_') {
                sb.appendCodePoint(advance());
                continue;
            }

            // Strict UAX #31 check for identifier continuation using ICU4J
            if (c != 0 && UCharacter.hasBinaryProperty(c, UProperty.XID_CONTINUE)) {
                sb.appendCodePoint(advance());
                continue;
            }

            break;
        }

        String lexeme = sb.toString();
        TokenType type = TokenType.fromLexeme(lexeme);
        return new Token(type, lexeme, pos);
    }

    private Token digit(int c, Position pos) throws LexicalException {
        StringBuilder sb = new StringBuilder();
        TokenType type = TokenType.INT_LIT;

        // Float started with dot: .123, .5f
        if (c == '.') {
            sb.appendCodePoint(advance());
            type = TokenType.FLOAT_LIT;
            consumeDigits(sb, Lexer::isDecimalDigit, "decimal fraction", false);

            consumeDecimalExponent(sb);

            consumeNumericSuffix(sb, true, true, "decimal");
            return new Token(type, sb.toString(), pos);
        }

        // Literals starting with zero: hex, binary, octal or decimal.
        if (c == '0') {
            sb.appendCodePoint(advance());
            int p = peek();

            // Hexadecimal: 0x1A, 0xFFu8, 0x1.Ap10f
            if (p == 'x' || p == 'X') {
                sb.appendCodePoint(advance());
                type = TokenType.INT_HEX_LIT;

                consumeDigits(sb, Lexer::isHexDigit, "hexadecimal", false);

                if (peek() == '.' && isHexDigit(peekNext())) {
                    type = TokenType.FLOAT_HEX_LIT;
                    sb.appendCodePoint(advance());
                    consumeDigits(sb, Lexer::isHexDigit, "hexadecimal fraction", false);
                }

                if (peek() == 'p' || peek() == 'P') {
                    type = TokenType.FLOAT_HEX_LIT;
                    sb.appendCodePoint(advance());

                    if (peek() == '+' || peek() == '-') {
                        sb.appendCodePoint(advance());
                    }

                    consumeDigits(sb, Lexer::isDecimalDigit, "hexadecimal exponent", false);
                }

                boolean isHexFloat = (type == TokenType.FLOAT_HEX_LIT);
                consumeNumericSuffix(sb, isHexFloat, isHexFloat, "hexadecimal");
                return new Token(type, sb.toString(), pos);
            }

            // Binary: 0b1010, 0b1010u8
            if (p == 'b' || p == 'B') {
                sb.appendCodePoint(advance());
                type = TokenType.INT_BIN_LIT;

                consumeDigits(sb, Lexer::isBinaryDigit, "binary", false);
                consumeNumericSuffix(sb, false, false, "binary");

                return new Token(type, sb.toString(), pos);
            }

            // Octal: 0123, 01_23, 077u
            if (Character.isDigit(p) || p == '_') {
                type = TokenType.INT_OCTAL_LIT;

                consumeDigits(sb, Lexer::isOctalDigit, "octal", true);
                consumeNumericSuffix(sb, false, false, "octal");

                return new Token(type, sb.toString(), pos);
            }
        } else {
            // Non-zero decimal integer part.
            sb.appendCodePoint(advance());
            consumeDigits(sb, Lexer::isDecimalDigit, "decimal", true);
        }

        // Decimal fractional part: 123.45 (requires a digit after '.', allowing 3.hashCode() and 0..2)
        if (peek() == '.' && isDecimalDigit(peekNext())) {
            type = TokenType.FLOAT_LIT;
            sb.appendCodePoint(advance());
            consumeDigits(sb, Lexer::isDecimalDigit, "decimal fraction", false);
        }

        // Decimal exponent: 123e10, 1.2E-3
        if (peek() == 'e' || peek() == 'E') {
            type = TokenType.FLOAT_LIT;
            consumeDecimalExponent(sb);
        }

        boolean isFloat = (type == TokenType.FLOAT_LIT);
        boolean suffixIsFloat = consumeNumericSuffix(sb, isFloat, true, "decimal");
        if (suffixIsFloat) {
            type = TokenType.FLOAT_LIT;
        }
        return new Token(type, sb.toString(), pos);
    }

    private void consumeDigits(StringBuilder sb, IntPredicate validDigit, String baseName, boolean previousDigit) throws LexicalException {
        int digitCount = 0;

        while (true) {
            int c = peek();

            if (validDigit.test(c)) {
                sb.appendCodePoint(advance());
                digitCount++;
                previousDigit = true;
                continue;
            }

            if (c == '_') {
                if (!previousDigit || !validDigit.test(peekNext())) {
                    throw lexicalError("Invalid underscore in " + baseName + " literal.");
                }

                sb.appendCodePoint(advance());
                previousDigit = false;
                continue;
            }

            break;
        }

        if (digitCount == 0 && !previousDigit) {
            throw lexicalError("Missing digits in " + baseName + " literal.");
        }
    }

    private void consumeDecimalExponent(StringBuilder sb) throws LexicalException {
        if (peek() != 'e' && peek() != 'E') {
            return;
        }

        sb.appendCodePoint(advance());

        if (peek() == '+' || peek() == '-') {
            sb.appendCodePoint(advance());
        }

        consumeDigits(sb, Lexer::isDecimalDigit, "decimal exponent", false);
    }

    private boolean consumeNumericSuffix(
            StringBuilder sb,
            boolean isFloatLiteral,
            boolean allowFloatSuffix,
            String baseName
    ) throws LexicalException {
        int c = peek();
        if (c == 0 || (!UCharacter.hasBinaryProperty(c, UProperty.XID_CONTINUE) && c != '_')) {
            return false;
        }

        if (c == '_' || isDecimalDigit(c)) {
            throw lexicalError("Invalid character '" + Character.toString(c) + "' in " + baseName + " literal.");
        }

        Position suffixPos = new Position(row, col);
        StringBuilder suffix = new StringBuilder();
        while (true) {
            int ch = peek();
            if (ch != 0 && (UCharacter.hasBinaryProperty(ch, UProperty.XID_CONTINUE) || ch == '_')) {
                suffix.appendCodePoint(advance());
            } else {
                break;
            }
        }

        String raw = suffix.toString();
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        boolean isFloatSuf = isFloatSuffix(lower);
        boolean isIntSuf = isIntSuffix(lower);

        if (isFloatLiteral) {
            if (!isFloatSuf) {
                throw lexicalErrorAt(suffixPos, "Invalid floating-point suffix '" + raw + "' in " + baseName + " literal.");
            }
            sb.append(raw);
            return true;
        }

        if (isIntSuf) {
            sb.append(raw);
            return false;
        }
        if (allowFloatSuffix && isFloatSuf) {
            sb.append(raw);
            return true;
        }

        throw lexicalErrorAt(suffixPos, "Invalid suffix '" + raw + "' in " + baseName + " literal.");
    }

    private static boolean isIntSuffix(String lower) {
        return switch (lower) {
            case "b", "i8", "ub", "u8",
                 "s", "i16", "us", "u16",
                 "i", "i32", "u", "ui", "u32",
                 "l", "i64", "ul", "u64",
                 "c", "i128", "uc", "u128" -> true;
            default -> false;
        };
    }

    private static boolean isFloatSuffix(String lower) {
        return switch (lower) {
            case "h", "f16", "bh", "bf16",
                 "f", "f32", "d", "f64",
                 "m", "f128" -> true;
            default -> false;
        };
    }

    private LexicalException lexicalError(String message) {
        return new LexicalException("Lexical error on row " + row + ", column " + col + ": " + message);
    }

    private LexicalException lexicalErrorAt(Position pos, String message) {
        return new LexicalException("Lexical error on row " + pos.row() + ", column " + pos.col() + ": " + message);
    }

    private static boolean isDecimalDigit(int c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isOctalDigit(int c) {
        return c >= '0' && c <= '7';
    }

    private static boolean isBinaryDigit(int c) {
        return c == '0' || c == '1';
    }

    private static boolean isHexDigit(int c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    @Override
    public void close() throws Exception {
        reader.close();
    }

}