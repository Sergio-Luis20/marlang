package com.mar.compiler.semantic.type;

public enum ObjectSemanticType implements SemanticType {
    INSTANCE;

    @Override
    public String displayName() {
        return "object";
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}