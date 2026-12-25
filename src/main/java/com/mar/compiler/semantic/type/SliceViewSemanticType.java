package com.mar.compiler.semantic.type;

import java.util.Objects;

/**
 * Built-in ARC-safe slice view value type {@code Slice<T>} (24 bytes: {@code { T* buffer, ulong length, ptr owner }}),
 * returned by slicing operations ({@code arr[a..b]}) so subslices keep the parent ARC buffer alive without
 * bloating root {@code T[]} fat pointers beyond 16 bytes.
 */
public record SliceViewSemanticType(SemanticType elementType) implements SemanticType {
    public SliceViewSemanticType {
        Objects.requireNonNull(elementType, "elementType cannot be null");
    }

    @Override
    public String displayName() {
        return "Slice<" + elementType.displayName() + ">";
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}
