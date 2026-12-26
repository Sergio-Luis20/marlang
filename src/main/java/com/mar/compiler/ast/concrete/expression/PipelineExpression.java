package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record PipelineExpression(Expression left, Token operator, Expression right) implements Expression {
    @Override
    public Position pos() {
        return left.pos().to(right.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitPipelineExpression(this, context);
    }
}
