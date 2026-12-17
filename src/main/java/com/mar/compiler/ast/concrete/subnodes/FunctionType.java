package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;

import java.util.List;

public record FunctionType(Token returnType, List<Token> parameterTypes) {
}
