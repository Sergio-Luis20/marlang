package com.mar.compiler.semantic.type;

/**
 * Granular {@code const} / {@code weak} qualifier attached to a type node (e.g., {@code const int*},
 * {@code weak User[]}, {@code Slice<const byte>}).
 */
public record QualifiedSemanticType(
        SemanticType innerType,
        boolean isConst,
        boolean isWeak
) implements SemanticType {

    public static SemanticType of(SemanticType inner, boolean isConst, boolean isWeak) {
        if (inner == null || inner.isError()) {
            return inner;
        }
        if (inner instanceof QualifiedSemanticType q) {
            boolean c = q.isConst || isConst;
            boolean w = q.isWeak || isWeak;
            return (c || w) ? new QualifiedSemanticType(q.innerType, c, w) : q.innerType;
        }
        return (isConst || isWeak) ? new QualifiedSemanticType(inner, isConst, isWeak) : inner;
    }

    public static SemanticType withConst(SemanticType inner) {
        return of(inner, true, false);
    }

    public static SemanticType withWeak(SemanticType inner) {
        return of(inner, false, true);
    }

    public static SemanticType unwrap(SemanticType type) {
        return type instanceof QualifiedSemanticType q ? q.innerType : type;
    }

    public static boolean isConst(SemanticType type) {
        return type instanceof QualifiedSemanticType q && q.isConst;
    }

    public static boolean isWeak(SemanticType type) {
        return type instanceof QualifiedSemanticType q && q.isWeak;
    }

    @Override
    public String displayName() {
        StringBuilder sb = new StringBuilder();
        if (isConst) sb.append("const ");
        if (isWeak) sb.append("weak ");
        sb.append(innerType.displayName());
        return sb.toString();
    }

    @Override
    public boolean isNullable() { return innerType.isNullable(); }

    @Override
    public boolean isError() { return innerType.isError(); }

    @Override
    public boolean isNumeric() { return innerType.isNumeric(); }

    @Override
    public boolean isInteger() { return innerType.isInteger(); }

    @Override
    public boolean isSignedInteger() { return innerType.isSignedInteger(); }

    @Override
    public boolean isUnsignedInteger() { return innerType.isUnsignedInteger(); }

    @Override
    public boolean isFloating() { return innerType.isFloating(); }

    @Override
    public boolean isBoolean() { return innerType.isBoolean(); }

    @Override
    public boolean isChar() { return innerType.isChar(); }

    @Override
    public boolean isVoid() { return innerType.isVoid(); }
}
