package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

public record HasResolution(
        Kind kind,
        CompositeSemanticType resolvedOwner,
        FieldSymbol field,
        CompositeSemanticType.PropertyInfo property,
        FunctionSymbol method,
        SemanticType actualAttributeType,
        boolean needsNullCheck
) {

    public enum Kind {
        ALWAYS_FALSE,
        STATIC_FIELD,
        STATIC_PROPERTY,
        STATIC_RECORD_ACCESSOR,
        STATIC_METHOD,
        DYNAMIC
    }

    public static HasResolution alwaysFalse() {
        return new HasResolution(Kind.ALWAYS_FALSE, null, null, null, null, null, false);
    }

    public static HasResolution dynamic(boolean needsNullCheck) {
        return new HasResolution(Kind.DYNAMIC, null, null, null, null, null, needsNullCheck);
    }

    public static HasResolution staticField(CompositeSemanticType owner, FieldSymbol field, boolean needsNullCheck) {
        return new HasResolution(Kind.STATIC_FIELD, owner, field, null, null, field.type(), needsNullCheck);
    }

    public static HasResolution staticProperty(
            CompositeSemanticType owner,
            CompositeSemanticType.PropertyInfo property,
            boolean needsNullCheck
    ) {
        return new HasResolution(Kind.STATIC_PROPERTY, owner, null, property, null, property.type(), needsNullCheck);
    }

    public static HasResolution staticRecordAccessor(
            CompositeSemanticType owner,
            FunctionSymbol accessor,
            SemanticType actualType,
            boolean needsNullCheck
    ) {
        return new HasResolution(Kind.STATIC_RECORD_ACCESSOR, owner, null, null, accessor, actualType, needsNullCheck);
    }

    public static HasResolution staticMethod(
            CompositeSemanticType owner,
            FunctionSymbol method,
            SemanticType delegateType,
            boolean needsNullCheck
    ) {
        return new HasResolution(Kind.STATIC_METHOD, owner, null, null, method, delegateType, needsNullCheck);
    }
}