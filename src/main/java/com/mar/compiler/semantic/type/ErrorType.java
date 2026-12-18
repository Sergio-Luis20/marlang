package com.mar.compiler.semantic.type;

public enum ErrorType implements SemanticType {
    INSTANCE;

    @Override
    public String displayName() {
        return "<error>";
    }

    @Override
    public boolean isNullable() {
        return false;
    }

    @Override
    public boolean isError() {
        return true;
    }
}