package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.type.IeeeFloatCodec;
import com.mar.compiler.semantic.type.PrimitiveType;

import java.math.BigDecimal;
import java.math.BigInteger;

public sealed interface DecodedLiteral permits
        DecodedLiteral.IntLiteral,
        DecodedLiteral.FloatLiteral,
        DecodedLiteral.CharLiteral,
        DecodedLiteral.BoolLiteral,
        DecodedLiteral.StringLiteral,
        DecodedLiteral.NullLiteral {

    enum StringPrefix {
        NONE,
        C,
        RAW
    }

    record IntLiteral(BigInteger value) implements DecodedLiteral {
    }

    record FloatLiteral(
            BigDecimal value,
            double approxDouble,
            boolean isHexFloat,
            String rawText
    ) implements DecodedLiteral {

        public FloatLiteral(BigDecimal value, double approxDouble, boolean isHexFloat) {
            this(value, approxDouble, isHexFloat, value != null ? value.toPlainString() : Double.toString(approxDouble));
        }

        public boolean fitsIn(PrimitiveType targetFloat) {
            return IeeeFloatCodec.fitsFinite(rawText, isHexFloat, targetFloat);
        }
    }

    record CharLiteral(int codePoint) implements DecodedLiteral {
    }

    record BoolLiteral(boolean value) implements DecodedLiteral {
    }

    record StringLiteral(StringPrefix prefix, String value) implements DecodedLiteral {
    }

    enum NullLiteral implements DecodedLiteral {
        INSTANCE
    }
}