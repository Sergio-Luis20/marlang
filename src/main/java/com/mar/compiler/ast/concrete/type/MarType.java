package com.mar.compiler.ast.concrete.type;

import com.mar.compiler.ast.ASTNode;

public interface MarType extends ASTNode {
    SimpleType simpleType();
}
