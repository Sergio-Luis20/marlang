package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

public record Parameter(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        MarType type,
        Token name,
        boolean variadic
) {
    public Parameter {
        annotations = annotations == null ? List.of() : List.copyOf(annotations);
        modifiers = modifiers == null || modifiers.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(EnumSet.copyOf(modifiers));
    }

    public Parameter(List<AnnotationUse> annotations, MarType type, Token name, boolean variadic) {
        this(annotations, Set.of(), type, name, variadic);
    }

    public Parameter(MarType type, Token name, boolean variadic) {
        this(List.of(), Set.of(), type, name, variadic);
    }
}