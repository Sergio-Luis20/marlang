package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record SwitchCase(
        Token keyword, // 'case' or 'default'
        List<Expression> expressions, // contains expressions or [null] for 'case null'
        boolean isDefault,
        boolean isArrow, // true for '->', false for ':'
        List<Statement> statements
) {
}
