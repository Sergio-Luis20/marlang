package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.Parameter;

import java.util.List;
import java.util.Set;

public record ConstructorDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        Token name,
        List<Parameter> parameters,
        List<MarType> thrownTypes,
        BlockStatement body
) implements Statement {

    public ConstructorDeclarationStatement {
        annotations = List.copyOf(annotations);
        parameters = List.copyOf(parameters);
        thrownTypes = List.copyOf(thrownTypes);
    }

    public ConstructorDeclarationStatement(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            Token name,
            List<Parameter> parameters,
            BlockStatement body
    ) {
        this(annotations, modifiers, name, parameters, List.of(), body);
    }

    public ConstructorDeclarationStatement(
            Set<TokenType> modifiers,
            Token name,
            List<Parameter> parameters,
            BlockStatement body
    ) {
        this(List.of(), modifiers, name, parameters, List.of(), body);
    }

    public boolean hasThrowsClause() {
        return !thrownTypes.isEmpty();
    }

    @Override
    public Position pos() {
        return body != null ? name.pos().to(body.pos()) : name.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitConstructorDeclarationStatement(this, context);
    }
}