package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record MemberAccessExpression(
        Expression object,
        Token identifier,
        boolean safe,
        boolean directThis
) implements Expression {
    public MemberAccessExpression(Expression object, Token identifier, boolean safe) {
        this(object, identifier, safe, false);
    }

    @Override
    public Position pos() {
        return object.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitMemberAccessExpression(this, context);
    }
}
