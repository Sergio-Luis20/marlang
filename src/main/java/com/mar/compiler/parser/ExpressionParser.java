package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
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

        Expression left = parseBinary(level + 1);
        Set<TokenType> currentOperators = TokenType.getOperatorsAtLevel(level);

        while (true) {
            Token token = tokens.peek();
            if (currentOperators.contains(token.type())) {
                Token operator = tokens.advance();
                Expression right = parseBinary(level + 1);
                left = new BinaryExpression(left, operator, right);
            } else {
                break;
            }
        }

        return left;
    }

    private Expression parseUnary() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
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
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '.' for member access.");
                expr = new MemberAccessExpression(expr, name, false);
            } else if (tokens.match(TokenType.QUESTION_DOT)) {
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after '?.' for safe member access.");
                expr = new MemberAccessExpression(expr, name, true);
            } else if (tokens.match(TokenType.OPEN_PAREN)) {
                List<Expression> arguments = new ArrayList<>();
                if (!tokens.check(TokenType.CLOSE_PAREN)) {
                    do {
                        arguments.add(parseExpression());
                    } while (tokens.match(TokenType.COMMA));
                }
                Token paren = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after arguments.");
                expr = new CallExpression(expr, arguments, paren);
            } else if (tokens.check(TokenType.DOUBLE_BANG)) {
                Token operator = tokens.advance();
                expr = new NullAssertionExpression(expr, operator);
            } else if (tokens.match(TokenType.OPEN_BRACKET)) {
                Expression index = parseExpression();
                Token bracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after index expression.");
                expr = new IndexExpression(expr, index, bracket);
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
        } else if (token.type().isLiteral()) {
            return new LiteralExpression(tokens.advance());
        } else if (token.type() == TokenType.IDENTIFIER) {
            return new IdentifierExpression(tokens.advance());
        } else {
            throw new SyntaxException(token.pos(), "Unexpected token '" + token.lexeme() + "', expected expression.");
        }
    }

}
