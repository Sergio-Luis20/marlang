package com.mar.compiler.semantic.type;

import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.model.DecodedLiteral;

import java.math.BigInteger;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

public enum PrimitiveType implements SemanticType {

    BYTE("byte", TokenType.KW_BYTE, Kind.SIGNED_INT, 1, 1, 1, signedMin(8), signedMax(8)),
    UBYTE("ubyte", TokenType.KW_UBYTE, Kind.UNSIGNED_INT, 1, 1, 1, BigInteger.ZERO, unsignedMax(8)),
    SHORT("short", TokenType.KW_SHORT, Kind.SIGNED_INT, 2, 2, 2, signedMin(16), signedMax(16)),
    USHORT("ushort", TokenType.KW_USHORT, Kind.UNSIGNED_INT, 2, 2, 2, BigInteger.ZERO, unsignedMax(16)),
    INT("int", TokenType.KW_INT, Kind.SIGNED_INT, 4, 4, 3, signedMin(32), signedMax(32)),
    UINT("uint", TokenType.KW_UINT, Kind.UNSIGNED_INT, 4, 4, 3, BigInteger.ZERO, unsignedMax(32)),
    LONG("long", TokenType.KW_LONG, Kind.SIGNED_INT, 8, 8, 4, signedMin(64), signedMax(64)),
    ULONG("ulong", TokenType.KW_ULONG, Kind.UNSIGNED_INT, 8, 8, 4, BigInteger.ZERO, unsignedMax(64)),
    CENT("cent", TokenType.KW_CENT, Kind.SIGNED_INT, 16, 16, 5, signedMin(128), signedMax(128)),
    UCENT("ucent", TokenType.KW_UCENT, Kind.UNSIGNED_INT, 16, 16, 5, BigInteger.ZERO, unsignedMax(128)),

    HALF("half", TokenType.KW_HALF, Kind.FLOAT, 2, 2, 1, null, null),
    FLOAT("float", TokenType.KW_FLOAT, Kind.FLOAT, 4, 4, 2, null, null),
    DOUBLE("double", TokenType.KW_DOUBLE, Kind.FLOAT, 8, 8, 3, null, null),
    DECIMAL("decimal", TokenType.KW_DECIMAL, Kind.FLOAT, 16, 16, 4, null, null),

    CHAR("char", TokenType.KW_CHAR, Kind.CHAR, 4, 4, 0, BigInteger.ZERO, BigInteger.valueOf(0x10FFFF)),
    BOOLEAN("boolean", TokenType.KW_BOOLEAN, Kind.BOOLEAN, 1, 1, 0, null, null),
    VOID("void", TokenType.KW_VOID, Kind.VOID, 0, 0, 0, null, null);

    public enum Kind {
        SIGNED_INT,
        UNSIGNED_INT,
        FLOAT,
        CHAR,
        BOOLEAN,
        VOID
    }

    private static final Map<TokenType, PrimitiveType> BY_TOKEN = new EnumMap<>(TokenType.class);

    static {
        for (PrimitiveType type : values()) {
            BY_TOKEN.put(type.tokenType, type);
        }
    }

    private final String name;
    private final TokenType tokenType;
    private final Kind kind;
    private final long sizeBytes;
    private final long alignBytes;
    private final int rank;
    private final BigInteger minValue;
    private final BigInteger maxValue;

    PrimitiveType(
            String name,
            TokenType tokenType,
            Kind kind,
            long sizeBytes,
            long alignBytes,
            int rank,
            BigInteger minValue,
            BigInteger maxValue
    ) {
        this.name = name;
        this.tokenType = tokenType;
        this.kind = kind;
        this.sizeBytes = sizeBytes;
        this.alignBytes = alignBytes;
        this.rank = rank;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    public static Optional<PrimitiveType> fromTokenType(TokenType tokenType) {
        return Optional.ofNullable(BY_TOKEN.get(tokenType));
    }

    public Kind kind() {
        return kind;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    public long alignBytes() {
        return alignBytes;
    }

    public int rank() {
        return rank;
    }

    public BigInteger minValue() {
        return minValue;
    }

    public BigInteger maxValue() {
        return maxValue;
    }

    public boolean fitsIn(BigInteger value) {
        if (minValue == null || maxValue == null || value == null) {
            return false;
        }
        return value.compareTo(minValue) >= 0 && value.compareTo(maxValue) <= 0;
    }

    public boolean fitsFloat(DecodedLiteral.FloatLiteral literal) {
        return isFloating() && literal != null && literal.fitsIn(this);
    }

    /**
     * Returns {@code true} when an untyped integer literal {@code value} can be represented
     * exactly (with zero precision loss and a finite exponent) in this floating-point type:
     * <ul>
     *   <li>{@code half}: 11-bit significand, max exponent 15 ({@code 0..2048}, {@code 65504}; rejects {@code 2049}, {@code 65536});</li>
     *   <li>{@code float}: 24-bit significand, max exponent 127 ({@code 0..16777216}; rejects {@code 16777217});</li>
     *   <li>{@code double}: 53-bit significand, max exponent 1023 ({@code 0..2^53}; rejects {@code 2^53 + 1});</li>
     *   <li>{@code decimal}: 113-bit significand, max exponent 16383.</li>
     * </ul>
     */
    public boolean fitsExactIntegerInFloat(BigInteger value) {
        if (!isFloating() || value == null) {
            return false;
        }
        if (value.signum() == 0) {
            return true;
        }
        BigInteger mag = value.abs();
        int highestBit = mag.bitLength() - 1;
        int lowestBit = mag.getLowestSetBit();
        int significantBits = highestBit - lowestBit + 1;
        int maxPrecision = switch (this) {
            case HALF -> 11;
            case FLOAT -> 24;
            case DOUBLE -> 53;
            case DECIMAL -> 113;
            default -> 0;
        };
        int maxExponent = switch (this) {
            case HALF -> 15;
            case FLOAT -> 127;
            case DOUBLE -> 1023;
            case DECIMAL -> 16383;
            default -> -1;
        };
        return significantBits <= maxPrecision && highestBit <= maxExponent;
    }

    @Override
    public String displayName() {
        return name;
    }

    @Override
    public boolean isNullable() {
        return false;
    }

    @Override
    public boolean isNumeric() {
        return kind == Kind.SIGNED_INT || kind == Kind.UNSIGNED_INT || kind == Kind.FLOAT;
    }

    @Override
    public boolean isInteger() {
        return kind == Kind.SIGNED_INT || kind == Kind.UNSIGNED_INT;
    }

    @Override
    public boolean isSignedInteger() {
        return kind == Kind.SIGNED_INT;
    }

    @Override
    public boolean isUnsignedInteger() {
        return kind == Kind.UNSIGNED_INT;
    }

    @Override
    public boolean isFloating() {
        return kind == Kind.FLOAT;
    }

    @Override
    public boolean isBoolean() {
        return kind == Kind.BOOLEAN;
    }

    @Override
    public boolean isChar() {
        return kind == Kind.CHAR;
    }

    @Override
    public boolean isVoid() {
        return kind == Kind.VOID;
    }

    private static BigInteger signedMin(int bits) {
        return BigInteger.ONE.shiftLeft(bits - 1).negate();
    }

    private static BigInteger signedMax(int bits) {
        return BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE);
    }

    private static BigInteger unsignedMax(int bits) {
        return BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
    }
}