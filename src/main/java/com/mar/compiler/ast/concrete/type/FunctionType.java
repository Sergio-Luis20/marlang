package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

import java.util.List;

public record FunctionType(MarType returnType, List<MarType> parameterTypes, boolean variadic) implements MarType {

    public FunctionType(MarType returnType, List<MarType> parameterTypes) {
        this(returnType, parameterTypes, false);
    }

    @Override
    public Position pos() {
        return returnType.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitFunctionType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return returnType.simpleType();
    }
}
