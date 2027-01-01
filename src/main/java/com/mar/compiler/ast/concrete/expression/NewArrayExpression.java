package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

import java.util.List;
import java.util.Objects;

public record NewArrayExpression(
        Token keyword,
        MarType elementType,
        List<Expression> dimensions,
        Token closeBracketToken
) implements Expression {
    public NewArrayExpression {
        Objects.requireNonNull(keyword, "keyword cannot be null");
        Objects.requireNonNull(elementType, "elementType cannot be null");
        dimensions = List.copyOf(Objects.requireNonNull(dimensions, "dimensions cannot be null"));
        if (dimensions.isEmpty()) {
            throw new IllegalArgumentException("NewArrayExpression requires at least one dimension");
        }
    }

    public NewArrayExpression(
            Token keyword,
            MarType elementType,
            Expression size,
            Token closeBracketToken
    ) {
        this(keyword, elementType, List.of(size), closeBracketToken);
    }

    public Expression size() {
        return dimensions.getFirst();
    }

    public int rank() {
        return dimensions.size();
    }

    public boolean isRectangular() {
        return dimensions.size() > 1;
    }

    @Override
    public Position pos() {
        return closeBracketToken != null
                ? keyword.pos().to(closeBracketToken.pos())
                : keyword.pos().to(dimensions.getLast().pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitNewArrayExpression(this, context);
    }
}
