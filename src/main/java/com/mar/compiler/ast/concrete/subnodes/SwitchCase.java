package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;

import java.util.List;
import java.util.Objects;

public record SwitchCase(
        Token keyword, // 'case' or 'default'
        List<Expression> expressions, // empty for 'default' or type-pattern cases
        TypePattern typePattern,      // non-null for 'case Type [name]' cases
        Expression guard,             // optional contextual 'when <expr>' guard
        boolean isDefault,
        boolean isArrow, // true for '->', false for ':'
        List<Statement> statements
) {
    public record TypePattern(MarType targetType, Token bindingName) {
        public TypePattern {
            Objects.requireNonNull(targetType, "targetType cannot be null");
        }

        public boolean hasBinding() {
            return bindingName != null;
        }

        public Position pos() {
            return targetType.pos();
        }
    }

    public SwitchCase {
        Objects.requireNonNull(keyword, "keyword cannot be null");
        expressions = expressions != null ? List.copyOf(expressions) : List.of();
        statements = statements != null ? List.copyOf(statements) : List.of();
    }

    public SwitchCase(
            Token keyword,
            List<Expression> expressions,
            boolean isDefault,
            boolean isArrow,
            List<Statement> statements
    ) {
        this(keyword, expressions, null, null, isDefault, isArrow, statements);
    }

    public boolean isTypePattern() {
        return typePattern != null;
    }

    public boolean hasGuard() {
        return guard != null;
    }
}
