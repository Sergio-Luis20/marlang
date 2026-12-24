package com.mar.compiler.semantic.type;

/**
 * Runtime-typed {@code dummy} reference (managed heap reference, nullable),
 * parameterized by layout sealing ({@code sealed dummy}) and field constness ({@code dummy const}).
 */
public final class DummySemanticType implements SemanticType {

    public static final DummySemanticType INSTANCE = new DummySemanticType(false, false);
    public static final DummySemanticType SEALED = new DummySemanticType(true, false);
    public static final DummySemanticType CONST_FIELDS = new DummySemanticType(false, true);
    public static final DummySemanticType SEALED_CONST = new DummySemanticType(true, true);

    private final boolean sealed;
    private final boolean constFields;

    private DummySemanticType(boolean sealed, boolean constFields) {
        this.sealed = sealed;
        this.constFields = constFields;
    }

    public static DummySemanticType of(boolean sealed, boolean constFields) {
        if (sealed) {
            return constFields ? SEALED_CONST : SEALED;
        }
        return constFields ? CONST_FIELDS : INSTANCE;
    }

    public boolean isSealed() {
        return sealed;
    }

    public boolean isConstFields() {
        return constFields;
    }

    @Override
    public String displayName() {
        if (sealed && constFields) return "sealed dummy const";
        if (sealed) return "sealed dummy";
        if (constFields) return "dummy const";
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