package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.Position;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.ast.concrete.statement.BlockStatement;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.MarType;
import lombok.AllArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@AllArgsConstructor
public class ExpressionParser {

    private final Parser parser;

    private static final ThreadLocal<Integer> SWITCH_CASE_HEADER_DEPTH = ThreadLocal.withInitial(() -> 0);

    static void enterSwitchCaseHeader() {
        SWITCH_CASE_HEADER_DEPTH.set(SWITCH_CASE_HEADER_DEPTH.get() + 1);
    }

    static void exitSwitchCaseHeader() {
        int next = SWITCH_CASE_HEADER_DEPTH.get() - 1;
        if (next <= 0) {
            SWITCH_CASE_HEADER_DEPTH.remove();
        } else {
            SWITCH_CASE_HEADER_DEPTH.set(next);
        }
    }

    public Expression parseExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token token = tokens.peek();
        return switch (token.type()) {
            case KW_SWAP -> parseSwapExpression();
            case KW_ASM -> parseAsmExpression();
            default -> parseAssignment();
        };
    }

    private boolean isLambdaStart() {
        TokenStream tokens = parser.getTokens();
        int base = 0;
        if (tokens.peek(0).type() == TokenType.KW_ASYNC) {
            if (tokens.peek(1).type() == TokenType.OPEN_BRACE) {
                return false;
            }
            base = 1;
        }
        Token first = tokens.peek(base);
        if (first.type() == TokenType.IDENTIFIER && tokens.peek(base + 1).type() == TokenType.ARROW) {
            return true;
        }
        if (first.type() != TokenType.OPEN_PAREN) {
            return false;
        }
        if (tokens.peek(base + 1).type() == TokenType.CLOSE_PAREN) {
            return tokens.peek(base + 2).type() == TokenType.ARROW;
        }
        int offset = base + 1;
        while (true) {
            int typeLen = parser.getTypeParser().skipType(offset);
            if (typeLen > 0
                    && tokens.peek(offset + typeLen).type() == TokenType.IDENTIFIER
                    && (tokens.peek(offset + typeLen + 1).type() == TokenType.COMMA
                    || tokens.peek(offset + typeLen + 1).type() == TokenType.CLOSE_PAREN)) {
                offset += typeLen + 1;
            } else if (tokens.peek(offset).type() == TokenType.IDENTIFIER
                    && (tokens.peek(offset + 1).type() == TokenType.COMMA
                    || tokens.peek(offset + 1).type() == TokenType.CLOSE_PAREN)) {
                offset += 1;
            } else {
                return false;
            }
            if (tokens.peek(offset).type() == TokenType.COMMA) {
                offset++;
            } else {
                break;
            }
        }
        return tokens.peek(offset).type() == TokenType.CLOSE_PAREN
                && tokens.peek(offset + 1).type() == TokenType.ARROW;
    }

    private LambdaExpression parseLambdaExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Position startPos = tokens.peek().pos();
        boolean isAsync = tokens.match(TokenType.KW_ASYNC);
        List<LambdaExpression.LambdaParameter> params = new ArrayList<>();

        if (tokens.check(TokenType.IDENTIFIER)) {
            Token name = tokens.advance();
            params.add(new LambdaExpression.LambdaParameter(null, name));
        } else {
            tokens.consume(TokenType.OPEN_PAREN, "Expected '(' at start of lambda parameter list.");
            if (!tokens.check(TokenType.CLOSE_PAREN)) {
                boolean sawTyped = false;
                boolean sawUntyped = false;
                do {
                    int typeLen = parser.getTypeParser().skipType(0);
                    if (typeLen > 0
                            && tokens.peek(typeLen).type() == TokenType.IDENTIFIER
                            && (tokens.peek(typeLen + 1).type() == TokenType.COMMA
                            || tokens.peek(typeLen + 1).type() == TokenType.CLOSE_PAREN)) {
                        MarType paramType = parser.parseType();
                        Token paramName = tokens.consume(TokenType.IDENTIFIER, "Expected lambda parameter name.");
                        params.add(new LambdaExpression.LambdaParameter(paramType, paramName));
                        sawTyped = true;
                    } else {
                        Token paramName = tokens.consume(TokenType.IDENTIFIER, "Expected lambda parameter name.");
                        params.add(new LambdaExpression.LambdaParameter(null, paramName));
                        sawUntyped = true;
                    }
                } while (tokens.match(TokenType.COMMA));

                if (sawTyped && sawUntyped) {
                    throw new SyntaxException(startPos, "Cannot mix explicitly typed and inferred parameters in a lambda expression.");
                }
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after lambda parameters.");
        }

        Token arrow = tokens.consume(TokenType.ARROW, "Expected '->' in lambda expression.");
        if (tokens.check(TokenType.OPEN_BRACE)) {
            Statement bodyStmt = parser.parseStatement();
            if (!(bodyStmt instanceof BlockStatement blockBody)) {
                throw new SyntaxException(bodyStmt.pos(), "Expected block statement for lambda body.");
            }
            return new LambdaExpression(startPos.to(blockBody.pos()), params, arrow, null, blockBody, isAsync);
        }
        Expression exprBody = parseExpression();
        return new LambdaExpression(startPos.to(exprBody.pos()), params, arrow, exprBody, null, isAsync);
    }

    private SwapExpression parseSwapExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token swapKeyword = tokens.advance(); // consume 'swap'

        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'swap'.");
        Expression executor = parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after executor.");

        if (tokens.match(TokenType.ARROW)) {
            Expression arrowExpr = parseExpression();
            return new SwapExpression(swapKeyword, executor, null, arrowExpr);
        }

        Statement body = parser.parseStatement();
        return new SwapExpression(swapKeyword, executor, body, null);
    }

    private AsmExpression parseAsmExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token asmKeyword = tokens.advance();
        Expression dialect = null;
        if (tokens.match(TokenType.OPEN_PAREN)) {
            dialect = parseExpression();
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after asm dialect.");
        }
        boolean isVolatile = tokens.match(TokenType.KW_VOLATILE);

        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after 'asm'.");

        List<Expression> instructions = new ArrayList<>();
        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            Token current = tokens.peek();
            switch (current.type()) {
                case STRING_LIT -> instructions.add(new LiteralExpression(tokens.advance()));
                case IDENTIFIER -> instructions.add(new IdentifierExpression(tokens.advance()));
                default -> throw new SyntaxException(current.pos(),
                        "Assembly blocks only accept string literals or compile-time constant identifiers.");
            }
            if (!tokens.match(TokenType.COMMA)) {
                break;
            }
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after assembly instructions.");

        List<AsmBinding> bindings = new ArrayList<>();
        Token outputRegister = null;
        MarType outputType = null;
        Token outputConstraint = null;
        List<Token> clobbers = new ArrayList<>();
        List<Token> options = new ArrayList<>();

        if (tokens.match(TokenType.KW_WITH)) {
            tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after 'with'.");

            while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
                if (tokens.check(TokenType.IDENTIFIER)
                        && "clobber".equals(tokens.peek().lexeme())
                        && tokens.peek(1).type() == TokenType.OPEN_BRACE) {
                    tokens.advance();
                    parseAsmTokenList(tokens, clobbers, "clobber");
                } else if (tokens.check(TokenType.IDENTIFIER)
                        && "options".equals(tokens.peek().lexeme())
                        && tokens.peek(1).type() == TokenType.OPEN_BRACE) {
                    tokens.advance();
                    parseAsmTokenList(tokens, options, "options");
                } else if (tokens.match(TokenType.ARROW)) {
                    MarType explicitOutType = null;
                    if (tokens.match(TokenType.OPEN_PAREN)) {
                        explicitOutType = parser.parseType();
                        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after assembly output type.");
                    }
                    Token constraint = tokens.check(TokenType.STRING_LIT) ? tokens.advance() : null;
                    Token name = tokens.consume(TokenType.IDENTIFIER, "Expected register or placeholder name after '->'.");
                    if (tokens.match(TokenType.THICK_ARROW)) {
                        if (explicitOutType != null) {
                            throw new SyntaxException(name.pos(),
                                    "Output binding '-> " + name.lexeme() + " => target' infers its type from the target lvalue; remove '(Type)'.");
                        }
                        Expression target = parseExpression();
                        bindings.add(new AsmBinding(AsmBinding.Direction.OUT, constraint, name, target));
                    } else {
                        if (outputRegister != null) {
                            throw new SyntaxException(name.pos(),
                                    "Only one expression-returning '->' output is allowed; use '-> name => target' for multiple outputs.");
                        }
                        outputRegister = name;
                        outputType = explicitOutType;
                        outputConstraint = constraint;
                    }
                } else {
                    AsmBinding.Direction dir = AsmBinding.Direction.IN;
                    boolean explicitDir = false;
                    if (tokens.check(TokenType.IDENTIFIER) && tokens.peek(1).type() != TokenType.THICK_ARROW) {
                        String lex = tokens.peek().lexeme();
                        if ("in".equals(lex)) {
                            tokens.advance();
                            dir = AsmBinding.Direction.IN;
                            explicitDir = true;
                        } else if ("out".equals(lex)) {
                            tokens.advance();
                            dir = AsmBinding.Direction.OUT;
                            explicitDir = true;
                        } else if ("inout".equals(lex)) {
                            tokens.advance();
                            dir = AsmBinding.Direction.INOUT;
                            explicitDir = true;
                        }
                    }
                    Token constraint = tokens.check(TokenType.STRING_LIT) ? tokens.advance() : null;
                    if (!explicitDir && constraint != null) {
                        String raw = constraint.lexeme();
                        if (raw.length() >= 3 && raw.charAt(1) == '=') {
                            dir = AsmBinding.Direction.OUT;
                        } else if (raw.length() >= 3 && raw.charAt(1) == '+') {
                            dir = AsmBinding.Direction.INOUT;
                        }
                    }
                    Token placeholder = tokens.consume(TokenType.IDENTIFIER, "Expected placeholder identifier.");
                    tokens.consume(TokenType.THICK_ARROW, "Expected '=>' after assembly placeholder.");
                    Expression expr = parseExpression();
                    bindings.add(new AsmBinding(dir, constraint, placeholder, expr));
                }

                if (!tokens.match(TokenType.COMMA)) {
                    break;
                }
            }

            tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after 'with' block.");
        }

        return new AsmExpression(
                asmKeyword, dialect, isVolatile, instructions, bindings,
                outputRegister, outputType, outputConstraint, clobbers, options
        );
    }

    private void parseAsmTokenList(TokenStream tokens, List<Token> dest, String clauseName) throws SyntaxException {
        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after '" + clauseName + "'.");
        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            Token item = tokens.peek();
            if (item.type() == TokenType.IDENTIFIER || item.type() == TokenType.STRING_LIT) {
                dest.add(tokens.advance());
            } else {
                throw new SyntaxException(item.pos(),
                        "Expected identifier or string literal inside '" + clauseName + "' block.");
            }
            if (!tokens.match(TokenType.COMMA)) {
                break;
            }
        }
        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after '" + clauseName + "' block.");
    }

    private Expression parseAssignment() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (SWITCH_CASE_HEADER_DEPTH.get() == 0 && isLambdaStart()) {
            return parseLambdaExpression();
        }
        Expression expr = parsePipe();

        Token token = tokens.peek();
        if (token.type().isAssignmentOperator()) {
            Token operator = tokens.advance();
            Expression value = parseExpression();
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
        if (tokens.check(TokenType.KW_AWAIT)) {
            Token awaitKw = tokens.advance();
            Expression operand = parseUnary();
            return new AwaitExpression(awaitKw, operand);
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
        boolean wasParenthesized = tokens.check(TokenType.OPEN_PAREN);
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
            } else if (tokens.check(TokenType.BANG)) {
                Token operator = tokens.advance();
                expr = new NullAssertionExpression(expr, operator);
            } else if (tokens.match(TokenType.OPEN_BRACKET)) {
                if (!wasParenthesized && expr instanceof NewObjectExpression) {
                    throw new SyntaxException(
                            tokens.previous().pos(),
                            "Cannot index or slice directly on 'new Type(...)'; wrap it in parentheses: '(new Type(...))[...]'."
                    );
                }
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
                    } else if (tokens.match(TokenType.COMMA)) {
                        List<Expression> indices = new ArrayList<>();
                        indices.add(first);
                        do {
                            indices.add(parseExpression());
                        } while (tokens.match(TokenType.COMMA));
                        Token bracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after index expressions.");
                        expr = new IndexExpression(expr, indices, bracket);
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
        } else if (token.type() == TokenType.KW_ASYNC && tokens.peek(1).type() == TokenType.OPEN_BRACE) {
            Token asyncKw = tokens.advance();
            Token openBrace = tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after 'async'.");
            List<Statement> stmts = parser.parseStatements(t -> !t.check(TokenType.CLOSE_BRACE));
            Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after 'async' block.");
            return new AsyncBlockExpression(asyncKw, new BlockStatement(openBrace.pos().to(closeBrace.pos()), stmts));
        } else if ((token.type() == TokenType.KW_UNSAFE || token.type() == TokenType.KW_SAFE)
                && tokens.peek(1).type() == TokenType.OPEN_BRACE) {
            Token kw = tokens.advance();
            boolean isUnsafe = (kw.type() == TokenType.KW_UNSAFE);
            tokens.consume(TokenType.OPEN_BRACE, "Expected '{' after '" + kw.lexeme() + "'.");
            List<Statement> stmts = parser.parseStatements(t -> !t.check(TokenType.CLOSE_BRACE));
            Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after '" + kw.lexeme() + "' block.");
            return new SafetyBlockExpression(kw, isUnsafe, stmts, closeBrace);
        } else if (tokens.check(TokenType.OPEN_BRACE)) {
            return parseBraceExpression();
        } else if (token.type() == TokenType.KW_NEW) {
            return parseNewExpression();
        } else if (token.type() == TokenType.KW_SIZEOF) {
            return parseSizeofExpression();
        } else if (token.type() == TokenType.KW_TYPEOF) {
            return parseTypeOfExpression();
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


    private Expression parseBraceExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token openBrace = tokens.peek();

        // Empty '{}' -> BlockExpression (also accepted as empty initializer/dummy semantically when contextual type applies)
        if (tokens.peek(1).type() == TokenType.CLOSE_BRACE) {
            tokens.advance();
            Token closeBrace = tokens.advance();
            return new BlockExpression(openBrace.pos().to(closeBrace.pos()), List.of());
        }

        // Designated struct/union initializer: { .x = 10, .y = 20 }
        if (tokens.peek(1).type() == TokenType.DOT
                && tokens.peek(2).type() == TokenType.IDENTIFIER
                && tokens.peek(3).type() == TokenType.ASSIGN) {
            return parseDesignatedInitializer();
        }

        // Dummy literal: { username: "Fulano", registered: true } or { float x: 1, int y }
        if (isDummyLiteralStart()) {
            return parseDummyLiteral();
        }

        // Positional struct/union initializer: { expr1, expr2 } (no ';' at top level inside braces)
        if (isPositionalInitializerStart()) {
            return parsePositionalInitializer();
        }

        tokens.advance(); // consume '{'
        List<Statement> statements = parser.parseStatements(t -> !t.check(TokenType.CLOSE_BRACE));
        Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after block.");
        return new BlockExpression(openBrace.pos().to(closeBrace.pos()), statements);
    }

    private boolean isDummyLiteralStart() {
        TokenStream tokens = parser.getTokens();
        // Check: no top-level ';' inside braces before matching '}'
        if (hasTopLevelSemicolonInBraces()) {
            return false;
        }
        Token first = tokens.peek(1);
        // Form 1: IDENTIFIER ':' expr  (but NOT labeled statement like 'lbl: while (...)')
        if (first.type() == TokenType.IDENTIFIER && tokens.peek(2).type() == TokenType.COLON) {
            TokenType afterColon = tokens.peek(3).type();
            return !isStatementOnlyKeyword(afterColon) && afterColon != TokenType.OPEN_BRACE;
        }
        // Form 2: Type IDENTIFIER (':' | ',' | '}')
        int typeLen = parser.getTypeParser().skipType(1);
        if (typeLen > 0 && tokens.peek(1 + typeLen).type() == TokenType.IDENTIFIER) {
            TokenType afterName = tokens.peek(1 + typeLen + 1).type();
            return afterName == TokenType.COLON || afterName == TokenType.COMMA || afterName == TokenType.CLOSE_BRACE;
        }
        return false;
    }

    private boolean isPositionalInitializerStart() {
        TokenStream tokens = parser.getTokens();
        TokenType first = tokens.peek(1).type();
        if (isStatementOnlyKeyword(first) || first == TokenType.KW_SWAP || first == TokenType.KW_ASM) {
            return false;
        }
        return !hasTopLevelSemicolonInBraces();
    }

    private boolean hasTopLevelSemicolonInBraces() {
        TokenStream tokens = parser.getTokens();
        int depth = 0;
        int offset = 1;
        while (true) {
            TokenType t = tokens.peek(offset).type();
            if (t == TokenType.EOF) {
                return false;
            }
            if (t == TokenType.OPEN_BRACE || t == TokenType.OPEN_PAREN || t == TokenType.OPEN_BRACKET) {
                depth++;
            } else if (t == TokenType.CLOSE_BRACE || t == TokenType.CLOSE_PAREN || t == TokenType.CLOSE_BRACKET) {
                if (depth == 0) {
                    return false;
                }
                depth--;
            } else if (t == TokenType.SEMICOLON && depth == 0) {
                return true;
            }
            offset++;
        }
    }

    private static boolean isStatementOnlyKeyword(TokenType type) {
        return switch (type) {
            case KW_IF, KW_WHILE, KW_DO, KW_FOR, KW_SWITCH,
                 KW_BREAK, KW_CONTINUE, KW_YIELD, KW_RETURN,
                 KW_TRY, KW_THROW, KW_UNSAFE, KW_SAFE,
                 KW_IMPORT, KW_STRUCT, KW_UNION, KW_CLASS,
                 KW_INTERFACE, KW_ANNOTATION, KW_ENUM, AT -> true;
            default -> false;
        };
    }

    private InitializerExpression parseDesignatedInitializer() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token openBrace = tokens.advance(); // consume '{'
        List<InitializerExpression.FieldInit> fields = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_BRACE)) {
            do {
                if (tokens.check(TokenType.CLOSE_BRACE)) {
                    break; // trailing comma
                }
                tokens.consume(TokenType.DOT, "Expected '.' before field name in designated initializer.");
                Token fieldName = tokens.consume(TokenType.IDENTIFIER, "Expected field name after '.' in designated initializer.");
                tokens.consume(TokenType.ASSIGN, "Expected '=' after field name '." + fieldName.lexeme() + "'.");
                Expression value = parseExpression();
                fields.add(new InitializerExpression.FieldInit(fieldName, value));
            } while (tokens.match(TokenType.COMMA));
        }
        Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after designated initializer.");
        return new InitializerExpression(openBrace.pos().to(closeBrace.pos()), true, fields, closeBrace);
    }

    private InitializerExpression parsePositionalInitializer() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token openBrace = tokens.advance(); // consume '{'
        List<InitializerExpression.FieldInit> fields = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_BRACE)) {
            do {
                if (tokens.check(TokenType.CLOSE_BRACE)) {
                    break; // trailing comma
                }
                Expression value = parseExpression();
                fields.add(new InitializerExpression.FieldInit(null, value));
            } while (tokens.match(TokenType.COMMA));
        }
        Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after initializer.");
        return new InitializerExpression(openBrace.pos().to(closeBrace.pos()), false, fields, closeBrace);
    }

    private DummyLiteralExpression parseDummyLiteral() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token openBrace = tokens.advance(); // consume '{'
        List<DummyLiteralExpression.DummyFieldInit> fields = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_BRACE)) {
            do {
                if (tokens.check(TokenType.CLOSE_BRACE)) {
                    break; // trailing comma
                }
                MarType explicitType = null;
                if (!(tokens.check(TokenType.IDENTIFIER) && tokens.peek(1).type() == TokenType.COLON)) {
                    int typeLen = parser.getTypeParser().skipType(0);
                    if (typeLen > 0 && tokens.peek(typeLen).type() == TokenType.IDENTIFIER) {
                        explicitType = parser.parseType();
                    }
                }
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected field name in dummy literal.");
                Expression value = null;
                if (tokens.match(TokenType.COLON)) {
                    value = parseExpression();
                } else if (explicitType == null) {
                    throw new SyntaxException(tokens.peek().pos(), "Expected ':' after field name '" + name.lexeme() + "' in dummy literal.");
                }
                fields.add(new DummyLiteralExpression.DummyFieldInit(explicitType, name, value));
            } while (tokens.match(TokenType.COMMA));
        }
        Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after dummy literal.");
        return new DummyLiteralExpression(openBrace.pos().to(closeBrace.pos()), fields, closeBrace);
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

        if (tokens.match(TokenType.OPEN_PAREN)) {
            Expression value = parseExpression();
            Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after value in 'new (expr)'.");
            return new NewValueExpression(keyword, value, closeParen);
        }

        if (tokens.check(TokenType.OPEN_BRACE)) {
            Expression init = parseBraceExpression();
            return new NewBraceExpression(keyword, null, init);
        }

        MarType targetType = parser.parseNonFunctionType();

        if (tokens.check(TokenType.OPEN_PAREN) && isNewFunctionArraySuffix()) {
            targetType = parseNewFunctionTypeSuffix(targetType);
        }

        if (tokens.check(TokenType.OPEN_BRACE)) {
            Expression init = parseBraceExpression();
            return new NewBraceExpression(keyword, targetType, init);
        }

        if (tokens.match(TokenType.OPEN_BRACKET)) {
            List<Expression> dims = new ArrayList<>();
            do {
                dims.add(parseExpression());
            } while (tokens.match(TokenType.COMMA));
            Token closeBracket = tokens.consume(TokenType.CLOSE_BRACKET, "Expected ']' after array size.");
            return new NewArrayExpression(keyword, targetType, dims, closeBracket);
        }

        tokens.consume(TokenType.OPEN_PAREN, "Expected '(', '[', or '{' after type in 'new' expression.");
        List<Expression> arguments = parseArgumentList();
        Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after arguments.");
        return new NewObjectExpression(keyword, targetType, arguments, closeParen);
    }

    private boolean isNewFunctionArraySuffix() {
        TokenStream tokens = parser.getTokens();
        if (!tokens.check(TokenType.OPEN_PAREN)) {
            return false;
        }
        int offset = 1;
        if (tokens.peek(offset).type() == TokenType.CLOSE_PAREN) {
            offset++;
        } else if (tokens.peek(offset).type() == TokenType.KW_VOID
                && tokens.peek(offset + 1).type() == TokenType.CLOSE_PAREN) {
            offset += 2;
        } else {
            while (true) {
                int pLen = parser.getTypeParser().skipType(offset);
                if (pLen == 0) {
                    return false;
                }
                offset += pLen;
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
            if (tokens.peek(offset).type() != TokenType.CLOSE_PAREN) {
                return false;
            }
            offset++;
        }
        while (tokens.peek(offset).type() == TokenType.XOR || tokens.peek(offset).type() == TokenType.STAR) {
            offset++;
        }
        return tokens.peek(offset).type() == TokenType.OPEN_BRACKET;
    }

    private MarType parseNewFunctionTypeSuffix(MarType baseType) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' in function type.");
        List<MarType> paramTypes = new ArrayList<>();
        boolean variadic = false;
        if (!tokens.check(TokenType.CLOSE_PAREN)) {
            if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                tokens.advance();
            } else {
                do {
                    paramTypes.add(parser.parseType());
                    if (tokens.match(TokenType.ELLIPSIS)) {
                        variadic = true;
                        break;
                    }
                } while (tokens.match(TokenType.COMMA));
            }
        }
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function parameter types.");
        MarType type = new FunctionType(baseType, paramTypes, variadic);
        while (true) {
            if (tokens.match(TokenType.XOR)) {
                type = new ManagedReferenceType(type);
            } else if (tokens.match(TokenType.STAR)) {
                type = new PointerType(type);
            } else {
                break;
            }
        }
        return type;
    }

    private TypeOfExpression parseTypeOfExpression() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'typeof'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'typeof'.");
        int typeLen = parser.getTypeParser().skipType(0);
        if (typeLen > 0 && tokens.peek(typeLen).type() == TokenType.CLOSE_PAREN) {
            MarType targetType = parser.parseType();
            Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after type in 'typeof'.");
            return new TypeOfExpression(keyword, targetType, closeParen);
        }
        Expression targetExpr = parseExpression();
        Token closeParen = tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after expression in 'typeof'.");
        return new TypeOfExpression(keyword, targetExpr, closeParen);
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
        MarType elementType = parser.getTypeParser().parseStackAllocElementType();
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

        int typeLen = parser.getTypeParser().skipStackAllocElementType(0);
        if (typeLen == 0 || tokens.peek(typeLen).type() != TokenType.OPEN_BRACKET) {
            return false;
        }
        if (tokens.peek(typeLen + 1).type() == TokenType.CLOSE_BRACKET
                || parser.getTypeParser().isBracketSliceRange(typeLen)) {
            return false;
        }

        boolean isPrimitiveType = first.type().isTypeKeyword()
                || first.type() == TokenType.KW_CONST
                || first.type() == TokenType.KW_WEAK;
        boolean isBareQualifiedIdent = first.type() == TokenType.IDENTIFIER;
        for (int i = 0; isBareQualifiedIdent && i < typeLen; i++) {
            TokenType tt = tokens.peek(i).type();
            if ((i % 2 == 0 && tt != TokenType.IDENTIFIER)
                    || (i % 2 == 1 && tt != TokenType.DOT)) {
                isBareQualifiedIdent = false;
            }
        }
        boolean isCompoundType = typeLen > 1 && !isBareQualifiedIdent;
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
        boolean looksLikeIdentIndexing = firstInside.type() == TokenType.IDENTIFIER
                && tokens.peek(2).type() == TokenType.OPEN_BRACKET
                && tokens.peek(3).type() != TokenType.CLOSE_BRACKET;
        boolean unambiguouslyType = firstInside.type().isTypeKeyword()
                || firstInside.type() == TokenType.KW_CONST
                || firstInside.type() == TokenType.KW_WEAK
                || (typeLen > 1 && !looksLikeIdentIndexing);
        TokenType after = tokens.peek(closeParenOffset + 1).type();

        if (unambiguouslyType) {
            return (after.isUnaryOperator() && after != TokenType.KW_DEFER) || canStartPrimary(after);
        }

        // Single identifier inside '(', e.g. (Foo) x vs (a) - b, (a) * b, (a) & b, (fn)(), (fn)(a, b)
        if (after == TokenType.OPEN_PAREN && isEmptyOrMultiArgParenList(closeParenOffset + 1)) {
            return false;
        }
        return canStartUnambiguousCastOperand(after);
    }

    private boolean isEmptyOrMultiArgParenList(int openParenOffset) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(openParenOffset).type() != TokenType.OPEN_PAREN) return false;
        if (tokens.peek(openParenOffset + 1).type() == TokenType.CLOSE_PAREN) return true;
        int depth = 0;
        int off = openParenOffset + 1;
        while (true) {
            TokenType t = tokens.peek(off).type();
            if (t == TokenType.EOF) return false;
            if (t == TokenType.OPEN_PAREN || t == TokenType.OPEN_BRACKET || t == TokenType.OPEN_BRACE) depth++;
            else if (t == TokenType.CLOSE_PAREN || t == TokenType.CLOSE_BRACKET || t == TokenType.CLOSE_BRACE) {
                if (depth == 0) return false;
                depth--;
            } else if (t == TokenType.COMMA && depth == 0) return true;
            off++;
        }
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
                || type == TokenType.KW_TYPEOF
                || type == TokenType.KW_UNSAFE
                || type == TokenType.KW_SAFE
                || (type.isTypeKeyword() && type != TokenType.KW_VOID);
    }

    private boolean canStartUnambiguousCastOperand(TokenType type) {
        return canStartPrimary(type)
                || type == TokenType.BANG
                || type == TokenType.BIT_NOT;
    }

}