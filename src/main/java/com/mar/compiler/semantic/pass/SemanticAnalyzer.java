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
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.util.*;
import com.mar.compiler.semantic.pass.SemanticAnnotationValidator.AnnotationTarget;

public final class SemanticAnalyzer implements ASTVisitor<SemanticType, AnalysisContext> {

    private static final Set<TokenType> ACCESS_MODIFIERS = EnumSet.of(
            TokenType.KW_PUBLIC,
            TokenType.KW_PRIVATE,
            TokenType.KW_PROTECTED,
            TokenType.KW_INTERNAL,
            TokenType.KW_FAMILY
    );

    static final Object THIS_RECEIVER_KEY = new Object();

    record HasSetKey(Object receiver, String name) {
    }

    record FlowBindings(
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

    final SemanticModel model;

    final TypeResolver typeResolver;

    final SemanticAnnotationValidator annoVal;
    final SemanticPatternAnalyzer patPass;
    final SemanticMemberResolver memRes;
    final SemanticCallAnalyzer callPass;
    final SemanticDummyAnalyzer dummyPass;
    final SemanticExceptionAnalyzer excPass;
    final SemanticAsmAnalyzer asmPass;

    private final Map<Expression, FlowBindings> expressionFlows = new IdentityHashMap<>();

    final Map<Scope, Map<HasSetKey, HasSetBinding>> scopeHasSetBindings = new IdentityHashMap<>();

    private final Deque<List<SemanticModel.GenericHasBinding>> activeGenericHasBindings = new ArrayDeque<>();
    private final Deque<Set<String>> activeSuppressedWarnings = new ArrayDeque<>();
    enum ConstructorPrologueKind {
        NONE,
        BEFORE_SUPER,
        BEFORE_THIS
    }

    private final Deque<Integer> activePlatformMasks = new ArrayDeque<>();
    private final Deque<ConstructorPrologueKind> ctorPrologueStack = new ArrayDeque<>();
    private final Set<VariableSymbol> uninitializedLocals = Collections.newSetFromMap(new IdentityHashMap<>());

    public SemanticAnalyzer(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
        this.annoVal = new SemanticAnnotationValidator(this);
        this.patPass = new SemanticPatternAnalyzer(this);
        this.memRes = new SemanticMemberResolver(this);
        this.callPass = new SemanticCallAnalyzer(this);
        this.dummyPass = new SemanticDummyAnalyzer(this);
        this.excPass = new SemanticExceptionAnalyzer(this);
        this.asmPass = new SemanticAsmAnalyzer(this);
    }

    public void analyze(List<Statement> topLevelDeclarations) {
        List<Statement> activeDecls = new ArrayList<>(topLevelDeclarations.size());
        for (Statement stmt : topLevelDeclarations) {
            if (PlatformFilter.isActive(stmt, model.layout().platform())) {
                activeDecls.add(stmt);
            }
        }
        topLevelDeclarations = activeDecls;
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
                pushPlatformMask(varDecl);
                try {
                    varDecl.accept(this, moduleContext);
                } finally {
                    popPlatformMask();
                }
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
                pushPlatformMask(stmt);
                try {
                    stmt.accept(this, moduleContext);
                } finally {
                    popPlatformMask();
                }
            }
        }

