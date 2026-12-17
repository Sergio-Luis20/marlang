package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;

import java.util.List;

public record SwitchStatement(Token keyword, Expression condition, List<SwitchCase> cases) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSwitchStatement(this, context);
    }
}
