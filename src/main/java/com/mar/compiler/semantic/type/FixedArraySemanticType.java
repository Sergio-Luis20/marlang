package com.mar.compiler.semantic.type;

import java.util.Objects;

/**
 * Compile-time fixed-size array value type {@code T[N]} lowered to LLVM {@code [N x T]}.
 */
public record FixedArraySemanticType(SemanticType elementType, long length) implements SemanticType {
    public FixedArraySemanticType {
        Objects.requireNonNull(elementType, "elementType cannot be null");
        if (length < 0) {
            throw new IllegalArgumentException("Fixed array length cannot be negative: " + length);
        }
    }

    @Override
    public String displayName() {
        StringBuilder dims = new StringBuilder();
        SemanticType cur = this;
        while (cur instanceof FixedArraySemanticType(SemanticType type, long length1)) {
            dims.append('[').append(length1).append(']');
            cur = type;
        }
        return cur.displayName() + dims;
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}
