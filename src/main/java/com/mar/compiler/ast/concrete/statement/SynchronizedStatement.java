package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

/**
 * Reentrant monitor synchronization block ({@code synchronized (lockObj) { ... }}).
 * Provides full happens-before acquire/release barriers and deterministic unlocking on
 * normal exit, control-flow jumps, and exception unwinding.
 */
public record SynchronizedStatement(Token keyword, Expression lockExpression, BlockStatement body) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSynchronizedStatement(this, context);
    }
}
