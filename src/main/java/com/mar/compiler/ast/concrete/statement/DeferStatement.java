package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;

/**
 * Scope-exit deferred statement ({@code defer stmt;} or {@code defer { ... }}).
 * Executes in strict LIFO order when the enclosing block exits normally, via control flow
 * ({@code return}/{@code break}/{@code continue}/{@code yield}), or during exception unwinding.
 */
public record DeferStatement(Token keyword, Statement body) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitDeferStatement(this, context);
    }
}
