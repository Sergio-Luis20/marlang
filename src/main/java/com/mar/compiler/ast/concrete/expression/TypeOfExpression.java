package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

/**
 * First-class runtime type query ({@code typeof(Type)} or {@code typeof(expr)}).
 * Evaluates to a {@code type} value pointing to the target's {@code %__mar_typeinfo}.
 */
public record TypeOfExpression(
        Token keyword,
        MarType targetType,
        Expression targetExpression,
        Token closeParen
) implements Expression {

    public TypeOfExpression(Token keyword, MarType targetType, Token closeParen) {
        this(keyword, targetType, null, closeParen);
    }

    public TypeOfExpression(Token keyword, Expression targetExpression, Token closeParen) {
        this(keyword, null, targetExpression, closeParen);
    }

    public boolean isTypeQuery() {
        return targetType != null;
    }

    @Override
    public Position pos() {
        return closeParen != null ? keyword.pos().to(closeParen.pos()) : keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitTypeOfExpression(this, context);
    }
}
