package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;

import java.util.List;
import java.util.Set;

public record AnnotationDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        Token keyword,
        Token name,
        List<VariableDeclarationStatement> fields
) implements Statement {

    public AnnotationDeclarationStatement {
        annotations = List.copyOf(annotations);
        fields = List.copyOf(fields);
    }

    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAnnotationDeclarationStatement(this, context);
    }
}