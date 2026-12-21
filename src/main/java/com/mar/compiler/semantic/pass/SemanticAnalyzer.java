package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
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

    private enum AnnotationTarget {
        TYPE,
        ANNOTATION_TYPE,
        ENUM_VARIANT,
        FIELD,
        PROPERTY,
        PROPERTY_ACCESSOR,
        METHOD,
        CONSTRUCTOR,
        PARAMETER,
        FUNCTION,
        GLOBAL_VARIABLE,
        LOCAL_VARIABLE
    }

    private static final Object THIS_RECEIVER_KEY = new Object();

    private record HasSetKey(Object receiver, String name) {
    }

    private record FlowBindings(
            Map<String, VariableSymbol> whenTrue,
            Map<String, VariableSymbol> whenFalse,
            Map<HasSetKey, HasSetBinding> hasSetWhenTrue,
            Map<HasSetKey, HasSetBinding> hasSetWhenFalse
    ) {
        static final FlowBindings EMPTY = new FlowBindings(Map.of(), Map.of(), Map.of(), Map.of());

        FlowBindings(Map<String, VariableSymbol> whenTrue, Map<String, VariableSymbol> whenFalse) {
            this(whenTrue, whenFalse, Map.of(), Map.of());
        }

        boolean isEmpty() {
            return whenTrue.isEmpty() && whenFalse.isEmpty()
                    && hasSetWhenTrue.isEmpty() && hasSetWhenFalse.isEmpty();
        }

        FlowBindings flip() {
            return new FlowBindings(whenFalse, whenTrue, hasSetWhenFalse, hasSetWhenTrue);
        }

        Map<String, VariableSymbol> unconditional() {
            return intersectMap(whenTrue, whenFalse);
        }

        Map<HasSetKey, HasSetBinding> unconditionalHasSet() {
            return intersectMap(hasSetWhenTrue, hasSetWhenFalse);
        }

        static FlowBindings unconditionalOf(Map<String, VariableSymbol> map, Map<HasSetKey, HasSetBinding> hsMap) {
            if (map.isEmpty() && hsMap.isEmpty()) {
                return EMPTY;
            }
            Map<String, VariableSymbol> vCopy = map.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(map));
            Map<HasSetKey, HasSetBinding> hCopy = hsMap.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(hsMap));
            return new FlowBindings(vCopy, vCopy, hCopy, hCopy);
        }

        static <K, V> Map<K, V> unionMap(Map<K, V> a, Map<K, V> b) {
            if (a.isEmpty()) return b;
            if (b.isEmpty()) return a;
            Map<K, V> out = new LinkedHashMap<>(a);
            out.putAll(b);
            return Collections.unmodifiableMap(out);
        }

        static <K, V> Map<K, V> intersectMap(Map<K, V> a, Map<K, V> b) {
            if (a.isEmpty() || b.isEmpty()) return Map.of();
            Map<K, V> out = new LinkedHashMap<>();
            for (var entry : a.entrySet()) {
                if (b.get(entry.getKey()) == entry.getValue()) {
                    out.put(entry.getKey(), entry.getValue());
                }
            }
            return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
        }
    }

    private final SemanticModel model;
    private final TypeResolver typeResolver;
    private final Map<Expression, FlowBindings> expressionFlows = new IdentityHashMap<>();
    private final Map<Scope, Map<HasSetKey, HasSetBinding>> scopeHasSetBindings = new IdentityHashMap<>();

    public SemanticAnalyzer(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
    }

    public void analyze(List<Statement> topLevelDeclarations) {
        AnalysisContext moduleContext = AnalysisContext.forModule(model.moduleScope());

        // 1. Analisa declarações de annotations primeiro para registrar seus campos com valor padrão.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof AnnotationDeclarationStatement annoDecl) {
                annoDecl.accept(this, moduleContext);
            }
        }

        // 2. Analisa variáveis globais para que 'var' globais estejam disponíveis nas funções e tipos.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof VariableDeclarationStatement varDecl) {
                varDecl.accept(this, moduleContext);
            }
        }

        // 3. Analisa structs, unions, classes, interfaces e enums concretos (pula templates genéricos).
        for (Statement stmt : topLevelDeclarations) {
            if ((stmt instanceof StructDeclarationStatement s && !s.isGeneric())
                    || (stmt instanceof UnionDeclarationStatement u && !u.isGeneric())
                    || (stmt instanceof ClassDeclarationStatement c && !c.isGeneric())
                    || (stmt instanceof InterfaceDeclarationStatement i && !i.isGeneric())
                    || stmt instanceof EnumDeclarationStatement
                    || stmt instanceof DummyDeclarationStatement) {
                stmt.accept(this, moduleContext);
            }
        }

        // 4. Analisa os corpos das funções livres concretas (pula genéricas / com wildcards).
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof FunctionDeclarationStatement fn && !fn.isGeneric() && model.getSymbol(fn).isPresent()) {
                fn.accept(this, moduleContext);
            }
        }

        // 5. Worklist de monomorfização: analisa especializações de tipos e funções geradas sob demanda.
        while (model.hasPendingSpecializations()) {
            for (GenericSpecialization.TypeSpecialization spec : model.drainPendingTypeSpecializations()) {
                AnalysisContext specCtx = moduleContext.withTypeBindings(spec.bindings());
                spec.clonedAst().accept(this, specCtx);
            }
            for (GenericSpecialization.FunctionSpecialization spec : model.drainPendingFunctionSpecializations()) {
                AnalysisContext specCtx = moduleContext.withTypeBindings(spec.bindings());
                if (spec.template().isMemberMethod()) {
                    specCtx = specCtx.forType(model.moduleScope(), spec.template().ownerType())
                            .withTypeBindings(spec.bindings());
                }
                spec.clonedAst().accept(this, specCtx);
            }
        }
    }

    private TypeResolver resolver(AnalysisContext context) {
        return typeResolver.withBindings(context.typeBindings());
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
        return resolver(context).resolve(simpleType);
    }

    @Override
    public SemanticType visitParameterizedType(ParameterizedType parameterizedType, AnalysisContext context) {
        return resolver(context).resolve(parameterizedType);
    }

    @Override
    public SemanticType visitPointerType(PointerType pointerType, AnalysisContext context) {
        return resolver(context).resolve(pointerType);
    }

    @Override
    public SemanticType visitArrayType(ArrayType arrayType, AnalysisContext context) {
        return resolver(context).resolve(arrayType);
    }

    @Override
    public SemanticType visitFunctionType(FunctionType functionType, AnalysisContext context) {
        return resolver(context).resolve(functionType);
    }

    @Override
    public SemanticType visitManagedReferenceType(ManagedReferenceType managedReferenceType, AnalysisContext context) {
        return resolver(context).resolve(managedReferenceType);
    }

    @Override
    public SemanticType visitWildcardType(WildcardType wildcardType, AnalysisContext context) {
        return resolver(context).resolve(wildcardType);
    }

    // ==================== Composite & Annotation Type Declarations ====================

    @Override
    public SemanticType visitStructDeclarationStatement(StructDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitUnionDeclarationStatement(UnionDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitClassDeclarationStatement(ClassDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isPresent() && maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner)) {
            if (owner.superClass().isPresent() && owner.constructors().isEmpty()) {
                checkImplicitSuperNoArgConstructor(owner, owner.superClass().get(), stmt.name().pos(), null, context);
            }
        }
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitInterfaceDeclarationStatement(InterfaceDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        analyzeCompositeDeclaration(stmt, stmt.members(), context);
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitEnumDeclarationStatement(EnumDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }

        // Analisa campos, construtores e métodos do corpo do enum.
        analyzeCompositeDeclaration(stmt, stmt.members(), context);

        // Analisa anotações, valores explícitos, argumentos de construtor e corpos das variantes.
        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        for (EnumVariant variant : stmt.variants()) {
            validateAnnotations(variant.annotations(), AnnotationTarget.ENUM_VARIANT, typeCtx);

            if (variant.explicitValue() != null) {
                visitExpression(variant.explicitValue(), typeCtx.withExpectedType(owner.enumBackingType()));
            }

            List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(variant.arguments().size());
            for (Expression arg : variant.arguments()) {
                SemanticType argType = visitExpression(arg, typeCtx.withoutCalleeAndExpectedType());
                callArgs.add(buildCallArgument(arg, argType));
            }

            List<FunctionSymbol> ctors = owner.constructors();
            if (ctors.isEmpty()) {
                if (!callArgs.isEmpty()) {
                    model.diagnostics().error(
                            "E3072",
                            variant.pos(),
                            "Enum '" + owner.name() + "' has no constructor matching (" + formatArgumentTypes(callArgs) + ")."
                    );
                }
            } else {
                OverloadResolver.ResolutionResult res = OverloadResolver.resolve(ctors, callArgs);
                switch (res) {
                    case OverloadResolver.Resolved resolved -> {
                        model.recordVariantConstructor(variant, resolved.function());
                        adaptCallFloatArguments(variant.arguments(), resolved.function().signature());
                    }
                    case OverloadResolver.Ambiguous ambiguous -> model.diagnostics().error(
                            "E3071",
                            variant.pos(),
                            "Ambiguous constructor call for enum variant '" + variant.name().lexeme()
                                    + "' in '" + owner.name() + "': " + formatSignatures(ambiguous.candidates()) + "."
                    );
                    case OverloadResolver.NoMatch noMatch -> model.diagnostics().error(
                            "E3072",
                            variant.pos(),
                            "No matching constructor for enum variant '" + variant.name().lexeme()
                                    + "(" + formatArgumentTypes(callArgs) + ")' in '" + owner.name()
                                    + "'. Candidates: " + formatSignatures(noMatch.candidates()) + "."
                    );
                }
            }

            CompositeSemanticType.EnumVariantInfo variantInfo =
                    owner.resolveEnumVariant(variant.name().lexeme()).orElse(null);
            AnalysisContext variantCtx = variantInfo != null ? typeCtx.withEnumVariant(variantInfo) : typeCtx;

            for (Statement vm : variant.members()) {
                if (vm instanceof VariableDeclarationStatement fieldDecl) {
                    validateAnnotations(fieldDecl.annotations(), AnnotationTarget.FIELD, variantCtx);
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
                        SemanticType fieldType = field.type();
                        SemanticType initType = visitExpression(init, variantCtx.withExpectedType(fieldType));
                        BigInteger litVal = extractIntLiteralValue(init);
                        DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(init);
                        if (initType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                            model.markZeroInitialized(init);
                        } else if (!TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                            model.diagnostics().error(
                                    "E3048",
                                    init.pos(),
                                    "Cannot initialize field '" + field.name() + "' of type '" + fieldType.displayName()
                                            + "' with value of type '" + initType.displayName() + "'."
                            );
                        } else {
                            adaptFloatLiteralIfUntyped(init, fieldType);
                        }
                    }
                }
            }

            for (Statement vm : variant.members()) {
                if (vm instanceof FunctionDeclarationStatement methodDecl) {
                    methodDecl.accept(this, variantCtx);
                }
            }
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitDummyDeclarationStatement(DummyDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotations(stmt.annotations(), AnnotationTarget.TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }
        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        for (VariableDeclarationStatement fieldDecl : stmt.fields()) {
            validateAnnotations(fieldDecl.annotations(), AnnotationTarget.FIELD, typeCtx);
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
                SemanticType fieldType = field.type();
                SemanticType initType = visitExpression(init, typeCtx.withExpectedType(fieldType));
                BigInteger litVal = extractIntLiteralValue(init);
                DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(init);
                if (initType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                    model.markZeroInitialized(init);
                } else if (!TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            init.pos(),
                            "Cannot initialize dummy field '" + field.name() + "' of type '" + fieldType.displayName()
                                    + "' with value of type '" + initType.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(init, fieldType);
                }
            }
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitAnnotationDeclarationStatement(AnnotationDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotations(stmt.annotations(), AnnotationTarget.ANNOTATION_TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }

        AnalysisContext annoCtx = context.forType(model.moduleScope(), owner);
        for (VariableDeclarationStatement fieldDecl : stmt.fields()) {
            validateAnnotations(fieldDecl.annotations(), AnnotationTarget.FIELD, annoCtx);
            for (VariableDeclarator declarator : fieldDecl.declarators()) {
                Optional<FieldSymbol> fieldOpt = model.getFieldDeclaration(declarator);
                if (fieldOpt.isEmpty()) {
                    continue;
                }
                FieldSymbol field = fieldOpt.get();
                Expression init = declarator.initializer();
                if (init == null) {
                    continue;
                }
                SemanticType fieldType = field.type();
                SemanticType initType = visitExpression(init, annoCtx.withExpectedType(fieldType));
                if (!isCompileTimeConstant(init)) {
                    model.diagnostics().error(
                            "E2057",
                            init.pos(),
                            "Default value for annotation field '" + field.name() + "' must be a compile-time constant."
                    );
                } else if (!TypeCompatibility.isAssignable(fieldType, initType, extractIntLiteralValue(init), extractFloatLiteral(init), false)) {
                    model.diagnostics().error(
                            "E3048",
                            init.pos(),
                            "Cannot initialize annotation field '" + field.name() + "' of type '" + fieldType.displayName()
                                    + "' with value of type '" + initType.displayName() + "'."
                    );
                }
                model.markFieldHasDefault(field);
            }
        }
        return PrimitiveType.VOID;
    }

    private void analyzeCompositeDeclaration(Statement declNode, List<Statement> members, AnalysisContext context) {
        Optional<Symbol> maybeSym = model.getSymbol(declNode);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return;
        }

        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        int unionInstanceInits = 0;

        // Primeiro valida inicializadores de campos e properties (estáticos e de instância) e suas annotations.
        for (Statement member : members) {
            if (member instanceof PropertyDeclarationStatement propDecl) {
                validateAnnotations(propDecl.annotations(), AnnotationTarget.PROPERTY, typeCtx);
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getPropertyDeclaration(propDecl);
                if (propOpt.isPresent() && propDecl.initializer() != null && propOpt.get().hasBackingField()) {
                    CompositeSemanticType.PropertyInfo prop = propOpt.get();
                    Expression init = propDecl.initializer();
                    SemanticType propType = prop.type();
                    AnalysisContext initCtx = prop.isStatic()
                            ? typeCtx.withExpectedType(propType)
                            : context.forMemberFunction(model.moduleScope(), null, owner, true).withExpectedType(propType);
                    SemanticType initType = visitExpression(init, initCtx);
                    BigInteger litVal = extractIntLiteralValue(init);
                    DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(init);
                    if (initType == NullType.INSTANCE && TypeCompatibility.isAssignable(propType, initType, litVal, floatLit, true)) {
                        model.markZeroInitialized(init);
                    } else if (!TypeCompatibility.isAssignable(propType, initType, litVal, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                init.pos(),
                                "Cannot initialize property '" + prop.name() + "' of type '" + propType.displayName()
                                        + "' with value of type '" + initType.displayName() + "'."
                        );
                    } else {
                        adaptFloatLiteralIfUntyped(init, propType);
                    }
                }
            } else if (member instanceof VariableDeclarationStatement fieldDecl) {
                validateAnnotations(fieldDecl.annotations(), AnnotationTarget.FIELD, typeCtx);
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
                    AnalysisContext initCtx = field.isStatic()
                            ? typeCtx.withExpectedType(fieldType)
                            : context.forMemberFunction(model.moduleScope(), null, owner, true).withExpectedType(fieldType);
                    SemanticType initType = visitExpression(init, initCtx);
                    BigInteger litVal = extractIntLiteralValue(init);
                    DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(init);
                    if (initType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                        model.markZeroInitialized(init);
                    } else if (!TypeCompatibility.isAssignable(fieldType, initType, litVal, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                init.pos(),
                                "Cannot initialize field '" + field.name() + "' of type '" + fieldType.displayName()
                                        + "' with value of type '" + initType.displayName() + "'."
                        );
                    } else {
                        adaptFloatLiteralIfUntyped(init, fieldType);
                    }
                }
            }
        }

        // Depois analisa construtores, métodos e properties.
        for (Statement member : members) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                ctor.accept(this, typeCtx);
            } else if (member instanceof FunctionDeclarationStatement method) {
                method.accept(this, typeCtx);
            } else if (member instanceof PropertyDeclarationStatement prop) {
                prop.accept(this, typeCtx);
            }
        }
    }

    @Override
    public SemanticType visitConstructorDeclarationStatement(ConstructorDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotations(stmt.annotations(), AnnotationTarget.CONSTRUCTOR, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof FunctionSymbol ctorSym)) {
            return PrimitiveType.VOID;
        }
        CompositeSemanticType owner = model.getMemberOwner(ctorSym).orElse(context.currentType());
        if (owner == null) {
            return PrimitiveType.VOID;
        }

        Scope ctorScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
        declareParametersIntoScope(stmt.parameters(), ctorSym.signature().parameterTypes(), ctorScope, context);

        AnalysisContext ctorCtx = context.forMemberFunction(ctorScope, ctorSym, owner, true);
        List<Statement> stmts = stmt.body().statements();

        int startIdx = 0;
        boolean hasExplicitSuperCall = false;
        if (!stmts.isEmpty()
                && stmts.getFirst() instanceof ExpressionStatement(Expression expr)
                && expr instanceof CallExpression superCall
                && superCall.callee() instanceof SuperExpression superExpr) {
            hasExplicitSuperCall = true;
            analyzeSuperConstructorCall(superCall, superExpr, owner, ctorCtx);
            model.recordExpressionType(superCall, PrimitiveType.VOID);
            startIdx = 1;
        }

        if (!hasExplicitSuperCall && owner.isClass() && owner.superClass().isPresent()) {
            checkImplicitSuperNoArgConstructor(owner, owner.superClass().get(), stmt.name().pos(), stmt, ctorCtx);
        }

        for (int i = startIdx; i < stmts.size(); i++) {
            visitStatement(stmts.get(i), ctorCtx);
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitPropertyDeclarationStatement(PropertyDeclarationStatement stmt, AnalysisContext context) {
        Optional<CompositeSemanticType.PropertyInfo> infoOpt = model.getPropertyDeclaration(stmt);
        if (infoOpt.isEmpty()) {
            return PrimitiveType.VOID;
        }
        CompositeSemanticType.PropertyInfo info = infoOpt.get();
        CompositeSemanticType owner = info.owner();

        for (PropertyAccessor acc : stmt.accessors()) {
            validateAnnotations(acc.annotations(), AnnotationTarget.PROPERTY_ACCESSOR, context);
            if (!acc.hasBody()) {
                continue;
            }
            if (acc.isGetter()) {
                Scope getterScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
                FunctionSymbol getterSym = info.getter().orElse(null);
                AnalysisContext getCtx = context
                        .forMemberFunction(getterScope, getterSym, owner, !info.isStatic())
                        .withProperty(info);

                if (acc.expressionBody() != null) {
                    SemanticType exprType = visitExpression(acc.expressionBody(), getCtx.withExpectedType(info.type()));
                    if (!info.type().isError()
                            && !TypeCompatibility.isAssignable(info.type(), exprType, extractIntLiteralValue(acc.expressionBody()), extractFloatLiteral(acc.expressionBody()), false)) {
                        model.diagnostics().error(
                                "E3094",
                                acc.expressionBody().pos(),
                                "Getter for property '" + info.name() + "' cannot return value of type '"
                                        + exprType.displayName() + "' (expected '" + info.type().displayName() + "')."
                        );
                    } else {
                        adaptFloatLiteralIfUntyped(acc.expressionBody(), info.type());
                    }
                } else if (acc.blockBody() != null) {
                    for (Statement s : acc.blockBody().statements()) {
                        visitStatement(s, getCtx);
                    }
                }
            } else {
                Scope setterScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
                VariableSymbol valueSym = new VariableSymbol(
                        "value", info.type(), Set.of(), acc.pos(), false, true, false
                );
                setterScope.declareVariable(valueSym);
                model.recordSetterValueParameter(acc, valueSym);

                FunctionSymbol setterSym = info.setter().orElse(null);
                AnalysisContext setCtx = context
                        .forMemberFunction(setterScope, setterSym, owner, !info.isStatic())
                        .withProperty(info);

                if (acc.expressionBody() != null) {
                    visitExpression(acc.expressionBody(), setCtx.withoutCalleeAndExpectedType());
                } else if (acc.blockBody() != null) {
                    for (Statement s : acc.blockBody().statements()) {
                        visitStatement(s, setCtx);
                    }
                }
            }
        }
        return PrimitiveType.VOID;
    }

    private void analyzeSuperConstructorCall(
            CallExpression call,
            SuperExpression superExpr,
            CompositeSemanticType owner,
            AnalysisContext ctorCtx
    ) {
        if (!owner.isClass()) {
            model.diagnostics().error("E3082", superExpr.pos(), "'super(...)' is only allowed in class constructors.");
            visitArguments(call.arguments(), ctorCtx);
            return;
        }
        if (owner.superClass().isEmpty()) {
            model.diagnostics().error("E3082", superExpr.pos(), "Class '" + owner.name() + "' has no superclass.");
            visitArguments(call.arguments(), ctorCtx);
            return;
        }
        CompositeSemanticType superCls = owner.superClass().get();
        model.recordExpressionType(superExpr, superCls);
        resolveConstructorCall(call, superCls, call.arguments(), superExpr.pos(), ctorCtx, true);
        model.markSuperCall(call);
    }

    private void checkImplicitSuperNoArgConstructor(
            CompositeSemanticType subCls,
            CompositeSemanticType superCls,
            Position pos,
            ConstructorDeclarationStatement ctorNode,
            AnalysisContext context
    ) {
        List<FunctionSymbol> superCtors = superCls.constructors();
        if (superCtors.isEmpty()) {
            return;
        }
        OverloadResolver.ResolutionResult res = OverloadResolver.resolve(superCtors, List.of());
        if (res instanceof OverloadResolver.Resolved resolved) {
            FunctionSymbol superCtor = resolved.function();
            if (!isMemberAccessible(superCtor.modifiers(), superCls, subCls, false, context)) {
                model.diagnostics().error(
                        "E3084",
                        pos,
                        "Implicit no-argument constructor of superclass '" + superCls.name()
                                + "' is not accessible from '" + subCls.name() + "'."
                );
                return;
            }
            if (ctorNode != null) {
                model.recordImplicitSuperConstructor(ctorNode, superCtor);
            }
            return;
        }
        model.diagnostics().error(
                "E3082",
                pos,
                "Superclass '" + superCls.name() + "' has no default no-argument constructor; call 'super(...)' explicitly."
        );
    }

    // ==================== Declarations & Statements ====================

    @Override
    public SemanticType visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, AnalysisContext context) {
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof FunctionSymbol fnSym)) {
            return PrimitiveType.VOID;
        }

        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(fnSym);
        AnnotationTarget target = ownerOpt.isPresent() ? AnnotationTarget.METHOD : AnnotationTarget.FUNCTION;
        validateAnnotations(stmt.annotations(), target, context);

        if (stmt.body() == null) {
            for (Parameter param : stmt.parameters()) {
                validateAnnotations(param.annotations(), AnnotationTarget.PARAMETER, context);
            }
            return PrimitiveType.VOID;
        }

        Scope functionScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
        declareParametersIntoScope(stmt.parameters(), fnSym.signature().parameterTypes(), functionScope, context);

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
            Scope targetScope,
            AnalysisContext context
    ) {
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            validateAnnotations(param.annotations(), AnnotationTarget.PARAMETER, context);
            SemanticType declaredType = resolvedParamTypes.get(i);
            SemanticType localType = param.variadic() ? new SliceSemanticType(declaredType) : declaredType;

            VariableSymbol paramSym = new VariableSymbol(
                    param.name().lexeme(),
                    localType,
                    param.modifiers(),
                    param.name().pos(),
                    false,
                    true,
                    param.variadic()
            );
            targetScope.declareVariable(paramSym);
            model.recordParameterDeclaration(param, paramSym);

            if (param.isDestructured()) {
                Parameter.DestructureInfo dInfo = param.destructure();
                List<SemanticModel.DestructureBinding.DestructuredFieldBinding> boundFields = new ArrayList<>();
                for (Parameter.DestructureField df : dInfo.fields()) {
                    String fName = df.name().lexeme();
                    FieldSymbol staticField = null;
                    SemanticType fType;
                    if (localType instanceof CompositeSemanticType comp && (comp.isDummy() || comp.isStruct())) {
                        Optional<FieldSymbol> sf = comp.resolveField(fName);
                        staticField = sf.orElse(null);
                        if (df.hasExplicitType()) {
                            fType = model.getResolvedType(df.explicitType()).orElseGet(() -> resolver(context).resolve(df.explicitType()));
                        } else {
                            fType = sf.map(FieldSymbol::type).orElse(ErrorType.INSTANCE);
                        }
                    } else if (df.hasExplicitType()) {
                        fType = model.getResolvedType(df.explicitType()).orElseGet(() -> resolver(context).resolve(df.explicitType()));
                    } else {
                        fType = DynamicValueType.INSTANCE;
                    }
                    VariableSymbol localSym = new VariableSymbol(
                            fName, fType, Set.of(), df.name().pos(), false, false, false
                    );
                    targetScope.declareVariable(localSym);
                    boundFields.add(new SemanticModel.DestructureBinding.DestructuredFieldBinding(
                            fName, fType, staticField, localSym
                    ));
                }
                model.recordDestructureBinding(param, new SemanticModel.DestructureBinding(
                        dInfo.kind(), localType, boundFields
                ));
            }
        }
    }

    @Override
    public SemanticType visitVariableDeclarationStatement(VariableDeclarationStatement stmt, AnalysisContext context) {
        boolean isGlobal = context.scope().kind() == ScopeKind.MODULE;
        validateAnnotations(
                stmt.annotations(),
                isGlobal ? AnnotationTarget.GLOBAL_VARIABLE : AnnotationTarget.LOCAL_VARIABLE,
                context
        );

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
            if (modifiers.contains(TokenType.KW_RECORD)) {
                model.diagnostics().error("E2030", stmt.pos(), "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
            }
            if (modifiers.contains(TokenType.KW_PACK)) {
                model.diagnostics().error("E2030", stmt.pos(), "Modifier 'pack' is only allowed on 'struct', 'union', or 'class' declarations.");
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

                if (isWeak && !isWeakCompatible(inferred)) {
                    model.diagnostics().error(
                            "E3045",
                            stmt.pos(),
                            "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
                    );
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
                .orElseGet(() -> resolver(context).resolve(stmt.type()));

        if (!isGlobal) {
            if (declaredType.isVoid()) {
                model.diagnostics().error("E3046", stmt.type().pos(), "Variable cannot have type 'void'.");
                declaredType = ErrorType.INSTANCE;
            }
            if (isWeak && !isWeakCompatible(declaredType)) {
                model.diagnostics().error(
                        "E3045",
                        stmt.pos(),
                        "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
                );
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
                DecodedLiteral.FloatLiteral initFloatLit = extractFloatLiteral(init);

                if (initType == NullType.INSTANCE && TypeCompatibility.isAssignable(declaredType, initType, initLitVal, initFloatLit, true)) {
                    model.markZeroInitialized(init);
                } else if (!TypeCompatibility.isAssignable(declaredType, initType, initLitVal, initFloatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            init.pos(),
                            "Cannot initialize '" + name.lexeme() + "' of type '" + declaredType.displayName()
                                    + "' with value of type '" + initType.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(init, declaredType);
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
        FlowBindings condFlow = flowOf(ifStatement.condition());

        visitStatement(ifStatement.thenBranch(), withBindings(context, condFlow.whenTrue(), condFlow.hasSetWhenTrue()));
        if (ifStatement.elseBranch() != null) {
            visitStatement(ifStatement.elseBranch(), withBindings(context, condFlow.whenFalse(), condFlow.hasSetWhenFalse()));
        }

        boolean thenCompletes = canStatementCompleteNormally(ifStatement.thenBranch());
        boolean elseCompletes = ifStatement.elseBranch() == null
                || canStatementCompleteNormally(ifStatement.elseBranch());

        if (!thenCompletes && elseCompletes) {
            declareFlowBindingsIntoScope(condFlow.whenFalse(), condFlow.hasSetWhenFalse(), context.scope());
        } else if (thenCompletes && !elseCompletes) {
            declareFlowBindingsIntoScope(condFlow.whenTrue(), condFlow.hasSetWhenTrue(), context.scope());
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitWhileStatement(WhileStatement whileStatement, AnalysisContext context) {
        requireBooleanCondition(whileStatement.condition(), context, "while");
        FlowBindings condFlow = flowOf(whileStatement.condition());

        Scope loopScope = new Scope(ScopeKind.LOOP, context.scope());
        declareFlowBindingsIntoScope(condFlow.whenTrue(), condFlow.hasSetWhenTrue(), loopScope);
        visitStatement(whileStatement.body(), context.enterLoop(loopScope));

        if (whileStatement.elseBody() != null) {
            visitStatement(whileStatement.elseBody(), withBindings(context, condFlow.whenFalse(), condFlow.hasSetWhenFalse()));
        }

        if (!containsDirectBreak(whileStatement.body())) {
            Map<String, VariableSymbol> escaping = new LinkedHashMap<>();
            for (var entry : condFlow.whenFalse().entrySet()) {
                if (!condFlow.whenTrue().containsKey(entry.getKey())) {
                    escaping.put(entry.getKey(), entry.getValue());
                }
            }
            Map<HasSetKey, HasSetBinding> escapingHs = new LinkedHashMap<>();
            for (var entry : condFlow.hasSetWhenFalse().entrySet()) {
                if (!condFlow.hasSetWhenTrue().containsKey(entry.getKey())) {
                    escapingHs.put(entry.getKey(), entry.getValue());
                }
            }
            declareFlowBindingsIntoScope(escaping, escapingHs, context.scope());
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
        FlowBindings condFlow = FlowBindings.EMPTY;
        if (forStatement.condition() != null) {
            requireBooleanCondition(forStatement.condition(), loopCtx, "for");
            condFlow = flowOf(forStatement.condition());
        }
        AnalysisContext bodyCtx = withBindings(loopCtx, condFlow.whenTrue(), condFlow.hasSetWhenTrue());
        for (Expression update : forStatement.updates()) {
            visitExpression(update, bodyCtx);
        }
        visitStatement(forStatement.body(), bodyCtx);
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
                    SemanticType caseType;
                    if (condType instanceof CompositeSemanticType enumType && enumType.isEnum()
                            && expr instanceof IdentifierExpression idExpr
                            && resolveNonModuleVariable(switchCtx.scope(), idExpr.token().lexeme()).isEmpty()
                            && enumType.resolveEnumVariant(idExpr.token().lexeme()).isPresent()) {
                        CompositeSemanticType.EnumVariantInfo variantInfo =
                                enumType.resolveEnumVariant(idExpr.token().lexeme()).orElseThrow();
                        model.recordExpressionType(idExpr, enumType);
                        model.recordResolvedEnumVariant(idExpr, variantInfo);
                        caseType = enumType;
                    } else {
                        caseType = visitExpression(expr, switchCtx);
                    }
                    if (caseType == NullType.INSTANCE) {
                        if (!condType.isNullable() && !condType.isError()) {
                            model.diagnostics().error(
                                    "E3091",
                                    expr.pos(),
                                    "'case null' is only allowed when switching on a nullable type (got '"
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

        if (!TypeCompatibility.isAssignable(expectedReturn, actualReturn, extractIntLiteralValue(value), extractFloatLiteral(value), false)) {
            model.diagnostics().error(
                    "E3094",
                    value.pos(),
                    "Cannot return value of type '" + actualReturn.displayName()
                            + "' from function expecting '" + expectedReturn.displayName() + "'."
            );
        } else {
            adaptFloatLiteralIfUntyped(value, expectedReturn);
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
        CompositeSemanticType owner = context.currentType();
        if (owner.isReferenceType() || owner.isEnum()) {
            return owner;
        }
        return new PointerSemanticType(owner);
    }

    @Override
    public SemanticType visitSuperExpression(SuperExpression expr, AnalysisContext context) {
        model.diagnostics().error(
                "E3082",
                expr.pos(),
                "'super' must be used with '(...)' in a constructor or '.member' in an instance method/constructor."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitTypeCheckExpression(TypeCheckExpression expr, AnalysisContext context) {
        SemanticType sourceType = visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = flowOf(expr.expression());
        Map<String, VariableSymbol> uncond = innerFlow.unconditional();

        SemanticType targetType = resolver(context).resolve(expr.targetType());
        TypeCheckKind kind = classifyTypeCheck(sourceType, targetType, expr.operator().pos());
        model.recordTypeCheckKind(expr, kind);

        if (expr.hasBinding()) {
            Token nameTok = expr.bindingName();
            String name = nameTok.lexeme();
            if (uncond.containsKey(name) || resolveNonModuleVariable(context.scope(), name).isPresent()) {
                model.diagnostics().error(
                        "E3047",
                        nameTok.pos(),
                        "Pattern variable '" + name + "' is already declared in this scope."
                );
            }
            SemanticType bindingType = targetType.isVoid() ? ErrorType.INSTANCE : targetType;
            VariableSymbol sym = new VariableSymbol(name, bindingType, Set.of(), nameTok.pos(), false, false, false);
            model.recordPatternBinding(expr, sym);

            Map<String, VariableSymbol> whenTrue = new LinkedHashMap<>(uncond);
            whenTrue.put(name, sym);
            Map<HasSetKey, HasSetBinding> uncondHs = innerFlow.unconditionalHasSet();
            recordFlow(expr, new FlowBindings(Collections.unmodifiableMap(whenTrue), uncond, uncondHs, uncondHs));
        } else {
            recordFlow(expr, FlowBindings.unconditionalOf(uncond, innerFlow.unconditionalHasSet()));
        }
        return PrimitiveType.BOOLEAN;
    }

    @Override
    public SemanticType visitAsBindingExpression(AsBindingExpression expr, AnalysisContext context) {
        SemanticType valueType = visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = flowOf(expr.expression());
        Map<String, VariableSymbol> uncond = innerFlow.unconditional();

        if (valueType == NullType.INSTANCE) {
            model.diagnostics().error("E3041", expr.expression().pos(), "Cannot infer type of 'as' binding from 'null'.");
            valueType = ErrorType.INSTANCE;
        } else if (valueType.isVoid()) {
            model.diagnostics().error("E3042", expr.expression().pos(), "Cannot bind 'void' expression with 'as'.");
            valueType = ErrorType.INSTANCE;
        }

        Token nameTok = expr.bindingName();
        String name = nameTok.lexeme();
        if (uncond.containsKey(name) || resolveNonModuleVariable(context.scope(), name).isPresent()) {
            model.diagnostics().error(
                    "E3047",
                    nameTok.pos(),
                    "Variable '" + name + "' is already declared in this scope."
            );
        }
        VariableSymbol sym = new VariableSymbol(name, valueType, Set.of(), nameTok.pos(), false, false, false);
        model.recordPatternBinding(expr, sym);

        Map<String, VariableSymbol> next = new LinkedHashMap<>(uncond);
        next.put(name, sym);
        recordFlow(expr, FlowBindings.unconditionalOf(next, innerFlow.unconditionalHasSet()));
        return valueType;
    }

    @Override
    public SemanticType visitHasCheckExpression(HasCheckExpression expr, AnalysisContext context) {
        SemanticType sourceType = visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = flowOf(expr.expression());
        Map<String, VariableSymbol> uncondVars = innerFlow.unconditional();
        Map<HasSetKey, HasSetBinding> uncondHs = innerFlow.unconditionalHasSet();

        SemanticType attrType = resolver(context).resolve(expr.attributeType());

        boolean attrInvalid = false;
        if (attrType.isVoid()) {
            model.diagnostics().error("E3064", expr.attributeType().pos(), "Cannot apply 'has' with attribute type 'void'.");
            attrInvalid = true;
        } else if (attrType instanceof CompositeSemanticType ac && ac.isAnnotation()) {
            model.diagnostics().error("E1009", expr.attributeType().pos(), "Annotation type '" + ac.name() + "' cannot be used with 'has'.");
            attrInvalid = true;
        }

        VariableSymbol recvVar = null;
        Object recvKey = null;
        if (expr.writable() && expr.hasBinding()) {
            if (expr.expression() instanceof ThisExpression && context.isThisAllowed()) {
                recvKey = THIS_RECEIVER_KEY;
            } else {
                recvVar = extractReceiverVariableForHasSet(expr.expression());
                recvKey = recvVar;
            }
            if (recvKey == null) {
                model.diagnostics().error(
                        "E3064",
                        expr.expression().pos(),
                        "Writable 'has set' with binding requires a variable, 'this', or 'expr as name' on the left-hand side."
                );
            } else if (recvVar != null && sourceType instanceof CompositeSemanticType sc && sc.isValueType() && recvVar.isConst()) {
                model.diagnostics().error(
                        "E3064",
                        expr.expression().pos(),
                        "Cannot use 'has set' on 'const' value variable '" + recvVar.name() + "'."
                );
            }
        }

        HasResolution resolution;
        if (attrInvalid || sourceType.isError() || attrType.isError()) {
            resolution = HasResolution.alwaysFalse();
        } else {
            boolean needRead = !expr.writable() || expr.hasBinding();
            boolean needWrite = expr.writable();
            resolution = classifyHasCheck(sourceType, attrType, needRead, needWrite, expr.operator().pos(), context);
        }
        model.recordHasResolution(expr, resolution);

        if (expr.hasBinding()) {
            Token nameTok = expr.bindingName();
            String name = nameTok.lexeme();
            if (uncondVars.containsKey(name) || resolveNonModuleVariable(context.scope(), name).isPresent()) {
                model.diagnostics().error(
                        "E3047",
                        nameTok.pos(),
                        "Pattern variable '" + name + "' is already declared in this scope."
                );
            }
            SemanticType bindingType = attrInvalid ? ErrorType.INSTANCE : attrType;
            VariableSymbol sym = new VariableSymbol(name, bindingType, Set.of(), nameTok.pos(), false, false, false);
            model.recordPatternBinding(expr, sym);

            Map<String, VariableSymbol> whenTrue = new LinkedHashMap<>(uncondVars);
            whenTrue.put(name, sym);

            Map<HasSetKey, HasSetBinding> hsWhenTrue = uncondHs;
            if (expr.writable() && recvKey != null) {
                VariableSymbol entrySlot = new VariableSymbol(
                        "$has_entry$" + name, TypeCompatibility.VOID_POINTER_TYPE, Set.of(), nameTok.pos(), false, false, false
                );
                VariableSymbol recvSlot = new VariableSymbol(
                        "$has_recv$" + name, TypeCompatibility.VOID_POINTER_TYPE, Set.of(), nameTok.pos(), false, false, false
                );
                HasSetBinding hsBinding = new HasSetBinding(recvVar, name, bindingType, expr, entrySlot, recvSlot);
                model.recordHasSetBinding(expr, hsBinding);

                Map<HasSetKey, HasSetBinding> nextHs = new LinkedHashMap<>(uncondHs);
                nextHs.put(new HasSetKey(recvKey, name), hsBinding);
                hsWhenTrue = Collections.unmodifiableMap(nextHs);
            }

            recordFlow(expr, new FlowBindings(Collections.unmodifiableMap(whenTrue), uncondVars, hsWhenTrue, uncondHs));
        } else {
            recordFlow(expr, FlowBindings.unconditionalOf(uncondVars, uncondHs));
        }

        return PrimitiveType.BOOLEAN;
    }

    private VariableSymbol extractReceiverVariableForHasSet(Expression expr) {
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v) {
            return v;
        }
        if (expr instanceof AsBindingExpression asExpr) {
            return model.getPatternBinding(asExpr).orElse(null);
        }
        return null;
    }

    private HasResolution classifyHasCheck(
            SemanticType source,
            SemanticType attrType,
            boolean needRead,
            boolean needWrite,
            Position pos,
            AnalysisContext context
    ) {
        if (source == NullType.INSTANCE) {
            return HasResolution.alwaysFalse();
        }

        boolean needsNullCheck = source.isNullable();
        SemanticType base = source;
        if (source instanceof PointerSemanticType(SemanticType pointee)) {
            base = pointee;
            needsNullCheck = true;
        } else if (source instanceof ManagedRefSemanticType(SemanticType target) && !TypeCompatibility.isDelegateType(source)) {
            base = target;
            needsNullCheck = true;
        }

        if (base == ObjectSemanticType.INSTANCE) {
            return HasResolution.dynamic(true);
        }
        if (!(base instanceof CompositeSemanticType comp) || comp.isAnnotation()) {
            model.diagnostics().error(
                    "E3064",
                    pos,
                    "Operator 'has' requires a struct, union, class, interface, enum, or object receiver (got '"
                            + source.displayName() + "')."
            );
            return HasResolution.alwaysFalse();
        }

        // Non-record classes and interfaces are polymorphic -> dynamic lookup via TypeInfo at runtime.
        if ((comp.isClass() && !comp.isRecord()) || comp.isInterface()) {
            return HasResolution.dynamic(true);
        }

        // Concrete final types: struct, union, enum, record class -> static resolution!
        return resolveStaticHas(comp, attrType, needRead, needWrite, needsNullCheck, context);
    }

    private record StaticHasCandidate(
            HasResolution resolution,
            boolean exposed,
            boolean exactMatch
    ) {
    }

    private HasResolution resolveStaticHas(
            CompositeSemanticType owner,
            SemanticType attrType,
            boolean needRead,
            boolean needWrite,
            boolean needsNullCheck,
            AnalysisContext context
    ) {
        List<StaticHasCandidate> candidates = new ArrayList<>();

        // 1. Instance fields (excluding synthetic property backing fields '$field$...').
        for (FieldSymbol field : owner.allInstanceFields()) {
            if (field.name().startsWith("$field$")) {
                continue;
            }
            if (owner.isRecord()) {
                // Record components are read-only and checked via their accessor visibility.
                if (needWrite) continue;
                Set<TokenType> accMods = owner.recordComponentAccessorModifiers(field);
                if (!isMemberAccessible(accMods, owner, owner, true, context)) continue;
                int matchKind = classifyAttributeTypeMatch(field.type(), attrType, needWrite);
                if (matchKind == 0) continue;
                Optional<FunctionSymbol> accessorOpt = owner.findExactInstanceMethod(field.name(), List.of());
                if (accessorOpt.isEmpty()) continue;
                boolean exposed = owner.isExposedField(field) || owner.isExposedMethod(accessorOpt.get());
                candidates.add(new StaticHasCandidate(
                        HasResolution.staticRecordAccessor(owner, accessorOpt.get(), field.type(), needsNullCheck),
                        exposed,
                        matchKind == 2
                ));
                continue;
            }

            if (!isMemberAccessible(field.modifiers(), field.owner(), owner, true, context)) {
                continue;
            }
            if (needWrite && field.isConst()) {
                continue;
            }
            int matchKind = classifyAttributeTypeMatch(field.type(), attrType, needWrite);
            if (matchKind == 0) {
                continue;
            }
            boolean exposed = field.owner().isExposedField(field);
            candidates.add(new StaticHasCandidate(
                    HasResolution.staticField(owner, field, needsNullCheck),
                    exposed,
                    matchKind == 2
            ));
        }

        // 2. Instance properties (deduplicated by name in hierarchy).
        Set<String> seenProps = new LinkedHashSet<>();
        for (CompositeSemanticType.PropertyInfo p : owner.allDeclaredProperties()) {
            if (!p.isStatic()) seenProps.add(p.name());
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (CompositeSemanticType.PropertyInfo p : iface.allDeclaredProperties()) {
                if (!p.isStatic() && !p.modifiers().contains(TokenType.KW_PRIVATE)) seenProps.add(p.name());
            }
        }
        for (String propName : seenProps) {
            Optional<CompositeSemanticType.PropertyInfo> propOpt = owner.resolvePropertyInHierarchy(propName);
            if (propOpt.isEmpty()) continue;
            CompositeSemanticType.PropertyInfo prop = propOpt.get();
            if (prop.isStatic()) continue;
            if (needRead) {
                if (prop.getter().isEmpty()) continue;
                FunctionSymbol getter = prop.getter().get();
                CompositeSemanticType declOwner = model.getMemberOwner(getter).orElse(prop.owner());
                if (!isMemberAccessible(getter.modifiers(), declOwner, owner, true, context)) continue;
            }
            if (needWrite) {
                if (prop.setter().isEmpty()) continue;
                FunctionSymbol setter = prop.setter().get();
                CompositeSemanticType declOwner = model.getMemberOwner(setter).orElse(prop.owner());
                if (!isMemberAccessible(setter.modifiers(), declOwner, owner, true, context)) continue;
            }
            int matchKind = classifyAttributeTypeMatch(prop.type(), attrType, needWrite);
            if (matchKind == 0) continue;
            boolean exposed = prop.owner().isExposedProperty(prop);
            candidates.add(new StaticHasCandidate(
                    HasResolution.staticProperty(owner, prop, needsNullCheck),
                    exposed,
                    matchKind == 2
            ));
        }

        // 3. Instance methods when querying a delegate type Ret(P...)^ and read-only.
        if (!needWrite && attrType instanceof ManagedRefSemanticType(SemanticType delTarget)
                && delTarget instanceof FunctionSemanticType targetFnSig) {
            Set<String> methodNames = new LinkedHashSet<>();
            for (FunctionSymbol m : owner.allDeclaredInstanceMethods()) methodNames.add(m.name());
            for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
                for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) methodNames.add(m.name());
            }
            for (String mName : methodNames) {
                if (mName.startsWith("$get$") || mName.startsWith("$set$")) continue;
                if ("toString".equals(mName) || "hashCode".equals(mName) || "equals".equals(mName)) continue;
                for (FunctionSymbol m : owner.resolveInstanceMethodsInHierarchy(mName)) {
                    if (m.modifiers().contains(TokenType.KW_ABSTRACT)) continue;
                    CompositeSemanticType declOwner = model.getMemberOwner(m).orElse(owner);
                    if (!isMemberAccessible(m.modifiers(), declOwner, owner, true, context)) continue;
                    if (!m.signature().equals(targetFnSig)) continue;
                    boolean exposed = declOwner.isExposedMethod(m);
                    candidates.add(new StaticHasCandidate(
                            HasResolution.staticMethod(owner, m, attrType, needsNullCheck),
                            exposed,
                            true
                    ));
                }
            }
        }

        if (candidates.isEmpty()) {
            return HasResolution.alwaysFalse();
        }
        List<StaticHasCandidate> exposedList = candidates.stream().filter(StaticHasCandidate::exposed).toList();
        if (exposedList.size() == 1) {
            return exposedList.getFirst().resolution();
        }
        if (exposedList.size() > 1) {
            return HasResolution.alwaysFalse();
        }
        if (candidates.size() == 1) {
            return candidates.getFirst().resolution();
        }
        List<StaticHasCandidate> exactList = candidates.stream().filter(StaticHasCandidate::exactMatch).toList();
        if (exactList.size() == 1) {
            return exactList.getFirst().resolution();
        }
        return HasResolution.alwaysFalse();
    }

    /**
     * Returns 2 for exact match, 1 for subtype/delegate-promotion match, 0 for no match.
     */
    private static int classifyAttributeTypeMatch(SemanticType memberType, SemanticType queryType, boolean needWrite) {
        if (memberType.equals(queryType)) {
            return 2;
        }
        if (queryType == ObjectSemanticType.INSTANCE) {
            if (memberType instanceof CompositeSemanticType mc && mc.isReferenceType()) {
                return 1;
            }
            return 0;
        }
        if (queryType instanceof CompositeSemanticType qc && qc.isReferenceType()
                && memberType instanceof CompositeSemanticType mc && !mc.isAnnotation()
                && mc.isSubtypeOf(qc)) {
            return 1;
        }
        if (queryType instanceof CompositeSemanticType qc && qc.isInterface()
                && memberType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType mc && mc.isValueType() && mc.isSubtypeOf(qc)) {
            return 1;
        }
        if (!needWrite
                && queryType instanceof ManagedRefSemanticType(SemanticType delTarget)
                && delTarget instanceof FunctionSemanticType
                && memberType instanceof FunctionSemanticType
                && delTarget.equals(memberType)) {
            return 1;
        }
        return 0;
    }

    private TypeCheckKind classifyTypeCheck(SemanticType source, SemanticType target, Position pos) {
        if (source.isError() || target.isError()) {
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source.isVoid() || target.isVoid()) {
            model.diagnostics().error("E3063", pos, "Cannot apply 'is' with type 'void'.");
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (target instanceof CompositeSemanticType tc && tc.isAnnotation()) {
            model.diagnostics().error("E1009", pos, "Annotation type '" + tc.name() + "' cannot be used with 'is'.");
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source == NullType.INSTANCE) {
            if (target.isNullable() || (target instanceof CompositeSemanticType tc && tc.isValueType())) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: 'null' cannot be tested against '" + target.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source.equals(target)) {
            return source.isNullable() ? TypeCheckKind.NON_NULL_ONLY : TypeCheckKind.ALWAYS_TRUE;
        }
        if (target == ObjectSemanticType.INSTANCE) {
            if (source == ObjectSemanticType.INSTANCE
                    || (source instanceof CompositeSemanticType sc && sc.isReferenceType())) {
                return TypeCheckKind.NON_NULL_ONLY;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: '" + source.displayName() + "' is not a reference type compatible with 'object'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source == ObjectSemanticType.INSTANCE) {
            if (target instanceof CompositeSemanticType tc) {
                if (tc.isClass()) return TypeCheckKind.CLASS_CHECK;
                if (tc.isInterface()) return TypeCheckKind.OBJ_TO_IFACE_CHECK;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether 'object' is '" + target.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source instanceof CompositeSemanticType sc && target instanceof CompositeSemanticType tc) {
            if (sc.isClass() && tc.isClass()) {
                if (sc.isSubtypeOf(tc)) return TypeCheckKind.NON_NULL_ONLY;
                if (tc.isSubtypeOf(sc)) return TypeCheckKind.CLASS_CHECK;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Inconvertible types: cannot test whether '" + sc.displayName() + "' is '" + tc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (sc.isClass() && tc.isInterface()) {
                if (sc.isRecord() && !sc.isSubtypeOf(tc)) {
                    model.diagnostics().error(
                            "E3063",
                            pos,
                            "Final record class '" + sc.displayName() + "' does not implement interface '" + tc.displayName() + "'."
                    );
                    return TypeCheckKind.ALWAYS_FALSE;
                }
                return TypeCheckKind.OBJ_TO_IFACE_CHECK;
            }
            if (sc.isInterface() && tc.isClass()) {
                if (tc.isRecord() && !tc.isSubtypeOf(sc)) {
                    model.diagnostics().error(
                            "E3063",
                            pos,
                            "Final record class '" + tc.displayName() + "' does not implement interface '" + sc.displayName() + "'."
                    );
                    return TypeCheckKind.ALWAYS_FALSE;
                }
                return TypeCheckKind.IFACE_TO_CLASS_OR_VALUE_CHECK;
            }
            if (sc.isInterface() && tc.isInterface()) {
                return TypeCheckKind.IFACE_TO_IFACE_CHECK;
            }
            if (sc.isValueType() && tc.isInterface()) {
                if (sc.isSubtypeOf(tc)) return TypeCheckKind.ALWAYS_TRUE;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Value type '" + sc.displayName() + "' does not implement interface '" + tc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (sc.isInterface() && tc.isValueType()) {
                if (tc.isSubtypeOf(sc)) return TypeCheckKind.IFACE_TO_CLASS_OR_VALUE_CHECK;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Value type '" + tc.displayName() + "' does not implement interface '" + sc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
        }
        if (source instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType sc && sc.isValueType()
                && target instanceof CompositeSemanticType tc && tc.isInterface()
                && sc.isSubtypeOf(tc)) {
            return TypeCheckKind.NON_NULL_ONLY;
        }
        model.diagnostics().error(
                "E3063",
                pos,
                "Incompatible types in 'is' check: cannot test whether '"
                        + source.displayName() + "' is '" + target.displayName() + "'."
        );
        return TypeCheckKind.ALWAYS_FALSE;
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
    public SemanticType visitStringInterpolationExpression(StringInterpolationExpression expr, AnalysisContext context) {
        List<String> decodedParts = new ArrayList<>(expr.literalParts().size());
        boolean hasDecodeError = false;
        for (Token partTok : expr.literalParts()) {
            String decoded = LiteralDecoder.decodeInterpolationPart(partTok, model.diagnostics());
            if (decoded == null) {
                hasDecodeError = true;
                decodedParts.add("");
            } else {
                decodedParts.add(decoded);
            }
        }
        model.recordInterpolatedParts(expr, decodedParts);

        AnalysisContext curCtx = context.withoutCalleeAndExpectedType();
        Map<String, VariableSymbol> accVars = Map.of();
        Map<HasSetKey, HasSetBinding> accHs = Map.of();
        for (Expression partExpr : expr.expressions()) {
            SemanticType partType = visitExpression(partExpr, curCtx);
            FlowBindings partFlow = flowOf(partExpr);
            accVars = FlowBindings.unionMap(accVars, partFlow.unconditional());
            accHs = FlowBindings.unionMap(accHs, partFlow.unconditionalHasSet());
            curCtx = withBindings(context.withoutCalleeAndExpectedType(), accVars, accHs);

            if (partType.isVoid()) {
                model.diagnostics().error(
                        "E3026",
                        partExpr.pos(),
                        "Cannot interpolate expression of type 'void' into a string."
                );
            }
        }
        recordFlow(expr, FlowBindings.unconditionalOf(accVars, accHs));
        return hasDecodeError ? ErrorType.INSTANCE : StringSemanticType.INSTANCE;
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

        // 1.5. Identificador contextual 'field' dentro de accessor de property com backing field.
        if ("field".equals(name)
                && context.currentProperty() != null
                && context.currentProperty().hasBackingField()) {
            FieldSymbol bf = context.currentProperty().backingField().orElseThrow();
            model.recordSymbol(identifierExpression, bf);
            return bf.type();
        }

        // 2. Campo ou variante de enum do tipo atual ou herdado (implícito via 'this' ou estático).
        if (context.currentType() != null) {
            if (context.currentEnumVariant() != null) {
                Optional<FieldSymbol> variantFieldOpt = context.currentEnumVariant().resolveField(name);
                if (variantFieldOpt.isPresent()) {
                    FieldSymbol vf = variantFieldOpt.get();
                    model.recordSymbol(identifierExpression, vf);
                    return vf.type();
                }
            }
            if (context.currentType().isEnum()) {
                Optional<CompositeSemanticType.EnumVariantInfo> varOpt =
                        context.currentType().resolveEnumVariant(name);
                if (varOpt.isPresent()) {
                    model.recordResolvedEnumVariant(identifierExpression, varOpt.get());
                    return context.currentType();
                }
            }
            Optional<FieldSymbol> fieldOpt = context.currentType().resolveFieldInHierarchy(name);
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
                if (!isMemberAccessible(field.modifiers(), field.owner(), context.currentType(), !field.isStatic(), context)) {
                    reportInaccessibleMember(token.pos(), "Field", name, field.owner());
                    return ErrorType.INSTANCE;
                }
                model.recordSymbol(identifierExpression, field);
                return field.type();
            }

            Optional<CompositeSemanticType.PropertyInfo> propOpt = context.currentType().resolvePropertyInHierarchy(name);
            if (propOpt.isPresent()) {
                CompositeSemanticType.PropertyInfo prop = propOpt.get();
                if (!prop.isStatic() && !context.isThisAllowed()) {
                    model.diagnostics().error(
                            "E3083",
                            token.pos(),
                            "Cannot access instance property '" + name + "' from a static context."
                    );
                    return ErrorType.INSTANCE;
                }
                if (!validatePropertyAccess(prop, context.currentType(), !prop.isStatic(), token.pos(), context, identifierExpression, true)) {
                    return ErrorType.INSTANCE;
                }
                model.recordResolvedProperty(identifierExpression, prop);
                return prop.type();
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
            TokenType litTokType = lit.token().type();
            boolean isIntLitTok = litTokType == TokenType.INT_LIT || litTokType == TokenType.INT_HEX_LIT
                    || litTokType == TokenType.INT_BIN_LIT || litTokType == TokenType.INT_OCTAL_LIT;
            if (isIntLitTok) {
                PrimitiveType explicitInt = LiteralDecoder.explicitIntSuffixType(lit.token());
                if (explicitInt != null && !explicitInt.isSignedInteger()) {
                    SemanticType rawUnsigned = visitExpression(lit, context.withoutCalleeAndExpectedType());
                    if (!rawUnsigned.isError()) {
                        model.diagnostics().error("E3011", expression.pos(), "Unary '-' requires a signed numeric operand (got '" + rawUnsigned.displayName() + "').");
                    }
                    return ErrorType.INSTANCE;
                }
                LiteralDecoder.DecodeResult negRes = LiteralDecoder.decodeNegated(lit.token(), model.diagnostics());
                if (negRes.decoded() != null) {
                    model.recordLiteral(lit, negRes.decoded());
                }
                model.recordExpressionType(lit, negRes.type());
                return negRes.type();
            }
            SemanticType rawType = visitExpression(lit, context.withoutCalleeAndExpectedType());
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
                recordFlow(expression, flowOf(operand).flip());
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
                case ManagedRefSemanticType ref -> {
                    if (ref.target() instanceof FunctionSemanticType) {
                        model.diagnostics().error("E3017", expression.pos(), "Cannot dereference managed delegate type '" + operandType.displayName() + "'.");
                        yield ErrorType.INSTANCE;
                    }
                    yield ref.target();
                }
                default -> {
                    model.diagnostics().error("E3017", expression.pos(), "Cannot dereference non-pointer type '" + operandType.displayName() + "'.");
                    yield ErrorType.INSTANCE;
                }
            };
            case INC, DEC -> {
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getResolvedProperty(operand);
                if (propOpt.isPresent()) {
                    if (!validatePropertyWriteForCompound(propOpt.get(), operand, expression.operator().pos(), context)) {
                        yield ErrorType.INSTANCE;
                    }
                } else if (operand instanceof MemberAccessExpression mem && model.getHasSetTarget(mem).isPresent()) {
                    // Valid writable 'has set' binding
                } else if (!isModifiableLValue(operand, context)) {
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
        FlowBindings leftFlow = flowOf(expr.left());
        AnalysisContext rightCtx = switch (op) {
            case AND -> withBindings(childCtx, leftFlow.whenTrue(), leftFlow.hasSetWhenTrue());
            case OR -> withBindings(childCtx, leftFlow.whenFalse(), leftFlow.hasSetWhenFalse());
            default -> withBindings(childCtx, leftFlow.unconditional(), leftFlow.unconditionalHasSet());
        };
        SemanticType rightType = visitExpression(expr.right(), rightCtx);
        FlowBindings rightFlow = flowOf(expr.right());

        if (op == TokenType.AND) {
            Map<String, VariableSymbol> wt = FlowBindings.unionMap(leftFlow.whenTrue(), rightFlow.whenTrue());
            Map<String, VariableSymbol> wf = FlowBindings.intersectMap(
                    leftFlow.whenFalse(), FlowBindings.unionMap(leftFlow.whenTrue(), rightFlow.whenFalse())
            );
            Map<HasSetKey, HasSetBinding> hwt = FlowBindings.unionMap(leftFlow.hasSetWhenTrue(), rightFlow.hasSetWhenTrue());
            Map<HasSetKey, HasSetBinding> hwf = FlowBindings.intersectMap(
                    leftFlow.hasSetWhenFalse(), FlowBindings.unionMap(leftFlow.hasSetWhenTrue(), rightFlow.hasSetWhenFalse())
            );
            recordFlow(expr, new FlowBindings(wt, wf, hwt, hwf));
        } else if (op == TokenType.OR) {
            Map<String, VariableSymbol> wt = FlowBindings.intersectMap(
                    leftFlow.whenTrue(), FlowBindings.unionMap(leftFlow.whenFalse(), rightFlow.whenTrue())
            );
            Map<String, VariableSymbol> wf = FlowBindings.unionMap(leftFlow.whenFalse(), rightFlow.whenFalse());
            Map<HasSetKey, HasSetBinding> hwt = FlowBindings.intersectMap(
                    leftFlow.hasSetWhenTrue(), FlowBindings.unionMap(leftFlow.hasSetWhenFalse(), rightFlow.hasSetWhenTrue())
            );
            Map<HasSetKey, HasSetBinding> hwf = FlowBindings.unionMap(leftFlow.hasSetWhenFalse(), rightFlow.hasSetWhenFalse());
            recordFlow(expr, new FlowBindings(wt, wf, hwt, hwf));
        } else {
            recordFlow(expr, FlowBindings.unconditionalOf(
                    FlowBindings.unionMap(leftFlow.unconditional(), rightFlow.unconditional()),
                    FlowBindings.unionMap(leftFlow.unconditionalHasSet(), rightFlow.unconditionalHasSet())
            ));
        }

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
        if (areOoReferenceComparable(left, right)) {
            return true;
        }
        return left.equals(right);
    }

    private boolean areOoReferenceComparable(SemanticType left, SemanticType right) {
        boolean leftOo = left == ObjectSemanticType.INSTANCE
                || (left instanceof CompositeSemanticType lc && lc.isReferenceType());
        boolean rightOo = right == ObjectSemanticType.INSTANCE
                || (right instanceof CompositeSemanticType rc && rc.isReferenceType());
        return leftOo && rightOo && TypeCompatibility.classifyCast(left, right).isPresent();
    }

    @Override
    public SemanticType visitAssignmentExpression(AssignmentExpression expr, AnalysisContext context) {
        TokenType op = expr.operator().type();
        AnalysisContext targetCtx = op == TokenType.ASSIGN
                ? context.withWriteOnlyTarget(true)
                : context.withoutCalleeAndExpectedType();
        SemanticType targetType = visitExpression(expr.target(), targetCtx);

        Optional<CompositeSemanticType.PropertyInfo> targetPropOpt = model.getResolvedProperty(expr.target());
        Optional<HasSetBinding> hasSetOpt = (expr.target() instanceof MemberAccessExpression mem)
                ? model.getHasSetTarget(mem) : Optional.empty();
        if (targetPropOpt.isPresent()) {
            if (op != TokenType.ASSIGN) {
                validatePropertyWriteForCompound(targetPropOpt.get(), expr.target(), expr.operator().pos(), context);
            }
        } else if (hasSetOpt.isPresent()) {
            // Writable 'has set' binding target
        } else if (!isModifiableLValue(expr.target(), context) && !targetType.isError()) {
            model.diagnostics().error("E3030", expr.target().pos(), "Left-hand side of assignment is not a modifiable lvalue.");
        }
        SemanticType valueType = visitExpression(expr.value(), context.withExpectedType(targetType));
        if (targetType.isError() || valueType.isError()) {
            return targetType.isError() ? ErrorType.INSTANCE : targetType;
        }

        BigInteger valueLit = extractIntLiteralValue(expr.value());
        DecodedLiteral.FloatLiteral valueFloatLit = extractFloatLiteral(expr.value());

        if (op == TokenType.ASSIGN) {
            if (valueType == NullType.INSTANCE && TypeCompatibility.isAssignable(targetType, valueType, valueLit, valueFloatLit, true)) {
                model.markZeroInitialized(expr);
                return targetType;
            }
            if (!TypeCompatibility.isAssignable(targetType, valueType, valueLit, valueFloatLit, true)) {
                model.diagnostics().error(
                        "E3032",
                        expr.operator().pos(),
                        "Cannot assign value of type '" + valueType.displayName() + "' to '" + targetType.displayName() + "'."
                );
            } else {
                adaptFloatLiteralIfUntyped(expr.value(), targetType);
                if (hasSetOpt.isPresent()) {
                    HasResolution res = model.getHasResolution(hasSetOpt.get().originExpr()).orElse(null);
                    if (res != null && res.actualAttributeType() != null && valueType != NullType.INSTANCE) {
                        SemanticType actual = res.actualAttributeType();
                        boolean compatible = TypeCompatibility.isAssignable(actual, valueType, valueLit, valueFloatLit, true)
                                || TypeCompatibility.classifyCast(actual, valueType).isPresent();
                        if (!compatible) {
                            model.diagnostics().error(
                                    "E3032",
                                    expr.operator().pos(),
                                    "Cannot assign value of type '" + valueType.displayName()
                                            + "' to underlying attribute of type '" + actual.displayName() + "'."
                            );
                        }
                    }
                }
            }
            return targetType;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            if (!targetType.isNullable()) {
                model.diagnostics().error(
                        "E3033",
                        expr.operator().pos(),
                        "Operator '??=' requires a nullable target."
                );
                return ErrorType.INSTANCE;
            }
            if (!TypeCompatibility.isAssignable(targetType, valueType, valueLit, valueFloatLit, false)) {
                model.diagnostics().error(
                        "E3032",
                        expr.operator().pos(),
                        "Cannot assign '" + valueType.displayName() + "' to '" + targetType.displayName() + "' in '??='."
                );
            }
            return targetType;
        }

        SemanticType effectiveValType = valueType;
        if (valueFloatLit != null && targetType instanceof PrimitiveType tp && tp.isFloating() && tp.fitsFloat(valueFloatLit)) {
            adaptFloatLiteralIfUntyped(expr.value(), tp);
            effectiveValType = tp;
        }
        SemanticType computed = switch (op) {
            case PLUS_EQ -> checkAddTypes(expr.operator().pos(), targetType, null, effectiveValType, valueLit);
            case DASH_EQ -> checkSubTypes(expr.operator().pos(), targetType, null, effectiveValType, valueLit);
            case STAR_EQ, SLASH_EQ, PERCENT_EQ -> checkNumericTypes(expr.operator(), targetType, null, effectiveValType, valueLit);
            case AMPERSAND_EQ, BAR_EQ, XOR_EQ, NOT_EQ -> checkBitwiseTypes(expr.operator(), targetType, null, effectiveValType, valueLit);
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
        // Caso 0: acesso via 'super.campo' ou 'super.metodo(...)'.
        if (expr.object() instanceof SuperExpression superExpr) {
            return resolveSuperMemberAccess(expr, superExpr, context);
        }

        // Caso 0.5: acesso via binding ativo de 'has set' (ex.: obj.vec = ... ou this.h = ...), ignorado quando '.this.'.
        if (!expr.directThis()) {
            Object recvKey = null;
            VariableSymbol recvVar = null;
            if (expr.object() instanceof IdentifierExpression idExpr) {
                Optional<VariableSymbol> recvVarOpt = resolveVariableForHasSet(idExpr.token().lexeme(), context);
                if (recvVarOpt.isPresent()) {
                    recvVar = recvVarOpt.get();
                    recvKey = recvVar;
                }
            } else if (expr.object() instanceof ThisExpression && context.isThisAllowed()) {
                recvKey = THIS_RECEIVER_KEY;
            }
            if (recvKey != null) {
                Optional<HasSetBinding> hsOpt = resolveHasSetBinding(context.scope(), recvKey, expr.identifier().lexeme());
                if (hsOpt.isPresent()) {
                    HasSetBinding hs = hsOpt.get();
                    if (recvVar != null) {
                        model.recordSymbol(expr.object(), recvVar);
                        model.recordExpressionType(expr.object(), recvVar.type());
                    } else {
                        CompositeSemanticType curOwner = context.currentType();
                        SemanticType thisType = (curOwner.isReferenceType() || curOwner.isEnum())
                                ? curOwner
                                : new PointerSemanticType(curOwner);
                        model.recordExpressionType(expr.object(), thisType);
                    }
                    if (expr.safe()) {
                        model.diagnostics().error("E3065", expr.identifier().pos(), "Safe member access '?.' cannot be used on 'has set' binding.");
                        return ErrorType.INSTANCE;
                    }
                    ResolvedMember member = new ResolvedMember(
                            MemberKind.HAS_SET_BINDING, hs.bindingName(), hs.attributeType(), false, false, false
                    );
                    model.recordMember(expr, member);
                    model.recordHasSetTarget(expr, hs);
                    return hs.attributeType();
                }
            }
        }

        // Caso 0.75: acesso estático em tipo genérico parametrizado (ex.: Box<int>.COUNT, mod.Box<int>.create(...)).
        if (expr.hasObjectTypeArguments()) {
            Optional<GenericTypeTemplate> tplOpt = resolveGenericTypeTemplateFromExpr(expr.object(), context);
            if (tplOpt.isEmpty()) {
                return ErrorType.INSTANCE;
            }
            List<SemanticType> resolvedTypeArgs = new ArrayList<>(expr.objectTypeArguments().size());
            for (MarType argAst : expr.objectTypeArguments()) {
                resolvedTypeArgs.add(resolver(context).resolve(argAst));
            }
            SemanticType specialized = model.genericInstantiator().instantiateType(tplOpt.get(), resolvedTypeArgs, expr.pos());
            if (!(specialized instanceof CompositeSemanticType concrete)) {
                return ErrorType.INSTANCE;
            }
            TypeSymbol specSym = new TypeSymbol(concrete);
            model.recordSymbol(expr.object(), specSym);
            model.recordExpressionType(expr.object(), concrete);
            return resolveStaticTypeMemberAccess(expr, null, specSym, context);
        }

        // Caso 0.8: membros estáticos em tipos primitivos (ex.: int.MAX_VALUE, int.parse("42"), double.isNaN(x)).
        if (expr.object() instanceof IdentifierExpression idExpr && idExpr.token().type().isTypeKeyword()) {
            return resolvePrimitiveStaticMemberAccess(expr, idExpr, context);
        }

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

    private SemanticType resolveSuperMemberAccess(
            MemberAccessExpression expr,
            SuperExpression superExpr,
            AnalysisContext context
    ) {
        if (!context.isThisAllowed() || context.currentType() == null || !context.currentType().isClass()) {
            model.diagnostics().error(
                    "E3082",
                    superExpr.pos(),
                    "'super' can only be used inside an instance method or constructor of a class."
            );
            return ErrorType.INSTANCE;
        }
        CompositeSemanticType currentClass = context.currentType();
        if (currentClass.superClass().isEmpty()) {
            model.diagnostics().error(
                    "E3082",
                    superExpr.pos(),
                    "Class '" + currentClass.name() + "' has no superclass."
            );
            return ErrorType.INSTANCE;
        }
        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on 'super'."
            );
            return ErrorType.INSTANCE;
        }

        CompositeSemanticType superCls = currentClass.superClass().get();
        model.recordExpressionType(superExpr, superCls);
        String memberName = expr.identifier().lexeme();

        List<FunctionSymbol> superMethods = superCls.resolveInstanceMethodsInHierarchy(memberName);
        if (context.isExpectingCallee() && !superMethods.isEmpty()) {
            ResolvedMember member = new ResolvedMember(
                    MemberKind.USER_METHOD, memberName, superMethods.getFirst().signature(), true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        Optional<FieldSymbol> fieldOpt = superCls.resolveFieldInHierarchy(memberName);
        if (fieldOpt.isPresent()) {
            FieldSymbol field = fieldOpt.get();
            if (!isMemberAccessible(field.modifiers(), field.owner(), currentClass, !field.isStatic(), context)) {
                reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                return ErrorType.INSTANCE;
            }
            MemberKind kind = field.isStatic() ? MemberKind.STATIC_FIELD : MemberKind.CLASS_FIELD;
            ResolvedMember member = new ResolvedMember(kind, memberName, field.type(), false, field.isConst(), false);
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        Optional<CompositeSemanticType.PropertyInfo> superPropOpt = superCls.resolvePropertyInHierarchy(memberName);
        if (superPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = superPropOpt.get();
            if (!validatePropertyAccess(prop, currentClass, !prop.isStatic(), expr.identifier().pos(), context, expr, false)) {
                return ErrorType.INSTANCE;
            }
            if (context.isWriteOnlyTarget() && prop.setter().isPresent()
                    && prop.setter().get().modifiers().contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error("E3088", expr.identifier().pos(), "Cannot directly invoke abstract property setter '" + memberName + "' via 'super'.");
                return ErrorType.INSTANCE;
            }
            if (!context.isWriteOnlyTarget() && prop.getter().isPresent()
                    && prop.getter().get().modifiers().contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error("E3088", expr.identifier().pos(), "Cannot directly invoke abstract property getter '" + memberName + "' via 'super'.");
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter(), false);
            model.recordMember(expr, member);
            model.recordResolvedProperty(expr, prop);
            return prop.type();
        }

        if (!superMethods.isEmpty()) {
            if (!context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.USER_METHOD, memberName, superMethods.getFirst().signature(), true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        ResolvedMember builtIn = resolveBuiltInMember(superCls, memberName, false);
        if (builtIn != null) {
            if (builtIn.isMethod() && !context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Built-in method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            model.recordMember(expr, builtIn);
            return builtIn.type();
        }

        model.diagnostics().error(
                "E3066",
                expr.identifier().pos(),
                "Superclass '" + superCls.name() + "' has no member named '" + memberName + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType finishMemberAccessOnValue(
            MemberAccessExpression expr,
            SemanticType rawObjectType,
            AnalysisContext context
    ) {
        if (rawObjectType.isError()) {
            return ErrorType.INSTANCE;
        }

        if (expr.safe() && !rawObjectType.isNullable()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' requires a nullable type (got '" + rawObjectType.displayName() + "')."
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

        // Caso 1.5: dummy dinâmico (campos dinâmicos mutáveis + reflexão).
        if (baseType == DummySemanticType.INSTANCE) {
            return resolveDynamicDummyMemberAccess(expr, memberName, autoDeref, context);
        }

        // Caso 2: campo ou método definido pelo usuário em struct/union/class/interface/dummy estático.
        if (baseType instanceof CompositeSemanticType composite) {
            List<FunctionSymbol> userMethods = composite.resolveInstanceMethodsInHierarchy(memberName);
            List<GenericFunctionTemplate> genericMethods = composite.resolveGenericInstanceMethodsInHierarchy(memberName);
            if (context.isExpectingCallee() && (!userMethods.isEmpty() || !genericMethods.isEmpty())) {
                SemanticType placeholderSig = !userMethods.isEmpty()
                        ? userMethods.getFirst().signature()
                        : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
                ResolvedMember member = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, placeholderSig, true, true, autoDeref
                );
                model.recordMember(expr, member);
                return member.type();
            }

            Optional<FieldSymbol> fieldOpt = (composite.isEnum()
                    && expr.object() instanceof ThisExpression
                    && context.currentEnumVariant() != null)
                    ? context.currentEnumVariant().resolveField(memberName)
                    .or(() -> composite.resolveFieldInHierarchy(memberName))
                    : composite.resolveFieldInHierarchy(memberName);
            if (fieldOpt.isPresent()) {
                FieldSymbol field = fieldOpt.get();
                if (!isMemberAccessible(field.modifiers(), field.owner(), composite, !field.isStatic(), context)) {
                    reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                    return ErrorType.INSTANCE;
                }
                MemberKind kind = field.isStatic()
                        ? MemberKind.STATIC_FIELD
                        : switch (composite.kind()) {
                    case CLASS -> MemberKind.CLASS_FIELD;
                    case STRUCT -> MemberKind.STRUCT_FIELD;
                    case ENUM -> MemberKind.ENUM_FIELD;
                    default -> MemberKind.UNION_FIELD;
                };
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

            Optional<CompositeSemanticType.PropertyInfo> propOpt = composite.resolvePropertyInHierarchy(memberName);
            if (propOpt.isPresent()) {
                CompositeSemanticType.PropertyInfo prop = propOpt.get();
                boolean onThis = expr.object() instanceof ThisExpression;
                if (!validatePropertyAccess(prop, composite, !prop.isStatic(), expr.identifier().pos(), context, expr, onThis)) {
                    return ErrorType.INSTANCE;
                }
                if (expr.safe() && !prop.type().isNullable()) {
                    model.diagnostics().error(
                            "E3068",
                            expr.identifier().pos(),
                            "Safe navigation '?.' cannot produce non-nullable type '" + prop.type().displayName() + "'."
                    );
                    return ErrorType.INSTANCE;
                }
                ResolvedMember member = new ResolvedMember(
                        MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter(), autoDeref
                );
                model.recordMember(expr, member);
                model.recordResolvedProperty(expr, prop);
                return prop.type();
            }

            if (!userMethods.isEmpty() || !genericMethods.isEmpty()) {
                if (!context.isExpectingCallee()) {
                    model.diagnostics().error(
                            "E3067",
                            expr.identifier().pos(),
                            "Method '" + memberName + "' must be called with '()'."
                    );
                    return ErrorType.INSTANCE;
                }
                SemanticType placeholderSig = !userMethods.isEmpty()
                        ? userMethods.getFirst().signature()
                        : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
                ResolvedMember member = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, placeholderSig, true, true, autoDeref
                );
                model.recordMember(expr, member);
                return member.type();
            }
        }

        // Caso 2.5: reflexão em dummy estático (.fieldCount, .fields, .hasField, .get, .typeOf).
        if (baseType instanceof CompositeSemanticType staticDummy && staticDummy.isDummy()) {
            ResolvedMember staticDummyMem = resolveStaticDummyReflectionMember(memberName, autoDeref);
            if (staticDummyMem != null) {
                if (staticDummyMem.isMethod() && !context.isExpectingCallee()) {
                    model.diagnostics().error("E3067", expr.identifier().pos(), "Dummy method '" + memberName + "' must be called with '()'.");
                    return ErrorType.INSTANCE;
                }
                if (expr.safe() && !staticDummyMem.isMethod() && !staticDummyMem.type().isNullable()) {
                    model.diagnostics().error("E3068", expr.identifier().pos(), "Safe navigation '?.' cannot produce non-nullable type '" + staticDummyMem.type().displayName() + "'.");
                    return ErrorType.INSTANCE;
                }
                model.recordMember(expr, staticDummyMem);
                return staticDummyMem.type();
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

    private ResolvedMember resolveStaticDummyReflectionMember(String memberName, boolean autoDeref) {
        return switch (memberName) {
            case "fieldCount" -> new ResolvedMember(
                    MemberKind.DUMMY_FIELD_COUNT, "fieldCount", PrimitiveType.ULONG, false, true, autoDeref
            );
            case "fields" -> new ResolvedMember(
                    MemberKind.DUMMY_FIELDS, "fields", TypeCompatibility.STRING_SLICE_TYPE, false, true, autoDeref
            );
            case "hasField" -> new ResolvedMember(
                    MemberKind.DUMMY_HAS, "hasField",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "get" -> new ResolvedMember(
                    MemberKind.DUMMY_GET, "get",
                    new FunctionSemanticType(DynamicValueType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "typeOf" -> new ResolvedMember(
                    MemberKind.DUMMY_TYPE_OF, "typeOf",
                    new FunctionSemanticType(StringSemanticType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            default -> null;
        };
    }

    private SemanticType resolveDynamicDummyMemberAccess(
            MemberAccessExpression expr,
            String memberName,
            boolean autoDeref,
            AnalysisContext context
    ) {
        if (!context.isWriteOnlyTarget()) {
            ResolvedMember refl = switch (memberName) {
                case "fieldCount" -> new ResolvedMember(
                        MemberKind.DUMMY_FIELD_COUNT, "fieldCount", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "fields" -> new ResolvedMember(
                        MemberKind.DUMMY_FIELDS, "fields", TypeCompatibility.STRING_SLICE_TYPE, false, true, autoDeref
                );
                case "hasField" -> new ResolvedMember(
                        MemberKind.DUMMY_HAS, "hasField",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.DUMMY_GET, "get",
                        new FunctionSemanticType(DynamicValueType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "typeOf" -> new ResolvedMember(
                        MemberKind.DUMMY_TYPE_OF, "typeOf",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.DUMMY_SET, "set",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "setIfAbsent" -> new ResolvedMember(
                        MemberKind.DUMMY_SET_IF_ABSENT, "setIfAbsent",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "remove" -> new ResolvedMember(
                        MemberKind.DUMMY_REMOVE, "remove",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "toString" -> new ResolvedMember(
                        MemberKind.BUILTIN_TO_STRING, "toString",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "hashCode" -> new ResolvedMember(
                        MemberKind.BUILTIN_HASH_CODE, "hashCode",
                        new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                        true, true, autoDeref
                );
                case "equals" -> new ResolvedMember(
                        MemberKind.BUILTIN_EQUALS, "equals",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                default -> null;
            };
            if (refl != null) {
                if (refl.isMethod()) {
                    if (context.isExpectingCallee()) {
                        model.recordMember(expr, refl);
                        return refl.type();
                    }
                    // If NOT called with '()', allow dynamic field of the same name (e.g. d.get = 5)
                } else {
                    if (expr.safe() && !refl.type().isNullable()) {
                        model.diagnostics().error("E3068", expr.identifier().pos(), "Safe navigation '?.' cannot produce non-nullable type '" + refl.type().displayName() + "'.");
                        return ErrorType.INSTANCE;
                    }
                    model.recordMember(expr, refl);
                    return refl.type();
                }
            }
        }

        ResolvedMember dynField = new ResolvedMember(
                MemberKind.DUMMY_DYNAMIC_FIELD, memberName, DynamicValueType.INSTANCE, false, false, autoDeref
        );
        model.recordMember(expr, dynField);
        return DynamicValueType.INSTANCE;
    }

    private SemanticType resolvePrimitiveStaticMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            AnalysisContext context
    ) {
        Optional<PrimitiveType> primOpt = PrimitiveType.fromTokenType(typeId.token().type());
        if (primOpt.isEmpty() || primOpt.get().isVoid()) {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Type '" + typeId.token().lexeme() + "' has no static members."
            );
            return ErrorType.INSTANCE;
        }
        PrimitiveType prim = primOpt.get();
        model.recordExpressionType(typeId, prim);

        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on primitive type '" + prim.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        String memberName = expr.identifier().lexeme();
        PrimitiveStaticMember psm = resolvePrimitiveStaticMember(prim, memberName);
        if (psm == null) {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Primitive type '" + prim.displayName() + "' has no static member named '" + memberName + "'."
            );
            return ErrorType.INSTANCE;
        }
        if (psm.isMethod() && !context.isExpectingCallee()) {
            model.diagnostics().error(
                    "E3067",
                    expr.identifier().pos(),
                    "Static method '" + prim.displayName() + "." + memberName + "' must be called with '()'."
            );
            return ErrorType.INSTANCE;
        }
        model.recordPrimitiveStaticMember(expr, psm);
        return psm.type();
    }

    private PrimitiveStaticMember resolvePrimitiveStaticMember(PrimitiveType prim, String name) {
        if ("BITS".equals(name)) {
            return new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.BITS, name, PrimitiveType.INT);
        }
        if ("BYTES".equals(name)) {
            return new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.BYTES, name, PrimitiveType.ULONG);
        }
        if (prim.isInteger()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                case "parse" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(prim, List.of(StringSemanticType.INSTANCE))
                );
                default -> null;
            };
        }
        if (prim.isFloating()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                case "MIN_NORMAL" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_NORMAL, name, prim);
                case "NaN" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.NAN, name, prim);
                case "INFINITY", "POSITIVE_INFINITY" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.POSITIVE_INFINITY, name, prim);
                case "NEGATIVE_INFINITY" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.NEGATIVE_INFINITY, name, prim);
                case "isNaN" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_NAN, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "isInfinite" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_INFINITE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "isFinite" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_FINITE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "parse" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(prim, List.of(StringSemanticType.INSTANCE))
                );
                default -> null;
            };
        }
        if (prim.isChar()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                default -> null;
            };
        }
        if (prim.isBoolean()) {
            if ("parse".equals(name)) {
                return new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE))
                );
            }
        }
        return null;
    }

    private SemanticType resolvePrimitiveStaticMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            PrimitiveStaticMember psm,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        FunctionSemanticType sig = (FunctionSemanticType) psm.type();
        List<SemanticType> expectedParams = sig.parameterTypes();
        if (rawArgs.size() != expectedParams.size()) {
            model.diagnostics().error(
                    "E3075",
                    call.pos(),
                    "Static method '" + psm.owner().displayName() + "." + psm.name() + "' expects "
                            + expectedParams.size() + " argument(s), got " + rawArgs.size() + "."
            );
            visitArguments(rawArgs, context);
            return sig.returnType();
        }
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression argExpr = rawArgs.get(i);
            SemanticType expected = expectedParams.get(i);
            SemanticType argType = visitExpression(argExpr, context.withoutCalleeAndExpectedType().withExpectedType(expected));
            if (!argType.isError()) {
                BigInteger intLit = extractIntLiteralValue(argExpr);
                DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(argExpr);
                if (!TypeCompatibility.isAssignable(expected, argType, intLit, floatLit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName() + "' to parameter of type '" + expected.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(argExpr, expected);
                }
            }
        }
        return sig.returnType();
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

        if (owner.isAnnotation()) {
            model.diagnostics().error(
                    "E1009",
                    expr.identifier().pos(),
                    "Annotation type '" + owner.name() + "' cannot be accessed as a value."
            );
            return ErrorType.INSTANCE;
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
        if (owner.isEnum()) {
            Optional<CompositeSemanticType.EnumVariantInfo> variantOpt = owner.resolveEnumVariant(memberName);
            if (variantOpt.isPresent()) {
                ResolvedMember member = new ResolvedMember(
                        MemberKind.ENUM_VARIANT, memberName, owner, false, true, false
                );
                model.recordMember(expr, member);
                model.recordResolvedEnumVariant(expr, variantOpt.get());
                return owner;
            }
        }
        Optional<FieldSymbol> fieldOpt = owner.resolveFieldInHierarchy(memberName);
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
            if (!isMemberAccessible(field.modifiers(), field.owner(), owner, false, context)) {
                reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_FIELD, memberName, field.type(), false, field.isConst(), false
            );
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        Optional<CompositeSemanticType.PropertyInfo> staticPropOpt = owner.resolvePropertyInHierarchy(memberName);
        if (staticPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = staticPropOpt.get();
            if (!prop.isStatic()) {
                model.diagnostics().error(
                        "E3083",
                        expr.identifier().pos(),
                        "Cannot access instance property '" + memberName + "' on type '" + owner.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            if (!validatePropertyAccess(prop, owner, false, expr.identifier().pos(), context, expr, false)) {
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter(), false
            );
            model.recordMember(expr, member);
            model.recordResolvedProperty(expr, prop);
            return prop.type();
        }

        List<FunctionSymbol> staticMethods = owner.resolveStaticMethodsInHierarchy(memberName);
        List<GenericFunctionTemplate> genericStaticMethods = owner.resolveGenericStaticMethodsInHierarchy(memberName);
        if (!staticMethods.isEmpty() || !genericStaticMethods.isEmpty()) {
            if (!context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Static method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            SemanticType placeholderSig = !staticMethods.isEmpty()
                    ? staticMethods.getFirst().signature()
                    : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_METHOD, memberName, placeholderSig, true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        if (!owner.resolveInstanceMethodsInHierarchy(memberName).isEmpty()
                || !owner.resolveGenericInstanceMethodsInHierarchy(memberName).isEmpty()) {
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

        if (callee instanceof SuperExpression superExpr) {
            model.diagnostics().error(
                    "E3082",
                    superExpr.pos(),
                    "'super(...)' constructor call must be the first statement of a class constructor."
            );
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        if (callee instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();

            // 0. Chamada com argumentos de tipo explícitos ou diamond: foo<int>(x), Pair<int, string>(1, "a"), Pair<>(1, "a").
            if (call.hasExplicitTypeArguments()) {
                return resolveExplicitGenericIdentifierCall(call, idExpr, rawArgs, context);
            }

            // 1. Variável local ou parâmetro (ponteiro de função).
            Optional<VariableSymbol> localVar = resolveNonModuleVariable(context.scope(), name);
            if (localVar.isPresent()) {
                VariableSymbol sym = localVar.get();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 2. Membro do tipo atual ou herdado (campo funcional ou método sem 'this.').
            if (context.currentType() != null) {
                CompositeSemanticType owner = context.currentType();
                List<FunctionSymbol> memberMethods = new ArrayList<>();
                if (context.isThisAllowed()) {
                    memberMethods.addAll(owner.resolveInstanceMethodsInHierarchy(name));
                }
                memberMethods.addAll(owner.resolveStaticMethodsInHierarchy(name));

                Optional<FieldSymbol> fieldOpt = owner.resolveFieldInHierarchy(name);
                if (fieldOpt.isPresent()
                        && (fieldOpt.get().type() instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(fieldOpt.get().type()) || memberMethods.isEmpty())) {
                    FieldSymbol field = fieldOpt.get();
                    if (!field.isStatic() && !context.isThisAllowed()) {
                        model.diagnostics().error("E3083", idExpr.pos(), "Cannot access instance field '" + name + "' from a static context.");
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!isMemberAccessible(field.modifiers(), field.owner(), owner, !field.isStatic(), context)) {
                        reportInaccessibleMember(idExpr.pos(), "Field", name, field.owner());
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    model.recordSymbol(idExpr, field);
                    model.recordExpressionType(idExpr, field.type());
                    return checkCallableValueCall(field.type(), rawArgs, callee.pos(), context);
                }

                Optional<CompositeSemanticType.PropertyInfo> propOpt = owner.resolvePropertyInHierarchy(name);
                if (propOpt.isPresent()
                        && (propOpt.get().type() instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(propOpt.get().type()) || memberMethods.isEmpty())) {
                    CompositeSemanticType.PropertyInfo prop = propOpt.get();
                    if (!prop.isStatic() && !context.isThisAllowed()) {
                        model.diagnostics().error("E3083", idExpr.pos(), "Cannot access instance property '" + name + "' from a static context.");
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!validatePropertyAccess(prop, owner, !prop.isStatic(), idExpr.pos(), context, idExpr, true)) {
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    model.recordResolvedProperty(idExpr, prop);
                    model.recordExpressionType(idExpr, prop.type());
                    return checkCallableValueCall(prop.type(), rawArgs, callee.pos(), context);
                }
                List<GenericFunctionTemplate> genMemberMethods = new ArrayList<>();
                if (context.isThisAllowed()) {
                    genMemberMethods.addAll(owner.resolveGenericInstanceMethodsInHierarchy(name));
                }
                genMemberMethods.addAll(owner.resolveGenericStaticMethodsInHierarchy(name));

                if (!memberMethods.isEmpty() || !genMemberMethods.isEmpty()) {
                    List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsWithCandidates(rawArgs, memberMethods, context);
                    if (!memberMethods.isEmpty()) {
                        List<FunctionSymbol> accessible = filterAccessibleMethods(memberMethods, owner, context);
                        List<FunctionSymbol> pool = accessible.isEmpty() ? memberMethods : accessible;
                        OverloadResolver.ResolutionResult res = OverloadResolver.resolve(pool, callArgs);
                        if (!(res instanceof OverloadResolver.NoMatch) || genMemberMethods.isEmpty()) {
                            SemanticType ret = finishFunctionCallWithResult(call, idExpr, res, callArgs, call);
                            if (model.getSymbol(call).orElse(null) instanceof FunctionSymbol resolvedFn) {
                                CompositeSemanticType declOwner = model.getMemberOwner(resolvedFn).orElse(owner);
                                boolean isInst = !model.isStaticMethod(resolvedFn);
                                if (!isMemberAccessible(resolvedFn.modifiers(), declOwner, owner, isInst, context)) {
                                    reportInaccessibleMember(idExpr.pos(), "Method", resolvedFn.name(), declOwner);
                                    return ErrorType.INSTANCE;
                                }
                            }
                            return ret;
                        }
                    }
                    return resolveGenericFunctionCallWithArgs(call, idExpr, null, genMemberMethods, List.of(), callArgs, context);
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

            // 4. Funções livres no módulo (concretas e genéricas/wildcard).
            List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
            List<GenericFunctionTemplate> localGenFuncs = model.resolveLocalGenericFunctions(name);
            if (!candidates.isEmpty() || !localGenFuncs.isEmpty()) {
                List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsWithCandidates(rawArgs, candidates, context);
                if (!candidates.isEmpty()) {
                    OverloadResolver.ResolutionResult res = OverloadResolver.resolve(candidates, callArgs);
                    if (!(res instanceof OverloadResolver.NoMatch) || localGenFuncs.isEmpty()) {
                        return finishFunctionCallWithResult(call, idExpr, res, callArgs, call);
                    }
                }
                return resolveGenericFunctionCallWithArgs(call, idExpr, null, localGenFuncs, List.of(), callArgs, context);
            }

            // 5. Construtor na stack (ex.: Point(1, 2) ou Point() — apenas struct/union).
            Optional<TypeSymbol> typeOpt = context.scope().resolveType(name);
            if (typeOpt.isPresent()) {
                TypeSymbol typeSym = typeOpt.get();
                CompositeSemanticType composite = typeSym.type();
                model.recordSymbol(idExpr, typeSym);
                model.recordExpressionType(idExpr, composite);
                return resolveStackConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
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

            // 7. Funções importadas (explícito > módulo inteiro, concretas e genéricas/wildcard).
            List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
            List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
            if (!importedFuncs.isEmpty() || !importedGenFuncs.isEmpty()) {
                if (spansMultipleModules(importedFuncs)) {
                    reportAmbiguousImport(idExpr.pos(), name, importedFuncs);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsWithCandidates(rawArgs, importedFuncs, context);
                if (!importedFuncs.isEmpty()) {
                    OverloadResolver.ResolutionResult res = OverloadResolver.resolve(importedFuncs, callArgs);
                    if (!(res instanceof OverloadResolver.NoMatch) || importedGenFuncs.isEmpty()) {
                        return finishFunctionCallWithResult(call, idExpr, res, callArgs, call);
                    }
                }
                return resolveGenericFunctionCallWithArgs(call, idExpr, null, importedGenFuncs, List.of(), callArgs, context);
            }

            // 8. Construtor de tipo importado na stack.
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
                return resolveStackConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
            }

            model.diagnostics().error("E3073", idExpr.pos(), "Undefined function, variable, or type '" + name + "'.");
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        SemanticType calleeType = visitExpression(callee, context.withExpectingCallee(true));
        if (callee instanceof MemberAccessExpression mem) {
            Optional<PrimitiveStaticMember> maybePrim = model.getPrimitiveStaticMember(mem);
            if (maybePrim.isPresent() && maybePrim.get().isMethod()) {
                return resolvePrimitiveStaticMethodCall(call, mem, maybePrim.get(), rawArgs, context);
            }
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.MODULE_FUNCTION) {
                    return resolveModuleFunctionCall(call, mem, rawArgs, context);
                }
                if (member.kind() == MemberKind.MODULE_TYPE) {
                    Optional<Symbol> symOpt = model.getSymbol(mem);
                    if (symOpt.isPresent() && symOpt.get() instanceof TypeSymbol typeSym) {
                        if (call.hasExplicitTypeArguments()) {
                            model.diagnostics().error("E1010", mem.identifier().pos(), "Type '" + typeSym.name() + "' is not generic.");
                            visitArguments(rawArgs, context);
                            return ErrorType.INSTANCE;
                        }
                        return resolveStackConstructorCall(call, typeSym.type(), rawArgs, mem.identifier().pos(), context);
                    }
                    IdentifierExpression modId = (IdentifierExpression) mem.object();
                    SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
                    Optional<GenericTypeTemplate> tplOpt = targetModel.resolveLocalGenericType(mem.identifier().lexeme());
                    if (tplOpt.isPresent()) {
                        return resolveGenericStackConstructorCall(call, mem, tplOpt.get(), rawArgs, mem.identifier().pos(), context);
                    }
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                if (member.isMethod()) {
                    if (member.kind() == MemberKind.USER_METHOD || member.kind() == MemberKind.STATIC_METHOD) {
                        return resolveUserMethodCall(call, mem, member, rawArgs, context);
                    }
                    return resolveBuiltInMethodCall(call, mem, member, rawArgs, context);
                }
            }
        }

        if (calleeType == DynamicValueType.INSTANCE) {
            List<SemanticType> argTypes = new ArrayList<>(rawArgs.size());
            for (Expression arg : rawArgs) {
                argTypes.add(visitExpression(arg, context.withoutCalleeAndExpectedType()));
            }
            SemanticType retType = (context.expectedType() != null
                    && !context.expectedType().isError()
                    && context.expectedType() != DynamicValueType.INSTANCE)
                    ? context.expectedType()
                    : PrimitiveType.VOID;
            model.recordDynamicDummyCall(call, new FunctionSemanticType(retType, argTypes));
            return retType;
        }

        return checkCallableValueCall(calleeType, rawArgs, callee.pos(), context);
    }

    private SemanticType resolveStackConstructorCall(
            CallExpression call,
            CompositeSemanticType composite,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context
    ) {
        if (composite.isAnnotation()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E1009", pos, "Annotation type '" + composite.name() + "' cannot be instantiated.");
            return ErrorType.INSTANCE;
        }
        if (composite.isEnum()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E3058", pos, "Enum type '" + composite.name() + "' cannot be instantiated directly.");
            return ErrorType.INSTANCE;
        }
        if (composite.isReferenceType()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error(
                    "E3058",
                    pos,
                    "Reference type '" + composite.name() + "' cannot be allocated on the stack; use 'new "
                            + composite.name() + "(...)'."
            );
            return ErrorType.INSTANCE;
        }
        return resolveConstructorCall(call, composite, rawArgs, pos, context, false);
    }

    private SemanticType resolveUserMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        boolean isSuperCall = mem.object() instanceof SuperExpression;
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        CompositeSemanticType owner = extractCompositeOwner(rawObjType);
        if (owner == null) {
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        List<FunctionSymbol> allCandidates = member.kind() == MemberKind.STATIC_METHOD
                ? owner.resolveStaticMethodsInHierarchy(member.name())
                : owner.resolveInstanceMethodsInHierarchy(member.name());
        List<GenericFunctionTemplate> genericCandidates = member.kind() == MemberKind.STATIC_METHOD
                ? owner.resolveGenericStaticMethodsInHierarchy(member.name())
                : owner.resolveGenericInstanceMethodsInHierarchy(member.name());
        CompositeSemanticType effectiveReceiver = isSuperCall ? context.currentType() : owner;
        List<FunctionSymbol> accessibleCandidates = filterAccessibleMethods(allCandidates, effectiveReceiver, context);
        List<FunctionSymbol> candidates = accessibleCandidates.isEmpty() ? allCandidates : accessibleCandidates;

        List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsWithCandidates(rawArgs, candidates, context);

        if (call.hasExplicitTypeArguments()) {
            if (call.diamond()) {
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on method call '" + member.name() + "'.");
                return ErrorType.INSTANCE;
            }
            if (genericCandidates.isEmpty()) {
                model.diagnostics().error("E1010", mem.identifier().pos(), "Method '" + owner.name() + "." + member.name() + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, explicitTypeArgs, callArgs, context);
        }

        if (candidates.isEmpty() && !genericCandidates.isEmpty()) {
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, List.of(), callArgs, context);
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(candidates, callArgs);
        if (result instanceof OverloadResolver.NoMatch && !genericCandidates.isEmpty()) {
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, List.of(), callArgs, context);
        }
        if (result instanceof OverloadResolver.NoMatch && member.kind() == MemberKind.USER_METHOD) {
            ResolvedMember fallback = resolveBuiltInMember(owner, member.name(), member.autoDereferenced());
            if (fallback != null && fallback.isMethod()) {
                FunctionSemanticType sig = (FunctionSemanticType) fallback.type();
                if (callArgs.size() == sig.parameterTypes().size()) {
                    boolean matches = true;
                    for (int i = 0; i < callArgs.size(); i++) {
                        if (!TypeCompatibility.isAssignable(
                                sig.parameterTypes().get(i), callArgs.get(i).type(), callArgs.get(i).intLiteralValue(), callArgs.get(i).floatLiteral(), false)) {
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
                CompositeSemanticType declaringOwner = model.getMemberOwner(target).orElse(owner);
                boolean isInst = member.kind() != MemberKind.STATIC_METHOD;
                if (!isMemberAccessible(target.modifiers(), declaringOwner, effectiveReceiver, isInst, context)) {
                    reportInaccessibleMember(mem.identifier().pos(), "Method", target.name(), declaringOwner);
                    yield ErrorType.INSTANCE;
                }
                if (isSuperCall && target.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    model.diagnostics().error(
                            "E3088",
                            mem.identifier().pos(),
                            "Cannot directly invoke abstract method '" + target.name() + "' via 'super'."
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
                adaptCallFloatArguments(rawArgs, target.signature());
                if (isSuperCall) {
                    model.markSuperCall(call);
                }
                adaptCallFloatArguments(call.arguments(), target.signature());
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
                DecodedLiteral.FloatLiteral flit = extractFloatLiteral(argExpr);
                if (!TypeCompatibility.isAssignable(expected, argType, lit, flit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName() + "' to parameter of type '"
                                    + expected.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(argExpr, expected);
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
            AnalysisContext context,
            boolean isSuperConstructorCall
    ) {
        return resolveConstructorCallWithArgs(callNode, composite, evalCallArguments(rawArgs, context), pos, context, isSuperConstructorCall);
    }

    private SemanticType resolveConstructorCallWithArgs(
            ASTNode callNode,
            CompositeSemanticType composite,
            List<OverloadResolver.CallArgument> callArgs,
            Position pos,
            AnalysisContext context,
            boolean isSuperConstructorCall
    ) {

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
                CompositeSemanticType receiverForAccess = isSuperConstructorCall ? context.currentType() : composite;
                if (!isMemberAccessible(ctor.modifiers(), composite, receiverForAccess, !isSuperConstructorCall, context)) {
                    reportInaccessibleMember(pos, "Constructor", composite.name(), composite);
                    yield ErrorType.INSTANCE;
                }
                model.recordResolvedConstructor(callNode, ctor);
                if (callNode instanceof CallExpression callExpr) {
                    adaptCallFloatArguments(callExpr.arguments(), ctor.signature());
                    if (ctor.isVariadic()) {
                        recordVariadicMetadata(callExpr, ctor, callArgs);
                    }
                } else if (callNode instanceof NewObjectExpression newObj) {
                    adaptCallFloatArguments(newObj.arguments(), ctor.signature());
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
        OverloadResolver.CallArgument pipedArg = buildCallArgument(expr.left(), leftType);

        Expression right = expr.right();
        if (right instanceof IdentifierExpression idExpr) {
            return resolvePipelineIdentifierTarget(expr, idExpr, List.of(pipedArg), List.of(expr.left()), null, context);
        }

        if (right instanceof MemberAccessExpression memExpr) {
            return resolvePipelineMemberTarget(expr, memExpr, List.of(pipedArg), List.of(expr.left()), null, context);
        }

        if (right instanceof CallExpression rightCall) {
            List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(1 + rightCall.arguments().size());
            List<Expression> exprArgs = new ArrayList<>(1 + rightCall.arguments().size());
            callArgs.add(pipedArg);
            exprArgs.add(expr.left());
            for (Expression arg : rightCall.arguments()) {
                SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
                callArgs.add(buildCallArgument(arg, argType));
                exprArgs.add(arg);
            }

            if (rightCall.callee() instanceof IdentifierExpression idExpr) {
                SemanticType ret = resolvePipelineIdentifierTarget(expr, idExpr, callArgs, exprArgs, rightCall, context);
                model.recordExpressionType(rightCall, ret);
                return ret;
            }

            if (rightCall.callee() instanceof MemberAccessExpression memExpr) {
                SemanticType ret = resolvePipelineMemberTarget(expr, memExpr, callArgs, exprArgs, rightCall, context);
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

    private SemanticType resolvePipelineIdentifierTarget(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        String name = idExpr.token().lexeme();

        // 1. Local variable / parameter
        Optional<VariableSymbol> localVar = resolveNonModuleVariable(context.scope(), name);
        if (localVar.isPresent()) {
            VariableSymbol sym = localVar.get();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 2. Module global variable
        Optional<VariableSymbol> globalVar = model.moduleScope().resolveLocalVariable(name);
        if (globalVar.isPresent()) {
            VariableSymbol sym = globalVar.get();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 3. Local functions (concrete + generic)
        List<FunctionSymbol> localFuncs = context.scope().resolveFunctions(name);
        List<GenericFunctionTemplate> localGenFuncs = model.resolveLocalGenericFunctions(name);
        if (!localFuncs.isEmpty() || !localGenFuncs.isEmpty()) {
            return resolvePipelineFunctionPool(pipeExpr, idExpr, null, localFuncs, localGenFuncs, callArgs, exprArgs, rightCall, context);
        }

        // 4. Imported variables
        List<VariableSymbol> importedVars = model.resolveImportedVariables(name);
        if (!importedVars.isEmpty()) {
            if (importedVars.size() > 1) {
                reportAmbiguousImport(idExpr.pos(), name, importedVars);
                return ErrorType.INSTANCE;
            }
            VariableSymbol sym = importedVars.getFirst();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 5. Imported functions (concrete + generic)
        List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
        List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
        if (!importedFuncs.isEmpty() || !importedGenFuncs.isEmpty()) {
            if (spansMultipleModules(importedFuncs)) {
                reportAmbiguousImport(idExpr.pos(), name, importedFuncs);
                return ErrorType.INSTANCE;
            }
            return resolvePipelineFunctionPool(pipeExpr, idExpr, null, importedFuncs, importedGenFuncs, callArgs, exprArgs, rightCall, context);
        }

        model.diagnostics().error("E3073", idExpr.pos(), "Undefined function '" + name + "' in pipeline.");
        return ErrorType.INSTANCE;
    }

    private SemanticType resolvePipelineMemberTarget(
            PipelineExpression pipeExpr,
            MemberAccessExpression memExpr,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        SemanticType memType = visitExpression(memExpr, context.withExpectingCallee(true));
        Optional<ResolvedMember> maybeMember = model.getResolvedMember(memExpr);
        if (maybeMember.isPresent() && maybeMember.get().kind() == MemberKind.MODULE_FUNCTION) {
            IdentifierExpression modId = (IdentifierExpression) memExpr.object();
            SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
            String fnName = memExpr.identifier().lexeme();
            List<FunctionSymbol> visible = targetModel.moduleScope().resolveLocalFunctions(fnName).stream()
                    .filter(f -> !"main".equals(f.name()) && ImportBinder.isVisibleTo(f, targetModel.moduleId(), model.moduleId()))
                    .toList();
            List<GenericFunctionTemplate> visibleGen = targetModel.resolveLocalGenericFunctions(fnName).stream()
                    .filter(g -> g.isVisibleTo(model.moduleId()))
                    .toList();
            SemanticType ret = resolvePipelineFunctionPool(pipeExpr, null, memExpr, visible, visibleGen, callArgs, exprArgs, rightCall, context);
            if (model.getSymbol(pipeExpr).orElse(null) instanceof FunctionSymbol target) {
                model.registerExternalSymbol(target, targetModel.moduleId());
            }
            return ret;
        }
        return checkCallableValueWithArgs(memType, callArgs, memExpr.pos());
    }

    private SemanticType resolvePipelineFunctionPool(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<FunctionSymbol> candidates,
            List<GenericFunctionTemplate> genericCandidates,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        Position errPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
        List<SemanticType> explicitTypeArgs = (rightCall != null && rightCall.hasExplicitTypeArguments() && !rightCall.diamond())
                ? resolveExplicitTypeArguments(rightCall, context) : List.of();

        if (!explicitTypeArgs.isEmpty() || (candidates.isEmpty() && !genericCandidates.isEmpty())) {
            return resolvePipelineGenericPool(pipeExpr, idExpr, memExpr, genericCandidates, explicitTypeArgs, callArgs, exprArgs, rightCall, context);
        }

        OverloadResolver.ResolutionResult res = OverloadResolver.resolve(candidates, callArgs);
        if (res instanceof OverloadResolver.NoMatch && !genericCandidates.isEmpty()) {
            return resolvePipelineGenericPool(pipeExpr, idExpr, memExpr, genericCandidates, List.of(), callArgs, exprArgs, rightCall, context);
        }
        return switch (res) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(pipeExpr, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                adaptCallFloatArguments(exprArgs, target.signature());
                if (target.isVariadic() && rightCall != null) {
                    recordVariadicMetadata(rightCall, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        errPos,
                        "Ambiguous call to '" + fnName + "' matching: " + formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        errPos,
                        "No matching overload for '" + fnName + "(" + formatArgumentTypes(callArgs)
                                + ")'. Candidates: " + formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolvePipelineGenericPool(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        Position callPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), callPos, resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(pipeExpr, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                adaptCallFloatArguments(exprArgs, target.signature());
                if (target.isVariadic() && rightCall != null) {
                    recordVariadicMetadata(rightCall, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric _ -> {
                model.diagnostics().error("E3071", callPos, "Ambiguous call to generic function '" + fnName + "'.");
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    model.diagnostics().error(
                            "E3072",
                            callPos,
                            "No matching generic overload for '" + fnName + "(" + formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    @Override
    public SemanticType visitTernaryExpression(TernaryExpression expr, AnalysisContext context) {
        requireBooleanCondition(expr.condition(), context, "ternary");
        FlowBindings condFlow = flowOf(expr.condition());
        AnalysisContext branchCtx = context.expectedType() != null
                ? context.withExpectedType(context.expectedType())
                : context.withoutCalleeAndExpectedType();

        SemanticType thenType = visitExpression(expr.thenBranch(), withBindings(branchCtx, condFlow.whenTrue(), condFlow.hasSetWhenTrue()));
        FlowBindings thenFlow = flowOf(expr.thenBranch());
        SemanticType elseType = visitExpression(expr.elseBranch(), withBindings(branchCtx, condFlow.whenFalse(), condFlow.hasSetWhenFalse()));
        FlowBindings elseFlow = flowOf(expr.elseBranch());

        Map<String, VariableSymbol> wt = FlowBindings.intersectMap(
                FlowBindings.unionMap(condFlow.whenTrue(), thenFlow.whenTrue()),
                FlowBindings.unionMap(condFlow.whenFalse(), elseFlow.whenTrue())
        );
        Map<String, VariableSymbol> wf = FlowBindings.intersectMap(
                FlowBindings.unionMap(condFlow.whenTrue(), thenFlow.whenFalse()),
                FlowBindings.unionMap(condFlow.whenFalse(), elseFlow.whenFalse())
        );
        Map<HasSetKey, HasSetBinding> hwt = FlowBindings.intersectMap(
                FlowBindings.unionMap(condFlow.hasSetWhenTrue(), thenFlow.hasSetWhenTrue()),
                FlowBindings.unionMap(condFlow.hasSetWhenFalse(), elseFlow.hasSetWhenTrue())
        );
        Map<HasSetKey, HasSetBinding> hwf = FlowBindings.intersectMap(
                FlowBindings.unionMap(condFlow.hasSetWhenTrue(), thenFlow.hasSetWhenFalse()),
                FlowBindings.unionMap(condFlow.hasSetWhenFalse(), elseFlow.hasSetWhenFalse())
        );
        recordFlow(expr, new FlowBindings(wt, wf, hwt, hwf));

        return unifyBranchTypes(
                expr.condition().pos(),
                thenType, extractIntLiteralValue(expr.thenBranch()),
                elseType, extractIntLiteralValue(expr.elseBranch())
        );
    }

    @Override
    public SemanticType visitIndexExpression(IndexExpression expr, AnalysisContext context) {
        // Desambiguação de 'MyType[n]' ou 'T[n]' (alocação de array na stack de tipo usuário ou parâmetro genérico).
        if (expr.target() instanceof IdentifierExpression idExpr
                && !isValueIdentifierInScope(idExpr.token().lexeme(), context)) {
            SemanticType boundType = context.typeBindings().get(idExpr.token().lexeme());
            if (boundType != null) {
                model.recordExpressionType(idExpr, boundType);
                SemanticType sizeType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
                checkAllocationSize(expr.index().pos(), sizeType, extractIntLiteralValue(expr.index()));
                if (boundType.isVoid() || !model.layout().isSized(boundType)) {
                    model.diagnostics().error("E3055", idExpr.pos(), "Cannot allocate stack array of unsized type '" + boundType.displayName() + "'.");
                    return ErrorType.INSTANCE;
                }
                model.recordStackArrayAllocation(expr, boundType);
                return new SliceSemanticType(boundType);
            }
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
        BigInteger startLit = null;
        BigInteger endLit = null;

        if (expr.hasStart()) {
            SemanticType startType = visitExpression(expr.start(), context.withoutCalleeAndExpectedType());
            startLit = extractIntLiteralValue(expr.start());
            checkSliceBound(expr.start().pos(), startType, startLit, "start");
        }
        if (expr.hasEnd()) {
            SemanticType endType = visitExpression(expr.end(), context.withoutCalleeAndExpectedType());
            endLit = extractIntLiteralValue(expr.end());
            checkSliceBound(expr.end().pos(), endType, endLit, "end");
        }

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
                if (!expr.hasEnd()) {
                    model.diagnostics().error(
                            "E3052",
                            expr.operator().pos(),
                            "Slice on raw pointer type '" + targetType.displayName() + "' requires an explicit end index."
                    );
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
                    "Null assertion '!!' requires a nullable type (got '" + innerType.displayName() + "')."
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
        if (expr.statements().isEmpty() && context.expectedType() != null) {
            SemanticType exp = context.expectedType();
            if (exp == DummySemanticType.INSTANCE
                    || (exp instanceof CompositeSemanticType comp && (comp.isStruct() || comp.isUnion() || comp.isDummy()))) {
                model.recordEmptyBraceTarget(expr, exp);
                return exp;
            }
        }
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
        List<OverloadResolver.CallArgument> preEvalArgs = null;
        SemanticType targetType;

        if (expr.targetType() instanceof ParameterizedType pt && pt.isDiamond()) {
            preEvalArgs = evalCallArguments(expr.arguments(), context);
            if (!(pt.baseType() instanceof SimpleType baseSimple)) {
                model.diagnostics().error("E1010", pt.pos(), "Invalid generic base type in 'new' expression.");
                return ErrorType.INSTANCE;
            }
            Optional<GenericTypeTemplate> tplOpt = resolver(context).resolveGenericTypeTemplate(baseSimple);
            if (tplOpt.isEmpty()) {
                boolean alreadyReported = model.diagnostics().errors().stream()
                        .anyMatch(d -> d.pos().equals(baseSimple.type().pos()) || d.pos().equals(baseSimple.pos()));
                if (!alreadyReported) {
                    model.diagnostics().error("E1004", baseSimple.type().pos(), "Unknown generic type '" + baseSimple.type().lexeme() + "'.");
                }
                return ErrorType.INSTANCE;
            }
            targetType = model.genericInstantiator().inferDiamondType(
                    tplOpt.get(), context.expectedType(), preEvalArgs, pt.pos(), resolver(context)
            );
            model.recordType(expr.targetType(), targetType);
        } else {
            targetType = resolver(context).resolve(expr.targetType());
        }

        if (targetType.isError()) {
            if (preEvalArgs == null) visitArguments(expr.arguments(), context);
            return ErrorType.INSTANCE;
        }
        if (targetType.isVoid()) {
            if (preEvalArgs == null) visitArguments(expr.arguments(), context);
            model.diagnostics().error("E3057", expr.targetType().pos(), "Cannot allocate 'void' with 'new'.");
            return ErrorType.INSTANCE;
        }

        if (targetType instanceof CompositeSemanticType composite) {
            if (composite.isInterface()) {
                if (preEvalArgs == null) visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Cannot instantiate interface '" + composite.name() + "' with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (composite.isAbstract()) {
                if (preEvalArgs == null) visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Cannot instantiate abstract class '" + composite.name() + "' with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (composite.isEnum()) {
                if (preEvalArgs == null) visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Enum type '" + composite.name() + "' cannot be instantiated with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (!model.layout().isSized(composite)) {
                if (preEvalArgs == null) visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3055", expr.targetType().pos(), "Cannot allocate unsized type '" + composite.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            SemanticType constructed = preEvalArgs != null
                    ? resolveConstructorCallWithArgs(expr, composite, preEvalArgs, expr.pos(), context, false)
                    : resolveConstructorCall(expr, composite, expr.arguments(), expr.pos(), context, false);
            if (constructed.isError()) {
                return ErrorType.INSTANCE;
            }
            // Classes são referências gerenciadas implícitas (retornam 'Class' direto); structs/unions retornam 'T^'.
            return composite.isClass() ? composite : new ManagedRefSemanticType(composite);
        }

        if (preEvalArgs == null) visitArguments(expr.arguments(), context);
        model.diagnostics().error(
                "E3058",
                expr.pos(),
                "Object allocation with 'new " + targetType.displayName() + "(...)' requires a declared struct, union, or class type."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitNewArrayExpression(NewArrayExpression expr, AnalysisContext context) {
        SemanticType elemType = resolver(context).resolve(expr.elementType());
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
        SemanticType elemType = resolver(context).resolve(expr.elementType());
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
        SemanticType targetType = resolver(context).resolve(expr.targetType());
        AnalysisContext castExprCtx = context.withoutCalleeAndExpectedType();
        if (!targetType.isError() && (expr.expression() instanceof InitializerExpression
                || expr.expression() instanceof DummyLiteralExpression
                || expr.expression() instanceof CallExpression
                || (expr.expression() instanceof BlockExpression b && b.statements().isEmpty()))) {
            castExprCtx = castExprCtx.withExpectedType(targetType);
        }
        SemanticType sourceType = visitExpression(expr.expression(), castExprCtx);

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

        if (targetType instanceof PrimitiveType tp && tp.isFloating()) {
            adaptFloatLiteralIfUntyped(expr.expression(), tp);
        }
        model.recordCastKind(expr, kind);
        return targetType;
    }

    @Override
    public SemanticType visitSizeofExpression(SizeofExpression expr, AnalysisContext context) {
        SemanticType targetType;
        Position errPos;
        if (expr.isTypeQuery()) {
            errPos = expr.targetType().pos();
            if (expr.targetType() instanceof SimpleType st
                    && !st.isQualified()
                    && st.type().type() == TokenType.IDENTIFIER
                    && isValueIdentifierInScope(st.type().lexeme(), context)) {
                targetType = visitExpression(new IdentifierExpression(st.type()), context.withoutCalleeAndExpectedType());
            } else if (expr.targetType() instanceof SimpleType st
                    && st.isQualified()
                    && isQualifiedSizeofExpression(st, context)) {
                MemberAccessExpression memAccess = new MemberAccessExpression(
                        new IdentifierExpression(st.qualifier()), st.type(), false
                );
                targetType = visitExpression(memAccess, context.withoutCalleeAndExpectedType());
            } else {
                targetType = resolver(context).resolve(expr.targetType());
            }
        } else {
            errPos = expr.targetExpression().pos();
            targetType = visitExpression(expr.targetExpression(), context.withoutCalleeAndExpectedType());
        }
        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (!model.layout().isSized(targetType)) {
            model.diagnostics().error(
                    "E3060",
                    errPos,
                    "Cannot apply 'sizeof' to unsized type '" + targetType.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }
        model.recordSizeofType(expr, targetType);
        return PrimitiveType.ULONG;
    }

    private boolean isQualifiedSizeofExpression(SimpleType st, AnalysisContext context) {
        String qual = st.qualifier().lexeme();
        if (isValueIdentifierInScope(qual, context)) {
            return true;
        }
        Optional<SemanticModel> modAlias = model.getImportedModuleAlias(qual);
        if (modAlias.isPresent()) {
            SemanticModel m = modAlias.get();
            return m.moduleScope().resolveLocalVariable(st.type().lexeme()).isPresent()
                    && m.moduleScope().resolveLocalType(st.type().lexeme()).isEmpty();
        }
        return context.scope().resolveType(qual).isPresent()
                || !model.resolveImportedTypes(qual).isEmpty();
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
    public SemanticType visitInitializerExpression(InitializerExpression expr, AnalysisContext context) {
        SemanticType expected = context.expectedType();
        if (!(expected instanceof CompositeSemanticType target)
                || (!target.isStruct() && !target.isUnion() && !target.isDummy())) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Inline initializer '{ ... }' requires a target struct, union, or static dummy type."
            );
            return ErrorType.INSTANCE;
        }
        if (target.isRecord()) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Record type '" + target.name() + "' cannot use inline brace initializer; use its constructor."
            );
            return ErrorType.INSTANCE;
        }

        Map<FieldSymbol, Expression> fieldMap = new LinkedHashMap<>();
        List<FieldSymbol> instanceFields = target.instanceFields();

        if (expr.designated()) {
            if (target.isUnion() && expr.fields().size() > 1) {
                model.diagnostics().error("E3048", expr.pos(), "Union initializer for '" + target.name() + "' can initialize at most one field.");
            }
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                String fname = fi.fieldName().lexeme();
                Optional<FieldSymbol> fieldOpt = target.resolveField(fname);
                if (fieldOpt.isEmpty() || fieldOpt.get().isStatic()) {
                    visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error("E3066", fi.fieldName().pos(), "Type '" + target.name() + "' has no instance field named '" + fname + "'.");
                    continue;
                }
                FieldSymbol field = fieldOpt.get();
                if (!isMemberAccessible(field.modifiers(), field.owner(), target, true, context)) {
                    reportInaccessibleMember(fi.fieldName().pos(), "Field", fname, field.owner());
                }
                if (fieldMap.containsKey(field)) {
                    model.diagnostics().error("E3048", fi.fieldName().pos(), "Duplicate field '" + fname + "' in initializer for '" + target.name() + "'.");
                }
                SemanticType valType = visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                BigInteger intLit = extractIntLiteralValue(fi.value());
                DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(fi.value());
                if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.markZeroInitialized(fi.value());
                } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            fi.value().pos(),
                            "Cannot initialize field '" + fname + "' of type '" + field.type().displayName()
                                    + "' with value of type '" + valType.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(fi.value(), field.type());
                }
                fieldMap.put(field, fi.value());
            }
        } else {
            int maxAllowed = target.isUnion() ? Math.min(1, instanceFields.size()) : instanceFields.size();
            if (expr.fields().size() > maxAllowed) {
                model.diagnostics().error(
                        "E3048",
                        expr.pos(),
                        "Too many initializer values for '" + target.name() + "' (expected at most "
                                + maxAllowed + ", got " + expr.fields().size() + ")."
                );
            }
            for (int i = 0; i < expr.fields().size(); i++) {
                Expression valExpr = expr.fields().get(i).value();
                if (i >= maxAllowed) {
                    visitExpression(valExpr, context.withoutCalleeAndExpectedType());
                    continue;
                }
                FieldSymbol field = instanceFields.get(i);
                if (!isMemberAccessible(field.modifiers(), field.owner(), target, true, context)) {
                    reportInaccessibleMember(valExpr.pos(), "Field", field.name(), field.owner());
                }
                SemanticType valType = visitExpression(valExpr, context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                BigInteger intLit = extractIntLiteralValue(valExpr);
                DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(valExpr);
                if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.markZeroInitialized(valExpr);
                } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            valExpr.pos(),
                            "Cannot initialize field '" + field.name() + "' of type '" + field.type().displayName()
                                    + "' with value of type '" + valType.displayName() + "'."
                    );
                } else {
                    adaptFloatLiteralIfUntyped(valExpr, field.type());
                }
                fieldMap.put(field, valExpr);
            }
        }

        model.recordInitializerPlan(expr, new SemanticModel.InitializerPlan(target, fieldMap));
        return target;
    }

    @Override
    public SemanticType visitDummyLiteralExpression(DummyLiteralExpression expr, AnalysisContext context) {
        SemanticType expected = context.expectedType();

        // Case 1: Static dummy literal (e.g. User u = { username: "Fulano", registered: true };)
        if (expected instanceof CompositeSemanticType comp && comp.isDummy()) {
            Set<String> seen = new HashSet<>();
            List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
            for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
                String fname = fi.name().lexeme();
                if (!seen.add(fname)) {
                    model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dummy literal for '" + comp.name() + "'.");
                }
                Optional<FieldSymbol> fieldOpt = comp.resolveField(fname);
                if (fieldOpt.isEmpty()) {
                    if (fi.hasValue()) {
                        visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                    }
                    model.diagnostics().error("E3066", fi.name().pos(), "Static dummy '" + comp.name() + "' has no field named '" + fname + "'.");
                    continue;
                }
                FieldSymbol field = fieldOpt.get();
                if (fi.hasExplicitType()) {
                    SemanticType expType = resolver(context).resolve(fi.explicitType());
                    if (!expType.isError() && !expType.equals(field.type())) {
                        model.diagnostics().error(
                                "E3048",
                                fi.explicitType().pos(),
                                "Explicit type '" + expType.displayName() + "' does not match field '" + fname
                                        + "' of type '" + field.type().displayName() + "' in '" + comp.name() + "'."
                        );
                    }
                }
                if (fi.hasValue()) {
                    SemanticType valType = visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                    BigInteger intLit = extractIntLiteralValue(fi.value());
                    DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(fi.value());
                    if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                        model.markZeroInitialized(fi.value());
                    } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                fi.value().pos(),
                                "Cannot initialize field '" + fname + "' of type '" + field.type().displayName()
                                        + "' with value of type '" + valType.displayName() + "'."
                        );
                    } else {
                        adaptFloatLiteralIfUntyped(fi.value(), field.type());
                    }
                }
                plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, field.type(), field, fi.value()));
            }
            model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(comp, plans));
            return comp;
        }

        // Case 2: Structural dummy target (e.g. move({ x: 1.0f, y: 2.0f }))
        if (expected instanceof StructuralDummyType sd) {
            Map<String, StructuralDummyType.FieldSpec> reqByName = new LinkedHashMap<>();
            for (StructuralDummyType.FieldSpec fs : sd.fields()) {
                reqByName.put(fs.name(), fs);
            }
            Set<String> seen = new HashSet<>();
            List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
            for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
                String fname = fi.name().lexeme();
                if (!seen.add(fname)) {
                    model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dummy literal.");
                }
                StructuralDummyType.FieldSpec req = reqByName.get(fname);
                SemanticType fieldType = req != null ? req.type() : null;
                if (fi.hasExplicitType()) {
                    SemanticType explicit = resolver(context).resolve(fi.explicitType());
                    if (fieldType == null) fieldType = explicit;
                }
                if (fi.hasValue()) {
                    AnalysisContext valCtx = context.withoutCalleeAndExpectedType();
                    if (fieldType != null) valCtx = valCtx.withExpectedType(fieldType);
                    SemanticType valType = visitExpression(fi.value(), valCtx);
                    if (fieldType != null) {
                        BigInteger intLit = extractIntLiteralValue(fi.value());
                        DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(fi.value());
                        if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                            model.markZeroInitialized(fi.value());
                        } else if (!TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                            model.diagnostics().error(
                                    "E3048",
                                    fi.value().pos(),
                                    "Cannot initialize field '" + fname + "' of type '" + fieldType.displayName()
                                            + "' with value of type '" + valType.displayName() + "'."
                            );
                        } else {
                            adaptFloatLiteralIfUntyped(fi.value(), fieldType);
                        }
                    } else {
                        fieldType = valType;
                    }
                }
                if (req != null) {
                    plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, req.type(), null, fi.value()));
                }
            }
            for (StructuralDummyType.FieldSpec req : sd.fields()) {
                if (!seen.contains(req.name())) {
                    model.diagnostics().error(
                            "E3048",
                            expr.pos(),
                            "Missing required field '" + req.name() + "' of type '" + req.type().displayName()
                                    + "' for structural parameter '" + sd.displayName() + "'."
                    );
                }
            }
            model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(sd, plans));
            return sd;
        }

        // Case 3: Dynamic dummy literal ({ a: 1, float x: 2, int(int, int) sum: null })
        Set<String> seen = new HashSet<>();
        List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
        for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
            String fname = fi.name().lexeme();
            if (!seen.add(fname)) {
                model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dynamic dummy literal.");
            }
            SemanticType fieldType;
            if (fi.hasExplicitType()) {
                fieldType = resolver(context).resolve(fi.explicitType());
                if (fieldType.isVoid()) {
                    model.diagnostics().error("E2015", fi.explicitType().pos(), "Dummy field '" + fname + "' cannot have type 'void'.");
                    fieldType = ErrorType.INSTANCE;
                }
                if (fi.hasValue()) {
                    SemanticType valType = visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(fieldType));
                    BigInteger intLit = extractIntLiteralValue(fi.value());
                    DecodedLiteral.FloatLiteral floatLit = extractFloatLiteral(fi.value());
                    if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                        model.markZeroInitialized(fi.value());
                    } else if (!TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                fi.value().pos(),
                                "Cannot initialize dynamic dummy field '" + fname + "' of type '" + fieldType.displayName()
                                        + "' with value of type '" + valType.displayName() + "'."
                        );
                    } else {
                        adaptFloatLiteralIfUntyped(fi.value(), fieldType);
                    }
                }
            } else {
                SemanticType valType = visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                if (valType.isVoid()) {
                    model.diagnostics().error("E3042", fi.value().pos(), "Cannot initialize dynamic dummy field '" + fname + "' with 'void'.");
                    fieldType = ErrorType.INSTANCE;
                } else {
                    fieldType = valType;
                }
            }
            plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, fieldType, null, fi.value()));
        }
        model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(DummySemanticType.INSTANCE, plans));
        return DummySemanticType.INSTANCE;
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

    // ==================== Annotation Validation ====================

    private void validateAnnotations(List<AnnotationUse> annotations, AnnotationTarget target, AnalysisContext context) {
        if (annotations.isEmpty()) {
            return;
        }
        for (AnnotationUse use : annotations) {
            validateSingleAnnotation(use, target, context);
        }
    }

    private void validateSingleAnnotation(AnnotationUse use, AnnotationTarget target, AnalysisContext context) {
        CompositeSemanticType resolvedAnno = resolveAnnotationType(use);
        if (resolvedAnno != null) {
            model.recordResolvedAnnotation(use, resolvedAnno);
            validateUserAnnotationArguments(use, resolvedAnno, context);
            return;
        }

        // Intrínsecas embutidas do compilador (quando não sombreadas por uma 'annotation' declarada).
        if (use.nameSegments().size() == 1) {
            String name = use.simpleName();
            switch (name) {
                case "Override" -> {
                    if (target != AnnotationTarget.METHOD
                            && target != AnnotationTarget.PROPERTY
                            && target != AnnotationTarget.PROPERTY_ACCESSOR) {
                        model.diagnostics().error(
                                "E2052",
                                use.pos(),
                                "'@Override' can only be applied to instance methods or properties inside types."
                        );
                    }
                    if (!use.arguments().isEmpty()) {
                        model.diagnostics().error("E2056", use.pos(), "'@Override' does not accept any arguments.");
                    }
                    return;
                }
                case "Expose" -> {
                    if (target != AnnotationTarget.FIELD
                            && target != AnnotationTarget.PROPERTY
                            && target != AnnotationTarget.METHOD) {
                        model.diagnostics().error(
                                "E2066",
                                use.pos(),
                                "'@Expose' can only be applied to instance fields, properties, or methods inside types."
                        );
                    }
                    if (!use.arguments().isEmpty()) {
                        model.diagnostics().error("E2056", use.pos(), "'@Expose' does not accept any arguments.");
                    }
                    return;
                }
                case "Deprecated" -> {
                    validateIntrinsicStringAnnotation(use, Set.of("message", "since"), true, context);
                    return;
                }
                case "SuppressWarnings" -> {
                    validateIntrinsicStringAnnotation(use, Set.of("value"), false, context);
                    return;
                }
                default -> {
                }
            }
        }

        // Se resolveAnnotationType já não reportou erro específico (ex.: ambiguidade/visibilidade/não-annotation), reporta desconhecida.
        if (!didReportAnnotationResolutionError(use)) {
            model.diagnostics().error(
                    "E2053",
                    use.pos(),
                    "Unknown annotation '@" + use.qualifiedName() + "'."
            );
        }
    }

    private boolean didReportAnnotationResolutionError(AnnotationUse use) {
        for (var diag : model.diagnostics().errors()) {
            if (diag.pos().equals(use.pos())
                    && (diag.code().equals("E2053") || diag.code().equals("E2103") || diag.code().equals("E1008"))) {
                return true;
            }
        }
        return false;
    }

    private CompositeSemanticType resolveAnnotationType(AnnotationUse use) {
        List<Token> segs = use.nameSegments();
        if (segs.size() == 1) {
            String name = segs.getFirst().lexeme();
            Optional<TypeSymbol> local = model.moduleScope().resolveType(name);
            if (local.isPresent()) {
                return requireAnnotationKind(local.get().type(), use);
            }
            List<TypeSymbol> imported = model.resolveImportedTypes(name);
            if (imported.size() == 1) {
                return requireAnnotationKind(imported.getFirst().type(), use);
            }
            if (imported.size() > 1) {
                model.diagnostics().error(
                        "E1008",
                        use.pos(),
                        "Ambiguous annotation '" + name + "' imported from multiple modules."
                );
                return null;
            }
            return null;
        }

        if (segs.size() == 2) {
            String alias = segs.get(0).lexeme();
            String typeName = segs.get(1).lexeme();
            Optional<SemanticModel> targetOpt = model.getImportedModuleAlias(alias);
            if (targetOpt.isEmpty()) {
                return null;
            }
            SemanticModel targetModel = targetOpt.get();
            Optional<TypeSymbol> typeOpt = targetModel.moduleScope().resolveLocalType(typeName);
            if (typeOpt.isEmpty()) {
                return null;
            }
            TypeSymbol typeSym = typeOpt.get();
            if (!ImportBinder.isVisibleTo(typeSym, targetModel.moduleId(), model.moduleId())) {
                model.diagnostics().error(
                        "E2103",
                        use.pos(),
                        "Annotation '" + typeName + "' in module '" + targetModel.moduleId().qualifiedName()
                                + "' is not accessible from '" + model.moduleId().qualifiedName() + "'."
                );
                return null;
            }
            model.registerExternalSymbol(typeSym, targetModel.moduleId());
            model.importTypeMetadata(typeSym.type(), targetModel);
            return requireAnnotationKind(typeSym.type(), use);
        }

        model.diagnostics().error("E2053", use.pos(), "Invalid qualified annotation name '@" + use.qualifiedName() + "'.");
        return null;
    }

    private CompositeSemanticType requireAnnotationKind(CompositeSemanticType type, AnnotationUse use) {
        if (!type.isAnnotation()) {
            model.diagnostics().error(
                    "E2053",
                    use.pos(),
                    "Type '" + type.name() + "' is not an annotation."
            );
            return null;
        }
        return type;
    }

    private void validateIntrinsicStringAnnotation(
            AnnotationUse use,
            Set<String> allowedNames,
            boolean allowEmpty,
            AnalysisContext context
    ) {
        List<AnnotationUse.AnnotationArgument> args = use.arguments();
        if (args.isEmpty()) {
            if (!allowEmpty) {
                model.diagnostics().error("E2056", use.pos(), "'@" + use.simpleName() + "' requires an argument.");
            }
            return;
        }
        Set<String> seen = new HashSet<>();
        for (AnnotationUse.AnnotationArgument arg : args) {
            SemanticType valType = visitExpression(arg.value(), context.withExpectedType(StringSemanticType.INSTANCE));
            if (arg.isNamed()) {
                String argName = arg.name().lexeme();
                if (!allowedNames.contains(argName)) {
                    model.diagnostics().error("E2056", arg.name().pos(), "Unknown argument '" + argName + "' on '@" + use.simpleName() + "'.");
                } else if (!seen.add(argName)) {
                    model.diagnostics().error("E2056", arg.name().pos(), "Duplicate argument '" + argName + "' on '@" + use.simpleName() + "'.");
                }
            }
            if (!isCompileTimeConstant(arg.value())) {
                model.diagnostics().error("E2057", arg.value().pos(), "Annotation argument must be a compile-time constant.");
            } else if (!valType.isError() && valType != StringSemanticType.INSTANCE) {
                model.diagnostics().error("E2056", arg.value().pos(), "Argument to '@" + use.simpleName() + "' must be a 'string'.");
            }
        }
    }

    private void validateUserAnnotationArguments(
            AnnotationUse use,
            CompositeSemanticType annoType,
            AnalysisContext context
    ) {
        List<AnnotationUse.AnnotationArgument> args = use.arguments();
        List<FieldSymbol> fields = annoType.instanceFields();
        Set<String> suppliedFields = new HashSet<>();

        if (args.size() == 1 && !args.getFirst().isNamed()) {
            AnnotationUse.AnnotationArgument arg = args.getFirst();
            FieldSymbol targetField = annoType.resolveField("value").orElse(null);
            if (targetField == null && fields.size() == 1) {
                targetField = fields.getFirst();
            }
            if (targetField == null) {
                visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                model.diagnostics().error(
                        "E2056",
                        arg.value().pos(),
                        "Annotation '@" + annoType.name()
                                + "' does not support positional argument; declare a single field or a 'value' field, or use named arguments."
                );
                return;
            }
            suppliedFields.add(targetField.name());
            validateAnnotationArgumentValue(annoType, targetField, arg.value(), context);
        } else {
            for (AnnotationUse.AnnotationArgument arg : args) {
                if (!arg.isNamed()) {
                    visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error("E2056", arg.value().pos(), "Expected named annotation argument 'name = value'.");
                    continue;
                }
                String argName = arg.name().lexeme();
                if (!suppliedFields.add(argName)) {
                    model.diagnostics().error(
                            "E2056",
                            arg.name().pos(),
                            "Duplicate argument '" + argName + "' in annotation '@" + annoType.name() + "'."
                    );
                }
                Optional<FieldSymbol> fieldOpt = annoType.resolveField(argName);
                if (fieldOpt.isEmpty()) {
                    visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error(
                            "E2056",
                            arg.name().pos(),
                            "Annotation '@" + annoType.name() + "' has no field named '" + argName + "'."
                    );
                    continue;
                }
                validateAnnotationArgumentValue(annoType, fieldOpt.get(), arg.value(), context);
            }
        }

        for (FieldSymbol field : fields) {
            if (!suppliedFields.contains(field.name()) && !model.hasFieldDefault(field)) {
                model.diagnostics().error(
                        "E2056",
                        use.pos(),
                        "Missing required argument '" + field.name() + "' in annotation '@" + annoType.name() + "'."
                );
            }
        }
    }

    private void validateAnnotationArgumentValue(
            CompositeSemanticType annoType,
            FieldSymbol field,
            Expression valueExpr,
            AnalysisContext context
    ) {
        SemanticType valType = visitExpression(valueExpr, context.withExpectedType(field.type()));
        if (!isCompileTimeConstant(valueExpr)) {
            model.diagnostics().error(
                    "E2057",
                    valueExpr.pos(),
                    "Argument for annotation field '" + annoType.name() + "." + field.name()
                            + "' must be a compile-time constant."
            );
            return;
        }
        if (!TypeCompatibility.isAssignable(field.type(), valType, extractIntLiteralValue(valueExpr), extractFloatLiteral(valueExpr), false)) {
            model.diagnostics().error(
                    "E2056",
                    valueExpr.pos(),
                    "Incompatible value of type '" + valType.displayName() + "' for annotation field '"
                            + annoType.name() + "." + field.name() + "' of type '" + field.type().displayName() + "'."
            );
        }
    }

    private boolean isCompileTimeConstant(Expression expr) {
        return switch (expr) {
            case LiteralExpression lit -> !(model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.NullLiteral);
            case UnaryExpression u -> {
                TokenType op = u.operator().type();
                yield (op == TokenType.PLUS || op == TokenType.DASH || op == TokenType.BANG || op == TokenType.BIT_NOT)
                        && isCompileTimeConstant(u.operand());
            }
            case BinaryExpression bin -> model.getFoldedString(bin).isPresent()
                    || (isCompileTimeConstant(bin.left()) && isCompileTimeConstant(bin.right()));
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> v.isConst();
                        case FieldSymbol f -> f.isConst() && f.isStatic();
                        default -> false;
                    })
                    .orElse(false);
            case MemberAccessExpression mem -> model.getPrimitiveStaticMember(mem)
                    .map(psm -> !psm.isMethod())
                    .orElseGet(() -> model.getResolvedMember(mem)
                            .map(m -> m.readOnly() && (m.kind() == MemberKind.STATIC_FIELD
                                    || m.kind() == MemberKind.MODULE_VARIABLE
                                    || m.kind() == MemberKind.ENUM_VARIANT))
                            .orElse(false));
            default -> false;
        };
    }

    // ==================== Visibility & Member Helpers ====================

    private boolean isMemberAccessible(
            Set<TokenType> memberModifiers,
            CompositeSemanticType declaringOwner,
            CompositeSemanticType receiverType,
            boolean isInstanceMember,
            AnalysisContext context
    ) {
        CompositeSemanticType callerType = context.currentType();
        if (callerType == declaringOwner) {
            return true;
        }
        if (memberModifiers.contains(TokenType.KW_PRIVATE)) {
            return false;
        }
        boolean sameOrChildDir = declaringOwner.ownerModule().isInternalVisibleTo(model.moduleId());
        if (memberModifiers.contains(TokenType.KW_INTERNAL)) {
            return sameOrChildDir;
        }
        boolean isSubclass = callerType != null && callerType.isSubtypeOf(declaringOwner);
        boolean protectedAllowed = isSubclass
                && (!isInstanceMember || receiverType == null || receiverType.isSubtypeOf(callerType));
        if (memberModifiers.contains(TokenType.KW_PROTECTED)) {
            return protectedAllowed;
        }
        if (memberModifiers.contains(TokenType.KW_FAMILY)) {
            return sameOrChildDir || protectedAllowed;
        }
        return true;
    }

    private List<FunctionSymbol> filterAccessibleMethods(
            List<FunctionSymbol> methods,
            CompositeSemanticType receiverType,
            AnalysisContext context
    ) {
        List<FunctionSymbol> accessible = new ArrayList<>(methods.size());
        for (FunctionSymbol fn : methods) {
            CompositeSemanticType declOwner = model.getMemberOwner(fn).orElse(receiverType);
            boolean isInst = !model.isStaticMethod(fn);
            if (isMemberAccessible(fn.modifiers(), declOwner, receiverType, isInst, context)) {
                accessible.add(fn);
            }
        }
        return accessible;
    }

    private boolean canWriteAutoGetOnlyInConstructor(
            CompositeSemanticType.PropertyInfo prop,
            boolean isOnOwnThis,
            AnalysisContext context
    ) {
        return isOnOwnThis
                && prop.isAutoGetOnly()
                && context.currentFunction() != null
                && model.isConstructor(context.currentFunction())
                && context.currentType() == prop.owner();
    }

    private boolean validatePropertyAccess(
            CompositeSemanticType.PropertyInfo prop,
            CompositeSemanticType receiverType,
            boolean isInstanceMember,
            Position pos,
            AnalysisContext context,
            ASTNode accessNode,
            boolean isOnOwnThis
    ) {
        if (context.isWriteOnlyTarget()) {
            return validatePropertyWrite(prop, receiverType, isInstanceMember, pos, context, accessNode, isOnOwnThis);
        }
        Optional<FunctionSymbol> getterOpt = prop.getter();
        if (getterOpt.isEmpty()) {
            model.diagnostics().error(
                    "E3089",
                    pos,
                    "Property '" + prop.name() + "' of '" + prop.owner().name() + "' is write-only and has no 'get' accessor."
            );
            return false;
        }
        FunctionSymbol getter = getterOpt.get();
        CompositeSemanticType declOwner = model.getMemberOwner(getter).orElse(prop.owner());
        if (!isMemberAccessible(getter.modifiers(), declOwner, receiverType, isInstanceMember, context)) {
            reportInaccessibleMember(pos, "Property getter", prop.name(), declOwner);
            return false;
        }
        return true;
    }

    private boolean validatePropertyWrite(
            CompositeSemanticType.PropertyInfo prop,
            CompositeSemanticType receiverType,
            boolean isInstanceMember,
            Position pos,
            AnalysisContext context,
            ASTNode accessNode,
            boolean isOnOwnThis
    ) {
        if (prop.setter().isEmpty()) {
            if (canWriteAutoGetOnlyInConstructor(prop, isOnOwnThis, context)) {
                model.markDirectPropertyBackingWrite(accessNode);
                return true;
            }
            model.diagnostics().error(
                    "E3030",
                    pos,
                    "Property '" + prop.name() + "' of '" + prop.owner().name() + "' is read-only and has no 'set' accessor."
            );
            return false;
        }
        FunctionSymbol setter = prop.setter().get();
        CompositeSemanticType declOwner = model.getMemberOwner(setter).orElse(prop.owner());
        if (!isMemberAccessible(setter.modifiers(), declOwner, receiverType, isInstanceMember, context)) {
            reportInaccessibleMember(pos, "Property setter", prop.name(), declOwner);
            return false;
        }
        return true;
    }

    private boolean validatePropertyWriteForCompound(
            CompositeSemanticType.PropertyInfo prop,
            Expression targetExpr,
            Position opPos,
            AnalysisContext context
    ) {
        CompositeSemanticType receiverType = prop.owner();
        boolean isOnOwnThis = targetExpr instanceof IdentifierExpression;
        if (targetExpr instanceof MemberAccessExpression mem) {
            isOnOwnThis = mem.object() instanceof ThisExpression;
            SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
            CompositeSemanticType extracted = extractCompositeOwner(rawObjType);
            if (extracted != null) {
                receiverType = mem.object() instanceof SuperExpression ? context.currentType() : extracted;
            }
            if (mem.object() instanceof SuperExpression && prop.setter().isPresent()
                    && prop.setter().get().modifiers().contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error("E3088", opPos, "Cannot directly invoke abstract property setter '" + prop.name() + "' via 'super'.");
                return false;
            }
        }
        return validatePropertyWrite(prop, receiverType, !prop.isStatic(), opPos, context, targetExpr, isOnOwnThis);
    }

    private void reportInaccessibleMember(Position pos, String kindLabel, String name, CompositeSemanticType owner) {
        model.diagnostics().error(
                "E3084",
                pos,
                kindLabel + " '" + name + "' of '" + owner.name() + "' is not accessible from this context."
        );
    }

    private static boolean isWeakCompatible(SemanticType type) {
        return type.isError()
                || type instanceof ManagedRefSemanticType
                || type == ObjectSemanticType.INSTANCE
                || type == DummySemanticType.INSTANCE
                || (type instanceof CompositeSemanticType comp && comp.isReferenceType());
    }


    // ==================== Flow-Scoping Helpers ====================

    private FlowBindings flowOf(Expression expr) {
        return expressionFlows.getOrDefault(expr, FlowBindings.EMPTY);
    }

    private void recordFlow(Expression expr, FlowBindings flow) {
        if (!flow.isEmpty()) {
            expressionFlows.put(expr, flow);
        }
    }

    private AnalysisContext withBindings(
            AnalysisContext base,
            Map<String, VariableSymbol> bindings,
            Map<HasSetKey, HasSetBinding> hasSetBindings
    ) {
        if (bindings.isEmpty() && hasSetBindings.isEmpty()) {
            return base;
        }
        Scope child = new Scope(ScopeKind.BLOCK, base.scope());
        for (VariableSymbol sym : bindings.values()) {
            child.declareVariable(sym);
        }
        if (!hasSetBindings.isEmpty()) {
            scopeHasSetBindings.put(child, new LinkedHashMap<>(hasSetBindings));
        }
        return base.withScope(child);
    }

    private void declareFlowBindingsIntoScope(
            Map<String, VariableSymbol> bindings,
            Map<HasSetKey, HasSetBinding> hasSetBindings,
            Scope targetScope
    ) {
        for (VariableSymbol sym : bindings.values()) {
            targetScope.declareVariable(sym);
        }
        if (!hasSetBindings.isEmpty()) {
            scopeHasSetBindings.computeIfAbsent(targetScope, _ -> new LinkedHashMap<>()).putAll(hasSetBindings);
        }
    }

    private Optional<HasSetBinding> resolveHasSetBinding(Scope scope, Object receiver, String name) {
        HasSetKey key = new HasSetKey(receiver, name);
        for (Scope cur = scope; cur != null; cur = cur.parent()) {
            Map<HasSetKey, HasSetBinding> map = scopeHasSetBindings.get(cur);
            if (map != null && map.containsKey(key)) {
                return Optional.of(map.get(key));
            }
        }
        return Optional.empty();
    }

    private Optional<VariableSymbol> resolveVariableForHasSet(String name, AnalysisContext context) {
        Optional<VariableSymbol> local = resolveNonModuleVariable(context.scope(), name);
        if (local.isPresent()) {
            return local;
        }
        return model.moduleScope().resolveLocalVariable(name);
    }

    private boolean canStatementCompleteNormally(Statement stmt) {
        return switch (stmt) {
            case ReturnStatement _, BreakStatement _, ContinueStatement _, YieldStatement _ -> false;
            case BlockStatement block -> {
                for (Statement s : block.statements()) {
                    if (!canStatementCompleteNormally(s)) {
                        yield false;
                    }
                }
                yield true;
            }
            case IfStatement ifStmt -> {
                if (ifStmt.elseBranch() == null) {
                    yield true;
                }
                yield canStatementCompleteNormally(ifStmt.thenBranch())
                        || canStatementCompleteNormally(ifStmt.elseBranch());
            }
            case LabeledStatement labeled -> canStatementCompleteNormally(labeled.statement());
            default -> true;
        };
    }

    private boolean containsDirectBreak(Statement stmt) {
        return switch (stmt) {
            case BreakStatement b -> b.label() == null;
            case BlockStatement block -> block.statements().stream().anyMatch(this::containsDirectBreak);
            case IfStatement ifStmt -> containsDirectBreak(ifStmt.thenBranch())
                    || (ifStmt.elseBranch() != null && containsDirectBreak(ifStmt.elseBranch()));
            case LabeledStatement labeled -> containsDirectBreak(labeled.statement());
            default -> false;
        };
    }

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
        if ("field".equals(name)
                && context.currentProperty() != null
                && context.currentProperty().hasBackingField()) {
            return true;
        }
        if (context.currentType() != null) {
            if (context.currentType().resolveFieldInHierarchy(name).isPresent()) {
                return true;
            }
            if (context.currentType().resolvePropertyInHierarchy(name).isPresent()) {
                return true;
            }
            if (context.currentType().isEnum() && context.currentType().resolveEnumVariant(name).isPresent()) {
                return true;
            }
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
        adaptBinaryFloatLiterals(expr, result);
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
        if ((left == StringSemanticType.INSTANCE && !right.isVoid())
                || (right == StringSemanticType.INSTANCE && !left.isVoid())) {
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
        SemanticType result = checkSubTypes(expr.operator().pos(), left, leftLit, right, rightLit);
        adaptBinaryFloatLiterals(expr, result);
        return result;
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
        SemanticType result = checkNumericTypes(expr.operator(), left, leftLit, right, rightLit);
        adaptBinaryFloatLiterals(expr, result);
        return result;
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
                    "Left-hand side of '??' must be nullable."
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
        Optional<SemanticType> commonRef = findCommonReferenceSupertype(left, right);
        if (commonRef.isPresent()) {
            return commonRef.get();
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
        if (areOoReferenceComparable(left, right)) {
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
        Optional<SemanticType> commonRef = findCommonReferenceSupertype(left, right);
        if (commonRef.isPresent()) {
            return commonRef.get();
        }
        model.diagnostics().error(
                "E3085",
                pos,
                "Incompatible branch types: '" + left.displayName() + "' and '" + right.displayName() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private Optional<SemanticType> findCommonReferenceSupertype(SemanticType left, SemanticType right) {
        boolean leftRef = left == ObjectSemanticType.INSTANCE
                || (left instanceof CompositeSemanticType lc && lc.isReferenceType());
        boolean rightRef = right == ObjectSemanticType.INSTANCE
                || (right instanceof CompositeSemanticType rc && rc.isReferenceType());
        if (!leftRef || !rightRef) {
            return Optional.empty();
        }
        if (TypeCompatibility.isAssignable(right, left, null, false)) {
            return Optional.of(right);
        }
        if (TypeCompatibility.isAssignable(left, right, null, false)) {
            return Optional.of(left);
        }
        if (left instanceof CompositeSemanticType lc && lc.isClass()
                && right instanceof CompositeSemanticType rc && rc.isClass()) {
            Set<CompositeSemanticType> ancestors = Collections.newSetFromMap(new IdentityHashMap<>());
            CompositeSemanticType cur = lc;
            while (cur != null && ancestors.add(cur)) {
                cur = cur.superClass().orElse(null);
            }
            cur = rc;
            Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            while (cur != null && visited.add(cur)) {
                if (ancestors.contains(cur)) {
                    return Optional.of(cur);
                }
                cur = cur.superClass().orElse(null);
            }
        }
        return Optional.of(ObjectSemanticType.INSTANCE);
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
        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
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
                adaptCallFloatArguments(argExprs, target.signature());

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
        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
        SemanticType ret = checkCallableValueWithArgs(calleeType, callArgs, calleePos);
        FunctionSemanticType fnSig = null;
        if (calleeType instanceof FunctionSemanticType f) fnSig = f;
        else if (calleeType instanceof ManagedRefSemanticType(SemanticType rt) && rt instanceof FunctionSemanticType f) fnSig = f;
        if (fnSig != null) {
            adaptCallFloatArguments(rawArgs, fnSig);
        }
        return ret;
    }

    private SemanticType checkCallableValueWithArgs(
            SemanticType calleeType,
            List<OverloadResolver.CallArgument> callArgs,
            Position calleePos
    ) {
        if (calleeType.isError()) {
            return ErrorType.INSTANCE;
        }
        FunctionSemanticType fnType;
        if (calleeType instanceof FunctionSemanticType directFn) {
            fnType = directFn;
        } else if (calleeType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType delegateFn) {
            fnType = delegateFn;
        } else {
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
            if (!TypeCompatibility.isAssignable(params.get(i), arg.type(), arg.intLiteralValue(), arg.floatLiteral(), false)) {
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
        FunctionSemanticType unwrappedExpectedFn = null;
        if (expectedType instanceof FunctionSemanticType f) {
            unwrappedExpectedFn = f;
        } else if (expectedType instanceof ManagedRefSemanticType(SemanticType t) && t instanceof FunctionSemanticType f) {
            unwrappedExpectedFn = f;
        }
        if (unwrappedExpectedFn != null) {
            FunctionSemanticType expectedFn = unwrappedExpectedFn;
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

    private boolean isWritableOwnConstFieldInConstructor(FieldSymbol field, AnalysisContext context) {
        return !field.isStatic()
                && context.currentFunction() != null
                && model.isConstructor(context.currentFunction())
                && context.currentType() == field.owner()
                && (!model.hasFieldDefault(field) || field.owner().isEnum() || field.owner().isRecord());
    }

    private boolean isModifiableLValue(Expression expr, AnalysisContext context) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> !v.isConst();
                        case FieldSymbol f -> !f.isConst() || isWritableOwnConstFieldInConstructor(f, context);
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
                        if (m.kind() == MemberKind.PROPERTY || m.kind() == MemberKind.HAS_SET_BINDING) {
                            return false;
                        }
                        if (m.readOnly()) {
                            return mem.object() instanceof ThisExpression
                                    && model.getResolvedField(mem)
                                    .map(f -> isWritableOwnConstFieldInConstructor(f, context))
                                    .orElse(false);
                        }
                        if (m.kind() == MemberKind.STATIC_FIELD
                                || m.kind() == MemberKind.MODULE_VARIABLE
                                || m.kind() == MemberKind.CLASS_FIELD
                                || m.kind() == MemberKind.DUMMY_DYNAMIC_FIELD) {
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
                        if (m.kind() == MemberKind.PROPERTY || m.kind() == MemberKind.HAS_SET_BINDING) {
                            return false;
                        }
                        if (forbidConst && m.readOnly()) {
                            return false;
                        }
                        if (m.kind() == MemberKind.STATIC_FIELD
                                || m.kind() == MemberKind.MODULE_VARIABLE
                                || m.kind() == MemberKind.CLASS_FIELD) {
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
                && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.IntLiteral(BigInteger value1)) {
            return value1;
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand) && operand instanceof LiteralExpression lit
                && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())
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

    private LiteralExpression unwrapUntypedFloatLiteralNode(Expression expr) {
        if (expr instanceof LiteralExpression lit
                && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral) {
            return lit;
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand)
                && (operator.type() == TokenType.DASH || operator.type() == TokenType.PLUS)
                && operand instanceof LiteralExpression lit
                && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral) {
            return lit;
        }
        return null;
    }

    private DecodedLiteral.FloatLiteral extractFloatLiteral(Expression expr) {
        LiteralExpression lit = unwrapUntypedFloatLiteralNode(expr);
        if (lit == null) {
            return null;
        }
        return model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral fl ? fl : null;
    }

    private void adaptFloatLiteralIfUntyped(Expression expr, SemanticType targetType) {
        if (!(targetType instanceof PrimitiveType tp) || !tp.isFloating()) {
            return;
        }
        LiteralExpression lit = unwrapUntypedFloatLiteralNode(expr);
        if (lit == null) {
            return;
        }
        if (model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral fl && tp.fitsFloat(fl)) {
            model.recordAdaptedFloatLiteral(lit, tp);
        }
    }

    private void adaptCallFloatArguments(List<Expression> argExprs, FunctionSemanticType sig) {
        List<SemanticType> params = sig.parameterTypes();
        int fixedCount = sig.variadic() ? params.size() - 1 : params.size();
        for (int i = 0; i < Math.min(argExprs.size(), fixedCount); i++) {
            adaptFloatLiteralIfUntyped(argExprs.get(i), params.get(i));
        }
        if (sig.variadic() && !params.isEmpty()) {
            SemanticType elemType = sig.variadicElementType();
            for (int i = fixedCount; i < argExprs.size(); i++) {
                adaptFloatLiteralIfUntyped(argExprs.get(i), elemType);
            }
        }
    }

    private void adaptBinaryFloatLiterals(BinaryExpression expr, SemanticType resultType) {
        if (resultType instanceof PrimitiveType tp && tp.isFloating()) {
            adaptFloatLiteralIfUntyped(expr.left(), tp);
            adaptFloatLiteralIfUntyped(expr.right(), tp);
        }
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

        List<GenericFunctionTemplate> genFuncs = targetModel.resolveLocalGenericFunctions(memberName);
        if (!genFuncs.isEmpty()) {
            List<GenericFunctionTemplate> visibleGen = genFuncs.stream()
                    .filter(g -> g.isVisibleTo(consumerMod))
                    .toList();
            if (!visibleGen.isEmpty()) {
                if (context.isExpectingCallee()) {
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, new FunctionSemanticType(ErrorType.INSTANCE, List.of()), true, true, false
                    ));
                    return ErrorType.INSTANCE;
                }
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Generic function '" + memberName + "' cannot be used as a raw function pointer without calling it."
                );
                return ErrorType.INSTANCE;
            }
            sawInaccessible = true;
        }

        Optional<GenericTypeTemplate> genTypeOpt = targetModel.resolveLocalGenericType(memberName);
        if (genTypeOpt.isPresent()) {
            if (genTypeOpt.get().isVisibleTo(consumerMod)) {
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_TYPE, memberName, ErrorType.INSTANCE, false, true, false
                ));
                return ErrorType.INSTANCE;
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
        List<GenericFunctionTemplate> visibleGen = targetModel.resolveLocalGenericFunctions(fnName).stream()
                .filter(g -> g.isVisibleTo(model.moduleId()))
                .toList();

        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);

        if (call.hasExplicitTypeArguments()) {
            if (call.diamond()) {
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on function call '" + fnName + "'.");
                return ErrorType.INSTANCE;
            }
            if (visibleGen.isEmpty()) {
                model.diagnostics().error("E1010", mem.identifier().pos(), "Function '" + modId.token().lexeme() + "." + fnName + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);
            return resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, explicitTypeArgs, callArgs, context);
        }

        if (visible.isEmpty() && !visibleGen.isEmpty()) {
            return resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, List.of(), callArgs, context);
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(visible, callArgs);
        if (result instanceof OverloadResolver.NoMatch && !visibleGen.isEmpty()) {
            return resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, List.of(), callArgs, context);
        }
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                model.registerExternalSymbol(target, targetModel.moduleId());
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                adaptCallFloatArguments(rawArgs, target.signature());
                adaptCallFloatArguments(call.arguments(), target.signature());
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

    // ==================== Generics Call & Template Helpers ====================

    private List<OverloadResolver.CallArgument> evalCallArguments(List<Expression> rawArgs, AnalysisContext context) {
        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(buildCallArgument(arg, argType));
        }
        return callArgs;
    }

    private List<OverloadResolver.CallArgument> evalCallArgumentsWithCandidates(
            List<Expression> rawArgs,
            List<FunctionSymbol> candidates,
            AnalysisContext context
    ) {
        List<FunctionSymbol> arityMatching = candidates.stream()
                .filter(c -> c.isVariadic()
                        ? rawArgs.size() >= c.signature().minArity()
                        : rawArgs.size() == c.signature().parameterTypes().size())
                .toList();
        List<SemanticType> paramHints = (arityMatching.size() == 1)
                ? arityMatching.getFirst().signature().parameterTypes()
                : null;
        boolean hintVariadic = arityMatching.size() == 1 && arityMatching.getFirst().isVariadic();

        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression arg = rawArgs.get(i);
            AnalysisContext argCtx = context.withoutCalleeAndExpectedType();
            if (paramHints != null && (arg instanceof InitializerExpression || arg instanceof DummyLiteralExpression
                    || (arg instanceof BlockExpression b && b.statements().isEmpty()))) {
                SemanticType hint = i < paramHints.size()
                        ? paramHints.get(i)
                        : (hintVariadic && !paramHints.isEmpty() ? paramHints.getLast() : null);
                if (hint != null) {
                    argCtx = argCtx.withExpectedType(hint);
                }
            }
            SemanticType argType = visitExpression(arg, argCtx);
            callArgs.add(buildCallArgument(arg, argType));
        }
        return callArgs;
    }

    private OverloadResolver.CallArgument buildCallArgument(Expression arg, SemanticType argType) {
        return new OverloadResolver.CallArgument(argType, extractIntLiteralValue(arg), extractFloatLiteral(arg));
    }

    private List<SemanticType> resolveExplicitTypeArguments(CallExpression call, AnalysisContext context) {
        TypeResolver r = resolver(context);
        List<SemanticType> out = new ArrayList<>(call.typeArguments().size());
        for (MarType argAst : call.typeArguments()) {
            out.add(r.resolve(argAst));
        }
        return out;
    }

    private Optional<GenericTypeTemplate> resolveGenericTypeTemplateFromExpr(Expression objExpr, AnalysisContext context) {
        if (objExpr instanceof IdentifierExpression idExpr) {
            Optional<GenericTypeTemplate> tplOpt = resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(idExpr.token(), false)
            );
            if (tplOpt.isEmpty()) {
                boolean alreadyReported = model.diagnostics().errors().stream()
                        .anyMatch(d -> d.pos().equals(idExpr.pos()));
                if (!alreadyReported) {
                    model.diagnostics().error("E1010", idExpr.pos(), "Type '" + idExpr.token().lexeme() + "' is not a generic type.");
                }
            }
            return tplOpt;
        }
        if (objExpr instanceof MemberAccessExpression modMem && modMem.object() instanceof IdentifierExpression modId) {
            Optional<GenericTypeTemplate> tplOpt = resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(modId.token(), modMem.identifier(), false)
            );
            if (tplOpt.isEmpty()) {
                boolean alreadyReported = model.diagnostics().errors().stream()
                        .anyMatch(d -> d.pos().equals(modMem.identifier().pos()) || d.pos().equals(modId.pos()));
                if (!alreadyReported) {
                    model.diagnostics().error("E1010", modMem.identifier().pos(), "Type '" + modMem.identifier().lexeme() + "' is not a generic type.");
                }
            }
            return tplOpt;
        }
        model.diagnostics().error("E1010", objExpr.pos(), "Type arguments can only be applied to a generic type or function name.");
        return Optional.empty();
    }

    private SemanticType resolveExplicitGenericIdentifierCall(
            CallExpression call,
            IdentifierExpression idExpr,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        String name = idExpr.token().lexeme();

        if (call.diamond()) {
            Optional<GenericTypeTemplate> tplOpt = resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(idExpr.token(), false)
            );
            if (tplOpt.isPresent()) {
                return resolveGenericStackConstructorCall(call, idExpr, tplOpt.get(), rawArgs, idExpr.pos(), context);
            }
            visitArguments(rawArgs, context);
            boolean alreadyReported = model.diagnostics().errors().stream()
                    .anyMatch(d -> d.pos().equals(idExpr.pos()));
            if (!alreadyReported) {
                model.diagnostics().error("E1011", idExpr.pos(), "Diamond '<>' is only valid on generic type constructors.");
            }
            return ErrorType.INSTANCE;
        }

        List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);

        // 1. Generic method in current type
        if (context.currentType() != null) {
            CompositeSemanticType owner = context.currentType();
            List<GenericFunctionTemplate> genMemberMethods = new ArrayList<>();
            if (context.isThisAllowed()) {
                genMemberMethods.addAll(owner.resolveGenericInstanceMethodsInHierarchy(name));
            }
            genMemberMethods.addAll(owner.resolveGenericStaticMethodsInHierarchy(name));
            if (!genMemberMethods.isEmpty()) {
                List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
                SemanticType ret = resolveGenericFunctionCallWithArgs(
                        call, idExpr, null, genMemberMethods, explicitTypeArgs, callArgs, context
                );
                if (model.getSymbol(call).orElse(null) instanceof FunctionSymbol resolvedFn) {
                    CompositeSemanticType declOwner = model.getMemberOwner(resolvedFn).orElse(owner);
                    boolean isInst = !model.isStaticMethod(resolvedFn);
                    if (!isMemberAccessible(resolvedFn.modifiers(), declOwner, owner, isInst, context)) {
                        reportInaccessibleMember(idExpr.pos(), "Method", resolvedFn.name(), declOwner);
                        return ErrorType.INSTANCE;
                    }
                }
                return ret;
            }
        }

        // 2. Local generic free function
        List<GenericFunctionTemplate> localGenFuncs = model.resolveLocalGenericFunctions(name);
        if (!localGenFuncs.isEmpty()) {
            List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
            return resolveGenericFunctionCallWithArgs(call, idExpr, null, localGenFuncs, explicitTypeArgs, callArgs, context);
        }

        // 3. Local generic type stack constructor (e.g. Pair<int, string>(1, "a"))
        Optional<GenericTypeTemplate> localGenType = model.resolveLocalGenericType(name);
        if (localGenType.isPresent()) {
            return resolveGenericStackConstructorCall(call, idExpr, localGenType.get(), rawArgs, idExpr.pos(), context);
        }

        // 4. Imported generic free function
        List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
        if (!importedGenFuncs.isEmpty()) {
            List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
            return resolveGenericFunctionCallWithArgs(call, idExpr, null, importedGenFuncs, explicitTypeArgs, callArgs, context);
        }

        // 5. Imported generic type stack constructor
        List<GenericTypeTemplate> importedGenTypes = model.resolveImportedGenericTypes(name);
        if (importedGenTypes.size() == 1) {
            return resolveGenericStackConstructorCall(call, idExpr, importedGenTypes.getFirst(), rawArgs, idExpr.pos(), context);
        }
        if (importedGenTypes.size() > 1) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E1008", idExpr.pos(), "Ambiguous generic type '" + name + "' imported from multiple modules.");
            return ErrorType.INSTANCE;
        }

        visitArguments(rawArgs, context);
        boolean knownNonGeneric = !context.scope().resolveFunctions(name).isEmpty()
                || context.scope().resolveType(name).isPresent()
                || !model.resolveImportedFunctions(name).isEmpty()
                || !model.resolveImportedTypes(name).isEmpty();
        if (knownNonGeneric) {
            model.diagnostics().error("E1010", idExpr.pos(), "'" + name + "' is not generic and cannot take type arguments.");
        } else {
            model.diagnostics().error("E3073", idExpr.pos(), "Undefined generic function or type '" + name + "'.");
        }
        return ErrorType.INSTANCE;
    }

    private SemanticType resolveGenericStackConstructorCall(
            CallExpression call,
            ASTNode calleeNode,
            GenericTypeTemplate template,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
        SemanticType specialized;
        if (call.diamond()) {
            specialized = model.genericInstantiator().inferDiamondType(
                    template, context.expectedType(), callArgs, pos, resolver(context)
            );
        } else {
            List<SemanticType> explicitArgs = resolveExplicitTypeArguments(call, context);
            specialized = model.genericInstantiator().instantiateType(template, explicitArgs, pos);
        }
        if (!(specialized instanceof CompositeSemanticType composite)) {
            return ErrorType.INSTANCE;
        }
        TypeSymbol typeSym = new TypeSymbol(composite);
        model.recordSymbol(calleeNode, typeSym);
        if (calleeNode instanceof Expression e) {
            model.recordExpressionType(e, composite);
        }
        if (composite.isAnnotation()) {
            model.diagnostics().error("E1009", pos, "Annotation type '" + composite.name() + "' cannot be instantiated.");
            return ErrorType.INSTANCE;
        }
        if (composite.isEnum()) {
            model.diagnostics().error("E3058", pos, "Enum type '" + composite.name() + "' cannot be instantiated directly.");
            return ErrorType.INSTANCE;
        }
        if (composite.isReferenceType()) {
            model.diagnostics().error(
                    "E3058",
                    pos,
                    "Reference type '" + composite.name() + "' cannot be allocated on the stack; use 'new "
                            + composite.name() + "(...)'."
            );
            return ErrorType.INSTANCE;
        }
        return resolveConstructorCallWithArgs(call, composite, callArgs, pos, context, false);
    }

    private SemanticType resolveGenericFunctionCallWithArgs(
            CallExpression call,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            AnalysisContext context
    ) {
        Position callPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), callPos, resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(call, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric ambiguous -> {
                String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
                model.diagnostics().error("E3071", callPos, "Ambiguous call to generic function '" + fnName + "'.");
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
                    model.diagnostics().error(
                            "E3072",
                            callPos,
                            "No matching generic overload for '" + fnName + "(" + formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveGenericMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            CompositeSemanticType owner,
            CompositeSemanticType effectiveReceiver,
            boolean isSuperCall,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            AnalysisContext context
    ) {
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), mem.identifier().pos(), resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                CompositeSemanticType declaringOwner = model.getMemberOwner(target).orElse(owner);
                boolean isInst = member.kind() != MemberKind.STATIC_METHOD;
                if (!isMemberAccessible(target.modifiers(), declaringOwner, effectiveReceiver, isInst, context)) {
                    reportInaccessibleMember(mem.identifier().pos(), "Method", target.name(), declaringOwner);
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
                if (isSuperCall) {
                    model.markSuperCall(call);
                }
                adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric _ -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to generic method '" + owner.name() + "." + member.name() + "'."
                );
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    model.diagnostics().error(
                            "E3072",
                            mem.identifier().pos(),
                            "No matching generic overload for '" + owner.name() + "." + member.name()
                                    + "(" + formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType finishFunctionCallWithResult(
            Expression recordOwner,
            IdentifierExpression calleeId,
            OverloadResolver.ResolutionResult result,
            List<OverloadResolver.CallArgument> callArgs,
            CallExpression callNodeForVarargs
    ) {
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(calleeId, target);
                model.recordSymbol(recordOwner, target);
                model.recordExpressionType(calleeId, target.signature());
                if (callNodeForVarargs != null) {
                    adaptCallFloatArguments(callNodeForVarargs.arguments(), target.signature());
                }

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
}
