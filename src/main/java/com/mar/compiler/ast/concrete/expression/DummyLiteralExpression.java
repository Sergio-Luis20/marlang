package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;

import java.util.List;

/**
 * JS-style static/dynamic dummy literal:
 * {@code { username: "Fulano", registered: true }} or with optional explicit field types
 * {@code { float x: 1, int(int, int) sum: null }} / {@code { float x, float y }}.
 */
public record DummyLiteralExpression(
        Position pos,
        List<DummyFieldInit> fields,
        Token closeBraceToken
) implements Expression {

    public record DummyFieldInit(MarType explicitType, Token name, Expression value) {
        public Position pos() {
            return explicitType != null ? explicitType.pos() : name.pos();
        }

        public boolean hasExplicitType() {
            return explicitType != null;
        }

        public boolean hasValue() {
            return value != null;
        }
    }

    public DummyLiteralExpression {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitDummyLiteralExpression(this, context);
    }
}