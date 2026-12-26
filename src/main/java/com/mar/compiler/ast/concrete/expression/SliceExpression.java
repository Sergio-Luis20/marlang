package com.mar.compiler.ast.concrete.expression;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;

/**
 * Slice expression {@code target[start..end]}, where {@code start} and/or {@code end}
 * may be {@code null} when omitted (e.g. {@code arr[..5]}, {@code arr[2..]}, {@code arr[..]}).
 */
public record SliceExpression(
        Expression target,
        Expression start,
        Token operator,
        Expression end,
        Token closeBracketToken
) implements Expression {

    public boolean hasStart() {
        return start != null;
    }

    public boolean hasEnd() {
        return end != null;
    }

    @Override
    public Position pos() {
        return closeBracketToken != null ? target.pos().to(closeBracketToken.pos()) : target.pos().to(end != null ? end.pos() : operator.pos());
    }

    @Override
    public <R, C> R accept(ASTVisitor<R, C> visitor, C context) {
        return visitor.visitSliceExpression(this, context);
    }
}