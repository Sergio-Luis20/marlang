package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.MarType;

/**
 * Qualified nested type reference beyond a single module/type qualifier, such as
 * {@code mod.Outer.Inner}, {@code Outer.Mid.Leaf}, or {@code LinkedList<int>.Node}.
 */
public record MemberType(MarType owner, Token name) implements MarType {
    @Override
    public Position pos() {
        return owner.pos().to(name.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitMemberType(this, context);
    }

    @Override
    public SimpleType simpleType() {
        return new SimpleType(null, name, false);
    }
}
