package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Token;
import com.mar.compiler.ast.concrete.type.MarType;

public record Parameter(MarType typeToken, Token name) {
}
