package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;

public record ContinueStatement(Token keyword, Token label) implements Statement {
    @Override
    public Position pos() {
        return label != null ? keyword.pos().to(label.pos()) : keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitContinueStatement(this, context);
    }
}
