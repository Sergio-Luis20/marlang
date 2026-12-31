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
        boolean unsafeCall,
        InlineMode inlineMode,
        String intrinsicName
) implements Symbol {

    public enum InlineMode {
        NONE,
        HINT,
        ALWAYS,
        NEVER
    }

    public FunctionSymbol {
        parameterNames = List.copyOf(parameterNames);
        modifiers = Set.copyOf(modifiers);
        thrownTypes = List.copyOf(thrownTypes);
        if (inlineMode == null) {
            inlineMode = InlineMode.NONE;
        }
    }

    public FunctionSymbol(
            String name,
            FunctionSemanticType signature,
            List<String> parameterNames,
            Set<TokenType> modifiers,
            Position declarationPos,
            boolean hasBody
    ) {
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, List.of(), false, InlineMode.NONE, null);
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
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, thrownTypes, false, InlineMode.NONE, null);
    }

    public FunctionSymbol(
            String name,
            FunctionSemanticType signature,
            List<String> parameterNames,
            Set<TokenType> modifiers,
            Position declarationPos,
            boolean hasBody,
            List<CompositeSemanticType> thrownTypes,
            boolean unsafeCall
    ) {
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, thrownTypes, unsafeCall, InlineMode.NONE, null);
    }

    public FunctionSymbol(
            String name,
            FunctionSemanticType signature,
            List<String> parameterNames,
            Set<TokenType> modifiers,
            Position declarationPos,
            boolean hasBody,
            List<CompositeSemanticType> thrownTypes,
            boolean unsafeCall,
            InlineMode inlineMode
    ) {
        this(name, signature, parameterNames, modifiers, declarationPos, hasBody, thrownTypes, unsafeCall, inlineMode, null);
    }

    public boolean isIntrinsic() {
        return intrinsicName != null && !intrinsicName.isEmpty();
    }

    public boolean isUnsafeCall() {
        return unsafeCall;
    }

    @Override
    public FunctionSemanticType type() {
        return signature;
    }

    public boolean isInline() {
        return inlineMode == InlineMode.HINT || inlineMode == InlineMode.ALWAYS;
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
