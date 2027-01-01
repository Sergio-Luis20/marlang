package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;

import java.util.Set;

/**
 * Simplified range / iterable {@code for} loop:
 * <ul>
 *   <li>{@code for (Type elem : iterable) body}</li>
 *   <li>{@code for (ulong idx, Type elem : iterable) body}</li>
 * </ul>
 * Supports explicit types, {@code var}, and local qualifiers ({@code const}/{@code weak})
 * on both the optional index variable and the element variable.
 */
public record ForEachStatement(
        Token keyword,
        Set<TokenType> indexModifiers,
        MarType indexType,
        VariableDeclarator indexDeclarator,
        Set<TokenType> elementModifiers,
        MarType elementType,
        VariableDeclarator elementDeclarator,
        Token colonToken,
        Expression iterable,
        Statement body
) implements Statement {
    public boolean hasIndex() {
        return indexDeclarator != null;
    }

    @Override
    public Position pos() {
        return keyword.pos().to(body.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitForEachStatement(this, context);
    }
}
