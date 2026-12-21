package com.mar.compiler.semantic.type;

/**
 * Dynamic JS-like runtime-typed {@code dummy} object (managed heap reference, nullable).
 */
public final class DummySemanticType implements SemanticType {

    public static final DummySemanticType INSTANCE = new DummySemanticType();

    private DummySemanticType() {
    }

    @Override
    public String displayName() {
        return "dummy";
    }

    @Override
    public boolean isNullable() {
        return true;
    }

    @Override
    public String toString() {
        return "dummy";
    }
}