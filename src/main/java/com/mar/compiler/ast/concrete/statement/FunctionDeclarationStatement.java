package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.type.MarType;

import java.util.List;
import java.util.Set;

public record FunctionDeclarationStatement(Set<TokenType> modifiers, MarType returnType, Token name, List<Parameter> parameters, BlockStatement body) implements Statement {
    @Override
    public Position pos() {
        return returnType.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitFunctionDeclarationStatement(this, context);
    }
}
