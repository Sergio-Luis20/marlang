package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

public record ThrowStatement(
        Token keyword,
        Expression expression
) implements Statement {

    @Override
    public Position pos() {
        return expression != null ? keyword.pos().to(expression.pos()) : keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitThrowStatement(this, context);
    }
}