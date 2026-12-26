package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;

/**
 * Single operand binding inside an inline {@code asm} {@code with { ... }} clause.
 * Supports inputs ({@code name => expr}, {@code in "r" name => expr}),
 * outputs ({@code -> name => lvalue}, {@code out "=&r" name => lvalue}),
 * and read-modify-write operands ({@code inout name => lvalue}, {@code "+r" name => lvalue}).
 */
public record AsmBinding(
        Direction direction,
        Token constraint,
        Token placeholder,
        Expression expression
) {
    public enum Direction {
        IN,
        OUT,
        INOUT
    }

    public AsmBinding(Token placeholder, Expression expression) {
        this(Direction.IN, null, placeholder, expression);
    }

    public boolean hasExplicitConstraint() {
        return constraint != null;
    }

    public Position pos() {
        return constraint != null ? constraint.pos() : placeholder.pos();
    }
}
