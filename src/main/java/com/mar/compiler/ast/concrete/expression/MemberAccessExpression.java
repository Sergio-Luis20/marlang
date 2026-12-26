package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record MemberAccessExpression(
        Expression object,
        List<MarType> objectTypeArguments,
        Token identifier,
        boolean safe,
        boolean directThis
) implements Expression {

    public MemberAccessExpression {
        objectTypeArguments = List.copyOf(objectTypeArguments);
    }

    public MemberAccessExpression(Expression object, Token identifier, boolean safe, boolean directThis) {
        this(object, List.of(), identifier, safe, directThis);
    }

    public MemberAccessExpression(Expression object, Token identifier, boolean safe) {
        this(object, List.of(), identifier, safe, false);
    }

    public boolean hasObjectTypeArguments() {
        return !objectTypeArguments.isEmpty();
    }

    @Override
    public Position pos() {
        return object.pos().to(identifier.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitMemberAccessExpression(this, context);
    }
}