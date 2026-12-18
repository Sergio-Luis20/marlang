package com.mar.compiler.semantic.type;

import java.util.Objects;

public record SliceSemanticType(SemanticType elementType) implements SemanticType {
    public SliceSemanticType {
        Objects.requireNonNull(elementType, "elementType cannot be null");
    }

    @Override
    public String displayName() {
        return elementType.displayName() + "[]";
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}