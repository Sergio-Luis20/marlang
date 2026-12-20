package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;

public record Parameter(List<AnnotationUse> annotations, MarType type, Token name, boolean variadic) {
    public Parameter(MarType type, Token name, boolean variadic) {
        this(List.of(), type, name, variadic);
    }
}