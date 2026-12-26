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

    public int getIndex() {
        return index;
    }

    public int size() {
        return tokens.size();
    }

    public Token tokenAt(int idx) {
        return tokens.get(Math.max(0, Math.min(idx, tokens.size() - 1)));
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

    public Token previous() {
        if (index == 0) {
            throw new IllegalStateException("A starting TokenStream has not a previous token.");
        }
        return tokens.get(index - 1);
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
