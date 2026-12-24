package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record TypeParameter(
        Token name,
        BoundKind boundKind,
        List<MarType> bounds,
        List<HasConstraint> hasConstraints
) {
    public enum BoundKind {
        NONE,
        EXTENDS,
        SUPER
    }

    public record HasConstraint(
            Position pos,
            boolean writable,
            MarType attributeType,
            Token bindingName
    ) {
        public boolean hasBinding() {
            return bindingName != null;
        }
    }

    public TypeParameter {
        bounds = List.copyOf(bounds);
        hasConstraints = List.copyOf(hasConstraints);
    }

    public TypeParameter(Token name, BoundKind boundKind, List<MarType> bounds) {
        this(name, boundKind, bounds, List.of());
    }

    public TypeParameter(Token name) {
        this(name, BoundKind.NONE, List.of(), List.of());
    }

    public Position pos() {
        return name.pos();
    }

    public boolean hasBounds() {
        return boundKind != BoundKind.NONE && !bounds.isEmpty();
    }

    public boolean hasHasConstraints() {
        return !hasConstraints.isEmpty();
    }
}