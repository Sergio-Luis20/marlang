package com.mar.compiler.semantic.type;

/**
 * Runtime-typed dynamic value produced by reading a field on a dynamic {@code dummy}
 * ({@code d.x}, {@code d.get("x")}), calling {@code staticDummy.get("x")}, or binding an untyped
 * destructured parameter field ({@code void f({ x, y })}).
 */
public final class DynamicValueType implements SemanticType {

    public static final DynamicValueType INSTANCE = new DynamicValueType();

    private DynamicValueType() {
    }

    @Override
    public String displayName() {
        return "dynamic";
    }

    @Override
    public boolean isNullable() {
        return true;
    }

    @Override
    public String toString() {
        return "dynamic";
    }
}