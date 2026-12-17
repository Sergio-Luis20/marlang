package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record BlockExpression(Position pos, List<Statement> statements) implements Expression {
    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitBlockExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return false;
    }
}
