package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

/**
 * Stackless suspension expression {@code await expr} awaiting a {@code core.Promise<T>}.
 */
public record AwaitExpression(Token keyword, Expression operand) implements Expression {

    @Override
    public Position pos() {
        return keyword.pos().to(operand.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAwaitExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return true;
    }
}
