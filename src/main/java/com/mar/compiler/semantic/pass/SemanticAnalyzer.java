package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;

public final class SemanticAnalyzer implements ASTVisitor<SemanticType, AnalysisContext> {

    private static final Set<TokenType> ACCESS_MODIFIERS = EnumSet.of(
            TokenType.KW_PUBLIC,
            TokenType.KW_PRIVATE,
            TokenType.KW_PROTECTED,
            TokenType.KW_INTERNAL,
            TokenType.KW_FAMILY
    );

    private final SemanticModel model;
    private final TypeResolver typeResolver;

    public SemanticAnalyzer(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
    }

    public void analyze(List<Statement> topLevelDeclarations) {
        AnalysisContext moduleContext = AnalysisContext.forModule(model.moduleScope());

        // 1. Analisa variáveis globais para que 'var' globais estejam disponíveis nas funções e tipos.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof VariableDeclarationStatement varDecl) {
                varDecl.accept(this, moduleContext);
            }
        }

        // 2. Analisa structs e unions (inicializadores de campos, construtores e métodos).
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof StructDeclarationStatement || stmt instanceof UnionDeclarationStatement) {
                stmt.accept(this, moduleContext);
            }
        }

        // 3. Analisa os corpos das funções livres.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof FunctionDeclarationStatement fn) {
                fn.accept(this, moduleContext);
            }
        }
    }

    private SemanticType visitExpression(Expression expr, AnalysisContext context) {
        SemanticType type = expr.accept(this, context);
        if (type == null) {
            type = ErrorType.INSTANCE;
        }
        model.recordExpressionType(expr, type);
        return type;
    }

    private void visitStatement(Statement stmt, AnalysisContext context) {
        stmt.accept(this, context);
    }

    // ==================== Types ====================

    @Override
    public SemanticType visitSimpleType(SimpleType simpleType, AnalysisContext context) {
        return typeResolver.resolve(simpleType);
    }

    @Override
    public SemanticType visitParameterizedType(ParameterizedType parameterizedType, AnalysisContext context) {
        return typeResolver.resolve(parameterizedType);
    }

    @Override
    public SemanticType visitPointerType(PointerType pointerType, AnalysisContext context) {
        return typeResolver.resolve(pointerType);
    }

    @Override
    public SemanticType visitArrayType(ArrayType arrayType, AnalysisContext context) {
        return typeResolver.resolve(arrayType);
    }

    @Override
    public SemanticType visitFunctionType(FunctionType functionType, AnalysisContext context) {
        return typeResolver.resolve(functionType);
    }

    @Override
    public SemanticType visitManagedReferenceType(ManagedReferenceType managedReferenceType, AnalysisContext context) {
        return typeResolver.resolve(managedReferenceType);
    }

    // ==================== Composite Type Declarations ====================

    @Override
    public SemanticType visitStructDeclarationStatement(StructDeclarationStatement stmt, AnalysisContext context) {
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitUnionDeclarationStatement(UnionDeclarationStatement stmt, AnalysisContext context) {
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    private void analyzeCompositeDeclaration(Statement declNode, List<Statement> members, AnalysisContext context) {
        Optional<Symbol> maybeSym = model.getSymbol(declNode);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return;
        }

        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        int unionInstanceInits = 0;

        // Primeiro valida inicializadores de campos (estáticos e de instância).
        for (Statement member : members) {
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                for (VariableDeclarator declarator : fieldDecl.declarators()) {
                    Expression init = declarator.initializer();
                    if (init == null) {
                        continue;
                    }
                    Optional<FieldSymbol> fieldOpt = model.getFieldDeclaration(declarator);
                    if (fieldOpt.isEmpty()) {
                        continue;
                    }
                    FieldSymbol field = fieldOpt.get();
                    if (owner.isUnion() && !field.isStatic()) {
                        unionInstanceInits++;
                        if (unionInstanceInits > 1) {
                            model.diagnostics().error(
                                    "E2037",
                                    init.pos(),
                                    "At most one instance field in union '" + owner.name() + "' can have a default initializer."
                            );
                        }
                    }

                    SemanticType fieldType = field.type();
                    SemanticType initType = visitExpression(init, typeCtx.withExpectedType(fieldType));
                    BigInteger litVal = extractIntLiteralValue(init);
                    if (initType == NullType.INSTANCE && !fieldType.isVoid()) {
                        model.markZeroInitialized(init);
                    } else if (!TypeCompatibility.isAssignable(fieldType, initType, litVal, true)) {
                        model.diagnostics().error(
                                "E3048",
                                init.pos(),
                                "Cannot initialize field '" + field.name() + "' of type '" + fieldType.displayName()
                                        + "' with value of type '" + initType.displayName() + "'."
                        );
                    }
                }
            }
        }

        // Depois analisa construtores e métodos.
        for (Statement member : members) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                ctor.accept(this, typeCtx);
            } else if (member instanceof FunctionDeclarationStatement method) {
                method.accept(this, typeCtx);
            }
        }
    }

    @Override
    public SemanticType visitConstructorDeclarationStatement(ConstructorDeclarationStatement stmt, AnalysisContext context) {
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof FunctionSymbol ctorSym)) {
            return PrimitiveType.VOID;
        }
        CompositeSemanticType owner = model.getMemberOwner(ctorSym).orElse(context.currentType());
        if (owner == null) {
            return PrimitiveType.VOID;
        }

        Scope ctorScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
        declareParametersIntoScope(stmt.parameters(), ctorSym.signature().parameterTypes(), ctorScope);

        AnalysisContext ctorCtx = context.forMemberFunction(ctorScope, ctorSym, owner, true);
        for (Statement bodyStmt : stmt.body().statements()) {
            visitStatement(bodyStmt, ctorCtx);
        }
        return PrimitiveType.VOID;
    }

    // ==================== Declarations & Statements ====================

    @Override
    public SemanticType visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.body() == null) {
            return PrimitiveType.VOID;
        }

        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof FunctionSymbol fnSym)) {
            return PrimitiveType.VOID;
        }

        Scope functionScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
        declareParametersIntoScope(stmt.parameters(), fnSym.signature().parameterTypes(), functionScope);

        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(fnSym);
        AnalysisContext fnContext = ownerOpt.isPresent()
                ? context.forMemberFunction(functionScope, fnSym, ownerOpt.get(), !model.isStaticMethod(fnSym))
                : context.forFunction(functionScope, fnSym);

        for (Statement bodyStmt : stmt.body().statements()) {
            visitStatement(bodyStmt, fnContext);
        }
        return PrimitiveType.VOID;
    }

    private void declareParametersIntoScope(
            List<Parameter> rawParams,
            List<SemanticType> resolvedParamTypes,
            Scope targetScope
    ) {
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            SemanticType declaredType = resolvedParamTypes.get(i);
            SemanticType localType = param.variadic() ? new SliceSemanticType(declaredType) : declaredType;

            VariableSymbol paramSym = new VariableSymbol(
                    param.name().lexeme(),
                    localType,
                    Set.of(),
                    param.name().pos(),
                    false,
                    true,
                    param.variadic()
            );
            targetScope.declareVariable(paramSym);
            model.recordParameterDeclaration(param, paramSym);
        }
    }

    @Override
    public SemanticType visitVariableDeclarationStatement(VariableDeclarationStatement stmt, AnalysisContext context) {
        boolean isGlobal = context.scope().kind() == ScopeKind.MODULE;
        boolean isVar = DeclarationCollector.isVarType(stmt);
        Set<TokenType> modifiers = stmt.modifiers();
        boolean isConst = modifiers.contains(TokenType.KW_CONST);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);

        if (!isGlobal) {
            for (TokenType mod : modifiers) {
                if (ACCESS_MODIFIERS.contains(mod)) {
                    model.diagnostics().error("E3044", stmt.pos(), "Access modifiers are not allowed on local variables.");
                }
            }
            if (modifiers.contains(TokenType.KW_EXTERN)) {
                model.diagnostics().error("E3043", stmt.pos(), "Local variables cannot be declared 'extern'.");
            }
            if (modifiers.contains(TokenType.KW_INLINE)) {
                model.diagnostics().error("E2014", stmt.pos(), "Variables cannot be declared 'inline'.");
            }
            if (modifiers.contains(TokenType.KW_STATIC)) {
                model.diagnostics().error("E2004", stmt.pos(), "'static' is only allowed on type members.");
            }
        }

        if (isVar) {
            if (stmt.declarators().size() > 1) {
                model.diagnostics().error("E3040", stmt.pos(), "'var' declarations only support a single variable per statement.");
            }
            for (VariableDeclarator declarator : stmt.declarators()) {
                Token name = declarator.name();
                SemanticType inferred = ErrorType.INSTANCE;

                if (declarator.initializer() == null) {
                    model.diagnostics().error("E3040", name.pos(), "Variable '" + name.lexeme() + "' declared with 'var' requires an initializer.");
                } else {
                    Expression init = declarator.initializer();
                    inferred = visitExpression(init, context.withoutCalleeAndExpectedType());
                    if (inferred == NullType.INSTANCE) {
                        model.diagnostics().error("E3041", init.pos(), "Cannot infer type of 'var' from 'null'; declare an explicit type.");
                        inferred = ErrorType.INSTANCE;
                    } else if (inferred.isVoid()) {
                        model.diagnostics().error("E3042", init.pos(), "Cannot initialize variable '" + name.lexeme() + "' with 'void'.");
                        inferred = ErrorType.INSTANCE;
                    }
                }

                if (isWeak && !(inferred instanceof ManagedRefSemanticType) && !inferred.isError()) {
                    model.diagnostics().error("E3045", stmt.pos(), "Modifier 'weak' can only be applied to managed ARC references ('T^').");
                }

                VariableSymbol sym = new VariableSymbol(
                        name.lexeme(), inferred, modifiers, name.pos(), isGlobal, false, false
                );
                if (!context.scope().declareVariable(sym)) {
                    model.diagnostics().error("E3047", name.pos(), "Variable '" + name.lexeme() + "' is already declared in this scope.");
                } else {
                    model.recordVariableDeclaration(declarator, sym);
                }
            }
            return PrimitiveType.VOID;
        }

        SemanticType declaredType = model.getResolvedType(stmt.type())
                .orElseGet(() -> typeResolver.resolve(stmt.type()));

        if (!isGlobal) {
            if (declaredType.isVoid()) {
                model.diagnostics().error("E3046", stmt.type().pos(), "Variable cannot have type 'void'.");
                declaredType = ErrorType.INSTANCE;
            }
            if (isWeak && !(declaredType instanceof ManagedRefSemanticType) && !declaredType.isError()) {
                model.diagnostics().error("E3045", stmt.pos(), "Modifier 'weak' can only be applied to managed ARC references ('T^').");
            }
        }

        for (VariableDeclarator declarator : stmt.declarators()) {
            Token name = declarator.name();
            Expression init = declarator.initializer();

            if (!isGlobal) {
                if (isConst && init == null) {
                    model.diagnostics().error("E2017", name.pos(), "Constant variable '" + name.lexeme() + "' must be initialized.");
                }
                VariableSymbol sym = new VariableSymbol(
                        name.lexeme(), declaredType, modifiers, name.pos(), false, false, false
                );
                if (!context.scope().declareVariable(sym)) {
                    model.diagnostics().error("E3047", name.pos(), "Variable '" + name.lexeme() + "' is already declared in this scope.");
                } else {
                    model.recordVariableDeclaration(declarator, sym);
                }
            }

            if (init != null) {
                AnalysisContext initCtx = context.withExpectedType(declaredType);
                SemanticType initType = visitExpression(init, initCtx);
                BigInteger initLitVal = extractIntLiteralValue(init);

                if (initType == NullType.INSTANCE && !declaredType.isVoid()) {
                    model.markZeroInitialized(init);
                } else if (!TypeCompatibility.isAssignable(declaredType, initType, initLitVal, true)) {
                    model.diagnostics().error(
                            "E3048",
                            init.pos(),
                            "Cannot initialize '" + name.lexeme() + "' of type '" + declaredType.displayName()
                                    + "' with value of type '" + initType.displayName() + "'."
                    );
                }
            }
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitBlockStatement(BlockStatement blockStatement, AnalysisContext context) {
        Scope blockScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext innerCtx = context.withScope(blockScope);
        for (Statement stmt : blockStatement.statements()) {
            visitStatement(stmt, innerCtx);
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitExpressionStatement(ExpressionStatement expressionStatement, AnalysisContext context) {
        visitExpression(expressionStatement.expression(), context.withoutCalleeAndExpectedType());
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitIfStatement(IfStatement ifStatement, AnalysisContext context) {
        requireBooleanCondition(ifStatement.condition(), context, "if");
        visitStatement(ifStatement.thenBranch(), context);
        if (ifStatement.elseBranch() != null) {
            visitStatement(ifStatement.elseBranch(), context);
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitWhileStatement(WhileStatement whileStatement, AnalysisContext context) {
        requireBooleanCondition(whileStatement.condition(), context, "while");
        Scope loopScope = new Scope(ScopeKind.LOOP, context.scope());
        visitStatement(whileStatement.body(), context.enterLoop(loopScope));
        if (whileStatement.elseBody() != null) {
            visitStatement(whileStatement.elseBody(), context);
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitDoWhileStatement(DoWhileStatement doWhileStatement, AnalysisContext context) {
        Scope loopScope = new Scope(ScopeKind.LOOP, context.scope());
        visitStatement(doWhileStatement.body(), context.enterLoop(loopScope));
        requireBooleanCondition(doWhileStatement.condition(), context, "do-while");
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitForStatement(ForStatement forStatement, AnalysisContext context) {
        Scope loopScope = new Scope(ScopeKind.LOOP, context.scope());
        AnalysisContext loopCtx = context.enterLoop(loopScope);

        if (forStatement.initializer() != null) {
            visitStatement(forStatement.initializer(), loopCtx);
        }
        if (forStatement.condition() != null) {
            requireBooleanCondition(forStatement.condition(), loopCtx, "for");
        }
        for (Expression update : forStatement.updates()) {
            visitExpression(update, loopCtx);
        }
        visitStatement(forStatement.body(), loopCtx);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitBreakStatement(BreakStatement breakStatement, AnalysisContext context) {
        if (breakStatement.label() != null) {
            String labelName = breakStatement.label().lexeme();
            if (!context.hasLabel(labelName)) {
                model.diagnostics().error("E3096", breakStatement.label().pos(), "Unknown label '" + labelName + "' for 'break'.");
            }
        } else if (!context.isInsideLoop() && !context.isInsideSwitch()) {
            model.diagnostics().error("E3097", breakStatement.pos(), "'break' can only be used inside a loop or switch statement.");
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitContinueStatement(ContinueStatement continueStatement, AnalysisContext context) {
        if (continueStatement.label() != null) {
            String labelName = continueStatement.label().lexeme();
            if (!context.hasLabel(labelName)) {
                model.diagnostics().error("E3096", continueStatement.label().pos(), "Unknown label '" + labelName + "' for 'continue'.");
            } else if (!context.isLoopLabel(labelName)) {
                model.diagnostics().error("E3098", continueStatement.label().pos(), "Label '" + labelName + "' does not refer to a loop.");
            }
        } else if (!context.isInsideLoop()) {
            model.diagnostics().error("E3099", continueStatement.pos(), "'continue' can only be used inside a loop.");
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitYieldStatement(YieldStatement yieldStatement, AnalysisContext context) {
        if (context.yieldCollector() == null) {
            model.diagnostics().error("E3086", yieldStatement.pos(), "'yield' can only be used inside a block expression.");
            visitExpression(yieldStatement.expression(), context.withoutCalleeAndExpectedType());
            return PrimitiveType.VOID;
        }
        SemanticType valueType = visitExpression(yieldStatement.expression(), context.withoutCalleeAndExpectedType());
        BigInteger litVal = extractIntLiteralValue(yieldStatement.expression());
        context.yieldCollector().record(valueType, litVal);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitLabeledStatement(LabeledStatement labeledStatement, AnalysisContext context) {
        String labelName = labeledStatement.label().lexeme();
        if (context.hasLabel(labelName)) {
            model.diagnostics().error("E3095", labeledStatement.label().pos(), "Label '" + labelName + "' is already active in this scope.");
        }
        boolean isLoop = isLoopStatement(labeledStatement.statement());
        visitStatement(labeledStatement.statement(), context.withLabel(labelName, isLoop));
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitSwitchStatement(SwitchStatement switchStatement, AnalysisContext context) {
        SemanticType condType = visitExpression(switchStatement.condition(), context.withoutCalleeAndExpectedType());
        BigInteger condLit = extractIntLiteralValue(switchStatement.condition());
        Scope switchScope = new Scope(ScopeKind.SWITCH, context.scope());
        AnalysisContext switchCtx = context.enterSwitch(switchScope);

        boolean seenDefault = false;
        for (SwitchCase switchCase : switchStatement.cases()) {
            if (switchCase.isDefault()) {
                if (seenDefault) {
                    model.diagnostics().error("E3090", switchCase.keyword().pos(), "Duplicate 'default' branch in switch statement.");
                }
                seenDefault = true;
            } else {
                for (Expression expr : switchCase.expressions()) {
                    SemanticType caseType = visitExpression(expr, switchCtx);
                    if (caseType == NullType.INSTANCE) {
                        if (!condType.isNullable() && !condType.isError()) {
                            model.diagnostics().error(
                                    "E3091",
                                    expr.pos(),
                                    "'case null' is only allowed when switching on a pointer, managed reference, or function pointer (got '"
                                            + condType.displayName() + "')."
                            );
                        }
                    } else if (!areEqualityCompatible(condType, condLit, caseType, extractIntLiteralValue(expr))) {
                        model.diagnostics().error(
                                "E3092",
                                expr.pos(),
                                "Switch case expression of type '" + caseType.displayName()
                                        + "' is not compatible with switch condition of type '" + condType.displayName() + "'."
                        );
                    }
                }
            }

            Scope caseScope = new Scope(ScopeKind.BLOCK, switchScope);
            AnalysisContext caseCtx = switchCtx.withScope(caseScope);
            for (Statement stmt : switchCase.statements()) {
                visitStatement(stmt, caseCtx);
            }
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitReturnStatement(ReturnStatement returnStatement, AnalysisContext context) {
        FunctionSymbol fn = context.currentFunction();
        if (fn == null) {
            model.diagnostics().error("E3093", returnStatement.pos(), "'return' can only be used inside a function.");
            return PrimitiveType.VOID;
        }

        SemanticType expectedReturn = fn.signature().returnType();
        Expression value = returnStatement.value();

        if (value == null) {
            if (!expectedReturn.isVoid() && !expectedReturn.isError()) {
                model.diagnostics().error(
                        "E3094",
                        returnStatement.pos(),
                        "Function '" + fn.name() + "' must return a value of type '" + expectedReturn.displayName() + "'."
                );
            }
            return PrimitiveType.VOID;
        }

        SemanticType actualReturn = visitExpression(value, context.withExpectedType(expectedReturn));
        if (expectedReturn.isVoid()) {
            model.diagnostics().error("E3094", value.pos(), "Void function '" + fn.name() + "' cannot return a value.");
            return PrimitiveType.VOID;
        }

        if (!TypeCompatibility.isAssignable(expectedReturn, actualReturn, extractIntLiteralValue(value), false)) {
            model.diagnostics().error(
                    "E3094",
                    value.pos(),
                    "Cannot return value of type '" + actualReturn.displayName()
                            + "' from function expecting '" + expectedReturn.displayName() + "'."
            );
        }
        return PrimitiveType.VOID;
    }

    // ==================== Expressions ====================

    @Override
    public SemanticType visitThisExpression(ThisExpression expr, AnalysisContext context) {
        if (!context.isThisAllowed()) {
            model.diagnostics().error(
                    "E3081",
                    expr.pos(),
                    "'this' can only be used inside an instance method or constructor."
            );
            return ErrorType.INSTANCE;
        }
        return new PointerSemanticType(context.currentType());
    }

    @Override
    public SemanticType visitSuperExpression(SuperExpression expr, AnalysisContext context) {
        model.diagnostics().error(
                "E3082",
                expr.pos(),
                "'super' is not supported yet."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitLiteralExpression(LiteralExpression expression, AnalysisContext context) {
        LiteralDecoder.DecodeResult result = LiteralDecoder.decode(expression.token(), model.diagnostics());
        if (result.decoded() != null) {
            model.recordLiteral(expression, result.decoded());
        }
        return result.type();
    }

    @Override
    public SemanticType visitIdentifierExpression(IdentifierExpression identifierExpression, AnalysisContext context) {
        Token token = identifierExpression.token();
        String name = token.lexeme();

        // 1. Variável local ou parâmetro.
        Optional<VariableSymbol> localVar = resolveNonModuleVariable(context.scope(), name);
        if (localVar.isPresent()) {
            VariableSymbol sym = localVar.get();
            model.recordSymbol(identifierExpression, sym);
            return sym.type();
        }

        // 2. Campo do tipo atual (implícito via 'this' ou campo estático).
        if (context.currentType() != null) {
            Optional<FieldSymbol> fieldOpt = context.currentType().resolveField(name);
            if (fieldOpt.isPresent()) {
                FieldSymbol field = fieldOpt.get();
                if (!field.isStatic() && !context.isThisAllowed()) {
                    model.diagnostics().error(
                            "E3083",
                            token.pos(),
                            "Cannot access instance field '" + name + "' from a static context."
                    );
                    return ErrorType.INSTANCE;
                }
                model.recordSymbol(identifierExpression, field);
                return field.type();
            }
        }

        // 3. Variável global.
        Optional<VariableSymbol> globalVar = model.moduleScope().resolveLocalVariable(name);
        if (globalVar.isPresent()) {
            VariableSymbol sym = globalVar.get();
            model.recordSymbol(identifierExpression, sym);
            return sym.type();
        }

        // 4. Função livre como valor (ponteiro de função).
        List<FunctionSymbol> funcs = context.scope().resolveFunctions(name);
        if (!funcs.isEmpty()) {
            FunctionSymbol selected = selectFunctionValue(funcs, context.expectedType(), token.pos(), name);
            if (selected != null) {
                model.recordSymbol(identifierExpression, selected);
                return selected.signature();
            }
            return ErrorType.INSTANCE;
        }

        // 5. Variável global importada (explícito > módulo inteiro).
        List<VariableSymbol> importedVars = model.resolveImportedVariables(name);
        if (importedVars.size() == 1) {
            VariableSymbol sym = importedVars.getFirst();
            model.recordSymbol(identifierExpression, sym);
            return sym.type();
        }
        if (importedVars.size() > 1) {
            reportAmbiguousImport(token.pos(), name, importedVars);
            return ErrorType.INSTANCE;
        }

        // 6. Função importada como valor (ponteiro de função).
        List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
        if (!importedFuncs.isEmpty()) {
            if (spansMultipleModules(importedFuncs)) {
                reportAmbiguousImport(token.pos(), name, importedFuncs);
                return ErrorType.INSTANCE;
            }
            FunctionSymbol selected = selectFunctionValue(importedFuncs, context.expectedType(), token.pos(), name);
            if (selected != null) {
                model.recordSymbol(identifierExpression, selected);
                return selected.signature();
            }
            return ErrorType.INSTANCE;
        }

        model.diagnostics().error("E3073", token.pos(), "Undefined identifier '" + name + "'.");
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitUnaryExpression(UnaryExpression expression, AnalysisContext context) {
        TokenType op = expression.operator().type();
        Expression operand = expression.operand();

        if (op == TokenType.DASH && operand instanceof LiteralExpression lit) {
            SemanticType rawType = visitExpression(lit, context.withoutCalleeAndExpectedType());
            if (model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.IntLiteral(BigInteger value)) {
                BigInteger negated = value.negate();
                SemanticType signedType = LiteralDecoder.selectDefaultSignedIntType(negated);
                if (signedType.isError()) {
                    model.diagnostics().error("E3003", expression.pos(), "Negated integer literal is out of range.");
                }
                return signedType;
            }
            if (rawType.isError()) {
                return ErrorType.INSTANCE;
            }
            if (rawType.isFloating()) {
                return rawType;
            }
            model.diagnostics().error("E3011", expression.pos(), "Unary '-' requires a numeric operand (got '" + rawType.displayName() + "').");
            return ErrorType.INSTANCE;
        }

        SemanticType operandType = visitExpression(operand, context.withoutCalleeAndExpectedType());
        if (operandType.isError()) {
            return ErrorType.INSTANCE;
        }

        return switch (op) {
            case PLUS -> {
                if (!operandType.isNumeric()) {
                    model.diagnostics().error("E3011", expression.pos(), "Unary '+' requires a numeric operand (got '" + operandType.displayName() + "').");
                    yield ErrorType.INSTANCE;
                }
                yield operandType;
            }
            case DASH -> {
                if (!operandType.isSignedInteger() && !operandType.isFloating()) {
                    model.diagnostics().error("E3011", expression.pos(), "Unary '-' requires a signed numeric operand (got '" + operandType.displayName() + "').");
                    yield ErrorType.INSTANCE;
                }
                yield operandType;
            }
            case BANG -> {
                if (!operandType.isBoolean()) {
                    model.diagnostics().error("E3012", expression.pos(), "Logical '!' requires a 'boolean' operand (got '" + operandType.displayName() + "').");
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            case BIT_NOT -> {
                if (!operandType.isInteger()) {
                    model.diagnostics().error("E3013", expression.pos(), "Bitwise '~' requires an integer operand (got '" + operandType.displayName() + "').");
                    yield ErrorType.INSTANCE;
                }
                yield operandType;
            }
            case AMPERSAND -> {
                if (!isAddressableLValue(operand, context, true)) {
                    model.diagnostics().error("E3014", operand.pos(), "Cannot take address of non-addressable or 'const' expression.");
                    yield ErrorType.INSTANCE;
                }
                yield new PointerSemanticType(operandType);
            }
            case STAR -> switch (operandType) {
                case PointerSemanticType ptr -> {
                    if (ptr.pointee().isVoid()) {
                        model.diagnostics().error("E3016", expression.pos(), "Cannot dereference 'void*'; cast to a concrete pointer type first.");
                        yield ErrorType.INSTANCE;
                    }
                    yield ptr.pointee();
                }
                case ManagedRefSemanticType ref -> ref.target();
                default -> {
                    model.diagnostics().error("E3017", expression.pos(), "Cannot dereference non-pointer type '" + operandType.displayName() + "'.");
                    yield ErrorType.INSTANCE;
                }
            };
            case INC, DEC -> {
                if (!isModifiableLValue(operand, context)) {
                    model.diagnostics().error("E3030", operand.pos(), "Operand of '" + expression.operator().lexeme() + "' must be a modifiable lvalue.");
                    yield ErrorType.INSTANCE;
                }
                if (operandType.isNumeric()) {
                    yield operandType;
                }
                if (operandType instanceof PointerSemanticType(SemanticType pointee) && model.layout().isSized(pointee)) {
                    yield operandType;
                }
                model.diagnostics().error(
                        "E3018",
                        expression.pos(),
                        "Operator '" + expression.operator().lexeme() + "' requires a numeric type or sized pointer (got '" + operandType.displayName() + "')."
                );
                yield ErrorType.INSTANCE;
            }
            case KW_DEFER -> {
                model.diagnostics().error("E3021", expression.pos(), "'defer' is not supported yet.");
                yield ErrorType.INSTANCE;
            }
            default -> {
                model.diagnostics().error("E3019", expression.pos(), "Unsupported unary operator '" + expression.operator().lexeme() + "'.");
                yield ErrorType.INSTANCE;
            }
        };
    }

    @Override
    public SemanticType visitBinaryExpression(BinaryExpression expr, AnalysisContext context) {
        AnalysisContext childCtx = context.withoutCalleeAndExpectedType();
        TokenType op = expr.operator().type();

        if (op == TokenType.KW_IS || op == TokenType.KW_HAS) {
            visitExpression(expr.left(), childCtx);
            model.diagnostics().error(
                    "E3020",
                    expr.operator().pos(),
                    "Operator '" + expr.operator().lexeme() + "' is not supported yet."
            );
            return ErrorType.INSTANCE;
        }

        SemanticType leftType = visitExpression(expr.left(), childCtx);
        SemanticType rightType = visitExpression(expr.right(), childCtx);
        if (leftType.isError() || rightType.isError()) {
            return ErrorType.INSTANCE;
        }

        BigInteger leftLit = extractIntLiteralValue(expr.left());
        BigInteger rightLit = extractIntLiteralValue(expr.right());

        return switch (op) {
            case PLUS -> checkAdd(expr, leftType, leftLit, rightType, rightLit);
            case DASH -> checkSub(expr, leftType, leftLit, rightType, rightLit);
            case STAR, SLASH, PERCENT -> checkNumericBinary(expr, leftType, leftLit, rightType, rightLit);
            case AMPERSAND, BAR, XOR -> checkBitwiseBinary(expr, leftType, leftLit, rightType, rightLit);
            case BIT_LSHIFT, BIT_RSHIFT -> checkShiftBinary(expr, leftType, rightType);
            case EQ, DIFF -> {
                if (!areEqualityCompatible(leftType, leftLit, rightType, rightLit)) {
                    model.diagnostics().error(
                            "E3015",
                            expr.operator().pos(),
                            "Operator '" + expr.operator().lexeme() + "' cannot be applied to '"
                                    + leftType.displayName() + "' and '" + rightType.displayName() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            case STRICT_EQ, STRICT_DIFF -> {
                if (!areIdentityCompatible(leftType, rightType)) {
                    model.diagnostics().error(
                            "E3019",
                            expr.operator().pos(),
                            "Identity operator '" + expr.operator().lexeme() + "' cannot be applied to '"
                                    + leftType.displayName() + "' and '" + rightType.displayName() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            case LT, LE, GT, GE -> {
                if (!areRelationalCompatible(leftType, leftLit, rightType, rightLit)) {
                    model.diagnostics().error(
                            "E3022",
                            expr.operator().pos(),
                            "Operator '" + expr.operator().lexeme() + "' cannot be applied to '"
                                    + leftType.displayName() + "' and '" + rightType.displayName() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            case AND, OR -> {
                if (!leftType.isBoolean() || !rightType.isBoolean()) {
                    model.diagnostics().error(
                            "E3023",
                            expr.operator().pos(),
                            "Logical operator '" + expr.operator().lexeme() + "' requires 'boolean' operands."
                    );
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            case DOUBLE_QUESTION -> checkNullCoalescing(expr.operator().pos(), leftType, rightType);
            default -> {
                model.diagnostics().error("E3024", expr.operator().pos(), "Unsupported binary operator '" + expr.operator().lexeme() + "'.");
                yield ErrorType.INSTANCE;
            }
        };
    }

    private boolean areIdentityCompatible(SemanticType left, SemanticType right) {
        if (!left.isNullable() || !right.isNullable()) {
            return false;
        }
        if (left == NullType.INSTANCE || right == NullType.INSTANCE) {
            return true;
        }
        if (left instanceof PointerSemanticType && right instanceof PointerSemanticType) {
            return left.equals(right)
                    || left.equals(TypeCompatibility.VOID_POINTER_TYPE)
                    || right.equals(TypeCompatibility.VOID_POINTER_TYPE);
        }
        return left.equals(right);
    }

    @Override
    public SemanticType visitAssignmentExpression(AssignmentExpression expr, AnalysisContext context) {
        AnalysisContext targetCtx = context.withoutCalleeAndExpectedType();
        SemanticType targetType = visitExpression(expr.target(), targetCtx);
        if (!isModifiableLValue(expr.target(), context) && !targetType.isError()) {
            model.diagnostics().error("E3030", expr.target().pos(), "Left-hand side of assignment is not a modifiable lvalue.");
        }

        TokenType op = expr.operator().type();
        SemanticType valueType = visitExpression(expr.value(), context.withExpectedType(targetType));
        if (targetType.isError() || valueType.isError()) {
            return targetType.isError() ? ErrorType.INSTANCE : targetType;
        }

        BigInteger valueLit = extractIntLiteralValue(expr.value());

        if (op == TokenType.ASSIGN) {
            if (valueType == NullType.INSTANCE && !targetType.isVoid()) {
                model.markZeroInitialized(expr);
                return targetType;
            }
            if (!TypeCompatibility.isAssignable(targetType, valueType, valueLit, true)) {
                model.diagnostics().error(
                        "E3032",
                        expr.operator().pos(),
                        "Cannot assign value of type '" + valueType.displayName() + "' to '" + targetType.displayName() + "'."
                );
            }
            return targetType;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            if (!targetType.isNullable()) {
                model.diagnostics().error(
                        "E3033",
                        expr.operator().pos(),
                        "Operator '??=' requires a nullable target (pointer, managed reference, or function pointer)."
                );
                return ErrorType.INSTANCE;
            }
            if (!TypeCompatibility.isAssignable(targetType, valueType, valueLit, false)) {
                model.diagnostics().error(
                        "E3032",
                        expr.operator().pos(),
                        "Cannot assign '" + valueType.displayName() + "' to '" + targetType.displayName() + "' in '??='."
                );
            }
            return targetType;
        }

        SemanticType computed = switch (op) {
            case PLUS_EQ -> checkAddTypes(expr.operator().pos(), targetType, null, valueType, valueLit);
            case DASH_EQ -> checkSubTypes(expr.operator().pos(), targetType, null, valueType, valueLit);
            case STAR_EQ, SLASH_EQ, PERCENT_EQ -> checkNumericTypes(expr.operator(), targetType, null, valueType, valueLit);
            case AMPERSAND_EQ, BAR_EQ, XOR_EQ, NOT_EQ -> checkBitwiseTypes(expr.operator(), targetType, null, valueType, valueLit);
            case BIT_LSHIFT_EQ, BIT_RSHIFT_EQ -> checkShiftTypes(expr.operator(), targetType, valueType);
            case AND_EQ, OR_EQ -> {
                if (!targetType.isBoolean() || !valueType.isBoolean()) {
                    model.diagnostics().error("E3023", expr.operator().pos(), "Operator '" + expr.operator().lexeme() + "' requires 'boolean' operands.");
                    yield ErrorType.INSTANCE;
                }
                yield PrimitiveType.BOOLEAN;
            }
            default -> {
                model.diagnostics().error("E3024", expr.operator().pos(), "Unsupported assignment operator '" + expr.operator().lexeme() + "'.");
                yield ErrorType.INSTANCE;
            }
        };

        if (!computed.isError() && !TypeCompatibility.isAssignable(targetType, computed, null, false)) {
            model.diagnostics().error(
                    "E3032",
                    expr.operator().pos(),
                    "Result type '" + computed.displayName() + "' cannot be assigned back to '" + targetType.displayName() + "'."
            );
        }
        return targetType;
    }

    @Override
    public SemanticType visitMemberAccessExpression(MemberAccessExpression expr, AnalysisContext context) {
        // Caso 0a: qualificador de módulo (ex.: vec.PI, vec.dot(...), vec.Vec2(...)).
        if (expr.object() instanceof IdentifierExpression idExpr
                && !isValueIdentifierInScope(idExpr.token().lexeme(), context)) {
            Optional<SemanticModel> aliasOpt = model.getImportedModuleAlias(idExpr.token().lexeme());
            if (aliasOpt.isPresent()) {
                return resolveModuleMemberAccess(expr, idExpr, aliasOpt.get(), context);
            }
            Optional<TypeSymbol> typeOpt = resolveTypeSymbol(idExpr.token().lexeme(), idExpr.pos(), context);
            if (typeOpt.isPresent()) {
                return resolveStaticTypeMemberAccess(expr, idExpr, typeOpt.get(), context);
            }
        }

        // Caso 0b: acesso encadeado sobre qualificador de módulo (ex.: v.Point.origin(), v.globalPt.x).
        if (expr.object() instanceof MemberAccessExpression objMem
                && objMem.object() instanceof IdentifierExpression(Token token)
                && !isValueIdentifierInScope(token.lexeme(), context)
                && model.getImportedModuleAlias(token.lexeme()).isPresent()) {
            SemanticType objType = visitExpression(objMem, context.withoutCalleeAndExpectedType());
            if (model.getResolvedMember(objMem).map(m -> m.kind() == MemberKind.MODULE_TYPE).orElse(false)
                    && model.getSymbol(objMem).orElse(null) instanceof TypeSymbol typeSym) {
                return resolveStaticTypeMemberAccess(expr, null, typeSym, context);
            }
            return finishMemberAccessOnValue(expr, objType, context);
        }

        SemanticType rawObjectType = visitExpression(expr.object(), context.withoutCalleeAndExpectedType());
        return finishMemberAccessOnValue(expr, rawObjectType, context);
    }

    private SemanticType finishMemberAccessOnValue(
            MemberAccessExpression expr,
            SemanticType rawObjectType,
            AnalysisContext context
    ) {
        // Caso 1: acesso estático via nome de tipo (ex.: Point.count, Point.origin()).
        if (rawObjectType.isError()) {
            return ErrorType.INSTANCE;
        }

        if (expr.safe() && !rawObjectType.isNullable()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' requires a nullable pointer, managed reference, or function pointer (got '"
                            + rawObjectType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }

        boolean autoDeref = false;
        SemanticType baseType = rawObjectType;
        if (rawObjectType instanceof PointerSemanticType(SemanticType pointee)) {
            baseType = pointee;
            autoDeref = true;
        } else if (rawObjectType instanceof ManagedRefSemanticType(SemanticType target)) {
            baseType = target;
            autoDeref = true;
        }

        String memberName = expr.identifier().lexeme();

        // Caso 2: campo ou método definido pelo usuário em struct/union.
        if (baseType instanceof CompositeSemanticType composite) {
            Optional<FieldSymbol> fieldOpt = composite.resolveField(memberName);
            if (fieldOpt.isPresent()) {
                FieldSymbol field = fieldOpt.get();
                if (field.isPrivate() && context.currentType() != composite) {
                    model.diagnostics().error(
                            "E3084",
                            expr.identifier().pos(),
                            "Field '" + memberName + "' is private to '" + composite.name() + "'."
                    );
                    return ErrorType.INSTANCE;
                }
                MemberKind kind = field.isStatic()
                        ? MemberKind.STATIC_FIELD
                        : (composite.isStruct() ? MemberKind.STRUCT_FIELD : MemberKind.UNION_FIELD);
                ResolvedMember member = new ResolvedMember(kind, memberName, field.type(), false, field.isConst(), autoDeref);
                if (expr.safe() && !member.type().isNullable()) {
                    model.diagnostics().error(
                            "E3068",
                            expr.identifier().pos(),
                            "Safe navigation '?.' cannot produce non-nullable type '" + member.type().displayName() + "'."
                    );
                    return ErrorType.INSTANCE;
                }
                model.recordMember(expr, member);
                model.recordResolvedField(expr, field);
                return field.type();
            }

            List<FunctionSymbol> userMethods = composite.resolveInstanceMethods(memberName);
            if (!userMethods.isEmpty()) {
                if (!context.isExpectingCallee()) {
                    model.diagnostics().error(
                            "E3067",
                            expr.identifier().pos(),
                            "Method '" + memberName + "' must be called with '()'."
                    );
                    return ErrorType.INSTANCE;
                }
                ResolvedMember member = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, userMethods.getFirst().signature(), true, true, autoDeref
                );
                model.recordMember(expr, member);
                return member.type();
            }
        }

        // Caso 3: membros e métodos embutidos (string, slices, equals/hashCode/toString).
        ResolvedMember member = resolveBuiltInMember(baseType, memberName, autoDeref);
        if (member == null) {
            if (autoDeref && (baseType instanceof PointerSemanticType || baseType instanceof ManagedRefSemanticType)) {
                model.diagnostics().error(
                        "E3066",
                        expr.identifier().pos(),
                        "Type '" + rawObjectType.displayName()
                                + "' requires explicit dereference ('*') for multi-level pointers; auto-deref applies to at most 1 level."
                );
            } else {
                model.diagnostics().error(
                        "E3066",
                        expr.identifier().pos(),
                        "Type '" + baseType.displayName() + "' has no member named '" + memberName + "'."
                );
            }
            return ErrorType.INSTANCE;
        }

        if (member.isMethod() && !context.isExpectingCallee()) {
            model.diagnostics().error(
                    "E3067",
                    expr.identifier().pos(),
                    "Built-in method '" + memberName + "' must be called with '()'."
            );
            return ErrorType.INSTANCE;
        }

        if (expr.safe() && !member.isMethod() && !member.type().isNullable()) {
            model.diagnostics().error(
                    "E3068",
                    expr.identifier().pos(),
                    "Safe navigation '?.' cannot produce non-nullable type '" + member.type().displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        model.recordMember(expr, member);
        return member.type();
    }

    private SemanticType resolveStaticTypeMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            TypeSymbol typeSym,
            AnalysisContext context
    ) {
        CompositeSemanticType owner = typeSym.type();
        if (typeId != null) {
            model.recordSymbol(typeId, typeSym);
            model.recordExpressionType(typeId, owner);
        }

        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on type '" + owner.name() + "'."
            );
            return ErrorType.INSTANCE;
        }

        String memberName = expr.identifier().lexeme();
        Optional<FieldSymbol> fieldOpt = owner.resolveField(memberName);
        if (fieldOpt.isPresent()) {
            FieldSymbol field = fieldOpt.get();
            if (!field.isStatic()) {
                model.diagnostics().error(
                        "E3083",
                        expr.identifier().pos(),
                        "Cannot access instance field '" + memberName + "' on type '" + owner.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            if (field.isPrivate() && context.currentType() != owner) {
                model.diagnostics().error(
                        "E3084",
                        expr.identifier().pos(),
                        "Field '" + memberName + "' is private to '" + owner.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_FIELD, memberName, field.type(), false, field.isConst(), false
            );
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        List<FunctionSymbol> staticMethods = owner.resolveStaticMethods(memberName);
        if (!staticMethods.isEmpty()) {
            if (!context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Static method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_METHOD, memberName, staticMethods.getFirst().signature(), true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        if (!owner.resolveInstanceMethods(memberName).isEmpty()) {
            model.diagnostics().error(
                    "E3083",
                    expr.identifier().pos(),
                    "Cannot call instance method '" + memberName + "' on type '" + owner.name() + "'."
            );
            return ErrorType.INSTANCE;
        }

        model.diagnostics().error(
                "E3066",
                expr.identifier().pos(),
                "Type '" + owner.name() + "' has no static member named '" + memberName + "'."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitCallExpression(CallExpression call, AnalysisContext context) {
        Expression callee = call.callee();
        List<Expression> rawArgs = call.arguments();

        if (callee instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();

            // 1. Variável local ou parâmetro (ponteiro de função).
            Optional<VariableSymbol> localVar = resolveNonModuleVariable(context.scope(), name);
            if (localVar.isPresent()) {
                VariableSymbol sym = localVar.get();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 2. Membro do tipo atual (campo funcional ou método sem 'this.').
            if (context.currentType() != null) {
                CompositeSemanticType owner = context.currentType();
                Optional<FieldSymbol> fieldOpt = owner.resolveField(name);
                if (fieldOpt.isPresent()) {
                    FieldSymbol field = fieldOpt.get();
                    if (!field.isStatic() && !context.isThisAllowed()) {
                        model.diagnostics().error("E3083", idExpr.pos(), "Cannot access instance field '" + name + "' from a static context.");
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    model.recordSymbol(idExpr, field);
                    model.recordExpressionType(idExpr, field.type());
                    return checkCallableValueCall(field.type(), rawArgs, callee.pos(), context);
                }

                List<FunctionSymbol> memberMethods = new ArrayList<>();
                if (context.isThisAllowed()) {
                    memberMethods.addAll(owner.resolveInstanceMethods(name));
                }
                memberMethods.addAll(owner.resolveStaticMethods(name));
                if (!memberMethods.isEmpty()) {
                    return resolveAndRecordFunctionCall(call, idExpr, memberMethods, rawArgs, context);
                }
            }

            // 3. Variável global (ponteiro de função).
            Optional<VariableSymbol> globalVar = model.moduleScope().resolveLocalVariable(name);
            if (globalVar.isPresent()) {
                VariableSymbol sym = globalVar.get();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 4. Funções livres no módulo.
            List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
            if (!candidates.isEmpty()) {
                return resolveAndRecordFunctionCall(call, idExpr, candidates, rawArgs, context);
            }

            // 5. Construtor na stack (ex.: Point(1, 2) ou Point()).
            Optional<TypeSymbol> typeOpt = context.scope().resolveType(name);
            if (typeOpt.isPresent()) {
                TypeSymbol typeSym = typeOpt.get();
                CompositeSemanticType composite = typeSym.type();
                model.recordSymbol(idExpr, typeSym);
                model.recordExpressionType(idExpr, composite);
                return resolveConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
            }

            // 6. Variável global importada (ponteiro de função).
            List<VariableSymbol> importedVars = model.resolveImportedVariables(name);
            if (!importedVars.isEmpty()) {
                if (importedVars.size() > 1) {
                    reportAmbiguousImport(idExpr.pos(), name, importedVars);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                VariableSymbol sym = importedVars.getFirst();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 7. Funções importadas (explícito > módulo inteiro).
            List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
            if (!importedFuncs.isEmpty()) {
                if (spansMultipleModules(importedFuncs)) {
                    reportAmbiguousImport(idExpr.pos(), name, importedFuncs);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                return resolveAndRecordFunctionCall(call, idExpr, importedFuncs, rawArgs, context);
            }

            // 8. Construtor de tipo importado.
            List<TypeSymbol> importedTypes = model.resolveImportedTypes(name);
            if (!importedTypes.isEmpty()) {
                if (importedTypes.size() > 1) {
                    reportAmbiguousImport(idExpr.pos(), name, importedTypes);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                TypeSymbol typeSym = importedTypes.getFirst();
                CompositeSemanticType composite = typeSym.type();
                model.recordSymbol(idExpr, typeSym);
                model.recordExpressionType(idExpr, composite);
                return resolveConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
            }

            model.diagnostics().error("E3073", idExpr.pos(), "Undefined function, variable, or type '" + name + "'.");
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        SemanticType calleeType = visitExpression(callee, context.withExpectingCallee(true));
        if (callee instanceof MemberAccessExpression mem) {
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.MODULE_FUNCTION) {
                    return resolveModuleFunctionCall(call, mem, rawArgs, context);
                }
                if (member.kind() == MemberKind.MODULE_TYPE) {
                    TypeSymbol typeSym = (TypeSymbol) model.getSymbol(mem).orElseThrow();
                    return resolveConstructorCall(call, typeSym.type(), rawArgs, mem.identifier().pos(), context);
                }
                if (member.isMethod()) {
                    if (member.kind() == MemberKind.USER_METHOD || member.kind() == MemberKind.STATIC_METHOD) {
                        return resolveUserMethodCall(call, mem, member, rawArgs, context);
                    }
                    return resolveBuiltInMethodCall(call, mem, member, rawArgs, context);
                }
            }
        }

        return checkCallableValueCall(calleeType, rawArgs, callee.pos(), context);
    }

    private SemanticType resolveUserMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        CompositeSemanticType owner = extractCompositeOwner(rawObjType);
        if (owner == null) {
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        List<FunctionSymbol> candidates = member.kind() == MemberKind.STATIC_METHOD
                ? owner.resolveStaticMethods(member.name())
                : owner.resolveInstanceMethods(member.name());

        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(candidates, callArgs);
        if (result instanceof OverloadResolver.NoMatch && member.kind() == MemberKind.USER_METHOD) {
            // Fallback para built-in equals/hashCode/toString caso o usuário tenha definido outra sobrecarga.
            ResolvedMember fallback = resolveBuiltInMember(owner, member.name(), member.autoDereferenced());
            if (fallback != null && fallback.isMethod()) {
                FunctionSemanticType sig = (FunctionSemanticType) fallback.type();
                if (callArgs.size() == sig.parameterTypes().size()) {
                    boolean matches = true;
                    for (int i = 0; i < callArgs.size(); i++) {
                        if (!TypeCompatibility.isAssignable(
                                sig.parameterTypes().get(i), callArgs.get(i).type(), callArgs.get(i).intLiteralValue(), false)) {
                            matches = false;
                            break;
                        }
                    }
                    if (matches) {
                        model.recordMember(mem, fallback);
                        if (mem.safe() && !sig.returnType().isNullable()) {
                            model.diagnostics().error(
                                    "E3068",
                                    mem.identifier().pos(),
                                    "Safe navigation '?.' cannot call method '" + fallback.name()
                                            + "' with non-nullable return type '" + sig.returnType().displayName() + "'."
                            );
                            return ErrorType.INSTANCE;
                        }
                        return sig.returnType();
                    }
                }
            }
        }

        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                if (target.modifiers().contains(TokenType.KW_PRIVATE) && context.currentType() != owner) {
                    model.diagnostics().error(
                            "E3084",
                            mem.identifier().pos(),
                            "Method '" + target.name() + "' is private to '" + owner.name() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                if (mem.safe() && !target.signature().returnType().isNullable()) {
                    model.diagnostics().error(
                            "E3068",
                            mem.identifier().pos(),
                            "Safe navigation '?.' cannot call method '" + target.name()
                                    + "' with non-nullable return type '" + target.signature().returnType().displayName() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to method '" + owner.name() + "." + member.name() + "' matching: "
                                + formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        mem.identifier().pos(),
                        "No matching overload for '" + owner.name() + "." + member.name() + "("
                                + formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveBuiltInMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        FunctionSemanticType sig = (FunctionSemanticType) member.type();

        if (mem.safe() && !sig.returnType().isNullable()) {
            model.diagnostics().error(
                    "E3068",
                    mem.identifier().pos(),
                    "Safe navigation '?.' cannot call method '" + member.name()
                            + "' with non-nullable return type '" + sig.returnType().displayName() + "'."
            );
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        List<SemanticType> expectedParams = sig.parameterTypes();
        if (rawArgs.size() != expectedParams.size()) {
            model.diagnostics().error(
                    "E3075",
                    call.pos(),
                    "Method '" + member.name() + "' expects " + expectedParams.size()
                            + " argument(s), got " + rawArgs.size() + "."
            );
            visitArguments(rawArgs, context);
            return sig.returnType();
        }

        for (int i = 0; i < rawArgs.size(); i++) {
            Expression argExpr = rawArgs.get(i);
            SemanticType expected = expectedParams.get(i);
            SemanticType argType = visitExpression(
                    argExpr,
                    context.withoutCalleeAndExpectedType().withExpectedType(expected)
            );
            if (!argType.isError()) {
                BigInteger lit = extractIntLiteralValue(argExpr);
                if (!TypeCompatibility.isAssignable(expected, argType, lit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName() + "' to parameter of type '"
                                    + expected.displayName() + "'."
                    );
                }
            }
        }
        return sig.returnType();
    }

    private SemanticType resolveConstructorCall(
            ASTNode callNode,
            CompositeSemanticType composite,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
        }

        List<FunctionSymbol> ctors = composite.constructors();
        if (ctors.isEmpty()) {
            if (callArgs.isEmpty()) {
                model.recordImplicitDefaultConstructor(callNode, composite);
                return composite;
            }
            model.diagnostics().error(
                    "E3072",
                    pos,
                    "Type '" + composite.name() + "' has no constructor matching (" + formatArgumentTypes(callArgs) + ")."
            );
            return ErrorType.INSTANCE;
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(ctors, callArgs);
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol ctor = resolved.function();
                if (ctor.modifiers().contains(TokenType.KW_PRIVATE) && context.currentType() != composite) {
                    model.diagnostics().error(
                            "E3084",
                            pos,
                            "Constructor of '" + composite.name() + "' is private."
                    );
                    yield ErrorType.INSTANCE;
                }
                model.recordResolvedConstructor(callNode, ctor);
                if (ctor.isVariadic() && callNode instanceof CallExpression callExpr) {
                    recordVariadicMetadata(callExpr, ctor, callArgs);
                }
                yield composite;
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        pos,
                        "Ambiguous constructor call for '" + composite.name() + "': "
                                + formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        pos,
                        "No matching constructor for '" + composite.name() + "("
                                + formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    @Override
    public SemanticType visitPipelineExpression(PipelineExpression expr, AnalysisContext context) {
        SemanticType leftType = visitExpression(expr.left(), context.withoutCalleeAndExpectedType());
        BigInteger leftLit = extractIntLiteralValue(expr.left());
        OverloadResolver.CallArgument pipedArg = new OverloadResolver.CallArgument(leftType, leftLit);

        Expression right = expr.right();
        if (right instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();
            Optional<VariableSymbol> varOpt = context.scope().resolveVariable(name);
            if (varOpt.isPresent()) {
                VariableSymbol sym = varOpt.get();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueWithArgs(sym.type(), List.of(pipedArg), idExpr.pos());
            }

            List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
            if (candidates.isEmpty()) {
                model.diagnostics().error("E3073", idExpr.pos(), "Undefined function '" + name + "' in pipeline.");
                return ErrorType.INSTANCE;
            }
            return resolveFunctionWithCallArgs(expr, idExpr, candidates, List.of(pipedArg), List.of(expr.left()), null);
        }

        if (right instanceof CallExpression rightCall) {
            List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(1 + rightCall.arguments().size());
            List<Expression> exprArgs = new ArrayList<>(1 + rightCall.arguments().size());
            callArgs.add(pipedArg);
            exprArgs.add(expr.left());
            for (Expression arg : rightCall.arguments()) {
                SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
                callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
                exprArgs.add(arg);
            }

            if (rightCall.callee() instanceof IdentifierExpression idExpr) {
                String name = idExpr.token().lexeme();
                Optional<VariableSymbol> varOpt = context.scope().resolveVariable(name);
                if (varOpt.isPresent()) {
                    VariableSymbol sym = varOpt.get();
                    model.recordSymbol(idExpr, sym);
                    model.recordExpressionType(idExpr, sym.type());
                    SemanticType ret = checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
                    model.recordExpressionType(rightCall, ret);
                    return ret;
                }

                List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
                if (candidates.isEmpty()) {
                    model.diagnostics().error("E3073", idExpr.pos(), "Undefined function '" + name + "' in pipeline.");
                    return ErrorType.INSTANCE;
                }
                SemanticType ret = resolveFunctionWithCallArgs(expr, idExpr, candidates, callArgs, exprArgs, rightCall);
                model.recordExpressionType(rightCall, ret);
                return ret;
            }

            SemanticType calleeType = visitExpression(rightCall.callee(), context.withExpectingCallee(true));
            SemanticType ret = checkCallableValueWithArgs(calleeType, callArgs, rightCall.callee().pos());
            model.recordExpressionType(rightCall, ret);
            return ret;
        }

        model.diagnostics().error("E3080", right.pos(), "Right-hand side of '|>' must be a function name or function call.");
        visitExpression(right, context.withoutCalleeAndExpectedType());
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitTernaryExpression(TernaryExpression expr, AnalysisContext context) {
        requireBooleanCondition(expr.condition(), context, "ternary");
        AnalysisContext branchCtx = context.expectedType() != null
                ? context.withExpectedType(context.expectedType())
                : context.withoutCalleeAndExpectedType();

        SemanticType thenType = visitExpression(expr.thenBranch(), branchCtx);
        SemanticType elseType = visitExpression(expr.elseBranch(), branchCtx);
        return unifyBranchTypes(
                expr.condition().pos(),
                thenType, extractIntLiteralValue(expr.thenBranch()),
                elseType, extractIntLiteralValue(expr.elseBranch())
        );
    }

    @Override
    public SemanticType visitIndexExpression(IndexExpression expr, AnalysisContext context) {
        // Desambiguação de 'MyType[n]' (alocação de array na stack de um tipo definido pelo usuário).
        if (expr.target() instanceof IdentifierExpression idExpr
                && !isValueIdentifierInScope(idExpr.token().lexeme(), context)) {
            Optional<TypeSymbol> typeOpt = resolveTypeSymbol(idExpr.token().lexeme(), idExpr.pos(), context);
            if (typeOpt.isPresent()) {
                CompositeSemanticType elemType = typeOpt.get().type();
                model.recordSymbol(idExpr, typeOpt.get());
                model.recordExpressionType(idExpr, elemType);
                SemanticType sizeType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
                checkAllocationSize(expr.index().pos(), sizeType, extractIntLiteralValue(expr.index()));
                if (!model.layout().isSized(elemType)) {
                    model.diagnostics().error("E3055", idExpr.pos(), "Cannot allocate stack array of unsized type '" + elemType.displayName() + "'.");
                    return ErrorType.INSTANCE;
                }
                model.recordStackArrayAllocation(expr, elemType);
                return new SliceSemanticType(elemType);
            }
        }

        if (expr.target() instanceof MemberAccessExpression mem
                && mem.object() instanceof IdentifierExpression(Token token)
                && !isValueIdentifierInScope(token.lexeme(), context)
                && model.getImportedModuleAlias(token.lexeme()).isPresent()) {
            visitExpression(mem, context.withoutCalleeAndExpectedType());
            if (model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.MODULE_TYPE).orElse(false)
                    && model.getSymbol(mem).orElse(null) instanceof TypeSymbol(CompositeSemanticType elemType)) {
                SemanticType sizeType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
                checkAllocationSize(expr.index().pos(), sizeType, extractIntLiteralValue(expr.index()));
                if (!model.layout().isSized(elemType)) {
                    model.diagnostics().error("E3055", mem.pos(), "Cannot allocate stack array of unsized type '" + elemType.displayName() + "'.");
                    return ErrorType.INSTANCE;
                }
                model.recordStackArrayAllocation(expr, elemType);
                return new SliceSemanticType(elemType);
            }
        }

        SemanticType targetType = visitExpression(expr.target(), context.withoutCalleeAndExpectedType());
        SemanticType indexType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
        BigInteger indexLit = extractIntLiteralValue(expr.index());

        if (!indexType.isError()) {
            if (!indexType.isInteger()) {
                model.diagnostics().error("E3050", expr.index().pos(), "Index expression must be an integer (got '" + indexType.displayName() + "').");
            } else if (indexLit != null && indexLit.signum() < 0) {
                model.diagnostics().error("E3051", expr.index().pos(), "Index expression cannot be negative.");
            }
        }

        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }

        return switch (targetType) {
            case SliceSemanticType slice -> slice.elementType();
            case PointerSemanticType ptr -> {
                if (ptr.pointee().isVoid()) {
                    model.diagnostics().error("E3016", expr.pos(), "Cannot index 'void*'; cast to a typed pointer first.");
                    yield ErrorType.INSTANCE;
                }
                yield ptr.pointee();
            }
            default -> {
                model.diagnostics().error("E3053", expr.pos(), "Type '" + targetType.displayName() + "' cannot be indexed.");
                yield ErrorType.INSTANCE;
            }
        };
    }

    @Override
    public SemanticType visitSliceExpression(SliceExpression expr, AnalysisContext context) {
        SemanticType targetType = visitExpression(expr.target(), context.withoutCalleeAndExpectedType());
        SemanticType startType = visitExpression(expr.start(), context.withoutCalleeAndExpectedType());
        SemanticType endType = visitExpression(expr.end(), context.withoutCalleeAndExpectedType());

        BigInteger startLit = extractIntLiteralValue(expr.start());
        BigInteger endLit = extractIntLiteralValue(expr.end());

        checkSliceBound(expr.start().pos(), startType, startLit, "start");
        checkSliceBound(expr.end().pos(), endType, endLit, "end");

        if (startLit != null && endLit != null && endLit.compareTo(startLit) < 0) {
            model.diagnostics().error("E3052", expr.operator().pos(), "Slice end index cannot be less than start index.");
        }

        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }

        return switch (targetType) {
            case SliceSemanticType slice -> slice;
            case PointerSemanticType ptr -> {
                if (ptr.pointee().isVoid()) {
                    model.diagnostics().error("E3016", expr.pos(), "Cannot slice 'void*'; cast to a typed pointer first.");
                    yield ErrorType.INSTANCE;
                }
                yield new SliceSemanticType(ptr.pointee());
            }
            default -> {
                model.diagnostics().error("E3054", expr.pos(), "Type '" + targetType.displayName() + "' cannot be sliced.");
                yield ErrorType.INSTANCE;
            }
        };
    }

    @Override
    public SemanticType visitNullAssertionExpression(NullAssertionExpression expr, AnalysisContext context) {
        SemanticType innerType = visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        if (innerType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (!innerType.isNullable()) {
            model.diagnostics().error(
                    "E3069",
                    expr.operator().pos(),
                    "Null assertion '!!' requires a nullable pointer, managed reference, or function pointer (got '"
                            + innerType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }
        if (innerType == NullType.INSTANCE) {
            model.diagnostics().warning("W3002", expr.operator().pos(), "Null assertion '!!' on literal 'null' will always fail at runtime.");
        }
        return innerType;
    }

    @Override
    public SemanticType visitBlockExpression(BlockExpression expr, AnalysisContext context) {
        Scope blockScope = new Scope(ScopeKind.BLOCK_EXPRESSION, context.scope());
        AnalysisContext.YieldCollector collector = new AnalysisContext.YieldCollector();
        AnalysisContext innerCtx = context.enterBlockExpression(blockScope, collector);

        for (Statement stmt : expr.statements()) {
            visitStatement(stmt, innerCtx);
        }

        if (collector.isEmpty()) {
            return PrimitiveType.VOID;
        }

        if (!FlowValidator.definitelyYields(expr.statements())) {
            model.diagnostics().error("E3087", expr.pos(), "Block expression with 'yield' must yield a value on all control-flow paths.");
        }

        List<AnalysisContext.YieldEntry> entries = collector.entries();
        SemanticType current = entries.getFirst().type();
        BigInteger currentLit = entries.getFirst().intLiteralValue();
        for (int i = 1; i < entries.size(); i++) {
            AnalysisContext.YieldEntry next = entries.get(i);
            current = unifyBranchTypes(expr.pos(), current, currentLit, next.type(), next.intLiteralValue());
            currentLit = null;
        }
        return current;
    }

    @Override
    public SemanticType visitNewObjectExpression(NewObjectExpression expr, AnalysisContext context) {
        SemanticType targetType = typeResolver.resolve(expr.targetType());

        if (targetType.isError()) {
            visitArguments(expr.arguments(), context);
            return ErrorType.INSTANCE;
        }
        if (targetType.isVoid()) {
            visitArguments(expr.arguments(), context);
            model.diagnostics().error("E3057", expr.targetType().pos(), "Cannot allocate 'void' with 'new'.");
            return ErrorType.INSTANCE;
        }

        if (targetType instanceof CompositeSemanticType composite) {
            if (!model.layout().isSized(composite)) {
                visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3055", expr.targetType().pos(), "Cannot allocate unsized type '" + composite.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            SemanticType constructed = resolveConstructorCall(expr, composite, expr.arguments(), expr.pos(), context);
            if (constructed.isError()) {
                return ErrorType.INSTANCE;
            }
            return new ManagedRefSemanticType(composite);
        }

        visitArguments(expr.arguments(), context);
        model.diagnostics().error(
                "E3058",
                expr.pos(),
                "Object allocation with 'new " + targetType.displayName() + "(...)' requires a declared struct, union, or class type."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitNewArrayExpression(NewArrayExpression expr, AnalysisContext context) {
        SemanticType elemType = typeResolver.resolve(expr.elementType());
        SemanticType sizeType = visitExpression(expr.size(), context.withoutCalleeAndExpectedType());
        checkAllocationSize(expr.size().pos(), sizeType, extractIntLiteralValue(expr.size()));

        if (elemType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (elemType.isVoid() || !model.layout().isSized(elemType)) {
            model.diagnostics().error("E3055", expr.elementType().pos(), "Cannot allocate array of unsized type '" + elemType.displayName() + "'.");
            return ErrorType.INSTANCE;
        }
        return new ManagedRefSemanticType(new SliceSemanticType(elemType));
    }

    @Override
    public SemanticType visitStackArrayAllocationExpression(StackArrayAllocationExpression expr, AnalysisContext context) {
        SemanticType elemType = typeResolver.resolve(expr.elementType());
        SemanticType sizeType = visitExpression(expr.size(), context.withoutCalleeAndExpectedType());
        checkAllocationSize(expr.size().pos(), sizeType, extractIntLiteralValue(expr.size()));

        if (elemType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (elemType.isVoid() || !model.layout().isSized(elemType)) {
            model.diagnostics().error("E3055", expr.elementType().pos(), "Cannot allocate stack array of unsized type '" + elemType.displayName() + "'.");
            return ErrorType.INSTANCE;
        }
        return new SliceSemanticType(elemType);
    }

    @Override
    public SemanticType visitCastExpression(CastExpression expr, AnalysisContext context) {
        SemanticType targetType = typeResolver.resolve(expr.targetType());
        SemanticType sourceType = visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());

        if (targetType.isError() || sourceType.isError()) {
            return ErrorType.INSTANCE;
        }

        Optional<CastKind> kindOpt = TypeCompatibility.classifyCast(targetType, sourceType);
        if (kindOpt.isEmpty()) {
            model.diagnostics().error(
                    "E3061",
                    expr.pos(),
                    "Cannot cast '" + sourceType.displayName() + "' to '" + targetType.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        CastKind kind = kindOpt.get();
        if (kind == CastKind.SLICE_REINTERPRET) {
            SliceSemanticType targetSlice = (SliceSemanticType) targetType;
            SliceSemanticType sourceSlice = (SliceSemanticType) sourceType;
            OptionalLong targetSize = model.layout().sizeOf(targetSlice.elementType());
            OptionalLong sourceSize = model.layout().sizeOf(sourceSlice.elementType());
            OptionalLong targetAlign = model.layout().alignOf(targetSlice.elementType());
            OptionalLong sourceAlign = model.layout().alignOf(sourceSlice.elementType());

            if (targetSize.isEmpty() || sourceSize.isEmpty() || targetSize.getAsLong() == 0) {
                model.diagnostics().error(
                        "E3062",
                        expr.pos(),
                        "Cannot reinterpret slice between unsized types '" + sourceType.displayName()
                                + "' and '" + targetType.displayName() + "'."
                );
                return ErrorType.INSTANCE;
            }
            if (targetAlign.isPresent() && sourceAlign.isPresent()
                    && targetAlign.getAsLong() > sourceAlign.getAsLong()) {
                model.diagnostics().warning(
                        "W3001",
                        expr.pos(),
                        "Reinterpreting '" + sourceType.displayName() + "' as '" + targetType.displayName()
                                + "' increases element alignment from " + sourceAlign.getAsLong()
                                + " to " + targetAlign.getAsLong() + " bytes."
                );
            }
        }

        model.recordCastKind(expr, kind);
        return targetType;
    }

    @Override
    public SemanticType visitSizeofExpression(SizeofExpression expr, AnalysisContext context) {
        SemanticType targetType = typeResolver.resolve(expr.targetType());
        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (!model.layout().isSized(targetType)) {
            model.diagnostics().error(
                    "E3060",
                    expr.targetType().pos(),
                    "Cannot apply 'sizeof' to unsized type '" + targetType.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }
        return PrimitiveType.ULONG;
    }

    @Override
    public SemanticType visitAsmExpression(AsmExpression expr, AnalysisContext context) {
        for (Expression instruction : expr.instructionBlocks()) {
            visitExpression(instruction, context.withoutCalleeAndExpectedType());
        }
        for (AsmBinding binding : expr.bindings()) {
            visitExpression(binding.expression(), context.withoutCalleeAndExpectedType());
        }
        return expr.outputRegister() != null ? PrimitiveType.ULONG : PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitSwapExpression(SwapExpression expr, AnalysisContext context) {
        visitExpression(expr.executor(), context.withoutCalleeAndExpectedType());
        visitStatement(expr.body(), context.withoutCalleeAndExpectedType());
        model.diagnostics().warning("W3005", expr.pos(), "Semantic validation for 'swap' is not implemented yet.");
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitDummyExpression(DummyExpression expr, AnalysisContext context) {
        Scope dummyScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext innerCtx = context.withScope(dummyScope);
        for (Statement varStmt : expr.variables()) {
            visitStatement(varStmt, innerCtx);
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitImportDeclarationStatement(ImportDeclarationStatement importDeclarationStatement, AnalysisContext context) {
        return PrimitiveType.VOID;
    }

    // ==================== Helpers ====================

    private Optional<VariableSymbol> resolveNonModuleVariable(Scope scope, String name) {
        for (Scope current = scope; current != null && current.kind() != ScopeKind.MODULE; current = current.parent()) {
            Optional<VariableSymbol> found = current.resolveLocalVariable(name);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private boolean isValueIdentifierInScope(String name, AnalysisContext context) {
        if (resolveNonModuleVariable(context.scope(), name).isPresent()) {
            return true;
        }
        if (context.currentType() != null && context.currentType().resolveField(name).isPresent()) {
            return true;
        }
        return model.moduleScope().resolveLocalVariable(name).isPresent()
                || !model.resolveImportedVariables(name).isEmpty();
    }

    private CompositeSemanticType extractCompositeOwner(SemanticType rawType) {
        return switch (rawType) {
            case CompositeSemanticType c -> c;
            case PointerSemanticType(SemanticType pointee) when pointee instanceof CompositeSemanticType c -> c;
            case ManagedRefSemanticType(SemanticType target) when target instanceof CompositeSemanticType c -> c;
            default -> null;
        };
    }

    private void requireBooleanCondition(Expression condition, AnalysisContext context, String construct) {
        SemanticType condType = visitExpression(condition, context.withExpectedType(PrimitiveType.BOOLEAN));
        if (!condType.isError() && !condType.isBoolean()) {
            model.diagnostics().error(
                    "E3025",
                    condition.pos(),
                    "Condition of '" + construct + "' must have type 'boolean' (got '" + condType.displayName() + "')."
            );
        }
    }

    private void checkAllocationSize(Position pos, SemanticType sizeType, BigInteger sizeLit) {
        if (sizeType.isError()) {
            return;
        }
        if (!sizeType.isInteger()) {
            model.diagnostics().error("E3056", pos, "Array allocation size must be an integer (got '" + sizeType.displayName() + "').");
        } else if (sizeLit != null && sizeLit.signum() < 0) {
            model.diagnostics().error("E3056", pos, "Array allocation size cannot be negative.");
        }
    }

    private void checkSliceBound(Position pos, SemanticType type, BigInteger lit, String boundName) {
        if (type.isError()) {
            return;
        }
        if (!type.isInteger()) {
            model.diagnostics().error("E3050", pos, "Slice " + boundName + " index must be an integer (got '" + type.displayName() + "').");
        } else if (lit != null && lit.signum() < 0) {
            model.diagnostics().error("E3051", pos, "Slice " + boundName + " index cannot be negative.");
        }
    }

    private SemanticType checkAdd(BinaryExpression expr, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        SemanticType result = checkAddTypes(expr.operator().pos(), left, leftLit, right, rightLit);
        if (result == StringSemanticType.INSTANCE) {
            Optional<String> foldedLeft = getConstantString(expr.left());
            Optional<String> foldedRight = getConstantString(expr.right());
            if (foldedLeft.isPresent() && foldedRight.isPresent()) {
                model.recordFoldedString(expr, foldedLeft.get() + foldedRight.get());
            }
        }
        return result;
    }

    private SemanticType checkAddTypes(Position opPos, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        if (left == StringSemanticType.INSTANCE && right == StringSemanticType.INSTANCE) {
            return StringSemanticType.INSTANCE;
        }
        if (left instanceof PointerSemanticType ptr && right.isInteger()) {
            if (!model.layout().isSized(ptr.pointee())) {
                model.diagnostics().error("E3016", opPos, "Cannot perform pointer arithmetic on '" + left.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            return ptr;
        }
        if (left.isInteger() && right instanceof PointerSemanticType ptr) {
            if (!model.layout().isSized(ptr.pointee())) {
                model.diagnostics().error("E3016", opPos, "Cannot perform pointer arithmetic on '" + right.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            return ptr;
        }
        Optional<PrimitiveType> common = resolveCommonNumericWithLiterals(left, leftLit, right, rightLit);
        if (common.isPresent()) {
            return common.get();
        }
        model.diagnostics().error(
                "E3026",
                opPos,
                "Operator '+' cannot be applied to '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkSub(BinaryExpression expr, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        return checkSubTypes(expr.operator().pos(), left, leftLit, right, rightLit);
    }

    private SemanticType checkSubTypes(Position opPos, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        if (left instanceof PointerSemanticType ptr && right.isInteger()) {
            if (!model.layout().isSized(ptr.pointee())) {
                model.diagnostics().error("E3016", opPos, "Cannot perform pointer arithmetic on '" + left.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            return ptr;
        }
        if (left instanceof PointerSemanticType lp && right instanceof PointerSemanticType rp && lp.equals(rp)) {
            if (!model.layout().isSized(lp.pointee())) {
                model.diagnostics().error("E3016", opPos, "Cannot subtract pointers to unsized type '" + lp.pointee().displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            return PrimitiveType.LONG;
        }
        Optional<PrimitiveType> common = resolveCommonNumericWithLiterals(left, leftLit, right, rightLit);
        if (common.isPresent()) {
            return common.get();
        }
        model.diagnostics().error(
                "E3026",
                opPos,
                "Operator '-' cannot be applied to '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkNumericBinary(BinaryExpression expr, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        return checkNumericTypes(expr.operator(), left, leftLit, right, rightLit);
    }

    private SemanticType checkNumericTypes(Token op, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        Optional<PrimitiveType> common = resolveCommonNumericWithLiterals(left, leftLit, right, rightLit);
        if (common.isPresent()) {
            return common.get();
        }
        model.diagnostics().error(
                "E3026",
                op.pos(),
                "Operator '" + op.lexeme() + "' cannot be applied to '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkBitwiseBinary(BinaryExpression expr, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        return checkBitwiseTypes(expr.operator(), left, leftLit, right, rightLit);
    }

    private SemanticType checkBitwiseTypes(Token op, SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        if (left.isInteger() && right.isInteger()) {
            Optional<PrimitiveType> common = resolveCommonNumericWithLiterals(left, leftLit, right, rightLit);
            if (common.isPresent()) {
                return common.get();
            }
        }
        model.diagnostics().error(
                "E3027",
                op.pos(),
                "Bitwise operator '" + op.lexeme() + "' cannot be applied to '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkShiftBinary(BinaryExpression expr, SemanticType left, SemanticType right) {
        return checkShiftTypes(expr.operator(), left, right);
    }

    private SemanticType checkShiftTypes(Token op, SemanticType left, SemanticType right) {
        if (left.isInteger() && right.isInteger()) {
            return left;
        }
        model.diagnostics().error(
                "E3028",
                op.pos(),
                "Shift operator '" + op.lexeme() + "' requires integer operands (got '"
                        + left.displayName() + "' and '" + right.displayName() + "')."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkNullCoalescing(Position pos, SemanticType left, SemanticType right) {
        if (!left.isNullable()) {
            model.diagnostics().error(
                    "E3029",
                    pos,
                    "Left-hand side of '??' must be nullable (pointer, managed reference, or function pointer)."
            );
            return ErrorType.INSTANCE;
        }
        if (left == NullType.INSTANCE) {
            return right;
        }
        if (right == NullType.INSTANCE) {
            return left;
        }
        if (TypeCompatibility.isAssignable(left, right, null, false)) {
            return left;
        }
        if (TypeCompatibility.isAssignable(right, left, null, false)) {
            return right;
        }
        model.diagnostics().error(
                "E3029",
                pos,
                "Incompatible operands for '??': '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private Optional<PrimitiveType> resolveCommonNumericWithLiterals(
            SemanticType left,
            BigInteger leftLit,
            SemanticType right,
            BigInteger rightLit
    ) {
        Optional<PrimitiveType> common = TypeCompatibility.commonNumericType(left, right);
        if (common.isPresent()) {
            return common;
        }
        if (left instanceof PrimitiveType lp && lp.isInteger()
                && right instanceof PrimitiveType rp && rp.isInteger()) {
            if (rightLit != null && lp.fitsIn(rightLit)) {
                return Optional.of(lp);
            }
            if (leftLit != null && rp.fitsIn(leftLit)) {
                return Optional.of(rp);
            }
        }
        return Optional.empty();
    }

    private boolean areEqualityCompatible(SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        if (left.isError() || right.isError()) {
            return true;
        }
        if (left.isVoid() || right.isVoid()) {
            return false;
        }
        if (left == NullType.INSTANCE) {
            return right.isNullable();
        }
        if (right == NullType.INSTANCE) {
            return left.isNullable();
        }
        if (left.isInteger() && right.isInteger()) {
            return true;
        }
        if (left.isNumeric() && right.isNumeric()) {
            return resolveCommonNumericWithLiterals(left, leftLit, right, rightLit).isPresent();
        }
        if (left.equals(right)) {
            return true;
        }
        if (left instanceof PointerSemanticType && right.equals(TypeCompatibility.VOID_POINTER_TYPE)) {
            return true;
        }
        return right instanceof PointerSemanticType && left.equals(TypeCompatibility.VOID_POINTER_TYPE);
    }

    private boolean areRelationalCompatible(SemanticType left, BigInteger leftLit, SemanticType right, BigInteger rightLit) {
        if (left.isInteger() && right.isInteger()) {
            return true;
        }
        if (left.isNumeric() && right.isNumeric()) {
            return resolveCommonNumericWithLiterals(left, leftLit, right, rightLit).isPresent();
        }
        if (left.isChar() && right.isChar()) {
            return true;
        }
        return left instanceof PointerSemanticType lp && right instanceof PointerSemanticType rp && lp.equals(rp);
    }

    private SemanticType unifyBranchTypes(
            Position pos,
            SemanticType left,
            BigInteger leftLit,
            SemanticType right,
            BigInteger rightLit
    ) {
        if (left.isError() || right.isError()) {
            return ErrorType.INSTANCE;
        }
        if (left.equals(right)) {
            return left;
        }
        if (left == NullType.INSTANCE && right.isNullable()) {
            return right;
        }
        if (right == NullType.INSTANCE && left.isNullable()) {
            return left;
        }
        Optional<PrimitiveType> commonNum = resolveCommonNumericWithLiterals(left, leftLit, right, rightLit);
        if (commonNum.isPresent()) {
            return commonNum.get();
        }
        if (left instanceof PointerSemanticType && right.equals(TypeCompatibility.VOID_POINTER_TYPE)) {
            return TypeCompatibility.VOID_POINTER_TYPE;
        }
        if (right instanceof PointerSemanticType && left.equals(TypeCompatibility.VOID_POINTER_TYPE)) {
            return TypeCompatibility.VOID_POINTER_TYPE;
        }
        model.diagnostics().error(
                "E3085",
                pos,
                "Incompatible branch types: '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private ResolvedMember resolveBuiltInMember(SemanticType baseType, String memberName, boolean autoDeref) {
        ResolvedMember specific = null;

        if (baseType instanceof SliceSemanticType(SemanticType elementType)) {
            specific = switch (memberName) {
                case "buffer" -> new ResolvedMember(
                        MemberKind.SLICE_BUFFER, "buffer", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT,
                        "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT,
                        "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()),
                        true,
                        true,
                        autoDeref
                );
                default -> null;
            };
        } else if (baseType == StringSemanticType.INSTANCE) {
            specific = switch (memberName) {
                case "length" -> new ResolvedMember(
                        MemberKind.STRING_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT,
                        "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT,
                        "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "cString" -> new ResolvedMember(
                        MemberKind.STRING_C_STRING,
                        "cString",
                        new FunctionSemanticType(TypeCompatibility.C_STRING_TYPE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "isNullTerminated" -> new ResolvedMember(
                        MemberKind.STRING_IS_NULL_TERMINATED,
                        "isNullTerminated",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "toCReady" -> new ResolvedMember(
                        MemberKind.STRING_TO_C_READY,
                        "toCReady",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                default -> null;
            };
        }

        if (specific != null) {
            return specific;
        }

        if (!baseType.isVoid() && baseType != NullType.INSTANCE && !baseType.isError()) {
            return switch (memberName) {
                case "equals" -> new ResolvedMember(
                        MemberKind.BUILTIN_EQUALS,
                        "equals",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(baseType)),
                        true,
                        true,
                        autoDeref
                );
                case "hashCode" -> new ResolvedMember(
                        MemberKind.BUILTIN_HASH_CODE,
                        "hashCode",
                        new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "toString" -> new ResolvedMember(
                        MemberKind.BUILTIN_TO_STRING,
                        "toString",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                default -> null;
            };
        }
        return null;
    }

    private SemanticType resolveAndRecordFunctionCall(
            CallExpression call,
            IdentifierExpression calleeId,
            List<FunctionSymbol> candidates,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
        }
        return resolveFunctionWithCallArgs(call, calleeId, candidates, callArgs, rawArgs, call);
    }

    private SemanticType resolveFunctionWithCallArgs(
            Expression recordOwner,
            IdentifierExpression calleeId,
            List<FunctionSymbol> candidates,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> argExprs,
            CallExpression callNodeForVarargs
    ) {
        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(candidates, callArgs);
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(calleeId, target);
                model.recordSymbol(recordOwner, target);
                model.recordExpressionType(calleeId, target.signature());

                if (target.isVariadic() && callNodeForVarargs != null) {
                    recordVariadicMetadata(callNodeForVarargs, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        calleeId.pos(),
                        "Ambiguous call to '" + calleeId.token().lexeme() + "' matching: "
                                + formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        calleeId.pos(),
                        "No matching overload for '" + calleeId.token().lexeme() + "("
                                + formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private void recordVariadicMetadata(
            CallExpression call,
            FunctionSymbol target,
            List<OverloadResolver.CallArgument> callArgs
    ) {
        FunctionSemanticType sig = target.signature();
        int fixedCount = sig.minArity();

        if (target.isExtern()) {
            List<SemanticType> promoted = new ArrayList<>(callArgs.size());
            for (int i = 0; i < callArgs.size(); i++) {
                if (i < fixedCount) {
                    promoted.add(sig.parameterTypes().get(i));
                } else {
                    promoted.add(TypeCompatibility.promoteCVariadicArgument(callArgs.get(i).type()));
                }
            }
            model.recordCVariadicCall(call, new CVariadicCallInfo(target, promoted));
            return;
        }

        SemanticType elemType = sig.variadicElementType();
        boolean passSliceDirectly = callArgs.size() == sig.parameterTypes().size()
                && callArgs.getLast().type().equals(new SliceSemanticType(elemType));
        model.recordMarVariadicCall(call, new MarVariadicCallInfo(target, fixedCount, elemType, passSliceDirectly));
    }

    private SemanticType checkCallableValueCall(
            SemanticType calleeType,
            List<Expression> rawArgs,
            Position calleePos,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
        }
        return checkCallableValueWithArgs(calleeType, callArgs, calleePos);
    }

    private SemanticType checkCallableValueWithArgs(
            SemanticType calleeType,
            List<OverloadResolver.CallArgument> callArgs,
            Position calleePos
    ) {
        if (calleeType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (!(calleeType instanceof FunctionSemanticType fnType)) {
            model.diagnostics().error("E3074", calleePos, "Type '" + calleeType.displayName() + "' is not callable.");
            return ErrorType.INSTANCE;
        }

        List<SemanticType> params = fnType.parameterTypes();
        if (callArgs.size() != params.size()) {
            model.diagnostics().error(
                    "E3075",
                    calleePos,
                    "Expected " + params.size() + " argument(s) for '" + fnType.displayName() + "', got " + callArgs.size() + "."
            );
            return fnType.returnType();
        }

        for (int i = 0; i < params.size(); i++) {
            OverloadResolver.CallArgument arg = callArgs.get(i);
            if (!TypeCompatibility.isAssignable(params.get(i), arg.type(), arg.intLiteralValue(), false)) {
                model.diagnostics().error(
                        "E3076",
                        calleePos,
                        "Argument " + (i + 1) + " of type '" + arg.type().displayName()
                                + "' is not assignable to parameter type '" + params.get(i).displayName() + "'."
                );
            }
        }
        return fnType.returnType();
    }

    private FunctionSymbol selectFunctionValue(
            List<FunctionSymbol> candidates,
            SemanticType expectedType,
            Position pos,
            String name
    ) {
        if (expectedType instanceof FunctionSemanticType expectedFn) {
            List<FunctionSymbol> exact = candidates.stream()
                    .filter(c -> c.signature().equals(expectedFn))
                    .toList();
            if (exact.size() == 1) {
                return exact.getFirst();
            }
            if (exact.isEmpty()) {
                model.diagnostics().error(
                        "E3072",
                        pos,
                        "No overload of '" + name + "' matches expected function type '" + expectedFn.displayName() + "'."
                );
                return null;
            }
        }

        if (candidates.size() == 1) {
            return candidates.getFirst();
        }

        model.diagnostics().error(
                "E3071",
                pos,
                "Overloaded function reference '" + name + "' is ambiguous; specify an explicit function type."
        );
        return null;
    }

    private void visitArguments(List<Expression> args, AnalysisContext context) {
        for (Expression arg : args) {
            visitExpression(arg, context.withoutCalleeAndExpectedType());
        }
    }

    private boolean isModifiableLValue(Expression expr, AnalysisContext context) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> !v.isConst();
                        case FieldSymbol f -> !f.isConst();
                        default -> false;
                    })
                    .orElse(false);
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty()
                    && model.getExpressionType(idx.target())
                    .map(t -> t instanceof SliceSemanticType
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> t instanceof ManagedRefSemanticType
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                            .orElse(false);
            case MemberAccessExpression mem -> model.getResolvedMember(mem)
                    .map(m -> {
                        if (m.readOnly()) {
                            return false;
                        }
                        if (m.kind() == MemberKind.STATIC_FIELD || m.kind() == MemberKind.MODULE_VARIABLE) {
                            return true;
                        }
                        return m.autoDereferenced() || isModifiableLValue(mem.object(), context);
                    })
                    .orElse(false);
            default -> false;
        };
    }

    private boolean isAddressableLValue(Expression expr, AnalysisContext context, boolean forbidConst) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> !forbidConst || !v.isConst();
                        case FieldSymbol f -> !forbidConst || !f.isConst();
                        default -> false;
                    })
                    .orElse(false);
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty()
                    && model.getExpressionType(idx.target())
                    .map(t -> t instanceof SliceSemanticType
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> t instanceof ManagedRefSemanticType
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                            .orElse(false);
            case MemberAccessExpression mem -> model.getResolvedMember(mem)
                    .map(m -> {
                        if (forbidConst && m.readOnly()) {
                            return false;
                        }
                        if (m.kind() == MemberKind.STATIC_FIELD || m.kind() == MemberKind.MODULE_VARIABLE) {
                            return true;
                        }
                        return m.autoDereferenced() || isAddressableLValue(mem.object(), context, forbidConst);
                    })
                    .orElse(false);
            default -> false;
        };
    }

    private BigInteger extractIntLiteralValue(Expression expr) {
        if (expr instanceof LiteralExpression lit
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.IntLiteral(BigInteger value1)) {
            return value1;
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand) && operand instanceof LiteralExpression lit
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.IntLiteral(BigInteger value)) {
            if (operator.type() == TokenType.DASH) {
                return value.negate();
            }
            if (operator.type() == TokenType.PLUS) {
                return value;
            }
        }
        return null;
    }

    private Optional<String> getConstantString(Expression expr) {
        if (expr instanceof LiteralExpression lit
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.StringLiteral(
                DecodedLiteral.StringPrefix prefix, String value
        )
                && prefix != DecodedLiteral.StringPrefix.C) {
            return Optional.of(value);
        }
        if (expr instanceof BinaryExpression bin) {
            return model.getFoldedString(bin);
        }
        return Optional.empty();
    }

    private boolean isLoopStatement(Statement stmt) {
        return switch (stmt) {
            case WhileStatement _, DoWhileStatement _, ForStatement _ -> true;
            case LabeledStatement labeled -> isLoopStatement(labeled.statement());
            default -> false;
        };
    }

    private String formatSignatures(List<FunctionSymbol> candidates) {
        return String.join(", ", candidates.stream().map(c -> c.signature().displayName()).toList());
    }

    private String formatArgumentTypes(List<OverloadResolver.CallArgument> args) {
        return String.join(", ", args.stream().map(a -> a.type().displayName()).toList());
    }

    private SemanticType resolveModuleMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression modId,
            SemanticModel targetModel,
            AnalysisContext context
    ) {
        model.recordExpressionType(modId, ErrorType.INSTANCE);

        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on module '" + modId.token().lexeme() + "'."
            );
            return ErrorType.INSTANCE;
        }

        String memberName = expr.identifier().lexeme();
        ModuleId ownerMod = targetModel.moduleId();
        ModuleId consumerMod = model.moduleId();
        boolean sawInaccessible = false;

        Optional<VariableSymbol> varOpt = targetModel.moduleScope().resolveLocalVariable(memberName);
        if (varOpt.isPresent()) {
            VariableSymbol varSym = varOpt.get();
            if (ImportBinder.isVisibleTo(varSym, ownerMod, consumerMod)) {
                model.registerExternalSymbol(varSym, ownerMod);
                model.recordSymbol(expr, varSym);
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_VARIABLE, memberName, varSym.type(), false, varSym.isConst(), false
                ));
                return varSym.type();
            }
            sawInaccessible = true;
        }

        List<FunctionSymbol> allFuncs = targetModel.moduleScope().resolveLocalFunctions(memberName).stream()
                .filter(f -> !"main".equals(f.name()))
                .toList();
        if (!allFuncs.isEmpty()) {
            List<FunctionSymbol> visible = allFuncs.stream()
                    .filter(f -> ImportBinder.isVisibleTo(f, ownerMod, consumerMod))
                    .toList();
            if (!visible.isEmpty()) {
                for (FunctionSymbol fn : visible) {
                    model.registerExternalSymbol(fn, ownerMod);
                }
                if (context.isExpectingCallee()) {
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, visible.getFirst().signature(), true, true, false
                    ));
                    return visible.getFirst().signature();
                }
                FunctionSymbol selected = selectFunctionValue(visible, context.expectedType(), expr.identifier().pos(), memberName);
                if (selected != null) {
                    model.recordSymbol(expr, selected);
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, selected.signature(), true, true, false
                    ));
                    return selected.signature();
                }
                return ErrorType.INSTANCE;
            }
            sawInaccessible = true;
        }

        Optional<TypeSymbol> typeOpt = targetModel.moduleScope().resolveLocalType(memberName);
        if (typeOpt.isPresent()) {
            TypeSymbol typeSym = typeOpt.get();
            if (ImportBinder.isVisibleTo(typeSym, ownerMod, consumerMod)) {
                model.registerExternalSymbol(typeSym, ownerMod);
                model.importTypeMetadata(typeSym.type(), targetModel);
                model.recordSymbol(expr, typeSym);
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_TYPE, memberName, typeSym.type(), false, true, false
                ));
                return typeSym.type();
            }
            sawInaccessible = true;
        }

        if (sawInaccessible) {
            model.diagnostics().error(
                    "E2103",
                    expr.identifier().pos(),
                    "Symbol '" + memberName + "' in module '" + ownerMod.qualifiedName()
                            + "' is not accessible from '" + consumerMod.qualifiedName() + "'."
            );
        } else {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Module '" + ownerMod.qualifiedName() + "' has no member named '" + memberName + "'."
            );
        }
        return ErrorType.INSTANCE;
    }

    private SemanticType resolveModuleFunctionCall(
            CallExpression call,
            MemberAccessExpression mem,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        IdentifierExpression modId = (IdentifierExpression) mem.object();
        SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
        String fnName = mem.identifier().lexeme();
        List<FunctionSymbol> visible = targetModel.moduleScope().resolveLocalFunctions(fnName).stream()
                .filter(f -> !"main".equals(f.name()) && ImportBinder.isVisibleTo(f, targetModel.moduleId(), model.moduleId()))
                .toList();

        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg)));
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(visible, callArgs);
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                model.registerExternalSymbol(target, targetModel.moduleId());
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to '" + modId.token().lexeme() + "." + fnName + "' matching: "
                                + formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        mem.identifier().pos(),
                        "No matching overload for '" + modId.token().lexeme() + "." + fnName + "("
                                + formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private Optional<TypeSymbol> resolveTypeSymbol(String name, Position pos, AnalysisContext context) {
        Optional<TypeSymbol> local = context.scope().resolveType(name);
        if (local.isPresent()) {
            return local;
        }
        List<TypeSymbol> imported = model.resolveImportedTypes(name);
        if (imported.size() == 1) {
            return Optional.of(imported.getFirst());
        }
        if (imported.size() > 1) {
            reportAmbiguousImport(pos, name, imported);
        }
        return Optional.empty();
    }

    private boolean spansMultipleModules(List<? extends Symbol> symbols) {
        if (symbols.size() <= 1) {
            return false;
        }
        ModuleId first = model.getOwnerModule(symbols.getFirst());
        for (int i = 1; i < symbols.size(); i++) {
            if (!model.getOwnerModule(symbols.get(i)).equals(first)) {
                return true;
            }
        }
        return false;
    }

    private void reportAmbiguousImport(Position pos, String name, List<? extends Symbol> candidates) {
        List<String> modules = candidates.stream()
                .map(s -> model.getOwnerModule(s).qualifiedName())
                .distinct()
                .toList();
        model.diagnostics().error(
                "E3077",
                pos,
                "Ambiguous reference to '" + name + "' imported from modules "
                        + String.join(", ", modules) + "; qualify with module name or alias."
        );
    }
}