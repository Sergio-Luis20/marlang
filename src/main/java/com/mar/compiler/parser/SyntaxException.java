package com.mar.compiler.parser;

import com.mar.compiler.Position;
import lombok.Getter;
import lombok.experimental.StandardException;

@StandardException
public class SyntaxException extends Exception {

    @Getter
    private Position pos;

    public SyntaxException(Position pos, String message) {
        super(buildMessage(pos, message));
        this.pos = pos;
    }

    public SyntaxException(Position pos, String message, Throwable cause) {
        super(buildMessage(pos, message), cause);
        this.pos = pos;
    }

    public static String buildMessage(Position pos, String message) {
        return "Syntax error on row " + pos.row() + ", column " + pos.col() + ": " + message;
    }

}
