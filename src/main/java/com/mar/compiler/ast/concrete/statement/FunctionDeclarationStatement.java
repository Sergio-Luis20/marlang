package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;

import java.util.List;
import java.util.Set;

public record FunctionDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        List<TypeParameter> typeParameters,
        MarType returnType,
        Token name,
        List<Parameter> parameters,
        List<MarType> thrownTypes,
        BlockStatement body
) implements Statement {

    public FunctionDeclarationStatement {
        annotations = List.copyOf(annotations);
        typeParameters = List.copyOf(typeParameters);
        parameters = List.copyOf(parameters);
        thrownTypes = List.copyOf(thrownTypes);
    }

    public FunctionDeclarationStatement(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            List<TypeParameter> typeParameters,
            MarType returnType,
            Token name,
            List<Parameter> parameters,
            BlockStatement body
    ) {
        this(annotations, modifiers, typeParameters, returnType, name, parameters, List.of(), body);
    }

    public FunctionDeclarationStatement(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            MarType returnType,
            Token name,
            List<Parameter> parameters,
            BlockStatement body
    ) {
        this(annotations, modifiers, List.of(), returnType, name, parameters, List.of(), body);
    }

    public FunctionDeclarationStatement(
            Set<TokenType> modifiers,
            MarType returnType,
            Token name,
            List<Parameter> parameters,
            BlockStatement body
    ) {
        this(List.of(), modifiers, List.of(), returnType, name, parameters, List.of(), body);
    }

    public boolean isGeneric() {
        return !typeParameters.isEmpty();
    }

    public boolean hasThrowsClause() {
        return !thrownTypes.isEmpty();
    }

    @Override
    public Position pos() {
        Position start = typeParameters.isEmpty() ? returnType.pos() : typeParameters.getFirst().pos();
        Position end = body != null
                ? body.pos()
                : (!thrownTypes.isEmpty()
                   ? thrownTypes.getLast().pos()
                   : (!parameters.isEmpty()
                      ? parameters.getLast().pos()
                      : name.pos()));
        return start.to(end);
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitFunctionDeclarationStatement(this, context);
    }
}