package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import lombok.AllArgsConstructor;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@AllArgsConstructor
public class ModifierParser {

    private final Parser parser;

    public List<AnnotationUse> parseAnnotations() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (!tokens.check(TokenType.AT)) {
            return List.of();
        }
        List<AnnotationUse> annotations = new ArrayList<>();
        while (tokens.check(TokenType.AT)) {
            annotations.add(parseSingleAnnotation());
        }
        return annotations;
    }

    private AnnotationUse parseSingleAnnotation() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token atToken = tokens.advance(); // consume '@'

        List<Token> nameSegments = new ArrayList<>();
        nameSegments.add(tokens.consume(TokenType.IDENTIFIER, "Expected annotation name after '@'."));
        while (tokens.match(TokenType.DOT)) {
            nameSegments.add(tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '.' in annotation name."));
        }

        List<AnnotationUse.AnnotationArgument> arguments = new ArrayList<>();
        if (tokens.match(TokenType.OPEN_PAREN)) {
            if (!tokens.check(TokenType.CLOSE_PAREN)) {
                boolean isNamed = tokens.check(TokenType.IDENTIFIER) && tokens.peek(1).type() == TokenType.ASSIGN;
                if (isNamed) {
                    do {
                        if (tokens.check(TokenType.CLOSE_PAREN)) {
                            break; // allow trailing comma
                        }
                        Token argName = tokens.consume(TokenType.IDENTIFIER, "Expected argument name in annotation.");
                        tokens.consume(
                                TokenType.ASSIGN,
                                "Expected '=' after annotation argument name '" + argName.lexeme() + "'."
                        );
                        Expression argValue = parser.parseExpression();
                        arguments.add(new AnnotationUse.AnnotationArgument(argName, argValue));
                    } while (tokens.match(TokenType.COMMA));
                } else {
                    Expression value = parser.parseExpression();
                    arguments.add(new AnnotationUse.AnnotationArgument(null, value));
                    if (tokens.check(TokenType.COMMA)) {
                        throw new SyntaxException(
                                tokens.peek().pos(),
                                "Positional annotation syntax supports only a single argument; use 'name = value' for multiple arguments."
                        );
                    }
                }
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after annotation arguments.");
        }

        return new AnnotationUse(atToken, nameSegments, arguments);
    }

    public int skipAnnotations(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset;
        while (tokens.peek(offset).type() == TokenType.AT) {
            offset++; // '@'
            if (tokens.peek(offset).type() != TokenType.IDENTIFIER) {
                return -1;
            }
            offset++;
            while (tokens.peek(offset).type() == TokenType.DOT
                    && tokens.peek(offset + 1).type() == TokenType.IDENTIFIER) {
                offset += 2;
            }
            if (tokens.peek(offset).type() == TokenType.OPEN_PAREN) {
                int depth = 1;
                offset++;
                while (depth > 0) {
                    TokenType t = tokens.peek(offset).type();
                    if (t == TokenType.EOF) {
                        return -1;
                    }
                    if (t == TokenType.OPEN_PAREN) {
                        depth++;
                    } else if (t == TokenType.CLOSE_PAREN) {
                        depth--;
                    }
                    offset++;
                }
            }
        }
        return offset - baseOffset;
    }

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