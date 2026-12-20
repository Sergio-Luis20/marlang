package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record SimpleType(Token qualifier, Token type, boolean isPrimitive) implements MarType {

    public SimpleType(Token type, boolean isPrimitive) {
        this(null, type, isPrimitive);
    }

    public boolean isQualified() {
        return qualifier != null;
    }

    @Override
    public Position pos() {
        return qualifier != null ? qualifier.pos() : type.pos();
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