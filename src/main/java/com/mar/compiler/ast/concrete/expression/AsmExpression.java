package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;

import java.util.List;

public record AsmExpression(
        Token keyword,
        boolean isVolatile,
        List<Expression> instructionBlocks,
        List<AsmBinding> bindings,
        Token outputRegister
) implements Expression {
    @Override
    public Position pos() {
        return keyword.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitAsmExpression(this, context);
    }

    @Override
    public boolean requiresSemicolonInExprStmt() {
        return false;
    }
}
