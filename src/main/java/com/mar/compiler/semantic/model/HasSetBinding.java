package com.mar.compiler.semantic.model;

import com.mar.compiler.ast.concrete.expression.HasCheckExpression;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.SemanticType;

public record HasSetBinding(
        VariableSymbol receiverVariable,
        String bindingName,
        SemanticType attributeType,
        HasCheckExpression originExpr,
        VariableSymbol handleEntrySlot,
        VariableSymbol handleReceiverSlot
) {
}