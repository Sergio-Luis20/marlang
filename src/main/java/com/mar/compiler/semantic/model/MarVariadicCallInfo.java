package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.SemanticType;

public record MarVariadicCallInfo(
        FunctionSymbol target,
        int variadicStartIndex,
        SemanticType elementType,
        boolean passSliceDirectly
) {
}