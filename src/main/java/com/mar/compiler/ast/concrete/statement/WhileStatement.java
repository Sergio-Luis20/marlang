package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

public record WhileStatement(Token keyword, Expression condition, Statement body, Statement elseBody) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos().to(elseBody != null ? elseBody.pos() : body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitWhileStatement(this, context);
    }
}
