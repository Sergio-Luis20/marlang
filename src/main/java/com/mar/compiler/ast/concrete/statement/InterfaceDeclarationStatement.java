package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;

import java.util.List;
import java.util.Set;

public record InterfaceDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        Token keyword,
        Token name,
        List<TypeParameter> typeParameters,
        List<MarType> extendedInterfaces,
        List<MarType> permittedSubtypes,
        List<Statement> members
) implements Statement {

    public InterfaceDeclarationStatement {
        annotations = List.copyOf(annotations);
        typeParameters = List.copyOf(typeParameters);
        extendedInterfaces = List.copyOf(extendedInterfaces);
        permittedSubtypes = List.copyOf(permittedSubtypes);
        members = List.copyOf(members);
    }

    public InterfaceDeclarationStatement(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            Token keyword,
            Token name,
            List<MarType> extendedInterfaces,
            List<MarType> permittedSubtypes,
            List<Statement> members
    ) {
        this(annotations, modifiers, keyword, name, List.of(), extendedInterfaces, permittedSubtypes, members);
    }

    public boolean isGeneric() {
        return !typeParameters.isEmpty();
    }

    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitInterfaceDeclarationStatement(this, context);
    }
}