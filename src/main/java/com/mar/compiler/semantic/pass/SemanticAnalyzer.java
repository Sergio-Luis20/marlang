package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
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

        // Primeiro analisa variáveis globais para que 'var' globais estejam disponíveis nas funções.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof VariableDeclarationStatement varDecl) {
                varDecl.accept(this, moduleContext);
            }
        }

        // Depois analisa os corpos das funções declaradas.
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
        List<Parameter> rawParams = stmt.parameters();
        List<SemanticType> resolvedParamTypes = fnSym.signature().parameterTypes();

        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            SemanticType declaredType = resolvedParamTypes.get(i);
            // Em funções Mar (não-extern), parâmetro variádico 'T... args' vira slice 'T[]' no corpo.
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
            functionScope.declareVariable(paramSym);
            model.recordParameterDeclaration(param, paramSym);
        }

        AnalysisContext fnContext = context.forFunction(functionScope, fnSym);
        for (Statement bodyStmt : stmt.body().statements()) {
            visitStatement(bodyStmt, fnContext);
        }
        return PrimitiveType.VOID;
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

        Optional<VariableSymbol> varOpt = context.scope().resolveVariable(name);
        if (varOpt.isPresent()) {
            VariableSymbol sym = varOpt.get();
            model.recordSymbol(identifierExpression, sym);
            return sym.type();
        }

        List<FunctionSymbol> funcs = context.scope().resolveFunctions(name);
        if (!funcs.isEmpty()) {
            FunctionSymbol selected = selectFunctionValue(funcs, context.expectedType(), token.pos(), name);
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

        // Permite literais negativos no limite mínimo assinado (ex.: -9223372036854775808).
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
        SemanticType rawObjectType = visitExpression(expr.object(), context.withoutCalleeAndExpectedType());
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

    @Override
    public SemanticType visitCallExpression(CallExpression call, AnalysisContext context) {
        Expression callee = call.callee();
        List<Expression> rawArgs = call.arguments();

        if (callee instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();
            Optional<VariableSymbol> varOpt = context.scope().resolveVariable(name);

            if (varOpt.isPresent()) {
                VariableSymbol sym = varOpt.get();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
            if (candidates.isEmpty()) {
                model.diagnostics().error("E3073", idExpr.pos(), "Undefined function or variable '" + name + "'.");
                visitArguments(rawArgs, context);
                return ErrorType.INSTANCE;
            }

            return resolveAndRecordFunctionCall(call, idExpr, candidates, rawArgs, context);
        }

        SemanticType calleeType = visitExpression(callee, context.withExpectingCallee(true));
        if (callee instanceof MemberAccessExpression mem) {
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent() && maybeMember.get().isMethod()) {
                ResolvedMember member = maybeMember.get();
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
        }

        return checkCallableValueCall(calleeType, rawArgs, callee.pos(), context);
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
        visitArguments(expr.arguments(), context);

        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (targetType.isVoid()) {
            model.diagnostics().error("E3057", expr.targetType().pos(), "Cannot allocate 'void' with 'new'.");
            return ErrorType.INSTANCE;
        }

        model.diagnostics().error(
                "E3058",
                expr.pos(),
                "Object allocation with 'new " + targetType.displayName() + "(...)' requires a declared struct or class type."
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

    // ==================== Helpers ====================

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
                case "ptr" -> new ResolvedMember(
                        MemberKind.SLICE_PTR, "ptr", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                default -> null;
            };
        } else if (baseType == StringSemanticType.INSTANCE) {
            specific = switch (memberName) {
                case "length" -> new ResolvedMember(
                        MemberKind.STRING_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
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
            case IdentifierExpression id -> context.scope().resolveVariable(id.token().lexeme())
                    .map(v -> !v.isConst())
                    .orElse(false);
            case IndexExpression idx -> model.getExpressionType(idx.target())
                    .map(t -> t instanceof SliceSemanticType
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> t instanceof ManagedRefSemanticType
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                            .orElse(false);
            case MemberAccessExpression mem -> model.getResolvedMember(mem)
                    .map(m -> !m.readOnly())
                    .orElse(false);
            default -> false;
        };
    }

    private boolean isAddressableLValue(Expression expr, AnalysisContext context, boolean forbidConst) {
        return switch (expr) {
            case IdentifierExpression id -> context.scope().resolveVariable(id.token().lexeme())
                    .map(v -> !forbidConst || !v.isConst())
                    .orElse(false);
            case IndexExpression idx -> model.getExpressionType(idx.target())
                    .map(t -> t instanceof SliceSemanticType
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> t instanceof ManagedRefSemanticType
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid()))
                            .orElse(false);
            case MemberAccessExpression mem -> model.getResolvedMember(mem)
                    .map(m -> !m.readOnly())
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

}