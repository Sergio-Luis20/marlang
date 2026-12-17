package com.mar.compiler.ast;

import com.mar.compiler.Position;

public interface ASTNode {
    Position pos();
    <R, C> R accept(ASTVisitor<R, C> visitor, C context);
}
