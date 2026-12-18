package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.List;

public record CVariadicCallInfo(
        FunctionSymbol target,
        List<SemanticType> promotedArgumentTypes
) {
    public CVariadicCallInfo {
        promotedArgumentTypes = List.copyOf(promotedArgumentTypes);
    }
}