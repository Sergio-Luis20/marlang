package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record AssignmentExpression(Expression target, Token operator, Expression value) implements Expression {
    @Override
    public Position pos() {
        return target.pos().to(value.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAssignmentExpression(this, context);
    }
}
