package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record ForStatement(Token keyword, Statement initializer, Expression condition, List<Expression> updates, Statement body) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitForStatement(this, context);
    }
}
