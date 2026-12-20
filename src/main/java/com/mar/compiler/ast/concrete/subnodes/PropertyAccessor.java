package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.statement.BlockStatement;

import java.util.List;
import java.util.Set;

public record PropertyAccessor(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        Token keyword,
        boolean isGetter,
        BlockStatement blockBody,
        Expression expressionBody
) {

    public PropertyAccessor {
        annotations = List.copyOf(annotations);
    }

    public boolean isSetter() {
        return !isGetter;
    }

    public boolean hasBody() {
        return blockBody != null || expressionBody != null;
    }

    public Position pos() {
        return keyword.pos();
    }
}