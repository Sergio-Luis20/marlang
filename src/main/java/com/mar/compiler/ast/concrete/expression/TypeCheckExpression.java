package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

public record TypeCheckExpression(
        Expression expression,
        Token operator,
        MarType targetType,
        Token bindingName
) implements Expression {

    public boolean hasBinding() {
        return bindingName != null;
    }

    @Override
    public Position pos() {
        return expression.pos().to(bindingName != null ? bindingName.pos() : targetType.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitTypeCheckExpression(this, context);
    }
}