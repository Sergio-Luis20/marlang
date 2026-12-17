package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

import java.util.List;

public record CallExpression(Expression callee, List<Expression> arguments, Token closeParenToken) implements Expression {
    @Override
    public Position pos() {
        return callee.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitCallExpression(this, context);
    }
}
