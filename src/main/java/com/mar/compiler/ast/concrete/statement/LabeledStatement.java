package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;

public record LabeledStatement(Token label, Statement statement) implements Statement {
    @Override
    public Position pos() {
        return label.pos().to(statement.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitLabeledStatement(this, context);
    }
}
