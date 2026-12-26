package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

/**
 * Granular type qualifier wrapper ({@code const T}, {@code weak T}, {@code T* const}).
 */
public record QualifiedType(
        MarType baseType,
        boolean isConst,
        boolean isWeak,
        Position pos
) implements MarType {

    public QualifiedType(MarType baseType, boolean isConst, boolean isWeak) {
        this(baseType, isConst, isWeak, baseType.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitQualifiedType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return baseType.simpleType();
    }
}
