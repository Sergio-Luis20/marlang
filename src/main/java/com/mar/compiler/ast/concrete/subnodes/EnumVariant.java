package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;

import java.util.List;

public record EnumVariant(
        List<AnnotationUse> annotations,
        Token name,
        Expression explicitValue,
        List<Expression> arguments,
        boolean hasArguments,
        List<Statement> members
) {

    public EnumVariant {
        annotations = List.copyOf(annotations);
        arguments = List.copyOf(arguments);
        members = List.copyOf(members);
    }

    public Position pos() {
        return name.pos();
    }
}