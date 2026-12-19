package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;
import lombok.AllArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@AllArgsConstructor
public class StatementParser {

    private final Parser parser;

    public Statement parseStatement() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token token = tokens.peek();
        TokenType type = token.type();

        return switch (type) {
            case KW_IMPORT -> parseImport();
            case OPEN_BRACE -> parseBlock();
            case KW_IF -> parseIf();
            case KW_WHILE -> parseWhile();
            case KW_DO -> parseDoWhile();
            case KW_FOR -> parseFor();
            case KW_SWITCH -> parseSwitch();
            case KW_BREAK -> parseBreak();
            case KW_CONTINUE -> parseContinue();
            case KW_YIELD -> parseYield();
            case KW_RETURN -> parseReturn();
            default -> {
                Token nextToken = tokens.peek(1);

                if (token.type() == TokenType.IDENTIFIER && nextToken.type() == TokenType.COLON) {
                    Token label = tokens.advance();
                    tokens.advance(); // consume ':'
                    Statement statement = parseStatement();
                    yield new LabeledStatement(label, statement);
                }

                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration();
                }

                if (isDeclarationStart()) {
                    Set<TokenType> modifiers = parser.parseModifiers();
                    MarType declaredType = parser.parseType();
                    Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after type.");

                    if (tokens.match(TokenType.OPEN_PAREN)) {
                        yield parseFunctionDeclarationRest(modifiers, declaredType, name);
                    } else {
                        yield parseVariableDeclarationRest(modifiers, declaredType, name, false);
                    }
                }

                yield parseExpressionStatement();
            }
        };
    }

    private Statement parseImport() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'import'

        List<Token> segments = new ArrayList<>();
        segments.add(tokens.consume(TokenType.IDENTIFIER, "Expected module name after 'import'."));

        boolean wildcard = false;
        while (tokens.match(TokenType.DOT)) {
            if (tokens.match(TokenType.STAR)) {
                wildcard = true;
                break;
            }
            segments.add(tokens.consume(TokenType.IDENTIFIER, "Expected identifier or '*' after '.' in import."));
        }

        Token alias = null;
        if (tokens.match(TokenType.KW_AS)) {
            if (wildcard) {
                throw new SyntaxException(tokens.peek().pos(), "Wildcard import cannot have an 'as' alias.");
            }
            alias = tokens.consume(TokenType.IDENTIFIER, "Expected alias identifier after 'as'.");
        }

        tokens.consume(TokenType.SEMICOLON, "Expected ';' after import declaration.");
        return new ImportDeclarationStatement(keyword, segments, wildcard, alias);
    }

    private boolean isTypeDeclarationStart() {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        TokenType kw = tokens.peek(modOffset).type();
        return kw == TokenType.KW_STRUCT || kw == TokenType.KW_UNION;
    }

    private Statement parseTypeDeclaration() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Set<TokenType> modifiers = parser.parseModifiers();
        Token keyword = tokens.advance(); // 'struct' or 'union'
        Token name = tokens.consume(TokenType.IDENTIFIER, "Expected type name after '" + keyword.lexeme() + "'.");
        List<MarType> implementedInterfaces = parseImplementsList();
        List<Statement> members = parseTypeMembers(name.lexeme());

        if (keyword.type() == TokenType.KW_STRUCT) {
            return new StructDeclarationStatement(modifiers, keyword, name, implementedInterfaces, members);
        }
        return new UnionDeclarationStatement(modifiers, keyword, name, implementedInterfaces, members);
    }

    private List<MarType> parseImplementsList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<MarType> interfaces = new ArrayList<>();
        if (tokens.match(TokenType.KW_IMPLEMENTS)) {
            do {
                interfaces.add(parser.parseType());
            } while (tokens.match(TokenType.COMMA));
        }
        return interfaces;
    }

    private List<Statement> parseTypeMembers(String ownerName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start body of '" + ownerName + "'.");
        List<Statement> members = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            if (isTypeDeclarationStart()) {
                members.add(parseTypeDeclaration());
            } else if (isConstructorDeclarationStart(ownerName)) {
                Set<TokenType> mods = parser.parseModifiers();
                Token ctorName = tokens.advance(); // consume ownerName
                tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after constructor name.");
                List<Parameter> params = parseParameterList();
                tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after constructor parameters.");
                BlockStatement body = (BlockStatement) parseBlock();
                members.add(new ConstructorDeclarationStatement(mods, ctorName, params, body));
            } else {
                Set<TokenType> mods = parser.parseModifiers();
                MarType memberType = parser.parseType();
                Token memberName = tokens.consume(TokenType.IDENTIFIER, "Expected member name.");
                if (tokens.match(TokenType.OPEN_PAREN)) {
                    members.add(parseFunctionDeclarationRest(mods, memberType, memberName));
                } else {
                    members.add(parseVariableDeclarationRest(mods, memberType, memberName, false));
                }
            }
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after body of '" + ownerName + "'.");
        return members;
    }

    private boolean isConstructorDeclarationStart(String ownerName) {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        Token tok = tokens.peek(modOffset);
        return tok.type() == TokenType.IDENTIFIER
                && tok.lexeme().equals(ownerName)
                && isFunctionDeclarationHeader(modOffset + 1);
    }

    private boolean isDeclarationStart() {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        int typeOffset = parser.getTypeParser().skipType(modOffset);
        if (typeOffset == 0) {
            return false;
        }

        int nameOffset = modOffset + typeOffset;
        if (tokens.peek(nameOffset).type() != TokenType.IDENTIFIER) {
            return false;
        }

        TokenType afterName = tokens.peek(nameOffset + 1).type();
        if (afterName == TokenType.ASSIGN || afterName == TokenType.COMMA || afterName == TokenType.SEMICOLON) {
            return true;
        }

        return afterName == TokenType.OPEN_PAREN && isFunctionDeclarationHeader(nameOffset + 1);
    }

    private boolean isFunctionDeclarationHeader(int openParenOffset) {
        TokenStream tokens = parser.getTokens();
        if (tokens.peek(openParenOffset).type() != TokenType.OPEN_PAREN) {
            return false;
        }

        int offset = openParenOffset + 1;
        if (tokens.peek(offset).type() != TokenType.CLOSE_PAREN) {
            if (tokens.peek(offset).type() == TokenType.KW_VOID
                    && tokens.peek(offset + 1).type() == TokenType.CLOSE_PAREN) {
                offset++;
            } else {
                while (true) {
                    int paramTypeLen = parser.getTypeParser().skipType(offset);
                    if (paramTypeLen == 0) {
                        return false;
                    }
                    offset += paramTypeLen;
                    if (tokens.peek(offset).type() == TokenType.ELLIPSIS) {
                        offset++;
                    }
                    if (tokens.peek(offset).type() != TokenType.IDENTIFIER) {
                        return false;
                    }
                    offset++;
                    if (tokens.peek(offset).type() == TokenType.COMMA) {
                        offset++;
                    } else {
                        break;
                    }
                }
            }
        }

        if (tokens.peek(offset).type() != TokenType.CLOSE_PAREN) {
            return false;
        }
        TokenType afterParen = tokens.peek(offset + 1).type();
        return afterParen == TokenType.OPEN_BRACE || afterParen == TokenType.SEMICOLON;
    }

    private List<Parameter> parseParameterList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Parameter> parameters = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_PAREN)) {
            if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                tokens.advance(); // consume 'void'
            } else {
                do {
                    MarType paramType = parser.parseType();
                    boolean variadic = tokens.match(TokenType.ELLIPSIS);
                    Token paramName = tokens.consume(TokenType.IDENTIFIER, "Expected parameter name.");
                    parameters.add(new Parameter(paramType, paramName, variadic));

                    if (variadic) {
                        if (tokens.check(TokenType.COMMA)) {
                            throw new SyntaxException(tokens.peek().pos(), "Variadic parameter must be the last parameter.");
                        }
                        break;
                    }
                } while (tokens.match(TokenType.COMMA));
            }
        }
        return parameters;
    }

    private Statement parseVariableDeclarationRest(
            Set<TokenType> modifiers,
            MarType type,
            Token firstName,
            boolean forceSemicolon
    ) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<VariableDeclarator> declarators = new ArrayList<>();

        Token currentName = firstName;
        do {
            Expression initializer = null;
            if (tokens.match(TokenType.ASSIGN)) {
                initializer = parser.parseExpression();
            }

            declarators.add(new VariableDeclarator(currentName, initializer));

            if (!tokens.match(TokenType.COMMA)) {
                break;
            }
            currentName = tokens.consume(TokenType.IDENTIFIER, "Expected variable name after comma.");
        } while (true);

        VariableDeclarator last = declarators.getLast();
        boolean requiresSemicolon = forceSemicolon
                || last.initializer() == null
                || last.initializer().requiresSemicolonInExprStmt();

        if (requiresSemicolon) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after variable declaration.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }

        return new VariableDeclarationStatement(modifiers, type, declarators);
    }

    private Statement parseFunctionDeclarationRest(Set<TokenType> modifiers, MarType returnType, Token name) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Parameter> parameters = parseParameterList();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function parameters.");

        BlockStatement body = null;
        if (tokens.check(TokenType.OPEN_BRACE)) {
            body = (BlockStatement) parseBlock();
        } else {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after function declaration.");
        }

        return new FunctionDeclarationStatement(modifiers, returnType, name, parameters, body);
    }

    private Statement parseReturn() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'return'
        Expression value = null;
        if (!tokens.check(TokenType.SEMICOLON)) {
            value = parser.parseExpression();
        }
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after return statement.");
        return new ReturnStatement(keyword, value);
    }

    private Statement parseBreak() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'break'
        Token label = null;
        if (tokens.peek().type() == TokenType.IDENTIFIER) {
            label = tokens.advance();
        }
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after break statement.");
        return new BreakStatement(keyword, label);
    }

    private Statement parseContinue() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'continue'
        Token label = null;
        if (tokens.peek().type() == TokenType.IDENTIFIER) {
            label = tokens.advance();
        }
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after continue statement.");
        return new ContinueStatement(keyword, label);
    }

    private Statement parseYield() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'yield'
        Expression value = parser.parseExpression();
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after yield expression.");
        return new YieldStatement(keyword, value);
    }

    private Statement parseSwitch() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'switch'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'switch'.");
        Expression condition = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after switch condition.");

        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start switch body.");
        List<SwitchCase> cases = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            Token caseKeyword = tokens.peek();
            boolean isDefault = false;
            List<Expression> expressions = new ArrayList<>();

            if (tokens.match(TokenType.KW_CASE)) {
                do {
                    expressions.add(parser.parseExpression());
                } while (tokens.match(TokenType.COMMA));
            } else if (tokens.match(TokenType.KW_DEFAULT)) {
                isDefault = true;
            } else {
                throw new SyntaxException(tokens.peek().pos(), "Expected 'case' or 'default' inside switch statement.");
            }

            boolean isArrow = tokens.match(TokenType.ARROW);
            if (!isArrow) {
                tokens.consume(TokenType.COLON, "Expected ':' or '->' after switch case specifier.");
            }

            List<Statement> statements = new ArrayList<>();
            if (isArrow) {
                if (tokens.check(TokenType.OPEN_BRACE)) {
                    statements.add(parseBlock());
                } else {
                    statements.add(parseStatement());
                }
            } else {
                while (!tokens.check(TokenType.KW_CASE) && !tokens.check(TokenType.KW_DEFAULT) && !tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
                    statements.add(parseStatement());
                }
            }

            cases.add(new SwitchCase(caseKeyword, expressions, isDefault, isArrow, statements));
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after switch body.");
        return new SwitchStatement(keyword, condition, cases);
    }

    private Statement parseIf() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'if'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'if'.");
        Expression condition = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after if condition.");

        Statement thenBranch = parseStatement();
        Statement elseBranch = null;

        if (tokens.match(TokenType.KW_ELSE)) {
            elseBranch = parseStatement();
        }

        return new IfStatement(keyword, condition, thenBranch, elseBranch);
    }

    private Statement parseWhile() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'while'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'while'.");
        Expression condition = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after while condition.");

        Statement body = parseStatement();
        Statement elseBody = null;

        if (tokens.match(TokenType.KW_ELSE)) {
            elseBody = parseStatement();
        }

        return new WhileStatement(keyword, condition, body, elseBody);
    }

    private Statement parseDoWhile() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'do'
        Statement body = parseStatement();

        tokens.consume(TokenType.KW_WHILE, "Expected 'while' after 'do' body.");
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'while'.");
        Expression condition = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after do-while condition.");
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after do-while statement.");

        return new DoWhileStatement(keyword, body, condition);
    }

    private Statement parseFor() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'for'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'for'.");

        Statement initializer = null;
        if (!tokens.match(TokenType.SEMICOLON)) {
            if (isDeclarationStart()) {
                Set<TokenType> modifiers = parser.parseModifiers();
                MarType type = parser.parseType();
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected variable name.");
                initializer = parseVariableDeclarationRest(modifiers, type, name, true);
            } else {
                initializer = parseExpressionStatement();
            }
        }

        Expression condition = null;
        if (!tokens.check(TokenType.SEMICOLON)) {
            condition = parser.parseExpression();
        }
        tokens.consume(TokenType.SEMICOLON, "Expected ';' after for loop condition.");

        List<Expression> updates = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_PAREN)) {
            do {
                updates.add(parser.parseExpression());
            } while (tokens.match(TokenType.COMMA));
        }
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after for clauses.");

        Statement body = parseStatement();
        return new ForStatement(keyword, initializer, condition, updates, body);
    }

    private Statement parseBlock() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token openBrace = tokens.advance(); // consume '{'
        List<Statement> statements = parser.parseStatements(t -> !t.check(TokenType.CLOSE_BRACE));
        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after block.");
        return new BlockStatement(openBrace.pos(), statements);
    }

    private Statement parseExpressionStatement() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parser.parseExpression();

        if (expr.requiresSemicolonInExprStmt()) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after expression statement.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }

        return new ExpressionStatement(expr);
    }

}