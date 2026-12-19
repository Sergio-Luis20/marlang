package com.mar.compiler.semantic.symbol;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Set;

public sealed interface Symbol permits VariableSymbol, FunctionSymbol, TypeSymbol, FieldSymbol {

    String name();

    SemanticType type();

    Set<TokenType> modifiers();

    Position declarationPos();

    default boolean isExtern() {
        return modifiers().contains(TokenType.KW_EXTERN);
    }

    default boolean isConst() {
        return modifiers().contains(TokenType.KW_CONST);
    }

    default boolean isModulePrivate() {
        return modifiers().contains(TokenType.KW_PRIVATE);
    }

    default boolean isModuleInternal() {
        return modifiers().contains(TokenType.KW_INTERNAL);
    }
}