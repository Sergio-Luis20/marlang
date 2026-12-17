package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.concrete.type.*;
import lombok.AllArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@AllArgsConstructor
public class TypeParser {

    private Parser parser;

    public MarType parseType() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token typeToken = tokens.peek();

        boolean isPrimitive = typeToken.type().isTypeKeyword();
        if (!isPrimitive && typeToken.type() != TokenType.IDENTIFIER) {
            throw new SyntaxException(typeToken.pos(), "Expected type name.");
        }
        tokens.advance();

        MarType type = new SimpleType(typeToken, isPrimitive);

        if (tokens.match(TokenType.LT)) {
            List<MarType> genericParams = new ArrayList<>();
            if (!tokens.check(TokenType.GT)) {
                do {
                    genericParams.add(parseType());
                } while (tokens.match(TokenType.COMMA));
            }
            tokens.consume(TokenType.GT, "Expected '>' after generic type parameters.");
            type = new ParameterizedType(type, genericParams);
        }

        while (true) {
            if (tokens.match(TokenType.STAR)) {
                type = new PointerType(type);
            } else if (tokens.match(TokenType.OPEN_BRACKET)) {
                tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after '['.");
                type = new ArrayType(type);
            } else {
                break;
            }
        }

        if (tokens.match(TokenType.OPEN_PAREN)) {
            List<MarType> paramTypes = new ArrayList<>();
            if (!tokens.check(TokenType.CLOSE_PAREN)) {
                if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                    tokens.advance(); // consome 'void'
                } else {
                    do {
                        paramTypes.add(parseType());
                    } while (tokens.match(TokenType.COMMA));
                }
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function type parameters.");
            type = new FunctionType(type, paramTypes);
        }

        return type;
    }

    public int skipType() {
        return skipType(0);
    }

    public int skipType(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        Token current = tokens.peek(baseOffset);
        if (!current.type().isTypeKeyword() && current.type() != TokenType.IDENTIFIER) {
            return 0;
        }

        int offset = baseOffset + 1;

        if (tokens.peek(offset).type() == TokenType.LT) {
            offset++;
            int depth = 1;
            TokenType pt;
            while (depth > 0 && !(pt = tokens.peek(offset).type()).isEof()) {
                if (pt == TokenType.LT) {
                    depth++;
                } else if (pt == TokenType.GT) {
                    depth--;
                }
                offset++;
            }
        }

        while (true) {
            TokenType pt = tokens.peek(offset).type();
            if (pt == TokenType.STAR) {
                offset++;
            } else if (pt == TokenType.OPEN_BRACKET && tokens.peek(offset + 1).type() == TokenType.CLOSE_BRACKET) {
                offset += 2;
            } else {
                break;
            }
        }

        if (tokens.peek(offset).type() == TokenType.OPEN_PAREN) {
            offset++;
            int depth = 1;
            while (depth > 0 && !tokens.peek(offset).type().isEof()) {
                TokenType pt = tokens.peek(offset).type();
                if (pt == TokenType.OPEN_PAREN) {
                    depth++;
                } else if (pt == TokenType.CLOSE_PAREN) {
                    depth--;
                }
                offset++;
            }
        }

        return offset - baseOffset;
    }

}
