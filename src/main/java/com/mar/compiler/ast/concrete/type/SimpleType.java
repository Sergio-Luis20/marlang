package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record SimpleType(
        Token qualifier,
        Token type,
        boolean isPrimitive,
        boolean sealed,
        boolean constFields
) implements MarType {

    public SimpleType(Token qualifier, Token type, boolean isPrimitive) {
        this(qualifier, type, isPrimitive, false, false);
    }

    public SimpleType(Token type, boolean isPrimitive) {
        this(null, type, isPrimitive, false, false);
    }

    public boolean isQualified() {
        return qualifier != null;
    }

    public SimpleType withSealed(boolean newSealed) {
        return new SimpleType(qualifier, type, isPrimitive, newSealed, constFields);
    }

    public SimpleType withConstFields(boolean newConstFields) {
        return new SimpleType(qualifier, type, isPrimitive, sealed, newConstFields);
    }

    @Override
    public Position pos() {
        return qualifier != null ? qualifier.pos().to(type.pos()) : type.pos();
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