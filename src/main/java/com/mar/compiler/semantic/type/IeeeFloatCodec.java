package com.mar.compiler.semantic.type;

import java.math.BigInteger;
import java.util.Locale;

/**
 * Exact, pure-Java IEEE 754 floating-point encoder (round-to-nearest-even) supporting
 * decimal and hexadecimal floating-point literals (with optional binary exponent {@code p})
 * across {@code half} (binary16), {@code bhalf} (bfloat16), {@code float} (binary32),
 * {@code double} (binary64), and {@code decimal} (binary128 / LLVM {@code fp128}).
 */
public final class IeeeFloatCodec {

    private static final BigInteger FIVE = BigInteger.valueOf(5);
    private static final double LOG2_10 = 3.321928094887362;

    public record EncodedFloat(int sign, int biasedExp, BigInteger fraction, boolean isFinite, PrimitiveType format) {

        /**
         * Formats this encoded value as an exact LLVM IR floating-point hex constant:
         * <ul>
         *   <li>{@code double} / {@code float}: {@code 0x<16 hex>} (IEEE binary64 representation required by LLVM IR)</li>
         *   <li>{@code half}: {@code 0xH<4 hex>}</li>
         *   <li>{@code bhalf}: {@code 0xR<4 hex>}</li>
         *   <li>{@code decimal} ({@code fp128}): {@code 0xL<lo:16 hex><hi:16 hex>}</li>
         * </ul>
         */
        public String toLlvmHex() {
            return switch (format) {
                case HALF -> {
                    int bits = (sign << 15) | (biasedExp << 10) | fraction.intValue();
                    yield String.format(Locale.ROOT, "0xH%04X", bits & 0xFFFF);
                }
                case BHALF -> {
                    int bits = (sign << 15) | (biasedExp << 7) | fraction.intValue();
                    yield String.format(Locale.ROOT, "0xR%04X", bits & 0xFFFF);
                }
                case FLOAT -> {
                    int fBits = (sign << 31) | (biasedExp << 23) | fraction.intValue();
                    double widened = Float.intBitsToFloat(fBits);
                    yield String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(widened));
                }
                case DOUBLE -> {
                    long dBits = ((long) sign << 63) | ((long) biasedExp << 52) | fraction.longValue();
                    yield String.format(Locale.ROOT, "0x%016X", dBits);
                }
                case DECIMAL -> {
                    BigInteger bits128 = BigInteger.valueOf(sign).shiftLeft(127)
                            .or(BigInteger.valueOf(biasedExp).shiftLeft(112))
                            .or(fraction);
                    long lo = bits128.longValue();
                    long hi = bits128.shiftRight(64).longValue();
                    // LLVM IR 0xL encodes fp128 as low 64-bit word followed by high 64-bit word.
                    yield String.format(Locale.ROOT, "0xL%016X%016X", lo, hi);
                }
                default -> throw new IllegalArgumentException("Not a floating-point type: " + format);
            };
        }

