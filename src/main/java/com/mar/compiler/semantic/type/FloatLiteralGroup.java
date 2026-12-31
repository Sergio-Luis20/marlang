package com.mar.compiler.semantic.type;

import com.mar.compiler.semantic.model.DecodedLiteral;

import java.util.ArrayList;
import java.util.List;

/**
 * Compile-time set of untyped floating-point literals produced by a single
 * literal or a composite expression (such as {@code cond ? 1.5 : 2.5} or a
 * {@code yield} block) whose branches all yield untyped floating-point literals.
 */
public record FloatLiteralGroup(List<DecodedLiteral.FloatLiteral> literals) {

    public FloatLiteralGroup {
        literals = List.copyOf(literals);
    }

    public static FloatLiteralGroup single(DecodedLiteral.FloatLiteral literal) {
        return new FloatLiteralGroup(List.of(literal));
    }

    public static FloatLiteralGroup union(FloatLiteralGroup a, FloatLiteralGroup b) {
        List<DecodedLiteral.FloatLiteral> merged = new ArrayList<>(a.literals.size() + b.literals.size());
        merged.addAll(a.literals);
        merged.addAll(b.literals);
        return new FloatLiteralGroup(merged);
    }

    public boolean fitsFloat(PrimitiveType target) {
        if (literals.isEmpty() || !target.isFloating()) {
            return false;
        }
        for (DecodedLiteral.FloatLiteral fl : literals) {
            if (!target.fitsFloat(fl)) {
                return false;
            }
        }
        return true;
    }
}
