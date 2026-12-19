package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Objects;

public record LlvmValue(String llvmType, String operand, SemanticType semanticType) {

    public static final LlvmValue VOID = new LlvmValue("void", "", PrimitiveType.VOID);

    public LlvmValue {
        Objects.requireNonNull(llvmType, "llvmType cannot be null");
        Objects.requireNonNull(operand, "operand cannot be null");
        Objects.requireNonNull(semanticType, "semanticType cannot be null");
    }

    public boolean isVoid() {
        return "void".equals(llvmType);
    }

    public String typed() {
        return isVoid() ? "void" : llvmType + " " + operand;
    }
}