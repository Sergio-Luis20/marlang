package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

public record IfStatement(
        Token keyword,
        Expression condition,
        Statement thenBranch,
        Statement elseBranch,
        boolean isConst
) implements Statement {

    public IfStatement(Token keyword, Expression condition, Statement thenBranch, Statement elseBranch) {
        this(keyword, condition, thenBranch, elseBranch, false);
    }

    @Override
    public Position pos() {
        return keyword.pos().to(elseBranch != null ? elseBranch.pos() : thenBranch.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitIfStatement(this, context);
    }
}
