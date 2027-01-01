package com.mar.compiler.semantic.type;

public sealed interface SemanticType permits
        PrimitiveType,
        StringSemanticType,
        ObjectSemanticType,
        NullType,
        ErrorType,
        PointerSemanticType,
        ManagedRefSemanticType,
        SliceSemanticType,
        RectangularArraySemanticType,
        SliceViewSemanticType,
        FixedArraySemanticType,
        FunctionSemanticType,
        CompositeSemanticType,
        DummySemanticType,
        DynamicValueType,
        StructuralDummyType,
        TypeSemanticType,
        QualifiedSemanticType,
        OptionalSemanticType {

    String displayName();

    boolean isNullable();

    default boolean isError() {
        return false;
    }

    default boolean isNumeric() {
        return false;
    }

    default boolean isInteger() {
        return false;
    }

    default boolean isSignedInteger() {
        return false;
    }

    default boolean isUnsignedInteger() {
        return false;
    }

    default boolean isFloating() {
        return false;
    }

    default boolean isBoolean() {
        return false;
    }

    default boolean isChar() {
        return false;
    }

    default boolean isVoid() {
        return false;
    }
}