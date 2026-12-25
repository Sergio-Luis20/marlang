package com.mar.compiler.semantic.type;

/**
 * Runtime-typed {@code dummy} reference (managed ARC heap reference, nullable, subtype of {@code object}).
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
        return displayName();
    }
}