package com.mar.compiler.semantic.type;

import java.util.Objects;

public record PointerSemanticType(SemanticType pointee) implements SemanticType {
    public PointerSemanticType {
        Objects.requireNonNull(pointee, "pointee cannot be null");
    }

    @Override
    public String displayName() {
        return pointee.displayName() + "*";
    }

    @Override
    public boolean isNullable() {
        return true;
    }
}