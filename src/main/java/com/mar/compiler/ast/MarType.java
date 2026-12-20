package com.mar.compiler.ast;

import com.mar.compiler.ast.concrete.type.SimpleType;

public interface MarType extends ASTNode {
    SimpleType simpleType();
}
