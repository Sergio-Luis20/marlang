package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

import java.util.List;
import java.util.Objects;

public record IndexExpression(Expression target, List<Expression> indices, Token closeBracketToken) implements Expression {
    public IndexExpression {
        Objects.requireNonNull(target, "target cannot be null");
        indices = List.copyOf(Objects.requireNonNull(indices, "indices cannot be null"));
        if (indices.isEmpty()) {
            throw new IllegalArgumentException("IndexExpression requires at least one index");
        }
    }

    public IndexExpression(Expression target, Expression index, Token closeBracketToken) {
        this(target, List.of(index), closeBracketToken);
    }

    public Expression index() {
        return indices.getFirst();
    }

    public boolean isMultiIndex() {
        return indices.size() > 1;
    }

    @Override
    public Position pos() {
        return closeBracketToken != null
                ? target.pos().to(closeBracketToken.pos())
                : target.pos().to(indices.getLast().pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitIndexExpression(this, context);
    }
}
