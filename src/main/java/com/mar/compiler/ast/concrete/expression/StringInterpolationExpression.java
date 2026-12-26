package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

import java.util.List;

/**
 * Interpolated string expression, e.g. {@code "hi \{name}, x=\{a + b}!"}.
 * Always satisfies {@code literalParts.size() == expressions.size() + 1}.
 */
public record StringInterpolationExpression(
        List<Token> literalParts,
        List<Expression> expressions
) implements Expression {

    public StringInterpolationExpression {
        literalParts = List.copyOf(literalParts);
        expressions = List.copyOf(expressions);
        if (literalParts.size() != expressions.size() + 1) {
            throw new IllegalArgumentException(
                    "StringInterpolationExpression requires literalParts.size() == expressions.size() + 1"
            );
        }
    }

    @Override
    public Position pos() {
        return literalParts.getFirst().pos().to(literalParts.getLast().pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitStringInterpolationExpression(this, context);
    }
}