package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

/**
 * Synchronous execution context switch onto an {@code Executor}:
 * {@code swap (exec) { ... }}, {@code swap (exec) stmt}, or {@code swap (exec) -> expr}.
 */
public record SwapExpression(
        Token keyword,
        Expression executor,
        Statement body,
        Expression arrowExpression
) implements Expression {

    public SwapExpression(Token keyword, Expression executor, Statement body) {
        this(keyword, executor, body, null);
    }

    public boolean isArrowExpression() {
        return arrowExpression != null;
    }

    @Override
    public Position pos() {
        return keyword.pos().to(body != null ? body.pos() : (arrowExpression != null ? arrowExpression.pos() : executor.pos()));
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSwapExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return arrowExpression != null;
    }
}
