package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

/**
 * Heap-allocated managed POD initializer without constructors:
 * {@code new { username: "Foo" }}, {@code new User { username: "Foo" }},
 * {@code new { .x = 1, .y = 2 }}, or {@code new Point { 1, 2 }}.
 */
public record NewBraceExpression(
        Token keyword,
        MarType explicitType,
        Expression initializer
) implements Expression {

    public boolean hasExplicitType() {
        return explicitType != null;
    }

    @Override
    public Position pos() {
        return keyword.pos().to(initializer.pos());
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return initializer.requiresSemicolonInExprStmt();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewBraceExpression(this, context);
    }
}