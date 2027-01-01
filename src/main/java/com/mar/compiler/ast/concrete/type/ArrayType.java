package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

public record ArrayType(MarType baseType, Token sizeToken, Token closeBracketToken, int rank) implements MarType {
    public ArrayType {
        if (rank < 1) {
            throw new IllegalArgumentException("ArrayType rank must be >= 1, got " + rank);
        }
    }

    public ArrayType(MarType baseType) {
        this(baseType, null, null, 1);
    }

    public ArrayType(MarType baseType, Token sizeToken) {
        this(baseType, sizeToken, null, 1);
    }

    public ArrayType(MarType baseType, Token sizeToken, Token closeBracketToken) {
        this(baseType, sizeToken, closeBracketToken, 1);
    }

    public boolean isFixedSize() {
        return sizeToken != null;
    }

    public boolean isRectangular() {
        return rank > 1;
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
