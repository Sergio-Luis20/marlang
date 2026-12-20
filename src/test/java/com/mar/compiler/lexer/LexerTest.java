package com.mar.compiler.lexer;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Slf4j
class LexerTest {

    static List<Token> parse(String src) throws LexicalException {
        try (Lexer lexer = new Lexer(src)) {
            return lexer.getTokens();
        } catch (LexicalException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static void testSingleToken(String src, TokenType expectedType) throws LexicalException {
        testSingleToken(src, expectedType, src);
    }

    static void testSingleToken(String src, TokenType expectedType, String expectedLexeme) throws LexicalException {
        List<Token> tokens = parse(src);

        assertEquals(2, tokens.size());

        Token literal = tokens.getFirst();

        assertEquals(expectedType, literal.type());
        assertEquals(expectedLexeme, literal.lexeme());

        assertEquals(1, literal.pos().row());
        assertEquals(1, literal.pos().col());

        assertEquals(TokenType.EOF, tokens.get(1).type());
        assertEquals(TokenType.EOF.lexeme, tokens.get(1).lexeme());
    }

    @Test
    @DisplayName("Test output size and correctness of theirs")
    void test1() throws LexicalException {
        List<Token> tokens = parse("import struct class if is sizeof");

        assertEquals(7, tokens.size());

        assertEquals(TokenType.KW_IMPORT, tokens.get(0).type());
        assertEquals(TokenType.KW_STRUCT, tokens.get(1).type());
        assertEquals(TokenType.KW_CLASS, tokens.get(2).type());
        assertEquals(TokenType.KW_IF, tokens.get(3).type());
        assertEquals(TokenType.KW_IS, tokens.get(4).type());
        assertEquals(TokenType.KW_SIZEOF, tokens.get(5).type());

        assertEquals(TokenType.EOF, tokens.getLast().type());
    }

    @Test
    @DisplayName("Verify row and column tracking across multiple lines")
    void tokenPositions() throws LexicalException {
        String src = "int\nx = 10;";
        List<Token> tokens = parse(src);

        // 'int' at row 1, col 1
        assertEquals(1, tokens.get(0).pos().row());
        assertEquals(1, tokens.get(0).pos().col());

        // 'x' at row 2, col 1
        assertEquals(2, tokens.get(1).pos().row());
        assertEquals(1, tokens.get(1).pos().col());

        // '=' at row 2, col 3
        assertEquals(2, tokens.get(2).pos().row());
        assertEquals(3, tokens.get(2).pos().col());

        // '10' at row 2, col 5
        assertEquals(2, tokens.get(3).pos().row());
        assertEquals(5, tokens.get(3).pos().col());

        // ';' at row 2, col 7
        assertEquals(2, tokens.get(4).pos().row());
        assertEquals(7, tokens.get(4).pos().col());
    }

    @Test
    @DisplayName("Unsupported symbols should produce UNKNOWN token")
    void unknownSymbols() throws LexicalException {
        List<Token> tokens = parse("# $");

        assertEquals(TokenType.UNKNOWN, tokens.get(0).type());
        assertEquals("#", tokens.get(0).lexeme());

        assertEquals(TokenType.UNKNOWN, tokens.get(1).type());
        assertEquals("$", tokens.get(1).lexeme());
    }

    @Test
    @DisplayName("All TokenTypes with lexemes should be recognized")
    void allTokensWithLexemes() throws LexicalException {
        List<TokenType> types = Arrays.stream(TokenType.values())
                .filter(type -> type.lexeme != null && type != TokenType.EOF)
                .collect(Collectors.toCollection(ArrayList::new));
        String src = String.join(" ", types.stream().map(type -> type.lexeme).toList());
        List<Token> tokens = parse(src);

        int size = types.size();
        assertEquals(size + 1, tokens.size()); // EOF at end

        for (int i = 0; i < size; i++) {
            assertEquals(types.get(i), tokens.get(i).type());
            assertEquals(types.get(i).lexeme, tokens.get(i).lexeme());
        }

        assertEquals(TokenType.EOF, tokens.getLast().type());
    }

    @Test
    @DisplayName("Removed prefix 'p' and removed keywords 'piece'/'rune' should behave as identifiers")
    void removedPrefixesAndKeywords() throws LexicalException {
        List<Token> tokens = parse("p\"hi\" piece rune");

        assertEquals(TokenType.IDENTIFIER, tokens.get(0).type());
        assertEquals("p", tokens.get(0).lexeme());
        assertEquals(TokenType.STRING_LIT, tokens.get(1).type());
        assertEquals("\"hi\"", tokens.get(1).lexeme());

        assertEquals(TokenType.IDENTIFIER, tokens.get(2).type());
        assertEquals("piece", tokens.get(2).lexeme());
        assertEquals(TokenType.IDENTIFIER, tokens.get(3).type());
        assertEquals("rune", tokens.get(3).lexeme());
        assertEquals(TokenType.EOF, tokens.get(4).type());
    }

    @Test
    @DisplayName("Range operator '..' should not be swallowed by decimal or hex float scanning")
    void rangeOperatorAndDots() throws LexicalException {
        List<Token> decRange = parse("0..2");
        assertEquals(TokenType.INT_LIT, decRange.get(0).type());
        assertEquals("0", decRange.get(0).lexeme());
        assertEquals(TokenType.DOT_DOT, decRange.get(1).type());
        assertEquals(TokenType.INT_LIT, decRange.get(2).type());
        assertEquals("2", decRange.get(2).lexeme());

        List<Token> hexRange = parse("0x1..0x5");
        assertEquals(TokenType.INT_HEX_LIT, hexRange.get(0).type());
        assertEquals("0x1", hexRange.get(0).lexeme());
        assertEquals(TokenType.DOT_DOT, hexRange.get(1).type());
        assertEquals(TokenType.INT_HEX_LIT, hexRange.get(2).type());
        assertEquals("0x5", hexRange.get(2).lexeme());

        List<Token> dots = parse(". .. ...");
        assertEquals(TokenType.DOT, dots.get(0).type());
        assertEquals(TokenType.DOT_DOT, dots.get(1).type());
        assertEquals(TokenType.ELLIPSIS, dots.get(2).type());
    }

    @Nested
    class UnicodeIdentifiers {

        @Test
        @DisplayName("Identifiers with accented characters and non-Latin scripts")
        void internationalIdentifiers() throws LexicalException {
            List<Token> tokens = parse("int café = 5;");

            assertEquals(TokenType.KW_INT, tokens.get(0).type());
            assertEquals(TokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals("café", tokens.get(1).lexeme());
            assertEquals(TokenType.ASSIGN, tokens.get(2).type());
            assertEquals(TokenType.INT_LIT, tokens.get(3).type());
            assertEquals("5", tokens.get(3).lexeme());
            assertEquals(TokenType.SEMICOLON, tokens.get(4).type());
        }

        @Test
        @DisplayName("Identifiers with CJK and Cyrillic scripts (exotic unicode chars)")
        void exoticUnicodeIdentifiers() throws LexicalException {
            // Testing Japanese (Kanji) and Cyrillic variable names
            List<Token> tokens = parse("int 変数 = 10; string перем = \"test\";");

            assertEquals(TokenType.KW_INT, tokens.get(0).type());
            assertEquals(TokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals("変数", tokens.get(1).lexeme());
            assertEquals(TokenType.ASSIGN, tokens.get(2).type());
            assertEquals(TokenType.INT_LIT, tokens.get(3).type());
            assertEquals("10", tokens.get(3).lexeme());
            assertEquals(TokenType.SEMICOLON, tokens.get(4).type());

            assertEquals(TokenType.KW_STRING, tokens.get(5).type());
            assertEquals(TokenType.IDENTIFIER, tokens.get(6).type());
            assertEquals("перем", tokens.get(6).lexeme());
            assertEquals(TokenType.ASSIGN, tokens.get(7).type());
            assertEquals(TokenType.STRING_LIT, tokens.get(8).type());
            assertEquals("\"test\"", tokens.get(8).lexeme());
            assertEquals(TokenType.SEMICOLON, tokens.get(9).type());
        }

        @Test
        @DisplayName("Identifiers starting with supplementary Unicode characters (surrogate pairs)")
        void supplementaryPlaneIdentifiers() throws LexicalException {
            // Using Phoenician letter '𐤀' (U+10900) which is outside the BMP and requires a surrogate pair
            String src = "int 𐤀var = 42;";
            List<Token> tokens = parse(src);

            assertEquals(TokenType.KW_INT, tokens.get(0).type());
            assertEquals(TokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals("𐤀var", tokens.get(1).lexeme());
            assertEquals(TokenType.ASSIGN, tokens.get(2).type());
            assertEquals(TokenType.INT_LIT, tokens.get(3).type());
            assertEquals("42", tokens.get(3).lexeme());
            assertEquals(TokenType.SEMICOLON, tokens.get(4).type());
        }

        @Test
        @DisplayName("Identifiers containing supplementary Unicode characters in the middle")
        void supplementaryPlaneInsideIdentifier() throws LexicalException {
            // Using Deseret small letter long i '𐐹' (U+10439) inside the identifier
            String src = "var test𐐹 = 100;";
            List<Token> tokens = parse(src);

            assertEquals(TokenType.KW_VAR, tokens.get(0).type());
            assertEquals(TokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals("test𐐹", tokens.get(1).lexeme());
            assertEquals(TokenType.ASSIGN, tokens.get(2).type());
            assertEquals(TokenType.INT_LIT, tokens.get(3).type());
            assertEquals("100", tokens.get(3).lexeme());
            assertEquals(TokenType.SEMICOLON, tokens.get(4).type());
        }

        @Test
        @DisplayName("Identifier starting with underscore followed by digit should throw lexical exception")
        void underscoreFollowedByDigit() {
            assertThrows(LexicalException.class, () -> parse("_123var"));
            assertThrows(LexicalException.class, () -> parse("_0"));
        }

        @Test
        @DisplayName("Identifier containing invalid symbols should split correctly into tokens")
        void invalidSymbolsInIdentifier() throws LexicalException {
            // "var#name" should be split into identifier "variable", unknown "#", and identifier "name"
            List<Token> tokens = parse("variable#name");

            assertEquals(TokenType.IDENTIFIER, tokens.get(0).type());
            assertEquals("variable", tokens.get(0).lexeme());

            assertEquals(TokenType.UNKNOWN, tokens.get(1).type());
            assertEquals("#", tokens.get(1).lexeme());

            assertEquals(TokenType.IDENTIFIER, tokens.get(2).type());
            assertEquals("name", tokens.get(2).lexeme());

            assertEquals(TokenType.EOF, tokens.get(3).type());
        }

        @Test
        @DisplayName("Emojis and unsupported symbols should not be valid identifier starts under UAX #31")
        void uax31IdentifierRestrictions() throws LexicalException {
            // Emojis are symbols (So), not valid XID_Start under UAX #31 rules
            List<Token> tokens = parse("😀variable");

            assertEquals(TokenType.UNKNOWN, tokens.get(0).type());
            assertEquals("😀", tokens.get(0).lexeme());

            assertEquals(TokenType.IDENTIFIER, tokens.get(1).type());
            assertEquals("variable", tokens.get(1).lexeme());
        }

    }

    @Nested
    class Comments {

        @Test
        @DisplayName("Single line and multi-line comments should be ignored")
        void ignoreComments() throws LexicalException {
            String src = """
                // Single line comment
                123
                /* Multi-line
                   comment */
                456
                """;
            List<Token> tokens = parse(src);

            assertEquals(3, tokens.size()); // 123, 456, EOF
            assertEquals(TokenType.INT_LIT, tokens.get(0).type());
            assertEquals("123", tokens.get(0).lexeme());
            assertEquals(TokenType.INT_LIT, tokens.get(1).type());
            assertEquals("456", tokens.get(1).lexeme());
        }

        @Test
        @DisplayName("Unclosed multi-line comment should throw lexical exception")
        void unclosedBlockComment() {
            String invalidSrc = "/* Unclosed comment";
            assertThrows(LexicalException.class, () -> parse(invalidSrc));
        }

    }

    @Nested
    class IntegerLiterals {

        @Test
        @DisplayName("Simple integer literal")
        void simpleLiteral() throws LexicalException {
            testSingleToken("123456789", TokenType.INT_LIT);
        }

        @Test
        @DisplayName("Negative integer literal should return 3 tokens: ['-', 'literal', 'eof']")
        void negativeLiteral() throws LexicalException {
            String negativeLiteral = "-987654321";
            List<Token> negativeLiteralTokens = parse(negativeLiteral);

            assertEquals(3, negativeLiteralTokens.size());

            Token dash = negativeLiteralTokens.get(0);
            Token literal = negativeLiteralTokens.get(1);

            assertEquals(TokenType.DASH, dash.type());
            assertEquals(TokenType.INT_LIT, literal.type());
            assertEquals(negativeLiteral.substring(1), literal.lexeme());
            assertEquals(TokenType.EOF, negativeLiteralTokens.get(2).type());
        }

        @Test
        @DisplayName("Integer literal with underscores between")
        void underscoresBetween() throws LexicalException {
            testSingleToken("123_456_789", TokenType.INT_LIT);
        }

        @Test
        @DisplayName("Big integer literal")
        void bigIntegerLiteral() throws LexicalException {
            testSingleToken("12345678910111213141516171819202122232425262728293031323334353637383940", TokenType.INT_LIT);
        }

        @Test
        @DisplayName("Integer hexadecimal literal")
        void hexLiteral() throws LexicalException {
            testSingleToken("0x8f4e63b984a50cd127", TokenType.INT_HEX_LIT);
        }

        @Test
        @DisplayName("Integer hexadecimal literal with underscores between")
        void hexLiteralWithUnderscores() throws LexicalException {
            testSingleToken("0x8f4e6_3b98_4a50c_d127", TokenType.INT_HEX_LIT);
        }

        @Test
        @DisplayName("Integer binary literal")
        void binaryLiteral() throws LexicalException {
            testSingleToken("0b11010010101111010001", TokenType.INT_BIN_LIT);
        }

        @Test
        @DisplayName("Integer binary literal with underscores between")
        void binaryLiteralWithUnderscores() throws LexicalException {
            testSingleToken("0b110100_1010_11110100_01", TokenType.INT_BIN_LIT);
        }

        @Test
        @DisplayName("Integer octal literal")
        void octalLiteral() throws LexicalException {
            testSingleToken("0571345214", TokenType.INT_OCTAL_LIT);
        }

        @Test
        @DisplayName("Integer octal literal with underscores between")
        void octalLiteralWithUnderscores() throws LexicalException {
            testSingleToken("05713_4_5214", TokenType.INT_OCTAL_LIT);
        }

        @Test
        @DisplayName("Should deny integer literal with underscores before or after the literal, and one right after the other")
        void denyUnderscoresBeforeOrAfter() {
            String before = "_123";
            String after = "123_";
            String rightAfter = "123__456";

            assertThrows(LexicalException.class, () -> parse(before));
            assertThrows(LexicalException.class, () -> parse(after));
            assertThrows(LexicalException.class, () -> parse(rightAfter));
        }

        @Test
        @DisplayName("Should fail on literals with invalid base characters")
        void invalidBaseCharacters() {
            String invalidSimple = "123x";
            String invalidHex = "0x123g";
            String invalidBin = "0b102";
            String invalidOctal = "012345678";

            assertThrows(LexicalException.class, () -> parse(invalidSimple));
            assertThrows(LexicalException.class, () -> parse(invalidHex));
            assertThrows(LexicalException.class, () -> parse(invalidBin));
            assertThrows(LexicalException.class, () -> parse(invalidOctal));
        }

    }

    @Nested
    class FloatingPointLiterals {

        @Test
        @DisplayName("Simple decimal literal")
        void simpleDecimal() throws LexicalException {
            testSingleToken("123.456", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Decimal without integer part")
        void decimalWithoutIntegerPart() throws LexicalException {
            testSingleToken(".123", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Decimal without fractional part")
        void decimalWithoutFractionalPart() throws LexicalException {
            List<Token> tokens = parse("123.");

            assertEquals(3, tokens.size());

            assertEquals(TokenType.INT_LIT, tokens.getFirst().type());
            assertEquals("123", tokens.getFirst().lexeme());

            assertEquals(TokenType.DOT, tokens.get(1).type());
            assertEquals(TokenType.EOF, tokens.get(2).type());
        }

        @Test
        @DisplayName("Float with exponent")
        void decimalWithExponent() throws LexicalException {
            testSingleToken("123.456e10", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Float with negative exponent")
        void decimalWithNegativeExponent() throws LexicalException {
            testSingleToken("123.456e-10", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Float with positive exponent")
        void decimalWithPositiveExponent() throws LexicalException {
            testSingleToken("123.456E+10", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Integer floating with exponent")
        void integerWithExponent() throws LexicalException {
            testSingleToken("123e10", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Float with underscores")
        void decimalWithUnderscores() throws LexicalException {
            testSingleToken("123_456.789_012", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Float exponent with underscores")
        void decimalExponentWithUnderscores() throws LexicalException {
            testSingleToken("1.25e1_000", TokenType.FLOAT_LIT);
        }

        @Test
        @DisplayName("Hexadecimal float")
        void hexadecimalFloat() throws LexicalException {
            testSingleToken("0x1.a", TokenType.FLOAT_HEX_LIT);
        }

        @Test
        @DisplayName("Hexadecimal float with exponent")
        void hexadecimalFloatWithExponent() throws LexicalException {
            testSingleToken("0x1.aP10", TokenType.FLOAT_HEX_LIT);
        }

        @Test
        @DisplayName("Hexadecimal float with negative exponent")
        void hexadecimalFloatWithNegativeExponent() throws LexicalException {
            testSingleToken("0x1.aP-10", TokenType.FLOAT_HEX_LIT);
        }

        @Test
        @DisplayName("Hexadecimal float with underscores")
        void hexadecimalFloatWithUnderscores() throws LexicalException {
            testSingleToken("0x1_a.f_0P1_0", TokenType.FLOAT_HEX_LIT);
        }

        @Test
        @DisplayName("Invalid float exponent")
        void invalidDecimalExponent() {
            assertThrows(LexicalException.class, () -> parse("1.2e"));
        }

        @Test
        @DisplayName("Invalid float exponent sign")
        void invalidDecimalExponentSign() {
            assertThrows(LexicalException.class, () -> parse("1.2e+"));
        }

        @Test
        @DisplayName("Invalid hexadecimal float exponent")
        void invalidHexadecimalExponent() {
            assertThrows(LexicalException.class, () -> parse("0x1.2p"));
        }

        @Test
        @DisplayName("Invalid hexadecimal float exponent sign")
        void invalidHexadecimalExponentSign() {
            assertThrows(LexicalException.class, () -> parse("0x1.2p-"));
        }

        @Test
        @DisplayName("Invalid float underscores")
        void invalidUnderscores() {
            assertThrows(LexicalException.class, () -> parse("1_.2"));
            assertThrows(LexicalException.class, () -> parse("1._2"));
            assertThrows(LexicalException.class, () -> parse("1.2_e3"));
            assertThrows(LexicalException.class, () -> parse("1.2e_3"));
            assertThrows(LexicalException.class, () -> parse("1.2e3_"));
        }

    }

    @Nested
    class CharLiterals {

        @Test
        @DisplayName("Simple character literal")
        void simpleCharacter() throws LexicalException {
            testSingleToken("'a'", TokenType.CHAR_LIT);
            testSingleToken("'Z'", TokenType.CHAR_LIT);
            testSingleToken("'0'", TokenType.CHAR_LIT);
            testSingleToken("' '", TokenType.CHAR_LIT);
        }

        @Test
        @DisplayName("Character literal with special characters")
        void specialCharacters() throws LexicalException {
            testSingleToken("'\\n'", TokenType.CHAR_LIT);
            testSingleToken("'\\t'", TokenType.CHAR_LIT);
            testSingleToken("'\\r'", TokenType.CHAR_LIT);
            testSingleToken("'\\\\'", TokenType.CHAR_LIT);
            testSingleToken("'\\''", TokenType.CHAR_LIT);
            testSingleToken("'\\0'", TokenType.CHAR_LIT);
        }

        @Test
        @DisplayName("Unicode character literal")
        void unicodeCharacter() throws LexicalException {
            testSingleToken("'\\u61F5'", TokenType.CHAR_UNICODE_LIT);
            testSingleToken("'\\u0041'", TokenType.CHAR_UNICODE_LIT);
            testSingleToken("'\\uA'", TokenType.CHAR_UNICODE_LIT);
            testSingleToken("'\\u12345678'", TokenType.CHAR_UNICODE_LIT);
        }

        @Test
        @DisplayName("Supplementary Unicode character literal")
        void supplementaryUnicodeCharacter() throws LexicalException {
            testSingleToken("'😀'", TokenType.CHAR_LIT);
        }

        @Test
        @DisplayName("Unicode escape with uppercase U should fail")
        void uppercaseUnicodePrefix() {
            assertThrows(LexicalException.class, () -> parse("'\\U0041'"));
        }

        @Test
        @DisplayName("Empty character literal should fail")
        void emptyCharacter() {
            assertThrows(LexicalException.class, () -> parse("''"));
        }

        @Test
        @DisplayName("Unclosed character literal should fail")
        void unclosedCharacter() {
            assertThrows(LexicalException.class, () -> parse("'a"));
            assertThrows(LexicalException.class, () -> parse("'\\n"));
        }

        @Test
        @DisplayName("Character literal with multiple characters should fail")
        void multipleCharacters() {
            assertThrows(LexicalException.class, () -> parse("'ab'"));
            assertThrows(LexicalException.class, () -> parse("'abc'"));
        }

        @Test
        @DisplayName("Unicode escape without hexadecimal digits should fail")
        void emptyUnicodeEscape() {
            assertThrows(LexicalException.class, () -> parse("'\\u'"));
        }

        @Test
        @DisplayName("Unicode escape with invalid hexadecimal digits should fail")
        void invalidUnicodeEscape() {
            assertThrows(LexicalException.class, () -> parse("'\\uG'"));
            assertThrows(LexicalException.class, () -> parse("'\\u12G4'"));
        }

        @Test
        @DisplayName("Unicode escape with more than eight hexadecimal digits should fail")
        void unicodeEscapeTooLong() {
            assertThrows(LexicalException.class, () -> parse("'\\u123456789'"));
        }

        @Test
        @DisplayName("Lone high surrogate should not swallow the following character")
        void loneHighSurrogatePreservesNextChar() throws LexicalException {
            List<Token> tokens = parse("\"\uD800a\"");
            assertEquals(2, tokens.size());
            assertEquals(TokenType.STRING_LIT, tokens.getFirst().type());
            assertEquals("\"\uD800a\"", tokens.getFirst().lexeme());
        }

    }

    @Nested
    class StringLiterals {

        @Test
        @DisplayName("Simple standard string literal")
        void simpleString() throws LexicalException {
            testSingleToken("\"hi\"", TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("Strings with supplementary characters should be supported")
        void stringWithSupplementaryCharacters() throws LexicalException {
            testSingleToken("\"hi 😀\"", TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("String literals with type prefixes (C null-terminated and raw)")
        void prefixedStrings() throws LexicalException {
            testSingleToken("c\"hi\"", TokenType.STRING_LIT);
            testSingleToken("r\"hi\"", TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("Multiline text block string literal")
        void multilineString() throws LexicalException {
            String src = "\"\"\"multiline\ntext\"\"\"";
            testSingleToken(src, TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("Prefixed multiline text block string literals")
        void prefixedMultilineStrings() throws LexicalException {
            testSingleToken("c\"\"\"multiline\ntext\"\"\"", TokenType.STRING_LIT);
            testSingleToken("r\"\"\"multiline\ntext\"\"\"", TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("String literal with interpolation syntax should be a single token")
        void stringInterpolation() throws LexicalException {
            List<Token> tokens = parse("\"hi \\{name}\"");
            assertEquals(
                    List.of(TokenType.STRING_INTERP_START, TokenType.IDENTIFIER, TokenType.STRING_INTERP_END, TokenType.EOF),
                    tokens.stream().map(Token::type).toList()
            );

            testSingleToken("c\"hello \\{user_name}, how are you?\"", TokenType.STRING_LIT);
            testSingleToken("r\"\"\"block with \\{varName}\"\"\"", TokenType.STRING_LIT);
        }

        @Test
        @DisplayName("String concatenation with plus operator")
        void stringConcatenation() throws LexicalException {
            List<Token> tokens = parse("\"hello\" + \" \" + \"world\"");

            assertEquals(6, tokens.size());
            assertEquals(TokenType.STRING_LIT, tokens.get(0).type());
            assertEquals("\"hello\"", tokens.get(0).lexeme());

            assertEquals(TokenType.PLUS, tokens.get(1).type());

            assertEquals(TokenType.STRING_LIT, tokens.get(2).type());
            assertEquals("\" \"", tokens.get(2).lexeme());

            assertEquals(TokenType.PLUS, tokens.get(3).type());

            assertEquals(TokenType.STRING_LIT, tokens.get(4).type());
            assertEquals("\"world\"", tokens.get(4).lexeme());

            assertEquals(TokenType.EOF, tokens.get(5).type());
        }

        @Test
        @DisplayName("Unclosed string or multiline text block should throw lexical exception")
        void unclosedString() {
            assertThrows(LexicalException.class, () -> parse("\"no closing text"));
            assertThrows(LexicalException.class, () -> parse("c\"unclosed c string"));
            assertThrows(LexicalException.class, () -> parse("\"\"\"unclosed multiline"));
            assertThrows(LexicalException.class, () -> parse("r\"\"\"unclosed prefixed multiline"));
        }

        @Test
        @DisplayName("Raw strings should not treat backslash as an escape character")
        void rawStringIgnoresEscapes() throws LexicalException {
            testSingleToken("r\"C:\\Users\\test\"", TokenType.STRING_LIT);
            // In a raw string, '\\' does not escape the closing quote
            testSingleToken("r\"\\\"", TokenType.STRING_LIT);
        }

    }

    @Nested
    class BooleanLiterals {

        @Test
        @DisplayName("Valid lowercase boolean literals")
        void validBooleans() throws LexicalException {
            testSingleToken("true", TokenType.BOOLEAN_LIT);
            testSingleToken("false", TokenType.BOOLEAN_LIT);
        }

        @Test
        @DisplayName("Boolean literals with uppercase or invalid forms should not be recognized as booleans")
        void invalidBooleans() throws LexicalException {
            List<Token> tokensTrue = parse("True");
            assertEquals(TokenType.IDENTIFIER, tokensTrue.getFirst().type());
            assertEquals("True", tokensTrue.getFirst().lexeme());

            List<Token> tokensFalse = parse("FALSE");
            assertEquals(TokenType.IDENTIFIER, tokensFalse.getFirst().type());
            assertEquals("FALSE", tokensFalse.getFirst().lexeme());

            List<Token> tokensMixed = parse("tRuE");
            assertEquals(TokenType.IDENTIFIER, tokensMixed.getFirst().type());
            assertEquals("tRuE", tokensMixed.getFirst().lexeme());
        }

    }

}