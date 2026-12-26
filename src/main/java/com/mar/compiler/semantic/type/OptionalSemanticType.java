package com.mar.compiler.semantic.type;

/**
 * Native stack-allocated optional value type ({@code T?}), lowered to {@code { i1, <T> }}.
 * Restricted to non-nullable value types (primitives except {@code void}, structs, unions,
 * enums, strings, slices, fixed arrays, and structural dummies).
 */
public record OptionalSemanticType(SemanticType innerType) implements SemanticType {

    @Override
    public String displayName() {
        return innerType.displayName() + "?";
    }

    @Override
    public boolean isNullable() {
        return true;
    }
}
