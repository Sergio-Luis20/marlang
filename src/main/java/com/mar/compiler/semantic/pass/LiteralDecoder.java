package com.mar.compiler.semantic.pass;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.DecodedLiteral.StringPrefix;
import com.mar.compiler.semantic.type.ErrorType;
import com.mar.compiler.semantic.type.NullType;
import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.semantic.type.SemanticType;
import com.mar.compiler.semantic.type.StringSemanticType;
import com.mar.compiler.semantic.type.TypeCompatibility;

import java.math.BigDecimal;
import java.math.BigInteger;

public final class LiteralDecoder {

    public record DecodeResult(DecodedLiteral decoded, SemanticType type) {
    }

    private LiteralDecoder() {
    }

    public static DecodeResult decode(Token token, DiagnosticBag diagnostics) {
        return switch (token.type()) {
            case INT_LIT -> decodeInt(token, 10, 0, diagnostics);
            case INT_HEX_LIT -> decodeInt(token, 16, 2, diagnostics);
            case INT_BIN_LIT -> decodeInt(token, 2, 2, diagnostics);
            case INT_OCTAL_LIT -> decodeInt(token, 8, 0, diagnostics);
            case FLOAT_LIT -> decodeDecimalFloat(token, diagnostics);
            case FLOAT_HEX_LIT -> decodeHexFloat(token, diagnostics);
            case CHAR_LIT, CHAR_UNICODE_LIT -> decodeChar(token, diagnostics);
            case BOOLEAN_LIT -> new DecodeResult(
                    new DecodedLiteral.BoolLiteral("true".equals(token.lexeme())),
                    PrimitiveType.BOOLEAN
            );
            case STRING_LIT -> decodeString(token, diagnostics);
            case KW_NULL -> new DecodeResult(DecodedLiteral.NullLiteral.INSTANCE, NullType.INSTANCE);
            default -> {
                diagnostics.error(
                        "E3001",
                        token.pos(),
                        "Unsupported literal token '" + token.lexeme() + "'."
                );
                yield new DecodeResult(null, ErrorType.INSTANCE);
            }
        };
    }

    public static SemanticType selectDefaultIntType(BigInteger value) {
        if (PrimitiveType.INT.fitsIn(value)) {
            return PrimitiveType.INT;
        }
        if (PrimitiveType.LONG.fitsIn(value)) {
            return PrimitiveType.LONG;
        }
        if (PrimitiveType.ULONG.fitsIn(value)) {
            return PrimitiveType.ULONG;
        }
        if (PrimitiveType.EXTREME.fitsIn(value)) {
            return PrimitiveType.EXTREME;
        }
        if (PrimitiveType.UEXTREME.fitsIn(value)) {
            return PrimitiveType.UEXTREME;
        }
        return ErrorType.INSTANCE;
    }

    public static SemanticType selectDefaultSignedIntType(BigInteger value) {
        if (PrimitiveType.INT.fitsIn(value)) {
            return PrimitiveType.INT;
        }
        if (PrimitiveType.LONG.fitsIn(value)) {
            return PrimitiveType.LONG;
        }
        if (PrimitiveType.EXTREME.fitsIn(value)) {
            return PrimitiveType.EXTREME;
        }
        return ErrorType.INSTANCE;
    }

