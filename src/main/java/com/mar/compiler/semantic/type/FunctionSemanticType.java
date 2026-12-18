package com.mar.compiler.semantic.type;

import java.util.List;
import java.util.Objects;

public record FunctionSemanticType(
        SemanticType returnType,
        List<SemanticType> parameterTypes,
        boolean variadic
) implements SemanticType {

    public FunctionSemanticType {
        Objects.requireNonNull(returnType, "returnType cannot be null");
        parameterTypes = List.copyOf(parameterTypes);
        if (variadic && parameterTypes.isEmpty()) {
            throw new IllegalArgumentException("Variadic function type must have at least one parameter.");
        }
    }

    public FunctionSemanticType(SemanticType returnType, List<SemanticType> parameterTypes) {
        this(returnType, parameterTypes, false);
    }

    public int minArity() {
        return variadic ? parameterTypes.size() - 1 : parameterTypes.size();
    }

    public SemanticType variadicElementType() {
        if (!variadic) {
            throw new IllegalStateException("Function type is not variadic.");
        }
        return parameterTypes.getLast();
    }

    public boolean hasSameParameterSignature(FunctionSemanticType other) {
        return this.variadic == other.variadic
                && this.parameterTypes.equals(other.parameterTypes);
    }

    @Override
    public String displayName() {
        StringBuilder sb = new StringBuilder();
        sb.append(returnType.displayName()).append('(');
        for (int i = 0; i < parameterTypes.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(parameterTypes.get(i).displayName());
            if (variadic && i == parameterTypes.size() - 1) {
                sb.append("...");
            }
        }
        sb.append(')');
        return sb.toString();
    }

    @Override
    public boolean isNullable() {
        return true;
    }
}