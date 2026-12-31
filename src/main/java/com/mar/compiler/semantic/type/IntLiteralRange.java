package com.mar.compiler.semantic.type;

import java.math.BigInteger;
import java.util.Objects;

/**
 * Compile-time closed range {@code [min, max]} of possible values produced by an
 * untyped integer literal, a {@code char} literal, or a composite expression
 * (such as a ternary {@code cond ? 'A' : 'a'} or {@code yield} block) whose
 * branches all produce compatible untyped literals.
 */
public record IntLiteralRange(BigInteger min, BigInteger max) {

    private static final BigInteger MAX_EXACT_HALF = BigInteger.ONE.shiftLeft(11);
    private static final BigInteger MAX_EXACT_FLOAT = BigInteger.ONE.shiftLeft(24);
    private static final BigInteger MAX_EXACT_DOUBLE = BigInteger.ONE.shiftLeft(53);
    private static final BigInteger MAX_EXACT_DECIMAL = BigInteger.ONE.shiftLeft(113);

    public IntLiteralRange {
        Objects.requireNonNull(min, "min cannot be null");
        Objects.requireNonNull(max, "max cannot be null");
        if (min.compareTo(max) > 0) {
            BigInteger tmp = min;
            min = max;
            max = tmp;
        }
    }

    public static IntLiteralRange single(BigInteger value) {
        return new IntLiteralRange(value, value);
    }

    public static IntLiteralRange ofNullable(BigInteger value) {
        return value == null ? null : single(value);
    }

    public static IntLiteralRange union(IntLiteralRange a, IntLiteralRange b) {
        return new IntLiteralRange(a.min.min(b.min), a.max.max(b.max));
    }

    public IntLiteralRange negate() {
        return new IntLiteralRange(max.negate(), min.negate());
    }

    public boolean isSingle() {
        return min.equals(max);
    }

    public boolean fitsIn(PrimitiveType target) {
        return target.fitsIn(min) && target.fitsIn(max);
    }

    public boolean fitsExactIntegerInFloat(PrimitiveType target) {
        if (isSingle()) {
            return target.fitsExactIntegerInFloat(min);
        }
        BigInteger limit = switch (target) {
            case HALF -> MAX_EXACT_HALF;
            case FLOAT -> MAX_EXACT_FLOAT;
            case DOUBLE -> MAX_EXACT_DOUBLE;
            case DECIMAL -> MAX_EXACT_DECIMAL;
            default -> null;
        };
        return limit != null
                && min.abs().compareTo(limit) <= 0
                && max.abs().compareTo(limit) <= 0;
    }
}
