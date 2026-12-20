package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record VariableDeclarationStatement(
        List<AnnotationUse> annotations, Set<TokenType> modifiers, MarType type, List<VariableDeclarator> declarators
) implements Statement {
    public VariableDeclarationStatement(Set<TokenType> modifiers, MarType type, List<VariableDeclarator> declarators) {
        this(List.of(), modifiers, type, declarators);
    }

    @Override
    public Position pos() {
        return type.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitVariableDeclarationStatement(this, context);
    }
}
