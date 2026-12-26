package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

/**
 * {@code sizeof(Type)} or {@code sizeof(Expression)} query.
 * Exactly one of {@code targetType} or {@code targetExpression} is non-null.
 */
public record SizeofExpression(
        Token keyword,
        MarType targetType,
        Expression targetExpression,
        Token closeParenToken
) implements Expression {

    public SizeofExpression(Token keyword, MarType targetType, Token closeParenToken) {
        this(keyword, targetType, null, closeParenToken);
    }

    public SizeofExpression(Token keyword, Expression targetExpression, Token closeParenToken) {
        this(keyword, null, targetExpression, closeParenToken);
    }

    public boolean isTypeQuery() {
        return targetType != null;
    }

    @Override
    public Position pos() {
        return closeParenToken != null ? keyword.pos().to(closeParenToken.pos()) : keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSizeofExpression(this, context);
    }
}