package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record TypeParameter(
        Token name,
        BoundKind boundKind,
        List<MarType> bounds
) {
    public enum BoundKind {
        NONE,
        EXTENDS,
        SUPER
    }

    public TypeParameter {
        bounds = List.copyOf(bounds);
    }

    public TypeParameter(Token name) {
        this(name, BoundKind.NONE, List.of());
    }

    public Position pos() {
        return name.pos();
    }

    public boolean hasBounds() {
        return boundKind != BoundKind.NONE && !bounds.isEmpty();
    }
}