    private static DecodeResult decodeInt(Token token, int radix, int prefixLen, DiagnosticBag diagnostics) {
        String clean = token.lexeme().substring(prefixLen).replace("_", "");
        BigInteger value;
        try {
            value = new BigInteger(clean, radix);
        } catch (NumberFormatException e) {
            diagnostics.error("E3002", token.pos(), "Invalid integer literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        SemanticType defaultType = selectDefaultIntType(value);
        if (defaultType.isError()) {
            diagnostics.error("E3003", token.pos(), "Integer literal '" + token.lexeme() + "' is out of range.");
        }
        return new DecodeResult(new DecodedLiteral.IntLiteral(value), defaultType);
    }

    private static DecodeResult decodeDecimalFloat(Token token, DiagnosticBag diagnostics) {
        String clean = token.lexeme().replace("_", "");
        try {
            BigDecimal decimal = new BigDecimal(clean);
            double approx = Double.parseDouble(clean);
            return new DecodeResult(new DecodedLiteral.FloatLiteral(decimal, approx, false), PrimitiveType.DOUBLE);
        } catch (NumberFormatException e) {
            diagnostics.error("E3004", token.pos(), "Invalid floating-point literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }
    }

    private static DecodeResult decodeHexFloat(Token token, DiagnosticBag diagnostics) {
        String clean = token.lexeme().replace("_", "");
        try {
            double approx = Double.parseDouble(clean);
            return new DecodeResult(new DecodedLiteral.FloatLiteral(null, approx, true), PrimitiveType.DOUBLE);
        } catch (NumberFormatException e) {
            diagnostics.error("E3005", token.pos(), "Invalid hexadecimal float literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }
    }

    private static DecodeResult decodeChar(Token token, DiagnosticBag diagnostics) {
        String raw = token.lexeme();
        if (raw.length() < 3) {
            diagnostics.error("E3006", token.pos(), "Invalid character literal '" + raw + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        String inner = raw.substring(1, raw.length() - 1);
        int codePoint;

        if (inner.startsWith("\\")) {
            char esc = inner.charAt(1);
            if (esc == 'u') {
                String hex = inner.substring(2);
                long parsed;
                try {
                    parsed = Long.parseUnsignedLong(hex, 16);
                } catch (NumberFormatException e) {
                    diagnostics.error("E3007", token.pos(), "Invalid Unicode escape '\\u" + hex + "'.");
                    return new DecodeResult(null, ErrorType.INSTANCE);
                }
                if (parsed > 0x10FFFFL) {
                    diagnostics.error(
                            "E3008",
                            token.pos(),
                            "Unicode code point '\\u" + hex + "' exceeds maximum valid scalar value U+10FFFF."
                    );
                    return new DecodeResult(null, ErrorType.INSTANCE);
                }
                codePoint = (int) parsed;
            } else {
                int unescaped = unescapeSingle(esc);
                if (unescaped < 0) {
                    diagnostics.error("E3009", token.pos(), "Invalid escape sequence '\\" + esc + "' in char literal.");
                    return new DecodeResult(null, ErrorType.INSTANCE);
                }
                codePoint = unescaped;
            }
        } else {
            codePoint = inner.codePointAt(0);
        }

        if (isSurrogate(codePoint)) {
            diagnostics.error(
                    "E3008",
                    token.pos(),
                    "Surrogate code point U+" + Integer.toHexString(codePoint).toUpperCase()
                            + " is not a valid Unicode scalar value."
            );
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        return new DecodeResult(new DecodedLiteral.CharLiteral(codePoint), PrimitiveType.CHAR);
    }

    private static DecodeResult decodeString(Token token, DiagnosticBag diagnostics) {
        String raw = token.lexeme();
        int start = 0;
        StringPrefix prefix = StringPrefix.NONE;

        if (raw.startsWith("c\"")) {
            prefix = StringPrefix.C;
            start = 1;
        } else if (raw.startsWith("r\"")) {
            prefix = StringPrefix.RAW;
            start = 1;
        }

        String quoted = raw.substring(start);
        String inner;
        if (quoted.length() >= 6 && quoted.startsWith("\"\"\"") && quoted.endsWith("\"\"\"")) {
            inner = quoted.substring(3, quoted.length() - 3);
        } else {
            inner = quoted.substring(1, quoted.length() - 1);
        }

        String decodedValue = prefix == StringPrefix.RAW
                ? inner
                : unescapeString(inner, token, diagnostics);

        if (decodedValue == null) {
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        SemanticType type = prefix == StringPrefix.C
                ? TypeCompatibility.C_STRING_TYPE
                : StringSemanticType.INSTANCE;

        return new DecodeResult(new DecodedLiteral.StringLiteral(prefix, decodedValue), type);
    }

    private static String unescapeString(String inner, Token token, DiagnosticBag diagnostics) {
        StringBuilder sb = new StringBuilder(inner.length());
        int i = 0;
        int len = inner.length();

        while (i < len) {
            char ch = inner.charAt(i);
            if (ch != '\\') {
                sb.append(ch);
                i++;
                continue;
            }

            if (i + 1 >= len) {
                diagnostics.error("E3009", token.pos(), "Trailing backslash in string literal.");
                return null;
            }

            char esc = inner.charAt(i + 1);
            if (esc == '{') {
                diagnostics.error(
                        "E3010",
                        token.pos(),
                        "String interpolation '\\{...}' is not supported yet."
                );
                return null;
            }

            if (esc == 'u') {
                if (i + 6 > len) {
                    diagnostics.error("E3007", token.pos(), "Expected 4 hexadecimal digits after '\\u' in string literal.");
                    return null;
                }
                String hex = inner.substring(i + 2, i + 6);
                int cp;
                try {
                    cp = Integer.parseInt(hex, 16);
                } catch (NumberFormatException e) {
                    diagnostics.error("E3007", token.pos(), "Invalid Unicode escape '\\u" + hex + "' in string literal.");
                    return null;
                }
                if (isSurrogate(cp)) {
                    diagnostics.error(
                            "E3008",
                            token.pos(),
                            "Surrogate code point U+" + hex.toUpperCase() + " is not valid in a UTF-8 string literal."
                    );
                    return null;
                }
                sb.appendCodePoint(cp);
                i += 6;
                continue;
            }

            int unescaped = unescapeSingle(esc);
            if (unescaped < 0) {
                diagnostics.error("E3009", token.pos(), "Invalid escape sequence '\\" + esc + "' in string literal.");
                return null;
            }
            sb.append((char) unescaped);
            i += 2;
        }

        return sb.toString();
    }

    private static int unescapeSingle(char esc) {
        return switch (esc) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case '0' -> '\0';
            case '\\' -> '\\';
            case '\'' -> '\'';
            case '"' -> '"';
            default -> -1;
        };
    }

    private static boolean isSurrogate(int codePoint) {
        return codePoint >= 0xD800 && codePoint <= 0xDFFF;
    }
}