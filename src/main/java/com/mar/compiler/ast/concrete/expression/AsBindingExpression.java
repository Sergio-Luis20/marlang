package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record AsBindingExpression(
        Expression expression,
        Token operator,
        Token bindingName
) implements Expression {

    @Override
    public Position pos() {
        return expression.pos().to(bindingName.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAsBindingExpression(this, context);
    }
}