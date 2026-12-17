package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;

import java.util.List;

public class TokenStream {

    private final List<Token> tokens;
    private int index;

    public TokenStream(List<Token> tokens) {
        this.tokens = tokens;
    }

    public boolean isAtEnd() {
        return peek().type().isEof();
    }

    public Token peek() {
        return peek(0);
    }

    public Token peek(int offset) {
        int targetIndex = index + offset;
        return targetIndex >= tokens.size() ? tokens.getLast() : tokens.get(targetIndex);
    }

    public Token advance() {
        Token token = peek();
        if (token.type() != TokenType.EOF) {
            index++;
        }
        return token;
    }

    public boolean check(TokenType type) {
        return peek().type() == type;
    }

    public boolean match(TokenType type) {
        if (check(type)) {
            advance();
            return true;
        }
        return false;
    }

    public Token consume(TokenType type, String errorMessage) throws SyntaxException {
        Token token = peek();
        if (token.type() != type) {
            throw new SyntaxException(token.pos(), errorMessage);
        }
        return advance();
    }

}
