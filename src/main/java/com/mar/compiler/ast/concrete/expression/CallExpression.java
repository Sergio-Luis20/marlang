package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record CallExpression(
        Expression callee,
        List<MarType> typeArguments,
        boolean diamond,
        List<Expression> arguments,
        Token closeParenToken
) implements Expression {

    public CallExpression {
        typeArguments = List.copyOf(typeArguments);
        arguments = List.copyOf(arguments);
    }

    public CallExpression(Expression callee, List<Expression> arguments, Token closeParenToken) {
        this(callee, List.of(), false, arguments, closeParenToken);
    }

    public boolean hasExplicitTypeArguments() {
        return !typeArguments.isEmpty() || diamond;
    }

    @Override
    public Position pos() {
        return closeParenToken != null ? callee.pos().to(closeParenToken.pos()) : callee.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitCallExpression(this, context);
    }
}