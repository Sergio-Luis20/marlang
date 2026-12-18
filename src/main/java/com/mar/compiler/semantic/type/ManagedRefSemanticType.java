package com.mar.compiler.semantic.type;

import java.util.Objects;

public record ManagedRefSemanticType(SemanticType target) implements SemanticType {
    public ManagedRefSemanticType {
        Objects.requireNonNull(target, "target cannot be null");
    }

    @Override
    public String displayName() {
        return target.displayName() + "^";
    }

    @Override
    public boolean isNullable() {
        return true;
    }
}