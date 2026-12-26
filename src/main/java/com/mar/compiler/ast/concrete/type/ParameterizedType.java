package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record ParameterizedType(MarType baseType, List<MarType> parameterTypes) implements MarType {

    public ParameterizedType {
        parameterTypes = List.copyOf(parameterTypes);
    }

    public boolean isDiamond() {
        return parameterTypes.isEmpty();
    }

    @Override
    public Position pos() {
        return parameterTypes.isEmpty() ? baseType.pos() : baseType.pos().to(parameterTypes.getLast().pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitParameterizedType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return baseType.simpleType();
    }
}