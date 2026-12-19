package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record ImportDeclarationStatement(
        Token keyword,
        List<Token> pathSegments,
        boolean wildcard,
        Token alias
) implements Statement {

    @Override
    public Position pos() {
        return keyword.pos();
    }

    public String qualifiedPath() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pathSegments.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(pathSegments.get(i).lexeme());
        }
        return sb.toString();
    }

    public String qualifierName() {
        if (alias != null) {
            return alias.lexeme();
        }
        return pathSegments.getLast().lexeme();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitImportDeclarationStatement(this, context);
    }
}