package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.BlockExpression;

import java.util.List;

public record BlockStatement(Position pos, List<Statement> statements) implements Statement {
    public BlockStatement(BlockExpression blockExpression) {
        this(blockExpression.pos(), blockExpression.statements());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitBlockStatement(this, context);
    }
}
