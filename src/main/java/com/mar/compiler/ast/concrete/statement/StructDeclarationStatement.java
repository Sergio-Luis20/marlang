package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record StructDeclarationStatement(
        Set<TokenType> modifiers,
        Token keyword,
        Token name,
        List<MarType> implementedInterfaces,
        List<Statement> members
) implements Statement {
    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitStructDeclarationStatement(this, context);
    }
}