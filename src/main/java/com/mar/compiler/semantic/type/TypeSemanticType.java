package com.mar.compiler.semantic.type;

/**
 * First-class runtime type handle ({@code type}), lowered to a nullable pointer to {@code %__mar_typeinfo}.
 */
public final class TypeSemanticType implements SemanticType {

    public static final TypeSemanticType INSTANCE = new TypeSemanticType();

    private TypeSemanticType() {
    }

    @Override
    public String displayName() {
        return "type";
    }

    @Override
    public boolean isNullable() {
        return true;
    }

    @Override
    public String toString() {
        return "type";
    }
}
