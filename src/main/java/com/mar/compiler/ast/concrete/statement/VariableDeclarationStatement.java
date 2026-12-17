package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record VariableDeclarationStatement(Set<TokenType> modifiers, MarType type, List<VariableDeclarator> declarators) implements Statement {
    @Override
    public Position pos() {
        return type.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitVariableDeclarationStatement(this, context);
    }
}
