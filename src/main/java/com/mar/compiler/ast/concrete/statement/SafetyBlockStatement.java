package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;

/**
 * Lexical safety context block statement: {@code unsafe { ... }} or {@code safe { ... }}.
 */
public record SafetyBlockStatement(Token keyword, boolean isUnsafe, BlockStatement body) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSafetyBlockStatement(this, context);
    }
}
