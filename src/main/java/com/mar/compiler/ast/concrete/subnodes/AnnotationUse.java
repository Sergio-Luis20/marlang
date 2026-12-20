package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.Expression;

import java.util.List;

public record AnnotationUse(
        Token atToken,
        List<Token> nameSegments,
        List<AnnotationArgument> arguments
) {

    public record AnnotationArgument(Token name, Expression value) {
        public boolean isNamed() {
            return name != null;
        }
    }

    public AnnotationUse {
        nameSegments = List.copyOf(nameSegments);
        arguments = List.copyOf(arguments);
    }

    public Position pos() {
        return atToken.pos();
    }

    public String qualifiedName() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nameSegments.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(nameSegments.get(i).lexeme());
        }
        return sb.toString();
    }

    public String simpleName() {
        return nameSegments.getLast().lexeme();
    }
}