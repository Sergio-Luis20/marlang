package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.type.MarType;

public record NewArrayExpression(
        Token keyword,
        MarType elementType,
        Expression size,
        Token closeBracketToken
) implements Expression {
    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewArrayExpression(this, context);
    }
}
