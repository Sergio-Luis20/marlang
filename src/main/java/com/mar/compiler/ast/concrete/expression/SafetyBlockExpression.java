package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

/**
 * Lexical safety context block expression: {@code unsafe { yield expr; }} or {@code safe { yield expr; }}.
 */
public record SafetyBlockExpression(Token keyword, boolean isUnsafe, List<Statement> statements) implements Expression {
    public SafetyBlockExpression {
        statements = List.copyOf(statements);
    }

    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return false;
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSafetyBlockExpression(this, context);
    }
}
