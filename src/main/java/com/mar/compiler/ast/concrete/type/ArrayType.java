package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record ArrayType(MarType baseType) implements MarType {
    @Override
    public Position pos() {
        return baseType.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitArrayType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return baseType.simpleType();
    }
}
