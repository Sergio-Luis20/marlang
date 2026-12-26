package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record WildcardType(
        Token questionToken,
        BoundKind boundKind,
        MarType bound
) implements MarType {

    public enum BoundKind {
        UNBOUNDED,
        EXTENDS,
        SUPER
    }

    public WildcardType(Token questionToken) {
        this(questionToken, BoundKind.UNBOUNDED, null);
    }

    @Override
    public Position pos() {
        return bound != null ? questionToken.pos().to(bound.pos()) : questionToken.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitWildcardType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return bound != null ? bound.simpleType() : null;
    }
}