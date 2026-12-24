package com.mar.compiler.semantic.pass;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.DecodedLiteral.StringPrefix;
import com.mar.compiler.semantic.type.ErrorType;
import com.mar.compiler.semantic.type.IeeeFloatCodec;
import com.mar.compiler.semantic.type.NullType;
import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.semantic.type.SemanticType;
import com.mar.compiler.semantic.type.StringSemanticType;
import com.mar.compiler.semantic.type.TypeCompatibility;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class LiteralDecoder {

    public record DecodeResult(DecodedLiteral decoded, SemanticType type) {
    }

    private record SplitLiteral(String body, String suffix) {
    }

    private LiteralDecoder() {
    }

    public static DecodeResult decode(Token token, DiagnosticBag diagnostics) {
        return decode(token, false, diagnostics);
    }

    public static DecodeResult decodeNegated(Token token, DiagnosticBag diagnostics) {
        return decode(token, true, diagnostics);
    }

    private static DecodeResult decode(Token token, boolean negated, DiagnosticBag diagnostics) {
        return switch (token.type()) {
            case INT_LIT -> decodeInt(token, 10, 0, negated, diagnostics);
            case INT_HEX_LIT -> decodeInt(token, 16, 2, negated, diagnostics);
            case INT_BIN_LIT -> decodeInt(token, 2, 2, negated, diagnostics);
            case INT_OCTAL_LIT -> decodeInt(token, 8, 0, negated, diagnostics);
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

    public static boolean hasExplicitNumericSuffix(Token token) {
        return switch (token.type()) {
            case INT_LIT -> !splitInt(token.lexeme(), 10, 0).suffix().isEmpty();
            case INT_HEX_LIT -> !splitInt(token.lexeme(), 16, 2).suffix().isEmpty();
            case INT_BIN_LIT -> !splitInt(token.lexeme(), 2, 2).suffix().isEmpty();
            case INT_OCTAL_LIT -> !splitInt(token.lexeme(), 8, 0).suffix().isEmpty();
            case FLOAT_LIT -> !splitDecimalFloat(token.lexeme()).suffix().isEmpty();
            case FLOAT_HEX_LIT -> !splitHexFloat(token.lexeme()).suffix().isEmpty();
            default -> false;
        };
    }

    public static PrimitiveType explicitIntSuffixType(Token token) {
        String suf = switch (token.type()) {
            case INT_LIT -> splitInt(token.lexeme(), 10, 0).suffix();
            case INT_HEX_LIT -> splitInt(token.lexeme(), 16, 2).suffix();
            case INT_BIN_LIT -> splitInt(token.lexeme(), 2, 2).suffix();
            case INT_OCTAL_LIT -> splitInt(token.lexeme(), 8, 0).suffix();
            default -> "";
        };
        return suf.isEmpty() ? null : parseIntSuffix(suf);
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
        if (PrimitiveType.CENT.fitsIn(value)) {
            return PrimitiveType.CENT;
        }
        if (PrimitiveType.UCENT.fitsIn(value)) {
            return PrimitiveType.UCENT;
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
        if (PrimitiveType.CENT.fitsIn(value)) {
            return PrimitiveType.CENT;
        }
        return ErrorType.INSTANCE;
    }

    private static DecodeResult decodeInt(
            Token token,
            int radix,
            int prefixLen,
            boolean negated,
            DiagnosticBag diagnostics
    ) {
        SplitLiteral split = splitInt(token.lexeme(), radix, prefixLen);
        String clean = split.body().replace("_", "");
        BigInteger value;
        try {
            value = new BigInteger(clean, radix);
        } catch (NumberFormatException e) {
            diagnostics.error("E3002", token.pos(), "Invalid integer literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        BigInteger effectiveValue = negated ? value.negate() : value;

        if (!split.suffix().isEmpty()) {
            PrimitiveType forcedType = parseIntSuffix(split.suffix());
            if (forcedType == null) {
                diagnostics.error("E3002", token.pos(), "Invalid integer suffix '" + split.suffix() + "' in '" + token.lexeme() + "'.");
                return new DecodeResult(null, ErrorType.INSTANCE);
            }
            if (!forcedType.fitsIn(effectiveValue)) {
                diagnostics.error(
                        "E3003",
                        token.pos(),
                        "Integer literal '" + (negated ? "-" : "") + token.lexeme()
                                + "' is out of range for type '" + forcedType.displayName() + "'."
                );
                return new DecodeResult(new DecodedLiteral.IntLiteral(value), ErrorType.INSTANCE);
            }
            return new DecodeResult(new DecodedLiteral.IntLiteral(value), forcedType);
        }

        SemanticType defaultType = negated
                ? selectDefaultSignedIntType(effectiveValue)
                : selectDefaultIntType(effectiveValue);
        if (defaultType.isError()) {
            diagnostics.error(
                    "E3003",
                    token.pos(),
                    "Integer literal '" + (negated ? "-" : "") + token.lexeme() + "' is out of range."
            );
        }
        return new DecodeResult(new DecodedLiteral.IntLiteral(value), defaultType);
    }

    private static DecodeResult decodeDecimalFloat(Token token, DiagnosticBag diagnostics) {
        SplitLiteral split = splitDecimalFloat(token.lexeme());
        String clean = split.body().replace("_", "");
        boolean hasSuffix = !split.suffix().isEmpty();
        PrimitiveType targetType = PrimitiveType.DOUBLE;
        if (hasSuffix) {
            targetType = parseFloatSuffix(split.suffix());
            if (targetType == null) {
                diagnostics.error("E3004", token.pos(), "Invalid floating-point suffix '" + split.suffix() + "' in '" + token.lexeme() + "'.");
                return new DecodeResult(null, ErrorType.INSTANCE);
            }
        }
        try {
            BigDecimal decimal = new BigDecimal(clean);
            IeeeFloatCodec.EncodedFloat encoded;
            if (hasSuffix) {
                encoded = IeeeFloatCodec.encode(clean, false, targetType, false);
                if (!encoded.isFinite()) {
                    diagnostics.error(
                            "E3004",
                            token.pos(),
                            "Floating-point literal '" + token.lexeme()
                                    + "' is out of range for type '" + targetType.displayName() + "'."
                    );
                    return new DecodeResult(new DecodedLiteral.FloatLiteral(decimal, encoded.toApproxDouble(), false, clean), ErrorType.INSTANCE);
                }
            } else {
                encoded = IeeeFloatCodec.encode(clean, false, PrimitiveType.DOUBLE, false);
                if (!encoded.isFinite()) {
                    IeeeFloatCodec.EncodedFloat encDec = IeeeFloatCodec.encode(clean, false, PrimitiveType.DECIMAL, false);
                    if (!encDec.isFinite()) {
                        diagnostics.error("E3004", token.pos(), "Floating-point literal '" + token.lexeme() + "' is out of range.");
                        return new DecodeResult(new DecodedLiteral.FloatLiteral(decimal, Double.POSITIVE_INFINITY, false, clean), ErrorType.INSTANCE);
                    }
                    targetType = PrimitiveType.DECIMAL;
                    encoded = encDec;
                }
            }
            return new DecodeResult(new DecodedLiteral.FloatLiteral(decimal, encoded.toApproxDouble(), false, clean), targetType);
        } catch (IllegalArgumentException e) {
            diagnostics.error("E3004", token.pos(), "Invalid floating-point literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }
    }

    private static DecodeResult decodeHexFloat(Token token, DiagnosticBag diagnostics) {
        SplitLiteral split = splitHexFloat(token.lexeme());
        String clean = split.body().replace("_", "");
        boolean hasSuffix = !split.suffix().isEmpty();
        PrimitiveType targetType = PrimitiveType.DOUBLE;
        if (hasSuffix) {
            targetType = parseFloatSuffix(split.suffix());
            if (targetType == null) {
                diagnostics.error("E3005", token.pos(), "Invalid floating-point suffix '" + split.suffix() + "' in '" + token.lexeme() + "'.");
                return new DecodeResult(null, ErrorType.INSTANCE);
            }
        }
        try {
            IeeeFloatCodec.EncodedFloat encoded;
            if (hasSuffix) {
                encoded = IeeeFloatCodec.encode(clean, true, targetType, false);
                if (!encoded.isFinite()) {
                    diagnostics.error(
                            "E3005",
                            token.pos(),
                            "Hexadecimal float literal '" + token.lexeme()
                                    + "' is out of range for type '" + targetType.displayName() + "'."
                    );
                    return new DecodeResult(new DecodedLiteral.FloatLiteral(null, encoded.toApproxDouble(), true, clean), ErrorType.INSTANCE);
                }
            } else {
                encoded = IeeeFloatCodec.encode(clean, true, PrimitiveType.DOUBLE, false);
                if (!encoded.isFinite()) {
                    IeeeFloatCodec.EncodedFloat encDec = IeeeFloatCodec.encode(clean, true, PrimitiveType.DECIMAL, false);
                    if (!encDec.isFinite()) {
                        diagnostics.error("E3005", token.pos(), "Hexadecimal float literal '" + token.lexeme() + "' is out of range.");
                        return new DecodeResult(new DecodedLiteral.FloatLiteral(null, Double.POSITIVE_INFINITY, true, clean), ErrorType.INSTANCE);
                    }
                    targetType = PrimitiveType.DECIMAL;
                    encoded = encDec;
                }
            }
            return new DecodeResult(new DecodedLiteral.FloatLiteral(null, encoded.toApproxDouble(), true, clean), targetType);
        } catch (IllegalArgumentException e) {
            diagnostics.error("E3005", token.pos(), "Invalid hexadecimal float literal '" + token.lexeme() + "'.");
            return new DecodeResult(null, ErrorType.INSTANCE);
        }
    }

    private static SplitLiteral splitInt(String lexeme, int radix, int prefixLen) {
        int i = prefixLen;
        int len = lexeme.length();
        while (i < len) {
            char ch = lexeme.charAt(i);
            if (ch == '_' || isDigitForRadix(ch, radix)) {
                i++;
            } else {
                break;
            }
        }
        return new SplitLiteral(lexeme.substring(prefixLen, i), lexeme.substring(i));
    }

    private static SplitLiteral splitDecimalFloat(String lexeme) {
        int i = 0;
        int len = lexeme.length();
        while (i < len && (isDigitForRadix(lexeme.charAt(i), 10) || lexeme.charAt(i) == '_')) {
            i++;
        }
        if (i < len && lexeme.charAt(i) == '.') {
            i++;
            while (i < len && (isDigitForRadix(lexeme.charAt(i), 10) || lexeme.charAt(i) == '_')) {
                i++;
            }
        }
        if (i < len && (lexeme.charAt(i) == 'e' || lexeme.charAt(i) == 'E')) {
            i++;
            if (i < len && (lexeme.charAt(i) == '+' || lexeme.charAt(i) == '-')) {
                i++;
            }
            while (i < len && (isDigitForRadix(lexeme.charAt(i), 10) || lexeme.charAt(i) == '_')) {
                i++;
            }
        }
        return new SplitLiteral(lexeme.substring(0, i), lexeme.substring(i));
    }

    private static SplitLiteral splitHexFloat(String lexeme) {
        int i = 2; // skip 0x / 0X
        int len = lexeme.length();
        while (i < len && (isDigitForRadix(lexeme.charAt(i), 16) || lexeme.charAt(i) == '_')) {
            i++;
        }
        if (i < len && lexeme.charAt(i) == '.') {
            i++;
            while (i < len && (isDigitForRadix(lexeme.charAt(i), 16) || lexeme.charAt(i) == '_')) {
                i++;
            }
        }
        if (i < len && (lexeme.charAt(i) == 'p' || lexeme.charAt(i) == 'P')) {
            i++;
            if (i < len && (lexeme.charAt(i) == '+' || lexeme.charAt(i) == '-')) {
                i++;
            }
            while (i < len && (isDigitForRadix(lexeme.charAt(i), 10) || lexeme.charAt(i) == '_')) {
                i++;
            }
        }
        return new SplitLiteral(lexeme.substring(0, i), lexeme.substring(i));
    }

    private static boolean isDigitForRadix(char ch, int radix) {
        return switch (radix) {
            case 2 -> ch == '0' || ch == '1';
            case 8 -> ch >= '0' && ch <= '7';
            case 10 -> ch >= '0' && ch <= '9';
            case 16 -> (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
            default -> false;
        };
    }

    private static PrimitiveType parseIntSuffix(String suffix) {
        return switch (suffix.toLowerCase(Locale.ROOT)) {
            case "b", "i8" -> PrimitiveType.BYTE;
            case "ub", "u8" -> PrimitiveType.UBYTE;
            case "s", "i16" -> PrimitiveType.SHORT;
            case "us", "u16" -> PrimitiveType.USHORT;
            case "i", "i32" -> PrimitiveType.INT;
            case "u", "ui", "u32" -> PrimitiveType.UINT;
            case "l", "i64" -> PrimitiveType.LONG;
            case "ul", "u64" -> PrimitiveType.ULONG;
            case "c", "i128" -> PrimitiveType.CENT;
            case "uc", "u128" -> PrimitiveType.UCENT;
            default -> null;
        };
    }

    private static PrimitiveType parseFloatSuffix(String suffix) {
        return switch (suffix.toLowerCase(Locale.ROOT)) {
            case "h", "f16" -> PrimitiveType.HALF;
            case "bh", "bf16" -> PrimitiveType.BHALF;
            case "f", "f32" -> PrimitiveType.FLOAT;
            case "d", "f64" -> PrimitiveType.DOUBLE;
            case "m", "f128" -> PrimitiveType.DECIMAL;
            default -> null;
        };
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
            if (esc == 'u' || esc == 'U') {
                String hex = inner.substring(2);
                if (esc == 'u' && hex.startsWith("{") && hex.endsWith("}")) {
                    hex = hex.substring(1, hex.length() - 1);
                }
                long parsed;
                try {
                    parsed = Long.parseUnsignedLong(hex, 16);
                } catch (NumberFormatException e) {
                    diagnostics.error("E3007", token.pos(), "Invalid Unicode escape '\\" + esc + hex + "'.");
                    return new DecodeResult(null, ErrorType.INSTANCE);
                }
                if (parsed > 0x10FFFFL) {
                    diagnostics.error(
                            "E3008",
                            token.pos(),
                            "Unicode code point U+" + hex.toUpperCase(Locale.ROOT)
                                    + " exceeds maximum valid scalar value U+10FFFF."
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

    /**
     * Decodes a single literal fragment token of a single-line {@code StringInterpolationExpression}.
     */
    public static String decodeInterpolationPart(Token token, DiagnosticBag diagnostics) {
        String inner = extractRawInterpolationPart(token);
        return unescapeString(inner, token, false, diagnostics, false, false);
    }

    /**
     * Decodes all literal fragment tokens of a {@code StringInterpolationExpression},
     * applying Swift-style barrier validation, closing-delimiter indentation stripping,
     * and line-continuation escapes ({@code \} at end of line) when the literal is a
     * multiline text block ({@code """..."""}).
     * Returns {@code null} if any decoding/formatting error occurred.
     */
    public static List<String> decodeInterpolationParts(List<Token> partTokens, DiagnosticBag diagnostics) {
        if (partTokens.isEmpty()) {
            return List.of();
        }
        boolean multiline = partTokens.getFirst().lexeme().startsWith("\"\"\"");
        if (!multiline) {
            List<String> out = new ArrayList<>(partTokens.size());
            boolean hadError = false;
            for (Token partTok : partTokens) {
                String decoded = decodeInterpolationPart(partTok, diagnostics);
                if (decoded == null) {
                    hadError = true;
                    out.add("");
                } else {
                    out.add(decoded);
                }
            }
            return hadError ? null : out;
        }

        int count = partTokens.size();
        String[] rawFrags = new String[count];
        for (int i = 0; i < count; i++) {
            rawFrags[i] = normalizeLineEndings(extractRawInterpolationPart(partTokens.get(i)));
        }

        // Opening barrier: opening '"""' must be followed only by optional spaces/tabs and a newline.
        Token firstTok = partTokens.getFirst();
        int firstNl = rawFrags[0].indexOf('\n');
        if (firstNl < 0 || !isHorizontalWhitespace(rawFrags[0].substring(0, firstNl))) {
            diagnostics.error(
                    "E3011",
                    firstTok.pos(),
                    "Multiline text block opening '\"\"\"' must be followed immediately by a line break."
            );
            return null;
        }
        rawFrags[0] = rawFrags[0].substring(firstNl + 1);

        // Closing barrier: closing '"""' must be on its own line, preceded only by spaces/tabs.
        Token lastTok = partTokens.getLast();
        int lastNl = rawFrags[count - 1].lastIndexOf('\n');
        if (lastNl < 0) {
            diagnostics.error(
                    "E3011",
                    lastTok.pos(),
                    "Multiline text block closing '\"\"\"' must begin on a new line."
            );
            return null;
        }
        String closingIndent = rawFrags[count - 1].substring(lastNl + 1);
        if (!isHorizontalWhitespace(closingIndent)) {
            diagnostics.error(
                    "E3011",
                    lastTok.pos(),
                    "Multiline text block closing '\"\"\"' must begin on a new line (preceded only by spaces or tabs)."
            );
            return null;
        }
        rawFrags[count - 1] = rawFrags[count - 1].substring(0, lastNl);

        List<String> decodedParts = new ArrayList<>(count);
        boolean hadError = false;
        for (int idx = 0; idx < count; idx++) {
            Token tok = partTokens.get(idx);
            String[] segs = rawFrags[idx].split("\n", -1);
            StringBuilder stripped = new StringBuilder(rawFrags[idx].length());
            for (int sIdx = 0; sIdx < segs.length; sIdx++) {
                if (sIdx > 0) {
                    stripped.append('\n');
                }
                String seg = segs[sIdx];
                if (idx > 0 && sIdx == 0) {
                    // Continuation of the line after the previous '\{...}' expression.
                    stripped.append(seg);
                    continue;
                }
                boolean followedByInterp = (idx < count - 1) && (sIdx == segs.length - 1);
                String strippedSeg = stripLineIndent(seg, closingIndent, !followedByInterp, tok, diagnostics);
                if (strippedSeg == null) {
                    hadError = true;
                    strippedSeg = "";
                }
                stripped.append(strippedSeg);
            }
            String dec = unescapeString(stripped.toString(), tok, false, diagnostics, true, idx == count - 1);
            if (dec == null) {
                hadError = true;
                decodedParts.add("");
            } else {
                decodedParts.add(dec);
            }
        }
        return hadError ? null : decodedParts;
    }

    private static String extractRawInterpolationPart(Token token) {
        String raw = token.lexeme();
        return switch (token.type()) {
            case STRING_INTERP_START -> {
                int openLen = raw.startsWith("\"\"\"") ? 3 : 1;
                yield raw.substring(openLen, raw.length() - 2); // strip leading quotes and trailing '\{'
            }
            case STRING_INTERP_MID -> raw.substring(1, raw.length() - 2); // strip leading '}' and trailing '\{'
            case STRING_INTERP_END -> {
                int closeLen = raw.endsWith("\"\"\"") ? 3 : 1;
                yield raw.substring(1, raw.length() - closeLen); // strip leading '}' and trailing quotes
            }
            default -> throw new IllegalArgumentException("Not an interpolation fragment token: " + token.type());
        };
    }

    private static DecodeResult decodeString(Token token, DiagnosticBag diagnostics) {
        String raw = token.lexeme();
        int start = 0;
        boolean isRaw = false;
        StringPrefix prefix = StringPrefix.NONE;

        if (raw.startsWith("cr\"")) {
            prefix = StringPrefix.C;
            isRaw = true;
            start = 2;
        } else if (raw.startsWith("c\"")) {
            prefix = StringPrefix.C;
            start = 1;
        } else if (raw.startsWith("r\"")) {
            prefix = StringPrefix.RAW;
            isRaw = true;
            start = 1;
        }

        String quoted = raw.substring(start);
        boolean isMultiline = quoted.length() >= 6 && quoted.startsWith("\"\"\"") && quoted.endsWith("\"\"\"");
        String decodedValue;
        if (isMultiline) {
            String rawInner = quoted.substring(3, quoted.length() - 3);
            decodedValue = decodeMultilineTextBlock(rawInner, isRaw, prefix == StringPrefix.C, token, diagnostics);
        } else {
            String inner = quoted.substring(1, quoted.length() - 1);
            decodedValue = isRaw
                    ? inner
                    : unescapeString(inner, token, prefix == StringPrefix.C, diagnostics, false, false);
        }

        if (decodedValue == null) {
            return new DecodeResult(null, ErrorType.INSTANCE);
        }

        SemanticType type = prefix == StringPrefix.C
                ? TypeCompatibility.C_STRING_TYPE
                : StringSemanticType.INSTANCE;

        return new DecodeResult(new DecodedLiteral.StringLiteral(prefix, decodedValue), type);
    }

    private static String decodeMultilineTextBlock(
            String rawInner,
            boolean isRaw,
            boolean isCString,
            Token token,
            DiagnosticBag diagnostics
    ) {
        String norm = normalizeLineEndings(rawInner);

        // 1. Opening barrier: opening '"""' must be followed only by horizontal whitespace and a line break.
        int firstNl = norm.indexOf('\n');
        if (firstNl < 0 || !isHorizontalWhitespace(norm.substring(0, firstNl))) {
            diagnostics.error(
                    "E3011",
                    token.pos(),
                    "Multiline text block opening '\"\"\"' must be followed immediately by a line break (single-line '\"\"\"...\"\"\"' is not allowed)."
            );
            return null;
        }

        String body = norm.substring(firstNl + 1);

        // 2. Closing barrier: closing '"""' must be on its own line, preceded only by horizontal whitespace.
        int lastNl = body.lastIndexOf('\n');
        if (lastNl < 0) {
            if (isHorizontalWhitespace(body)) {
                return "";
            }
            diagnostics.error(
                    "E3011",
                    token.pos(),
                    "Multiline text block closing '\"\"\"' must begin on a new line."
            );
            return null;
        }

        String closingIndent = body.substring(lastNl + 1);
        if (!isHorizontalWhitespace(closingIndent)) {
            diagnostics.error(
                    "E3011",
                    token.pos(),
                    "Multiline text block closing '\"\"\"' must begin on a new line (preceded only by spaces or tabs)."
            );
            return null;
        }

        // Discard the newline immediately preceding the closing '"""' line (no automatic trailing '\n').
        String content = body.substring(0, lastNl);
        String[] lines = content.split("\n", -1);
        StringBuilder stripped = new StringBuilder(content.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                stripped.append('\n');
            }
            String s = stripLineIndent(lines[i], closingIndent, true, token, diagnostics);
            if (s == null) {
                return null;
            }
            stripped.append(s);
        }

        String result = stripped.toString();
        return isRaw ? result : unescapeString(result, token, isCString, diagnostics, true, true);
    }

    private static String stripLineIndent(
            String line,
            String closingIndent,
            boolean allowBlankLine,
            Token token,
            DiagnosticBag diagnostics
    ) {
        if (line.startsWith(closingIndent)) {
            return line.substring(closingIndent.length());
        }
        if (allowBlankLine && isHorizontalWhitespace(line)) {
            return "";
        }
        diagnostics.error(
                "E3011",
                token.pos(),
                "Insufficient indentation in multiline text block: every non-blank line must start with the same indentation as the closing '\"\"\"'."
        );
        return null;
    }

    private static String normalizeLineEndings(String text) {
        if (text.indexOf('\r') < 0) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\r') {
                sb.append('\n');
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static boolean isHorizontalWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != ' ' && ch != '\t') {
                return false;
            }
        }
        return true;
    }

    private static String unescapeString(
            String inner,
            Token token,
            boolean isCString,
            DiagnosticBag diagnostics,
            boolean allowLineContinuation,
            boolean allowTrailingLineContinuation
    ) {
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

            if (allowLineContinuation) {
                int j = i + 1;
                while (j < len && (inner.charAt(j) == ' ' || inner.charAt(j) == '\t')) {
                    j++;
                }
                if (j < len && inner.charAt(j) == '\n') {
                    i = j + 1;
                    continue;
                }
                if (allowTrailingLineContinuation && j == len) {
                    i = j;
                    continue;
                }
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
                        isCString
                                ? "String interpolation '\\{...}' is not allowed in C string literals ('c\"...\"'); use '\"...\".cString()' instead."
                                : "Unexpected string interpolation escape '\\{' in plain string literal."
                );
                return null;
            }

            if (esc == 'u') {
                if (i + 2 < len && inner.charAt(i + 2) == '{') {
                    int closeBrace = inner.indexOf('}', i + 3);
                    if (closeBrace < 0) {
                        diagnostics.error("E3007", token.pos(), "Unclosed Unicode escape '\\u{...}' in string literal.");
                        return null;
                    }
                    String hex = inner.substring(i + 3, closeBrace);
                    if (hex.isEmpty() || hex.length() > 8) {
                        diagnostics.error(
                                "E3007",
                                token.pos(),
                                "Unicode escape '\\u{" + hex + "}' must contain between 1 and 8 hexadecimal digits."
                        );
                        return null;
                    }
                    int cp = parseUnicodeCodePoint(hex, "\\u{" + hex + "}", token, diagnostics);
                    if (cp < 0) {
                        return null;
                    }
                    sb.appendCodePoint(cp);
                    i = closeBrace + 1;
                    continue;
                }
                if (i + 6 > len) {
                    diagnostics.error("E3007", token.pos(), "Expected 4 hexadecimal digits after '\\u' (or '\\u{...}') in string literal.");
                    return null;
                }
                String hex = inner.substring(i + 2, i + 6);
                int cp = parseUnicodeCodePoint(hex, "\\u" + hex, token, diagnostics);
                if (cp < 0) {
                    return null;
                }
                sb.appendCodePoint(cp);
                i += 6;
                continue;
            }

            if (esc == 'U') {
                if (i + 10 > len) {
                    diagnostics.error("E3007", token.pos(), "Expected 8 hexadecimal digits after '\\U' in string literal.");
                    return null;
                }
                String hex = inner.substring(i + 2, i + 10);
                int cp = parseUnicodeCodePoint(hex, "\\U" + hex, token, diagnostics);
                if (cp < 0) {
                    return null;
                }
                sb.appendCodePoint(cp);
                i += 10;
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

    private static int parseUnicodeCodePoint(String hex, String displayEscape, Token token, DiagnosticBag diagnostics) {
        long parsed;
        try {
            parsed = Long.parseUnsignedLong(hex, 16);
        } catch (NumberFormatException e) {
            diagnostics.error("E3007", token.pos(), "Invalid Unicode escape '" + displayEscape + "'.");
            return -1;
        }
        if (parsed > 0x10FFFFL) {
            diagnostics.error(
                    "E3008",
                    token.pos(),
                    "Unicode code point '" + displayEscape + "' exceeds maximum valid scalar value U+10FFFF."
            );
            return -1;
        }
        int cp = (int) parsed;
        if (isSurrogate(cp)) {
            diagnostics.error(
                    "E3008",
                    token.pos(),
                    "Surrogate code point U+" + hex.toUpperCase(Locale.ROOT) + " is not valid in a UTF-8 string literal."
            );
            return -1;
        }
        return cp;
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