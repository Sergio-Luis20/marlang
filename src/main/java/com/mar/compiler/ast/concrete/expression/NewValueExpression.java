package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

/**
 * Explicit heap boxing of any sized value expression into a managed ARC reference {@code T^}:
 * {@code new (expr)}.
 */
public record NewValueExpression(Token keyword, Expression value, Token closeParen) implements Expression {
    @Override
    public Position pos() {
        return closeParen != null ? keyword.pos().to(closeParen.pos()) : keyword.pos().to(value.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewValueExpression(this, context);
    }
}
