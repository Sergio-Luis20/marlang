package com.mar.compiler.semantic.symbol;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.FunctionSemanticType;

import java.util.List;
import java.util.Set;

public record FunctionSymbol(
        String name,
        FunctionSemanticType signature,
        List<String> parameterNames,
        Set<TokenType> modifiers,
        Position declarationPos,
        boolean hasBody,
        List<CompositeSemanticType> thrownTypes,
        boolean unsafeCall
) implements Symbol {

    public FunctionSymbol {
        parameterNames = List.copyOf(parameterNames);
        modifiers = Set.copyOf(modifiers);
        thrownTypes = List.copyOf(thrownTypes);
    }

    public FunctionSymbol(
            String name,
            FunctionSemanticType signature,
            List<String> parameterNames,
            Set<TokenType> modifiers,
            Position declarationPos,
            boolean hasBody
    ) {
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, List.of(), false);
    }

    public FunctionSymbol(
            String name,
            FunctionSemanticType signature,
            List<String> parameterNames,
            Set<TokenType> modifiers,
            Position declarationPos,
            boolean hasBody,
            List<CompositeSemanticType> thrownTypes
    ) {
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, thrownTypes, false);
    }

    public boolean isUnsafeCall() {
        return unsafeCall;
    }

    @Override
    public FunctionSemanticType type() {
        return signature;
    }

    public boolean isInline() {
        return modifiers.contains(TokenType.KW_INLINE);
    }

    public boolean isVariadic() {
        return signature.variadic();
    }

    public boolean isBodylessDefault() {
        return modifiers.contains(TokenType.KW_DEFAULT) && !hasBody;
    }

    public boolean hasSameParameterSignature(FunctionSymbol other) {
        return this.signature.hasSameParameterSignature(other.signature);
    }
}