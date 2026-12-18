package com.mar.compiler.semantic.type;

public enum StringSemanticType implements SemanticType {
    INSTANCE;

    @Override
    public String displayName() {
        return "string";
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}