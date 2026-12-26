package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

public record HasCheckExpression(
        Expression expression,
        Token operator,
        boolean writable,
        MarType attributeType,
        Token bindingName
) implements Expression {

    public boolean hasBinding() {
        return bindingName != null;
    }

    @Override
    public Position pos() {
        return expression.pos().to(bindingName != null ? bindingName.pos() : attributeType.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitHasCheckExpression(this, context);
    }
}