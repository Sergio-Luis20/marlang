package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.statement.BlockStatement;

/**
 * Stackless async block expression {@code async { ... }} evaluating to a lazy {@code core.Promise<T>}.
 */
public record AsyncBlockExpression(Token keyword, BlockStatement body) implements Expression {

    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAsyncBlockExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return false;
    }
}
