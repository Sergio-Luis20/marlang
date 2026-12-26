package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;

import java.util.List;

/**
 * Extended inline assembly expression with full LLVM IR parity:
 * optional dialect ({@code asm ("intel" | "att")}), {@code volatile}, multiple instruction blocks,
 * typed expression-returning output ({@code -> [(Type)] ["constraint"] name}),
 * multiple lvalue outputs / inputs / inout bindings, {@code clobber { ... }}, and {@code options { ... }}.
 */
public record AsmExpression(
        Token keyword,
        Expression dialect,
        boolean isVolatile,
        List<Expression> instructionBlocks,
        List<AsmBinding> bindings,
        Token outputRegister,
        MarType outputType,
        Token outputConstraint,
        List<Token> clobbers,
        List<Token> options
) implements Expression {

    public AsmExpression(
            Token keyword,
            boolean isVolatile,
            List<Expression> instructionBlocks,
            List<AsmBinding> bindings,
            Token outputRegister
    ) {
        this(keyword, null, isVolatile, instructionBlocks, bindings, outputRegister, null, null, List.of(), List.of());
    }

    public AsmExpression(
            Token keyword,
            Expression dialect,
            boolean isVolatile,
            List<Expression> instructionBlocks,
            List<AsmBinding> bindings,
            Token outputRegister
    ) {
        this(keyword, dialect, isVolatile, instructionBlocks, bindings, outputRegister, null, null, List.of(), List.of());
    }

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
