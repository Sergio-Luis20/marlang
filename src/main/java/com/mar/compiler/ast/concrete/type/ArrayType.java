package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record ArrayType(MarType baseType, Token sizeToken, Token closeBracketToken) implements MarType {
    public ArrayType(MarType baseType) {
        this(baseType, null, null);
    }

    public ArrayType(MarType baseType, Token sizeToken) {
        this(baseType, sizeToken, null);
    }

    public boolean isFixedSize() {
        return sizeToken != null;
    }

    @Override
    public Position pos() {
        return closeBracketToken != null ? baseType.pos().to(closeBracketToken.pos()) : baseType.pos();
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitArrayType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return baseType.simpleType();
    }
}
