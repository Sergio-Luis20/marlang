package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.semantic.type.SemanticType;

/**
 * Resolved static constant or static method on a primitive type
 * (e.g. {@code int.MAX_VALUE}, {@code double.NAN}, {@code double.POS_INF}, {@code double.NEG_INF}, {@code double.isNaN(x)}, {@code int.parse("123")}).
 */
public record PrimitiveStaticMember(
        SemanticType owner,
        Kind kind,
        String name,
        SemanticType type
) {
    public enum Kind {
        MIN_VALUE,
        MAX_VALUE,
        BITS,
        BYTES,
        NAN,
        POS_INF,
        NEG_INF,
        MIN_NORMAL,
        IS_NAN,
        IS_INFINITE,
        IS_FINITE,
        PARSE,
        STRING_FROM_BYTES,
        STRING_FROM_C_STRING
    }

    public boolean isMethod() {
        return switch (kind) {
            case IS_NAN, IS_INFINITE, IS_FINITE, PARSE, STRING_FROM_BYTES, STRING_FROM_C_STRING -> true;
            default -> false;
        };
    }
}