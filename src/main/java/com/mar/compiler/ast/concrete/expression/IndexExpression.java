package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record IndexExpression(Expression target, Expression index, Token closeBracketToken) implements Expression {
    @Override
    public Position pos() {
        return closeBracketToken != null ? target.pos().to(closeBracketToken.pos()) : target.pos().to(index.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitIndexExpression(this, context);
    }
}
