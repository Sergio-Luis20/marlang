package com.mar.compiler.semantic.type;

public enum NullType implements SemanticType {
    INSTANCE;

    @Override
    public String displayName() {
        return "null";
    }

    @Override
    public boolean isNullable() {
        return true;
    }
}