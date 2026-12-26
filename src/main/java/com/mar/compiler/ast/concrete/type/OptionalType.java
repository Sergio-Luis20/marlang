package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

/**
 * Native stack-allocated optional type ({@code T?}), restricted to non-nullable value types.
 */
public record OptionalType(MarType baseType, Token questionToken) implements MarType {
    @Override
    public Position pos() {
        return questionToken != null ? baseType.pos().to(questionToken.pos()) : baseType.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitOptionalType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return baseType.simpleType();
    }
}
