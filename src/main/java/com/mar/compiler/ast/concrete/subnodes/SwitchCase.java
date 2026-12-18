package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;
import java.util.Objects;

public record SwitchCase(
        Token keyword, // 'case' or 'default'
        List<Expression> expressions, // empty for 'default'; use LiteralExpression(KW_NULL) for 'case null'
        boolean isDefault,
        boolean isArrow, // true for '->', false for ':'
        List<Statement> statements
) {
    public SwitchCase {
        Objects.requireNonNull(keyword, "keyword cannot be null");
        expressions = List.copyOf(expressions);
        statements = List.copyOf(statements);
    }
}