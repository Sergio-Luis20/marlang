package com.mar.compiler.ast;

public interface Expression extends ASTNode {

    default boolean requiresSemicolonInExprStmt() {
        return true;
    }

}
