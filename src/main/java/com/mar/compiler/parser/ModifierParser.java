package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import lombok.AllArgsConstructor;

import java.util.EnumSet;
import java.util.Set;

@AllArgsConstructor
public class ModifierParser {

    private final Parser parser;

    public Set<TokenType> parseModifiers() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Set<TokenType> modifiers = EnumSet.noneOf(TokenType.class);

        while (tokens.peek().type().isModifierKeyword()) {
            Token modToken = tokens.advance();
            if (!modifiers.add(modToken.type())) {
                throw new SyntaxException(modToken.pos(), "Duplicate modifier '" + modToken.lexeme() + "'.");
            }
        }

        return modifiers;
    }

    public int skipModifiers() {
        return skipModifiers(0);
    }

    public int skipModifiers(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset;
        while (tokens.peek(offset).type().isModifierKeyword()) {
            offset++;
        }
        return offset - baseOffset;
    }

}
