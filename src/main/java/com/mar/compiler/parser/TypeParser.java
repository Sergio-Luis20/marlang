package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.ast.concrete.type.*;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@RequiredArgsConstructor
public class TypeParser {

    private final Parser parser;
    private int pendingClosingAngles;

    public MarType parseType() throws SyntaxException {
        try {
            MarType type = parseTypeInternal(true);
            ensureNoPendingClosingAngles();
            return type;
        } finally {
            pendingClosingAngles = 0;
        }
    }

    public MarType parseNonFunctionType() throws SyntaxException {
        try {
            MarType type = parseTypeInternal(false);
            ensureNoPendingClosingAngles();
            return type;
        } finally {
            pendingClosingAngles = 0;
        }
    }

    /**
     * Parses a declaration-site type parameter list:
     * {@code <T, U extends A & B, V super Sub>} (supports F-bounded {@code <T extends Enum<T>>}).
     */
    public List<TypeParameter> parseTypeParameterList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.LT, "Expected '<' to start type parameter list.");
        try {
            List<TypeParameter> params = new ArrayList<>();
            if (checkClosingAngle(tokens)) {
                throw new SyntaxException(tokens.peek().pos(), "Type parameter list cannot be empty.");
            }
            do {
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected type parameter name.");
                TypeParameter.BoundKind boundKind = TypeParameter.BoundKind.NONE;
                List<MarType> bounds = new ArrayList<>();
                List<TypeParameter.HasConstraint> hasConstraints = new ArrayList<>();

                if (pendingClosingAngles == 0 && tokens.match(TokenType.KW_EXTENDS)) {
                    boundKind = TypeParameter.BoundKind.EXTENDS;
                    do {
                        if (pendingClosingAngles == 0 && tokens.check(TokenType.KW_HAS)) {
                            hasConstraints.add(parseHasConstraint(tokens));
                        } else {
                            bounds.add(parseTypeInternal(true));
                        }
                    } while (pendingClosingAngles == 0 && tokens.match(TokenType.AMPERSAND));
                } else if (pendingClosingAngles == 0 && tokens.match(TokenType.KW_SUPER)) {
                    boundKind = TypeParameter.BoundKind.SUPER;
                    bounds.add(parseTypeInternal(true));
                }

                while (pendingClosingAngles == 0 && tokens.check(TokenType.KW_HAS)) {
                    hasConstraints.add(parseHasConstraint(tokens));
                    while (pendingClosingAngles == 0 && tokens.check(TokenType.AMPERSAND)
                            && tokens.peek(1).type() == TokenType.KW_HAS) {
                        tokens.advance(); // consume '&'
                        hasConstraints.add(parseHasConstraint(tokens));
                    }
                }

                params.add(new TypeParameter(name, boundKind, bounds, hasConstraints));
            } while (pendingClosingAngles == 0 && tokens.match(TokenType.COMMA));

            consumeClosingAngle(tokens, "Expected '>' after type parameter list.");
            ensureNoPendingClosingAngles();
            return params;
        } finally {
            pendingClosingAngles = 0;
        }
    }


    private TypeParameter.HasConstraint parseHasConstraint(TokenStream tokens) throws SyntaxException {
        Token hasTok = tokens.consume(TokenType.KW_HAS, "Expected 'has'.");
        boolean writable = false;
        if (tokens.peek().type() == TokenType.IDENTIFIER
                && "set".equals(tokens.peek().lexeme())
                && skipType(1) > 0) {
            tokens.advance(); // consume contextual 'set'
            writable = true;
        }
        MarType attrType = parseTypeInternal(true);
        Token bindingName = (pendingClosingAngles == 0 && tokens.check(TokenType.IDENTIFIER))
                ? tokens.advance()
                : null;
        return new TypeParameter.HasConstraint(hasTok.pos(), writable, attrType, bindingName);
    }

    /**
     * Parses a call/qualifier type argument list: {@code <int, List<string>>} or empty diamond {@code <>}.
     */
    public List<MarType> parseTypeArgumentList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.LT, "Expected '<' to start type arguments.");
        try {
            List<MarType> args = new ArrayList<>();
            if (!checkClosingAngle(tokens)) {
                do {
                    args.add(parseTypeInternal(true));
                } while (pendingClosingAngles == 0 && tokens.match(TokenType.COMMA));
            }
            consumeClosingAngle(tokens, "Expected '>' after type arguments.");
            ensureNoPendingClosingAngles();
            return args;
        } finally {
            pendingClosingAngles = 0;
        }
    }

    private MarType parseTypeInternal(boolean allowFunctionType) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        boolean sealedDummy = false;
        if (tokens.check(TokenType.KW_SEALED) && tokens.peek(1).type() == TokenType.KW_DUMMY) {
            tokens.advance(); // consume 'sealed'
            sealedDummy = true;
        }
        Token typeToken = tokens.peek();

        boolean isPrimitive = typeToken.type().isTypeKeyword();
        if (!isPrimitive && typeToken.type() != TokenType.IDENTIFIER) {
            throw new SyntaxException(typeToken.pos(), "Expected type name.");
        }
        tokens.advance();

        boolean constFields = false;
        if (typeToken.type() == TokenType.KW_DUMMY && tokens.match(TokenType.KW_CONST)) {
            constFields = true;
        }

        Token qualifier = null;
        if (!isPrimitive && tokens.check(TokenType.DOT) && tokens.peek(1).type() == TokenType.IDENTIFIER) {
            qualifier = typeToken;
            tokens.advance(); // consume '.'
            typeToken = tokens.advance(); // consume type name
        }

        MarType type = new SimpleType(qualifier, typeToken, isPrimitive, sealedDummy, constFields);

        if (tokens.match(TokenType.LT)) {
            List<MarType> genericParams = new ArrayList<>();
            if (!checkClosingAngle(tokens)) {
                do {
                    genericParams.add(parseTypeArgument());
                } while (pendingClosingAngles == 0 && tokens.match(TokenType.COMMA));
            }
            consumeClosingAngle(tokens, "Expected '>' after generic type parameters.");
            type = new ParameterizedType(type, genericParams);
        }

        while (pendingClosingAngles == 0) {
            if (tokens.match(TokenType.STAR)) {
                type = new PointerType(type);
            } else if (tokens.match(TokenType.XOR)) {
                type = new ManagedReferenceType(type);
            } else if (tokens.check(TokenType.OPEN_BRACKET) && tokens.peek(1).type() == TokenType.CLOSE_BRACKET) {
                tokens.advance(); // consume '['
                tokens.advance(); // consume ']'
                type = new ArrayType(type);
            } else if (allowFunctionType && tokens.match(TokenType.OPEN_PAREN)) {
                List<MarType> paramTypes = new ArrayList<>();
                if (!tokens.check(TokenType.CLOSE_PAREN)) {
                    if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                        tokens.advance(); // consume 'void'
                    } else {
                        do {
                            paramTypes.add(parseTypeInternal(true));
                        } while (tokens.match(TokenType.COMMA));
                    }
                }
                tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function type parameters.");
                type = new FunctionType(type, paramTypes);
            } else {
                break;
            }
        }

        return type;
    }

    private MarType parseTypeArgument() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (tokens.match(TokenType.QUESTION)) {
            Token qTok = tokens.previous();
            if (tokens.match(TokenType.KW_EXTENDS)) {
                return new WildcardType(qTok, WildcardType.BoundKind.EXTENDS, parseTypeInternal(true));
            }
            if (tokens.match(TokenType.KW_SUPER)) {
                return new WildcardType(qTok, WildcardType.BoundKind.SUPER, parseTypeInternal(true));
            }
            return new WildcardType(qTok);
        }
        return parseTypeInternal(true);
    }

    private void ensureNoPendingClosingAngles() throws SyntaxException {
        if (pendingClosingAngles > 0) {
            throw new SyntaxException(parser.getTokens().peek().pos(), "Unexpected '>' in type.");
        }
    }

    private boolean checkClosingAngle(TokenStream tokens) {
        return pendingClosingAngles > 0
                || tokens.check(TokenType.GT)
                || tokens.check(TokenType.BIT_RSHIFT);
    }

    private void consumeClosingAngle(TokenStream tokens, String errorMessage) throws SyntaxException {
        if (pendingClosingAngles > 0) {
            pendingClosingAngles--;
            return;
        }
        if (tokens.match(TokenType.GT)) {
            return;
        }
        if (tokens.match(TokenType.BIT_RSHIFT)) {
            pendingClosingAngles = 1;
            return;
        }
        Token token = tokens.peek();
        throw new SyntaxException(token.pos(), errorMessage);
    }

    public int skipType() {
        return skipType(0);
    }

    public int skipType(int baseOffset) {
        int[] pendingGt = {0};
        int len = skipTypeInternal(baseOffset, true, pendingGt);
        return pendingGt[0] == 0 ? len : 0;
    }

    public int skipNonFunctionType(int baseOffset) {
        int[] pendingGt = {0};
        int len = skipTypeInternal(baseOffset, false, pendingGt);
        return pendingGt[0] == 0 ? len : 0;
    }

    public int skipTypeParameterList(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(baseOffset).type() != TokenType.LT) {
            return 0;
        }
        int[] pendingGt = {0};
        int offset = baseOffset + 1;
        if (isClosingAngle(tokens, offset, pendingGt)) {
            return 0; // empty '<>' is not a valid type parameter list
        }

        while (true) {
            if (tokens.peek(offset).type() != TokenType.IDENTIFIER) {
                return 0;
            }
            offset++;

            if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.KW_EXTENDS) {
                offset++;
                while (true) {
                    if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.KW_HAS) {
                        int hasLen = skipHasConstraint(tokens, offset, pendingGt);
                        if (hasLen == 0) return 0;
                        offset += hasLen;
                    } else {
                        int boundLen = skipTypeInternal(offset, true, pendingGt);
                        if (boundLen == 0) {
                            return 0;
                        }
                        offset += boundLen;
                    }
                    if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.AMPERSAND) {
                        offset++;
                    } else {
                        break;
                    }
                }
            } else if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.KW_SUPER) {
                offset++;
                int boundLen = skipTypeInternal(offset, true, pendingGt);
                if (boundLen == 0) {
                    return 0;
                }
                offset += boundLen;
            }

            while (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.KW_HAS) {
                int hasLen = skipHasConstraint(tokens, offset, pendingGt);
                if (hasLen == 0) return 0;
                offset += hasLen;
                while (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.AMPERSAND
                        && tokens.peek(offset + 1).type() == TokenType.KW_HAS) {
                    offset++; // consume '&'
                    int nextHas = skipHasConstraint(tokens, offset, pendingGt);
                    if (nextHas == 0) return 0;
                    offset += nextHas;
                }
            }

            if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.COMMA) {
                offset++;
            } else {
                break;
            }
        }

        int closeOffset = advanceClosingAngle(tokens, offset, pendingGt);
        if (closeOffset < 0 || pendingGt[0] != 0) {
            return 0;
        }
        return closeOffset - baseOffset;
    }


    private int skipHasConstraint(TokenStream tokens, int baseOffset, int[] pendingGt) {
        if (tokens.peek(baseOffset).type() != TokenType.KW_HAS) {
            return 0;
        }
        int offset = baseOffset + 1;
        Token maybeSet = tokens.peek(offset);
        if (maybeSet.type() == TokenType.IDENTIFIER && "set".equals(maybeSet.lexeme())) {
            int[] probeGt = {0};
            if (skipTypeInternal(offset + 1, true, probeGt) > 0) {
                offset++;
            }
        }
        int typeLen = skipTypeInternal(offset, true, pendingGt);
        if (typeLen == 0) {
            return 0;
        }
        offset += typeLen;
        if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.IDENTIFIER) {
            offset++;
        }
        return offset - baseOffset;
    }

    public int skipTypeArgumentList(int baseOffset, boolean allowEmpty) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(baseOffset).type() != TokenType.LT) {
            return 0;
        }
        int[] pendingGt = {0};
        int offset = baseOffset + 1;
        if (isClosingAngle(tokens, offset, pendingGt)) {
            if (!allowEmpty) {
                return 0;
            }
        } else {
            while (true) {
                int argLen = skipTypeInternal(offset, true, pendingGt);
                if (argLen == 0) {
                    return 0;
                }
                offset += argLen;
                if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.COMMA) {
                    offset++;
                } else {
                    break;
                }
            }
        }
        int closeOffset = advanceClosingAngle(tokens, offset, pendingGt);
        if (closeOffset < 0 || pendingGt[0] != 0) {
            return 0;
        }
        return closeOffset - baseOffset;
    }

    private int skipTypeInternal(int baseOffset, boolean allowFunctionType, int[] pendingGt) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset;
        if (tokens.peek(offset).type() == TokenType.KW_SEALED
                && tokens.peek(offset + 1).type() == TokenType.KW_DUMMY) {
            offset++;
        }
        Token current = tokens.peek(offset);
        if (!current.type().isTypeKeyword() && current.type() != TokenType.IDENTIFIER) {
            return 0;
        }
        offset++;
        if (current.type() == TokenType.KW_DUMMY && tokens.peek(offset).type() == TokenType.KW_CONST) {
            offset++;
        }

        if (current.type() == TokenType.IDENTIFIER
                && tokens.peek(offset).type() == TokenType.DOT
                && tokens.peek(offset + 1).type() == TokenType.IDENTIFIER) {
            offset += 2;
        }

        if (tokens.peek(offset).type() == TokenType.LT) {
            offset++; // consume '<'
            if (!isClosingAngle(tokens, offset, pendingGt)) {
                while (true) {
                    int argLen = skipTypeArgument(offset, pendingGt);
                    if (argLen == 0) {
                        return 0;
                    }
                    offset += argLen;
                    if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.COMMA) {
                        offset++; // consume ','
                    } else {
                        break;
                    }
                }
            }
            int closeOffset = advanceClosingAngle(tokens, offset, pendingGt);
            if (closeOffset < 0) {
                return 0;
            }
            offset = closeOffset;
        }

        while (pendingGt[0] == 0) {
            TokenType pt = tokens.peek(offset).type();
            if (pt == TokenType.STAR || pt == TokenType.XOR) {
                offset++;
            } else if (pt == TokenType.OPEN_BRACKET && tokens.peek(offset + 1).type() == TokenType.CLOSE_BRACKET) {
                offset += 2;
            } else if (allowFunctionType && pt == TokenType.OPEN_PAREN) {
                int paramsLen = skipFunctionParams(offset);
                if (paramsLen == 0) {
                    return 0;
                }
                offset += paramsLen;
            } else {
                break;
            }
        }

        return offset - baseOffset;
    }

    private int skipTypeArgument(int baseOffset, int[] pendingGt) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(baseOffset).type() == TokenType.QUESTION) {
            int offset = baseOffset + 1;
            TokenType next = tokens.peek(offset).type();
            if (next == TokenType.KW_EXTENDS || next == TokenType.KW_SUPER) {
                offset++;
                int boundLen = skipTypeInternal(offset, true, pendingGt);
                if (boundLen == 0) {
                    return 0;
                }
                offset += boundLen;
            }
            return offset - baseOffset;
        }
        return skipTypeInternal(baseOffset, true, pendingGt);
    }

    private boolean isClosingAngle(TokenStream tokens, int offset, int[] pendingGt) {
        if (pendingGt[0] > 0) {
            return true;
        }
        TokenType pt = tokens.peek(offset).type();
        return pt == TokenType.GT || pt == TokenType.BIT_RSHIFT;
    }

    private int advanceClosingAngle(TokenStream tokens, int offset, int[] pendingGt) {
        if (pendingGt[0] > 0) {
            pendingGt[0]--;
            return offset;
        }
        TokenType pt = tokens.peek(offset).type();
        if (pt == TokenType.GT) {
            return offset + 1;
        }
        if (pt == TokenType.BIT_RSHIFT) {
            pendingGt[0] = 1;
            return offset + 1;
        }
        return -1;
    }

    private int skipFunctionParams(int offset) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(offset).type() != TokenType.OPEN_PAREN) {
            return 0;
        }
        int start = offset;
        offset++; // consume '('
        if (tokens.peek(offset).type() != TokenType.CLOSE_PAREN) {
            if (tokens.peek(offset).type() == TokenType.KW_VOID
                    && tokens.peek(offset + 1).type() == TokenType.CLOSE_PAREN) {
                offset++;
            } else {
                while (true) {
                    int[] paramPendingGt = {0};
                    int paramLen = skipTypeInternal(offset, true, paramPendingGt);
                    if (paramLen == 0 || paramPendingGt[0] != 0) {
                        return 0;
                    }
                    offset += paramLen;
                    if (tokens.peek(offset).type() == TokenType.COMMA) {
                        offset++;
                    } else {
                        break;
                    }
                }
            }
        }
        if (tokens.peek(offset).type() != TokenType.CLOSE_PAREN) {
            return 0;
        }
        return (offset + 1) - start;
    }
}