package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;

public record VariableDeclarator(Token name, Expression initializer) {
}
