package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

import java.util.List;

/**
 * Inline struct/union initializer:
 * <ul>
 *   <li>Positional: {@code { 1, 2 }}</li>
 *   <li>Designated: {@code { .x = 10, .y = 20 }}</li>
 * </ul>
 */
public record InitializerExpression(
        Position pos,
        boolean designated,
        List<FieldInit> fields,
        Token closeBraceToken
) implements Expression {

    public record FieldInit(Token fieldName, Expression value) {
        public Position pos() {
            return fieldName != null ? fieldName.pos() : value.pos();
        }
    }

    public InitializerExpression {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitInitializerExpression(this, context);
    }
}