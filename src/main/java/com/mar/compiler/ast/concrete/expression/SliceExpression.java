package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record SliceExpression(
        Expression target,
        Expression start,
        Token operator,
        Expression end,
        Token closeBracketToken
) implements Expression {
    @Override
    public Position pos() {
        return target.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSliceExpression(this, context);
    }
}