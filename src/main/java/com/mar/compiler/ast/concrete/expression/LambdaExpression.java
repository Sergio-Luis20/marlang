package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.statement.BlockStatement;

import java.util.List;

/**
 * Java-style lambda expression:
 * {@code x -> expr}, {@code () -> expr}, {@code (a, b) -> expr}, {@code (int a, int b) -> { ... }}.
 */
public record LambdaExpression(
        Position pos,
        List<LambdaParameter> parameters,
        Token arrow,
        Expression expressionBody,
        BlockStatement blockBody
) implements Expression {

    public record LambdaParameter(MarType explicitType, Token name) {
        public boolean hasExplicitType() {
            return explicitType != null;
        }
    }

    public LambdaExpression {
        parameters = List.copyOf(parameters);
    }

    public boolean isBlockBody() {
        return blockBody != null;
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return blockBody == null;
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitLambdaExpression(this, context);
    }
}
