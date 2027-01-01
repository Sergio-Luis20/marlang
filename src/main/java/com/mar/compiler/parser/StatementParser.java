package com.mar.compiler.parser;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.semantic.model.PlatformFilter;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

public class StatementParser {

    private final Parser parser;
    private List<PlatformFilter.FilePlatformDirective> pendingFilePlatforms;

    public StatementParser(Parser parser) {
        this.parser = parser;
    }

    public Statement parseStatement() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        while (tokens.check(TokenType.AT)
                && tokens.peek(1).type() == TokenType.IDENTIFIER
                && "file".equals(tokens.peek(1).lexeme())
                && tokens.peek(2).type() == TokenType.COLON) {
            PlatformFilter.FilePlatformDirective dir = parseFilePlatformDirective();
            if (pendingFilePlatforms == null) {
                pendingFilePlatforms = new ArrayList<>();
            }
            pendingFilePlatforms.add(dir);
        }
        int declStartIdx = tokens.getIndex();
        Token token = tokens.peek();
        TokenType type = token.type();

        Statement result = switch (type) {
            case KW_IMPORT -> parseImport(List.of(), false);
            case KW_PUBLIC -> {
                if (tokens.peek(1).type() == TokenType.KW_IMPORT) {
                    tokens.advance(); // consume 'public'
                    yield parseImport(List.of(), true);
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }
                yield parseExpressionStatement();
            }
            case OPEN_BRACE -> parseBlock();
            case KW_UNSAFE -> {
                if (tokens.peek(1).type() == TokenType.OPEN_BRACE) {
                    Token kw = tokens.advance();
                    yield new SafetyBlockStatement(kw, true, (BlockStatement) parseBlock());
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }
                yield parseExpressionStatement();
            }
            case KW_SAFE -> {
                Token kw = tokens.advance();
                yield new SafetyBlockStatement(kw, false, (BlockStatement) parseBlock());
            }
            case KW_IF -> parseIf(false, null);
            case KW_CONST -> {
                if (tokens.peek(1).type() == TokenType.KW_IF) {
                    Token constTok = tokens.advance(); // consume 'const'
                    yield parseIf(true, constTok);
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }
                yield parseExpressionStatement();
            }
            case KW_WHILE -> parseWhile();
            case KW_DO -> parseDoWhile();
            case KW_FOR -> parseFor();
            case KW_SWITCH -> parseSwitch();
            case KW_BREAK -> parseBreak();
            case KW_CONTINUE -> parseContinue();
            case KW_YIELD -> parseYield();
            case KW_RETURN -> parseReturn();
            case KW_THROW -> parseThrow();
            case KW_TRY -> parseTry();
            case KW_DEFER -> parseDefer();
            case KW_ASYNC -> {
                if (tokens.peek(1).type() == TokenType.OPEN_BRACE) {
                    yield parseExpressionStatement();
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }
                yield parseExpressionStatement();
            }
            case KW_SYNCHRONIZED -> {
                if (tokens.peek(1).type() == TokenType.OPEN_PAREN) {
                    yield parseSynchronized();
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }
                yield parseExpressionStatement();
            }
            case AT -> {
                List<AnnotationUse> annotations = parser.getModifierParser().parseAnnotations();
                if (tokens.check(TokenType.KW_IMPORT)) {
                    yield parseImport(annotations, false);
                }
                if (tokens.check(TokenType.KW_PUBLIC) && tokens.peek(1).type() == TokenType.KW_IMPORT) {
                    tokens.advance(); // consume 'public'
                    yield parseImport(annotations, true);
                }
                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(annotations);
                }
                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(annotations);
                }
                throw new SyntaxException(tokens.peek().pos(), "Expected declaration after annotation.");
            }
            default -> {
                Token nextToken = tokens.peek(1);

                if (token.type() == TokenType.IDENTIFIER && nextToken.type() == TokenType.COLON) {
                    Token label = tokens.advance();
                    tokens.advance(); // consume ':'
                    Statement statement = parseStatement();
                    yield new LabeledStatement(label, statement);
                }

                if (isTypeDeclarationStart()) {
                    yield parseTypeDeclaration(List.of());
                }

                if (isDeclarationStart()) {
                    yield parseVariableOrFunctionDeclaration(List.of());
                }

                yield parseExpressionStatement();
            }
        };
        if (pendingFilePlatforms != null && !pendingFilePlatforms.isEmpty()) {
            PlatformFilter.attachFilePlatform(result, pendingFilePlatforms);
            pendingFilePlatforms = null;
        }
        if (isDocumentableDeclaration(result)) {
            int headerEndIdx = findDeclarationHeaderEndIdx(declStartIdx, tokens.getIndex(), result);
            parser.attachLeadingDocsInRange(declStartIdx, headerEndIdx, result);
        }
        return result;
    }

    private PlatformFilter.FilePlatformDirective parseFilePlatformDirective() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token atTok = tokens.advance(); // '@'
        tokens.advance(); // 'file'
        tokens.advance(); // ':'
        Token nameTok = tokens.consume(TokenType.IDENTIFIER, "Expected file annotation name after '@file:'.");
        if (!"Platform".equals(nameTok.lexeme())) {
            throw new SyntaxException(nameTok.pos(), "Unsupported file-level annotation '@file:" + nameTok.lexeme() + "'; expected '@file:Platform(...)'.");
        }
        List<PlatformFilter.FilePlatformArg> args = new ArrayList<>();
        if (tokens.match(TokenType.OPEN_PAREN)) {
            if (!tokens.check(TokenType.CLOSE_PAREN)) {
                do {
                    Token argName = null;
                    if (tokens.check(TokenType.IDENTIFIER) && tokens.peek(1).type() == TokenType.ASSIGN) {
                        argName = tokens.advance();
                        tokens.advance(); // '='
                    }
                    Expression val = parser.parseExpression();
                    args.add(new PlatformFilter.FilePlatformArg(argName, val));
                } while (tokens.match(TokenType.COMMA));
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after '@file:Platform' arguments.");
        }
        return new PlatformFilter.FilePlatformDirective(atTok.pos(), args);
    }

    private static boolean isDocumentableDeclaration(Statement stmt) {
        return stmt instanceof ClassDeclarationStatement
                || stmt instanceof StructDeclarationStatement
                || stmt instanceof UnionDeclarationStatement
                || stmt instanceof InterfaceDeclarationStatement
                || stmt instanceof EnumDeclarationStatement
                || stmt instanceof DummyDeclarationStatement
                || stmt instanceof AnnotationDeclarationStatement
                || stmt instanceof FunctionDeclarationStatement
                || stmt instanceof ConstructorDeclarationStatement
                || stmt instanceof PropertyDeclarationStatement
                || stmt instanceof VariableDeclarationStatement;
    }

    private int findDeclarationHeaderEndIdx(int startIdx, int parsedEndExclusive, Statement stmt) {
        TokenStream tokens = parser.getTokens();
        Token anchor = switch (stmt) {
            case ClassDeclarationStatement c -> c.name();
            case StructDeclarationStatement s -> s.name();
            case UnionDeclarationStatement u -> u.name();
            case InterfaceDeclarationStatement i -> i.name();
            case EnumDeclarationStatement e -> e.name();
            case DummyDeclarationStatement d -> d.name();
            case AnnotationDeclarationStatement a -> a.name();
            case FunctionDeclarationStatement f -> f.name();
            case ConstructorDeclarationStatement c -> c.name();
            case PropertyDeclarationStatement p -> p.name();
            case VariableDeclarationStatement v -> v.declarators().isEmpty() ? null : v.declarators().getFirst().name();
            default -> null;
        };
        int limit = Math.max(startIdx, parsedEndExclusive - 1);
        if (anchor != null) {
            for (int i = startIdx; i <= limit && i < tokens.size(); i++) {
                if (tokens.tokenAt(i) == anchor) {
                    return i;
                }
            }
        }
        return startIdx;
    }

    private Statement parseVariableOrFunctionDeclaration(List<AnnotationUse> annotations) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Set<TokenType> modifiers = parser.parseModifiers();
        List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                ? parser.parseTypeParameterList()
                : List.of();
        MarType declaredType = parser.parseType();
        Token name = tokens.consume(TokenType.IDENTIFIER, "Expected identifier after type.");

        boolean isFnDecl = !typeParameters.isEmpty() || tokens.check(TokenType.OPEN_PAREN);
        Set<TokenType> effMods = modifiers.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(modifiers);
        declaredType = reconcileTypeQualifiers(effMods, declaredType, isFnDecl);

        if (!typeParameters.isEmpty()) {
            tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after generic function name '" + name.lexeme() + "'.");
            return parseFunctionDeclarationRest(annotations, effMods, typeParameters, declaredType, name);
        }
        if (tokens.match(TokenType.OPEN_PAREN)) {
            return parseFunctionDeclarationRest(annotations, effMods, List.of(), declaredType, name);
        }
        return parseVariableDeclarationRest(annotations, effMods, declaredType, name, false);
    }

    private Statement parseImport(List<AnnotationUse> annotations, boolean isPublic) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'import'

        ImportDeclarationStatement.Kind kind = isPublic
                ? ImportDeclarationStatement.Kind.PUBLIC
                : ImportDeclarationStatement.Kind.NORMAL;

        // Contextual 'child' / 'parent' keywords immediately after 'import' when followed by a module path identifier.
        // Leaves 'import child;' / 'import parent.foo;' unambiguous as normal imports of modules named 'child'/'parent'.
        if (tokens.check(TokenType.IDENTIFIER) && tokens.peek(1).type() == TokenType.IDENTIFIER) {
            String ctxKw = tokens.peek().lexeme();
            if ("child".equals(ctxKw)) {
                if (isPublic) {
                    throw new SyntaxException(tokens.peek().pos(), "'public' cannot be combined with 'import child'.");
                }
                tokens.advance();
                kind = ImportDeclarationStatement.Kind.CHILD;
            } else if ("parent".equals(ctxKw)) {
                if (isPublic) {
                    throw new SyntaxException(tokens.peek().pos(), "'public' cannot be combined with 'import parent'.");
                }
                tokens.advance();
                kind = ImportDeclarationStatement.Kind.PARENT;
            }
        }

        List<Token> segments = new ArrayList<>();
        segments.add(tokens.consume(TokenType.IDENTIFIER, "Expected module name after 'import'."));

        boolean wildcard = false;
        while (tokens.match(TokenType.DOT)) {
            if (tokens.match(TokenType.STAR)) {
                if (kind == ImportDeclarationStatement.Kind.PARENT) {
                    throw new SyntaxException(tokens.previous().pos(), "'import parent' cannot use wildcard '*'.");
                }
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
            if (kind == ImportDeclarationStatement.Kind.CHILD || kind == ImportDeclarationStatement.Kind.PARENT) {
                throw new SyntaxException(tokens.peek().pos(), "'import " + kind.name().toLowerCase() + "' cannot have an 'as' alias.");
            }
            alias = tokens.consume(TokenType.IDENTIFIER, "Expected alias identifier after 'as'.");
        }

        tokens.consume(TokenType.SEMICOLON, "Expected ';' after import declaration.");
        return new ImportDeclarationStatement(annotations, keyword, kind, segments, wildcard, alias);
    }

    private boolean isTypeDeclarationStart() {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        TokenType kw = tokens.peek(modOffset).type();
        return kw == TokenType.KW_STRUCT
                || kw == TokenType.KW_UNION
                || kw == TokenType.KW_CLASS
                || kw == TokenType.KW_INTERFACE
                || kw == TokenType.KW_ANNOTATION
                || kw == TokenType.KW_ENUM
                || (kw == TokenType.KW_DUMMY
                && tokens.peek(modOffset + 1).type() == TokenType.IDENTIFIER
                && (tokens.peek(modOffset + 2).type() == TokenType.OPEN_BRACE
                || tokens.peek(modOffset + 2).type() == TokenType.KW_EXTENDS));
    }

    private Statement parseTypeDeclaration(List<AnnotationUse> annotations) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Set<TokenType> modifiers = parser.parseModifiers();
        Token keyword = tokens.advance(); // 'struct', 'union', 'class', 'interface', or 'annotation'
        Token name = tokens.consume(TokenType.IDENTIFIER, "Expected type name after '" + keyword.lexeme() + "'.");

        return switch (keyword.type()) {
            case KW_STRUCT -> {
                List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                        ? parser.parseTypeParameterList() : List.of();
                List<MarType> implementedInterfaces = parseTypeListClause(TokenType.KW_IMPLEMENTS);
                List<Statement> members = parseTypeMembers(name.lexeme());
                yield new StructDeclarationStatement(annotations, modifiers, keyword, name, typeParameters, implementedInterfaces, members);
            }
            case KW_UNION -> {
                List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                        ? parser.parseTypeParameterList() : List.of();
                List<MarType> implementedInterfaces = parseTypeListClause(TokenType.KW_IMPLEMENTS);
                List<Statement> members = parseTypeMembers(name.lexeme());
                yield new UnionDeclarationStatement(annotations, modifiers, keyword, name, typeParameters, implementedInterfaces, members);
            }
            case KW_CLASS -> {
                List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                        ? parser.parseTypeParameterList() : List.of();
                MarType superClass = tokens.match(TokenType.KW_EXTENDS) ? parser.parseType() : null;
                List<MarType> implementedInterfaces = parseTypeListClause(TokenType.KW_IMPLEMENTS);
                List<MarType> permittedSubtypes = parseTypeListClause(TokenType.KW_PERMITS);
                List<Statement> members = parseTypeMembers(name.lexeme());
                yield new ClassDeclarationStatement(
                        annotations, modifiers, keyword, name, typeParameters, superClass, implementedInterfaces, permittedSubtypes, members
                );
            }
            case KW_INTERFACE -> {
                List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                        ? parser.parseTypeParameterList() : List.of();
                List<MarType> extendedInterfaces = parseTypeListClause(TokenType.KW_EXTENDS);
                List<MarType> permittedSubtypes = parseTypeListClause(TokenType.KW_PERMITS);
                List<Statement> members = parseTypeMembers(name.lexeme());
                yield new InterfaceDeclarationStatement(
                        annotations, modifiers, keyword, name, typeParameters, extendedInterfaces, permittedSubtypes, members
                );
            }
            case KW_ANNOTATION -> {
                List<VariableDeclarationStatement> fields = parseAnnotationFields(name.lexeme());
                yield new AnnotationDeclarationStatement(annotations, modifiers, keyword, name, fields);
            }
            case KW_ENUM -> parseEnumDeclarationRest(annotations, modifiers, keyword, name);
            case KW_DUMMY -> {
                MarType superDummy = tokens.match(TokenType.KW_EXTENDS) ? parser.parseType() : null;
                List<VariableDeclarationStatement> fields = parseDummyFields(name.lexeme());
                yield new DummyDeclarationStatement(annotations, modifiers, keyword, name, superDummy, fields);
            }
            default -> throw new SyntaxException(keyword.pos(), "Unexpected type declaration keyword '" + keyword.lexeme() + "'.");
        };
    }

    private List<MarType> parseTypeListClause(TokenType clauseKeyword) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<MarType> types = new ArrayList<>();
        if (tokens.match(clauseKeyword)) {
            do {
                types.add(parser.parseType());
            } while (tokens.match(TokenType.COMMA));
        }
        return types;
    }

    private List<VariableDeclarationStatement> parseDummyFields(String ownerName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start body of dummy '" + ownerName + "'.");
        List<VariableDeclarationStatement> fields = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            int fieldStartIdx = tokens.getIndex();
            List<AnnotationUse> fieldAnnos = parser.getModifierParser().parseAnnotations();
            Set<TokenType> mods = parser.parseModifiers();
            MarType fieldType = parser.parseType();
            if (tokens.check(TokenType.OPEN_PAREN)) {
                throw new SyntaxException(tokens.peek().pos(), "Dummy declarations cannot declare constructors.");
            }
            Token fieldName = tokens.consume(TokenType.IDENTIFIER, "Expected field name in dummy '" + ownerName + "'.");
            int fieldHeaderEndIdx = tokens.getIndex() - 1;
            if (tokens.check(TokenType.OPEN_PAREN)) {
                throw new SyntaxException(tokens.peek().pos(), "Dummy declarations cannot declare methods.");
            }
            VariableDeclarationStatement fieldStmt = (VariableDeclarationStatement) parseVariableDeclarationRest(fieldAnnos, mods, fieldType, fieldName, true);
            parser.attachLeadingDocsInRange(fieldStartIdx, fieldHeaderEndIdx, fieldStmt);
            fields.add(fieldStmt);
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after body of dummy '" + ownerName + "'.");
        return fields;
    }

    private List<VariableDeclarationStatement> parseAnnotationFields(String ownerName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start body of annotation '" + ownerName + "'.");
        List<VariableDeclarationStatement> fields = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            int fieldStartIdx = tokens.getIndex();
            List<AnnotationUse> fieldAnnos = parser.getModifierParser().parseAnnotations();
            Set<TokenType> mods = parser.parseModifiers();
            MarType fieldType = parser.parseType();
            if (tokens.check(TokenType.OPEN_PAREN)) {
                throw new SyntaxException(tokens.peek().pos(), "Annotation declarations cannot declare constructors.");
            }
            Token fieldName = tokens.consume(TokenType.IDENTIFIER, "Expected field name in annotation '" + ownerName + "'.");
            int fieldHeaderEndIdx = tokens.getIndex() - 1;
            if (tokens.check(TokenType.OPEN_PAREN)) {
                throw new SyntaxException(tokens.peek().pos(), "Annotation declarations cannot declare methods.");
            }
            VariableDeclarationStatement fieldStmt = (VariableDeclarationStatement) parseVariableDeclarationRest(fieldAnnos, mods, fieldType, fieldName, true);
            parser.attachLeadingDocsInRange(fieldStartIdx, fieldHeaderEndIdx, fieldStmt);
            fields.add(fieldStmt);
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after body of annotation '" + ownerName + "'.");
        return fields;
    }

    private List<Statement> parseTypeMembers(String ownerName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start body of '" + ownerName + "'.");
        List<Statement> members = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            members.add(parseSingleTypeMember(ownerName));
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after body of '" + ownerName + "'.");
        return members;
    }

    private Statement parseSingleTypeMember(String ownerName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        int memberStartIdx = tokens.getIndex();
        List<AnnotationUse> memberAnnos = parser.getModifierParser().parseAnnotations();
        Statement member;
        if (isTypeDeclarationStart()) {
            member = parseTypeDeclaration(memberAnnos);
        } else if (isConstructorDeclarationStart(ownerName)) {
            Set<TokenType> mods = parser.parseModifiers();
            Token ctorName = tokens.advance(); // consume ownerName
            tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after constructor name.");
            List<Parameter> params = parseParameterList();
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after constructor parameters.");
            List<MarType> thrownTypes = parseThrowsClause();
            BlockStatement body = (BlockStatement) parseBlock();
            member = new ConstructorDeclarationStatement(memberAnnos, mods, ctorName, params, thrownTypes, body);
        } else {
            Set<TokenType> mods = parser.parseModifiers();
            List<TypeParameter> typeParameters = tokens.check(TokenType.LT)
                    ? parser.parseTypeParameterList()
                    : List.of();
            MarType memberType = parser.parseType();
            Token memberName = tokens.consume(TokenType.IDENTIFIER, "Expected member name.");
            boolean isMethodDecl = !typeParameters.isEmpty() || tokens.check(TokenType.OPEN_PAREN);
            Set<TokenType> effMods = mods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(mods);
            memberType = reconcileTypeQualifiers(effMods, memberType, isMethodDecl);
            if (!typeParameters.isEmpty()) {
                tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after generic method name '" + memberName.lexeme() + "'.");
                member = parseFunctionDeclarationRest(memberAnnos, effMods, typeParameters, memberType, memberName);
            } else if (tokens.match(TokenType.OPEN_PAREN)) {
                member = parseFunctionDeclarationRest(memberAnnos, effMods, List.of(), memberType, memberName);
            } else if (tokens.check(TokenType.OPEN_BRACE) || tokens.check(TokenType.THICK_ARROW)) {
                member = parsePropertyDeclarationRest(memberAnnos, effMods, memberType, memberName);
            } else {
                member = parseVariableDeclarationRest(memberAnnos, effMods, memberType, memberName, false);
            }
        }
        int headerEndIdx = findDeclarationHeaderEndIdx(memberStartIdx, tokens.getIndex(), member);
        parser.attachLeadingDocsInRange(memberStartIdx, headerEndIdx, member);
        return member;
    }

    private Statement parsePropertyDeclarationRest(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            MarType propertyType,
            Token name
    ) throws SyntaxException {
        TokenStream tokens = parser.getTokens();

        // Expression-bodied read-only property: Type prop => expr;
        if (tokens.match(TokenType.THICK_ARROW)) {
            Token arrowTok = tokens.previous();
            Expression exprBody = parser.parseExpression();
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after expression-bodied property '" + name.lexeme() + "'.");
            PropertyAccessor getter = new PropertyAccessor(
                    List.of(), Set.of(), arrowTok, true, null, exprBody
            );
            return new PropertyDeclarationStatement(annotations, modifiers, propertyType, name, List.of(getter), null);
        }

        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start property '" + name.lexeme() + "' accessors.");
        List<PropertyAccessor> accessors = new ArrayList<>();

        while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
            List<AnnotationUse> accAnnos = parser.getModifierParser().parseAnnotations();
            Set<TokenType> accMods = parser.parseModifiers();
            Token accKeyword = tokens.consume(
                    TokenType.IDENTIFIER,
                    "Expected 'get' or 'set' accessor in property '" + name.lexeme() + "'."
            );
            String lexeme = accKeyword.lexeme();
            boolean isGetter;
            if ("get".equals(lexeme)) {
                isGetter = true;
            } else if ("set".equals(lexeme)) {
                isGetter = false;
            } else {
                throw new SyntaxException(
                        accKeyword.pos(),
                        "Expected 'get' or 'set' accessor in property '" + name.lexeme() + "', got '" + lexeme + "'."
                );
            }

            BlockStatement blockBody = null;
            Expression exprBody = null;
            if (tokens.match(TokenType.SEMICOLON)) {
                // Auto or abstract accessor
            } else if (tokens.match(TokenType.THICK_ARROW)) {
                exprBody = parser.parseExpression();
                tokens.consume(TokenType.SEMICOLON, "Expected ';' after expression-bodied '" + lexeme + "' accessor.");
            } else if (tokens.check(TokenType.OPEN_BRACE)) {
                blockBody = (BlockStatement) parseBlock();
            } else {
                throw new SyntaxException(
                        tokens.peek().pos(),
                        "Expected ';', '=>', or '{' after '" + lexeme + "' accessor in property '" + name.lexeme() + "'."
                );
            }

            accessors.add(new PropertyAccessor(accAnnos, accMods, accKeyword, isGetter, blockBody, exprBody));
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after accessors of property '" + name.lexeme() + "'.");

        Expression initializer = null;
        if (tokens.match(TokenType.ASSIGN)) {
            initializer = parser.parseExpression();
            if (requiresSemicolon(initializer)) {
                tokens.consume(TokenType.SEMICOLON, "Expected ';' after property initializer.");
            } else {
                tokens.match(TokenType.SEMICOLON);
            }
        }

        return new PropertyDeclarationStatement(annotations, modifiers, propertyType, name, accessors, initializer);
    }

    private Statement parseEnumDeclarationRest(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            Token keyword,
            Token name
    ) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        MarType backingType = tokens.match(TokenType.COLON) ? parser.parseType() : null;
        List<MarType> implementedInterfaces = parseTypeListClause(TokenType.KW_IMPLEMENTS);

        tokens.consume(TokenType.OPEN_BRACE, "Expected '{' to start body of enum '" + name.lexeme() + "'.");
        List<EnumVariant> variants = new ArrayList<>();

        if (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.check(TokenType.SEMICOLON)) {
            do {
                if (tokens.check(TokenType.CLOSE_BRACE) || tokens.check(TokenType.SEMICOLON)) {
                    break; // allow trailing comma before '}' or ';'
                }
                variants.add(parseEnumVariant(name.lexeme()));
            } while (tokens.match(TokenType.COMMA));
        }

        List<Statement> members = new ArrayList<>();
        if (tokens.match(TokenType.SEMICOLON)) {
            while (!tokens.check(TokenType.CLOSE_BRACE) && !tokens.isAtEnd()) {
                members.add(parseSingleTypeMember(name.lexeme()));
            }
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after body of enum '" + name.lexeme() + "'.");
        return new EnumDeclarationStatement(
                annotations, modifiers, keyword, name, backingType, implementedInterfaces, variants, members
        );
    }

    private EnumVariant parseEnumVariant(String enumName) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        int varStartIdx = tokens.getIndex();
        List<AnnotationUse> varAnnos = parser.getModifierParser().parseAnnotations();
        Token varName = tokens.consume(TokenType.IDENTIFIER, "Expected enum variant name in '" + enumName + "'.");
        int varHeaderEndIdx = tokens.getIndex() - 1;

        List<Expression> arguments = new ArrayList<>();
        boolean hasArguments = false;
        if (tokens.match(TokenType.OPEN_PAREN)) {
            hasArguments = true;
            if (!tokens.check(TokenType.CLOSE_PAREN)) {
                do {
                    arguments.add(parser.parseExpression());
                } while (tokens.match(TokenType.COMMA));
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after enum variant arguments.");
        }

        Expression explicitValue = null;
        if (tokens.match(TokenType.ASSIGN)) {
            explicitValue = parser.parseExpression();
        }

        List<Statement> bodyMembers = List.of();
        if (tokens.check(TokenType.OPEN_BRACE)) {
            bodyMembers = parseTypeMembers(varName.lexeme());
        }

        EnumVariant variant = new EnumVariant(varAnnos, varName, explicitValue, arguments, hasArguments, bodyMembers);
        parser.attachLeadingDocsInRange(varStartIdx, varHeaderEndIdx, variant);
        return variant;
    }


    private boolean isConstructorDeclarationStart(String ownerName) {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        Token tok = tokens.peek(modOffset);
        return tok.type() == TokenType.IDENTIFIER
                && tok.lexeme().equals(ownerName)
                && isFunctionDeclarationHeader(modOffset + 1);
    }

    private static MarType reconcileTypeQualifiers(Set<TokenType> modifiers, MarType parsedType, boolean isFunctionReturn) {
        boolean trailingConst = false;
        boolean trailingWeak = false;
        MarType core = parsedType;
        if (core instanceof QualifiedType qt) {
            trailingConst = qt.isConst();
            trailingWeak = qt.isWeak();
            core = qt.baseType();
        }

        boolean leadingConst = modifiers.contains(TokenType.KW_CONST);
        boolean leadingWeak = modifiers.contains(TokenType.KW_WEAK);

        if (leadingConst && pushesConstIntoInner(core)) {
            modifiers.remove(TokenType.KW_CONST);
            core = applyInnerQualifier(core, true, false);
        }
        if (leadingWeak && pushesWeakIntoInner(core)) {
            modifiers.remove(TokenType.KW_WEAK);
            core = applyInnerQualifier(core, false, true);
        }

        if (!isFunctionReturn) {
            if (trailingConst) modifiers.add(TokenType.KW_CONST);
            if (trailingWeak) modifiers.add(TokenType.KW_WEAK);
        } else if (trailingConst || trailingWeak) {
            core = new QualifiedType(core, trailingConst, trailingWeak, core.pos());
        }
        return core;
    }

    private static boolean pushesConstIntoInner(MarType type) {
        return type instanceof PointerType
                || (type instanceof ArrayType arr && !arr.isFixedSize())
                || type instanceof ManagedReferenceType;
    }

    private static boolean pushesWeakIntoInner(MarType type) {
        return type instanceof ArrayType;
    }

    private static MarType applyInnerQualifier(MarType type, boolean addConst, boolean addWeak) {
        return switch (type) {
            case PointerType p -> new PointerType(applyInnerQualifier(p.baseType(), addConst, addWeak));
            case ArrayType a -> a.isFixedSize()
                    ? new ArrayType(applyInnerQualifier(a.baseType(), addConst, addWeak), a.sizeToken(), a.closeBracketToken())
                    : new ArrayType(applyInnerQualifier(a.baseType(), addConst, addWeak));
            case ManagedReferenceType m -> new ManagedReferenceType(applyInnerQualifier(m.baseType(), addConst, addWeak));
            case QualifiedType q -> new QualifiedType(q.baseType(), q.isConst() || addConst, q.isWeak() || addWeak, q.pos());
            default -> new QualifiedType(type, addConst, addWeak, type.pos());
        };
    }

    private boolean isDeclarationStart() {
        TokenStream tokens = parser.getTokens();
        int modOffset = parser.getModifierParser().skipModifiers();
        int tpLen = 0;
        if (tokens.peek(modOffset).type() == TokenType.LT) {
            tpLen = parser.getTypeParser().skipTypeParameterList(modOffset);
            if (tpLen == 0) {
                return false;
            }
        }
        int typeOffset = parser.getTypeParser().skipType(modOffset + tpLen);
        if (typeOffset == 0) {
            return false;
        }

        int nameOffset = modOffset + tpLen + typeOffset;
        if (tokens.peek(nameOffset).type() != TokenType.IDENTIFIER) {
            return false;
        }

        TokenType afterName = tokens.peek(nameOffset + 1).type();
        if (tpLen == 0 && (afterName == TokenType.ASSIGN || afterName == TokenType.COMMA || afterName == TokenType.SEMICOLON)) {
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
                    int annoLen = parser.getModifierParser().skipAnnotations(offset);
                    if (annoLen < 0) {
                        return false;
                    }
                    offset += annoLen;
                    int destructLen = skipDestructureParam(offset);
                    if (destructLen > 0) {
                        offset += destructLen;
                    } else {
                        while (tokens.peek(offset).type().isModifierKeyword()) {
                            offset++;
                        }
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
            return false;
        }
        TokenType afterParen = tokens.peek(offset + 1).type();
        return afterParen == TokenType.OPEN_BRACE || afterParen == TokenType.SEMICOLON || afterParen == TokenType.KW_THROWS;
    }

    private List<Parameter> parseParameterList() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Parameter> parameters = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_PAREN)) {
            if (tokens.check(TokenType.KW_VOID) && tokens.peek(1).type() == TokenType.CLOSE_PAREN) {
                tokens.advance(); // consume 'void'
            } else {
                do {
                    List<AnnotationUse> paramAnnos = parser.getModifierParser().parseAnnotations();
                    if (skipDestructureParam(0) > 0) {
                        parameters.add(parseDestructureParameter(paramAnnos, parameters.size()));
                    } else {
                        Set<TokenType> rawParamMods = parser.parseModifiers();
                        Set<TokenType> paramMods = rawParamMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawParamMods);
                        MarType paramType = reconcileTypeQualifiers(paramMods, parser.parseType(), false);
                        boolean variadic = tokens.match(TokenType.ELLIPSIS);
                        Token paramName = tokens.consume(TokenType.IDENTIFIER, "Expected parameter name.");
                        parameters.add(new Parameter(paramAnnos, paramMods, paramType, paramName, variadic));

                        if (variadic) {
                            if (tokens.check(TokenType.COMMA)) {
                                throw new SyntaxException(tokens.peek().pos(), "Variadic parameter must be the last parameter.");
                            }
                            break;
                        }
                    }
                } while (tokens.match(TokenType.COMMA));
            }
        }
        return parameters;
    }

    private int skipDestructureParam(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset;
        Token first = tokens.peek(offset);
        if (first.type() == TokenType.OPEN_BRACE) {
            // { ... }
        } else if (first.type() == TokenType.KW_DUMMY && tokens.peek(offset + 1).type() == TokenType.OPEN_BRACE) {
            offset += 1;
        } else {
            int typeLen = parser.getTypeParser().skipType(offset);
            if (typeLen == 0 || tokens.peek(offset + typeLen).type() != TokenType.OPEN_BRACE) {
                return 0;
            }
            offset += typeLen;
        }
        // Now at '{'
        offset++;
        if (tokens.peek(offset).type() == TokenType.CLOSE_BRACE) {
            return (offset + 1) - baseOffset;
        }
        while (true) {
            if (tokens.peek(offset).type() == TokenType.CLOSE_BRACE) {
                break;
            }
            int fTypeLen = parser.getTypeParser().skipType(offset);
            if (fTypeLen > 0 && tokens.peek(offset + fTypeLen).type() == TokenType.IDENTIFIER) {
                offset += fTypeLen + 1;
            } else if (tokens.peek(offset).type() == TokenType.IDENTIFIER) {
                offset++;
            } else {
                return 0;
            }
            if (tokens.peek(offset).type() == TokenType.COMMA) {
                offset++;
            } else {
                break;
            }
        }
        if (tokens.peek(offset).type() != TokenType.CLOSE_BRACE) {
            return 0;
        }
        return (offset + 1) - baseOffset;
    }

    private Parameter parseDestructureParameter(List<AnnotationUse> annotations, int paramIndex) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token startTok = tokens.peek();
        Parameter.DestructureKind kind;
        MarType ownerType = null;

        if (tokens.check(TokenType.OPEN_BRACE)) {
            kind = Parameter.DestructureKind.STRUCTURAL;
        } else if (tokens.check(TokenType.KW_DUMMY) && tokens.peek(1).type() == TokenType.OPEN_BRACE) {
            tokens.advance(); // consume 'dummy'
            kind = Parameter.DestructureKind.DYNAMIC_DUMMY;
        } else {
            ownerType = parser.parseType();
            kind = Parameter.DestructureKind.STATIC_TYPE;
        }

        Token openBrace = tokens.consume(TokenType.OPEN_BRACE, "Expected '{' in destructuring parameter.");
        List<Parameter.DestructureField> fields = new ArrayList<>();
        if (!tokens.check(TokenType.CLOSE_BRACE)) {
            do {
                if (tokens.check(TokenType.CLOSE_BRACE)) {
                    break;
                }
                MarType fieldType = null;
                int fTypeLen = parser.getTypeParser().skipType(0);
                if (fTypeLen > 0 && tokens.peek(fTypeLen).type() == TokenType.IDENTIFIER) {
                    fieldType = parser.parseType();
                }
                Token fieldName = tokens.consume(TokenType.IDENTIFIER, "Expected field name in destructuring parameter.");
                fields.add(new Parameter.DestructureField(fieldType, fieldName));
            } while (tokens.match(TokenType.COMMA));
        }
        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after destructuring parameter fields.");

        Token synthName = new Token(TokenType.IDENTIFIER, "$destruct$" + paramIndex, startTok.pos());
        Parameter.DestructureInfo info = new Parameter.DestructureInfo(kind, ownerType, fields, openBrace.pos());
        MarType placeholderType = ownerType != null
                ? ownerType
                : new com.mar.compiler.ast.concrete.type.SimpleType(
                new Token(TokenType.KW_DUMMY, "dummy", startTok.pos()), true
        );
        return new Parameter(annotations, Set.of(), placeholderType, synthName, false, info);
    }

    private Statement parseVariableDeclarationRest(
            List<AnnotationUse> annotations,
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
                || requiresSemicolon(last.initializer());

        if (requiresSemicolon) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after variable declaration.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }

        return new VariableDeclarationStatement(annotations, modifiers, type, declarators);
    }

    private Statement parseFunctionDeclarationRest(
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            List<TypeParameter> typeParameters,
            MarType returnType,
            Token name
    ) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        List<Parameter> parameters = parseParameterList();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after function parameters.");
        List<MarType> thrownTypes = parseThrowsClause();

        BlockStatement body = null;
        if (tokens.check(TokenType.OPEN_BRACE)) {
            body = (BlockStatement) parseBlock();
        } else {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after function declaration.");
        }

        return new FunctionDeclarationStatement(annotations, modifiers, typeParameters, returnType, name, parameters, thrownTypes, body);
    }


    private List<MarType> parseThrowsClause() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        if (!tokens.match(TokenType.KW_THROWS)) {
            return List.of();
        }
        List<MarType> thrown = new ArrayList<>();
        do {
            thrown.add(parser.parseType());
        } while (tokens.match(TokenType.COMMA));
        return thrown;
    }

    private Statement parseSynchronized() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'synchronized'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'synchronized'.");
        Expression lockExpr = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after synchronized lock expression.");
        BlockStatement body = (BlockStatement) parseBlock();
        return new SynchronizedStatement(keyword, lockExpr, body);
    }

    private Statement parseDefer() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance();
        Statement body = parseStatement();
        return new DeferStatement(keyword, body);
    }

    private Statement parseThrow() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'throw'
        Expression expr = parser.parseExpression();
        if (requiresSemicolon(expr)) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after throw statement.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }
        return new ThrowStatement(keyword, expr);
    }

    private Statement parseTry() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'try'

        List<VariableDeclarationStatement> resources = new ArrayList<>();
        if (tokens.match(TokenType.OPEN_PAREN)) {
            if (tokens.check(TokenType.CLOSE_PAREN)) {
                throw new SyntaxException(tokens.peek().pos(), "Expected at least one resource declaration inside 'try (...)'.");
            }
            while (!tokens.check(TokenType.CLOSE_PAREN) && !tokens.isAtEnd()) {
                List<AnnotationUse> resAnnos = parser.getModifierParser().parseAnnotations();
                Set<TokenType> rawResMods = parser.parseModifiers();
                Set<TokenType> resMods = rawResMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawResMods);
                MarType resType = reconcileTypeQualifiers(resMods, parser.parseType(), false);
                Token resName = tokens.consume(TokenType.IDENTIFIER, "Expected resource variable name in 'try (...)'.");
                tokens.consume(TokenType.ASSIGN, "Expected '=' to initialize resource '" + resName.lexeme() + "' in 'try (...)'.");
                Expression resInit = parser.parseExpression();
                resources.add(new VariableDeclarationStatement(
                        resAnnos,
                        resMods,
                        resType,
                        List.of(new VariableDeclarator(resName, resInit))
                ));
                if (!tokens.match(TokenType.SEMICOLON)) {
                    break;
                }
            }
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after try-with-resources declarations.");
        }

        BlockStatement tryBlock = (BlockStatement) parseBlock();

        List<TryStatement.CatchClause> catchClauses = new ArrayList<>();
        while (tokens.match(TokenType.KW_CATCH)) {
            Position catchPos = tokens.previous().pos();
            tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'catch'.");
            List<MarType> exceptionTypes = new ArrayList<>();
            do {
                exceptionTypes.add(parser.parseType());
            } while (tokens.match(TokenType.BAR));
            Token varName = tokens.consume(TokenType.IDENTIFIER, "Expected exception variable name in 'catch'.");
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after catch parameter.");
            BlockStatement catchBody = (BlockStatement) parseBlock();
            catchClauses.add(new TryStatement.CatchClause(catchPos, exceptionTypes, varName, catchBody));
        }

        BlockStatement finallyBlock = null;
        if (tokens.match(TokenType.KW_FINALLY)) {
            finallyBlock = (BlockStatement) parseBlock();
        }

        if (resources.isEmpty() && catchClauses.isEmpty() && finallyBlock == null) {
            throw new SyntaxException(keyword.pos(), "'try' statement requires at least one resource, 'catch' clause, or 'finally' block.");
        }

        return new TryStatement(keyword, resources, tryBlock, catchClauses, finallyBlock);
    }

    private Statement parseReturn() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'return'
        Expression value = null;
        if (!tokens.check(TokenType.SEMICOLON)) {
            value = parser.parseExpression();
        }
        if (requiresSemicolon(value)) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after return statement.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }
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
        if (requiresSemicolon(value)) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after yield expression.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }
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
            SwitchCase.TypePattern typePattern = null;
            Expression guard = null;

            if (tokens.match(TokenType.KW_CASE)) {
                ExpressionParser.enterSwitchCaseHeader();
                try {
                    typePattern = tryParseSwitchTypePattern(tokens);
                    if (typePattern == null) {
                        do {
                            expressions.add(parser.parseExpression());
                        } while (tokens.match(TokenType.COMMA));
                    }
                    if (isSwitchWhenKeyword(tokens.peek())) {
                        tokens.advance(); // consume contextual 'when'
                        guard = parser.parseExpression();
                    }
                } finally {
                    ExpressionParser.exitSwitchCaseHeader();
                }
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

            cases.add(new SwitchCase(caseKeyword, expressions, typePattern, guard, isDefault, isArrow, statements));
        }

        tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after switch body.");
        return new SwitchStatement(keyword, condition, cases);
    }


    private static boolean isSwitchWhenKeyword(Token tok) {
        return tok != null && tok.type() == TokenType.IDENTIFIER && "when".equals(tok.lexeme());
    }

    private static boolean isSwitchHeaderTerminator(Token tok) {
        return tok != null && (tok.type() == TokenType.ARROW
                || tok.type() == TokenType.COLON
                || isSwitchWhenKeyword(tok));
    }

    /**
     * Parses a switch type pattern ({@code Type name} or bindingless non-expression types such as
     * {@code int}, {@code string}, {@code Box<int>}, {@code Foo[]}, {@code Foo*}).
     * Plain identifier / dot-qualified names without a binding (e.g. {@code case Circle ->} or
     * {@code case Color.RED ->}) are left to expression parsing and disambiguated semantically.
     */
    private SwitchCase.TypePattern tryParseSwitchTypePattern(TokenStream tokens) throws SyntaxException {
        int typeLen = parser.getTypeParser().skipType(0);
        if (typeLen <= 0) {
            return null;
        }
        Token afterType = tokens.peek(typeLen);
        // Form 1: <Type> <bindingName> ('->' | ':' | 'when')
        if (afterType.type() == TokenType.IDENTIFIER
                && !isSwitchWhenKeyword(afterType)
                && isSwitchHeaderTerminator(tokens.peek(typeLen + 1))) {
            MarType targetType = parser.parseType();
            Token binding = tokens.consume(TokenType.IDENTIFIER, "Expected pattern variable name.");
            return new SwitchCase.TypePattern(targetType, binding);
        }
        // Form 2: Bindingless unambiguous type syntax (primitive/keyword type, or parameterized/array/pointer/optional type)
        if (isSwitchHeaderTerminator(afterType)) {
            boolean unambiguousType = isExplicitNonIdentifierTypeHead(tokens, typeLen);
            if (unambiguousType) {
                MarType targetType = parser.parseType();
                return new SwitchCase.TypePattern(targetType, null);
            }
        }
        return null;
    }

    private static boolean isExplicitNonIdentifierTypeHead(TokenStream tokens, int typeLen) {
        TokenType first = tokens.peek(0).type();
        if (first != TokenType.IDENTIFIER) {
            return true; // primitive keyword, string, object, dummy, type, const, weak, etc.
        }
        // For identifier-led types, it is unambiguously a type (not a dot-chain expression)
        // if it contains '<', '[', '*', '?', '^', or '(' (generic, array, pointer, optional, managed ref, fn type).
        for (int i = 1; i < typeLen; i++) {
            TokenType tt = tokens.peek(i).type();
            if (tt != TokenType.IDENTIFIER && tt != TokenType.DOT) {
                return true;
            }
        }
        return false;
    }

    private Statement parseIf(boolean isConst, Token constKeyword) throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token ifKeyword = tokens.advance(); // consume 'if'
        Token anchor = isConst && constKeyword != null ? constKeyword : ifKeyword;
        tokens.consume(TokenType.OPEN_PAREN, isConst ? "Expected '(' after 'const if'." : "Expected '(' after 'if'.");
        Expression condition = parser.parseExpression();
        tokens.consume(TokenType.CLOSE_PAREN, isConst ? "Expected ')' after const if condition." : "Expected ')' after if condition.");

        Statement thenBranch = parseStatement();
        Statement elseBranch = null;

        if (tokens.match(TokenType.KW_ELSE)) {
            elseBranch = parseStatement();
        }

        return new IfStatement(anchor, condition, thenBranch, elseBranch, isConst);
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

    private int skipForEachVar(int baseOffset) {
        TokenStream tokens = parser.getTokens();
        int offset = baseOffset + parser.getModifierParser().skipModifiers(baseOffset);
        int typeLen = parser.getTypeParser().skipType(offset);
        if (typeLen == 0) {
            return -1;
        }
        offset += typeLen;
        if (tokens.peek(offset).type() != TokenType.IDENTIFIER) {
            return -1;
        }
        return offset + 1;
    }

    private boolean isForEachHeader() {
        TokenStream tokens = parser.getTokens();
        int afterFirst = skipForEachVar(0);
        if (afterFirst < 0) {
            return false;
        }
        TokenType next = tokens.peek(afterFirst).type();
        if (next == TokenType.COLON) {
            return true;
        }
        if (next == TokenType.COMMA) {
            int afterSecond = skipForEachVar(afterFirst + 1);
            return afterSecond > 0 && tokens.peek(afterSecond).type() == TokenType.COLON;
        }
        return false;
    }

    private Statement parseFor() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Token keyword = tokens.advance(); // consume 'for'
        tokens.consume(TokenType.OPEN_PAREN, "Expected '(' after 'for'.");

        if (isForEachHeader()) {
            Set<TokenType> firstRawMods = parser.parseModifiers();
            Set<TokenType> firstMods = firstRawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(firstRawMods);
            MarType firstType = reconcileTypeQualifiers(firstMods, parser.parseType(), false);
            Token firstName = tokens.consume(TokenType.IDENTIFIER, "Expected loop variable name.");

            Set<TokenType> indexMods = Set.of();
            MarType indexType = null;
            VariableDeclarator indexDecl = null;
            Set<TokenType> elemMods;
            MarType elemType;
            VariableDeclarator elemDecl;

            if (tokens.match(TokenType.COMMA)) {
                indexMods = firstMods.isEmpty() ? Set.of() : Set.copyOf(firstMods);
                indexType = firstType;
                indexDecl = new VariableDeclarator(firstName, null);

                Set<TokenType> secondRawMods = parser.parseModifiers();
                Set<TokenType> secondMods = secondRawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(secondRawMods);
                elemType = reconcileTypeQualifiers(secondMods, parser.parseType(), false);
                elemMods = secondMods.isEmpty() ? Set.of() : Set.copyOf(secondMods);
                Token secondName = tokens.consume(TokenType.IDENTIFIER, "Expected element variable name.");
                elemDecl = new VariableDeclarator(secondName, null);
            } else {
                elemMods = firstMods.isEmpty() ? Set.of() : Set.copyOf(firstMods);
                elemType = firstType;
                elemDecl = new VariableDeclarator(firstName, null);
            }

            Token colon = tokens.consume(TokenType.COLON, "Expected ':' in simplified 'for' loop.");
            Expression iterable = parser.parseExpression();
            tokens.consume(TokenType.CLOSE_PAREN, "Expected ')' after simplified 'for' header.");
            Statement body = parseStatement();
            return new ForEachStatement(
                    keyword, indexMods, indexType, indexDecl,
                    elemMods, elemType, elemDecl, colon, iterable, body
            );
        }

        Statement initializer = null;
        if (!tokens.match(TokenType.SEMICOLON)) {
            if (isDeclarationStart()) {
                Set<TokenType> rawMods = parser.parseModifiers();
                Set<TokenType> modifiers = rawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawMods);
                MarType type = reconcileTypeQualifiers(modifiers, parser.parseType(), false);
                Token name = tokens.consume(TokenType.IDENTIFIER, "Expected variable name.");
                initializer = parseVariableDeclarationRest(List.of(), modifiers, type, name, true);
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
        Token closeBrace = tokens.consume(TokenType.CLOSE_BRACE, "Expected '}' after block.");
        return new BlockStatement(openBrace.pos().to(closeBrace.pos()), statements);
    }

    private Statement parseExpressionStatement() throws SyntaxException {
        TokenStream tokens = parser.getTokens();
        Expression expr = parser.parseExpression();

        if (requiresSemicolon(expr)) {
            tokens.consume(TokenType.SEMICOLON, "Expected ';' after expression statement.");
        } else {
            tokens.match(TokenType.SEMICOLON);
        }

        return new ExpressionStatement(expr);
    }


    private static boolean requiresSemicolon(Expression expr) {
        if (expr == null) {
            return true;
        }
        if (expr instanceof DummyLiteralExpression || expr instanceof InitializerExpression) {
            return false;
        }
        if (expr instanceof NewBraceExpression nb) {
            return requiresSemicolon(nb.initializer());
        }
        if (expr instanceof AssignmentExpression assign) {
            return requiresSemicolon(assign.value());
        }
        return expr.requiresSemicolonInExprStmt();
    }
}