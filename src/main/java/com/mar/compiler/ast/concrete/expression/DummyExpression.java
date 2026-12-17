package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record DummyExpression(Position pos, List<Statement> variables) implements Expression {
    @Override
    public Position pos() {
        return pos;
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitDummyExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return false;
    }
}