        // 4. Analisa os corpos das funções livres concretas (pula genéricas / com wildcards).
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof FunctionDeclarationStatement fn && !fn.isGeneric() && model.getSymbol(fn).isPresent()) {
                pushPlatformMask(fn);
                try {
                    fn.accept(this, moduleContext);
                } finally {
                    popPlatformMask();
                }
            }
        }

        // 5. Worklist de monomorfização: analisa especializações de tipos e funções geradas sob demanda.
        while (model.hasPendingSpecializations()) {
            for (GenericSpecialization.TypeSpecialization spec : model.drainPendingTypeSpecializations()) {
                SemanticModel defModel = spec.template().declaringModel();
                Scope baseScope = (defModel != null && defModel != model) ? defModel.moduleScope() : model.moduleScope();
                AnalysisContext specCtx = moduleContext.withScope(baseScope).withTypeBindings(spec.bindings());
                List<SemanticModel.GenericHasBinding> hasBindings = model.getSpecializationHasBindings(spec.clonedAst());
                activeGenericHasBindings.push(hasBindings);
                model.pushTemplateContext(defModel);
                model.diagnostics().pushInstantiationContext(
                        spec.template().ownerModule(),
                        spec.concreteType().displayName()
                );
                try {
                    spec.clonedAst().accept(this, specCtx);
                } finally {
                    model.diagnostics().popInstantiationContext();
                    model.popTemplateContext(defModel);
                    activeGenericHasBindings.pop();
                }
            }
            for (GenericSpecialization.FunctionSpecialization spec : model.drainPendingFunctionSpecializations()) {
                SemanticModel defModel = spec.template().declaringModel();
                Scope baseScope = (defModel != null && defModel != model) ? defModel.moduleScope() : model.moduleScope();
                AnalysisContext specCtx = moduleContext.withScope(baseScope).withTypeBindings(spec.bindings());
                if (spec.template().isMemberMethod()) {
                    specCtx = specCtx.forType(baseScope, spec.template().ownerType())
                            .withTypeBindings(spec.bindings());
                }
                List<SemanticModel.GenericHasBinding> hasBindings = model.getSpecializationHasBindings(spec.clonedAst());
                activeGenericHasBindings.push(hasBindings);
                model.pushTemplateContext(defModel);
                String fnInstDesc = (spec.template().ownerType() != null
                        ? spec.template().ownerType().displayName() + "."
                        : "") + spec.concreteSymbol().name();
                model.diagnostics().pushInstantiationContext(spec.template().ownerModule(), fnInstDesc);
                try {
                    spec.clonedAst().accept(this, specCtx);
                } finally {
                    model.diagnostics().popInstantiationContext();
                    model.popTemplateContext(defModel);
                    activeGenericHasBindings.pop();
                }
            }
        }
    }

    TypeResolver resolver(AnalysisContext context) {
        return typeResolver.withBindings(context.typeBindings()).withEnclosingType(context.currentType());
    }

    private void validateAnnotationsFiltered(
            List<AnnotationUse> annotations,
            AnnotationTarget target,
            AnalysisContext context
    ) {
        if (annotations == null || annotations.isEmpty()) {
            return;
        }
        List<AnnotationUse> filtered = PlatformFilter.withoutBuiltinPlatformMetaAnnotations(annotations);
        if (!filtered.isEmpty()) {
            annoVal.validateAnnotations(filtered, target, context);
        }
    }

    int currentPlatformMask() {
        return activePlatformMasks.isEmpty() ? PlatformFilter.MASK_ALL : activePlatformMasks.peek();
    }

    private void pushPlatformMask(Statement stmt) {
        int parent = currentPlatformMask();
        int own = PlatformFilter.getEffectivePlatformMask(stmt);
        activePlatformMasks.push(parent & own);
    }

    private void popPlatformMask() {
        if (!activePlatformMasks.isEmpty()) {
            activePlatformMasks.pop();
        }
    }

    ConstructorPrologueKind currentConstructorPrologue() {
        return ctorPrologueStack.isEmpty() ? ConstructorPrologueKind.NONE : ctorPrologueStack.peek();
    }

    boolean isInConstructorPrologue() {
        return currentConstructorPrologue() != ConstructorPrologueKind.NONE;
    }

    void checkPlatformIsolation(Object symbol, String kind, String name, Position pos) {
        if (symbol == null) {
            return;
        }
        int symMask = model.getSymbolPlatformMask(symbol);
        if (symMask == PlatformFilter.MASK_ALL) {
            return;
        }
        int useMask = currentPlatformMask();
        if ((useMask & ~symMask) != 0) {
            model.diagnostics().error(
                    "E2073",
                    pos,
                    kind + " '" + name + "' is restricted to '@Platform(" + PlatformFilter.formatMask(symMask)
                            + ")' and cannot be referenced from '" + PlatformFilter.formatMask(useMask)
                            + "' context (declare an '@Expect' contract or restrict the caller with '@Platform')."
            );
        }
    }

    private void pushLocalSuppressed(List<AnnotationUse> annotations) {
        Set<String> keys = new HashSet<>();
        if (annotations != null) {
            for (AnnotationUse use : annotations) {
                if (use.nameSegments().size() == 1 && "SuppressWarnings".equals(use.simpleName())) {
                    for (AnnotationUse.AnnotationArgument arg : use.arguments()) {
                        if (arg.value() instanceof LiteralExpression lit && lit.token().type() == TokenType.STRING_LIT) {
                            DiagnosticBag tmp = new DiagnosticBag();
                            LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(lit.token(), tmp);
                            if (!tmp.hasErrors() && dec.decoded() instanceof DecodedLiteral.StringLiteral sl) {
                                keys.add(sl.value().toLowerCase(java.util.Locale.ROOT));
                            }
                        }
                    }
                }
            }
        }
        activeSuppressedWarnings.push(keys);
    }

    private void popLocalSuppressed() {
        if (!activeSuppressedWarnings.isEmpty()) {
            activeSuppressedWarnings.pop();
        }
    }

    boolean isLocalWarningSuppressed(String code, String alias) {
        String c = code.toLowerCase(java.util.Locale.ROOT);
        String a = alias.toLowerCase(java.util.Locale.ROOT);
        for (Set<String> frame : activeSuppressedWarnings) {
            if (frame.contains("all") || frame.contains(c) || frame.contains(a)) {
                return true;
            }
        }
        return false;
    }

    void checkDeprecated(Object key, String kind, String name, Position pos) {
        if (key == null || isLocalWarningSuppressed("W2012", "deprecated")) {
            return;
        }
        model.getDeprecatedInfo(key).ifPresent(info -> model.diagnostics().warning(
                "W2012",
                pos,
                kind + " '" + name + "' is deprecated" + info.formatSuffix()
                        + " (suppress with @SuppressWarnings(\"deprecated\"))."
        ));
    }

    Optional<SemanticModel.GenericHasBinding> resolveGenericHasBinding(
            CompositeSemanticType concreteOwner,
            String bindingName
    ) {
        for (List<SemanticModel.GenericHasBinding> frame : activeGenericHasBindings) {
            for (SemanticModel.GenericHasBinding b : frame) {
                if (b.concreteOwner().equals(concreteOwner) && b.bindingName().equals(bindingName)) {
                    return Optional.of(b);
                }
            }
        }
        return Optional.empty();
    }

    SemanticType visitExpression(Expression expr, AnalysisContext context) {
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

    @Override
    public SemanticType visitSimpleType(SimpleType simpleType, AnalysisContext context) {
        return resolver(context).resolve(simpleType);
    }

    @Override
    public SemanticType visitMemberType(MemberType memberType, AnalysisContext context) {
        return resolver(context).resolve(memberType);
    }

    @Override
    public SemanticType visitQualifiedType(QualifiedType qualifiedType, AnalysisContext context) {
        return resolver(context).resolve(qualifiedType);
    }

    @Override
    public SemanticType visitOptionalType(OptionalType optionalType, AnalysisContext context) {
        return resolver(context).resolve(optionalType);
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

    @Override
    public SemanticType visitStructDeclarationStatement(StructDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {
            analyzeCompositeDeclaration(stmt, stmt.members(), context);
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitUnionDeclarationStatement(UnionDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {
            analyzeCompositeDeclaration(stmt, stmt.members(), context);
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitClassDeclarationStatement(ClassDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {
            Optional<Symbol> maybeSym = model.getSymbol(stmt);
            if (maybeSym.isPresent() && maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner)) {
                if (owner.superClass().isPresent() && owner.constructors().isEmpty()) {
                    checkImplicitSuperNoArgConstructor(owner, owner.superClass().get(), stmt.name().pos(), null, context);
                }
            }
            analyzeCompositeDeclaration(stmt, stmt.members(), context);
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitInterfaceDeclarationStatement(InterfaceDeclarationStatement stmt, AnalysisContext context) {
        if (stmt.isGeneric()) return PrimitiveType.VOID;
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {
            analyzeCompositeDeclaration(stmt, stmt.members(), context);
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitEnumDeclarationStatement(EnumDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }

        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {
            // Analisa campos, construtores e métodos do corpo do enum.
            analyzeCompositeDeclaration(stmt, stmt.members(), context);

            // Analisa anotações, valores explícitos, argumentos de construtor e corpos das variantes.
            AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
            for (EnumVariant variant : stmt.variants()) {
                validateAnnotationsFiltered(variant.annotations(), AnnotationTarget.ENUM_VARIANT, typeCtx);

                if (variant.explicitValue() != null) {
                    visitExpression(variant.explicitValue(), typeCtx.withExpectedType(owner.enumBackingType()));
                }

                List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(variant.arguments().size());
                for (Expression arg : variant.arguments()) {
                    SemanticType argType = visitExpression(arg, typeCtx.withoutCalleeAndExpectedType());
                    callArgs.add(callPass.buildCallArgument(arg, argType));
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
                        validateAnnotationsFiltered(fieldDecl.annotations(), AnnotationTarget.FIELD, variantCtx);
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
                            IntLiteralRange litVal = extractIntLiteralRange(init);
                            FloatLiteralGroup floatLit = extractFloatLiteral(init);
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
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitDummyDeclarationStatement(DummyDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }
        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        for (VariableDeclarationStatement fieldDecl : stmt.fields()) {
            if (!PlatformFilter.isActive(fieldDecl, model.layout().platform())) {
                continue;
            }
            validateAnnotationsFiltered(fieldDecl.annotations(), AnnotationTarget.FIELD, typeCtx);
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
                IntLiteralRange litVal = extractIntLiteralRange(init);
                FloatLiteralGroup floatLit = extractFloatLiteral(init);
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
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.ANNOTATION_TYPE, context);
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return PrimitiveType.VOID;
        }

        AnalysisContext annoCtx = context.forType(model.moduleScope(), owner);
        for (VariableDeclarationStatement fieldDecl : stmt.fields()) {
            if (!PlatformFilter.isActive(fieldDecl, model.layout().platform())) {
                continue;
            }
            validateAnnotationsFiltered(fieldDecl.annotations(), AnnotationTarget.FIELD, annoCtx);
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
                if (!annoVal.isCompileTimeConstant(init)) {
                    model.diagnostics().error(
                            "E2057",
                            init.pos(),
                            "Default value for annotation field '" + field.name() + "' must be a compile-time constant."
                    );
                } else if (!TypeCompatibility.isAssignable(fieldType, initType, extractIntLiteralRange(init), extractFloatLiteral(init), false)) {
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

        checkRedundantSliceableWritableIndexable(owner, declNode.pos());

        AnalysisContext typeCtx = context.forType(model.moduleScope(), owner);
        int unionInstanceInits = 0;

        // Primeiro valida inicializadores de campos e properties (estáticos e de instância) e suas annotations.
        for (Statement member : members) {
            if (!PlatformFilter.isActive(member, model.layout().platform())) {
                continue;
            }
            if (member instanceof PropertyDeclarationStatement propDecl) {
                validateAnnotationsFiltered(propDecl.annotations(), AnnotationTarget.PROPERTY, typeCtx);
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getPropertyDeclaration(propDecl);
                if (propOpt.isPresent() && propDecl.initializer() != null && propOpt.get().hasBackingField()) {
                    CompositeSemanticType.PropertyInfo prop = propOpt.get();
                    Expression init = propDecl.initializer();
                    SemanticType propType = prop.type();
                    AnalysisContext initCtx = prop.isStatic()
                            ? typeCtx.withExpectedType(propType)
                            : context.forMemberFunction(model.moduleScope(), null, owner, true).withExpectedType(propType);
                    SemanticType initType = visitExpression(init, initCtx);
                    IntLiteralRange litVal = extractIntLiteralRange(init);
                    FloatLiteralGroup floatLit = extractFloatLiteral(init);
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
                validateAnnotationsFiltered(fieldDecl.annotations(), AnnotationTarget.FIELD, typeCtx);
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
                    IntLiteralRange litVal = extractIntLiteralRange(init);
                    FloatLiteralGroup floatLit = extractFloatLiteral(init);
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
                        if (field.isStatic() && field.isConst() && !field.modifiers().contains(TokenType.KW_VOLATILE)) {
                            ConstExpressionEvaluator.tryEvaluateForTargetType(init, fieldType, model)
                                    .ifPresent(cv -> model.recordConstValue(field, cv));
                        }
                    }
                }
            }
        }

        // Depois analisa construtores, métodos, properties e tipos aninhados.
        for (Statement member : members) {
            if (!PlatformFilter.isActive(member, model.layout().platform())) {
                continue;
            }
            if (member instanceof ConstructorDeclarationStatement ctor) {
                ctor.accept(this, typeCtx);
            } else if (member instanceof FunctionDeclarationStatement method) {
                method.accept(this, typeCtx);
            } else if (member instanceof PropertyDeclarationStatement prop) {
                prop.accept(this, typeCtx);
            } else if ((member instanceof StructDeclarationStatement s && !s.isGeneric())
                    || (member instanceof UnionDeclarationStatement u && !u.isGeneric())
                    || (member instanceof ClassDeclarationStatement c && !c.isGeneric())
                    || (member instanceof InterfaceDeclarationStatement i && !i.isGeneric())
                    || member instanceof EnumDeclarationStatement
                    || member instanceof DummyDeclarationStatement
                    || member instanceof AnnotationDeclarationStatement) {
                member.accept(this, typeCtx);
            }
        }
    }

    @Override
    public SemanticType visitConstructorDeclarationStatement(ConstructorDeclarationStatement stmt, AnalysisContext context) {
        validateAnnotationsFiltered(stmt.annotations(), AnnotationTarget.CONSTRUCTOR, context);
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
        AnalysisContext prologueCtx = context.forMemberFunction(ctorScope, ctorSym, owner, false);
        List<Statement> stmts = stmt.body().statements();

        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        excPass.pushHandled(ctorSym.thrownTypes());
        try {
            int explicitIdx = -1;
            boolean hasExplicitSuperCall = false;
            boolean hasExplicitThisCall = false;

            for (int i = 0; i < stmts.size(); i++) {
                if (stmts.get(i) instanceof ExpressionStatement(Expression expr)
                        && expr instanceof CallExpression call
                        && (call.callee() instanceof SuperExpression || call.callee() instanceof ThisExpression)) {
                    if (explicitIdx < 0) {
                        explicitIdx = i;
                        hasExplicitSuperCall = call.callee() instanceof SuperExpression;
                        hasExplicitThisCall = call.callee() instanceof ThisExpression;
                    } else {
                        model.diagnostics().error(
                                "E3082",
                                call.callee().pos(),
                                "Constructor can contain at most one explicit 'super(...)' or 'this(...)' invocation."
                        );
                    }
                }
            }

            int epilogueStart = 0;
            if (explicitIdx >= 0) {
                model.recordConstructorExplicitCallIndex(stmt, explicitIdx);
                ConstructorPrologueKind prologueKind = hasExplicitSuperCall
                        ? ConstructorPrologueKind.BEFORE_SUPER
                        : ConstructorPrologueKind.BEFORE_THIS;

                ctorPrologueStack.push(prologueKind);
                try {
                    for (int i = 0; i < explicitIdx; i++) {
                        visitStatement(stmts.get(i), prologueCtx);
                    }
                    CallExpression explicitCall = (CallExpression) ((ExpressionStatement) stmts.get(explicitIdx)).expression();
                    if (hasExplicitSuperCall) {
                        analyzeSuperConstructorCall(explicitCall, (SuperExpression) explicitCall.callee(), owner, prologueCtx);
                    } else {
                        analyzeThisConstructorCall(explicitCall, (ThisExpression) explicitCall.callee(), owner, ctorSym, prologueCtx);
                    }
                    model.recordExpressionType(explicitCall, PrimitiveType.VOID);
                } finally {
                    ctorPrologueStack.pop();
                }
                epilogueStart = explicitIdx + 1;
            } else if (owner.isClass() && owner.superClass().isPresent()) {
                checkImplicitSuperNoArgConstructor(owner, owner.superClass().get(), stmt.name().pos(), stmt, ctorCtx);
            }

            for (int i = epilogueStart; i < stmts.size(); i++) {
                if (stmts.get(i) instanceof ExpressionStatement(Expression expr)
                        && expr instanceof CallExpression call
                        && (call.callee() instanceof SuperExpression || call.callee() instanceof ThisExpression)) {
                    continue;
                }
                visitStatement(stmts.get(i), ctorCtx);
            }
        } finally {
            excPass.popHandled();
            popLocalSuppressed();
            excPass.popSuppressed();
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
            validateAnnotationsFiltered(acc.annotations(), AnnotationTarget.PROPERTY_ACCESSOR, context);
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
                            && !TypeCompatibility.isAssignable(info.type(), exprType, extractIntLiteralRange(acc.expressionBody()), extractFloatLiteral(acc.expressionBody()), false)) {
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
            callPass.visitArguments(call.arguments(), ctorCtx);
            return;
        }
        if (owner.superClass().isEmpty()) {
            model.diagnostics().error("E3082", superExpr.pos(), "Class '" + owner.name() + "' has no superclass.");
            callPass.visitArguments(call.arguments(), ctorCtx);
            return;
        }
        CompositeSemanticType superCls = owner.superClass().get();
        model.recordExpressionType(superExpr, superCls);
        callPass.resolveConstructorCall(call, superCls, call.arguments(), superExpr.pos(), ctorCtx, true);
        model.markSuperCall(call);
    }

    private void analyzeThisConstructorCall(
            CallExpression call,
            ThisExpression thisExpr,
            CompositeSemanticType owner,
            FunctionSymbol currentCtor,
            AnalysisContext ctorCtx
    ) {
        model.recordExpressionType(
                thisExpr,
                (owner.isReferenceType() || owner.isEnum()) ? owner : new PointerSemanticType(owner)
        );
        callPass.resolveConstructorCall(call, owner, call.arguments(), thisExpr.pos(), ctorCtx, true);
        model.markThisCall(call);
        model.getResolvedConstructor(call).ifPresent(targetCtor -> {
            model.recordConstructorDelegation(currentCtor, targetCtor);
            if (hasConstructorDelegationCycle(currentCtor)) {
                model.diagnostics().error(
                        "E3082",
                        thisExpr.pos(),
                        "Recursive constructor delegation detected in '" + owner.name() + "'."
                );
            }
        });
    }

    private boolean hasConstructorDelegationCycle(FunctionSymbol start) {
        Set<FunctionSymbol> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        FunctionSymbol cur = start;
        while (cur != null) {
            if (!visited.add(cur)) {
                return true;
            }
            cur = model.getConstructorDelegation(cur).orElse(null);
        }
        return false;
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
            excPass.checkUnhandledThrownExceptions(superCtor, pos);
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

    @Override
    public SemanticType visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, AnalysisContext context) {
        Optional<Symbol> maybeSym = model.getSymbol(stmt);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof FunctionSymbol fnSym)) {
            return PrimitiveType.VOID;
        }

        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(fnSym);
        AnnotationTarget target = ownerOpt.isPresent() ? AnnotationTarget.METHOD : AnnotationTarget.FUNCTION;
        validateAnnotationsFiltered(stmt.annotations(), target, context);

        if (stmt.body() == null) {
            for (Parameter param : stmt.parameters()) {
                validateAnnotationsFiltered(param.annotations(), AnnotationTarget.PARAMETER, context);
            }
            return PrimitiveType.VOID;
        }

        Scope functionScope = new Scope(ScopeKind.FUNCTION, model.moduleScope());
        declareParametersIntoScope(stmt.parameters(), fnSym.signature().parameterTypes(), functionScope, context);

        AnalysisContext fnContext = (ownerOpt.isPresent()
                ? context.forMemberFunction(functionScope, fnSym, ownerOpt.get(), !model.isStaticMethod(fnSym))
                : context.forFunction(functionScope, fnSym))
                .withUnsafeContext(fnSym.isUnsafeCall());
        Optional<SemanticModel.AsyncCallableInfo> asyncInfoOpt = model.getAsyncCallable(fnSym);
        if (asyncInfoOpt.isPresent()) {
            fnContext = fnContext.withAsyncFunction(asyncInfoOpt.get().logicalReturnType());
        }

        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        excPass.pushHandled(fnSym.thrownTypes());
        try {
            for (Statement bodyStmt : stmt.body().statements()) {
                visitStatement(bodyStmt, fnContext);
            }
        } finally {
            excPass.popHandled();
            popLocalSuppressed();
            excPass.popSuppressed();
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
            validateAnnotationsFiltered(param.annotations(), AnnotationTarget.PARAMETER, context);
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
                        Optional<FieldSymbol> sf = comp.resolveFieldInHierarchy(fName);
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
        if (!isGlobal
                && stmt.modifiers().isEmpty()
                && stmt.annotations().isEmpty()
                && stmt.declarators().size() == 1
                && stmt.declarators().getFirst().initializer() == null) {
            SimpleType leftSimple = null;
            TokenType binOp = null;
            if (stmt.type() instanceof PointerType ptr && ptr.baseType() instanceof SimpleType st) {
                leftSimple = st;
                binOp = TokenType.STAR;
            } else if (stmt.type() instanceof ManagedReferenceType ref && ref.baseType() instanceof SimpleType st) {
                leftSimple = st;
                binOp = TokenType.XOR;
            }
            if (leftSimple != null
                    && !leftSimple.isQualified()
                    && leftSimple.type().type() == TokenType.IDENTIFIER
                    && isValueIdentifierInScope(leftSimple.type().lexeme(), context)) {
                Token leftTok = leftSimple.type();
                Token rightTok = stmt.declarators().getFirst().name();
                Token opTok = new Token(binOp, binOp.lexeme, leftTok.pos());
                BinaryExpression binExpr = new BinaryExpression(
                        new IdentifierExpression(leftTok),
                        opTok,
                        new IdentifierExpression(rightTok)
                );
                model.recordReinterpretedBinaryStatement(stmt, binExpr);
                visitExpression(binExpr, context.withoutCalleeAndExpectedType());
                return PrimitiveType.VOID;
            }
        }
        validateAnnotationsFiltered(
                stmt.annotations(),
                isGlobal ? AnnotationTarget.GLOBAL_VARIABLE : AnnotationTarget.LOCAL_VARIABLE,
                context
        );
        excPass.pushSuppressed(stmt.annotations());
        pushLocalSuppressed(stmt.annotations());
        try {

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
                if (modifiers.contains(TokenType.KW_STATIC)) {
                    model.diagnostics().error("E2004", stmt.pos(), "'static' is only allowed on type members.");
                }
                if (modifiers.contains(TokenType.KW_RECORD)) {
                    model.diagnostics().error("E2030", stmt.pos(), "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
                }
                if (modifiers.contains(TokenType.KW_DEFAULT)) {
                    model.diagnostics().error("E2068", stmt.pos(), "'default' modifier is only allowed on instance methods of an interface.");
                }
                if (modifiers.contains(TokenType.KW_SYNCHRONIZED)) {
                    model.diagnostics().error("E2030", stmt.pos(), "Local variables cannot be declared 'synchronized'.");
                }
                if (modifiers.contains(TokenType.KW_SEALED) || modifiers.contains(TokenType.KW_NONSEALED)) {
                    model.diagnostics().error("E2030", stmt.pos(), "Modifier 'sealed'/'nonsealed' is only allowed on 'class' or 'interface' declarations.");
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
                        if (declarator.initializer() != null) {
                            dummyPass.onVariableInitialized(sym, declarator.initializer());
                            if (sym.isConst() && !sym.modifiers().contains(TokenType.KW_VOLATILE)) {
                                ConstExpressionEvaluator.tryEvaluateForTargetType(declarator.initializer(), inferred, model)
                                        .ifPresent(cv -> model.recordConstValue(sym, cv));
                            }
                        }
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
                        if (init == null
                                && !isConst
                                && !Scope.isUnnamed(name.lexeme())
                                && !isLocalWarningSuppressed("W3011", "uninitialized")) {
                            uninitializedLocals.add(sym);
                        }
                    }
                }

                if (init != null) {
                    AnalysisContext initCtx = context.withExpectedType(declaredType);
                    SemanticType initType = visitExpression(init, initCtx);
                    IntLiteralRange initLitVal = extractIntLiteralRange(init);
                    FloatLiteralGroup initFloatLit = extractFloatLiteral(init);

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
                        dummyPass.checkDynamicUnboxing(declaredType, init, false, init.pos());
                        if (declaredType instanceof StructuralDummyType sd) {
                            dummyPass.checkStructuralArgument(sd, init, init.pos());
                        }
                        final SemanticType finalDeclaredType = declaredType;
                        model.getVariableDeclaration(declarator).ifPresent(v -> {
                            dummyPass.onVariableInitialized(v, init);
                            if (v.isConst() && !v.modifiers().contains(TokenType.KW_VOLATILE)) {
                                ConstExpressionEvaluator.tryEvaluateForTargetType(init, finalDeclaredType, model)
                                        .ifPresent(cv -> model.recordConstValue(v, cv));
                                if (finalDeclaredType == StringSemanticType.INSTANCE) {
                                    String cs = asmPass.resolveCompileTimeString(init);
                                    if (cs != null) model.recordConstStringValue(v, cs);
                                }
                            }
                        });
                    }
                }
            }
            return PrimitiveType.VOID;
        } finally {
            popLocalSuppressed();
            excPass.popSuppressed();
        }
    }

    @Override
    public SemanticType visitSynchronizedStatement(SynchronizedStatement stmt, AnalysisContext context) {
        SemanticType lockType = visitExpression(stmt.lockExpression(), context.withoutCalleeAndExpectedType());
        if (!lockType.isError() && !isValidSynchronizedLockType(lockType)) {
            model.diagnostics().error(
                    "E3102",
                    stmt.lockExpression().pos(),
                    "Cannot synchronize on value of type '" + lockType.displayName()
                            + "'; expected a reference type ('class', 'interface', 'object', 'dummy', 'type', or boxed 'T^')."
            );
        }
        Scope syncScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext innerCtx = context.enterSynchronized(syncScope);
        for (Statement inner : stmt.body().statements()) {
            visitStatement(inner, innerCtx);
        }
        return PrimitiveType.VOID;
    }

    private static boolean isValidSynchronizedLockType(SemanticType type) {
        if (type == ObjectSemanticType.INSTANCE
                || type instanceof DummySemanticType
                || type == TypeSemanticType.INSTANCE
                || type == NullType.INSTANCE) {
            return true;
        }
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
            return true;
        }
        return type instanceof ManagedRefSemanticType(SemanticType inner)
                && !(inner instanceof FunctionSemanticType);
    }

    @Override
    public SemanticType visitDeferStatement(DeferStatement stmt, AnalysisContext context) {
        Scope deferScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext.DeferFrame frame = new AnalysisContext.DeferFrame(deferScope, context.deferFrame());
        AnalysisContext deferCtx = context.enterDefer(deferScope, frame);
        if (stmt.body() instanceof BlockStatement bs) {
            for (Statement inner : bs.statements()) {
                visitStatement(inner, deferCtx);
            }
        } else {
            visitStatement(stmt.body(), deferCtx);
        }
        boolean capturesThis = frame.capturesThis();
        CompositeSemanticType thisOwner = capturesThis ? context.currentType() : null;
        boolean thisIsEnumStorage = capturesThis && thisOwner != null && thisOwner.isEnum();
        model.recordDeferPlan(stmt, new SemanticModel.DeferPlan(
                stmt,
                frame.capturedVariables(),
                capturesThis,
                thisOwner,
                thisIsEnumStorage,
                model.allocateDeferId()
        ));
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitSafetyBlockStatement(SafetyBlockStatement stmt, AnalysisContext context) {
        checkRedundantSafetyBlock(stmt.isUnsafe(), stmt.pos(), context);
        Scope blockScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext innerCtx = context.withScope(blockScope).withUnsafeContext(stmt.isUnsafe());
        for (Statement inner : stmt.body().statements()) {
            visitStatement(inner, innerCtx);
        }
        return PrimitiveType.VOID;
    }

    private void checkRedundantSafetyBlock(boolean isUnsafe, Position pos, AnalysisContext context) {
        if (excPass.isWarningSuppressed("W2011")) {
            return;
        }
        if (isUnsafe && context.isUnsafeContext()) {
            model.diagnostics().warning(
                    "W2011",
                    pos,
                    "Redundant \'unsafe\' block inside an already unsafe context (suppress with @SuppressWarnings(\"unsafe\"))."
            );
        } else if (!isUnsafe && !context.isUnsafeContext()) {
            model.diagnostics().warning(
                    "W2011",
                    pos,
                    "Redundant \'safe\' block outside of an unsafe context (suppress with @SuppressWarnings(\"safe\"))."
            );
        }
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
        if (ifStatement.isConst()) {
            SemanticType condType = visitExpression(ifStatement.condition(), context.withExpectedType(PrimitiveType.BOOLEAN));
            if (condType.isError()) {
                return PrimitiveType.VOID;
            }
            if (!condType.isBoolean()) {
                model.diagnostics().error(
                        "E3035",
                        ifStatement.condition().pos(),
                        "Condition of 'const if' must have type 'boolean' (got '" + condType.displayName() + "')."
                );
                return PrimitiveType.VOID;
            }
            Optional<ConstExpressionEvaluator.ConstValue> evalOpt =
                    ConstExpressionEvaluator.tryEvaluate(ifStatement.condition(), model);
            if (evalOpt.isEmpty() || !(evalOpt.get() instanceof ConstExpressionEvaluator.BoolVal(boolean taken))) {
                model.diagnostics().error(
                        "E3093",
                        ifStatement.condition().pos(),
                        "Condition of 'const if' must be a compile-time constant boolean expression."
                );
                return PrimitiveType.VOID;
            }
            model.recordConstIfDecision(ifStatement, taken);
            if (taken) {
                visitStatement(ifStatement.thenBranch(), context);
            } else if (ifStatement.elseBranch() != null) {
                visitStatement(ifStatement.elseBranch(), context);
            }
            return PrimitiveType.VOID;
        }
        requireBooleanCondition(ifStatement.condition(), context, "if");
        FlowBindings condFlow = flowOf(ifStatement.condition());

        var beforeSnap = dummyPass.snapshotSchemas();
        Set<VariableSymbol> uninitBefore = Collections.newSetFromMap(new IdentityHashMap<>());
        uninitBefore.addAll(uninitializedLocals);
        visitStatement(ifStatement.thenBranch(), withBindings(context, condFlow.whenTrue(), condFlow.hasSetWhenTrue()));
        var thenSnap = dummyPass.snapshotSchemas();
        Set<VariableSymbol> uninitAfterThen = Collections.newSetFromMap(new IdentityHashMap<>());
        uninitAfterThen.addAll(uninitializedLocals);
        dummyPass.restoreSchemas(beforeSnap);
        uninitializedLocals.clear();
        uninitializedLocals.addAll(uninitBefore);
        if (ifStatement.elseBranch() != null) {
            visitStatement(ifStatement.elseBranch(), withBindings(context, condFlow.whenFalse(), condFlow.hasSetWhenFalse()));
        }
        var elseSnap = dummyPass.snapshotSchemas();
        dummyPass.mergeSchemas(thenSnap, elseSnap);
        boolean thenComp = canStatementCompleteNormally(ifStatement.thenBranch());
        boolean elseComp = ifStatement.elseBranch() == null || canStatementCompleteNormally(ifStatement.elseBranch());
        if (thenComp && elseComp) {
            uninitializedLocals.addAll(uninitAfterThen);
        } else if (thenComp) {
            uninitializedLocals.clear();
            uninitializedLocals.addAll(uninitAfterThen);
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

        dummyPass.invalidateSchemasForLoop();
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
        dummyPass.invalidateSchemasForLoop();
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
            if (forStatement.initializer() instanceof VariableDeclarationStatement initVd) {
                for (VariableDeclarator d : initVd.declarators()) {
                    model.getVariableDeclaration(d).ifPresent(model::markForLoopHeaderVariable);
                }
            }
        }
        dummyPass.invalidateSchemasForLoop();
        FlowBindings condFlow = FlowBindings.EMPTY;
        if (forStatement.condition() != null) {
            requireBooleanCondition(forStatement.condition(), loopCtx, "for");
            condFlow = flowOf(forStatement.condition());
        }
        AnalysisContext bodyCtx = withBindings(loopCtx, condFlow.whenTrue(), condFlow.hasSetWhenTrue());
        for (Expression update : forStatement.updates()) {
            visitExpression(update, bodyCtx);
        }
        bodyCtx = detectForLoopBoundsForBce(forStatement, bodyCtx);
        visitStatement(forStatement.body(), bodyCtx);
        return PrimitiveType.VOID;
    }

    private void validateForEachLocalModifiers(Set<TokenType> modifiers, Position pos) {
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                model.diagnostics().error("E3044", pos, "Access modifiers are not allowed on local variables.");
            }
        }
        if (modifiers.contains(TokenType.KW_EXTERN)) {
            model.diagnostics().error("E3043", pos, "Local variables cannot be declared 'extern'.");
        }
        if (modifiers.contains(TokenType.KW_STATIC)) {
            model.diagnostics().error("E2004", pos, "'static' is only allowed on type members.");
        }
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", pos, "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }
        if (modifiers.contains(TokenType.KW_DEFAULT)) {
            model.diagnostics().error("E2068", pos, "'default' modifier is only allowed on instance methods of an interface.");
        }
        if (modifiers.contains(TokenType.KW_SYNCHRONIZED)) {
            model.diagnostics().error("E2030", pos, "Local variables cannot be declared 'synchronized'.");
        }
        if (modifiers.contains(TokenType.KW_SEALED) || modifiers.contains(TokenType.KW_NONSEALED)) {
            model.diagnostics().error("E2030", pos, "Modifier 'sealed'/'nonsealed' is only allowed on 'class' or 'interface' declarations.");
        }
    }

    @Override
    public SemanticType visitForEachStatement(ForEachStatement stmt, AnalysisContext context) {
        // Evaluate iterable expression in the enclosing scope (before loop variables enter scope)
        SemanticType rawIterType = visitExpression(stmt.iterable(), context.withoutCalleeAndExpectedType());
        SemanticType baseIterType = QualifiedSemanticType.unwrap(rawIterType);
        boolean autoDeref = false;

        if (baseIterType instanceof OptionalSemanticType) {
            model.diagnostics().error(
                    "E3065",
                    stmt.iterable().pos(),
                    "Cannot iterate over optional type '" + rawIterType.displayName() + "'; unwrap it first with '!' or '??'."
            );
            baseIterType = ErrorType.INSTANCE;
        } else if (baseIterType instanceof PointerSemanticType(SemanticType pointee)) {
            SemanticType unwrappedPointee = QualifiedSemanticType.unwrap(pointee);
            if (unwrappedPointee instanceof SliceSemanticType
                    || unwrappedPointee instanceof SliceViewSemanticType
                    || unwrappedPointee instanceof FixedArraySemanticType
                    || unwrappedPointee == StringSemanticType.INSTANCE
                    || unwrappedPointee instanceof CompositeSemanticType) {
                baseIterType = unwrappedPointee;
                autoDeref = true;
            }
        } else if (baseIterType instanceof ManagedRefSemanticType(SemanticType target)) {
            SemanticType unwrappedTarget = QualifiedSemanticType.unwrap(target);
            if (unwrappedTarget instanceof SliceSemanticType
                    || unwrappedTarget instanceof SliceViewSemanticType
                    || unwrappedTarget instanceof FixedArraySemanticType
                    || unwrappedTarget == StringSemanticType.INSTANCE
                    || unwrappedTarget instanceof CompositeSemanticType) {
                baseIterType = unwrappedTarget;
                autoDeref = true;
            }
        }

        SemanticModel.ForEachKind kind = null;
        SemanticType sourceElemType = ErrorType.INSTANCE;
        FunctionSymbol iteratorMethod = null;
        CompositeSemanticType iteratorType = null;
        FunctionSymbol hasNextMethod = null;
        FunctionSymbol nextMethod = null;

        if (baseIterType.isError()) {
            kind = SemanticModel.ForEachKind.SLICE;
        } else if (baseIterType instanceof SliceSemanticType(SemanticType elem)) {
            kind = SemanticModel.ForEachKind.SLICE;
            sourceElemType = elem;
        } else if (baseIterType instanceof SliceViewSemanticType(SemanticType elem)) {
            kind = SemanticModel.ForEachKind.SLICE_VIEW;
            sourceElemType = elem;
        } else if (baseIterType instanceof FixedArraySemanticType(SemanticType elem, long _)) {
            kind = SemanticModel.ForEachKind.FIXED_ARRAY;
            sourceElemType = elem;
        } else if (baseIterType instanceof RectangularArraySemanticType(SemanticType elem, int _)) {
            kind = SemanticModel.ForEachKind.RECT_ARRAY;
            sourceElemType = elem;
        } else if (baseIterType == StringSemanticType.INSTANCE) {
            kind = SemanticModel.ForEachKind.STRING_UTF8;
            sourceElemType = PrimitiveType.CHAR;
        } else if (baseIterType instanceof CompositeSemanticType comp) {
            FunctionSymbol itFn = comp.findExactInstanceMethod("iterator", List.of()).orElse(null);
            if (itFn == null) {
                model.diagnostics().error(
                        "E3053",
                        stmt.iterable().pos(),
                        "Type '" + comp.displayName() + "' is not iterable: missing accessible zero-argument 'iterator()' method."
                );
            } else {
                CompositeSemanticType itDeclOwner = model.getMemberOwner(itFn).orElse(comp);
                if (!isMemberAccessible(itFn.modifiers(), itDeclOwner, comp, true, context)) {
                    model.diagnostics().error(
                            "E3053",
                            stmt.iterable().pos(),
                            "Method '" + comp.displayName() + ".iterator()' is not accessible in this scope."
                    );
                } else {
                    if (context.isUnsafeContext() && comp.isValueType()) {
                        itFn = comp.findUnsafeVariantInHierarchy(itFn, false).orElse(itFn);
                    }
                    SemanticType itRet = QualifiedSemanticType.unwrap(itFn.signature().returnType());
                    if (!(itRet instanceof CompositeSemanticType itComp)) {
                        model.diagnostics().error(
                                "E3053",
                                stmt.iterable().pos(),
                                "Method '" + comp.displayName() + ".iterator()' returned non-composite type '"
                                        + itRet.displayName() + "' (expected an iterator with 'hasNext()' and 'next()')."
                        );
                    } else {
                        FunctionSymbol hnFn = itComp.findExactInstanceMethod("hasNext", List.of()).orElse(null);
                        FunctionSymbol nxFn = itComp.findExactInstanceMethod("next", List.of()).orElse(null);
                        if (hnFn == null || QualifiedSemanticType.unwrap(hnFn.signature().returnType()) != PrimitiveType.BOOLEAN) {
                            model.diagnostics().error(
                                    "E3053",
                                    stmt.iterable().pos(),
                                    "Iterator type '" + itComp.displayName() + "' must provide 'boolean hasNext()'."
                            );
                        } else if (nxFn == null || nxFn.signature().returnType().isVoid()) {
                            model.diagnostics().error(
                                    "E3053",
                                    stmt.iterable().pos(),
                                    "Iterator type '" + itComp.displayName() + "' must provide a non-void 'next()' method."
                            );
                        } else {
                            if (context.isUnsafeContext() && itComp.isValueType()) {
                                hnFn = itComp.findUnsafeVariantInHierarchy(hnFn, false).orElse(hnFn);
                                nxFn = itComp.findUnsafeVariantInHierarchy(nxFn, false).orElse(nxFn);
                            }
                            kind = SemanticModel.ForEachKind.ITERABLE;
                            iteratorMethod = itFn;
                            iteratorType = itComp;
                            hasNextMethod = hnFn;
                            nextMethod = nxFn;
                            sourceElemType = nxFn.signature().returnType();
                        }
                    }
                }
            }
        } else {
            model.diagnostics().error(
                    "E3053",
                    stmt.iterable().pos(),
                    "Type '" + rawIterType.displayName() + "' is not iterable in a simplified 'for' loop."
            );
        }

        Scope loopScope = new Scope(ScopeKind.LOOP, context.scope());
        AnalysisContext loopCtx = context.enterLoop(loopScope);

        VariableSymbol indexSym = null;
        if (stmt.hasIndex()) {
            validateForEachLocalModifiers(stmt.indexModifiers(), stmt.indexDeclarator().name().pos());
            boolean idxIsVar = stmt.indexType() instanceof SimpleType st && st.type().type() == TokenType.KW_VAR;
            SemanticType idxType = idxIsVar
                    ? PrimitiveType.ULONG
                    : resolver(context).resolve(stmt.indexType());
            if (!idxType.isError() && !QualifiedSemanticType.unwrap(idxType).isInteger()) {
                model.diagnostics().error(
                        "E3048",
                        stmt.indexType().pos(),
                        "Index variable in simplified 'for' loop must have an integer type (got '" + idxType.displayName() + "')."
                );
                idxType = ErrorType.INSTANCE;
            }
            if (stmt.indexModifiers().contains(TokenType.KW_WEAK)) {
                model.diagnostics().error(
                        "E3045",
                        stmt.indexDeclarator().name().pos(),
                        "Modifier 'weak' cannot be applied to loop index variable."
                );
            }
            Token idxName = stmt.indexDeclarator().name();
            indexSym = new VariableSymbol(idxName.lexeme(), idxType, stmt.indexModifiers(), idxName.pos(), false, false, false);
            if (!loopScope.declareVariable(indexSym)) {
                model.diagnostics().error("E3047", idxName.pos(), "Variable '" + idxName.lexeme() + "' is already declared in this scope.");
            } else {
                model.recordVariableDeclaration(stmt.indexDeclarator(), indexSym);
                model.markForLoopHeaderVariable(indexSym);
            }
        }

        validateForEachLocalModifiers(stmt.elementModifiers(), stmt.elementDeclarator().name().pos());
        boolean elemIsVar = stmt.elementType() instanceof SimpleType st && st.type().type() == TokenType.KW_VAR;
        SemanticType elemType;
        if (elemIsVar) {
            elemType = sourceElemType.isVoid() ? ErrorType.INSTANCE : sourceElemType;
        } else {
            elemType = resolver(context).resolve(stmt.elementType());
            if (elemType.isVoid()) {
                model.diagnostics().error("E3046", stmt.elementType().pos(), "Variable cannot have type 'void'.");
                elemType = ErrorType.INSTANCE;
            } else if (!elemType.isError() && !sourceElemType.isError()
                    && !TypeCompatibility.isAssignable(elemType, sourceElemType, (BigInteger) null, false)) {
                model.diagnostics().error(
                        "E3048",
                        stmt.elementType().pos(),
                        "Cannot iterate elements of type '" + sourceElemType.displayName() + "' as '" + elemType.displayName() + "'."
                );
            }
        }
        if (stmt.elementModifiers().contains(TokenType.KW_WEAK) && !elemType.isError() && !isWeakCompatible(elemType)) {
            model.diagnostics().error(
                    "E3045",
                    stmt.elementDeclarator().name().pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        Token elemName = stmt.elementDeclarator().name();
        VariableSymbol elemSym = new VariableSymbol(elemName.lexeme(), elemType, stmt.elementModifiers(), elemName.pos(), false, false, false);
        if (!loopScope.declareVariable(elemSym)) {
            model.diagnostics().error("E3047", elemName.pos(), "Variable '" + elemName.lexeme() + "' is already declared in this scope.");
        } else {
            model.recordVariableDeclaration(stmt.elementDeclarator(), elemSym);
            model.markForLoopHeaderVariable(elemSym);
        }

        if (kind != null && !baseIterType.isError()) {
            model.recordForEachPlan(stmt, new SemanticModel.ForEachPlan(
                    kind,
                    baseIterType,
                    autoDeref,
                    sourceElemType,
                    indexSym,
                    elemSym,
                    iteratorMethod,
                    iteratorType,
                    hasNextMethod,
                    nextMethod
            ));
        }

        dummyPass.invalidateSchemasForLoop();
        visitStatement(stmt.body(), loopCtx);
        return PrimitiveType.VOID;
    }


    private AnalysisContext detectForLoopBoundsForBce(ForStatement forStmt, AnalysisContext bodyCtx) {
        if (!(forStmt.initializer() instanceof VariableDeclarationStatement initDecl)
                || initDecl.declarators().size() != 1) {
            return bodyCtx;
        }
        VariableDeclarator decl = initDecl.declarators().getFirst();
        if (decl.initializer() == null) {
            return bodyCtx;
        }
        BigInteger initVal = extractIntLiteralValue(decl.initializer());
        if (initVal == null || initVal.signum() != 0) {
            return bodyCtx;
        }
        Optional<VariableSymbol> idxSymOpt = model.getVariableDeclaration(decl);
        if (idxSymOpt.isEmpty() || !idxSymOpt.get().type().isInteger()) {
            return bodyCtx;
        }
        VariableSymbol idxSym = idxSymOpt.get();

        if (forStmt.updates().size() != 1 || !isUnitIncrementOf(forStmt.updates().getFirst(), idxSym)) {
            return bodyCtx;
        }

        if (!(forStmt.condition() instanceof BinaryExpression condBin)
                || condBin.operator().type() != TokenType.LT) {
            return bodyCtx;
        }
        if (!(condBin.left() instanceof IdentifierExpression leftId)
                || model.getSymbol(leftId).orElse(null) != idxSym) {
            return bodyCtx;
        }

        if (isVarMutatedOrAddressTaken(forStmt.body(), idxSym.name())) {
            return bodyCtx;
        }

        Expression boundExpr = condBin.right();
        BigInteger constBound = extractIntLiteralValue(boundExpr);
        if (constBound != null && constBound.signum() > 0
                && constBound.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0) {
            return bodyCtx.withBoundedLoopLimit(idxSym, constBound.longValue());
        }

        IdentifierExpression arrId = null;
        if (boundExpr instanceof MemberAccessExpression mem
                && "length".equals(mem.identifier().lexeme())
                && mem.object() instanceof IdentifierExpression id) {
            arrId = id;
        } else if (boundExpr instanceof CallExpression call
                && call.arguments().isEmpty()
                && call.callee() instanceof MemberAccessExpression mem
                && "size".equals(mem.identifier().lexeme())
                && mem.object() instanceof IdentifierExpression id) {
            arrId = id;
        }

        if (arrId != null && model.getSymbol(arrId).orElse(null) instanceof VariableSymbol arrSym) {
            SemanticType arrType = arrSym.type();
            if (arrType instanceof FixedArraySemanticType fa) {
                return bodyCtx.withBoundedLoopArray(idxSym, arrSym).withBoundedLoopLimit(idxSym, fa.length());
            }
            if ((arrType instanceof SliceSemanticType || arrType instanceof SliceViewSemanticType)
                    && !isVarMutatedOrAddressTaken(forStmt.body(), arrSym.name())) {
                return bodyCtx.withBoundedLoopArray(idxSym, arrSym);
            }
        }
        return bodyCtx;
    }

    private boolean isUnitIncrementOf(Expression update, VariableSymbol idxSym) {
        if (update instanceof UnaryExpression u
                && u.operator().type() == TokenType.INC
                && u.operand() instanceof IdentifierExpression id) {
            return model.getSymbol(id).orElse(null) == idxSym;
        }
        if (update instanceof AssignmentExpression a
                && a.target() instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) == idxSym) {
            if (a.operator().type() == TokenType.PLUS_EQ) {
                BigInteger v = extractIntLiteralValue(a.value());
                return v != null && v.equals(BigInteger.ONE);
            }
            if (a.operator().type() == TokenType.ASSIGN
                    && a.value() instanceof BinaryExpression bin
                    && bin.operator().type() == TokenType.PLUS) {
                if (bin.left() instanceof IdentifierExpression lid && model.getSymbol(lid).orElse(null) == idxSym) {
                    BigInteger rv = extractIntLiteralValue(bin.right());
                    return rv != null && rv.equals(BigInteger.ONE);
                }
                if (bin.right() instanceof IdentifierExpression rid && model.getSymbol(rid).orElse(null) == idxSym) {
                    BigInteger lv = extractIntLiteralValue(bin.left());
                    return lv != null && lv.equals(BigInteger.ONE);
                }
            }
        }
        return false;
    }

    private boolean isVarMutatedOrAddressTaken(Statement stmt, String varName) {
        if (stmt == null) return false;
        return switch (stmt) {
            case BlockStatement b -> b.statements().stream().anyMatch(s -> isVarMutatedOrAddressTaken(s, varName));
            case SafetyBlockStatement sb -> isVarMutatedOrAddressTaken(sb.body(), varName);
            case DeferStatement df -> isVarMutatedOrAddressTaken(df.body(), varName);
            case SynchronizedStatement ss -> isVarMutatedInExpr(ss.lockExpression(), varName) || isVarMutatedOrAddressTaken(ss.body(), varName);
            case ExpressionStatement es -> isVarMutatedInExpr(es.expression(), varName);
            case VariableDeclarationStatement vd -> vd.declarators().stream()
                    .anyMatch(d -> isVarMutatedInExpr(d.initializer(), varName));
            case IfStatement i -> {
                if (i.isConst()) {
                    Optional<Boolean> dec = model.getConstIfDecision(i);
                    if (dec.isPresent()) {
                        yield dec.get()
                                ? isVarMutatedOrAddressTaken(i.thenBranch(), varName)
                                : isVarMutatedOrAddressTaken(i.elseBranch(), varName);
                    }
                }
                yield isVarMutatedInExpr(i.condition(), varName)
                        || isVarMutatedOrAddressTaken(i.thenBranch(), varName)
                        || isVarMutatedOrAddressTaken(i.elseBranch(), varName);
            }
            case WhileStatement w -> isVarMutatedInExpr(w.condition(), varName)
                    || isVarMutatedOrAddressTaken(w.body(), varName)
                    || isVarMutatedOrAddressTaken(w.elseBody(), varName);
            case DoWhileStatement dw -> isVarMutatedOrAddressTaken(dw.body(), varName)
                    || isVarMutatedInExpr(dw.condition(), varName);
            case ForStatement f -> isVarMutatedOrAddressTaken(f.initializer(), varName)
                    || isVarMutatedInExpr(f.condition(), varName)
                    || f.updates().stream().anyMatch(e -> isVarMutatedInExpr(e, varName))
                    || isVarMutatedOrAddressTaken(f.body(), varName);
            case SwitchStatement sw -> isVarMutatedInExpr(sw.condition(), varName)
                    || sw.cases().stream().anyMatch(c -> c.statements().stream().anyMatch(s -> isVarMutatedOrAddressTaken(s, varName)));
            case ReturnStatement r -> isVarMutatedInExpr(r.value(), varName);
            case YieldStatement y -> isVarMutatedInExpr(y.expression(), varName);
            case ThrowStatement t -> isVarMutatedInExpr(t.expression(), varName);
            case LabeledStatement l -> isVarMutatedOrAddressTaken(l.statement(), varName);
            case TryStatement tr -> tr.resources().stream().anyMatch(r -> isVarMutatedOrAddressTaken(r, varName))
                    || isVarMutatedOrAddressTaken(tr.tryBlock(), varName)
                    || tr.catchClauses().stream().anyMatch(c -> isVarMutatedOrAddressTaken(c.body(), varName))
                    || isVarMutatedOrAddressTaken(tr.finallyBlock(), varName);
            default -> false;
        };
    }

    private boolean isVarMutatedInExpr(Expression expr, String varName) {
        if (expr == null) return false;
        return switch (expr) {
            case AssignmentExpression a -> (a.target() instanceof IdentifierExpression id && varName.equals(id.token().lexeme()))
                    || isVarMutatedInExpr(a.target(), varName)
                    || isVarMutatedInExpr(a.value(), varName);
            case UnaryExpression u -> {
                TokenType op = u.operator().type();
                if ((op == TokenType.INC || op == TokenType.DEC || op == TokenType.AMPERSAND)
                        && u.operand() instanceof IdentifierExpression id
                        && varName.equals(id.token().lexeme())) {
                    yield true;
                }
                yield isVarMutatedInExpr(u.operand(), varName);
            }
            case BinaryExpression b -> isVarMutatedInExpr(b.left(), varName) || isVarMutatedInExpr(b.right(), varName);
            case TernaryExpression t -> isVarMutatedInExpr(t.condition(), varName)
                    || isVarMutatedInExpr(t.thenBranch(), varName) || isVarMutatedInExpr(t.elseBranch(), varName);
            case CallExpression c -> isVarMutatedInExpr(c.callee(), varName)
                    || c.arguments().stream().anyMatch(a -> isVarMutatedInExpr(a, varName));
            case MemberAccessExpression m -> isVarMutatedInExpr(m.object(), varName);
            case IndexExpression i -> isVarMutatedInExpr(i.target(), varName) || isVarMutatedInExpr(i.index(), varName);
            case SliceExpression s -> isVarMutatedInExpr(s.target(), varName)
                    || isVarMutatedInExpr(s.start(), varName) || isVarMutatedInExpr(s.end(), varName);
            case CastExpression c -> isVarMutatedInExpr(c.expression(), varName);
            case NullAssertionExpression n -> isVarMutatedInExpr(n.expression(), varName);
            case PipelineExpression p -> isVarMutatedInExpr(p.left(), varName) || isVarMutatedInExpr(p.right(), varName);
            case BlockExpression b -> b.statements().stream().anyMatch(s -> isVarMutatedOrAddressTaken(s, varName));
            case SafetyBlockExpression sb -> sb.statements().stream().anyMatch(s -> isVarMutatedOrAddressTaken(s, varName));
            case LambdaExpression le -> le.isBlockBody()
                    ? isVarMutatedOrAddressTaken(le.blockBody(), varName)
                    : isVarMutatedInExpr(le.expressionBody(), varName);
            case AwaitExpression aw -> isVarMutatedInExpr(aw.operand(), varName);
            case AsyncBlockExpression ab -> isVarMutatedOrAddressTaken(ab.body(), varName);
            case SwapExpression sw -> isVarMutatedInExpr(sw.executor(), varName)
                    || (sw.isArrowExpression()
                    ? isVarMutatedInExpr(sw.arrowExpression(), varName)
                    : isVarMutatedOrAddressTaken(sw.body(), varName));
            case NewObjectExpression no -> no.arguments().stream().anyMatch(a -> isVarMutatedInExpr(a, varName));
            case NewArrayExpression na -> isVarMutatedInExpr(na.size(), varName);
            case NewValueExpression nv -> isVarMutatedInExpr(nv.value(), varName);
            case NewBraceExpression nb -> isVarMutatedInExpr(nb.initializer(), varName);
            case InitializerExpression in -> in.fields().stream().anyMatch(f -> isVarMutatedInExpr(f.value(), varName));
            case DummyLiteralExpression dl -> dl.fields().stream().anyMatch(f -> isVarMutatedInExpr(f.value(), varName));
            case StringInterpolationExpression si -> si.expressions().stream().anyMatch(e -> isVarMutatedInExpr(e, varName));
            case AsmExpression asm -> asm.bindings().stream().anyMatch(b -> {
                if (b.direction() != AsmBinding.Direction.IN
                        && b.expression() instanceof IdentifierExpression id
                        && varName.equals(id.token().lexeme())) {
                    return true;
                }
                return isVarMutatedInExpr(b.expression(), varName);
            });
            default -> false;
        };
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
        IntLiteralRange litVal = extractIntLiteralRange(yieldStatement.expression());
        FloatLiteralGroup floatLit = extractFloatLiteral(yieldStatement.expression());
        context.yieldCollector().record(valueType, litVal, floatLit, yieldStatement.expression());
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
        IntLiteralRange condLit = extractIntLiteralRange(switchStatement.condition());
        Scope switchScope = new Scope(ScopeKind.SWITCH, context.scope());
        AnalysisContext switchCtx = context.enterSwitch(switchScope);

        dummyPass.invalidateSchemasForLoop();
        boolean seenDefault = false;
        boolean inGeneric = !context.typeBindings().isEmpty();
        for (SwitchCase switchCase : switchStatement.cases()) {
            Scope caseScope = new Scope(ScopeKind.BLOCK, switchScope);
            AnalysisContext caseCtx = switchCtx.withScope(caseScope);

            if (switchCase.isDefault()) {
                if (seenDefault) {
                    model.diagnostics().error("E3090", switchCase.keyword().pos(), "Duplicate 'default' branch in switch statement.");
                }
                seenDefault = true;
            } else if (switchCase.isTypePattern()) {
                SwitchCase.TypePattern tp = switchCase.typePattern();
                SemanticType targetType = resolver(switchCtx).resolve(tp.targetType());
                boolean hasRealBinding = tp.hasBinding() && !Scope.isUnnamed(tp.bindingName().lexeme());
                TypeCheckKind checkKind = patPass.classifyTypeCheck(
                        condType, targetType, hasRealBinding, inGeneric, tp.pos()
                );
                VariableSymbol bindSym = null;
                if (hasRealBinding) {
                    Token nameTok = tp.bindingName();
                    SemanticType bindingType = targetType.isVoid() ? ErrorType.INSTANCE : targetType;
                    bindSym = new VariableSymbol(nameTok.lexeme(), bindingType, Set.of(), nameTok.pos(), false, false, false);
                    if (!caseScope.declareVariable(bindSym)) {
                        model.diagnostics().error(
                                "E3047",
                                nameTok.pos(),
                                "Pattern variable '" + nameTok.lexeme() + "' is already declared in this scope."
                        );
                    }
                }
                model.recordSwitchTypePatternPlan(
                        switchCase,
                        new SemanticModel.SwitchTypePatternPlan(targetType, checkKind, bindSym)
                );
            } else {
                // Disambiguate single bare type reference (e.g. `case Circle ->` or `case mod.Circle ->`)
                SemanticType bareTypeMatch = tryResolveBareSwitchTypeCase(switchCase, condType, switchCtx);
                if (bareTypeMatch != null) {
                    TypeCheckKind checkKind = patPass.classifyTypeCheck(
                            condType, bareTypeMatch, false, inGeneric, switchCase.expressions().getFirst().pos()
                    );
                    model.recordSwitchTypePatternPlan(
                            switchCase,
                            new SemanticModel.SwitchTypePatternPlan(bareTypeMatch, checkKind, null)
                    );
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
                        } else if (!areEqualityCompatible(condType, condLit, caseType, extractIntLiteralRange(expr))) {
                            model.diagnostics().error(
                                    "E3092",
                                    expr.pos(),
                                    "Switch case expression of type '" + caseType.displayName()
                                            + "' is not compatible with switch condition of type '" + condType.displayName() + "'."
                            );
                        }
                    }
                }
            }

            if (switchCase.hasGuard()) {
                SemanticType guardType = visitExpression(switchCase.guard(), caseCtx.withoutCalleeAndExpectedType());
                if (!guardType.isError() && !guardType.isBoolean()) {
                    model.diagnostics().error(
                            "E3024",
                            switchCase.guard().pos(),
                            "Switch 'when' guard expression must have type 'boolean' (got '" + guardType.displayName() + "')."
                    );
                }
            }

            for (Statement stmt : switchCase.statements()) {
                visitStatement(stmt, caseCtx);
            }
        }
        return PrimitiveType.VOID;
    }


    private SemanticType tryResolveBareSwitchTypeCase(
            SwitchCase switchCase,
            SemanticType condType,
            AnalysisContext switchCtx
    ) {
        if (switchCase.expressions().size() != 1) {
            return null;
        }
        Expression expr = switchCase.expressions().getFirst();
        if (expr instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();
            if (resolveNonModuleVariable(switchCtx.scope(), name).isPresent()
                    || model.moduleScope().resolveLocalVariable(name).isPresent()
                    || !model.resolveImportedVariables(name).isEmpty()) {
                return null;
            }
            if (condType instanceof CompositeSemanticType enumType && enumType.isEnum()
                    && enumType.resolveEnumVariant(name).isPresent()) {
                return null;
            }
            // Check generic type parameter or visible type
            SemanticType boundTp = switchCtx.typeBindings().get(name);
            if (boundTp != null) {
                return boundTp;
            }
            Optional<TypeSymbol> localType = switchCtx.scope().resolveType(name);
            if (localType.isPresent()) {
                return localType.get().type();
            }
            List<TypeSymbol> imported = model.resolveImportedTypes(name);
            if (imported.size() == 1) {
                return imported.getFirst().type();
            }
            return BuiltinTypes.coreModel().moduleScope().resolveLocalType(name)
                    .map(TypeSymbol::type)
                    .filter(t -> !BuiltinTypes.isPrimitiveCompanion(t))
                    .orElse(null);
        }
        if (expr instanceof MemberAccessExpression mem && !mem.safe()
                && mem.object() instanceof IdentifierExpression modId) {
            String modAlias = modId.token().lexeme();
            String typeName = mem.identifier().lexeme();
            if (resolveNonModuleVariable(switchCtx.scope(), modAlias).isPresent()) {
                return null;
            }
            Optional<SemanticModel> modOpt = model.getImportedModuleAlias(modAlias);
            if (modOpt.isPresent()) {
                return modOpt.get().moduleScope().resolveLocalType(typeName)
                        .map(TypeSymbol::type)
                        .orElse(null);
            }
        }
        return null;
    }

    @Override
    public SemanticType visitReturnStatement(ReturnStatement returnStatement, AnalysisContext context) {
        if (context.deferFrame() != null && context.currentFunction() == null) {
            model.diagnostics().error("E3093", returnStatement.pos(), "'return' cannot cross a 'defer' boundary.");
            return PrimitiveType.VOID;
        }
        if (context.swapFrame() != null && (context.lambdaFrame() == null
                || context.currentFunction() == null)) {
            model.diagnostics().error("E3093", returnStatement.pos(), "'return' cannot cross a 'swap' boundary; use 'yield' to produce a value from 'swap'.");
            return PrimitiveType.VOID;
        }
        if (context.asyncBlockFrame() != null && context.currentFunction() == null) {
            AnalysisContext.LambdaFrame abf = context.asyncBlockFrame();
            Expression value = returnStatement.value();
            if (abf.expectedReturnType() == null) {
                if (value == null) {
                    abf.recordReturn(PrimitiveType.VOID, null, returnStatement.pos());
                } else {
                    SemanticType actual = visitExpression(value, context.withoutCalleeAndExpectedType());
                    abf.recordReturn(actual, extractIntLiteralRange(value), value.pos());
                }
                return PrimitiveType.VOID;
            }
            SemanticType expectedAsyncRet = abf.expectedReturnType();
            if (value == null) {
                if (!expectedAsyncRet.isVoid() && !expectedAsyncRet.isError()) {
                    model.diagnostics().error("E3094", returnStatement.pos(),
                            "'async' block must return a value of type '" + expectedAsyncRet.displayName() + "'.");
                }
                return PrimitiveType.VOID;
            }
            if (expectedAsyncRet.isVoid()) {
                model.diagnostics().error("E3094", returnStatement.pos(), "'async' block of type 'Promise<Unit>' cannot return a value.");
                visitExpression(value, context.withoutCalleeAndExpectedType());
                return PrimitiveType.VOID;
            }
            SemanticType actual = visitExpression(value, context.withoutCalleeAndExpectedType().withExpectedType(expectedAsyncRet));
            if (!actual.isError() && !expectedAsyncRet.isError()) {
                IntLiteralRange lit = extractIntLiteralRange(value);
                FloatLiteralGroup flit = extractFloatLiteral(value);
                if (!TypeCompatibility.isAssignable(expectedAsyncRet, actual, lit, flit, false)) {
                    model.diagnostics().error("E3094", value.pos(),
                            "Return value of type '" + actual.displayName() + "' is not assignable to '" + expectedAsyncRet.displayName() + "'.");
                } else {
                    adaptFloatLiteralIfUntyped(value, expectedAsyncRet);
                }
            }
            return PrimitiveType.VOID;
        }
        if (context.lambdaFrame() != null && context.lambdaFrame().expectedReturnType() == null) {
            Expression value = returnStatement.value();
            if (value == null) {
                context.lambdaFrame().recordReturn(PrimitiveType.VOID, null, returnStatement.pos());
            } else {
                SemanticType actual = visitExpression(value, context.withoutCalleeAndExpectedType());
                context.lambdaFrame().recordReturn(actual, extractIntLiteralRange(value), value.pos());
            }
            return PrimitiveType.VOID;
        }
        if (isInConstructorPrologue() && context.lambdaFrame() == null) {
            model.diagnostics().error(
                    "E3082",
                    returnStatement.pos(),
                    "'return' is not allowed before 'super(...)' or 'this(...)' in a constructor."
            );
            return PrimitiveType.VOID;
        }
        FunctionSymbol fn = context.currentFunction();
        if (fn == null) {
            model.diagnostics().error("E3093", returnStatement.pos(), "'return' can only be used inside a function.");
            return PrimitiveType.VOID;
        }

        SemanticType expectedReturn = (context.isInAsyncContext() && context.asyncLogicalReturnType() != null)
                ? context.asyncLogicalReturnType()
                : fn.signature().returnType();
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

        if (!TypeCompatibility.isAssignable(expectedReturn, actualReturn, extractIntLiteralRange(value), extractFloatLiteral(value), false)) {
            model.diagnostics().error(
                    "E3094",
                    value.pos(),
                    "Cannot return value of type '" + actualReturn.displayName()
                            + "' from function expecting '" + expectedReturn.displayName() + "'."
            );
        } else {
            adaptFloatLiteralIfUntyped(value, expectedReturn);
            dummyPass.checkDynamicUnboxing(expectedReturn, value, false, value.pos());
            if (expectedReturn instanceof StructuralDummyType sd) {
                dummyPass.checkStructuralArgument(sd, value, value.pos());
            }
        }
        return PrimitiveType.VOID;
    }

    @Override
    public SemanticType visitThrowStatement(ThrowStatement stmt, AnalysisContext context) {
        return excPass.analyzeThrow(stmt, context);
    }

    @Override
    public SemanticType visitTryStatement(TryStatement stmt, AnalysisContext context) {
        dummyPass.invalidateSchemasForLoop();
        SemanticType t = excPass.analyzeTry(stmt, context);
        dummyPass.invalidateSchemasForLoop();
        return t;
    }

    @Override
    public SemanticType visitThisExpression(ThisExpression expr, AnalysisContext context) {
        if (!context.isThisAllowed()) {
            if (isInConstructorPrologue()) {
                model.diagnostics().error(
                        "E3082",
                        expr.pos(),
                        "Cannot reference 'this' before 'super(...)' or 'this(...)' has been called."
                );
            } else {
                model.diagnostics().error(
                        "E3081",
                        expr.pos(),
                        "'this' can only be used inside an instance method or constructor."
                );
            }
            return ErrorType.INSTANCE;
        }
        if (context.lambdaFrame() != null) {
            context.lambdaFrame().markCapturesThis();
        }
        if (context.asyncBlockFrame() != null) {
            context.asyncBlockFrame().markCapturesThis();
        }
        if (context.swapFrame() != null) {
            context.swapFrame().markCapturesThis();
        }
        if (context.deferFrame() != null) {
            context.deferFrame().markCapturesThis();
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
        return patPass.analyzeTypeCheck(expr, context);
    }

    @Override
    public SemanticType visitAsBindingExpression(AsBindingExpression expr, AnalysisContext context) {
        return patPass.analyzeAsBinding(expr, context);
    }

    @Override
    public SemanticType visitHasCheckExpression(HasCheckExpression expr, AnalysisContext context) {
        return patPass.analyzeHasCheck(expr, context);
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
        List<String> decodedParts = LiteralDecoder.decodeInterpolationParts(expr.literalParts(), model.diagnostics());
        boolean hasDecodeError = (decodedParts == null);
        if (decodedParts == null) {
            decodedParts = Collections.nCopies(expr.literalParts().size(), "");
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
        if (Scope.isUnnamed(name)) {
            model.diagnostics().error("E3098", token.pos(), "Unnamed variable '_' cannot be referenced in an expression.");
            return ErrorType.INSTANCE;
        }

        // 1. Variável local ou parâmetro.
        Optional<VariableSymbol> localVar = resolveNonModuleVariable(context.scope(), name);
        if (localVar.isPresent()) {
            VariableSymbol sym = localVar.get();
            if (context.lambdaFrame() != null) {
                context.lambdaFrame().recordCaptureIfExternal(sym, context.scope());
            }
            if (context.swapFrame() != null) {
                context.swapFrame().recordCaptureIfExternal(sym, context.scope());
            }
            if (context.deferFrame() != null) {
                context.deferFrame().recordCaptureIfExternal(sym, context.scope());
            }
            if (context.asyncBlockFrame() != null) {
                context.asyncBlockFrame().recordCaptureIfExternal(sym, context.scope());
            }
            if (!context.isWriteOnlyTarget()
                    && context.deferFrame() == null
                    && uninitializedLocals.contains(sym)
                    && !isLocalWarningSuppressed("W3011", "uninitialized")) {
                model.diagnostics().warning(
                        "W3011",
                        token.pos(),
                        "Local variable \'" + name + "\' may be read before being initialized (suppress with @SuppressWarnings(\"uninitialized\"))."
                );
                uninitializedLocals.remove(sym);
            }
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
                    if (isInConstructorPrologue()) {
                        model.diagnostics().error(
                                "E3082",
                                token.pos(),
                                "Cannot read instance field '" + name + "' before 'super(...)' or 'this(...)' has been called."
                        );
                    } else {
                        model.diagnostics().error(
                                "E3083",
                                token.pos(),
                                "Cannot access instance field '" + name + "' from a static context."
                        );
                    }
                    return ErrorType.INSTANCE;
                }
                if (!isMemberAccessible(field.modifiers(), field.owner(), context.currentType(), !field.isStatic(), context)) {
                    reportInaccessibleMember(token.pos(), "Field", name, field.owner());
                    return ErrorType.INSTANCE;
                }
                if (!field.isStatic() && context.lambdaFrame() != null) {
                    context.lambdaFrame().markCapturesThis();
                }
                if (!field.isStatic() && context.swapFrame() != null) {
                    context.swapFrame().markCapturesThis();
                }
                if (!field.isStatic() && context.deferFrame() != null) {
                    context.deferFrame().markCapturesThis();
                }
                if (!field.isStatic() && context.asyncBlockFrame() != null) {
                    context.asyncBlockFrame().markCapturesThis();
                }
                checkDeprecated(field, "Field", field.owner().name() + "." + name, token.pos());
                model.recordSymbol(identifierExpression, field);
                return field.type();
            }

            Optional<CompositeSemanticType.PropertyInfo> propOpt = context.currentType().resolvePropertyInHierarchy(name);
            if (propOpt.isPresent()) {
                CompositeSemanticType.PropertyInfo prop = propOpt.get();
                if (!prop.isStatic() && !context.isThisAllowed()) {
                    if (isInConstructorPrologue()) {
                        model.diagnostics().error(
                                "E3082",
                                token.pos(),
                                "Cannot access instance property '" + name + "' before 'super(...)' or 'this(...)' has been called."
                        );
                    } else {
                        model.diagnostics().error(
                                "E3083",
                                token.pos(),
                                "Cannot access instance property '" + name + "' from a static context."
                        );
                    }
                    return ErrorType.INSTANCE;
                }
                if (!validatePropertyAccess(prop, context.currentType(), !prop.isStatic(), token.pos(), context, identifierExpression, true)) {
                    return ErrorType.INSTANCE;
                }
                if (!prop.isStatic() && context.lambdaFrame() != null) {
                    context.lambdaFrame().markCapturesThis();
                }
                if (!prop.isStatic() && context.swapFrame() != null) {
                    context.swapFrame().markCapturesThis();
                }
                if (!prop.isStatic() && context.deferFrame() != null) {
                    context.deferFrame().markCapturesThis();
                }
                if (!prop.isStatic() && context.asyncBlockFrame() != null) {
                    context.asyncBlockFrame().markCapturesThis();
                }
                checkDeprecated(prop, "Property", prop.owner().name() + "." + name, token.pos());
                model.recordResolvedProperty(identifierExpression, prop);
                return prop.type();
            }
        }

        // 3. Variável global.
        Optional<VariableSymbol> globalVar = model.moduleScope().resolveLocalVariable(name);
        if (globalVar.isPresent()) {
            VariableSymbol sym = globalVar.get();
            checkPlatformIsolation(sym, "Variable", sym.name(), token.pos());
            checkDeprecated(sym, "Variable", sym.name(), token.pos());
            model.recordSymbol(identifierExpression, sym);
            return sym.type();
        }

        // 4. Função livre como valor (ponteiro de função).
        List<FunctionSymbol> funcs = context.scope().resolveFunctions(name);
        if (!funcs.isEmpty()) {
            FunctionSymbol selected = callPass.selectFunctionValue(funcs, context.expectedType(), token.pos(), name);
            if (selected != null) {
                checkPlatformIsolation(selected, "Function", selected.name(), token.pos());
                checkDeprecated(selected, "Function", selected.name(), token.pos());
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
            memRes.reportAmbiguousImport(token.pos(), name, importedVars);
            return ErrorType.INSTANCE;
        }

        // 6. Função importada como valor (ponteiro de função).
        List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
        if (!importedFuncs.isEmpty()) {
            if (memRes.spansMultipleModules(importedFuncs)) {
                memRes.reportAmbiguousImport(token.pos(), name, importedFuncs);
                return ErrorType.INSTANCE;
            }
            FunctionSymbol selected = callPass.selectFunctionValue(importedFuncs, context.expectedType(), token.pos(), name);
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

        if (op == TokenType.AMPERSAND) {
            markRootLocalInitialized(operand, context);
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
                if (!isAddressableLValue(operand, context, false)) {
                    model.diagnostics().error("E3014", operand.pos(), "Cannot take address of non-addressable expression.");
                    yield ErrorType.INSTANCE;
                }
                boolean isConstLValue = !isAddressableLValue(operand, context, true);
                if (!isConstLValue) {
                    markTargetVariableMutated(operand, context);
                }
                SemanticType pointeeType = isConstLValue
                        ? QualifiedSemanticType.withConst(operandType)
                        : QualifiedSemanticType.unwrap(operandType);
                yield new PointerSemanticType(pointeeType);
            }
            case STAR -> switch (operandType) {
                case PointerSemanticType ptr -> {
                    if (ptr.pointee().isVoid()) {
                        model.diagnostics().error("E3016", expression.pos(), "Cannot dereference 'void*'; cast to a concrete pointer type first.");
                        yield ErrorType.INSTANCE;
                    }
                    yield QualifiedSemanticType.unwrap(ptr.pointee());
                }
                case ManagedRefSemanticType ref -> {
                    if (ref.target() instanceof FunctionSemanticType) {
                        model.diagnostics().error("E3017", expression.pos(), "Cannot dereference managed delegate type '" + operandType.displayName() + "'.");
                        yield ErrorType.INSTANCE;
                    }
                    yield QualifiedSemanticType.unwrap(ref.target());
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
                } else if (operand instanceof IndexExpression idx && model.getIndexProtocolPlan(idx).isPresent()) {
                    if (!model.getIndexProtocolPlan(idx).get().isWritable()) {
                        model.diagnostics().error(
                                "E3030",
                                operand.pos(),
                                "Type '" + model.getIndexProtocolPlan(idx).get().receiverType().displayName()
                                        + "' implements read-only 'Indexable' and does not implement 'WritableIndexable'."
                        );
                        yield ErrorType.INSTANCE;
                    }
                } else if (!isModifiableLValue(operand, context)) {
                    model.diagnostics().error("E3030", operand.pos(), "Operand of '" + expression.operator().lexeme() + "' must be a modifiable lvalue.");
                    yield ErrorType.INSTANCE;
                } else {
                    markTargetVariableMutated(operand, context);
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
                model.diagnostics().error("E3021", expression.pos(), "'defer' can only be used as a statement, not as an expression.");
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

        IntLiteralRange leftLit = extractIntLiteralRange(expr.left());
        IntLiteralRange rightLit = extractIntLiteralRange(expr.right());

        return switch (op) {
            case PLUS -> checkAdd(expr, leftType, leftLit, rightType, rightLit);
            case DASH -> checkSub(expr, leftType, leftLit, rightType, rightLit);
            case STAR, SLASH, PERCENT -> checkNumericBinary(expr, leftType, leftLit, rightType, rightLit);
            case AMPERSAND, BAR, XOR -> checkBitwiseBinary(expr, leftType, leftLit, rightType, rightLit);
            case BIT_LSHIFT, BIT_RSHIFT -> checkShiftBinary(expr, leftType, leftLit, rightType, rightLit);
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
            case DOUBLE_QUESTION -> checkNullCoalescing(expr.operator().pos(), leftType, rightType, expr.right());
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
        if (left instanceof DummySemanticType && right instanceof DummySemanticType) {
            return true;
        }
        if (areOoReferenceComparable(left, right)) {
            return true;
        }
        return left.equals(right);
    }

    private boolean areOoReferenceComparable(SemanticType left, SemanticType right) {
        boolean leftOo = left == ObjectSemanticType.INSTANCE
                || left instanceof DummySemanticType
                || (left instanceof CompositeSemanticType lc && lc.isReferenceType());
        boolean rightOo = right == ObjectSemanticType.INSTANCE
                || right instanceof DummySemanticType
                || (right instanceof CompositeSemanticType rc && rc.isReferenceType());
        return leftOo && rightOo && TypeCompatibility.classifyCast(left, right).isPresent();
    }


    private SemanticType tryAnalyzePrologueFieldAssignmentTarget(
            AssignmentExpression expr,
            TokenType op,
            AnalysisContext context
    ) {
        ConstructorPrologueKind kind = currentConstructorPrologue();
        if (kind == ConstructorPrologueKind.NONE
                || context.currentType() == null
                || context.lambdaFrame() != null
                || context.swapFrame() != null
                || context.deferFrame() != null
                || context.asyncBlockFrame() != null) {
            return null;
        }
        CompositeSemanticType owner = context.currentType();
        Expression target = expr.target();

        FieldSymbol field = null;
        boolean viaThis = false;
        if (target instanceof IdentifierExpression idExpr
                && resolveNonModuleVariable(context.scope(), idExpr.token().lexeme()).isEmpty()) {
            Optional<FieldSymbol> fOpt = owner.resolveFieldInHierarchy(idExpr.token().lexeme());
            if (fOpt.isPresent() && !fOpt.get().isStatic()) {
                field = fOpt.get();
            }
        } else if (target instanceof MemberAccessExpression mem
                && !mem.safe()
                && mem.object() instanceof ThisExpression) {
            Optional<FieldSymbol> fOpt = owner.resolveFieldInHierarchy(mem.identifier().lexeme());
            if (fOpt.isPresent() && !fOpt.get().isStatic()) {
                field = fOpt.get();
                viaThis = true;
            }
        }

        if (field == null) {
            return null;
        }
        if (kind == ConstructorPrologueKind.BEFORE_THIS) {
            model.diagnostics().error(
                    "E3082",
                    target.pos(),
                    "Cannot assign to instance field '" + field.name() + "' before 'this(...)'."
            );
            model.recordExpressionType(target, ErrorType.INSTANCE);
            return ErrorType.INSTANCE;
        }
        if (op != TokenType.ASSIGN) {
            model.diagnostics().error(
                    "E3082",
                    expr.operator().pos(),
                    "Only simple assignment '=' is allowed when initializing field '" + field.name() + "' before 'super(...)'."
            );
            model.recordExpressionType(target, ErrorType.INSTANCE);
            return ErrorType.INSTANCE;
        }
        if (field.owner() != owner) {
            model.diagnostics().error(
                    "E3082",
                    target.pos(),
                    "Cannot initialize inherited field '" + field.name() + "' of superclass '" + field.owner().name() + "' before 'super(...)'."
            );
            model.recordExpressionType(target, ErrorType.INSTANCE);
            return ErrorType.INSTANCE;
        }
        if (model.hasFieldDefault(field)) {
            model.diagnostics().error(
                    "E3082",
                    target.pos(),
                    "Cannot initialize field '" + field.name() + "' before 'super(...)' because it already has a field initializer."
            );
            model.recordExpressionType(target, ErrorType.INSTANCE);
            return ErrorType.INSTANCE;
        }

        if (viaThis) {
            MemberAccessExpression mem = (MemberAccessExpression) target;
            SemanticType thisType = (owner.isReferenceType() || owner.isEnum())
                    ? owner : new PointerSemanticType(owner);
            model.recordExpressionType(mem.object(), thisType);
            MemberKind mKind = switch (owner.kind()) {
                case CLASS, DUMMY -> MemberKind.CLASS_FIELD;
                case STRUCT -> MemberKind.STRUCT_FIELD;
                case ENUM -> MemberKind.ENUM_FIELD;
                default -> MemberKind.UNION_FIELD;
            };
            ResolvedMember resolved = new ResolvedMember(
                    mKind, field.name(), field.type(), false, field.isConst(), !owner.isReferenceType() && !owner.isEnum()
            );
            model.recordMember(mem, resolved);
            model.recordResolvedField(mem, field);
            model.recordExpressionType(mem, field.type());
        } else {
            IdentifierExpression idExpr = (IdentifierExpression) target;
            model.recordSymbol(idExpr, field);
            model.recordExpressionType(idExpr, field.type());
        }
        return field.type();
    }

    @Override
    public SemanticType visitAssignmentExpression(AssignmentExpression expr, AnalysisContext context) {
        TokenType op = expr.operator().type();
        if (expr.target() instanceof IdentifierExpression id && Scope.isUnnamed(id.token().lexeme())) {
            if (op != TokenType.ASSIGN) {
                model.diagnostics().error("E3098", expr.operator().pos(), "Compound assignment cannot target unnamed discard '_'.");
                visitExpression(expr.value(), context.withoutCalleeAndExpectedType());
                return ErrorType.INSTANCE;
            }
            SemanticType rhsType = visitExpression(expr.value(), context.withoutCalleeAndExpectedType());
            if (rhsType.isVoid()) {
                model.diagnostics().error("E3042", expr.value().pos(), "Cannot assign 'void' expression to '_'.");
                return ErrorType.INSTANCE;
            }
            model.recordExpressionType(id, rhsType);
            return rhsType;
        }
        if (op == TokenType.ASSIGN) {
            markRootLocalInitialized(expr.target(), context);
        }
        SemanticType prologueFieldTargetType = tryAnalyzePrologueFieldAssignmentTarget(expr, op, context);
        SemanticType targetType;
        if (prologueFieldTargetType != null) {
            targetType = prologueFieldTargetType;
        } else {
            AnalysisContext targetCtx = op == TokenType.ASSIGN
                    ? context.withWriteOnlyTarget(true)
                    : context.withoutCalleeAndExpectedType();
            targetType = visitExpression(expr.target(), targetCtx);
        }

        Optional<CompositeSemanticType.PropertyInfo> targetPropOpt = model.getResolvedProperty(expr.target());
        Optional<HasSetBinding> hasSetOpt = (expr.target() instanceof MemberAccessExpression mem)
                ? model.getHasSetTarget(mem) : Optional.empty();
        Optional<SemanticModel.IndexProtocolPlan> idxProtoOpt = (expr.target() instanceof IndexExpression idx)
                ? model.getIndexProtocolPlan(idx) : Optional.empty();
        if (targetPropOpt.isPresent()) {
            if (op != TokenType.ASSIGN) {
                validatePropertyWriteForCompound(targetPropOpt.get(), expr.target(), expr.operator().pos(), context);
            }
        } else if (hasSetOpt.isPresent()) {
            // Writable 'has set' binding target
        } else if (idxProtoOpt.isPresent()) {
            if (!idxProtoOpt.get().isWritable()) {
                model.diagnostics().error(
                        "E3030",
                        expr.target().pos(),
                        "Type '" + idxProtoOpt.get().receiverType().displayName()
                                + "' implements read-only 'Indexable' and does not implement 'WritableIndexable'."
                );
            }
        } else if (!isModifiableLValue(expr.target(), context) && !targetType.isError()) {
            model.diagnostics().error("E3030", expr.target().pos(), "Left-hand side of assignment is not a modifiable lvalue.");
        } else {
            markTargetVariableMutated(expr.target(), context);
        }
        SemanticType valueType = visitExpression(expr.value(), context.withExpectedType(targetType));
        if (targetType.isError() || valueType.isError()) {
            return targetType.isError() ? ErrorType.INSTANCE : targetType;
        }

        IntLiteralRange valueLit = extractIntLiteralRange(expr.value());
        FloatLiteralGroup valueFloatLit = extractFloatLiteral(expr.value());

        if (op == TokenType.ASSIGN) {
            if (valueType == NullType.INSTANCE && TypeCompatibility.isAssignable(targetType, valueType, valueLit, valueFloatLit, true)) {
                model.markZeroInitialized(expr.value());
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
                dummyPass.checkDynamicUnboxing(targetType, expr.value(), false, expr.value().pos());
                if (targetType instanceof StructuralDummyType sd) {
                    dummyPass.checkStructuralArgument(sd, expr.value(), expr.value().pos());
                }
                if (expr.target() instanceof MemberAccessExpression targetMem
                        && model.getResolvedMember(targetMem).map(m -> m.kind() == MemberKind.DUMMY_DYNAMIC_FIELD).orElse(false)) {
                    dummyPass.onDynamicFieldAssigned(
                            targetMem.object(),
                            targetMem.identifier().lexeme(),
                            expr.value(),
                            valueType,
                            valueLit,
                            valueFloatLit,
                            expr.operator().pos()
                    );
                } else if (expr.target() instanceof IdentifierExpression targetId
                        && model.getSymbol(targetId).orElse(null) instanceof VariableSymbol targetVar) {
                    dummyPass.onVariableReassigned(targetVar, expr.value());
                }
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
        if (valueFloatLit != null && targetType instanceof PrimitiveType tp && tp.isFloating() && valueFloatLit.fitsFloat(tp)) {
            adaptFloatLiteralIfUntyped(expr.value(), tp);
            effectiveValType = tp;
        }
        SemanticType computed = switch (op) {
            case PLUS_EQ -> checkAddTypes(expr.operator().pos(), targetType, null, effectiveValType, valueLit);
            case DASH_EQ -> checkSubTypes(expr.operator().pos(), targetType, null, effectiveValType, valueLit);
            case STAR_EQ, SLASH_EQ, PERCENT_EQ -> checkNumericTypes(expr.operator(), targetType, null, effectiveValType, valueLit);
            case AMPERSAND_EQ, BAR_EQ, XOR_EQ, NOT_EQ -> checkBitwiseTypes(expr.operator(), targetType, null, effectiveValType, valueLit);
            case BIT_LSHIFT_EQ, BIT_RSHIFT_EQ -> checkShiftTypes(expr.operator(), targetType, null, valueType, valueLit);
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
        return memRes.analyzeMemberAccess(expr, context);
    }

    @Override
    public SemanticType visitCallExpression(CallExpression expr, AnalysisContext context) {
        return callPass.analyzeCall(expr, context);
    }

    @Override
    public SemanticType visitPipelineExpression(PipelineExpression expr, AnalysisContext context) {
        return callPass.analyzePipeline(expr, context);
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
                thenType, extractIntLiteralRange(expr.thenBranch()),
                elseType, extractIntLiteralRange(expr.elseBranch())
        );
    }

    @Override
    public SemanticType visitIndexExpression(IndexExpression expr, AnalysisContext context) {
        // Desambiguação de 'MyType[n]' ou 'T[n]' (alocação de array na stack de tipo usuário ou parâmetro genérico).
        if (!expr.isMultiIndex()
                && expr.target() instanceof IdentifierExpression idExpr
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
            Optional<TypeSymbol> typeOpt = memRes.resolveTypeSymbol(idExpr.token().lexeme(), idExpr.pos(), context);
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

        if (!expr.isMultiIndex()
                && expr.target() instanceof MemberAccessExpression mem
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
        if (targetType.isError()) {
            for (Expression ix : expr.indices()) {
                visitExpression(ix, context.withoutCalleeAndExpectedType());
            }
            return ErrorType.INSTANCE;
        }

        SemanticType unwrappedTarget = QualifiedSemanticType.unwrap(targetType);
        if (unwrappedTarget instanceof RectangularArraySemanticType(SemanticType rectElem, int rectRank)) {
            if (expr.indices().size() != rectRank) {
                model.diagnostics().error(
                        "E3050",
                        expr.pos(),
                        "Rectangular array '" + unwrappedTarget.displayName() + "' requires " + rectRank
                                + " indices, got " + expr.indices().size() + "."
                );
            }
            for (Expression ix : expr.indices()) {
                SemanticType ixType = visitExpression(ix, context.withoutCalleeAndExpectedType());
                BigInteger ixLit = extractIntLiteralValue(ix);
                if (!ixType.isError()) {
                    if (!ixType.isInteger()) {
                        model.diagnostics().error("E3050", ix.pos(), "Index expression must be an integer (got '" + ixType.displayName() + "').");
                    } else if (ixLit != null && ixLit.signum() < 0) {
                        model.diagnostics().error("E3051", ix.pos(), "Index expression cannot be negative.");
                    }
                }
            }
            if (context.isUnsafeContext()) {
                model.markUnchecked(expr);
            }
            return QualifiedSemanticType.unwrap(rectElem);
        }

        if (expr.isMultiIndex()) {
            for (Expression ix : expr.indices()) {
                visitExpression(ix, context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3053",
                    expr.pos(),
                    "Multi-dimensional indexing '[i, j, ...]' is only supported on rectangular arrays (got '"
                            + targetType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }

        // Protocol-based indexing: Indexable<K, V> / WritableIndexable<K, V> on class, interface, struct, union, enum (with 1-level auto-deref)
        boolean autoDeref = false;
        SemanticType protoBase = targetType;
        if (targetType instanceof ManagedRefSemanticType(SemanticType refTarget) && refTarget instanceof CompositeSemanticType) {
            protoBase = refTarget;
            autoDeref = true;
        }
        if (protoBase instanceof CompositeSemanticType comp) {
            List<CompositeSemanticType> indexables = BuiltinTypes.findProtocolSpecializations(comp, BuiltinTypes.INDEXABLE_TEMPLATE);
            if (!indexables.isEmpty()) {
                return resolveIndexProtocol(expr, comp, autoDeref, indexables, context);
            }
        }
        // Also allow 1-level auto-deref on raw pointer to CompositeSemanticType ONLY if the pointee implements Indexable
        // (preserving raw pointer arithmetic indexing ptr[i] for non-Indexable pointees!)

        if (QualifiedSemanticType.unwrap(targetType) == DynamicValueType.INSTANCE) {
            SemanticType dynIdxType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
            BigInteger dynIdxLit = extractIntLiteralValue(expr.index());
            if (!dynIdxType.isError()) {
                SemanticType uIdx = QualifiedSemanticType.unwrap(dynIdxType);
                if (!uIdx.isInteger() && uIdx != StringSemanticType.INSTANCE) {
                    model.diagnostics().error("E3050", expr.index().pos(),
                            "Dynamic index expression must be an integer or 'string' (got '" + dynIdxType.displayName() + "').");
                } else if (uIdx.isInteger() && dynIdxLit != null && dynIdxLit.signum() < 0) {
                    model.diagnostics().error("E3051", expr.index().pos(), "Index expression cannot be negative.");
                }
            }
            return DynamicValueType.INSTANCE;
        }

        SemanticType indexType = visitExpression(expr.index(), context.withoutCalleeAndExpectedType());
        BigInteger indexLit = extractIntLiteralValue(expr.index());

        if (!indexType.isError()) {
            if (!indexType.isInteger()) {
                model.diagnostics().error("E3050", expr.index().pos(), "Index expression must be an integer (got '" + indexType.displayName() + "').");
            } else if (indexLit != null && indexLit.signum() < 0) {
                model.diagnostics().error("E3051", expr.index().pos(), "Index expression cannot be negative.");
            }
        }

        boolean provedSafeIndex = context.isUnsafeContext();
        if (!provedSafeIndex && expr.index() instanceof IdentifierExpression idxId
                && model.getSymbol(idxId).orElse(null) instanceof VariableSymbol idxSym) {
            if (expr.target() instanceof IdentifierExpression arrId
                    && model.getSymbol(arrId).orElse(null) instanceof VariableSymbol arrSym
                    && context.isBoundedForArray(idxSym, arrSym)) {
                provedSafeIndex = true;
            } else if (targetType instanceof FixedArraySemanticType fa) {
                Optional<Long> lim = context.getBoundedUpperLimit(idxSym);
                if (lim.isPresent() && lim.get() <= fa.length()) {
                    provedSafeIndex = true;
                }
            }
        }
        return switch (targetType) {
            case SliceSemanticType slice -> {
                if (provedSafeIndex) model.markUnchecked(expr);
                yield QualifiedSemanticType.unwrap(slice.elementType());
            }
            case SliceViewSemanticType view -> {
                if (provedSafeIndex) model.markUnchecked(expr);
                yield QualifiedSemanticType.unwrap(view.elementType());
            }
            case FixedArraySemanticType fa -> {
                if (indexLit != null) {
                    if (indexLit.compareTo(BigInteger.valueOf(fa.length())) >= 0) {
                        model.diagnostics().error(
                                "E3051",
                                expr.index().pos(),
                                "Index " + indexLit + " is out of bounds for fixed array '" + fa.displayName() + "'."
                        );
                    } else if (indexLit.signum() >= 0) {
                        provedSafeIndex = true;
                    }
                }
                if (provedSafeIndex) model.markUnchecked(expr);
                yield QualifiedSemanticType.unwrap(fa.elementType());
            }
            case PointerSemanticType ptr -> {
                if (ptr.pointee().isVoid()) {
                    model.diagnostics().error("E3016", expr.pos(), "Cannot index 'void*'; cast to a typed pointer first.");
                    yield ErrorType.INSTANCE;
                }
                yield QualifiedSemanticType.unwrap(ptr.pointee());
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

        if (context.isUnsafeContext()) {
            model.markUnchecked(expr);
        }
        return switch (targetType) {
            case SliceSemanticType slice -> new SliceViewSemanticType(slice.elementType());
            case SliceViewSemanticType view -> view;
            case FixedArraySemanticType fa -> {
                if (startLit != null && startLit.compareTo(BigInteger.valueOf(fa.length())) > 0) {
                    model.diagnostics().error("E3052", expr.start().pos(), "Slice start index " + startLit + " exceeds length of '" + fa.displayName() + "'.");
                }
                if (endLit != null && endLit.compareTo(BigInteger.valueOf(fa.length())) > 0) {
                    model.diagnostics().error("E3052", expr.end().pos(), "Slice end index " + endLit + " exceeds length of '" + fa.displayName() + "'.");
                }
                yield new SliceViewSemanticType(fa.elementType());
            }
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
                boolean sliceAutoDeref = false;
                SemanticType sliceBase = targetType;
                if (targetType instanceof ManagedRefSemanticType(SemanticType refTarget) && refTarget instanceof CompositeSemanticType) {
                    sliceBase = refTarget;
                    sliceAutoDeref = true;
                }
                if (sliceBase instanceof CompositeSemanticType comp) {
                    List<CompositeSemanticType> sliceables = BuiltinTypes.findProtocolSpecializations(comp, BuiltinTypes.SLICEABLE_TEMPLATE);
                    if (!sliceables.isEmpty()) {
                        yield resolveSliceProtocol(expr, comp, sliceAutoDeref, context);
                    }
                }
                model.diagnostics().error("E3054", expr.pos(), "Type '" + targetType.displayName() + "' cannot be sliced.");
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveIndexProtocol(
            IndexExpression expr,
            CompositeSemanticType comp,
            boolean autoDeref,
            List<CompositeSemanticType> indexables,
            AnalysisContext context
    ) {
        SemanticType singleKeyHint = (indexables.size() == 1 && indexables.getFirst().genericTypeArguments().size() == 2)
                ? indexables.getFirst().genericTypeArguments().get(0)
                : null;
        AnalysisContext idxCtx = singleKeyHint != null
                ? context.withoutCalleeAndExpectedType().withExpectedType(singleKeyHint)
                : context.withoutCalleeAndExpectedType();
        SemanticType indexType = visitExpression(expr.index(), idxCtx);
        if (indexType.isError()) {
            return ErrorType.INSTANCE;
        }
        IntLiteralRange indexLit = extractIntLiteralRange(expr.index());
        FloatLiteralGroup floatLit = extractFloatLiteral(expr.index());

        CompositeSemanticType matchedIface = null;
        int bestCost = Integer.MAX_VALUE;
        boolean ambiguous = false;
        for (CompositeSemanticType iface : indexables) {
            if (iface.genericTypeArguments().size() != 2) continue;
            SemanticType k = iface.genericTypeArguments().get(0);
            int cost = -1;
            if (k.equals(indexType)) {
                cost = 0;
            } else if (TypeCompatibility.isAssignable(k, indexType, indexLit, floatLit, false)) {
                cost = 1;
            } else if (k == PrimitiveType.ULONG && indexType.isInteger()) {
                cost = 2;
            }
            if (cost >= 0) {
                if (cost < bestCost) {
                    bestCost = cost;
                    matchedIface = iface;
                    ambiguous = false;
                } else if (cost == bestCost) {
                    ambiguous = true;
                }
            }
        }

        if (matchedIface == null) {
            String expectedKeys = String.join(", ", indexables.stream()
                    .filter(i -> i.genericTypeArguments().size() == 2)
                    .map(i -> "'" + i.genericTypeArguments().get(0).displayName() + "'")
                    .toList());
            model.diagnostics().error(
                    "E3050",
                    expr.index().pos(),
                    "Incompatible index type '" + indexType.displayName() + "' for '" + comp.displayName()
                            + "' (expected " + expectedKeys + ")."
            );
            return ErrorType.INSTANCE;
        }
        if (ambiguous) {
            model.diagnostics().error(
                    "E3071",
                    expr.index().pos(),
                    "Ambiguous index operation on '" + comp.displayName() + "' with index of type '" + indexType.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        SemanticType keyType = matchedIface.genericTypeArguments().get(0);
        SemanticType valType = matchedIface.genericTypeArguments().get(1);
        if (keyType == PrimitiveType.ULONG && indexLit != null && indexLit.min().signum() < 0) {
            model.diagnostics().error("E3051", expr.index().pos(), "Index expression cannot be negative.");
        }
        adaptFloatLiteralIfUntyped(expr.index(), keyType);

        FunctionSymbol getter = comp.findExactInstanceMethod("get", List.of(keyType)).orElse(null);
        if (getter == null) {
            model.diagnostics().error("E3053", expr.pos(), "Type '" + comp.displayName() + "' has no accessible 'get(" + keyType.displayName() + ")' method.");
            return ErrorType.INSTANCE;
        }

        boolean isWritable = BuiltinTypes.findProtocolSpecializations(comp, BuiltinTypes.WRITABLE_INDEXABLE_TEMPLATE).stream()
                .anyMatch(wi -> wi.genericTypeArguments().size() == 2
                        && wi.genericTypeArguments().get(0).equals(keyType)
                        && wi.genericTypeArguments().get(1).equals(valType));
        FunctionSymbol setter = isWritable
                ? comp.findExactInstanceMethod("set", List.of(keyType, valType)).orElse(null)
                : null;

        // Non-virtual value types redirect directly; classes and interfaces dispatch via paired [safe, unsafe] slots
        if (context.isUnsafeContext() && comp.isValueType()) {
            getter = comp.findUnsafeVariantInHierarchy(getter, false).orElse(getter);
            if (setter != null) {
                setter = comp.findUnsafeVariantInHierarchy(setter, false).orElse(setter);
            }
        }
        SemanticType effectiveValueType = getter.signature().returnType();
        model.recordIndexProtocolPlan(expr, new SemanticModel.IndexProtocolPlan(
                comp, autoDeref, keyType, effectiveValueType, getter, setter
        ));
        return effectiveValueType;
    }

    private SemanticType resolveSliceProtocol(
            SliceExpression expr,
            CompositeSemanticType comp,
            boolean autoDeref,
            AnalysisContext context
    ) {
        FunctionSymbol sliceMethod = comp.findExactInstanceMethod("slice", List.of(PrimitiveType.ULONG, PrimitiveType.ULONG)).orElse(null);
        FunctionSymbol sizeMethod = comp.findExactInstanceMethod("size", List.of()).orElse(null);
        if (sliceMethod == null || sizeMethod == null) {
            model.diagnostics().error("E3054", expr.pos(), "Type '" + comp.displayName() + "' does not provide 'slice(ulong, ulong)' and 'size()'.");
            return ErrorType.INSTANCE;
        }
        if (context.isUnsafeContext() && comp.isValueType()) {
            sliceMethod = comp.findUnsafeVariantInHierarchy(sliceMethod, false).orElse(sliceMethod);
        }
        model.recordSliceProtocolPlan(expr, new SemanticModel.SliceProtocolPlan(comp, autoDeref, sliceMethod, sizeMethod));
        return sliceMethod.signature().returnType();
    }

    private void checkRedundantSliceableWritableIndexable(CompositeSemanticType owner, Position pos) {
        if (owner.isAnnotation() || owner.isDummy()) {
            return;
        }
        if (owner.genericTemplate().map(t -> t == BuiltinTypes.WRITABLE_SLICEABLE_TEMPLATE).orElse(false)) {
            return;
        }
        if (excPass.isWarningSuppressed("W2010")) {
            return;
        }
        List<CompositeSemanticType> sliceables = BuiltinTypes.findProtocolSpecializations(owner, BuiltinTypes.SLICEABLE_TEMPLATE);
        List<CompositeSemanticType> writables = sliceables.isEmpty()
                ? List.of()
                : BuiltinTypes.findProtocolSpecializations(owner, BuiltinTypes.WRITABLE_INDEXABLE_TEMPLATE);
        if (!sliceables.isEmpty() && !writables.isEmpty()) {
            List<CompositeSemanticType> writableSliceables = BuiltinTypes.findProtocolSpecializations(owner, BuiltinTypes.WRITABLE_SLICEABLE_TEMPLATE);

            for (CompositeSemanticType s : sliceables) {
                if (s.genericTypeArguments().size() != 1) continue;
                SemanticType elemType = s.genericTypeArguments().getFirst();
                boolean hasMatchingWritable = writables.stream().anyMatch(w ->
                        w.genericTypeArguments().size() == 2
                                && w.genericTypeArguments().get(0) == PrimitiveType.ULONG
                                && w.genericTypeArguments().get(1).equals(elemType));
                if (!hasMatchingWritable) continue;
                boolean alreadyWritableSliceable = writableSliceables.stream().anyMatch(ws ->
                        ws.genericTypeArguments().size() == 1
                                && ws.genericTypeArguments().getFirst().equals(elemType));
                if (!alreadyWritableSliceable) {
                    model.diagnostics().warning(
                            "W2010",
                            pos,
                            "Type '" + owner.name() + "' implements both 'Sliceable<" + elemType.displayName()
                                    + ">' and 'WritableIndexable<ulong, " + elemType.displayName()
                                    + ">' separately; consider implementing 'WritableSliceable<" + elemType.displayName()
                                    + ">' instead (or suppress with @SuppressWarnings(\"writable-sliceable\"))."
                    );
                }
            }
        }

        // General pure combining interface check: warn if 'owner' implements 2+ interfaces separately
        // when a visible pure combining interface (extending >= 2 interfaces with no new members) exists.
        if (!owner.isInterface() && owner.allSuperInterfaces().size() >= 2) {
            Set<CompositeSemanticType> candidateCombiners = new LinkedHashSet<>();
            for (TypeSymbol ts : model.moduleScope().localTypes()) {
                if (ts.type() instanceof CompositeSemanticType c) {
                    candidateCombiners.add(c);
                }
            }
            for (List<TypeSymbol> importedList : model.allImportedTypes().values()) {
                for (TypeSymbol ts : importedList) {
                    if (ts.type() instanceof CompositeSemanticType c) {
                        candidateCombiners.add(c);
                    }
                }
            }
            for (CompositeSemanticType cand : candidateCombiners) {
                if (cand == owner
                        || !cand.isInterface()
                        || cand.isAnnotation()
                        || cand.isGenericSpecialization()
                        || cand.interfaces().size() < 2
                        || !cand.allDeclaredInstanceMethods().isEmpty()
                        || !cand.allDeclaredProperties().isEmpty()
                        || owner.isSubtypeOf(cand)) {
                    continue;
                }
                boolean implementsAll = true;
                for (CompositeSemanticType req : cand.interfaces()) {
                    if (!owner.isSubtypeOf(req)) {
                        implementsAll = false;
                        break;
                    }
                }
                if (implementsAll) {
                    String parentsList = cand.interfaces().stream()
                            .map(c -> "'" + c.displayName() + "'")
                            .collect(java.util.stream.Collectors.joining(", "));
                    model.diagnostics().warning(
                            "W2010",
                            pos,
                            "Type '" + owner.name() + "' implements " + parentsList
                                    + " separately; consider implementing '" + cand.displayName()
                                    + "' instead (or suppress with @SuppressWarnings(\"combining-interface\"))."
                    );
                }
            }
        }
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
                    "Null assertion '!' requires a nullable type (got '" + innerType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }
        if (innerType == NullType.INSTANCE) {
            model.diagnostics().warning("W3002", expr.operator().pos(), "Null assertion '!' on literal 'null' will always fail at runtime.");
        }
        if (innerType instanceof OptionalSemanticType(SemanticType unwrapped)) {
            return unwrapped;
        }
        return innerType;
    }

    @Override
    public SemanticType visitSafetyBlockExpression(SafetyBlockExpression expr, AnalysisContext context) {
        checkRedundantSafetyBlock(expr.isUnsafe(), expr.pos(), context);
        Scope blockScope = new Scope(ScopeKind.BLOCK_EXPRESSION, context.scope());
        AnalysisContext.YieldCollector collector = new AnalysisContext.YieldCollector();
        AnalysisContext blockCtx = context.enterBlockExpression(blockScope, collector).withUnsafeContext(expr.isUnsafe());

        for (Statement stmt : expr.statements()) {
            visitStatement(stmt, blockCtx);
        }

        if (collector.isEmpty()) {
            return PrimitiveType.VOID;
        }
        if (!FlowValidator.definitelyYields(model, expr.statements())) {
            model.diagnostics().error(
                    "E3087",
                    expr.pos(),
                    "'" + expr.keyword().lexeme() + "' block expression with 'yield' must yield a value on all control-flow paths."
            );
        }
        List<AnalysisContext.YieldEntry> entries = collector.entries();
        SemanticType current = entries.getFirst().type();
        IntLiteralRange currentLit = entries.getFirst().intLiteralRange();
        FloatLiteralGroup currentFloat = entries.getFirst().floatLiteralGroup();
        List<Expression> yieldedExprs = new ArrayList<>(entries.size());
        if (entries.getFirst().sourceExpr() != null) {
            yieldedExprs.add(entries.getFirst().sourceExpr());
        }
        for (int i = 1; i < entries.size(); i++) {
            AnalysisContext.YieldEntry next = entries.get(i);
            current = unifyBranchTypes(expr.pos(), current, currentLit, next.type(), next.intLiteralRange());
            currentLit = (currentLit != null && next.intLiteralRange() != null)
                    ? IntLiteralRange.union(currentLit, next.intLiteralRange()) : null;
            currentFloat = (currentFloat != null && next.floatLiteralGroup() != null)
                    ? FloatLiteralGroup.union(currentFloat, next.floatLiteralGroup()) : null;
            if (next.sourceExpr() != null) {
                yieldedExprs.add(next.sourceExpr());
            }
        }
        if (currentLit != null && !current.isError() && !current.isVoid()) {
            model.recordLiteralRange(expr, currentLit);
        }
        if (currentFloat != null && !current.isError() && !current.isVoid()) {
            model.recordFloatLiteralGroup(expr, currentFloat, yieldedExprs);
        }
        return current;
    }

    @Override
    public SemanticType visitBlockExpression(BlockExpression expr, AnalysisContext context) {
        if (expr.statements().isEmpty() && context.expectedType() != null) {
            SemanticType exp = context.expectedType();
            if (exp instanceof DummySemanticType) {
                model.recordEmptyBraceTarget(expr, DummySemanticType.INSTANCE);
                dummyPass.recordEmptyBraceDummySchema(expr);
                return DummySemanticType.INSTANCE;
            }
            if (exp instanceof CompositeSemanticType comp && (comp.isStruct() || comp.isUnion() || comp.isDummy())) {
                model.recordEmptyBraceTarget(expr, comp);
                return comp;
            }
            if (exp instanceof FixedArraySemanticType fa) {
                model.recordEmptyBraceTarget(expr, fa);
                return fa;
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

        if (!FlowValidator.definitelyYields(model, expr.statements())) {
            model.diagnostics().error("E3087", expr.pos(), "Block expression with 'yield' must yield a value on all control-flow paths.");
        }

        List<AnalysisContext.YieldEntry> entries = collector.entries();
        SemanticType current = entries.getFirst().type();
        IntLiteralRange currentLit = entries.getFirst().intLiteralRange();
        FloatLiteralGroup currentFloat = entries.getFirst().floatLiteralGroup();
        List<Expression> yieldedExprs = new ArrayList<>(entries.size());
        if (entries.getFirst().sourceExpr() != null) {
            yieldedExprs.add(entries.getFirst().sourceExpr());
        }
        for (int i = 1; i < entries.size(); i++) {
            AnalysisContext.YieldEntry next = entries.get(i);
            current = unifyBranchTypes(expr.pos(), current, currentLit, next.type(), next.intLiteralRange());
            currentLit = (currentLit != null && next.intLiteralRange() != null)
                    ? IntLiteralRange.union(currentLit, next.intLiteralRange()) : null;
            currentFloat = (currentFloat != null && next.floatLiteralGroup() != null)
                    ? FloatLiteralGroup.union(currentFloat, next.floatLiteralGroup()) : null;
            if (next.sourceExpr() != null) {
                yieldedExprs.add(next.sourceExpr());
            }
        }
        if (currentLit != null && !current.isError() && !current.isVoid()) {
            model.recordLiteralRange(expr, currentLit);
        }
        if (currentFloat != null && !current.isError() && !current.isVoid()) {
            model.recordFloatLiteralGroup(expr, currentFloat, yieldedExprs);
        }
        return current;
    }

    @Override
    public SemanticType visitNewObjectExpression(NewObjectExpression expr, AnalysisContext context) {
        List<OverloadResolver.CallArgument> preEvalArgs = null;
        SemanticType targetType;

        if (expr.targetType() instanceof ParameterizedType pt && pt.isDiamond()) {
            preEvalArgs = callPass.evalCallArguments(expr.arguments(), context);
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
            if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
            return ErrorType.INSTANCE;
        }
        if (targetType.isVoid()) {
            if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
            model.diagnostics().error("E3057", expr.targetType().pos(), "Cannot allocate 'void' with 'new'.");
            return ErrorType.INSTANCE;
        }

        if (targetType instanceof CompositeSemanticType composite) {
            if (composite.isInterface()) {
                if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Cannot instantiate interface '" + composite.name() + "' with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (composite.isAbstract()) {
                if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Cannot instantiate abstract class '" + composite.name() + "' with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (composite.isEnum()) {
                if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Enum type '" + composite.name() + "' cannot be instantiated with 'new'.");
                return ErrorType.INSTANCE;
            }
            if (composite.isDummy()) {
                if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3058", expr.pos(), "Static dummy '" + composite.name() + "' is always heap-allocated implicitly; use a brace literal '{ ... }' without 'new'.");
                return ErrorType.INSTANCE;
            }
            if (!model.layout().isSized(composite)) {
                if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
                model.diagnostics().error("E3055", expr.targetType().pos(), "Cannot allocate unsized type '" + composite.displayName() + "'.");
                return ErrorType.INSTANCE;
            }
            SemanticType constructed = preEvalArgs != null
                    ? callPass.resolveConstructorCallWithArgs(expr, composite, preEvalArgs, expr.pos(), context, false)
                    : callPass.resolveConstructorCall(expr, composite, expr.arguments(), expr.pos(), context, false);
            if (constructed.isError()) {
                return ErrorType.INSTANCE;
            }
            // Classes são referências gerenciadas implícitas (retornam 'Class' direto); structs/unions retornam 'T^'.
            return composite.isClass() ? composite : new ManagedRefSemanticType(composite);
        }

        if (preEvalArgs == null) callPass.visitArguments(expr.arguments(), context);
        model.diagnostics().error(
                "E3058",
                expr.pos(),
                "Object allocation with 'new " + targetType.displayName() + "(...)' requires a declared struct, union, or class type."
        );
        return ErrorType.INSTANCE;
    }

    @Override
    public SemanticType visitNewBraceExpression(NewBraceExpression expr, AnalysisContext context) {
        return dummyPass.analyzeNewBrace(expr, context);
    }

    @Override
    public SemanticType visitNewValueExpression(NewValueExpression expr, AnalysisContext context) {
        SemanticType valType = visitExpression(expr.value(), context.withoutCalleeAndExpectedType());
        if (valType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (valType.isVoid()) {
            model.diagnostics().error("E3057", expr.value().pos(), "Cannot box 'void' with 'new (...)'.");
            return ErrorType.INSTANCE;
        }
        if (valType == NullType.INSTANCE) {
            model.diagnostics().error("E3058", expr.value().pos(), "Cannot box untyped 'null' with 'new (...)'; cast to a concrete value type first.");
            return ErrorType.INSTANCE;
        }
        if (valType == ObjectSemanticType.INSTANCE
                || valType instanceof DummySemanticType
                || (valType instanceof CompositeSemanticType comp && comp.isReferenceType())) {
            model.diagnostics().error(
                    "E3058",
                    expr.value().pos(),
                    "Type '" + valType.displayName() + "' is already an implicit managed reference; 'new (...)' is only for value types."
            );
            return ErrorType.INSTANCE;
        }
        if (!model.layout().isSized(valType)) {
            model.diagnostics().error("E3055", expr.value().pos(), "Cannot box unsized type '" + valType.displayName() + "' with 'new (...)'.");
            return ErrorType.INSTANCE;
        }
        return new ManagedRefSemanticType(valType);
    }

    @Override
    public SemanticType visitNewArrayExpression(NewArrayExpression expr, AnalysisContext context) {
        SemanticType elemType = resolver(context).resolve(expr.elementType());
        for (Expression dimExpr : expr.dimensions()) {
            SemanticType sizeType = visitExpression(dimExpr, context.withoutCalleeAndExpectedType());
            checkAllocationSize(dimExpr.pos(), sizeType, extractIntLiteralValue(dimExpr));
        }

        if (elemType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (elemType.isVoid() || !model.layout().isSized(elemType)) {
            model.diagnostics().error("E3055", expr.elementType().pos(), "Cannot allocate array of unsized type '" + elemType.displayName() + "'.");
            return ErrorType.INSTANCE;
        }
        if (expr.isRectangular()) {
            return new RectangularArraySemanticType(elemType, expr.rank());
        }
        return new SliceSemanticType(elemType);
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
        if (expr.targetType() instanceof SimpleType st && !st.isPrimitive() && !st.isQualified()) {
            String ident = st.type().lexeme();
            boolean isKnownType = context.typeBindings().containsKey(ident)
                    || memRes.resolveTypeSymbol(ident, st.type().pos(), context).isPresent()
                    || model.resolveLocalGenericType(ident).isPresent();
            if (!isKnownType) {
                boolean isCallableIdent = isValueIdentifierInScope(ident, context)
                        || !context.scope().resolveFunctions(ident).isEmpty()
                        || !model.resolveImportedFunctions(ident).isEmpty()
                        || (context.currentType() != null && (!context.currentType().resolveInstanceMethodsInHierarchy(ident).isEmpty()
                        || !context.currentType().resolveStaticMethodsInHierarchy(ident).isEmpty()));
                if (isCallableIdent) {
                    CallExpression synthCall = new CallExpression(
                            new IdentifierExpression(st.type()),
                            List.of(expr.expression()),
                            st.type()
                    );
                    SemanticType callRet = callPass.analyzeCall(synthCall, context);
                    model.recordExpressionType(synthCall, callRet);
                    model.recordReinterpretedCastCall(expr, synthCall);
                    return callRet;
                }
            }
        }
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
            SemanticType targetElem = (targetType instanceof SliceViewSemanticType tv)
                    ? tv.elementType() : ((SliceSemanticType) targetType).elementType();
            SemanticType sourceElem = (sourceType instanceof SliceViewSemanticType sv)
                    ? sv.elementType() : ((SliceSemanticType) sourceType).elementType();
            OptionalLong targetSize = model.layout().sizeOf(targetElem);
            OptionalLong sourceSize = model.layout().sizeOf(sourceElem);
            OptionalLong targetAlign = model.layout().alignOf(targetElem);
            OptionalLong sourceAlign = model.layout().alignOf(sourceElem);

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
        dummyPass.checkDynamicUnboxing(targetType, expr.expression(), true, expr.pos());
        model.recordCastKind(expr, kind);
        return targetType;
    }

    @Override
    public SemanticType visitTypeOfExpression(TypeOfExpression expr, AnalysisContext context) {
        SemanticType targetType;
        Expression dynamicExpr = null;
        Position errPos;
        if (expr.isTypeQuery()) {
            errPos = expr.targetType().pos();
            if (expr.targetType() instanceof SimpleType st
                    && !st.isQualified()
                    && st.type().type() == TokenType.IDENTIFIER
                    && isValueIdentifierInScope(st.type().lexeme(), context)) {
                dynamicExpr = new IdentifierExpression(st.type());
                targetType = visitExpression(dynamicExpr, context.withoutCalleeAndExpectedType());
            } else if (expr.targetType() instanceof SimpleType st
                    && st.isQualified()
                    && isQualifiedSizeofExpression(st, context)) {
                dynamicExpr = new MemberAccessExpression(new IdentifierExpression(st.qualifier()), st.type(), false);
                targetType = visitExpression(dynamicExpr, context.withoutCalleeAndExpectedType());
            } else if (expr.targetType() instanceof ArrayType arr
                    && arr.isFixedSize()
                    && arr.baseType() instanceof SimpleType st
                    && !st.isQualified()
                    && st.type().type() == TokenType.IDENTIFIER
                    && isValueIdentifierInScope(st.type().lexeme(), context)) {
                dynamicExpr = new IndexExpression(
                        new IdentifierExpression(st.type()),
                        new LiteralExpression(arr.sizeToken()),
                        arr.closeBracketToken()
                );
                targetType = visitExpression(dynamicExpr, context.withoutCalleeAndExpectedType());
            } else {
                targetType = resolver(context).resolve(expr.targetType());
            }
        } else {
            errPos = expr.targetExpression().pos();
            dynamicExpr = expr.targetExpression();
            targetType = visitExpression(dynamicExpr, context.withoutCalleeAndExpectedType());
        }

        if (targetType.isError()) {
            return ErrorType.INSTANCE;
        }
        if (targetType == NullType.INSTANCE) {
            model.diagnostics().error("E3060", errPos, "Cannot apply 'typeof' to untyped 'null'.");
            return ErrorType.INSTANCE;
        }
        boolean isDynamicLookup = dynamicExpr != null && isPolymorphicTypeOfTarget(targetType);
        model.recordTypeOfPlan(expr, new SemanticModel.TypeOfPlan(targetType, dynamicExpr, isDynamicLookup));
        return TypeSemanticType.INSTANCE;
    }

    private static boolean isPolymorphicTypeOfTarget(SemanticType type) {
        if (type == ObjectSemanticType.INSTANCE || type instanceof DummySemanticType) {
            return true;
        }
        return type instanceof CompositeSemanticType comp && comp.isReferenceType();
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
            } else if (expr.targetType() instanceof ArrayType arr
                    && arr.isFixedSize()
                    && arr.baseType() instanceof SimpleType st
                    && !st.isQualified()
                    && st.type().type() == TokenType.IDENTIFIER
                    && isValueIdentifierInScope(st.type().lexeme(), context)) {
                IndexExpression idxExpr = new IndexExpression(
                        new IdentifierExpression(st.type()),
                        new LiteralExpression(arr.sizeToken()),
                        arr.closeBracketToken()
                );
                targetType = visitExpression(idxExpr, context.withoutCalleeAndExpectedType());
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
        return asmPass.analyze(expr, context);
    }

    void markRootLocalInitialized(Expression target, AnalysisContext context) {
        Expression cur = target;
        while (cur != null) {
            if (cur instanceof IdentifierExpression id) {
                resolveNonModuleVariable(context.scope(), id.token().lexeme())
                        .ifPresent(uninitializedLocals::remove);
                return;
            }
            if (cur instanceof MemberAccessExpression mem) {
                cur = mem.object();
            } else if (cur instanceof IndexExpression idx) {
                cur = idx.target();
            } else {
                return;
            }
        }
    }

    void markTargetVariableMutated(Expression target, AnalysisContext context) {
        if (target == null) {
            return;
        }
        boolean insideLambda = context.lambdaFrame() != null;
        Expression cur = target;
        while (true) {
            if (cur instanceof IdentifierExpression id) {
                if (model.getSymbol(id).orElse(null) instanceof VariableSymbol sym && !sym.isGlobal()) {
                    model.markVariableMutated(sym, insideLambda);
                }
                return;
            }
            if (cur instanceof MemberAccessExpression mem) {
                SemanticType objType = model.getExpressionType(mem.object()).orElse(null);
                if (objType instanceof CompositeSemanticType comp && comp.isValueType()) {
                    cur = mem.object();
                    continue;
                }
                return;
            }
            if (cur instanceof IndexExpression idx) {
                SemanticType objType = model.getExpressionType(idx.target()).orElse(null);
                if (objType instanceof FixedArraySemanticType) {
                    cur = idx.target();
                    continue;
                }
                return;
            }
            return;
        }
    }

    @Override
    public SemanticType visitLambdaExpression(LambdaExpression expr, AnalysisContext context) {
        List<SemanticType> expectedParamTypes = null;
        SemanticType expectedRetType = null;

        if (context.lambdaTargetHint() != null) {
            expectedParamTypes = context.lambdaTargetHint().parameterTypes();
            expectedRetType = context.lambdaTargetHint().returnType();
        } else if (context.expectedType() != null && !context.expectedType().isError()) {
            SemanticType exp = context.expectedType();
            if (exp instanceof FunctionSemanticType fn) {
                expectedParamTypes = fn.parameterTypes();
                expectedRetType = fn.returnType();
            } else if (exp instanceof ManagedRefSemanticType(SemanticType refT) && refT instanceof FunctionSemanticType fn) {
                expectedParamTypes = fn.parameterTypes();
                expectedRetType = fn.returnType();
            } else if (exp instanceof CompositeSemanticType comp && comp.isInterface()) {
                Optional<FunctionSymbol> samOpt = BuiltinTypes.findSamMethod(comp);
                if (samOpt.isPresent()) {
                    expectedParamTypes = samOpt.get().signature().parameterTypes();
                    expectedRetType = samOpt.get().signature().returnType();
                }
            }
        }

        List<LambdaExpression.LambdaParameter> rawParams = expr.parameters();
        if (expectedParamTypes != null && expectedParamTypes.size() != rawParams.size()) {
            model.diagnostics().error(
                    "E3075",
                    expr.pos(),
                    "Lambda expects " + rawParams.size() + " parameter(s), but target type expects "
                            + expectedParamTypes.size() + "."
            );
            expectedParamTypes = null;
        }

        Scope lambdaScope = new Scope(ScopeKind.FUNCTION, context.scope());
        List<SemanticType> resolvedParamTypes = new ArrayList<>(rawParams.size());
        List<String> paramNames = new ArrayList<>(rawParams.size());
        List<VariableSymbol> paramSymbols = new ArrayList<>(rawParams.size());
        TypeResolver res = resolver(context);
        boolean paramError = false;

        for (int i = 0; i < rawParams.size(); i++) {
            LambdaExpression.LambdaParameter lp = rawParams.get(i);
            SemanticType pType;
            if (lp.hasExplicitType()) {
                pType = res.resolve(lp.explicitType());
                if (pType.isVoid()) {
                    model.diagnostics().error("E2007", lp.explicitType().pos(), "Lambda parameter '" + lp.name().lexeme() + "' cannot have type 'void'.");
                    pType = ErrorType.INSTANCE;
                }
                if (expectedParamTypes != null && expectedParamTypes.get(i) != null
                        && !pType.isError() && !expectedParamTypes.get(i).isError()
                        && !pType.equals(expectedParamTypes.get(i))) {
                    model.diagnostics().error(
                            "E3099",
                            lp.explicitType().pos(),
                            "Incompatible lambda parameter type '" + pType.displayName()
                                    + "' for parameter '" + lp.name().lexeme() + "' (expected '"
                                    + expectedParamTypes.get(i).displayName() + "')."
                    );
                }
            } else if (expectedParamTypes != null && expectedParamTypes.get(i) != null && !expectedParamTypes.get(i).isError()) {
                pType = expectedParamTypes.get(i);
            } else {
                model.diagnostics().error(
                        "E3099",
                        lp.name().pos(),
                        "Cannot infer type for lambda parameter '" + lp.name().lexeme()
                                + "'; specify parameter types explicitly or provide a target function/interface type."
                );
                pType = ErrorType.INSTANCE;
                paramError = true;
            }
            VariableSymbol pSym = new VariableSymbol(lp.name().lexeme(), pType, Set.of(), lp.name().pos(), false, true, false);
            if (!lambdaScope.declareVariable(pSym)) {
                model.diagnostics().error("E3047", lp.name().pos(), "Duplicate lambda parameter '" + lp.name().lexeme() + "'.");
            }
            resolvedParamTypes.add(pType);
            paramNames.add(lp.name().lexeme());
            paramSymbols.add(pSym);
        }

        boolean isAsyncLambda = expr.isAsync();
        SemanticType logicalExpectedRet = expectedRetType;
        if (isAsyncLambda && expectedRetType != null && !expectedRetType.isError()) {
            Optional<SemanticType> promElem = BuiltinTypes.extractPromiseElementType(expectedRetType);
            if (promElem.isPresent()) {
                SemanticType el = promElem.get();
                logicalExpectedRet = el.equals(BuiltinTypes.UNIT) ? PrimitiveType.VOID : el;
            } else {
                logicalExpectedRet = null;
            }
        }
        AnalysisContext.LambdaFrame frame = new AnalysisContext.LambdaFrame(lambdaScope, context.lambdaFrame(), logicalExpectedRet);
        SemanticType placeholderRet = logicalExpectedRet != null ? logicalExpectedRet : PrimitiveType.VOID;
        FunctionSymbol synthFn = new FunctionSymbol(
                "<lambda>",
                new FunctionSemanticType(placeholderRet, resolvedParamTypes),
                paramNames,
                isAsyncLambda ? Set.of(TokenType.KW_ASYNC) : Set.of(),
                expr.pos(),
                true
        );
        AnalysisContext lambdaCtx = isAsyncLambda
                ? context.enterAsyncLambda(lambdaScope, synthFn, frame, logicalExpectedRet)
                : context.enterLambda(lambdaScope, synthFn, frame);
        expectedRetType = logicalExpectedRet;

        SemanticType finalReturnType;
        if (!expr.isBlockBody()) {
            Expression bodyExpr = expr.expressionBody();
            if (expectedRetType == PrimitiveType.VOID) {
                visitExpression(bodyExpr, lambdaCtx.withoutCalleeAndExpectedType());
                finalReturnType = PrimitiveType.VOID;
            } else {
                AnalysisContext bodyCtx = expectedRetType != null
                        ? lambdaCtx.withExpectedType(expectedRetType)
                        : lambdaCtx.withoutCalleeAndExpectedType();
                SemanticType bodyType = visitExpression(bodyExpr, bodyCtx);
                if (expectedRetType != null) {
                    if (!bodyType.isError() && !expectedRetType.isError()) {
                        IntLiteralRange lit = extractIntLiteralRange(bodyExpr);
                        FloatLiteralGroup flit = extractFloatLiteral(bodyExpr);
                        if (!TypeCompatibility.isAssignable(expectedRetType, bodyType, lit, flit, false)) {
                            model.diagnostics().error(
                                    "E3094",
                                    bodyExpr.pos(),
                                    "Lambda body of type '" + bodyType.displayName()
                                            + "' is not assignable to expected return type '"
                                            + expectedRetType.displayName() + "'."
                            );
                        } else {
                            adaptFloatLiteralIfUntyped(bodyExpr, expectedRetType);
                        }
                    }
                    finalReturnType = expectedRetType;
                } else {
                    finalReturnType = bodyType;
                }
            }
        } else {
            for (Statement s : expr.blockBody().statements()) {
                visitStatement(s, lambdaCtx);
            }
            if (expectedRetType != null) {
                if (!expectedRetType.isVoid() && !expectedRetType.isError()
                        && !FlowValidator.definitelyReturns(model, expr.blockBody().statements())) {
                    model.diagnostics().error(
                            "E4001",
                            expr.pos(),
                            "Lambda body may exit without returning a value of type '" + expectedRetType.displayName() + "'."
                    );
                }
                finalReturnType = expectedRetType;
            } else {
                List<AnalysisContext.LambdaFrame.ReturnEntry> rets = frame.returnEntries();
                if (rets.isEmpty()) {
                    finalReturnType = PrimitiveType.VOID;
                } else {
                    boolean allVoid = rets.stream().allMatch(r -> r.type().isVoid());
                    boolean anyVoid = rets.stream().anyMatch(r -> r.type().isVoid());
                    if (allVoid) {
                        finalReturnType = PrimitiveType.VOID;
                    } else if (anyVoid) {
                        model.diagnostics().error("E3094", expr.pos(), "Inconsistent return statements in lambda: mixing 'void' and value returns.");
                        finalReturnType = ErrorType.INSTANCE;
                    } else {
                        SemanticType cur = rets.getFirst().type();
                        IntLiteralRange curLit = rets.getFirst().intLiteralRange();
                        for (int i = 1; i < rets.size(); i++) {
                            var nxt = rets.get(i);
                            cur = unifyBranchTypes(nxt.pos(), cur, curLit, nxt.type(), nxt.intLiteralRange());
                            curLit = (curLit != null && nxt.intLiteralRange() != null)
                                    ? IntLiteralRange.union(curLit, nxt.intLiteralRange()) : null;
                        }
                        if (!cur.isError() && !FlowValidator.definitelyReturns(model, expr.blockBody().statements())) {
                            model.diagnostics().error(
                                    "E4001",
                                    expr.pos(),
                                    "Lambda body may exit without returning a value of type '" + cur.displayName() + "'."
                            );
                        }
                        finalReturnType = cur;
                    }
                }
            }
        }

        if (paramError || finalReturnType.isError()) {
            return ErrorType.INSTANCE;
        }

        List<VariableSymbol> captured = frame.capturedVariables();
        for (VariableSymbol cap : captured) {
            model.markVariableCaptured(cap);
        }
        boolean capturesThis = frame.capturesThis();
        boolean isDelegate = !captured.isEmpty() || capturesThis;
        SemanticModel.AsyncCallableInfo lambdaAsyncInfo = null;
        SemanticType externalReturnType = finalReturnType;
        if (isAsyncLambda) {
            SemanticType elemType = finalReturnType.isVoid() ? BuiltinTypes.UNIT : finalReturnType;
            SemanticType prom = model.genericInstantiator().instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), expr.pos());
            SemanticType poll = model.genericInstantiator().instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), expr.pos());
            if (prom instanceof CompositeSemanticType promComp && poll instanceof CompositeSemanticType pollComp) {
                externalReturnType = promComp;
                lambdaAsyncInfo = new SemanticModel.AsyncCallableInfo(finalReturnType, elemType, promComp, pollComp);
            } else {
                return ErrorType.INSTANCE;
            }
        }
        FunctionSemanticType fnSig = new FunctionSemanticType(externalReturnType, resolvedParamTypes);
        CompositeSemanticType thisOwner = capturesThis ? context.currentType() : null;
        boolean thisIsEnumStorage = capturesThis && thisOwner != null && thisOwner.isEnum();

        SemanticModel.LambdaPlan plan = new SemanticModel.LambdaPlan(
                expr, fnSig, paramSymbols, captured, capturesThis, thisOwner, thisIsEnumStorage,
                isDelegate, model.allocateLambdaId(), lambdaAsyncInfo
        );
        model.recordLambdaPlan(expr, plan);
        return isDelegate ? new ManagedRefSemanticType(fnSig) : fnSig;
    }

    @Override
    public SemanticType visitAwaitExpression(AwaitExpression expr, AnalysisContext context) {
        if (!context.isInAsyncContext()) {
            model.diagnostics().error(
                    "E3090",
                    expr.keyword().pos(),
                    "'await' can only be used inside an 'async' function, method, block, or lambda."
            );
        } else if (context.synchronizedDepth() > 0) {
            model.diagnostics().error(
                    "E3091",
                    expr.keyword().pos(),
                    "'await' cannot be used inside a 'synchronized' block; release the monitor before suspending."
            );
        }

        SemanticType opType = visitExpression(expr.operand(), context.withoutCalleeAndExpectedType());
        if (opType.isError()) {
            return ErrorType.INSTANCE;
        }
        Optional<SemanticType> elemOpt = BuiltinTypes.extractPromiseElementType(opType);
        if (elemOpt.isEmpty()) {
            model.diagnostics().error(
                    "E3092",
                    expr.operand().pos(),
                    "'await' operand must implement 'Promise<T>' (got '" + opType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }
        SemanticType elemType = elemOpt.get();
        SemanticType prom = model.genericInstantiator().instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), expr.pos());
        SemanticType poll = model.genericInstantiator().instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), expr.pos());
        if (!(prom instanceof CompositeSemanticType promComp) || !(poll instanceof CompositeSemanticType pollComp)) {
            return ErrorType.INSTANCE;
        }
        SemanticType resultType = elemType.equals(BuiltinTypes.UNIT) ? PrimitiveType.VOID : elemType;
        model.recordAwaitInfo(expr, new SemanticModel.AwaitInfo(promComp, elemType, pollComp, resultType));
        return resultType;
    }

    @Override
    public SemanticType visitAsyncBlockExpression(AsyncBlockExpression expr, AnalysisContext context) {
        SemanticType expectedLogicalRet = null;
        if (context.expectedType() != null && !context.expectedType().isError()) {
            Optional<SemanticType> promElem = BuiltinTypes.extractPromiseElementType(context.expectedType());
            if (promElem.isPresent()) {
                SemanticType el = promElem.get();
                expectedLogicalRet = el.equals(BuiltinTypes.UNIT) ? PrimitiveType.VOID : el;
            }
        }

        Scope blockScope = new Scope(ScopeKind.FUNCTION, context.scope());
        AnalysisContext.LambdaFrame frame = new AnalysisContext.LambdaFrame(blockScope, context.asyncBlockFrame(), expectedLogicalRet);
        AnalysisContext asyncCtx = context.enterAsyncBlock(blockScope, frame);

        for (Statement s : expr.body().statements()) {
            visitStatement(s, asyncCtx);
        }

        SemanticType finalLogicalRet;
        if (expectedLogicalRet != null) {
            if (!expectedLogicalRet.isVoid() && !expectedLogicalRet.isError()
                    && !FlowValidator.definitelyReturns(model, expr.body().statements())) {
                model.diagnostics().error(
                        "E4001",
                        expr.pos(),
                        "'async' block may exit without returning a value of type '" + expectedLogicalRet.displayName() + "'."
                );
            }
            finalLogicalRet = expectedLogicalRet;
        } else {
            List<AnalysisContext.LambdaFrame.ReturnEntry> rets = frame.returnEntries();
            if (rets.isEmpty()) {
                finalLogicalRet = PrimitiveType.VOID;
            } else {
                boolean allVoid = rets.stream().allMatch(r -> r.type().isVoid());
                boolean anyVoid = rets.stream().anyMatch(r -> r.type().isVoid());
                if (allVoid) {
                    finalLogicalRet = PrimitiveType.VOID;
                } else if (anyVoid) {
                    model.diagnostics().error("E3094", expr.pos(), "Inconsistent return statements in 'async' block: mixing 'void' and value returns.");
                    finalLogicalRet = ErrorType.INSTANCE;
                } else {
                    SemanticType cur = rets.getFirst().type();
                    IntLiteralRange curLit = rets.getFirst().intLiteralRange();
                    for (int i = 1; i < rets.size(); i++) {
                        var nxt = rets.get(i);
                        cur = unifyBranchTypes(nxt.pos(), cur, curLit, nxt.type(), nxt.intLiteralRange());
                        curLit = (curLit != null && nxt.intLiteralRange() != null)
                                ? IntLiteralRange.union(curLit, nxt.intLiteralRange()) : null;
                    }
                    if (!cur.isError() && !FlowValidator.definitelyReturns(model, expr.body().statements())) {
                        model.diagnostics().error(
                                "E4001",
                                expr.pos(),
                                "'async' block may exit without returning a value of type '" + cur.displayName() + "'."
                        );
                    }
                    finalLogicalRet = cur;
                }
            }
        }

        if (finalLogicalRet.isError()) {
            return ErrorType.INSTANCE;
        }

        List<VariableSymbol> captured = frame.capturedVariables();
        for (VariableSymbol cap : captured) {
            model.markVariableCaptured(cap);
        }
        boolean capturesThis = frame.capturesThis();
        CompositeSemanticType thisOwner = capturesThis ? context.currentType() : null;
        boolean thisIsEnumStorage = capturesThis && thisOwner != null && thisOwner.isEnum();

        SemanticType elemType = finalLogicalRet.isVoid() ? BuiltinTypes.UNIT : finalLogicalRet;
        SemanticType prom = model.genericInstantiator().instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), expr.pos());
        SemanticType poll = model.genericInstantiator().instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), expr.pos());
        if (!(prom instanceof CompositeSemanticType promComp) || !(poll instanceof CompositeSemanticType pollComp)) {
            return ErrorType.INSTANCE;
        }

        SemanticModel.AsyncBlockPlan plan = new SemanticModel.AsyncBlockPlan(
                expr, finalLogicalRet, elemType, promComp, pollComp,
                captured, capturesThis, thisOwner, thisIsEnumStorage, model.allocateAsyncId()
        );
        model.recordAsyncBlockPlan(expr, plan);
        return promComp;
    }

    @Override
    public SemanticType visitSwapExpression(SwapExpression expr, AnalysisContext context) {
        SemanticType execType = visitExpression(
                expr.executor(),
                context.withoutCalleeAndExpectedType().withExpectedType(BuiltinTypes.EXECUTOR)
        );
        if (!execType.isError()
                && !TypeCompatibility.isAssignable(BuiltinTypes.EXECUTOR, execType, null, null, false)) {
            model.diagnostics().error(
                    "E3100",
                    expr.executor().pos(),
                    "'swap' target expression must implement 'Executor' (got '" + execType.displayName() + "')."
            );
        }

        Scope swapScope = new Scope(ScopeKind.BLOCK_EXPRESSION, context.scope());
        AnalysisContext.YieldCollector collector = new AnalysisContext.YieldCollector();
        AnalysisContext.SwapFrame frame = new AnalysisContext.SwapFrame(swapScope, context.swapFrame());
        AnalysisContext swapCtx = context.enterSwap(swapScope, collector, frame);

        SemanticType resultType;
        if (expr.isArrowExpression()) {
            Expression arrowExpr = expr.arrowExpression();
            AnalysisContext arrowCtx = context.expectedType() != null
                    ? swapCtx.withExpectedType(context.expectedType())
                    : swapCtx.withoutCalleeAndExpectedType();
            resultType = visitExpression(arrowExpr, arrowCtx);
            if (context.expectedType() != null && !resultType.isError() && !context.expectedType().isError()) {
                IntLiteralRange lit = extractIntLiteralRange(arrowExpr);
                FloatLiteralGroup flit = extractFloatLiteral(arrowExpr);
                if (TypeCompatibility.isAssignable(context.expectedType(), resultType, lit, flit, false)) {
                    adaptFloatLiteralIfUntyped(arrowExpr, context.expectedType());
                }
            }
        } else {
            Statement body = expr.body();
            if (body instanceof BlockStatement bs) {
                for (Statement s : bs.statements()) {
                    visitStatement(s, swapCtx);
                }
            } else {
                visitStatement(body, swapCtx);
            }

            if (collector.isEmpty()) {
                resultType = PrimitiveType.VOID;
            } else {
                List<Statement> flowStmts = (body instanceof BlockStatement bs) ? bs.statements() : List.of(body);
                if (!FlowValidator.definitelyYields(model, flowStmts)) {
                    model.diagnostics().error(
                            "E3087",
                            expr.pos(),
                            "'swap' expression with 'yield' must yield a value on all control-flow paths."
                    );
                }
                List<AnalysisContext.YieldEntry> entries = collector.entries();
                SemanticType cur = entries.getFirst().type();
                IntLiteralRange curLit = entries.getFirst().intLiteralRange();
                FloatLiteralGroup curFloat = entries.getFirst().floatLiteralGroup();
                List<Expression> yieldedExprs = new ArrayList<>(entries.size());
                if (entries.getFirst().sourceExpr() != null) {
                    yieldedExprs.add(entries.getFirst().sourceExpr());
                }
                for (int i = 1; i < entries.size(); i++) {
                    AnalysisContext.YieldEntry next = entries.get(i);
                    cur = unifyBranchTypes(expr.pos(), cur, curLit, next.type(), next.intLiteralRange());
                    curLit = (curLit != null && next.intLiteralRange() != null)
                            ? IntLiteralRange.union(curLit, next.intLiteralRange()) : null;
                    curFloat = (curFloat != null && next.floatLiteralGroup() != null)
                            ? FloatLiteralGroup.union(curFloat, next.floatLiteralGroup()) : null;
                    if (next.sourceExpr() != null) {
                        yieldedExprs.add(next.sourceExpr());
                    }
                }
                if (curLit != null && !cur.isError() && !cur.isVoid()) {
                    model.recordLiteralRange(expr, curLit);
                }
                if (curFloat != null && !cur.isError() && !cur.isVoid()) {
                    model.recordFloatLiteralGroup(expr, curFloat, yieldedExprs);
                }
                resultType = cur;
            }
        }

        if (resultType.isError()) {
            return ErrorType.INSTANCE;
        }

        boolean capturesThis = frame.capturesThis();
        CompositeSemanticType thisOwner = capturesThis ? context.currentType() : null;
        boolean thisIsEnumStorage = capturesThis && thisOwner != null && thisOwner.isEnum();
        model.recordSwapPlan(expr, new SemanticModel.SwapPlan(
                expr,
                resultType,
                frame.capturedVariables(),
                capturesThis,
                thisOwner,
                thisIsEnumStorage,
                model.allocateSwapId()
        ));
        return resultType;
    }

    @Override
    public SemanticType visitInitializerExpression(InitializerExpression expr, AnalysisContext context) {
        return dummyPass.analyzeInitializer(expr, context);
    }

    @Override
    public SemanticType visitDummyLiteralExpression(DummyLiteralExpression expr, AnalysisContext context) {
        return dummyPass.analyzeDummyLiteral(expr, context);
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

    boolean isMemberAccessible(
            Set<TokenType> memberModifiers,
            CompositeSemanticType declaringOwner,
            CompositeSemanticType receiverType,
            boolean isInstanceMember,
            AnalysisContext context
    ) {
        CompositeSemanticType callerType = context.currentType();
        if (callerType == declaringOwner || model.areNestmates(callerType, declaringOwner)) {
            return true;
        }
        if (memberModifiers.contains(TokenType.KW_PRIVATE)) {
            return false;
        }
        var activeTpl = model.activeTemplateContext();
        var callerModule = activeTpl != null ? activeTpl.moduleId() : model.moduleId();
        boolean sameOrChildDir = declaringOwner.ownerModule().isInternalVisibleTo(callerModule);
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

    List<FunctionSymbol> filterAccessibleMethods(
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

    boolean validatePropertyAccess(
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

    void reportInaccessibleMember(Position pos, String kindLabel, String name, CompositeSemanticType owner) {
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
                || type instanceof DummySemanticType
                || (type instanceof CompositeSemanticType comp && comp.isReferenceType());
    }

    FlowBindings flowOf(Expression expr) {
        return expressionFlows.getOrDefault(expr, FlowBindings.EMPTY);
    }

    void recordFlow(Expression expr, FlowBindings flow) {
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

    private boolean canStatementCompleteNormally(Statement stmt) {
        return switch (stmt) {
            case ReturnStatement _, ThrowStatement _, BreakStatement _, ContinueStatement _, YieldStatement _ -> false;
            case TryStatement tryStmt -> {
                if (tryStmt.finallyBlock() != null && !canStatementCompleteNormally(tryStmt.finallyBlock())) {
                    yield false;
                }
                if (canStatementCompleteNormally(tryStmt.tryBlock())) {
                    yield true;
                }
                for (TryStatement.CatchClause c : tryStmt.catchClauses()) {
                    if (canStatementCompleteNormally(c.body())) {
                        yield true;
                    }
                }
                yield false;
            }
            case BlockStatement block -> {
                for (Statement s : block.statements()) {
                    if (!canStatementCompleteNormally(s)) {
                        yield false;
                    }
                }
                yield true;
            }
            case IfStatement ifStmt -> {
                if (ifStmt.isConst()) {
                    Optional<Boolean> dec = model.getConstIfDecision(ifStmt);
                    if (dec.isPresent()) {
                        if (dec.get()) {
                            yield canStatementCompleteNormally(ifStmt.thenBranch());
                        }
                        yield ifStmt.elseBranch() == null || canStatementCompleteNormally(ifStmt.elseBranch());
                    }
                }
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
            case IfStatement ifStmt -> {
                if (ifStmt.isConst()) {
                    Optional<Boolean> dec = model.getConstIfDecision(ifStmt);
                    if (dec.isPresent()) {
                        yield dec.get()
                                ? containsDirectBreak(ifStmt.thenBranch())
                                : (ifStmt.elseBranch() != null && containsDirectBreak(ifStmt.elseBranch()));
                    }
                }
                yield containsDirectBreak(ifStmt.thenBranch())
                        || (ifStmt.elseBranch() != null && containsDirectBreak(ifStmt.elseBranch()));
            }
            case LabeledStatement labeled -> containsDirectBreak(labeled.statement());
            case TryStatement tryStmt -> containsDirectBreak(tryStmt.tryBlock())
                    || tryStmt.catchClauses().stream().anyMatch(c -> containsDirectBreak(c.body()))
                    || (tryStmt.finallyBlock() != null && containsDirectBreak(tryStmt.finallyBlock()));
            default -> false;
        };
    }

    Optional<VariableSymbol> resolveNonModuleVariable(Scope scope, String name) {
        for (Scope current = scope; current != null && current.kind() != ScopeKind.MODULE; current = current.parent()) {
            Optional<VariableSymbol> found = current.resolveLocalVariable(name);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    boolean isValueIdentifierInScope(String name, AnalysisContext context) {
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

    CompositeSemanticType extractCompositeOwner(SemanticType rawType) {
        SemanticType u = QualifiedSemanticType.unwrap(rawType);
        if (u instanceof OptionalSemanticType(SemanticType inner)) {
            u = QualifiedSemanticType.unwrap(inner);
        }
        if (u instanceof CompositeSemanticType comp) {
            return comp;
        }
        if (u instanceof PointerSemanticType(SemanticType pointee)) {
            SemanticType up = QualifiedSemanticType.unwrap(pointee);
            if (up instanceof CompositeSemanticType comp) return comp;
        }
        if (u instanceof ManagedRefSemanticType(SemanticType target)) {
            SemanticType ut = QualifiedSemanticType.unwrap(target);
            if (ut instanceof CompositeSemanticType comp) return comp;
        }
        return null;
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

    private SemanticType checkAdd(BinaryExpression expr, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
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

    private SemanticType checkAddTypes(Position opPos, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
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

    private SemanticType checkSub(BinaryExpression expr, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        SemanticType result = checkSubTypes(expr.operator().pos(), left, leftLit, right, rightLit);
        adaptBinaryFloatLiterals(expr, result);
        return result;
    }

    private SemanticType checkSubTypes(Position opPos, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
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
        if (left.isChar() && right.isChar()) {
            return PrimitiveType.INT;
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

    private SemanticType checkNumericBinary(BinaryExpression expr, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        SemanticType result = checkNumericTypes(expr.operator(), left, leftLit, right, rightLit);
        adaptBinaryFloatLiterals(expr, result);
        return result;
    }

    private SemanticType checkNumericTypes(Token op, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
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

    private SemanticType checkBitwiseBinary(BinaryExpression expr, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        return checkBitwiseTypes(expr.operator(), left, leftLit, right, rightLit);
    }

    private SemanticType checkBitwiseTypes(Token op, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        boolean leftIntOrCharLit = left.isInteger() || (left.isChar() && leftLit != null);
        boolean rightIntOrCharLit = right.isInteger() || (right.isChar() && rightLit != null);
        if (leftIntOrCharLit && rightIntOrCharLit && (left.isInteger() || right.isInteger())) {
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

    private SemanticType checkShiftBinary(BinaryExpression expr, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        return checkShiftTypes(expr.operator(), left, leftLit, right, rightLit);
    }

    private SemanticType checkShiftTypes(Token op, SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        boolean leftIntOrCharLit = left.isInteger() || (left.isChar() && leftLit != null);
        boolean rightIntOrCharLit = right.isInteger() || (right.isChar() && rightLit != null);
        if (leftIntOrCharLit && rightIntOrCharLit && (left.isInteger() || right.isInteger())) {
            return left.isChar() ? PrimitiveType.INT : left;
        }
        model.diagnostics().error(
                "E3028",
                op.pos(),
                "Shift operator '" + op.lexeme() + "' requires integer operands (got '"
                        + left.displayName() + "' and '" + right.displayName() + "')."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType checkNullCoalescing(Position pos, SemanticType left, SemanticType right, Expression rightExpr) {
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
        IntLiteralRange rightLit = extractIntLiteralRange(rightExpr);
        FloatLiteralGroup rightFloatLit = extractFloatLiteral(rightExpr);
        if (left instanceof OptionalSemanticType(SemanticType leftInner)) {
            if (right instanceof OptionalSemanticType(SemanticType rightInner) && leftInner.equals(rightInner)) {
                return left;
            }
            if (TypeCompatibility.isAssignable(leftInner, right, rightLit, rightFloatLit, false)) {
                adaptFloatLiteralIfUntyped(rightExpr, leftInner);
                return leftInner;
            }
            if (TypeCompatibility.isAssignable(right, leftInner, null, null, false)) {
                return right;
            }
        }
        if (TypeCompatibility.isAssignable(left, right, rightLit, rightFloatLit, false)) {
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
            IntLiteralRange leftLit,
            SemanticType right,
            IntLiteralRange rightLit
    ) {
        if (left instanceof PrimitiveType lp && lp.isFloating()
                && right instanceof PrimitiveType rp && rp.isInteger()
                && rightLit != null && rightLit.fitsExactIntegerInFloat(lp)) {
            return Optional.of(lp);
        }
        if (right instanceof PrimitiveType rp && rp.isFloating()
                && left instanceof PrimitiveType lp && lp.isInteger()
                && leftLit != null && leftLit.fitsExactIntegerInFloat(rp)) {
            return Optional.of(rp);
        }
        Optional<PrimitiveType> common = TypeCompatibility.commonNumericType(left, right);
        if (common.isPresent()) {
            return common;
        }
        if (left instanceof PrimitiveType lp && lp.isInteger()
                && right instanceof PrimitiveType rp && rp.isInteger()) {
            if (rightLit != null && rightLit.fitsIn(lp)) {
                return Optional.of(lp);
            }
            if (leftLit != null && leftLit.fitsIn(rp)) {
                return Optional.of(rp);
            }
        }
        if (left instanceof PrimitiveType lp && lp.isChar() && leftLit != null
                && right instanceof PrimitiveType rp && rp.isInteger()) {
            return Optional.of(leftLit.fitsIn(rp) ? rp : PrimitiveType.INT);
        }
        if (right instanceof PrimitiveType rp && rp.isChar() && rightLit != null
                && left instanceof PrimitiveType lp && lp.isInteger()) {
            return Optional.of(rightLit.fitsIn(lp) ? lp : PrimitiveType.INT);
        }
        return Optional.empty();
    }

    private boolean areEqualityCompatible(SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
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
        if ((left.isInteger() && right.isChar() && rightLit != null)
                || (right.isInteger() && left.isChar() && leftLit != null)) {
            return true;
        }
        if (left.isNumeric() && right.isNumeric()) {
            return resolveCommonNumericWithLiterals(left, leftLit, right, rightLit).isPresent();
        }
        if (left.equals(right)) {
            return true;
        }
        if (left instanceof OptionalSemanticType(SemanticType li) && areEqualityCompatible(li, leftLit, right, rightLit)) {
            return true;
        }
        if (right instanceof OptionalSemanticType(SemanticType ri) && areEqualityCompatible(left, leftLit, ri, rightLit)) {
            return true;
        }
        if (left instanceof DummySemanticType && right instanceof DummySemanticType) {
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

    private boolean areRelationalCompatible(SemanticType left, IntLiteralRange leftLit, SemanticType right, IntLiteralRange rightLit) {
        if (left.isInteger() && right.isInteger()) {
            return true;
        }
        if ((left.isInteger() && right.isChar() && rightLit != null)
                || (right.isInteger() && left.isChar() && leftLit != null)) {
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
            IntLiteralRange leftLit,
            SemanticType right,
            IntLiteralRange rightLit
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
                || left instanceof DummySemanticType
                || (left instanceof CompositeSemanticType lc && lc.isReferenceType());
        boolean rightRef = right == ObjectSemanticType.INSTANCE
                || right instanceof DummySemanticType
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
        if (left instanceof CompositeSemanticType lc && lc.isDummy()
                && right instanceof CompositeSemanticType rc && rc.isDummy()) {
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
            return Optional.of(DummySemanticType.INSTANCE);
        }
        boolean leftDummy = left instanceof DummySemanticType || (left instanceof CompositeSemanticType lc && lc.isDummy());
        boolean rightDummy = right instanceof DummySemanticType || (right instanceof CompositeSemanticType rc && rc.isDummy());
        if (leftDummy && rightDummy) {
            return Optional.of(DummySemanticType.INSTANCE);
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

    private boolean isWritableOwnConstFieldInConstructor(FieldSymbol field, AnalysisContext context) {
        return !field.isStatic()
                && context.currentFunction() != null
                && model.isConstructor(context.currentFunction())
                && context.currentType() == field.owner()
                && (!model.hasFieldDefault(field) || field.owner().isEnum() || field.owner().isRecord());
    }

    boolean isModifiableLValue(Expression expr, AnalysisContext context) {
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
                    .map(t -> (t instanceof SliceSemanticType(SemanticType se) && !QualifiedSemanticType.isConst(se))
                            || (t instanceof RectangularArraySemanticType(SemanticType re, int _) && !QualifiedSemanticType.isConst(re))
                            || (t instanceof SliceViewSemanticType(SemanticType ve) && !QualifiedSemanticType.isConst(ve))
                            || (t instanceof FixedArraySemanticType(SemanticType fe, long _) && !QualifiedSemanticType.isConst(fe) && isModifiableLValue(idx.target(), context))
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid() && !QualifiedSemanticType.isConst(pointee))
                            || QualifiedSemanticType.unwrap(t) == DynamicValueType.INSTANCE)
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> (t instanceof ManagedRefSemanticType(SemanticType rt) && !QualifiedSemanticType.isConst(rt))
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid() && !QualifiedSemanticType.isConst(pointee)))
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

    boolean isAddressableLValue(Expression expr, AnalysisContext context, boolean forbidConst) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> !forbidConst || !v.isConst();
                        case FieldSymbol f -> !forbidConst || !f.isConst();
                        default -> false;
                    })
                    .orElse(false);
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty()
                    && model.getIndexProtocolPlan(idx).isEmpty()
                    && model.getExpressionType(idx.target())
                    .map(t -> (t instanceof SliceSemanticType(SemanticType se) && (!forbidConst || !QualifiedSemanticType.isConst(se)))
                            || (t instanceof RectangularArraySemanticType(SemanticType re, int _) && (!forbidConst || !QualifiedSemanticType.isConst(re)))
                            || (t instanceof SliceViewSemanticType(SemanticType ve) && (!forbidConst || !QualifiedSemanticType.isConst(ve)))
                            || (t instanceof FixedArraySemanticType(SemanticType fe, long _) && (!forbidConst || !QualifiedSemanticType.isConst(fe)) && isAddressableLValue(idx.target(), context, forbidConst))
                            || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid() && (!forbidConst || !QualifiedSemanticType.isConst(pointee))))
                    .orElse(false);
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    model.getExpressionType(unary.operand())
                            .map(t -> (t instanceof ManagedRefSemanticType(SemanticType rt) && (!forbidConst || !QualifiedSemanticType.isConst(rt)))
                                    || (t instanceof PointerSemanticType(SemanticType pointee) && !pointee.isVoid() && (!forbidConst || !QualifiedSemanticType.isConst(pointee))))
                            .orElse(false);
            case MemberAccessExpression mem -> !mem.safe() && model.getResolvedMember(mem)
                    .map(m -> {
                        boolean isAddressableKind = switch (m.kind()) {
                            case MODULE_VARIABLE, STATIC_FIELD, CLASS_FIELD, STRUCT_FIELD, UNION_FIELD -> true;
                            case ENUM_FIELD -> mem.object() instanceof ThisExpression;
                            default -> false;
                        };
                        if (!isAddressableKind) {
                            return false;
                        }
                        if (forbidConst && m.readOnly()) {
                            return false;
                        }
                        if (m.kind() == MemberKind.STATIC_FIELD
                                || m.kind() == MemberKind.MODULE_VARIABLE
                                || m.kind() == MemberKind.CLASS_FIELD
                                || m.kind() == MemberKind.ENUM_FIELD) {
                            return true;
                        }
                        return m.autoDereferenced() || isAddressableLValue(mem.object(), context, forbidConst);
                    })
                    .orElse(false);
            default -> false;
        };
    }

    BigInteger extractIntLiteralValue(Expression expr) {
        if (expr instanceof LiteralExpression lit) {
            DecodedLiteral dec = model.getDecodedLiteral(lit).orElse(null);
            if (dec instanceof DecodedLiteral.IntLiteral(BigInteger value1)
                    && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())) {
                return value1;
            }
            if (dec instanceof DecodedLiteral.CharLiteral(int codePoint)) {
                return BigInteger.valueOf(codePoint);
            }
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

    IntLiteralRange extractIntLiteralRange(Expression expr) {
        BigInteger single = extractIntLiteralValue(expr);
        if (single != null) {
            return IntLiteralRange.single(single);
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand)
                && (operator.type() == TokenType.DASH || operator.type() == TokenType.PLUS)) {
            SemanticType opType = model.getExpressionType(operand).map(QualifiedSemanticType::unwrap).orElse(ErrorType.INSTANCE);
            if (opType.isInteger()) {
                IntLiteralRange inner = extractIntLiteralRange(operand);
                if (inner != null) {
                    return operator.type() == TokenType.DASH ? inner.negate() : inner;
                }
            }
        }
        if (expr instanceof TernaryExpression tern) {
            IntLiteralRange thenRange = extractIntLiteralRange(tern.thenBranch());
            IntLiteralRange elseRange = extractIntLiteralRange(tern.elseBranch());
            if (thenRange != null && elseRange != null) {
                return IntLiteralRange.union(thenRange, elseRange);
            }
        }
        if (expr instanceof BlockExpression || expr instanceof SafetyBlockExpression || expr instanceof SwapExpression) {
            return model.getLiteralRange(expr).orElse(null);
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

    FloatLiteralGroup extractFloatLiteral(Expression expr) {
        LiteralExpression lit = unwrapUntypedFloatLiteralNode(expr);
        if (lit != null) {
            return model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral fl
                    ? FloatLiteralGroup.single(fl) : null;
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand)
                && (operator.type() == TokenType.DASH || operator.type() == TokenType.PLUS)) {
            return extractFloatLiteral(operand);
        }
        if (expr instanceof TernaryExpression tern) {
            FloatLiteralGroup thenF = extractFloatLiteral(tern.thenBranch());
            FloatLiteralGroup elseF = extractFloatLiteral(tern.elseBranch());
            if (thenF != null && elseF != null) {
                return FloatLiteralGroup.union(thenF, elseF);
            }
        }
        if (expr instanceof BlockExpression || expr instanceof SafetyBlockExpression || expr instanceof SwapExpression) {
            return model.getFloatLiteralGroup(expr).orElse(null);
        }
        return null;
    }

    void adaptFloatLiteralIfUntyped(Expression expr, SemanticType targetType) {
        if (!(targetType instanceof PrimitiveType tp) || !tp.isFloating()) {
            return;
        }
        FloatLiteralGroup group = extractFloatLiteral(expr);
        if (group == null || !group.fitsFloat(tp)) {
            return;
        }
        adaptFloatLiteralNodeRecursive(expr, tp);
    }

    private void adaptFloatLiteralNodeRecursive(Expression expr, PrimitiveType tp) {
        if (expr instanceof LiteralExpression lit
                && !LiteralDecoder.hasExplicitNumericSuffix(lit.token())
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.FloatLiteral fl
                && tp.fitsFloat(fl)) {
            model.recordAdaptedFloatLiteral(lit, tp);
            return;
        }
        if (expr instanceof UnaryExpression(Token operator, Expression operand)
                && (operator.type() == TokenType.DASH || operator.type() == TokenType.PLUS)) {
            adaptFloatLiteralNodeRecursive(operand, tp);
            model.recordExpressionType(expr, tp);
            return;
        }
        if (expr instanceof TernaryExpression tern) {
            adaptFloatLiteralNodeRecursive(tern.thenBranch(), tp);
            adaptFloatLiteralNodeRecursive(tern.elseBranch(), tp);
            model.recordExpressionType(tern, tp);
            return;
        }
        if (expr instanceof BlockExpression || expr instanceof SafetyBlockExpression || expr instanceof SwapExpression) {
            for (Expression yielded : model.getBlockYieldExpressions(expr)) {
                adaptFloatLiteralNodeRecursive(yielded, tp);
            }
            model.recordExpressionType(expr, tp);
        }
    }

    void adaptCallFloatArguments(List<Expression> argExprs, FunctionSemanticType sig) {
        List<SemanticType> params = sig.parameterTypes();
        int fixedCount = sig.variadic() ? params.size() - 1 : params.size();
        for (int i = 0; i < Math.min(argExprs.size(), fixedCount); i++) {
            Expression arg = argExprs.get(i);
            SemanticType pType = params.get(i);
            adaptFloatLiteralIfUntyped(arg, pType);
            dummyPass.checkDynamicUnboxing(pType, arg, false, arg.pos());
            if (pType instanceof StructuralDummyType sd) {
                dummyPass.checkStructuralArgument(sd, arg, arg.pos());
            }
            dummyPass.invalidateSchemaOnCallArg(arg, pType);
        }
        if (sig.variadic() && !params.isEmpty()) {
            SemanticType elemType = sig.variadicElementType();
            for (int i = fixedCount; i < argExprs.size(); i++) {
                Expression arg = argExprs.get(i);
                adaptFloatLiteralIfUntyped(arg, elemType);
                dummyPass.checkDynamicUnboxing(elemType, arg, false, arg.pos());
                if (elemType instanceof StructuralDummyType sd) {
                    dummyPass.checkStructuralArgument(sd, arg, arg.pos());
                }
                dummyPass.invalidateSchemaOnCallArg(arg, elemType);
            }
        }
    }

    private void adaptBinaryFloatLiterals(BinaryExpression expr, SemanticType resultType) {
        if (resultType instanceof PrimitiveType tp && tp.isFloating()) {
            adaptFloatLiteralIfUntyped(expr.left(), tp);
            adaptFloatLiteralIfUntyped(expr.right(), tp);
        }
    }

    Optional<String> getConstantString(Expression expr) {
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
            case WhileStatement _, DoWhileStatement _, ForStatement _, ForEachStatement _ -> true;
            case LabeledStatement labeled -> isLoopStatement(labeled.statement());
            default -> false;
        };
    }

    String formatSignatures(List<FunctionSymbol> candidates) {
        return String.join(", ", candidates.stream().map(c -> c.signature().displayName()).toList());
    }

    String formatArgumentTypes(List<OverloadResolver.CallArgument> args) {
        return String.join(", ", args.stream().map(a -> a.type().displayName()).toList());
    }
}
