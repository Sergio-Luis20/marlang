package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;

public record SimpleType(Token type, boolean isPrimitive) implements MarType {
    @Override
    public Position pos() {
        return type.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSimpleType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return this;
    }
}
