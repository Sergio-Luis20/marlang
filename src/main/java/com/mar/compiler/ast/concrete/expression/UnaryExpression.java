package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

public record UnaryExpression(Token operator, Expression operand) implements Expression {
    @Override
    public Position pos() {
        Position opPos = operator.pos(); Position argPos = operand.pos(); return (opPos.row() < argPos.row() || (opPos.row() == argPos.row() && opPos.col() <= argPos.col())) ? opPos.to(argPos) : argPos.to(opPos);
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitUnaryExpression(this, context);
    }
}
