package com.mar.compiler;

public record Token(TokenType type, String lexeme, Position pos) {
    public Token(TokenType type, Position pos) {
        if (type.lexeme == null) {
            throw new IllegalArgumentException("This constructor only accepts token types with built-in lexemes.");
        }
        this(type, type.lexeme, pos);
    }
}
