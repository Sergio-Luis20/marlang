package com.mar.compiler.semantic.symbol;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Set;

public record VariableSymbol(
        String name,
        SemanticType type,
        Set<TokenType> modifiers,
        Position declarationPos,
        boolean isGlobal,
        boolean isParameter,
        boolean isVariadic
) implements Symbol {
    public VariableSymbol {
        modifiers = Set.copyOf(modifiers);
    }
}