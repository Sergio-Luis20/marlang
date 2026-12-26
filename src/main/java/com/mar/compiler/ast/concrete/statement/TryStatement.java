package com.mar.compiler.ast.concrete.statement;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record TryStatement(
        Token keyword,
        List<VariableDeclarationStatement> resources,
        BlockStatement tryBlock,
        List<CatchClause> catchClauses,
        BlockStatement finallyBlock
) implements Statement {

    public record CatchClause(
            Position pos,
            List<MarType> exceptionTypes,
            Token variableName,
            BlockStatement body
    ) {
        public CatchClause {
            exceptionTypes = List.copyOf(exceptionTypes);
        }

        public boolean isMultiCatch() {
            return exceptionTypes.size() > 1;
        }
    }

    public TryStatement {
        resources = List.copyOf(resources);
        catchClauses = List.copyOf(catchClauses);
    }

    public boolean hasResources() {
        return !resources.isEmpty();
    }

    public boolean hasFinally() {
        return finallyBlock != null;
    }

    @Override
    public Position pos() {
        return keyword.pos().to(finallyBlock != null ? finallyBlock.pos() : (!catchClauses.isEmpty() ? catchClauses.getLast().body().pos() : tryBlock.pos()));
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitTryStatement(this, context);
    }
}