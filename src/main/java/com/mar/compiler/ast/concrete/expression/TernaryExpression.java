package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record TernaryExpression(Expression condition, Expression thenBranch, Expression elseBranch) implements Expression {
    @Override
    public Position pos() {
        return condition.pos().to(elseBranch.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitTernaryExpression(this, context);
    }
}
