package com.mar.compiler.semantic.symbol;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.type.CompositeSemanticType;

import java.util.Objects;
import java.util.Set;

public record TypeSymbol(CompositeSemanticType type) implements Symbol {

    public TypeSymbol {
        Objects.requireNonNull(type, "type cannot be null");
    }

    @Override
    public String name() {
        return type.name();
    }

    @Override
    public Set<TokenType> modifiers() {
        return type.modifiers();
    }

    @Override
    public Position declarationPos() {
        return type.declarationPos();
    }
}