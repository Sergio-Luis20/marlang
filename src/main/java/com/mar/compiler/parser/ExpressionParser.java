package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.MarType;
import lombok.AllArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@AllArgsConstructor
public class ExpressionParser {

    private final Parser parser;

    public Expression parseExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token token = tokens.peek();
        return switch (token.type()) {
            case KW_SWAP -> parseSwapExpression();
            case KW_ASM -> parseAsmExpression();
            default -> parseAssignment();
        };
    }

    private SwapExpression parseSwapExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token swapKeyword = tokens.advance(); // consume 'swap'

        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'swap'.");
        Expression executor = parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after executor.");

        Statement body = parser.parseStatement();

        return new SwapExpression(swapKeyword, executor, body);
    }

    private AsmExpression parseAsmExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token asmKeyword = tokens.advance(); // consume 'asm'
        boolean isVolatile = tokens.match(TokenType.KW_VOLATILE);

        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after 'asm'.");

        List<Expression> instructions = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_BRACE)) {
            do {
                Token current = tokens.peek();
                switch (current.type()) {
                    case STRING_LIT -> instructions.add(new LiteralExpression(tokens.advance()));
                    case IDENTIFIER -> instructions.add(new IdentifierExpression(tokens.advance()));
                    default -> throw new SyntaxException(current.pos(),
                            "Assembly blocks only accept string literals or compile-time constant identifiers.");
                }
            } while (tokens.match(TokenType.COMMA));
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after assembly instructions.");

        List<AsmBinding> bindings = new ArrayList<>();
        Token outputRegister = null;

        if (tokens.match(TokenType.KW_WITH)) {
            tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after 'with'.");

            if (!tokens.check(TokenType.CLOSE_BRACE)) {
                do {
                    if (tokens.match(TokenType.ARROW)) {
                        outputRegister = tokens.consume(TokenType.IDENTIFIER, "Expected register name after '->'.");
                        break;
                    }

                    Token placeholder = tokens.consume(TokenType.IDENTIFIER, "Expected placeholder identifier.");
                    tokens.consume(TokenType.THICK_ARROW, "Expected '=>' after assembly placeholder.");
                    Expression expr = parseExpression();

                    bindings.add(new AsmBinding(placeholder, expr));

                } while (tokens.match(TokenType.COMMA));
            }

            tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after 'with' block.");
        }

        return new AsmExpression(asmKeyword, isVolatile, instructions, bindings, outputRegister);
    }

    private Expression parseAssignment() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parsePipe();

        Token token = tokens.peek();
        if (token.type().isAssignmentOperator()) {
            Token operator = tokens.advance();
            Expression value = parseAssignment();
            return new AssignmentExpression(expr, operator, value);
        }

        return expr;
    }

    private Expression parsePipe() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parseCoalescing();

        while (tokens.check(TokenType.PIPE)) {
            Token operator = tokens.advance();
            Expression right = parseCoalescing();
            expr = new PipelineExpression(expr, operator, right);
        }

        return expr;
    }

    private Expression parseCoalescing() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parseConditional();

        while (tokens.check(TokenType.DOUBLE_QUESTION)) {
            Token operator = tokens.advance();
            Expression right = parseConditional();
            expr = new BinaryExpression(expr, operator, right);
        }

        return expr;
    }

    private Expression parseConditional() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parseBinary(0);

        if (tokens.match(TokenType.QUESTION)) {
            Expression thenBranch = parseExpression();
            tokens.consume(TokenType.COLON, "Expected ':' after conditional '?' branch.");
            Expression elseBranch = parseConditional();
            expr = new TernaryExpression(expr, thenBranch, elseBranch);
        }

        return expr;
    }

    private Expression parseBinary(int level) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (level >= TokenType.getPrecedenceLevelsCount()) {
            return parseUnary();
        }

        Set<TokenType> currentOperators = TokenType.getOperatorsAtLevel(level);
        boolean isRelationalLevel = currentOperators.contains(TokenType.KW_IS);

        Expression left = parseBinary(level + 1);
        if (isRelationalLevel && tokens.check(TokenType.KW_AS)) {
            Token asToken = tokens.advance();
            Token bindingName = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after 'as'.");
            left = new AsBindingExpression(left, asToken, bindingName);
        }

        while (true) {
            Token token = tokens.peek();
            if (isRelationalLevel && token.type() == TokenType.KW_IS) {
                Token operator = tokens.advance();
                MarType targetType = parser.parseType();
                Token bindingName = tokens.check(TokenType.IDENTIFIER) ? tokens.advance() : null;
                left = new TypeCheckExpression(left, operator, targetType, bindingName);
            } else if (isRelationalLevel && token.type() == TokenType.KW_HAS) {
                Token operator = tokens.advance();
                boolean writable = false;
                if (tokens.peek().type() == TokenType.IDENTIFIER
                        && "set".equals(tokens.peek().lexeme())
                        && parser.getTypeParser().skipType(1) > 0) {
                    tokens.advance(); // consume contextual 'set'
                    writable = true;
                }
                MarType attributeType = parser.parseType();
                Token bindingName = tokens.check(TokenType.IDENTIFIER) ? tokens.advance() : null;
                left = new HasCheckExpression(left, operator, writable, attributeType, bindingName);
            } else if (currentOperators.contains(token.type())) {
                Token operator = tokens.advance();
                Expression right = parseBinary(level + 1);
                if (isRelationalLevel && tokens.check(TokenType.KW_AS)) {
                    Token asToken = tokens.advance();
                    Token bindingName = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after 'as'.");
                    right = new AsBindingExpression(right, asToken, bindingName);
                }
                left = new BinaryExpression(left, operator, right);
            } else {
                break;
            }
        }

        return left;
    }

    private Expression parseUnary() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (isCastStart()) {
            Token openParen = tokens.advance(); // consume '('
            MarType targetType = parser.parseType();
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after cast type.");
            Expression operand = parseUnary();
            return new CastExpression(openParen, targetType, operand);
        }
        if (tokens.peek().type().isUnaryOperator()) {
            Token operator = tokens.advance();
            Expression operand = parseUnary();
            return new UnaryExpression(operator, operand);
        }
        return parsePostfix();
    }

    private Expression parsePostfix() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parsePrimary();

        while (true) {
            if (tokens.match(TokenType.DOT)) {
                if (tokens.check(TokenType.KW_THIS) && tokens.peek(1).type() == TokenType.DOT) {
                    tokens.advance(); // consume 'this'
                    tokens.advance(); // consume '.'
                    Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '.this.' for direct member access.");
                    expr = new MemberAccessExpression(expr, name, false, true);
                } else {
                    Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '.' for member access.");
                    expr = new MemberAccessExpression(expr, name, false);
                }
            } else if (tokens.match(TokenType.QUESTION_DOT)) {
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '?.' for safe member access.");
                expr = new MemberAccessExpression(expr, name, true);
            } else if (tokens.check(TokenType.LT) && isGenericPostfixTarget(expr)) {
                int typeArgLen = parser.getTypeParser().skipTypeArgumentList(0, true);
                if (typeArgLen > 0) {
                    TokenType after = tokens.peek(typeArgLen).type();
                    if (after == TokenType.OPEN_PAREN) {
                        List<MarType> typeArgs = parser.getTypeParser().parseTypeArgumentList();
                        boolean diamond = typeArgs.isEmpty();
                        tokens.advance(); // consume '('
                        List<Expression> arguments = parseArgumentList();
                        Token paren = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after arguments.");
                        expr = new CallExpression(expr, typeArgs, diamond, arguments, paren);
                        continue;
                    }
                    if (after == TokenType.DOT && typeArgLen > 2) {
                        List<MarType> typeArgs = parser.getTypeParser().parseTypeArgumentList();
                        tokens.advance(); // consume '.'
                        Token name = tokens.consume(TokenType.IDENTIFIER, "Expected member name after '.' on generic type.");
                        expr = new MemberAccessExpression(expr, typeArgs, name, false, false);
                        continue;
                    }
                }
                break;
            } else if (tokens.match(TokenType.OPEN_PAREN)) {
                List<Expression> arguments = parseArgumentList();
                Token paren = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after arguments.");
                expr = new CallExpression(expr, arguments, paren);
            } else if (tokens.check(TokenType.DOUBLE_BANG)) {
                Token operator = tokens.advance();
                expr = new NullAssertionExpression(expr, operator);
            } else if (tokens.match(TokenType.OPEN_BRACKET)) {
                if (tokens.check(TokenType.DOT_DOT)) {
                    Token dotDot = tokens.advance();
                    Expression end = tokens.check(TokenType.CLOSE_BRACKET) ? null : parseExpression();
                    Token bracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after slice range.");
                    expr = new SliceExpression(expr, null, dotDot, end, bracket);
                } else {
                    Expression first = parseExpression();
                    if (tokens.check(TokenType.DOT_DOT)) {
                        Token dotDot = tokens.advance();
                        Expression end = tokens.check(TokenType.CLOSE_BRACKET) ? null : parseExpression();
                        Token bracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after slice range.");
                        expr = new SliceExpression(expr, first, dotDot, end, bracket);
                    } else {
                        Token bracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after index expression.");
                        expr = new IndexExpression(expr, first, bracket);
                    }
                }
            } else if (tokens.check(TokenType.INC) || tokens.check(TokenType.DEC)) {
                Token operator = tokens.advance();
                expr = new UnaryExpression(operator, expr);
            } else {
                break;
            }
        }

        return expr;
    }

    private Expression parsePrimary() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token token = tokens.peek();

        if (tokens.match(TokenType.OPEN_PAREN)) {
            Expression expr = parseExpression();
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after expression.");
            return expr;
        } else if (tokens.check(TokenType.OPEN_BRACE)) {
            Token openBrace = tokens.advance();
            List<Statement> statements = parser.parseStatements(t -> !t.check(TokenType.CLOSE_BRACE));
            tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after block.");
            return new BlockExpression(openBrace.pos(), statements);
        } else if (token.type() == TokenType.KW_NEW) {
            return parseNewExpression();
        } else if (token.type() == TokenType.KW_SIZEOF) {
            return parseSizeofExpression();
        } else if (isStackArrayAllocationStart()) {
            return parseStackArrayAllocation();
        } else if (token.type().isTypeKeyword()
                && token.type() != TokenType.KW_VOID
                && token.type() != TokenType.KW_VAR
                && tokens.peek(1).type() == TokenType.DOT) {
            return new IdentifierExpression(tokens.advance());
        } else if (token.type() == TokenType.STRING_INTERP_START) {
            return parseStringInterpolation();
        } else if (token.type().isLiteral() || token.type() == TokenType.KW_NULL) {
            return new LiteralExpression(tokens.advance());
        } else if (token.type() == TokenType.KW_THIS) {
            return new ThisExpression(tokens.advance());
        } else if (token.type() == TokenType.KW_SUPER) {
            return new SuperExpression(tokens.advance());
        } else if (token.type() == TokenType.IDENTIFIER) {
            return new IdentifierExpression(tokens.advance());
        } else {
            throw new SyntaxException(token.pos(), "Unexpected token '" + token.lexeme() + "', expected expression.");
        }
    }

    private StringInterpolationExpression parseStringInterpolation() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Token> literalParts = new ArrayList<>();
        List<Expression> expressions = new ArrayList<>();

        literalParts.add(tokens.consume(TokenType.STRING_INTERP_START, "Expected interpolated string start."));

        while (true) {
            expressions.add(parseExpression());
            if (tokens.check(TokenType.STRING_INTERP_MID)) {
                literalParts.add(tokens.advance());
                continue;
            }
            if (tokens.check(TokenType.STRING_INTERP_END)) {
                literalParts.add(tokens.advance());
                break;
            }
            throw new SyntaxException(
                    tokens.peek().pos(),
                    "Expected '}' to close string interpolation expression."
            );
        }

        return new StringInterpolationExpression(literalParts, expressions);
    }

    private Expression parseNewExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'new'
        MarType targetType = parser.parseNonFunctionType();

        if (tokens.match(TokenType.OPEN_BRACKET)) {
            Expression size = parseExpression();
            Token closeBracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after array size.");
            return new NewArrayExpression(keyword, targetType, size, closeBracket);
        }

        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' or '[' after type in 'new' expression.");
        List<Expression> arguments = parseArgumentList();
        Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after arguments.");
        return new NewObjectExpression(keyword, targetType, arguments, closeParen);
    }

    private SizeofExpression parseSizeofExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'sizeof'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'sizeof'.");
        int typeLen = parser.getTypeParser().skipType(0);
        if (typeLen > 0 && tokens.peek(typeLen).type() == TokenType.CLOSE_PAREN) {
            MarType targetType = parser.parseType();
            Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after type in 'sizeof'.");
            return new SizeofExpression(keyword, targetType, closeParen);
        }
        Expression targetExpr = parseExpression();
        Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after expression in 'sizeof'.");
        return new SizeofExpression(keyword, targetExpr, closeParen);
    }

    private StackArrayAllocationExpression parseStackArrayAllocation() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        MarType elementType = parser.parseNonFunctionType();
        tokens.consume(TokenType.OPEN_BRACKET, "Expected '[' for stack array allocation.");
        Expression size = parseExpression();
        Token closeBracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after array size.");
        return new StackArrayAllocationExpression(elementType, size, closeBracket);
    }

    private List<Expression> parseArgumentList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Expression> arguments = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_PAREN)) {
            do {
                arguments.add(parseExpression());
            } while (tokens.match(TokenType.COMMA));
        }
        return arguments;
    }

    private boolean isGenericPostfixTarget(Expression expr) {
        return expr instanceof IdentifierExpression || expr instanceof MemberAccessExpression;
    }

    private boolean isStackArrayAllocationStart() {
        TokenStream tokens = parser.getTokens();
        Token first = tokens.peek();
        if (first.type() == TokenType.KW_VOID) {
            return false;
        }

        int typeLen = parser.getTypeParser().skipNonFunctionType(0);
        if (typeLen == 0 || tokens.peek(typeLen).type() != TokenType.OPEN_BRACKET) {
            return false;
        }

        boolean isPrimitiveType = first.type().isTypeKeyword();
        boolean isCompoundType = typeLen > 1;
        return isPrimitiveType || isCompoundType;
    }

    private boolean isCastStart() {
        TokenStream tokens = parser.getTokens();
        if (!tokens.check(TokenType.OPEN_PAREN)) {
            return false;
        }

        int typeLen = parser.getTypeParser().skipType(1);
        if (typeLen == 0) {
            return false;
        }

        int closeParenOffset = 1 + typeLen;
        if (tokens.peek(closeParenOffset).type() != TokenType.CLOSE_PAREN) {
            return false;
        }

        Token firstInside = tokens.peek(1);
        boolean unambiguouslyType = firstInside.type().isTypeKeyword() || typeLen > 1;
        TokenType after = tokens.peek(closeParenOffset + 1).type();

        if (unambiguouslyType) {
            return (after.isUnaryOperator() && after != TokenType.KW_DEFER) || canStartPrimary(after);
        }

        // Single identifier inside '(', e.g. (Foo) x vs (a) - b, (a) * b, (a) & b
        return canStartUnambiguousCastOperand(after);
    }

    private boolean canStartPrimary(TokenType type) {
        return type.isLiteral()
                || type == TokenType.STRING_INTERP_START
                || type == TokenType.KW_NULL
                || type == TokenType.KW_THIS
                || type == TokenType.KW_SUPER
                || type == TokenType.IDENTIFIER
                || type == TokenType.OPEN_PAREN
                || type == TokenType.OPEN_BRACE
                || type == TokenType.KW_NEW
                || type == TokenType.KW_SIZEOF
                || (type.isTypeKeyword() && type != TokenType.KW_VOID);
    }

    private boolean canStartUnambiguousCastOperand(TokenType type) {
        return canStartPrimary(type)
                || type == TokenType.BANG
                || type == TokenType.BIT_NOT;
    }

}