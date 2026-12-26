package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

public record NewArrayExpression(
        Token keyword,
        MarType elementType,
        Expression size,
        Token closeBracketToken
) implements Expression {
    @Override
    public Position pos() {
        return closeBracketToken != null ? keyword.pos().to(closeBracketToken.pos()) : keyword.pos().to(size.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewArrayExpression(this, context);
    }
}
