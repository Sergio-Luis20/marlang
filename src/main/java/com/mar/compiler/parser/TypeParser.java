package com.mar.compiler.parser;

import com.mar.compiler.Position;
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
            MarType type = parseTypeInternal(false, true);
            ensureNoPendingClosingAngles();
            return type;
        } finally {
            pendingClosingAngles = 0;
        }
    }

    public MarType parseStackAllocElementType() throws SyntaxException {
        try {
            MarType type = parseTypeInternal(false, false);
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
        return parseTypeInternal(allowFunctionType, true);
    }

    private MarType parseTypeInternal(boolean allowFunctionType, boolean allowFixedArray) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        boolean leadingConst = false;
        boolean leadingWeak = false;
        Position qualPos = null;
        while (tokens.check(TokenType.KW_CONST) || tokens.check(TokenType.KW_WEAK)) {
            Token qt = tokens.advance();
            if (qualPos == null) qualPos = qt.pos();
            if (qt.type() == TokenType.KW_CONST) leadingConst = true;
            else leadingWeak = true;
        }
        Token typeToken = tokens.peek();

        boolean isPrimitive = typeToken.type().isTypeKeyword();
        if (!isPrimitive && typeToken.type() != TokenType.IDENTIFIER) {
            throw new SyntaxException(typeToken.pos(), "Expected type name.");
        }
        tokens.advance();

        Token qualifier = null;
        if (!isPrimitive && tokens.check(TokenType.DOT) && tokens.peek(1).type() == TokenType.IDENTIFIER) {
            qualifier = typeToken;
            tokens.advance(); // consume '.'
            typeToken = tokens.advance(); // consume type name
        }

        MarType type = new SimpleType(qualifier, typeToken, isPrimitive);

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

        while (!isPrimitive && pendingClosingAngles == 0
                && tokens.check(TokenType.DOT) && tokens.peek(1).type() == TokenType.IDENTIFIER) {
            tokens.advance();
            Token nestedName = tokens.advance();
            type = new MemberType(type, nestedName);
            if (tokens.match(TokenType.LT)) {
                List<MarType> nestedArgs = new ArrayList<>();
                if (!checkClosingAngle(tokens)) {
                    do {
                        nestedArgs.add(parseTypeArgument());
                    } while (pendingClosingAngles == 0 && tokens.match(TokenType.COMMA));
                }
                consumeClosingAngle(tokens, "Expected '>' after generic type parameters.");
                type = new ParameterizedType(type, nestedArgs);
            }
        }

        if (leadingConst || leadingWeak) {
            type = new QualifiedType(type, leadingConst, leadingWeak, qualPos.to(type.pos()));
        }

        while (pendingClosingAngles == 0) {
            if (tokens.match(TokenType.STAR)) {
                type = new PointerType(type);
                if (tokens.match(TokenType.KW_CONST)) {
                    type = new QualifiedType(type, true, false, type.pos().to(tokens.previous().pos()));
                }
            } else if (tokens.match(TokenType.XOR)) {
                type = new ManagedReferenceType(type);
                boolean pc = false, pw = false;
                Position ppos = null;
                while (tokens.check(TokenType.KW_CONST) || tokens.check(TokenType.KW_WEAK)) {
                    Token qt = tokens.advance();
                    if (ppos == null) ppos = qt.pos();
                    if (qt.type() == TokenType.KW_CONST) pc = true; else pw = true;
                }
                if (pc || pw) {
                    type = new QualifiedType(type, pc, pw, type.pos().to(tokens.previous().pos()));
                }
            } else if (tokens.check(TokenType.QUESTION) && !isTernaryQuestionAt(tokens, 0)) {
                Token qTok = tokens.advance();
                type = new OptionalType(type, qTok);
            } else if (tokens.check(TokenType.DOUBLE_QUESTION)) {
                Token qqTok = tokens.advance();
                type = new OptionalType(new OptionalType(type, qqTok), qqTok);
            } else if (tokens.check(TokenType.OPEN_BRACKET) && tokens.peek(1).type() == TokenType.CLOSE_BRACKET) {
                tokens.advance(); // consume '['
                Token closeBr = tokens.advance(); // consume ']'
                type = new ArrayType(type, null, closeBr, 1);
                if (tokens.match(TokenType.KW_CONST)) {
                    type = new QualifiedType(type, true, false, type.pos().to(tokens.previous().pos()));
                }
            } else if (rectangularArraySuffixLengthAt(tokens, 0) > 0) {
                tokens.advance(); // consume '['
                int commas = 0;
                while (tokens.match(TokenType.COMMA)) {
                    commas++;
                }
                Token closeBr = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' in rectangular array type.");
                type = new ArrayType(type, null, closeBr, commas + 1);
                if (tokens.match(TokenType.KW_CONST)) {
                    type = new QualifiedType(type, true, false, type.pos().to(tokens.previous().pos()));
                }
            } else if (allowFixedArray && isFixedArraySuffixAt(tokens, 0, allowFunctionType)) {
                List<Token> sizeTokens = new ArrayList<>();
                List<Token> closeBrackets = new ArrayList<>();
                while (isFixedArraySuffixAt(tokens, 0, allowFunctionType)) {
                    tokens.advance(); // consume '['
                    sizeTokens.add(tokens.advance()); // consume integer size literal
                    closeBrackets.add(tokens.advance()); // consume ']'
                }
                for (int i = sizeTokens.size() - 1; i >= 0; i--) {
                    type = new ArrayType(type, sizeTokens.get(i), closeBrackets.get(i));
                }
            } else if (allowFunctionType && tokens.match(TokenType.OPEN_PAREN)) {
                List<MarType> paramTypes = new ArrayList<>();
                boolean variadic = false;
                if (!tokens.check(TokenType.CLOSE_PAREN)) {
                    if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                        tokens.advance();
                    } else {
                        do {
                            MarType pType = parseTypeInternal(true);
                            boolean paramVar = tokens.match(TokenType.ELLIPSIS);
                            paramTypes.add(pType);
                            if (paramVar) {
                                variadic = true;
                                if (tokens.check(TokenType.COMMA)) {
                                    throw new SyntaxException(tokens.peek().pos(),
                                            "Variadic '...' is only allowed on the last parameter of a function type.");
                                }
                                break;
                            }
                        } while (tokens.match(TokenType.COMMA));
                    }
                }
                tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function type parameters.");
                type = new FunctionType(type, paramTypes, variadic);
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
        int len = skipTypeInternal(baseOffset, false, true, pendingGt);
        return pendingGt[0] == 0 ? len : 0;
    }

    public int skipStackAllocElementType(int baseOffset) {
        int[] pendingGt = {0};
        int len = skipTypeInternal(baseOffset, false, false, pendingGt);
        return pendingGt[0] == 0 ? len : 0;
    }

    public boolean isBracketSliceRange(int openBracketOffset) {
        return isBracketSliceRangeAt(parser.getTokens(), openBracketOffset);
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
        return skipTypeInternal(baseOffset, allowFunctionType, true, pendingGt);
    }

    private int skipTypeInternal(int baseOffset, boolean allowFunctionType, boolean allowFixedArray, int[] pendingGt) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset;
        while (tokens.peek(offset).type() == TokenType.KW_CONST || tokens.peek(offset).type() == TokenType.KW_WEAK) {
            offset++;
        }
        Token current = tokens.peek(offset);
        if (!current.type().isTypeKeyword() && current.type() != TokenType.IDENTIFIER) {
            return 0;
        }
        offset++;

        if (current.type() == TokenType.IDENTIFIER
                && tokens.peek(offset).type() == TokenType.DOT
                && tokens.peek(offset + 1).type() == TokenType.IDENTIFIER) {
            offset += 2;
        }

        if (tokens.peek(offset).type() == TokenType.LT) {
            offset++;
            if (!isClosingAngle(tokens, offset, pendingGt)) {
                while (true) {
                    int argLen = skipTypeArgument(offset, pendingGt);
                    if (argLen == 0) return 0;
                    offset += argLen;
                    if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.COMMA) {
                        offset++;
                    } else {
                        break;
                    }
                }
            }
            int closeOffset = advanceClosingAngle(tokens, offset, pendingGt);
            if (closeOffset < 0) return 0;
            offset = closeOffset;
        }

        while (!current.type().isTypeKeyword() && pendingGt[0] == 0
                && tokens.peek(offset).type() == TokenType.DOT
                && tokens.peek(offset + 1).type() == TokenType.IDENTIFIER) {
            offset += 2;
            if (tokens.peek(offset).type() == TokenType.LT) {
                offset++;
                if (!isClosingAngle(tokens, offset, pendingGt)) {
                    while (true) {
                        int argLen = skipTypeArgument(offset, pendingGt);
                        if (argLen == 0) return 0;
                        offset += argLen;
                        if (pendingGt[0] == 0 && tokens.peek(offset).type() == TokenType.COMMA) {
                            offset++;
                        } else {
                            break;
                        }
                    }
                }
                int closeOffset = advanceClosingAngle(tokens, offset, pendingGt);
                if (closeOffset < 0) return 0;
                offset = closeOffset;
            }
        }

        while (pendingGt[0] == 0) {
            TokenType pt = tokens.peek(offset).type();
            if (pt == TokenType.STAR) {
                offset++;
                if (tokens.peek(offset).type() == TokenType.KW_CONST) offset++;
            } else if (pt == TokenType.XOR) {
                offset++;
                while (tokens.peek(offset).type() == TokenType.KW_CONST || tokens.peek(offset).type() == TokenType.KW_WEAK) offset++;
            } else if (pt == TokenType.QUESTION && !isTernaryQuestionAt(tokens, offset)) {
                offset++;
            } else if (pt == TokenType.DOUBLE_QUESTION
                    && (current.type().isTypeKeyword()
                    || offset > baseOffset + 1
                    || tokens.peek(offset + 1).type() != TokenType.IDENTIFIER
                    || tokens.peek(offset + 2).type() == TokenType.ASSIGN)) {
                offset++;
            } else if (pt == TokenType.OPEN_BRACKET && tokens.peek(offset + 1).type() == TokenType.CLOSE_BRACKET) {
                offset += 2;
                if (tokens.peek(offset).type() == TokenType.KW_CONST) offset++;
            } else if (rectangularArraySuffixLengthAt(tokens, offset) > 0) {
                offset += rectangularArraySuffixLengthAt(tokens, offset);
                if (tokens.peek(offset).type() == TokenType.KW_CONST) offset++;
            } else if (allowFixedArray && isFixedArraySuffixAt(tokens, offset, allowFunctionType)) {
                offset += 3;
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
                    if (tokens.peek(offset).type() == TokenType.ELLIPSIS) {
                        offset++;
                        break;
                    }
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

    private static boolean isTernaryQuestionAt(TokenStream tokens, int qOffset) {
        if (tokens.peek(qOffset).type() != TokenType.QUESTION) {
            return false;
        }
        TokenType next = tokens.peek(qOffset + 1).type();
        if (next == TokenType.EOF || next == TokenType.SEMICOLON || next == TokenType.COMMA
                || next == TokenType.CLOSE_PAREN || next == TokenType.CLOSE_BRACKET
                || next == TokenType.CLOSE_BRACE || next == TokenType.GT || next == TokenType.BIT_RSHIFT
                || next == TokenType.COLON || next == TokenType.ASSIGN || next == TokenType.QUESTION
                || next == TokenType.DOUBLE_QUESTION || next == TokenType.DOUBLE_QUESTION_EQ
                || next == TokenType.EQ || next == TokenType.DIFF || next == TokenType.STRICT_EQ
                || next == TokenType.STRICT_DIFF || next == TokenType.AND || next == TokenType.OR
                || next == TokenType.OPEN_BRACKET || next == TokenType.STAR || next == TokenType.XOR
                || next == TokenType.ELLIPSIS || next == TokenType.THICK_ARROW) {
            return false;
        }
        int depth = 0;
        int nestedTernary = 0;
        int off = qOffset + 1;
        while (true) {
            TokenType t = tokens.peek(off).type();
            if (t == TokenType.EOF) return false;
            if (t == TokenType.OPEN_PAREN || t == TokenType.OPEN_BRACKET || t == TokenType.OPEN_BRACE) {
                depth++;
            } else if (t == TokenType.CLOSE_PAREN || t == TokenType.CLOSE_BRACKET || t == TokenType.CLOSE_BRACE) {
                if (depth == 0) return false;
                depth--;
            } else if (depth == 0) {
                if (t == TokenType.SEMICOLON || t == TokenType.COMMA) return false;
                if (t == TokenType.QUESTION) nestedTernary++;
                else if (t == TokenType.COLON) {
                    if (nestedTernary == 0) return true;
                    nestedTernary--;
                }
            }
            off++;
        }
    }

    private static boolean isIntLiteralToken(TokenType type) {
        return type == TokenType.INT_LIT
                || type == TokenType.INT_HEX_LIT
                || type == TokenType.INT_BIN_LIT
                || type == TokenType.INT_OCTAL_LIT;
    }


    private static int rectangularArraySuffixLengthAt(TokenStream tokens, int offset) {
        if (tokens.peek(offset).type() != TokenType.OPEN_BRACKET
                || tokens.peek(offset + 1).type() != TokenType.COMMA) {
            return 0;
        }
        int cur = offset + 1;
        while (tokens.peek(cur).type() == TokenType.COMMA) {
            cur++;
        }
        if (tokens.peek(cur).type() == TokenType.CLOSE_BRACKET) {
            return (cur - offset) + 1;
        }
        return 0;
    }

    private static boolean isFixedArraySuffixAt(TokenStream tokens, int offset, boolean allowFunctionType) {
        if (tokens.peek(offset).type() != TokenType.OPEN_BRACKET
                || !isIntLiteralToken(tokens.peek(offset + 1).type())
                || tokens.peek(offset + 2).type() != TokenType.CLOSE_BRACKET) {
            return false;
        }
        if (allowFunctionType) {
            return true;
        }
        TokenType after = tokens.peek(offset + 3).type();
        if (after == TokenType.OPEN_BRACKET) {
            return !isBracketSliceRangeAt(tokens, offset + 3);
        }
        return after == TokenType.STAR
                || after == TokenType.XOR
                || after == TokenType.QUESTION
                || after == TokenType.OPEN_BRACE;
    }

    private static boolean isBracketSliceRangeAt(TokenStream tokens, int openBracketOffset) {
        if (tokens.peek(openBracketOffset).type() != TokenType.OPEN_BRACKET) {
            return false;
        }
        int depth = 0;
        int off = openBracketOffset + 1;
        while (true) {
            TokenType t = tokens.peek(off).type();
            if (t == TokenType.EOF) {
                return false;
            }
            if (t == TokenType.OPEN_BRACKET || t == TokenType.OPEN_PAREN || t == TokenType.OPEN_BRACE) {
                depth++;
            } else if (t == TokenType.CLOSE_BRACKET || t == TokenType.CLOSE_PAREN || t == TokenType.CLOSE_BRACE) {
                if (depth == 0) {
                    return false;
                }
                depth--;
            } else if (t == TokenType.DOT_DOT && depth == 0) {
                return true;
            }
            off++;
        }
    }
}