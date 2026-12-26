package com.mar.compiler.parser;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

@Getter
public class Parser {

    public record DocConflict(Position overwrittenDocPos, Position winningDocPos, String message) {
    }

    private final TokenStream tokens;
    private final StatementParser statementParser;
    private final ExpressionParser expressionParser;
    private final ModifierParser modifierParser;
    private final TypeParser typeParser;

    private final Map<Token, List<DocumentationParser.RawDocComment>> leadingDocsByToken;
    private final Set<Token> consumedDocTokens = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<DocComment> moduleDocComments;
    private final Map<Object, DocComment> docCommentsByNode = new IdentityHashMap<>();
    private final List<DocConflict> docConflicts = new ArrayList<>();

    public Parser(List<Token> tokens) {
        this(tokens, Map.of(), List.of());
    }

    public Parser(
            List<Token> tokens,
            Map<Token, List<DocumentationParser.RawDocComment>> leadingDocsByToken,
            List<DocumentationParser.RawDocComment> rawModuleDocs
    ) {
        this.tokens = new TokenStream(tokens);
        this.statementParser = new StatementParser(this);
        this.expressionParser = new ExpressionParser(this);
        this.modifierParser = new ModifierParser(this);
        this.typeParser = new TypeParser(this);
        this.leadingDocsByToken = leadingDocsByToken != null ? leadingDocsByToken : Map.of();

        List<DocComment> parsedModuleDocs = new ArrayList<>();
        if (rawModuleDocs != null) {
            for (DocumentationParser.RawDocComment raw : rawModuleDocs) {
                parsedModuleDocs.add(DocumentationParser.parse(raw));
            }
        }
        this.moduleDocComments = Collections.unmodifiableList(parsedModuleDocs);
    }

    public Map<Object, DocComment> getDocCommentsByNode() {
        return docCommentsByNode;
    }

    public List<DocComment> getModuleDocComments() {
        return moduleDocComments;
    }

    public List<DocConflict> getDocConflicts() {
        return Collections.unmodifiableList(docConflicts);
    }

    public void attachLeadingDocsInRange(int startTokenIdx, int endTokenIdxInclusive, Object targetNode) {
        if (targetNode == null || leadingDocsByToken.isEmpty() || startTokenIdx < 0) {
            return;
        }
        int limit = Math.min(endTokenIdxInclusive, tokens.size() - 1);
        List<DocumentationParser.RawDocComment> collected = null;
        for (int i = startTokenIdx; i <= limit; i++) {
            Token tok = tokens.tokenAt(i);
            if (consumedDocTokens.contains(tok)) {
                continue;
            }
            List<DocumentationParser.RawDocComment> rawList = leadingDocsByToken.get(tok);
            if (rawList != null && !rawList.isEmpty()) {
                consumedDocTokens.add(tok);
                if (collected == null) {
                    collected = new ArrayList<>(rawList.size());
                }
                collected.addAll(rawList);
            }
        }
        if (collected == null || collected.isEmpty()) {
            return;
        }
        DocComment winning = DocumentationParser.parse(collected.getLast());
        if (collected.size() > 1) {
            for (int i = 0; i < collected.size() - 1; i++) {
                DocumentationParser.RawDocComment overwritten = collected.get(i);
                docConflicts.add(new DocConflict(
                        overwritten.pos(),
                        winning.pos(),
                        "Conflicting documentation comment: multiple '/** ... */' comments precede the same declaration; only the last one will be used."
                ));
            }
        }
        docCommentsByNode.put(targetNode, winning);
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