        public double toApproxDouble() {
            return switch (format) {
                case DOUBLE -> {
                    long dBits = ((long) sign << 63) | ((long) biasedExp << 52) | fraction.longValue();
                    yield Double.longBitsToDouble(dBits);
                }
                case FLOAT -> {
                    int fBits = (sign << 31) | (biasedExp << 23) | fraction.intValue();
                    yield Float.intBitsToFloat(fBits);
                }
                case HALF -> {
                    short hBits = (short) ((sign << 15) | (biasedExp << 10) | fraction.intValue());
                    yield Float.float16ToFloat(hBits);
                }
                case BHALF -> {
                    int fBits = ((sign << 15) | (biasedExp << 7) | fraction.intValue()) << 16;
                    yield Float.intBitsToFloat(fBits);
                }
                case DECIMAL -> {
                    if (!isFinite) {
                        yield sign == 1 ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
                    }
                    if (biasedExp == 0 && fraction.signum() == 0) {
                        yield sign == 1 ? -0.0 : 0.0;
                    }
                    int exp = (biasedExp == 0) ? -16382 : (biasedExp - 16383);
                    double m = (biasedExp == 0 ? 0.0 : 1.0)
                            + fraction.shiftRight(60).doubleValue() * Math.scalb(1.0, -52);
                    double v = Math.scalb(m, exp);
                    yield sign == 1 ? -v : v;
                }
                default -> Double.NaN;
            };
        }
    }

    private IeeeFloatCodec() {
    }

    public static boolean fitsFinite(String rawBody, boolean isHex, PrimitiveType target) {
        if (rawBody == null || target == null || !target.isFloating()) {
            return false;
        }
        try {
            return encode(rawBody, isHex, target, false).isFinite();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static EncodedFloat encode(String rawBody, boolean isHex, PrimitiveType target, boolean negated) {
        int expBits;
        int fracBits;
        switch (target) {
            case HALF -> { expBits = 5; fracBits = 10; }
            case BHALF -> { expBits = 8; fracBits = 7; }
            case FLOAT -> { expBits = 8; fracBits = 23; }
            case DOUBLE -> { expBits = 11; fracBits = 52; }
            case DECIMAL -> { expBits = 15; fracBits = 112; }
            default -> throw new IllegalArgumentException("Not a floating-point type: " + target);
        }
        return isHex
                ? encodeHex(rawBody, expBits, fracBits, target, negated)
                : encodeDecimal(rawBody, expBits, fracBits, target, negated);
    }

    private static EncodedFloat encodeDecimal(
            String raw,
            int expBits,
            int fracBits,
            PrimitiveType format,
            boolean negated
    ) {
        String s = raw.trim();
        int sign = negated ? 1 : 0;
        if (s.startsWith("-")) {
            sign ^= 1;
            s = s.substring(1);
        } else if (s.startsWith("+")) {
            s = s.substring(1);
        }

        long exp10 = 0;
        int eIdx = indexOfAny(s, 'e', 'E');
        if (eIdx >= 0) {
            exp10 = parseClampedExponent(s.substring(eIdx + 1));
            s = s.substring(0, eIdx);
        }

        String digits;
        int dotIdx = s.indexOf('.');
        if (dotIdx >= 0) {
            String intPart = s.substring(0, dotIdx);
            String fracPart = s.substring(dotIdx + 1);
            exp10 -= fracPart.length();
            digits = intPart + fracPart;
        } else {
            digits = s;
        }

        // Strip leading zeros to keep BigInteger compact
        int firstNonZero = 0;
        while (firstNonZero < digits.length() && digits.charAt(firstNonZero) == '0') {
            firstNonZero++;
        }
        if (firstNonZero == digits.length()) {
            return new EncodedFloat(sign, 0, BigInteger.ZERO, true, format);
        }
        digits = digits.substring(firstNonZero);

        // Strip trailing zeros into exp10
        int lastNonZero = digits.length() - 1;
        while (lastNonZero > 0 && digits.charAt(lastNonZero) == '0') {
            lastNonZero--;
            exp10++;
        }
        digits = digits.substring(0, lastNonZero + 1);

        BigInteger coeff = new BigInteger(digits, 10);
        return encodeFromDecimal(sign, coeff, exp10, expBits, fracBits, format);
    }

    private static EncodedFloat encodeHex(
            String raw,
            int expBits,
            int fracBits,
            PrimitiveType format,
            boolean negated
    ) {
        String s = raw.trim();
        int sign = negated ? 1 : 0;
        if (s.startsWith("-")) {
            sign ^= 1;
            s = s.substring(1);
        } else if (s.startsWith("+")) {
            s = s.substring(1);
        }
        if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        } else {
            throw new IllegalArgumentException("Expected 0x prefix in hex float: " + raw);
        }

        long exp2 = 0;
        int pIdx = indexOfAny(s, 'p', 'P');
        if (pIdx >= 0) {
            exp2 = parseClampedExponent(s.substring(pIdx + 1));
            s = s.substring(0, pIdx);
        }

        String digits;
        int dotIdx = s.indexOf('.');
        if (dotIdx >= 0) {
            String intPart = s.substring(0, dotIdx);
            String fracPart = s.substring(dotIdx + 1);
            exp2 -= 4L * fracPart.length();
            digits = intPart + fracPart;
        } else {
            digits = s;
        }

        int firstNonZero = 0;
        while (firstNonZero < digits.length() && digits.charAt(firstNonZero) == '0') {
            firstNonZero++;
        }
        if (firstNonZero == digits.length()) {
            return new EncodedFloat(sign, 0, BigInteger.ZERO, true, format);
        }
        digits = digits.substring(firstNonZero);

        BigInteger coeff = new BigInteger(digits, 16);
        return encodeFromBinary(sign, coeff, exp2, expBits, fracBits, format);
    }

    private static EncodedFloat encodeFromBinary(
            int sign,
            BigInteger coeff,
            long exp2,
            int expBits,
            int fracBits,
            PrimitiveType format
    ) {
        int bias = (1 << (expBits - 1)) - 1;
        int maxExp = bias;
        int minExp = 1 - bias;
        int prec = fracBits + 1;

        long e = exp2 + coeff.bitLength() - 1;
        if (e > maxExp + 1L) {
            return new EncodedFloat(sign, (1 << expBits) - 1, BigInteger.ZERO, false, format);
        }
        if (e < minExp - fracBits - 2L) {
            return new EncodedFloat(sign, 0, BigInteger.ZERO, true, format);
        }

        long shift;
        int targetExp;
        if (e >= minExp) {
            shift = e - (prec - 1) - exp2;
            targetExp = (int) e;
        } else {
            shift = (long) (minExp - fracBits) - exp2;
            targetExp = minExp - 1;
        }

        BigInteger q;
        boolean halfBit;
        boolean sticky;
        if (shift <= 0) {
            q = coeff.shiftLeft((int) (-shift));
            halfBit = false;
            sticky = false;
        } else {
            int sInt = (int) shift;
            q = coeff.shiftRight(sInt);
            halfBit = coeff.testBit(sInt - 1);
            sticky = sInt > 1 && coeff.getLowestSetBit() < (sInt - 1);
        }

        if (halfBit && (sticky || q.testBit(0))) {
            q = q.add(BigInteger.ONE);
        }

        return finalizeEncoded(sign, q, targetExp, minExp, maxExp, bias, expBits, fracBits, format);
    }

    private static EncodedFloat encodeFromDecimal(
            int sign,
            BigInteger coeff,
            long exp10,
            int expBits,
            int fracBits,
            PrimitiveType format
    ) {
        int bias = (1 << (expBits - 1)) - 1;
        int maxExp = bias;
        int minExp = 1 - bias;
        int prec = fracBits + 1;

        double estE = (coeff.bitLength() - 1) + exp10 * LOG2_10;
        if (estE > maxExp + 4.0) {
            return new EncodedFloat(sign, (1 << expBits) - 1, BigInteger.ZERO, false, format);
        }
        if (estE < minExp - fracBits - 6.0) {
            return new EncodedFloat(sign, 0, BigInteger.ZERO, true, format);
        }

        int exp10Int = (int) exp10;
        BigInteger num;
        BigInteger den;
        if (exp10Int >= 0) {
            num = coeff.multiply(FIVE.pow(exp10Int));
            den = BigInteger.ONE;
        } else {
            num = coeff;
            den = FIVE.pow(-exp10Int);
        }

        int k = num.bitLength() - den.bitLength();
        while (compareWithPow2(num, den, k) < 0) {
            k--;
        }
        while (compareWithPow2(num, den, k + 1) >= 0) {
            k++;
        }

        int e = k + exp10Int;
        if (e > maxExp + 1) {
            return new EncodedFloat(sign, (1 << expBits) - 1, BigInteger.ZERO, false, format);
        }
        if (e < minExp - fracBits - 2) {
            return new EncodedFloat(sign, 0, BigInteger.ZERO, true, format);
        }

        int p2;
        int targetExp;
        if (e >= minExp) {
            p2 = exp10Int - (e - (prec - 1));
            targetExp = e;
        } else {
            p2 = exp10Int - (minExp - fracBits);
            targetExp = minExp - 1;
        }

        BigInteger snum = p2 >= 0 ? num.shiftLeft(p2) : num;
        BigInteger sden = p2 >= 0 ? den : den.shiftLeft(-p2);

        BigInteger[] qr = snum.divideAndRemainder(sden);
        BigInteger q = qr[0];
        BigInteger rem = qr[1];

        int cmpHalf = rem.shiftLeft(1).compareTo(sden);
        if (cmpHalf > 0 || (cmpHalf == 0 && q.testBit(0))) {
            q = q.add(BigInteger.ONE);
        }

        return finalizeEncoded(sign, q, targetExp, minExp, maxExp, bias, expBits, fracBits, format);
    }

    private static int compareWithPow2(BigInteger num, BigInteger den, int pow2) {
        if (pow2 >= 0) {
            return num.compareTo(den.shiftLeft(pow2));
        }
        return num.shiftLeft(-pow2).compareTo(den);
    }

    private static EncodedFloat finalizeEncoded(
            int sign,
            BigInteger q,
            int targetExp,
            int minExp,
            int maxExp,
            int bias,
            int expBits,
            int fracBits,
            PrimitiveType format
    ) {
        int prec = fracBits + 1;
        if (targetExp < minExp) {
            if (q.bitLength() > fracBits) {
                // Subnormal rounded up to smallest normal
                return new EncodedFloat(sign, 1, BigInteger.ZERO, true, format);
            }
            return new EncodedFloat(sign, 0, q, true, format);
        }
        if (q.bitLength() > prec) {
            q = q.shiftRight(1);
            targetExp++;
        }
        if (targetExp > maxExp) {
            return new EncodedFloat(sign, (1 << expBits) - 1, BigInteger.ZERO, false, format);
        }
        BigInteger fracMask = BigInteger.ONE.shiftLeft(fracBits).subtract(BigInteger.ONE);
        return new EncodedFloat(sign, targetExp + bias, q.and(fracMask), true, format);
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a);
        return i >= 0 ? i : s.indexOf(b);
    }

    private static long parseClampedExponent(String expStr) {
        if (expStr.isEmpty()) {
            throw new IllegalArgumentException("Empty exponent");
        }
        try {
            return Long.parseLong(expStr);
        } catch (NumberFormatException e) {
            // Very large exponent like 1e99999999999999999999: clamp to +/-1_000_000_000
            boolean neg = expStr.startsWith("-");
            int start = (neg || expStr.startsWith("+")) ? 1 : 0;
            if (start >= expStr.length()) {
                throw new IllegalArgumentException("Invalid exponent: " + expStr);
            }
            for (int i = start; i < expStr.length(); i++) {
                char c = expStr.charAt(i);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException("Invalid exponent: " + expStr);
                }
            }
            return neg ? -1_000_000_000L : 1_000_000_000L;
        }
    }
}