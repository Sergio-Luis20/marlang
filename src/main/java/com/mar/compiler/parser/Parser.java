package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

@Getter
public class Parser {

    private final TokenStream tokens;
    private final StatementParser statementParser;
    private final ExpressionParser expressionParser;
    private final ModifierParser modifierParser;
    private final TypeParser typeParser;

    public Parser(List<Token> tokens) {
        this.tokens = new TokenStream(tokens);
        this.statementParser = new StatementParser(this);
        this.expressionParser = new ExpressionParser(this);
        this.modifierParser = new ModifierParser(this);
        this.typeParser = new TypeParser(this);
    }

    public List<Statement> parseStatements(Predicate<TokenStream> shouldContinue) throws SyntaxException {
        List<Statement> statements = new ArrayList<>();
        while (shouldContinue.test(tokens) && !tokens.isAtEnd()) {
            statements.add(parseStatement());
        }
        return statements;
    }

    public Statement parseStatement() throws SyntaxException {
        return statementParser.parseStatement();
    }

    public Expression parseExpression() throws SyntaxException {
        return expressionParser.parseExpression();
    }

    public Set<TokenType> parseModifiers() throws SyntaxException {
        return modifierParser.parseModifiers();
    }

    public MarType parseType() throws SyntaxException {
        return typeParser.parseType();
    }

    public MarType parseNonFunctionType() throws SyntaxException {
        return typeParser.parseNonFunctionType();
    }

    public List<TypeParameter> parseTypeParameterList() throws SyntaxException {
        return typeParser.parseTypeParameterList();
    }
}