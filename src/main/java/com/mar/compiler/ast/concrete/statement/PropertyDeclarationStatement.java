package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record PropertyDeclarationStatement(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        MarType type,
        Token name,
        List<PropertyAccessor> accessors,
        Expression initializer
) implements Statement {

    public PropertyDeclarationStatement {
        annotations = List.copyOf(annotations);
        accessors = List.copyOf(accessors);
    }

    @Override
    public Position pos() {
        return name.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitPropertyDeclarationStatement(this, context);
    }
}