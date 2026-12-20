package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record EnumDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        Token keyword,
        Token name,
        MarType backingType,
        List<MarType> implementedInterfaces,
        List<EnumVariant> variants,
        List<Statement> members
) implements Statement {

    public EnumDeclarationStatement {
        annotations = List.copyOf(annotations);
        implementedInterfaces = List.copyOf(implementedInterfaces);
        variants = List.copyOf(variants);
        members = List.copyOf(members);
    }

    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitEnumDeclarationStatement(this, context);
    }
}