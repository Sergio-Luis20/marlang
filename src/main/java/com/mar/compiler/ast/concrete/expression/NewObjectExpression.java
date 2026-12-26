package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record NewObjectExpression(
        Token keyword,
        MarType targetType,
        List<Expression> arguments,
        Token closeParenToken
) implements Expression {
    @Override
    public Position pos() {
        return closeParenToken != null ? keyword.pos().to(closeParenToken.pos()) : keyword.pos().to(targetType.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewObjectExpression(this, context);
    }
}
