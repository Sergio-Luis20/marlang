package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;

public final class DeclarationCollector {

    private static final Set<TokenType> ACCESS_MODIFIERS = EnumSet.of(
            TokenType.KW_PUBLIC,
            TokenType.KW_PRIVATE,
            TokenType.KW_PROTECTED,
            TokenType.KW_INTERNAL,
            TokenType.KW_FAMILY
    );

    private static final Set<TokenType> TOP_LEVEL_DISALLOWED_ACCESS = EnumSet.of(
            TokenType.KW_PROTECTED,
            TokenType.KW_FAMILY
    );

    private static final Set<TokenType> OO_TYPE_MODIFIERS = EnumSet.of(
            TokenType.KW_ABSTRACT,
            TokenType.KW_SEALED,
            TokenType.KW_NONSEALED
    );

    static final Set<String> DUMMY_BUILTIN_PROPERTIES = Set.of("fieldCount", "fields");

    static final Set<String> DUMMY_BUILTIN_METHODS = Set.of(
            "hasField", "get", "typeOf", "isDynamic", "toDynamic", "dynamicCopy",
            "set", "forceSet", "setIfAbsent", "remove", "clear", "clone",
            "addAll", "addAllIfAbsent", "matchesSchema", "sameSchema",
            "toString", "hashCode", "equals"
    );

    private final SemanticModel model;
    private TypeResolver typeResolver;
    private final Map<FunctionSymbol, Position> overrideMarkedMethods = new IdentityHashMap<>();
    private List<Statement> phasedTopLevel = List.of();
    private List<Statement> phasedTypeDecls = List.of();

    public DeclarationCollector(SemanticModel model) {
        this(model, new TypeResolver(model));
    }

    public DeclarationCollector(SemanticModel model, TypeResolver typeResolver) {
        this.model = model;
        this.typeResolver = typeResolver;
    }

    /**
     * Populates hierarchy, members, and contracts for a freshly monomorphized composite type.
     * Layout computation is coordinated by {@link GenericInstantiator} once the full specialization wave settles.
     */
    void populateSpecializedTypeMembers(CompositeSemanticType concrete, Statement clonedAst) {
        List<Statement> nestedTypeDecls = new ArrayList<>();
        List<Statement> members = extractTypeMembers(clonedAst);
        for (Statement m : members) {
            if (isTypeDeclarationStatement(m)) {
                collectTypeHeader(m, concrete, nestedTypeDecls);
            }
        }
        TypeResolver prevResolver = this.typeResolver;
        this.typeResolver = prevResolver.withEnclosingType(concrete);
        try {
            resolveTypeHierarchy(clonedAst);
            for (Statement nt : nestedTypeDecls) {
                CompositeSemanticType ntOwner = getRegisteredComposite(nt).orElse(concrete);
                this.typeResolver = prevResolver.withEnclosingType(ntOwner);
                resolveTypeHierarchy(nt);
            }
            this.typeResolver = prevResolver.withEnclosingType(concrete);
            collectCompositeMembers(clonedAst, members);
            for (Statement nt : nestedTypeDecls) {
                CompositeSemanticType ntOwner = getRegisteredComposite(nt).orElse(concrete);
                this.typeResolver = prevResolver.withEnclosingType(ntOwner);
                collectTypeBodyFor(nt);
            }
            this.typeResolver = prevResolver.withEnclosingType(concrete);
            validateTypeContracts(clonedAst);
            for (Statement nt : nestedTypeDecls) {
                CompositeSemanticType ntOwner = getRegisteredComposite(nt).orElse(concrete);
                this.typeResolver = prevResolver.withEnclosingType(ntOwner);
                validateTypeContracts(nt);
            }
        } finally {
            this.typeResolver = prevResolver;
        }
    }

    void computeLayoutsFor(Collection<CompositeSemanticType> composites) {
        Map<CompositeSemanticType, Integer> state = new IdentityHashMap<>();
        for (CompositeSemanticType composite : composites) {
            computeLayoutDfs(composite, state);
        }
    }

    public void collect(List<Statement> topLevelDeclarations) {
        collectPhase1TypeHeaders(topLevelDeclarations);
        try {
            collectPhase2Hierarchies();
            collectPhase3TypeBodies();
            collectPhase4Contracts();
            computeAllCompositeLayouts();
        } finally {
            finishTypeCollectionPhase();
        }
        collectPhase5FunctionsAndGlobals();
    }

    /** Phase 1 (multi-module safe): filters @Platform declarations and registers all type headers & generic type templates. */
    public void collectPhase1TypeHeaders(List<Statement> topLevelDeclarations) {
        List<Statement> activeTopLevel = new ArrayList<>(topLevelDeclarations.size());
        for (Statement stmt : topLevelDeclarations) {
            if (PlatformFilter.isActive(stmt, model.layout().platform(), model.diagnostics())) {
                activeTopLevel.add(stmt);
            }
        }
        this.phasedTopLevel = activeTopLevel;
        List<Statement> typeDecls = new ArrayList<>();
        this.phasedTypeDecls = typeDecls;
        model.genericInstantiator().setDeferLayoutToCollectionPass(true);
        for (Statement stmt : activeTopLevel) {
            if (isTypeDeclarationStatement(stmt)) {
                collectTypeHeader(stmt, null, typeDecls);
            }
        }
    }

    /** Phase 2 (multi-module safe): resolves extends/implements/permits hierarchies, detects cycles, validates sealed. */
    public void collectPhase2Hierarchies() {
        TypeResolver baseResolver = this.typeResolver;
        try {
            for (Statement stmt : phasedTypeDecls) {
                this.typeResolver = baseResolver.withEnclosingType(getRegisteredComposite(stmt).orElse(null));
                resolveTypeHierarchy(stmt);
            }
            this.typeResolver = baseResolver;
            validateSealedHierarchies(phasedTypeDecls);
            markGenericTemplateSuperclasses();
        } finally {
            this.typeResolver = baseResolver;
        }
    }

    /** Phase 3 (multi-module safe): collects fields, properties, constructors, and methods of each composite type. */
    public void collectPhase3TypeBodies() {
        TypeResolver baseResolver = this.typeResolver;
        try {
            for (Statement stmt : phasedTypeDecls) {
                this.typeResolver = baseResolver.withEnclosingType(getRegisteredComposite(stmt).orElse(null));
                collectTypeBodyFor(stmt);
            }
        } finally {
            this.typeResolver = baseResolver;
        }
    }

    /** Phase 4 (multi-module safe): validates overrides, @Override annotations, and abstract method implementations. */
    public void collectPhase4Contracts() {
        TypeResolver baseResolver = this.typeResolver;
        try {
            for (Statement stmt : phasedTypeDecls) {
                this.typeResolver = baseResolver.withEnclosingType(getRegisteredComposite(stmt).orElse(null));
                validateTypeContracts(stmt);
            }
        } finally {
            this.typeResolver = baseResolver;
        }
    }

    /** Computes layouts for all declared composites in this module, following cross-module edges cleanly for cyclic imports. */
    public void computeLayoutsCrossModule(
            Map<CompositeSemanticType, Integer> sharedState,
            Map<ModuleId, DeclarationCollector> collectorsByModule
    ) {
        for (CompositeSemanticType composite : model.declaredTypes()) {
            computeLayoutDfs(composite, sharedState, collectorsByModule);
        }
    }

    /** Finalizes the deferred-layout collection window for generic instantiations. */
    public void finishTypeCollectionPhase() {
        model.genericInstantiator().setDeferLayoutToCollectionPass(false);
    }

    /** Phase 5 (multi-module safe): collects top-level functions and global variables (@Expect before @Actual). */
    public void collectPhase5FunctionsAndGlobals() {
        List<Statement> deferredActuals = new ArrayList<>();
        for (Statement stmt : phasedTopLevel) {
            switch (stmt) {
                case ImportDeclarationStatement _,
                     StructDeclarationStatement _,
                     UnionDeclarationStatement _,
                     ClassDeclarationStatement _,
                     InterfaceDeclarationStatement _,
                     AnnotationDeclarationStatement _,
                     EnumDeclarationStatement _,
                     DummyDeclarationStatement _ -> {
                }
                case FunctionDeclarationStatement fn -> {
                    if (PlatformFilter.hasActual(fn.annotations())) {
                        deferredActuals.add(fn);
                    } else {
                        collectFunction(fn);
                    }
                }
                case VariableDeclarationStatement varDecl -> {
                    if (PlatformFilter.hasActual(varDecl.annotations())) {
                        deferredActuals.add(varDecl);
                    } else {
                        collectGlobalVariable(varDecl);
                    }
                }
                default -> model.diagnostics().error(
                        "E2020",
                        stmt.pos(),
                        "Only type, function, and variable declarations are allowed at module level."
                );
            }
        }
        for (Statement stmt : deferredActuals) {
            if (stmt instanceof FunctionDeclarationStatement fn) {
                collectFunction(fn);
            } else if (stmt instanceof VariableDeclarationStatement varDecl) {
                collectGlobalVariable(varDecl);
            }
        }
        validateExpectFulfillment();
        validateTopLevelUnsafeCallSiblings();
    }

    // ==================== Passo 1: Headers ====================

    private static boolean isTypeDeclarationStatement(Statement stmt) {
        return stmt instanceof StructDeclarationStatement
                || stmt instanceof UnionDeclarationStatement
                || stmt instanceof ClassDeclarationStatement
                || stmt instanceof InterfaceDeclarationStatement
                || stmt instanceof AnnotationDeclarationStatement
                || stmt instanceof EnumDeclarationStatement
                || stmt instanceof DummyDeclarationStatement;
    }

    private static List<Statement> extractTypeMembers(Statement stmt) {
        return switch (stmt) {
            case StructDeclarationStatement s -> s.members();
            case UnionDeclarationStatement u -> u.members();
            case ClassDeclarationStatement c -> c.members();
            case InterfaceDeclarationStatement i -> i.members();
            case EnumDeclarationStatement e -> e.members();
            default -> List.of();
        };
    }

    private void collectTypeBodyFor(Statement stmt) {
        switch (stmt) {
            case StructDeclarationStatement s -> collectCompositeMembers(s, s.members());
            case UnionDeclarationStatement u -> collectCompositeMembers(u, u.members());
            case ClassDeclarationStatement c -> collectCompositeMembers(c, c.members());
            case InterfaceDeclarationStatement i -> collectCompositeMembers(i, i.members());
            case AnnotationDeclarationStatement a -> collectAnnotationFields(a);
            case EnumDeclarationStatement e -> collectEnumDeclaration(e);
            case DummyDeclarationStatement d -> collectDummyFields(d);
            default -> { }
        }
    }

    private void collectTypeHeader(Statement stmt, CompositeSemanticType enclosingOwner, List<Statement> typeDecls) {
        CompositeSemanticType registered = null;
        switch (stmt) {
            case StructDeclarationStatement s -> {
                if (s.isGeneric()) {
                    registerGenericTypeTemplate(s, s.modifiers(), s.name(), s.typeParameters(), CompositeSemanticType.Kind.STRUCT, enclosingOwner);
                } else {
                    registered = registerCompositeHeader(s, s.annotations(), s.modifiers(), s.name(), CompositeSemanticType.Kind.STRUCT, enclosingOwner);
                    if (registered != null) typeDecls.add(s);
                }
            }
            case UnionDeclarationStatement u -> {
                if (u.isGeneric()) {
                    registerGenericTypeTemplate(u, u.modifiers(), u.name(), u.typeParameters(), CompositeSemanticType.Kind.UNION, enclosingOwner);
                } else {
                    registered = registerCompositeHeader(u, u.annotations(), u.modifiers(), u.name(), CompositeSemanticType.Kind.UNION, enclosingOwner);
                    if (registered != null) typeDecls.add(u);
                }
            }
            case ClassDeclarationStatement c -> {
                if (c.isGeneric()) {
                    registerGenericTypeTemplate(c, c.modifiers(), c.name(), c.typeParameters(), CompositeSemanticType.Kind.CLASS, enclosingOwner);
                } else {
                    registered = registerCompositeHeader(c, c.annotations(), c.modifiers(), c.name(), CompositeSemanticType.Kind.CLASS, enclosingOwner);
                    if (registered != null) typeDecls.add(c);
                }
            }
            case InterfaceDeclarationStatement i -> {
                if (i.isGeneric()) {
                    registerGenericTypeTemplate(i, i.modifiers(), i.name(), i.typeParameters(), CompositeSemanticType.Kind.INTERFACE, enclosingOwner);
                } else {
                    registered = registerCompositeHeader(i, i.annotations(), i.modifiers(), i.name(), CompositeSemanticType.Kind.INTERFACE, enclosingOwner);
                    if (registered != null) typeDecls.add(i);
                }
            }
            case AnnotationDeclarationStatement a -> {
                registered = registerCompositeHeader(a, a.annotations(), a.modifiers(), a.name(), CompositeSemanticType.Kind.ANNOTATION, enclosingOwner);
                if (registered != null) typeDecls.add(a);
            }
            case EnumDeclarationStatement e -> {
                registered = registerCompositeHeader(e, e.annotations(), e.modifiers(), e.name(), CompositeSemanticType.Kind.ENUM, enclosingOwner);
                if (registered != null) typeDecls.add(e);
            }
            case DummyDeclarationStatement d -> {
                registered = registerCompositeHeader(d, d.annotations(), d.modifiers(), d.name(), CompositeSemanticType.Kind.DUMMY, enclosingOwner);
                if (registered != null) typeDecls.add(d);
            }
            default -> { }
        }
        if (registered != null) {
            for (Statement member : extractTypeMembers(stmt)) {
                if (isTypeDeclarationStatement(member)
                        && PlatformFilter.isActive(member, model.layout().platform(), model.diagnostics())) {
                    collectTypeHeader(member, registered, typeDecls);
                }
            }
        }
    }

    private void recordDeprecatedIfPresent(Object targetKey, List<AnnotationUse> annotations) {
        if (targetKey == null || annotations == null || annotations.isEmpty()) {
            return;
        }
        for (AnnotationUse use : annotations) {
            if (use.nameSegments().size() == 1 && "Deprecated".equals(use.simpleName())) {
                String msg = "";
                String since = "";
                for (AnnotationUse.AnnotationArgument arg : use.arguments()) {
                    String val = extractSimpleStringLiteral(arg.value());
                    if (val == null) continue;
                    if (!arg.isNamed() || "message".equals(arg.name().lexeme())) {
                        msg = val;
                    } else if ("since".equals(arg.name().lexeme())) {
                        since = val;
                    }
                }
                model.recordDeprecated(targetKey, msg, since);
                return;
            }
        }
    }

    private static String extractSimpleStringLiteral(Expression expr) {
        if (expr instanceof LiteralExpression lit && lit.token().type() == TokenType.STRING_LIT) {
            DiagnosticBag tmp = new DiagnosticBag();
            LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(lit.token(), tmp);
            if (!tmp.hasErrors() && dec.decoded() instanceof DecodedLiteral.StringLiteral sl) {
                return sl.value();
            }
        }
        return null;
    }

    private void registerGenericTypeTemplate(
            Statement declNode,
            Set<TokenType> modifiers,
            Token nameToken,
            List<TypeParameter> typeParameters,
            CompositeSemanticType.Kind kind,
            CompositeSemanticType enclosingOwner
    ) {
        if (enclosingOwner != null) {
            validateMemberAccessModifiers(modifiers, nameToken.pos());
        } else {
            validateTopLevelModifiers(modifiers, nameToken.pos(), false);
        }
        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_SYNCHRONIZED) || modifiers.contains(TokenType.KW_ASYNC)) {
            model.diagnostics().error("E2030", nameToken.pos(), "Modifier not allowed on type declaration '" + nameToken.lexeme() + "'.");
        }
        if (hasPackAnnotation(declNode)
                && kind != CompositeSemanticType.Kind.STRUCT
                && kind != CompositeSemanticType.Kind.UNION
                && kind != CompositeSemanticType.Kind.CLASS
                && kind != CompositeSemanticType.Kind.DUMMY) {
            model.diagnostics().error(
                    "E2052",
                    nameToken.pos(),
                    "'@Pack' is only allowed on 'struct', 'union', 'class', or 'dummy' declarations."
            );
        }
        boolean allowsOoMods = (kind == CompositeSemanticType.Kind.CLASS || kind == CompositeSemanticType.Kind.INTERFACE);
        if (!allowsOoMods) {
            for (TokenType mod : OO_TYPE_MODIFIERS) {
                if (modifiers.contains(mod)) {
                    model.diagnostics().error(
                            "E2030",
                            nameToken.pos(),
                            "Modifier '" + mod.lexeme + "' is only allowed on 'class' or 'interface' declarations."
                    );
                }
            }
        }
        validateTypeParameterDeclarations(typeParameters, nameToken.lexeme());
        String fullTemplateName = enclosingOwner != null
                ? enclosingOwner.name() + "$" + nameToken.lexeme()
                : nameToken.lexeme();
        SemanticModel tplDeclaringModel = model.activeTemplateContext() != null ? model.activeTemplateContext() : model;
        ModuleId tplOwnerModule = enclosingOwner != null ? enclosingOwner.ownerModule() : model.moduleId();
        GenericTypeTemplate template = new GenericTypeTemplate(
                fullTemplateName, kind, modifiers, nameToken.pos(), typeParameters, declNode, tplOwnerModule, tplDeclaringModel
        );
        model.bindDocFromAst(declNode, template);
        if (enclosingOwner != null) {
            if (!model.declareNestedGenericType(enclosingOwner, nameToken.lexeme(), template)) {
                model.diagnostics().error("E2030", nameToken.pos(), "Nested type '" + nameToken.lexeme() + "' is already declared in '" + enclosingOwner.name() + "'.");
            }
            return;
        }
        if (model.moduleScope().resolveLocalType(nameToken.lexeme()).isPresent()
                || model.resolveLocalGenericType(nameToken.lexeme()).isPresent()) {
            model.diagnostics().error("E2030", nameToken.pos(), "Type '" + nameToken.lexeme() + "' is already declared.");
            return;
        }
        model.declareGenericType(template);
    }

    private void validateTypeParameterDeclarations(List<TypeParameter> typeParameters, String ownerName) {
        Set<String> seen = new HashSet<>();
        for (TypeParameter tp : typeParameters) {
            if (!seen.add(tp.name().lexeme())) {
                model.diagnostics().error(
                        "E1017",
                        tp.pos(),
                        "Duplicate type parameter '" + tp.name().lexeme() + "' in '" + ownerName + "'."
                );
            }
            if (tp.hasHasConstraints()) {
                Set<String> seenHasNames = new HashSet<>();
                for (TypeParameter.HasConstraint hc : tp.hasConstraints()) {
                    if (hc.hasBinding() && !seenHasNames.add(hc.bindingName().lexeme())) {
                        model.diagnostics().error(
                                "E1017",
                                hc.bindingName().pos(),
                                "Duplicate 'has' constraint binding name '" + hc.bindingName().lexeme()
                                        + "' on type parameter '" + tp.name().lexeme() + "'."
                        );
                    }
                }
            }
        }
    }

    private CompositeSemanticType registerCompositeHeader(
            Statement declNode,
            List<AnnotationUse> annotations,
            Set<TokenType> modifiers,
            Token nameToken,
            CompositeSemanticType.Kind kind,
            CompositeSemanticType enclosingOwner
    ) {
        if (enclosingOwner != null) {
            validateMemberAccessModifiers(modifiers, nameToken.pos());
        } else {
            validateTopLevelModifiers(modifiers, nameToken.pos(), false);
        }
        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_SYNCHRONIZED) || modifiers.contains(TokenType.KW_ASYNC)) {
            model.diagnostics().error("E2030", nameToken.pos(), "Modifier not allowed on type declaration '" + nameToken.lexeme() + "'.");
        }
        if (hasPackAnnotation(declNode)
                && kind != CompositeSemanticType.Kind.STRUCT
                && kind != CompositeSemanticType.Kind.UNION
                && kind != CompositeSemanticType.Kind.CLASS
                && kind != CompositeSemanticType.Kind.DUMMY) {
            model.diagnostics().error(
                    "E2052",
                    nameToken.pos(),
                    "'@Pack' is only allowed on 'struct', 'union', 'class', or 'dummy' declarations."
            );
        }

        boolean allowsOoMods = (kind == CompositeSemanticType.Kind.CLASS || kind == CompositeSemanticType.Kind.INTERFACE);
        if (!allowsOoMods) {
            for (TokenType mod : OO_TYPE_MODIFIERS) {
                if (modifiers.contains(mod)) {
                    model.diagnostics().error(
                            "E2030",
                            nameToken.pos(),
                            "Modifier '" + mod.lexeme + "' is only allowed on 'class' or 'interface' declarations."
                    );
                }
            }
        } else if (modifiers.contains(TokenType.KW_SEALED) && modifiers.contains(TokenType.KW_NONSEALED)) {
            model.diagnostics().error(
                    "E2042",
                    nameToken.pos(),
                    "Type '" + nameToken.lexeme() + "' cannot be both 'sealed' and 'nonsealed'."
            );
        }

        if (modifiers.contains(TokenType.KW_RECORD)) {
            if (kind != CompositeSemanticType.Kind.STRUCT && kind != CompositeSemanticType.Kind.CLASS) {
                model.diagnostics().error(
                        "E2030",
                        nameToken.pos(),
                        "Modifier 'record' is only allowed on 'struct' or 'class' declarations."
                );
            } else if (kind == CompositeSemanticType.Kind.CLASS) {
                for (TokenType mod : OO_TYPE_MODIFIERS) {
                    if (modifiers.contains(mod)) {
                        model.diagnostics().error(
                                "E2060",
                                nameToken.pos(),
                                "Record class '" + nameToken.lexeme() + "' cannot be '" + mod.lexeme + "'."
                        );
                    }
                }
            }
        }

        String fullName = enclosingOwner != null
                ? enclosingOwner.name() + "$" + nameToken.lexeme()
                : nameToken.lexeme();
        CompositeSemanticType composite = new CompositeSemanticType(fullName, kind, modifiers, nameToken.pos());
        if (hasPackAnnotation(declNode)) {
            composite.markPacked();
        }
        composite.setOwnerModule(model.moduleId());
        TypeSymbol sym = new TypeSymbol(composite);
        if (enclosingOwner != null) {
            if (!model.declareNestedType(enclosingOwner, nameToken.lexeme(), sym)) {
                model.diagnostics().error("E2030", nameToken.pos(), "Nested type '" + nameToken.lexeme() + "' is already declared in '" + enclosingOwner.name() + "'.");
                return null;
            }
        } else if (model.resolveLocalGenericType(nameToken.lexeme()).isPresent()
                || !model.moduleScope().declareType(sym)) {
            model.diagnostics().error("E2030", nameToken.pos(), "Type '" + nameToken.lexeme() + "' is already declared.");
            return null;
        }
        model.recordSymbol(declNode, sym);
        model.registerDeclaredType(composite);
        model.bindDocFromAst(declNode, composite);
        model.bindDocFromAst(declNode, sym);
        recordDeprecatedIfPresent(composite, annotations);
        return composite;
    }

    // ==================== Passo 1.5: Hierarchy & Sealed ====================

    private void resolveTypeHierarchy(Statement declNode) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        switch (declNode) {
            case ClassDeclarationStatement c -> {
                if (c.superClass() != null) {
                    if (owner.isRecord()) {
                        model.diagnostics().error(
                                "E2060",
                                c.superClass().pos(),
                                "Record class '" + owner.name() + "' cannot extend another class."
                        );
                    } else {
                        SemanticType resolved = typeResolver.resolve(c.superClass());
                        if (!resolved.isError()) {
                            if (!(resolved instanceof CompositeSemanticType superCls) || !superCls.isClass()) {
                                model.diagnostics().error(
                                        "E2041",
                                        c.superClass().pos(),
                                        "Class '" + owner.name() + "' can only extend another class, not '" + resolved.displayName() + "'."
                                );
                            } else if (superCls.isRecord()) {
                                model.diagnostics().error(
                                        "E2060",
                                        c.superClass().pos(),
                                        "Class '" + owner.name() + "' cannot extend record class '" + superCls.name() + "'."
                                );
                            } else if (superCls == owner || superCls.isSubtypeOf(owner)) {
                                model.diagnostics().error(
                                        "E2040",
                                        c.superClass().pos(),
                                        "Cyclic inheritance detected involving class '" + owner.name() + "' and '" + superCls.name() + "'."
                                );
                            } else if (owner.isPacked() != superCls.isPacked()) {
                                model.diagnostics().error(
                                        "E2030",
                                        c.superClass().pos(),
                                        "Class '" + owner.name() + "' and its superclass '" + superCls.name()
                                                + "' must both be 'pack' or both non-packed."
                                );
                            } else {
                                owner.setSuperClass(superCls);
                                superCls.markHasKnownSubclasses();
                                superCls.genericTemplate().ifPresent(GenericTypeTemplate::markHasKnownSubclasses);
                            }
                        }
                    }
                }
                bindInterfaceList(owner, c.implementedInterfaces(), "implement");
                bindPermittedSubtypes(owner, c.permittedSubtypes(), c.name().pos());
            }
            case InterfaceDeclarationStatement i -> {
                bindInterfaceList(owner, i.extendedInterfaces(), "extend");
                bindPermittedSubtypes(owner, i.permittedSubtypes(), i.name().pos());
            }
            case StructDeclarationStatement s -> bindInterfaceList(owner, s.implementedInterfaces(), "implement");
            case UnionDeclarationStatement u -> bindInterfaceList(owner, u.implementedInterfaces(), "implement");
            case EnumDeclarationStatement e -> {
                if (e.backingType() != null) {
                    SemanticType resolved = typeResolver.resolve(e.backingType());
                    if (!resolved.isError()) {
                        if (resolved instanceof PrimitiveType pt && pt.isInteger()) {
                            owner.setEnumBackingType(pt);
                        } else {
                            model.diagnostics().error(
                                    "E2062",
                                    e.backingType().pos(),
                                    "Enum backing type must be a primitive integer type (got '" + resolved.displayName() + "')."
                            );
                        }
                    }
                }
                bindInterfaceList(owner, e.implementedInterfaces(), "implement");
                GenericTypeTemplate enumTpl = BuiltinTypes.ENUM_TEMPLATE != null
                        ? BuiltinTypes.ENUM_TEMPLATE
                        : model.resolveLocalGenericType("Enum").orElse(null);
                if (enumTpl != null) {
                    SemanticType enumIface = model.genericInstantiator().instantiateType(
                            enumTpl, List.of(owner), owner.declarationPos()
                    );
                    if (enumIface instanceof CompositeSemanticType enumIfaceComp && enumIfaceComp.isInterface()) {
                        owner.addInterface(enumIfaceComp);
                    }
                }
            }
            case DummyDeclarationStatement d -> {
                if (d.superDummy() != null) {
                    SemanticType resolved = typeResolver.resolve(d.superDummy());
                    if (!resolved.isError()) {
                        if (!(resolved instanceof CompositeSemanticType superDum) || !superDum.isDummy()) {
                            model.diagnostics().error(
                                    "E2041",
                                    d.superDummy().pos(),
                                    "Static dummy '" + owner.name() + "' can only extend another static dummy, not '" + resolved.displayName() + "'."
                            );
                        } else if (superDum == owner || superDum.isSubtypeOf(owner)) {
                            model.diagnostics().error(
                                    "E2040",
                                    d.superDummy().pos(),
                                    "Cyclic inheritance detected involving dummy '" + owner.name() + "' and '" + superDum.name() + "'."
                            );
                        } else if (owner.isPacked() != superDum.isPacked()) {
                            model.diagnostics().error(
                                    "E2030",
                                    d.superDummy().pos(),
                                    "Dummy '" + owner.name() + "' and its superclass dummy '" + superDum.name()
                                            + "' must both be 'pack' or both non-packed."
                            );
                        } else {
                            owner.setSuperClass(superDum);
                        }
                    }
                }
            }
            default -> {
            }
        }
    }

    private void bindInterfaceList(CompositeSemanticType owner, List<MarType> ifaceNodes, String verb) {
        for (MarType ifaceAst : ifaceNodes) {
            SemanticType resolved = typeResolver.resolve(ifaceAst);
            if (resolved.isError()) {
                continue;
            }
            if (!(resolved instanceof CompositeSemanticType iface) || !iface.isInterface()) {
                model.diagnostics().error(
                        "E2041",
                        ifaceAst.pos(),
                        "Type '" + owner.name() + "' can only " + verb + " an interface, not '" + resolved.displayName() + "'."
                );
                continue;
            }
            if (owner.isInterface() && (iface == owner || iface.isSubtypeOf(owner))) {
                model.diagnostics().error(
                        "E2040",
                        ifaceAst.pos(),
                        "Cyclic interface inheritance detected involving '" + owner.name() + "' and '" + iface.name() + "'."
                );
                continue;
            }
            if (!owner.addInterface(iface)) {
                model.diagnostics().error(
                        "E2041",
                        ifaceAst.pos(),
                        "Duplicate interface '" + iface.name() + "' in declaration of '" + owner.name() + "'."
                );
            }
        }
    }

    private void bindPermittedSubtypes(CompositeSemanticType owner, List<MarType> permittedNodes, Position ownerPos) {
        if (permittedNodes.isEmpty()) {
            return;
        }
        if (!owner.isSealed()) {
            model.diagnostics().error(
                    "E2042",
                    permittedNodes.getFirst().pos(),
                    "'permits' clause is only allowed on 'sealed' types."
            );
            return;
        }
        for (MarType permAst : permittedNodes) {
            SemanticType resolved = typeResolver.resolve(permAst);
            if (resolved.isError()) {
                continue;
            }
            if (!(resolved instanceof CompositeSemanticType sub) || sub.isAnnotation()) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Invalid permitted subtype '" + resolved.displayName() + "' in '" + owner.name() + "'."
                );
                continue;
            }
            if (owner.isClass() && !sub.isClass()) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Sealed class '" + owner.name() + "' can only permit classes, not '" + sub.name() + "'."
                );
                continue;
            }
            if (sub == owner) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Sealed type '" + owner.name() + "' cannot permit itself."
                );
                continue;
            }
            owner.addPermittedSubtype(sub);
        }
    }

    private void validateSealedHierarchies(List<Statement> typeDecls) {
        for (Statement declNode : typeDecls) {
            Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
            if (ownerOpt.isEmpty()) {
                continue;
            }
            CompositeSemanticType sub = ownerOpt.get();

            if (sub.superClass().isPresent()) {
                checkSealedParent(sub, sub.superClass().get());
            }
            for (CompositeSemanticType iface : sub.interfaces()) {
                checkSealedParent(sub, iface);
            }
            if (sub.isSealed()) {
                for (CompositeSemanticType permitted : sub.permittedSubtypes()) {
                    boolean directlyExtends = permitted.superClass().map(s -> s == sub).orElse(false)
                            || permitted.interfaces().contains(sub);
                    if (!directlyExtends) {
                        model.diagnostics().error(
                                "E2042",
                                sub.declarationPos(),
                                "Permitted subtype '" + permitted.name() + "' does not directly extend or implement sealed type '"
                                        + sub.name() + "'."
                        );
                    }
                }
            }
        }
    }

    private void markGenericTemplateSuperclasses() {
        for (GenericTypeTemplate tpl : model.localGenericTypes()) {
            if (!(tpl.declarationAst() instanceof ClassDeclarationStatement cls) || cls.superClass() == null) {
                continue;
            }
            SimpleType baseSimple = cls.superClass().simpleType();
            if (baseSimple == null) {
                continue;
            }
            String superName = baseSimple.type().lexeme();
            if (!baseSimple.isQualified()) {
                model.moduleScope().resolveLocalType(superName).ifPresent(ts -> {
                    if (ts.type() instanceof CompositeSemanticType comp) {
                        comp.markHasKnownSubclasses();
                    }
                });
                model.resolveLocalGenericType(superName).ifPresent(GenericTypeTemplate::markHasKnownSubclasses);
            }
        }
    }

    private void checkSealedParent(CompositeSemanticType sub, CompositeSemanticType parent) {
        if (!parent.isSealed()) {
            return;
        }
        List<CompositeSemanticType> permitted = parent.permittedSubtypes();
        if (!permitted.isEmpty()) {
            if (!permitted.contains(sub)) {
                model.diagnostics().error(
                        "E2042",
                        sub.declarationPos(),
                        "Type '" + sub.name() + "' is not permitted to extend or implement sealed type '" + parent.name() + "'."
                );
            }
        } else if (!sub.ownerModule().equals(parent.ownerModule())) {
            model.diagnostics().error(
                    "E2042",
                    sub.declarationPos(),
                    "Type '" + sub.name() + "' cannot extend or implement sealed type '" + parent.name()
                            + "' declared in another module without a 'permits' clause."
            );
        }
    }

    // ==================== Passo 2: Members ====================

    private void collectDummyFields(DummyDeclarationStatement dummyDecl) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(dummyDecl);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        for (VariableDeclarationStatement fieldDecl : dummyDecl.fields()) {
            if (!PlatformFilter.isActive(fieldDecl, model.layout().platform(), model.diagnostics())) {
                continue;
            }
            Set<TokenType> mods = fieldDecl.modifiers();
            validateMemberAccessModifiers(mods, fieldDecl.pos());
            if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_CONST)
                    || mods.contains(TokenType.KW_EXTERN)
                    || mods.contains(TokenType.KW_ABSTRACT) || mods.contains(TokenType.KW_PRIVATE)
                    || mods.contains(TokenType.KW_PROTECTED) || mods.contains(TokenType.KW_INTERNAL)
                    || mods.contains(TokenType.KW_FAMILY)) {
                model.diagnostics().error(
                        "E2031",
                        fieldDecl.pos(),
                        "All fields in static dummy '" + owner.name() + "' are implicitly public and mutable."
                );
            }
            if (isVarType(fieldDecl)) {
                model.diagnostics().error("E2031", fieldDecl.type().pos(), "Dummy fields must declare an explicit type.");
                continue;
            }
            SemanticType fieldType = typeResolver.resolve(fieldDecl.type());
            if (fieldType.isVoid()) {
                model.diagnostics().error("E2015", fieldDecl.type().pos(), "Dummy field cannot have type 'void'.");
                fieldType = ErrorType.INSTANCE;
            }
            if (mods.contains(TokenType.KW_WEAK) && !isWeakCompatible(fieldType)) {
                model.diagnostics().error(
                        "E3045",
                        fieldDecl.pos(),
                        "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
                );
            }
            EnumSet<TokenType> effectiveMods = EnumSet.of(TokenType.KW_PUBLIC);
            if (mods.contains(TokenType.KW_WEAK)) {
                effectiveMods.add(TokenType.KW_WEAK);
            }
            boolean isCallableField = fieldType instanceof FunctionSemanticType
                    || TypeCompatibility.isDelegateType(fieldType);
            for (VariableDeclarator declarator : fieldDecl.declarators()) {
                Token name = declarator.name();
                if (DUMMY_BUILTIN_PROPERTIES.contains(name.lexeme())) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Field '" + name.lexeme() + "' in dummy '" + owner.name()
                                    + "' conflicts with built-in dummy property '" + name.lexeme() + "'."
                    );
                    continue;
                }
                if (isCallableField && DUMMY_BUILTIN_METHODS.contains(name.lexeme())) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Callable field '" + name.lexeme() + "' in dummy '" + owner.name()
                                    + "' cannot have the same name as built-in dummy method '" + name.lexeme() + "()'."
                    );
                    continue;
                }
                if (owner.superClass().isPresent()
                        && owner.superClass().get().resolveFieldInHierarchy(name.lexeme()).isPresent()) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Field '" + name.lexeme() + "' in dummy '" + owner.name()
                                    + "' cannot shadow inherited field from superclass dummy '"
                                    + owner.superClass().get().name() + "'."
                    );
                    continue;
                }
                FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, effectiveMods, name.pos(), owner, false);
                if (!owner.addField(field)) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Field '" + name.lexeme() + "' is already declared in dummy '" + owner.name() + "'."
                    );
                } else {
                    model.recordFieldDeclaration(declarator, field);
                    model.bindDocFromAst(fieldDecl, field);
                    recordDeprecatedIfPresent(field, fieldDecl.annotations());
                    Optional<AnnotationUse> exposeAnno = findAnnotation(fieldDecl.annotations(), "Expose");
                    if (exposeAnno.isPresent()) {
                        owner.markExposedField(field);
                    }
                    if (declarator.initializer() != null) {
                        model.markFieldHasDefault(field);
                        owner.markHasInstanceFieldInitializers();
                    }
                }
            }
        }
    }

    private void collectAnnotationFields(AnnotationDeclarationStatement annoDecl) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(annoDecl);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();
        extractMetaAnnotationMetadata(owner, annoDecl.annotations());

        for (VariableDeclarationStatement fieldDecl : annoDecl.fields()) {
            if (!PlatformFilter.isActive(fieldDecl, model.layout().platform(), model.diagnostics())) {
                continue;
            }
            Set<TokenType> mods = fieldDecl.modifiers();
            validateMemberAccessModifiers(mods, fieldDecl.pos());
            if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_WEAK)
                    || mods.contains(TokenType.KW_EXTERN)
                    || mods.contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error(
                        "E2055",
                        fieldDecl.pos(),
                        "Invalid modifier on field of annotation '" + owner.name() + "'."
                );
            }
            if (isVarType(fieldDecl)) {
                model.diagnostics().error("E2055", fieldDecl.type().pos(), "Annotation fields must declare an explicit type.");
                continue;
            }
            SemanticType fieldType = typeResolver.resolve(fieldDecl.type());
            if (!isAllowedAnnotationFieldType(fieldType)) {
                model.diagnostics().error(
                        "E2055",
                        fieldDecl.type().pos(),
                        "Annotation field type '" + fieldType.displayName()
                                + "' is not supported; use primitives, 'string', enums, or slices thereof."
                );
                fieldType = ErrorType.INSTANCE;
            }
            for (VariableDeclarator declarator : fieldDecl.declarators()) {
                Token name = declarator.name();
                FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, mods, name.pos(), owner, false);
                if (!owner.addField(field)) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Field '" + name.lexeme() + "' is already declared in annotation '" + owner.name() + "'."
                    );
                } else {
                    model.recordFieldDeclaration(declarator, field);
                    model.bindDocFromAst(fieldDecl, field);
                    if (declarator.initializer() != null) {
                        model.markFieldHasDefault(field);
                    }
                }
            }
        }
    }

    private static void extractMetaAnnotationMetadata(
            CompositeSemanticType owner,
            List<AnnotationUse> annotations
    ) {
        for (AnnotationUse use : annotations) {
            if (use.nameSegments().size() != 1) continue;
            String name = use.simpleName();
            if ("Target".equals(name) && use.arguments().size() == 1) {
                Expression val = use.arguments().getFirst().value();
                Set<String> targets = new LinkedHashSet<>();
                if (val instanceof InitializerExpression init && !init.designated()) {
                    for (InitializerExpression.FieldInit fi : init.fields()) {
                        String elem = extractEnumVariantSimpleName(fi.value());
                        if (elem != null) targets.add(elem);
                    }
                } else {
                    String elem = extractEnumVariantSimpleName(val);
                    if (elem != null) targets.add(elem);
                }
                if (!targets.isEmpty()) {
                    owner.setAnnotationTargets(targets);
                }
            } else if ("Retention".equals(name) && use.arguments().size() == 1) {
                String policy = extractEnumVariantSimpleName(use.arguments().getFirst().value());
                if (policy != null) {
                    owner.setAnnotationRetention(policy);
                }
            }
        }
    }

    private static String extractEnumVariantSimpleName(Expression expr) {
        if (expr instanceof MemberAccessExpression mem) {
            return mem.identifier().lexeme();
        }
        if (expr instanceof IdentifierExpression id) {
            return id.token().lexeme();
        }
        return null;
    }

    private static boolean isAllowedAnnotationFieldType(SemanticType type) {
        if (type.isError()) {
            return true;
        }
        if (type instanceof PrimitiveType p && !p.isVoid()) {
            return true;
        }
        if (type == StringSemanticType.INSTANCE) {
            return true;
        }
        if (type instanceof CompositeSemanticType comp && comp.isEnum()) {
            return true;
        }
        if (type instanceof SliceSemanticType(SemanticType elem)) {
            return (elem instanceof PrimitiveType p && !p.isVoid())
                    || elem == StringSemanticType.INSTANCE
                    || (elem instanceof CompositeSemanticType comp && comp.isEnum());
        }
        return false;
    }


    private void collectEnumDeclaration(EnumDeclarationStatement enumDecl) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(enumDecl);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();
        PrimitiveType backing = owner.enumBackingType();

        // 1. Coleta e valida variantes (nomes únicos, valores constantes inteiros, faixa e unicidade).
        BigInteger nextValue = BigInteger.ZERO;
        Set<BigInteger> usedValues = new HashSet<>();

        for (int i = 0; i < enumDecl.variants().size(); i++) {
            EnumVariant variant = enumDecl.variants().get(i);
            BigInteger value = nextValue;
            if (variant.explicitValue() != null) {
                Optional<BigInteger> evalOpt = evalCompileTimeInt(variant.explicitValue());
                if (evalOpt.isEmpty()) {
                    model.diagnostics().error(
                            "E2063",
                            variant.explicitValue().pos(),
                            "Explicit value for enum variant '" + variant.name().lexeme()
                                    + "' must be a compile-time integer constant expression."
                    );
                } else {
                    value = evalOpt.get();
                }
            }

            if (!backing.fitsIn(value)) {
                Position errPos = variant.explicitValue() != null ? variant.explicitValue().pos() : variant.pos();
                model.diagnostics().error(
                        "E2063",
                        errPos,
                        "Enum variant '" + variant.name().lexeme() + "' value " + value
                                + " is out of range for backing type '" + backing.displayName() + "'."
                );
            } else if (!usedValues.add(value)) {
                Position errPos = variant.explicitValue() != null ? variant.explicitValue().pos() : variant.pos();
                model.diagnostics().error(
                        "E2063",
                        errPos,
                        "Duplicate value " + value + " for enum variant '" + variant.name().lexeme()
                                + "' in enum '" + owner.name() + "'."
                );
            }
            nextValue = value.add(BigInteger.ONE);

            CompositeSemanticType.EnumVariantInfo info = new CompositeSemanticType.EnumVariantInfo(
                    variant.name().lexeme(), i, value, variant.pos()
            );
            model.bindDocFromAst(variant, info);
            recordDeprecatedIfPresent(info, variant.annotations());
            if (!owner.addEnumVariant(info)) {
                model.diagnostics().error(
                        "E2031",
                        variant.pos(),
                        "Duplicate enum variant '" + variant.name().lexeme() + "' in enum '" + owner.name() + "'."
                );
            }
        }

        // 2. Coleta membros do corpo do enum (campos, construtores privados e métodos).
        for (Statement member : enumDecl.members()) {
            switch (member) {
                case VariableDeclarationStatement fieldDecl -> collectCompositeField(owner, fieldDecl);
                case ConstructorDeclarationStatement ctorDecl -> collectCompositeConstructor(owner, ctorDecl);
                case FunctionDeclarationStatement methodDecl -> collectCompositeMethod(owner, methodDecl);
                case PropertyDeclarationStatement propDecl -> collectCompositeProperty(owner, propDecl);
                default -> {
                    if (!isTypeDeclarationStatement(member)) {
                        model.diagnostics().error("E2036", member.pos(), "Unsupported member declaration inside '" + owner.name() + "'.");
                    }
                }
            }
        }

        // 3. Sintetiza métodos embutidos finais do enum (+ toString padrão caso não declarado no corpo).
        synthesizeEnumBuiltInMembers(owner);

        // 4. Coleta sobrescritas de métodos nos corpos individuais de cada variante.
        for (EnumVariant variant : enumDecl.variants()) {
            if (variant.members().isEmpty()) {
                continue;
            }
            Optional<CompositeSemanticType.EnumVariantInfo> infoOpt = owner.resolveEnumVariant(variant.name().lexeme());
            if (infoOpt.isEmpty()) {
                continue;
            }
            collectEnumVariantMembers(owner, variant, infoOpt.get());
        }
    }

    private void synthesizeEnumBuiltInMembers(CompositeSemanticType owner) {
        Set<TokenType> pubMod = Set.of(TokenType.KW_PUBLIC);
        Set<TokenType> pubStaticMod = Set.of(TokenType.KW_PUBLIC, TokenType.KW_STATIC);
        Position pos = owner.declarationPos();

        FunctionSymbol nameFn = new FunctionSymbol(
                "name", new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol ordinalFn = new FunctionSymbol(
                "ordinal", new FunctionSemanticType(PrimitiveType.INT, List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol valueFn = new FunctionSymbol(
                "value", new FunctionSemanticType(owner.enumBackingType(), List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol compareToFn = new FunctionSymbol(
                "compareTo", new FunctionSemanticType(PrimitiveType.INT, List.of(owner)), List.of("other"), pubMod, pos, true
        );
        FunctionSymbol equalsFn = new FunctionSymbol(
                "equals", new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(owner)), List.of("other"), pubMod, pos, true
        );
        FunctionSymbol hashCodeFn = new FunctionSymbol(
                "hashCode", new FunctionSemanticType(PrimitiveType.LONG, List.of()), List.of(), pubMod, pos, true
        );

        FunctionSymbol toStringFn = null;
        if (findDeclaredExactInstanceMethod(owner, "toString", List.of()).isEmpty()) {
            toStringFn = new FunctionSymbol(
                    "toString", new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()), List.of(), pubMod, pos, true
            );
            if (owner.addMethod(toStringFn, false)) {
                model.recordMethodOwner(toStringFn, owner, false);
            }
        }

        FunctionSymbol valuesFn = new FunctionSymbol(
                "values", new FunctionSemanticType(new SliceSemanticType(owner), List.of()), List.of(), pubStaticMod, pos, true
        );
        FunctionSymbol valueOfFn = new FunctionSymbol(
                "valueOf", new FunctionSemanticType(owner, List.of(StringSemanticType.INSTANCE)), List.of("name"), pubStaticMod, pos, true
        );

        for (FunctionSymbol instFn : List.of(nameFn, ordinalFn, valueFn, compareToFn, equalsFn, hashCodeFn)) {
            if (owner.addMethod(instFn, false)) {
                model.recordMethodOwner(instFn, owner, false);
            }
        }
        for (FunctionSymbol staticFn : List.of(valuesFn, valueOfFn)) {
            if (owner.addMethod(staticFn, true)) {
                model.recordMethodOwner(staticFn, owner, true);
            }
        }

        owner.setSynthesizedEnumBuiltIns(
                nameFn, ordinalFn, valueFn, compareToFn, equalsFn, hashCodeFn, toStringFn, valuesFn, valueOfFn
        );
    }

    private void collectEnumVariantField(
            CompositeSemanticType owner,
            EnumVariant variant,
            CompositeSemanticType.EnumVariantInfo variantInfo,
            VariableDeclarationStatement decl
    ) {
        Set<TokenType> mods = decl.modifiers();
        validateMemberAccessModifiers(mods, decl.pos());
        if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_EXTERN)
                || mods.contains(TokenType.KW_ABSTRACT)
                || mods.contains(TokenType.KW_PUBLIC) || mods.contains(TokenType.KW_PROTECTED)
                || mods.contains(TokenType.KW_FAMILY) || mods.contains(TokenType.KW_INTERNAL)) {
            model.diagnostics().error(
                    "E2065",
                    decl.pos(),
                    "Fields in enum variant '" + variant.name().lexeme()
                            + "' are implicitly private const and cannot use static, extern, inline, abstract, or non-private access modifiers."
            );
        }
        if (isVarType(decl)) {
            model.diagnostics().error("E2031", decl.type().pos(), "Enum variant fields cannot use 'var'; declare an explicit type.");
            return;
        }
        SemanticType fieldType = typeResolver.resolve(decl.type());
        if (fieldType.isVoid()) {
            model.diagnostics().error("E2015", decl.type().pos(), "Field cannot have type 'void'.");
            fieldType = ErrorType.INSTANCE;
        }
        if (mods.contains(TokenType.KW_WEAK) && !isWeakCompatible(fieldType)) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        EnumSet<TokenType> effectiveMods = mods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(mods);
        effectiveMods.removeAll(ACCESS_MODIFIERS);
        effectiveMods.add(TokenType.KW_PRIVATE);
        effectiveMods.add(TokenType.KW_CONST);

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (declarator.initializer() == null) {
                model.diagnostics().error(
                        "E2017",
                        name.pos(),
                        "Field '" + name.lexeme() + "' in enum variant '" + variant.name().lexeme() + "' must be initialized."
                );
            }
            FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, effectiveMods, name.pos(), owner, false);
            if (!variantInfo.addField(field)) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' is already declared in enum variant '" + variant.name().lexeme() + "'."
                );
            } else {
                model.recordFieldDeclaration(declarator, field);
                model.bindDocFromAst(decl, field);
                model.recordVariantFieldOwner(field, variantInfo);
                if (declarator.initializer() != null) {
                    model.markFieldHasDefault(field);
                }
            }
        }
    }

    private void collectEnumVariantMembers(
            CompositeSemanticType owner,
            EnumVariant variant,
            CompositeSemanticType.EnumVariantInfo variantInfo
    ) {
        for (Statement member : variant.members()) {
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                collectEnumVariantField(owner, variant, variantInfo, fieldDecl);
                continue;
            }
            if (!(member instanceof FunctionDeclarationStatement method)) {
                model.diagnostics().error(
                        "E2065",
                        member.pos(),
                        "Enum variant '" + variant.name().lexeme() + "' can only declare fields and methods."
                );
                continue;
            }
            Set<TokenType> mods = method.modifiers();
            Position namePos = method.name().pos();
            String name = method.name().lexeme();
            validateMemberAccessModifiers(mods, namePos);

            if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_ABSTRACT)
                    || mods.contains(TokenType.KW_EXTERN)) {
                model.diagnostics().error(
                        "E2065",
                        namePos,
                        "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                + "' cannot be 'static', 'abstract', or 'extern'."
                );
            }
            if (mods.contains(TokenType.KW_DEFAULT)) {
                model.diagnostics().error("E2068", namePos, "'default' modifier is only allowed on instance methods of an interface.");
            }
            if (method.body() == null) {
                model.diagnostics().error(
                        "E2005",
                        namePos,
                        "Method '" + name + "' in enum variant '" + variant.name().lexeme() + "' must have a body."
                );
            }

            SemanticType returnType = typeResolver.resolve(method.returnType());
            ResolvedParams resolved = resolveParameters(name, method.parameters(), false);
            FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());

            if (isFinalEnumBuiltIn(owner, name, signature, false)) {
                model.diagnostics().error(
                        "E2064",
                        namePos,
                        "Built-in enum method '" + name + "' cannot be overridden; only 'toString()' is overridable."
                );
                continue;
            }

            List<CompositeSemanticType> thrownTypes = resolveThrownTypes(method.thrownTypes());
            FunctionSymbol symbol = new FunctionSymbol(name, signature, resolved.names(), mods, namePos, method.body() != null, thrownTypes);
            Optional<AnnotationUse> overrideAnno = findAnnotation(method.annotations(), "Override");

            // Verifica correspondência com método do enum ou das superinterfaces.
            FunctionSymbol matchingBase = null;
            for (FunctionSymbol base : owner.resolveInstanceMethodsInHierarchy(name)) {
                if (!base.modifiers().contains(TokenType.KW_PRIVATE) && base.hasSameParameterSignature(symbol)) {
                    matchingBase = base;
                    break;
                }
            }

            if (matchingBase == null) {
                if (overrideAnno.isPresent()) {
                    model.diagnostics().error(
                            "E2052",
                            overrideAnno.get().pos(),
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' is marked '@Override' but does not override any method of '" + owner.name() + "'."
                    );
                } else if (!mods.contains(TokenType.KW_PRIVATE)) {
                    model.diagnostics().error(
                            "E2065",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' does not override any method of enum '" + owner.name()
                                    + "' or its interfaces; declare it 'private' or add it to the enum."
                    );
                }
            } else {
                if (!TypeCompatibility.isCovariantReturnCompatible(returnType, matchingBase.signature().returnType())) {
                    model.diagnostics().error(
                            "E2049",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' has incompatible return type '" + returnType.displayName()
                                    + "' (expected '" + matchingBase.signature().returnType().displayName() + "')."
                    );
                }
                if (accessLevelRank(mods) < accessLevelRank(matchingBase.modifiers())) {
                    model.diagnostics().error(
                            "E2050",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' cannot reduce the visibility of '" + matchingBase.name() + "'."
                    );
                }
            }

            if (!variantInfo.addMethodOverride(symbol)) {
                model.diagnostics().error(
                        "E2010",
                        namePos,
                        "Method '" + name + "' with signature '" + signature.displayName()
                                + "' is already declared in enum variant '" + variant.name().lexeme() + "'."
                );
                continue;
            }
            model.recordSymbol(method, symbol);
            model.bindDocFromAst(method, symbol);
            model.recordMethodOwner(symbol, owner, false);
            model.recordVariantMethodOwner(method, variantInfo);
        }
    }

    private static boolean isFinalEnumBuiltIn(
            CompositeSemanticType owner,
            String name,
            FunctionSemanticType sig,
            boolean isStatic
    ) {
        if (sig.variadic()) {
            return false;
        }
        List<SemanticType> params = sig.parameterTypes();
        if (isStatic) {
            return ("values".equals(name) && params.isEmpty())
                    || ("valueOf".equals(name) && params.size() == 1 && params.getFirst() == StringSemanticType.INSTANCE);
        }
        return switch (name) {
            case "name", "ordinal", "value", "hashCode" -> params.isEmpty();
            case "compareTo" -> params.size() == 1 && params.getFirst().equals(owner);
            case "equals" -> params.size() == 1
                    && (params.getFirst().equals(owner) || params.getFirst() == ObjectSemanticType.INSTANCE);
            default -> false;
        };
    }

    private Optional<BigInteger> evalCompileTimeInt(Expression expr) {
        if (expr instanceof LiteralExpression lit) {
            LiteralDecoder.DecodeResult res = LiteralDecoder.decode(lit.token(), new com.mar.compiler.semantic.diagnostic.DiagnosticBag());
            if (res.decoded() instanceof com.mar.compiler.semantic.model.DecodedLiteral.IntLiteral(BigInteger value)) {
                return Optional.of(value);
            }
            return Optional.empty();
        }
        if (expr instanceof UnaryExpression u) {
            Optional<BigInteger> inner = evalCompileTimeInt(u.operand());
            if (inner.isEmpty()) {
                return Optional.empty();
            }
            return switch (u.operator().type()) {
                case PLUS -> inner;
                case DASH -> Optional.of(inner.get().negate());
                case BIT_NOT -> Optional.of(inner.get().not());
                default -> Optional.empty();
            };
        }
        if (expr instanceof BinaryExpression b) {
            Optional<BigInteger> l = evalCompileTimeInt(b.left());
            Optional<BigInteger> r = evalCompileTimeInt(b.right());
            if (l.isEmpty() || r.isEmpty()) {
                return Optional.empty();
            }
            BigInteger lv = l.get();
            BigInteger rv = r.get();
            return switch (b.operator().type()) {
                case PLUS -> Optional.of(lv.add(rv));
                case DASH -> Optional.of(lv.subtract(rv));
                case STAR -> Optional.of(lv.multiply(rv));
                case SLASH -> rv.signum() == 0 ? Optional.empty() : Optional.of(lv.divide(rv));
                case PERCENT -> rv.signum() == 0 ? Optional.empty() : Optional.of(lv.remainder(rv));
                case AMPERSAND -> Optional.of(lv.and(rv));
                case BAR -> Optional.of(lv.or(rv));
                case XOR -> Optional.of(lv.xor(rv));
                case BIT_LSHIFT -> (rv.signum() < 0 || rv.compareTo(BigInteger.valueOf(128)) > 0)
                        ? Optional.empty() : Optional.of(lv.shiftLeft(rv.intValue()));
                case BIT_RSHIFT -> (rv.signum() < 0 || rv.compareTo(BigInteger.valueOf(128)) > 0)
                        ? Optional.empty() : Optional.of(lv.shiftRight(rv.intValue()));
                default -> Optional.empty();
            };
        }
        return Optional.empty();
    }

    private void collectCompositeMembers(Statement declNode, List<Statement> members) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        for (Statement member : members) {
            if (!PlatformFilter.isActive(member, model.layout().platform(), model.diagnostics())) {
                continue;
            }
            switch (member) {
                case VariableDeclarationStatement fieldDecl -> collectCompositeField(owner, fieldDecl);
                case ConstructorDeclarationStatement ctorDecl -> collectCompositeConstructor(owner, ctorDecl);
                case FunctionDeclarationStatement methodDecl -> collectCompositeMethod(owner, methodDecl);
                case PropertyDeclarationStatement propDecl -> collectCompositeProperty(owner, propDecl);
                default -> {
                    if (!isTypeDeclarationStatement(member)) {
                        model.diagnostics().error("E2036", member.pos(), "Unsupported member declaration inside '" + owner.name() + "'.");
                    }
                }
            }
        }

        if (owner.isRecord()) {
            synthesizeRecordMembers(owner);
        }
    }

    private void synthesizeRecordMembers(CompositeSemanticType owner) {
        List<FieldSymbol> components = owner.instanceFields();

        // 1. Accessor methods: <type> <fieldName>() (unless overridden by user).
        for (FieldSymbol comp : components) {
            Optional<FunctionSymbol> userAccessor = findDeclaredExactInstanceMethod(owner, comp.name(), List.of());
            if (userAccessor.isPresent()) {
                SemanticType userRet = userAccessor.get().signature().returnType();
                if (!TypeCompatibility.isCovariantReturnCompatible(userRet, comp.type())) {
                    model.diagnostics().error(
                            "E2061",
                            userAccessor.get().declarationPos(),
                            "Record accessor '" + comp.name() + "()' in '" + owner.name()
                                    + "' must return '" + comp.type().displayName()
                                    + "' (got '" + userRet.displayName() + "')."
                    );
                }
            } else {
                Set<TokenType> accMods = owner.recordComponentAccessorModifiers(comp);
                FunctionSymbol accessor = new FunctionSymbol(
                        comp.name(),
                        new FunctionSemanticType(comp.type(), List.of()),
                        List.of(),
                        accMods,
                        comp.declarationPos(),
                        true
                );
                if (owner.addMethod(accessor, false)) {
                    model.recordMethodOwner(accessor, owner, false);
                    owner.registerSynthesizedAccessor(accessor, comp);
                }
            }
        }

        // 2. Canonical constructor: Owner(T1 f1, T2 f2, ...) (unless already declared by user).
        List<SemanticType> compTypes = new ArrayList<>(components.size());
        List<String> compNames = new ArrayList<>(components.size());
        for (FieldSymbol comp : components) {
            compTypes.add(comp.type());
            compNames.add(comp.name());
        }
        boolean hasCanonicalCtor = owner.constructors().stream()
                .anyMatch(c -> !c.isVariadic() && c.signature().parameterTypes().equals(compTypes));
        if (!hasCanonicalCtor) {
            FunctionSymbol canonicalCtor = new FunctionSymbol(
                    owner.name(),
                    new FunctionSemanticType(PrimitiveType.VOID, compTypes, false),
                    compNames,
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addConstructor(canonicalCtor)) {
                model.recordConstructorOwner(canonicalCtor, owner);
                owner.setSynthesizedCanonicalConstructor(canonicalCtor);
            }
        }

        // 3. Structural equals(Owner other) (unless user declared equals(Owner) or equals(object)).
        boolean hasEquals = findDeclaredExactInstanceMethod(owner, "equals", List.of(owner)).isPresent()
                || findDeclaredExactInstanceMethod(owner, "equals", List.of(ObjectSemanticType.INSTANCE)).isPresent();
        if (!hasEquals) {
            FunctionSymbol eqSym = new FunctionSymbol(
                    "equals",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(owner)),
                    List.of("other"),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(eqSym, false)) {
                model.recordMethodOwner(eqSym, owner, false);
                owner.setSynthesizedEquals(eqSym);
            }
        }

        // 4. Structural hashCode() (unless overridden by user).
        if (findDeclaredExactInstanceMethod(owner, "hashCode", List.of()).isEmpty()) {
            FunctionSymbol hashSym = new FunctionSymbol(
                    "hashCode",
                    new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                    List.of(),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(hashSym, false)) {
                model.recordMethodOwner(hashSym, owner, false);
                owner.setSynthesizedHashCode(hashSym);
            }
        }

        // 5. Structural toString() (unless overridden by user).
        if (findDeclaredExactInstanceMethod(owner, "toString", List.of()).isEmpty()) {
            FunctionSymbol strSym = new FunctionSymbol(
                    "toString",
                    new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                    List.of(),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(strSym, false)) {
                model.recordMethodOwner(strSym, owner, false);
                owner.setSynthesizedToString(strSym);
            }
        }
    }

    private void collectCompositeProperty(CompositeSemanticType owner, PropertyDeclarationStatement propDecl) {
        Set<TokenType> rawMods = propDecl.modifiers();
        Position namePos = propDecl.name().pos();
        String name = propDecl.name().lexeme();
        validateMemberAccessModifiers(rawMods, namePos);
        if (rawMods.contains(TokenType.KW_DEFAULT)) { model.diagnostics().error("E2068", namePos, "'default' modifier is only allowed on instance methods of an interface."); }

        boolean isStatic = rawMods.contains(TokenType.KW_STATIC);
        boolean isWeak = rawMods.contains(TokenType.KW_WEAK);

        if (rawMods.contains(TokenType.KW_EXTERN) || rawMods.contains(TokenType.KW_CONST)) {
            model.diagnostics().error(
                    "E2067",
                    propDecl.pos(),
                    "Properties cannot be declared 'extern' or 'const'."
            );
        }

        Set<TokenType> effectivePropMods = rawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawMods);
        if (owner.isInterface()) {
            if (!hasAnyAccessModifier(effectivePropMods)) {
                effectivePropMods.add(TokenType.KW_PUBLIC);
            }
            if (effectivePropMods.contains(TokenType.KW_PROTECTED) || effectivePropMods.contains(TokenType.KW_FAMILY)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Interface property '" + name + "' cannot be 'protected' or 'family'."
                );
            }
        }

        boolean isPropAbstract = effectivePropMods.contains(TokenType.KW_ABSTRACT);
        if (isPropAbstract) {
            if (!owner.isAbstract()) {
                model.diagnostics().error(
                        "E2046",
                        namePos,
                        "Abstract property '" + name + "' can only be declared in an abstract class or interface."
                );
            }
            if (isStatic || effectivePropMods.contains(TokenType.KW_PRIVATE)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Abstract property '" + name + "' cannot be 'static' or 'private'."
                );
            }
        }

        if (propDecl.type() instanceof SimpleType st && st.type().type() == TokenType.KW_VAR) {
            model.diagnostics().error("E2031", propDecl.type().pos(), "Properties cannot use 'var'; declare an explicit type.");
            return;
        }
        SemanticType propType = typeResolver.resolve(propDecl.type());
        if (propType.isVoid()) {
            model.diagnostics().error("E2015", propDecl.type().pos(), "Property '" + name + "' cannot have type 'void'.");
            propType = ErrorType.INSTANCE;
        }
        if (isWeak && !isWeakCompatible(propType)) {
            model.diagnostics().error(
                    "E3045",
                    propDecl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        if (owner.resolveField(name).isPresent()
                || owner.resolveProperty(name).isPresent()
                || (owner.isEnum() && owner.resolveEnumVariant(name).isPresent())) {
            model.diagnostics().error(
                    "E2031",
                    namePos,
                    "Property '" + name + "' conflicts with an existing member of the same name in '" + owner.name() + "'."
            );
            return;
        }

        if (propDecl.accessors().isEmpty()) {
            model.diagnostics().error(
                    "E2067",
                    namePos,
                    "Property '" + name + "' must declare at least a 'get' or 'set' accessor."
            );
            return;
        }

        PropertyAccessor getterAst = null;
        PropertyAccessor setterAst = null;
        for (PropertyAccessor acc : propDecl.accessors()) {
            if (acc.isGetter()) {
                if (getterAst != null) {
                    model.diagnostics().error("E2067", acc.pos(), "Duplicate 'get' accessor in property '" + name + "'.");
                } else {
                    getterAst = acc;
                }
            } else {
                if (setterAst != null) {
                    model.diagnostics().error("E2067", acc.pos(), "Duplicate 'set' accessor in property '" + name + "'.");
                } else {
                    setterAst = acc;
                }
            }
        }

        int restrictedAccessorCount = 0;
        if (getterAst != null && hasAnyAccessModifier(getterAst.modifiers())) {
            restrictedAccessorCount++;
        }
        if (setterAst != null && hasAnyAccessModifier(setterAst.modifiers())) {
            restrictedAccessorCount++;
        }
        if (restrictedAccessorCount > 1) {
            model.diagnostics().error(
                    "E2067",
                    namePos,
                    "At most one accessor ('get' or 'set') in property '" + name + "' may specify an access modifier."
            );
        }

        boolean getterAbstract = getterAst != null && !getterAst.hasBody() && (isPropAbstract || (owner.isInterface() && !isStatic));
        boolean setterAbstract = setterAst != null && !setterAst.hasBody() && (isPropAbstract || (owner.isInterface() && !isStatic));

        if (isPropAbstract) {
            if (getterAst != null && getterAst.hasBody()) {
                model.diagnostics().error("E2045", getterAst.pos(), "Abstract property getter for '" + name + "' cannot have a body.");
            }
            if (setterAst != null && setterAst.hasBody()) {
                model.diagnostics().error("E2045", setterAst.pos(), "Abstract property setter for '" + name + "' cannot have a body.");
            }
        }

        boolean hasAutoGetter = getterAst != null && !getterAst.hasBody() && !getterAbstract;
        boolean hasAutoSetter = setterAst != null && !setterAst.hasBody() && !setterAbstract;
        boolean usesField = (getterAst != null && usesContextualField(getterAst))
                || (setterAst != null && usesContextualField(setterAst));
        boolean needsBackingField = hasAutoGetter || hasAutoSetter || usesField;

        if (propDecl.initializer() != null && !needsBackingField) {
            model.diagnostics().error(
                    "E2067",
                    propDecl.initializer().pos(),
                    "Property '" + name + "' cannot have an initializer without a backing field."
            );
        }

        FieldSymbol backingField = null;
        if (needsBackingField) {
            boolean backingDisallowed = false;
            if (owner.isInterface()) {
                model.diagnostics().error(
                        "E2044",
                        namePos,
                        "Interface property '" + name + "' cannot have a backing field."
                );
                backingDisallowed = true;
            } else if (!isStatic && owner.isUnion()) {
                model.diagnostics().error(
                        "E2067",
                        namePos,
                        "Property '" + name + "' in union '" + owner.name()
                                + "' cannot have an instance backing field; use a computed property."
                );
                backingDisallowed = true;
            } else if (!isStatic && owner.isRecord()) {
                model.diagnostics().error(
                        "E2067",
                        namePos,
                        "Property '" + name + "' in record '" + owner.name()
                                + "' cannot have an instance backing field; use a computed property or declare a record component."
                );
                backingDisallowed = true;
            } else if (!isStatic && owner.isEnum()) {
                model.diagnostics().error(
                        "E2067",
                        namePos,
                        "Property '" + name + "' in enum '" + owner.name()
                                + "' cannot have an instance backing field; use a computed property or static property."
                );
                backingDisallowed = true;
            }

            if (!backingDisallowed) {
                EnumSet<TokenType> backingMods = EnumSet.of(TokenType.KW_PRIVATE);
                if (isStatic) backingMods.add(TokenType.KW_STATIC);
                if (isWeak) backingMods.add(TokenType.KW_WEAK);
                if (setterAst == null && hasAutoGetter) {
                    backingMods.add(TokenType.KW_CONST);
                }
                backingField = new FieldSymbol(
                        CompositeSemanticType.PropertyInfo.backingFieldName(name),
                        propType,
                        backingMods,
                        namePos,
                        owner,
                        isStatic
                );
                owner.addField(backingField);
                if (propDecl.initializer() != null) {
                    model.markFieldHasDefault(backingField);
                    if (!isStatic) {
                        owner.markHasInstanceFieldInitializers();
                    }
                }
            }
        }

        Optional<AnnotationUse> propOverrideAnno = findAnnotation(propDecl.annotations(), "Override");
        if (propOverrideAnno.isPresent() && isStatic) {
            model.diagnostics().error(
                    "E2052",
                    propOverrideAnno.get().pos(),
                    "'@Override' cannot be applied to static property '" + name + "'."
            );
        }

        FunctionSymbol getterSym = null;
        if (getterAst != null) {
            Set<TokenType> getMods = computeEffectiveAccessorModifiers(name, "get", effectivePropMods, getterAst, getterAbstract, owner);
            FunctionSymbol.InlineMode getInline = extractInlineMode(getterAst.annotations(), getterAbstract, false, false, "property '" + name + "' getter");
            getterSym = new FunctionSymbol(
                    CompositeSemanticType.PropertyInfo.getterMethodName(name),
                    new FunctionSemanticType(propType, List.of()),
                    List.of(),
                    getMods,
                    getterAst.pos(),
                    !getterAbstract,
                    List.of(),
                    false,
                    getInline
            );
            Optional<AnnotationUse> accOverride = findAnnotation(getterAst.annotations(), "Override").or(() -> propOverrideAnno);
            if (accOverride.isPresent() && !isStatic) {
                overrideMarkedMethods.put(getterSym, accOverride.get().pos());
            }
            if (owner.addMethod(getterSym, isStatic)) {
                model.recordMethodOwner(getterSym, owner, isStatic);
            }
        }

        FunctionSymbol setterSym = null;
        if (setterAst != null) {
            Set<TokenType> setMods = computeEffectiveAccessorModifiers(name, "set", effectivePropMods, setterAst, setterAbstract, owner);
            FunctionSymbol.InlineMode setInline = extractInlineMode(setterAst.annotations(), setterAbstract, false, false, "property '" + name + "' setter");
            setterSym = new FunctionSymbol(
                    CompositeSemanticType.PropertyInfo.setterMethodName(name),
                    new FunctionSemanticType(PrimitiveType.VOID, List.of(propType)),
                    List.of("value"),
                    setMods,
                    setterAst.pos(),
                    !setterAbstract,
                    List.of(),
                    false,
                    setInline
            );
            Optional<AnnotationUse> accOverride = findAnnotation(setterAst.annotations(), "Override").or(() -> propOverrideAnno);
            if (accOverride.isPresent() && !isStatic) {
                overrideMarkedMethods.put(setterSym, accOverride.get().pos());
            }
            if (owner.addMethod(setterSym, isStatic)) {
                model.recordMethodOwner(setterSym, owner, isStatic);
            }
        }

        boolean autoGetOnly = hasAutoGetter && setterAst == null && backingField != null && !isStatic;
        CompositeSemanticType.PropertyInfo propInfo = new CompositeSemanticType.PropertyInfo(
                name, propType, effectivePropMods, namePos, owner, isStatic,
                getterSym, setterSym, backingField, autoGetOnly
        );
        Optional<AnnotationUse> exposeAnno = findAnnotation(propDecl.annotations(), "Expose");
        if (exposeAnno.isPresent()) {
            if (isStatic) {
                model.diagnostics().error("E2066", exposeAnno.get().pos(), "'@Expose' cannot be applied to static property '" + name + "'.");
            } else {
                owner.markExposedProperty(propInfo);
            }
        }
        owner.addProperty(propInfo);
        model.recordPropertyDeclaration(propDecl, propInfo);
        model.bindDocFromAst(propDecl, propInfo);
        recordDeprecatedIfPresent(propInfo, propDecl.annotations());
    }

    private Set<TokenType> computeEffectiveAccessorModifiers(
            String propName,
            String accKind,
            Set<TokenType> propMods,
            PropertyAccessor acc,
            boolean isAbstract,
            CompositeSemanticType owner
    ) {
        Set<TokenType> accMods = acc.modifiers();
        validateMemberAccessModifiers(accMods, acc.pos());
        for (TokenType mod : accMods) {
            if (!ACCESS_MODIFIERS.contains(mod)) {
                model.diagnostics().error(
                        "E2067",
                        acc.pos(),
                        "Modifier '" + mod.lexeme + "' is not allowed on property '" + accKind + "' accessor."
                );
            }
        }

        EnumSet<TokenType> result = propMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(propMods);
        if (hasAnyAccessModifier(accMods)) {
            int propRank = accessLevelRank(propMods);
            int accRank = accessLevelRank(accMods);
            if (accRank > propRank) {
                model.diagnostics().error(
                        "E2067",
                        acc.pos(),
                        "Accessibility of '" + accKind + "' accessor in property '" + propName
                                + "' cannot be less restrictive than the property itself."
                );
            }
            result.removeAll(ACCESS_MODIFIERS);
            for (TokenType mod : accMods) {
                if (ACCESS_MODIFIERS.contains(mod)) {
                    result.add(mod);
                }
            }
        }

        if (isAbstract) {
            result.add(TokenType.KW_ABSTRACT);
            if (result.contains(TokenType.KW_PRIVATE)) {
                model.diagnostics().error(
                        "E2047",
                        acc.pos(),
                        "Abstract property '" + accKind + "' accessor in '" + propName + "' cannot be 'private'."
                );
            }
        } else {
            result.remove(TokenType.KW_ABSTRACT);
        }

        if (owner.isInterface() && (result.contains(TokenType.KW_PROTECTED) || result.contains(TokenType.KW_FAMILY))) {
            model.diagnostics().error(
                    "E2047",
                    acc.pos(),
                    "Interface property '" + accKind + "' accessor in '" + propName + "' cannot be 'protected' or 'family'."
            );
        }
        return result;
    }

    private static boolean usesContextualField(PropertyAccessor acc) {
        if (acc.expressionBody() != null) {
            return exprUsesContextualField(acc.expressionBody());
        }
        if (acc.blockBody() != null) {
            return stmtUsesContextualField(acc.blockBody(), false);
        }
        return false;
    }

    private static boolean stmtUsesContextualField(Statement stmt, boolean shadowed) {
        if (stmt == null || shadowed) {
            return false;
        }
        return switch (stmt) {
            case SafetyBlockStatement sb -> stmtUsesContextualField(sb.body(), shadowed);
            case DeferStatement d -> stmtUsesContextualField(d.body(), shadowed);
            case SynchronizedStatement s -> exprUsesContextualField(s.lockExpression()) || stmtUsesContextualField(s.body(), shadowed);
            case BlockStatement b -> {
                boolean localShadow = false;
                for (Statement s : b.statements()) {
                    if (s instanceof VariableDeclarationStatement vd) {
                        for (VariableDeclarator d : vd.declarators()) {
                            if (d.initializer() != null && exprUsesContextualField(d.initializer())) {
                                yield true;
                            }
                            if ("field".equals(d.name().lexeme())) {
                                localShadow = true;
                            }
                        }
                        if (localShadow) {
                            yield false;
                        }
                    } else if (stmtUsesContextualField(s, false)) {
                        yield true;
                    }
                }
                yield false;
            }
            case VariableDeclarationStatement vd -> {
                for (VariableDeclarator d : vd.declarators()) {
                    if (d.initializer() != null && exprUsesContextualField(d.initializer())) {
                        yield true;
                    }
                }
                yield false;
            }
            case ExpressionStatement es -> exprUsesContextualField(es.expression());
            case ReturnStatement rs -> exprUsesContextualField(rs.value());
            case YieldStatement ys -> exprUsesContextualField(ys.expression());
            case IfStatement is -> exprUsesContextualField(is.condition())
                    || stmtUsesContextualField(is.thenBranch(), false)
                    || stmtUsesContextualField(is.elseBranch(), false);
            case WhileStatement ws -> exprUsesContextualField(ws.condition())
                    || stmtUsesContextualField(ws.body(), false)
                    || stmtUsesContextualField(ws.elseBody(), false);
            case DoWhileStatement dws -> stmtUsesContextualField(dws.body(), false)
                    || exprUsesContextualField(dws.condition());
            case ForStatement fs -> {
                boolean forShadow = false;
                if (fs.initializer() instanceof VariableDeclarationStatement vd) {
                    for (VariableDeclarator d : vd.declarators()) {
                        if (d.initializer() != null && exprUsesContextualField(d.initializer())) {
                            yield true;
                        }
                        if ("field".equals(d.name().lexeme())) {
                            forShadow = true;
                        }
                    }
                } else if (stmtUsesContextualField(fs.initializer(), false)) {
                    yield true;
                }
                if (forShadow) {
                    yield false;
                }
                if (exprUsesContextualField(fs.condition())) {
                    yield true;
                }
                for (Expression upd : fs.updates()) {
                    if (exprUsesContextualField(upd)) {
                        yield true;
                    }
                }
                yield stmtUsesContextualField(fs.body(), false);
            }
            case ForEachStatement fe -> {
                if (exprUsesContextualField(fe.iterable())) {
                    yield true;
                }
                boolean feShadow = (fe.hasIndex() && "field".equals(fe.indexDeclarator().name().lexeme()))
                        || "field".equals(fe.elementDeclarator().name().lexeme());
                yield !feShadow && stmtUsesContextualField(fe.body(), false);
            }
            case SwitchStatement ss -> {
                if (exprUsesContextualField(ss.condition())) {
                    yield true;
                }
                for (SwitchCase c : ss.cases()) {
                    for (Expression ce : c.expressions()) {
                        if (exprUsesContextualField(ce)) {
                            yield true;
                        }
                    }
                    if (c.hasGuard() && exprUsesContextualField(c.guard())) {
                        yield true;
                    }
                    boolean caseShadow = false;
                    for (Statement cs : c.statements()) {
                        if (cs instanceof VariableDeclarationStatement vd) {
                            for (VariableDeclarator d : vd.declarators()) {
                                if (d.initializer() != null && exprUsesContextualField(d.initializer())) {
                                    yield true;
                                }
                                if ("field".equals(d.name().lexeme())) {
                                    caseShadow = true;
                                }
                            }
                            if (caseShadow) {
                                break;
                            }
                        } else if (stmtUsesContextualField(cs, false)) {
                            yield true;
                        }
                    }
                }
                yield false;
            }
            case LabeledStatement ls -> stmtUsesContextualField(ls.statement(), false);
            default -> false;
        };
    }

    private static boolean exprUsesContextualField(Expression expr) {
        if (expr == null) {
            return false;
        }
        return switch (expr) {
            case IdentifierExpression id -> "field".equals(id.token().lexeme());
            case UnaryExpression u -> exprUsesContextualField(u.operand());
            case BinaryExpression b -> exprUsesContextualField(b.left()) || exprUsesContextualField(b.right());
            case AssignmentExpression a -> exprUsesContextualField(a.target()) || exprUsesContextualField(a.value());
            case TernaryExpression t -> exprUsesContextualField(t.condition())
                    || exprUsesContextualField(t.thenBranch()) || exprUsesContextualField(t.elseBranch());
            case MemberAccessExpression m -> exprUsesContextualField(m.object());
            case CallExpression c -> {
                if (exprUsesContextualField(c.callee())) {
                    yield true;
                }
                for (Expression arg : c.arguments()) {
                    if (exprUsesContextualField(arg)) {
                        yield true;
                    }
                }
                yield false;
            }
            case IndexExpression i -> exprUsesContextualField(i.target()) || i.indices().stream().anyMatch(DeclarationCollector::exprUsesContextualField);
            case SliceExpression s -> exprUsesContextualField(s.target())
                    || exprUsesContextualField(s.start()) || exprUsesContextualField(s.end());
            case NullAssertionExpression na -> exprUsesContextualField(na.expression());
            case PipelineExpression p -> exprUsesContextualField(p.left()) || exprUsesContextualField(p.right());
            case CastExpression c -> exprUsesContextualField(c.expression());
            case SizeofExpression sz -> sz.targetExpression() != null
                    ? exprUsesContextualField(sz.targetExpression())
                    : (sz.targetType() instanceof SimpleType st && !st.isQualified() && "field".equals(st.type().lexeme()));
            case TypeCheckExpression tc -> exprUsesContextualField(tc.expression());
            case AsBindingExpression ab -> exprUsesContextualField(ab.expression());
            case NewObjectExpression no -> {
                for (Expression arg : no.arguments()) {
                    if (exprUsesContextualField(arg)) {
                        yield true;
                    }
                }
                yield false;
            }
            case NewBraceExpression nb -> exprUsesContextualField(nb.initializer());
            case NewValueExpression nv -> exprUsesContextualField(nv.value());
            case NewArrayExpression na -> na.dimensions().stream().anyMatch(DeclarationCollector::exprUsesContextualField);
            case StackArrayAllocationExpression sa -> exprUsesContextualField(sa.size());
            case StringInterpolationExpression si -> {
                for (Expression part : si.expressions()) {
                    if (exprUsesContextualField(part)) {
                        yield true;
                    }
                }
                yield false;
            }
            case BlockExpression be -> stmtUsesContextualField(new BlockStatement(be.pos(), be.statements()), false);
            case SafetyBlockExpression sbe -> stmtUsesContextualField(new BlockStatement(sbe.pos(), sbe.statements()), false);
            case LambdaExpression le -> le.isBlockBody()
                    ? stmtUsesContextualField(le.blockBody(), false)
                    : exprUsesContextualField(le.expressionBody());
            case AwaitExpression aw -> exprUsesContextualField(aw.operand());
            case AsyncBlockExpression ab -> stmtUsesContextualField(ab.body(), false);
            case SwapExpression sw -> exprUsesContextualField(sw.executor())
                    || (sw.isArrowExpression()
                    ? exprUsesContextualField(sw.arrowExpression())
                    : stmtUsesContextualField(sw.body(), false));
            default -> false;
        };
    }

    private void collectCompositeField(CompositeSemanticType owner, VariableDeclarationStatement decl) {
        Set<TokenType> modifiers = decl.modifiers();
        validateMemberAccessModifiers(modifiers, decl.pos());

        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);

        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_ABSTRACT)) {
            model.diagnostics().error("E2031", decl.pos(), "Fields cannot be declared 'extern' or 'abstract'.");
        }
        if (modifiers.contains(TokenType.KW_VOLATILE)) {
            if (isConst) {
                model.diagnostics().error("E2031", decl.pos(), "Field cannot be declared both 'const' and 'volatile'.");
            }
            if (!isStatic && owner.isPacked()) {
                model.diagnostics().error("E2031", decl.pos(), "'volatile' instance field cannot be declared inside a 'pack' type.");
            }
        }
        if (modifiers.contains(TokenType.KW_SEALED) || modifiers.contains(TokenType.KW_NONSEALED)) {
            model.diagnostics().error("E2030", decl.pos(), "Modifier 'sealed'/'nonsealed' is only allowed on 'class' or 'interface' declarations.");
        }
        if (modifiers.contains(TokenType.KW_DEFAULT)) {
            model.diagnostics().error("E2068", decl.pos(), "'default' modifier is only allowed on instance methods of an interface.");
        }

        if (owner.isInterface()) {
            if (!isStatic) {
                model.diagnostics().error(
                        "E2044",
                        decl.pos(),
                        "Interface '" + owner.name() + "' cannot declare non-static instance fields."
                );
                return;
            }
            if (!isConst) {
                model.diagnostics().error(
                        "E2044",
                        decl.pos(),
                        "Static fields in interface '" + owner.name() + "' must be 'const'."
                );
            }
        }

        if (isVarType(decl)) {
            model.diagnostics().error("E2031", decl.type().pos(), "Fields cannot use 'var'; declare an explicit type.");
            return;
        }

        SemanticType fieldType = typeResolver.resolve(decl.type());
        if (fieldType.isVoid()) {
            model.diagnostics().error("E2015", decl.type().pos(), "Field cannot have type 'void'.");
            fieldType = ErrorType.INSTANCE;
        }
        if (isWeak && !isWeakCompatible(fieldType)) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        boolean isRecordComponent = owner.isRecord() && !isStatic;
        boolean isEnumInstanceField = owner.isEnum() && !isStatic;
        Set<TokenType> effectiveFieldMods = modifiers;
        Set<TokenType> recordAccessorMods = Set.of(TokenType.KW_PUBLIC);
        if (isEnumInstanceField) {
            EnumSet<TokenType> enumMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            enumMods.add(TokenType.KW_CONST);
            effectiveFieldMods = enumMods;
        }
        if (isRecordComponent) {
            EnumSet<TokenType> accMods = EnumSet.noneOf(TokenType.class);
            for (TokenType mod : modifiers) {
                if (ACCESS_MODIFIERS.contains(mod)) {
                    accMods.add(mod);
                }
            }
            if (accMods.isEmpty()) {
                accMods.add(TokenType.KW_PUBLIC);
            }
            recordAccessorMods = accMods;

            EnumSet<TokenType> backingMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            backingMods.removeAll(ACCESS_MODIFIERS);
            backingMods.add(TokenType.KW_PRIVATE);
            backingMods.add(TokenType.KW_CONST);
            effectiveFieldMods = backingMods;
        }

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (isRecordComponent && ("equals".equals(name.lexeme())
                    || "hashCode".equals(name.lexeme()) || "toString".equals(name.lexeme()))) {
                model.diagnostics().error(
                        "E2061",
                        name.pos(),
                        "Record component cannot be named '" + name.lexeme() + "'."
                );
            }
            if (isConst && isStatic && declarator.initializer() == null) {
                model.diagnostics().error("E2017", name.pos(), "Static constant field '" + name.lexeme() + "' must be initialized.");
            }
            if (owner.isEnum() && owner.resolveEnumVariant(name.lexeme()).isPresent()) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' conflicts with enum variant of the same name in '" + owner.name() + "'."
                );
                continue;
            }
            if (owner.resolveProperty(name.lexeme()).isPresent()) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' conflicts with property of the same name in '" + owner.name() + "'."
                );
                continue;
            }
            FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, effectiveFieldMods, name.pos(), owner, isStatic);
            if (!owner.addField(field)) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' is already declared in '" + owner.name() + "'."
                );
            } else {
                model.recordFieldDeclaration(declarator, field);
                model.bindDocFromAst(decl, field);
                recordDeprecatedIfPresent(field, decl.annotations());
                if (isRecordComponent) {
                    owner.setRecordComponentAccessorModifiers(field, recordAccessorMods);
                }
                Optional<AnnotationUse> exposeAnno = findAnnotation(decl.annotations(), "Expose");
                if (exposeAnno.isPresent()) {
                    if (isStatic) {
                        model.diagnostics().error("E2066", exposeAnno.get().pos(), "'@Expose' cannot be applied to static field '" + name.lexeme() + "'.");
                    } else {
                        owner.markExposedField(field);
                    }
                }
                if (declarator.initializer() != null) {
                    model.markFieldHasDefault(field);
                }
            }
            if (!isStatic && declarator.initializer() != null) {
                owner.markHasInstanceFieldInitializers();
            }
        }
    }

    private void collectCompositeConstructor(CompositeSemanticType owner, ConstructorDeclarationStatement ctor) {
        if (owner.isInterface()) {
            model.diagnostics().error(
                    "E2043",
                    ctor.pos(),
                    "Interface '" + owner.name() + "' cannot declare constructors."
            );
            return;
        }

        Set<TokenType> modifiers = ctor.modifiers();
        validateMemberAccessModifiers(modifiers, ctor.pos());

        if (modifiers.contains(TokenType.KW_STATIC) || modifiers.contains(TokenType.KW_EXTERN)
                || modifiers.contains(TokenType.KW_ABSTRACT) || modifiers.contains(TokenType.KW_SYNCHRONIZED) || modifiers.contains(TokenType.KW_ASYNC)) {
            model.diagnostics().error("E2032", ctor.pos(), "Constructors cannot be 'static', 'extern', 'abstract', or 'synchronized'.");
        }
        if (modifiers.contains(TokenType.KW_DEFAULT)) {
            model.diagnostics().error("E2068", ctor.pos(), "'default' modifier is only allowed on instance methods of an interface.");
        }

        Set<TokenType> effectiveCtorMods = modifiers;
        if (owner.isEnum()) {
            if (modifiers.contains(TokenType.KW_PUBLIC) || modifiers.contains(TokenType.KW_PROTECTED)
                    || modifiers.contains(TokenType.KW_FAMILY) || modifiers.contains(TokenType.KW_INTERNAL)) {
                model.diagnostics().error(
                        "E2032",
                        ctor.pos(),
                        "Constructors in enum '" + owner.name() + "' cannot have public/protected/family/internal visibility; they are implicitly private."
                );
            }
            EnumSet<TokenType> privMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            privMods.removeAll(ACCESS_MODIFIERS);
            privMods.add(TokenType.KW_PRIVATE);
            effectiveCtorMods = privMods;
        }

        ResolvedParams resolved = resolveParameters(owner.name(), ctor.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(PrimitiveType.VOID, resolved.types(), resolved.variadic());
        List<CompositeSemanticType> thrownTypes = resolveThrownTypes(ctor.thrownTypes());
        FunctionSymbol.InlineMode ctorInline = extractInlineMode(ctor.annotations(), false, false, false, "constructor '" + owner.name() + "'");
        FunctionSymbol symbol = new FunctionSymbol(
                owner.name(),
                signature,
                resolved.names(),
                effectiveCtorMods,
                ctor.name().pos(),
                true,
                thrownTypes,
                false,
                ctorInline
        );

        if (!owner.addConstructor(symbol)) {
            model.diagnostics().error(
                    "E2032",
                    ctor.name().pos(),
                    "Duplicate constructor '" + owner.name() + "' with the same parameter types."
            );
            return;
        }

        model.recordSymbol(ctor, symbol);
        model.bindDocFromAst(ctor, symbol);
        model.recordConstructorOwner(symbol, owner);
        recordDeprecatedIfPresent(symbol, ctor.annotations());
    }

    private void collectCompositeMethod(CompositeSemanticType owner, FunctionDeclarationStatement method) {
        Set<TokenType> rawMods = method.modifiers();
        validateMemberAccessModifiers(rawMods, method.name().pos());

        String name = method.name().lexeme();
        Position namePos = method.name().pos();
        boolean isStatic = rawMods.contains(TokenType.KW_STATIC);
        boolean hasBody = method.body() != null;

        WildcardDesugarer.Result desugared = WildcardDesugarer.desugar(method);
        if (!desugared.allTypeParameters().isEmpty()) {
            validateTypeParameterDeclarations(desugared.allTypeParameters(), owner.name() + "." + name);
            if (rawMods.contains(TokenType.KW_EXTERN)) {
                model.diagnostics().error("E2002", namePos, "Methods inside '" + owner.name() + "' cannot be 'extern'.");
            }
            if (rawMods.contains(TokenType.KW_ABSTRACT) || !hasBody) {
                model.diagnostics().error(
                        "E1018",
                        namePos,
                        "Generic method '" + name + "' in '" + owner.name() + "' must have a concrete body (cannot be abstract)."
                );
            }
            Set<TokenType> effectiveMods = rawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawMods);
            if (owner.isInterface() && !hasAnyAccessModifier(effectiveMods)) {
                effectiveMods.add(TokenType.KW_PUBLIC);
            }
            SemanticModel methodDeclaringModel = model.activeTemplateContext() != null
                    ? model.activeTemplateContext()
                    : model;
            GenericFunctionTemplate tpl = new GenericFunctionTemplate(
                    name,
                    effectiveMods,
                    namePos,
                    desugared.allTypeParameters(),
                    desugared.explicitTypeParamCount(),
                    desugared.rewrittenAst(),
                    owner,
                    isStatic,
                    owner.ownerModule(),
                    methodDeclaringModel,
                    typeResolver.typeBindings()
            );
            model.bindDocFromAst(method, tpl);
            owner.addGenericMethod(tpl);
            return;
        }

        Set<TokenType> effectiveMods = rawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawMods);
        boolean isDefault = effectiveMods.contains(TokenType.KW_DEFAULT);
        if (effectiveMods.contains(TokenType.KW_SYNCHRONIZED)) {
            if (effectiveMods.contains(TokenType.KW_ABSTRACT) || !hasBody) {
                model.diagnostics().error("E2032", namePos, "Abstract or bodyless method '" + name + "' cannot be 'synchronized'.");
            } else if (!isStatic && owner.isValueType()) {
                model.diagnostics().error("E2032", namePos,
                        "Instance method '" + name + "' on value type '" + owner.name()
                                + "' cannot be 'synchronized' (only 'static' methods or reference types support method synchronization).");
            }
        }
        if (isDefault) {
            if (!owner.isInterface()) {
                model.diagnostics().error("E2068", namePos, "'default' modifier is only allowed on instance methods of an interface.");
            } else if (isStatic || effectiveMods.contains(TokenType.KW_ABSTRACT) || effectiveMods.contains(TokenType.KW_PRIVATE)) {
                model.diagnostics().error("E2068", namePos, "'default' interface method '" + name + "' cannot be 'static', 'abstract', or 'private'.");
            }
        }
        if (owner.isInterface()) {
            if (!hasAnyAccessModifier(effectiveMods)) {
                effectiveMods.add(TokenType.KW_PUBLIC);
            }
            if (!hasBody && !isStatic && !isDefault) {
                effectiveMods.add(TokenType.KW_ABSTRACT);
            }
            if (effectiveMods.contains(TokenType.KW_PROTECTED) || effectiveMods.contains(TokenType.KW_FAMILY)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Interface method '" + name + "' cannot be 'protected' or 'family'."
                );
            }
        }

        boolean isAbstract = effectiveMods.contains(TokenType.KW_ABSTRACT);
        boolean isBodylessDefault = owner.isInterface() && isDefault && !hasBody && !isStatic && !isAbstract;

        if (effectiveMods.contains(TokenType.KW_EXTERN)) {
            model.diagnostics().error("E2002", namePos, "Methods inside '" + owner.name() + "' cannot be 'extern'.");
        }

        if (isAbstract) {
            if (!owner.isAbstract() && !owner.isEnum()) {
                model.diagnostics().error(
                        "E2046",
                        namePos,
                        "Abstract method '" + name + "' can only be declared in an abstract class, interface, or enum."
                );
            }
            if (hasBody) {
                model.diagnostics().error(
                        "E2045",
                        namePos,
                        "Abstract method '" + name + "' in '" + owner.name() + "' cannot have a body."
                );
            }
            if (isStatic || effectiveMods.contains(TokenType.KW_PRIVATE)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Abstract method '" + name + "' cannot be 'static' or 'private'."
                );
            }
        } else if (!hasBody && !isBodylessDefault) {
            model.diagnostics().error("E2005", namePos, "Method '" + name + "' in '" + owner.name() + "' must have a body.");
        }

        boolean isAsync = effectiveMods.contains(TokenType.KW_ASYNC);
        if (isAsync) {
            if (isAbstract || !hasBody) {
                model.diagnostics().error("E2032", namePos, "Abstract or bodyless method '" + name + "' cannot be 'async'.");
            }
            if (effectiveMods.contains(TokenType.KW_SYNCHRONIZED)) {
                model.diagnostics().error("E2032", namePos, "Method '" + name + "' cannot be both 'async' and 'synchronized'.");
            }
        }
        SemanticType logicalReturnType = typeResolver.resolve(method.returnType());
        SemanticType returnType = logicalReturnType;
        SemanticModel.AsyncCallableInfo asyncMethodInfo = null;
        if (isAsync && !logicalReturnType.isError()) {
            SemanticType elemType = logicalReturnType.isVoid() ? BuiltinTypes.UNIT : logicalReturnType;
            SemanticType prom = model.genericInstantiator().instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), method.returnType().pos());
            SemanticType poll = model.genericInstantiator().instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), method.returnType().pos());
            if (prom instanceof CompositeSemanticType promComp && poll instanceof CompositeSemanticType pollComp) {
                returnType = promComp;
                asyncMethodInfo = new SemanticModel.AsyncCallableInfo(logicalReturnType, elemType, promComp, pollComp);
            } else {
                returnType = ErrorType.INSTANCE;
            }
        }
        if (isBodylessDefault && !isAllowedBodylessDefaultReturnType(returnType)) {
            model.diagnostics().error(
                    "E2069",
                    method.returnType().pos(),
                    "Bodyless 'default' interface method '" + name + "' cannot have value return type '"
                            + returnType.displayName() + "'; provide an explicit body."
            );
        }
        ResolvedParams resolved = resolveParameters(name, method.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());
        if (owner.isEnum() && isFinalEnumBuiltIn(owner, name, signature, isStatic)) {
            model.diagnostics().error(
                    "E2064",
                    namePos,
                    "Built-in enum method '" + name + "' cannot be overridden; only 'toString()' is overridable."
            );
            return;
        }
        if (owner.isEnum() && !isStatic && "toString".equals(name) && !signature.variadic()
                && signature.parameterTypes().isEmpty() && !returnType.isError()
                && returnType != StringSemanticType.INSTANCE) {
            model.diagnostics().error(
                    "E2049",
                    namePos,
                    "Overridden 'toString()' in enum '" + owner.name() + "' must return 'string'."
            );
        }
        Optional<AnnotationUse> unsafeCallAnno = findAnnotation(method.annotations(), "UnsafeCall");
        boolean isUnsafeCall = unsafeCallAnno.isPresent();
        if (isUnsafeCall && isAbstract) {
            if (owner.isInterface()) {
                model.diagnostics().error(
                        "E2067",
                        unsafeCallAnno.get().pos(),
                        "Interface method '" + owner.name() + "." + name
                                + "' cannot be annotated with '@UnsafeCall' unless it is a 'default' method; only implementations may declare '@UnsafeCall'."
                );
            } else {
                model.diagnostics().error(
                        "E2067",
                        unsafeCallAnno.get().pos(),
                        "Abstract method '" + owner.name() + "." + name + "' cannot be annotated with '@UnsafeCall'."
                );
            }
            return;
        }
        if (isUnsafeCall && owner.isInterface() && !isStatic && !isDefault) {
            model.diagnostics().error(
                    "E2067",
                    unsafeCallAnno.get().pos(),
                    "Interface method '" + owner.name() + "." + name
                            + "' cannot be annotated with '@UnsafeCall' unless it is declared 'default'."
            );
            return;
        }
        List<CompositeSemanticType> thrownTypes = resolveThrownTypes(method.thrownTypes());
        FunctionSymbol.InlineMode methInline = extractInlineMode(method.annotations(), !hasBody, false, false, "method '" + owner.name() + "." + name + "'");
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                resolved.names(),
                effectiveMods,
                namePos,
                hasBody || isBodylessDefault,
                thrownTypes,
                isUnsafeCall,
                methInline
        );

        Optional<AnnotationUse> overrideAnno = findAnnotation(method.annotations(), "Override");
        if (overrideAnno.isPresent()) {
            if (isStatic) {
                model.diagnostics().error(
                        "E2052",
                        overrideAnno.get().pos(),
                        "'@Override' cannot be applied to static method '" + name + "'."
                );
            } else if (!isUnsafeCall) {
                overrideMarkedMethods.put(symbol, overrideAnno.get().pos());
            }
        }

        if (!owner.addMethod(symbol, isStatic)) {
            if (isUnsafeCall) {
                model.diagnostics().error(
                        "E2070",
                        namePos,
                        "Duplicate '@UnsafeCall' method '" + name + "' with signature '" + signature.displayName()
                                + "' in '" + owner.name() + "'."
                );
            } else {
                model.diagnostics().error(
                        "E2010",
                        namePos,
                        "Method '" + name + "' with signature '" + signature.displayName()
                                + "' is already declared in '" + owner.name() + "'."
                );
            }
            return;
        }

        Optional<AnnotationUse> exposeAnno = findAnnotation(method.annotations(), "Expose");
        if (exposeAnno.isPresent()) {
            if (isStatic) {
                model.diagnostics().error("E2066", exposeAnno.get().pos(), "'@Expose' cannot be applied to static method '" + name + "'.");
            } else {
                owner.markExposedMethod(symbol);
            }
        }
        model.recordSymbol(method, symbol);
        if (asyncMethodInfo != null) {
            model.recordAsyncCallable(symbol, asyncMethodInfo);
        }
        model.bindDocFromAst(method, symbol);
        model.recordMethodOwner(symbol, owner, isStatic);
        recordDeprecatedIfPresent(symbol, method.annotations());
    }

    // ==================== Passo 2.5: Override & Abstract Contract Checks ====================

    private void validateTypeContracts(Statement declNode) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();
        if (owner.isAnnotation()) {
            return;
        }

        // 1. Checa cada método de instância declarado contra métodos herdados (retorno, visibilidade, @Override).
        for (FunctionSymbol method : owner.allDeclaredInstanceMethods()) {
            List<FunctionSymbol> inheritedMatches = owner.findAllInheritedInstanceMethods(method);
            Position overrideAnnoPos = overrideMarkedMethods.get(method);

            if (inheritedMatches.isEmpty()) {
                boolean overridesRecordComponent = owner.isRecord()
                        && !method.isVariadic()
                        && method.signature().parameterTypes().isEmpty()
                        && owner.resolveField(method.name()).filter(f -> !f.isStatic()).isPresent();
                if (overrideAnnoPos != null && !isBuiltInObjectMethod(owner, method) && !overridesRecordComponent) {
                    model.diagnostics().error(
                            "E2052",
                            overrideAnnoPos,
                            "Method '" + method.name() + "' in '" + owner.name()
                                    + "' is marked '@Override' but does not override any superclass or interface method."
                    );
                }
            } else {
                for (FunctionSymbol base : inheritedMatches) {
                    if (base.modifiers().contains(TokenType.KW_PRIVATE)) {
                        continue;
                    }
                    if (!TypeCompatibility.isCovariantReturnCompatible(
                            method.signature().returnType(),
                            base.signature().returnType()
                    )) {
                        model.diagnostics().error(
                                "E2049",
                                method.declarationPos(),
                                "Method '" + method.name() + "' in '" + owner.name()
                                        + "' has incompatible return type '" + method.signature().returnType().displayName()
                                        + "' (expected '" + base.signature().returnType().displayName() + "' or subtype)."
                        );
                    }
                    if (accessLevelRank(method.modifiers()) < accessLevelRank(base.modifiers())) {
                        model.diagnostics().error(
                                "E2050",
                                method.declarationPos(),
                                "Method '" + method.name() + "' in '" + owner.name()
                                        + "' cannot reduce the visibility of inherited method '" + base.name() + "'."
                        );
                    }
                }
            }

            // Conflito com método estático herdado de mesma assinatura.
            if (owner.superClass().isPresent()) {
                for (FunctionSymbol staticBase : owner.superClass().get().resolveStaticMethodsInHierarchy(method.name())) {
                    if (staticBase.hasSameParameterSignature(method)) {
                        model.diagnostics().error(
                                "E2051",
                                method.declarationPos(),
                                "Instance method '" + method.name() + "' in '" + owner.name()
                                        + "' cannot override static method with the same signature."
                        );
                    }
                }
            }
        }

        // 2. Checa se método estático tenta ocultar método de instância herdado com mesma assinatura.
        if (owner.superClass().isPresent()) {
            for (FunctionSymbol staticMethod : owner.allDeclaredStaticMethods()) {
                for (FunctionSymbol instBase : owner.superClass().get().resolveInstanceMethodsInHierarchy(staticMethod.name())) {
                    if (!instBase.modifiers().contains(TokenType.KW_PRIVATE)
                            && instBase.hasSameParameterSignature(staticMethod)) {
                        model.diagnostics().error(
                                "E2051",
                                staticMethod.declarationPos(),
                                "Static method '" + staticMethod.name() + "' in '" + owner.name()
                                        + "' cannot hide instance method with the same signature."
                        );
                    }
                }
            }
        }

        // 3. Valida conflitos entre métodos default de interfaces não relacionadas (E2058).
        List<FunctionSymbol> conflictedInterfaceSignatures = new ArrayList<>();
        Map<String, List<FunctionSymbol>> allIfaceMethods = new LinkedHashMap<>();
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) {
                    addUniqueSignature(allIfaceMethods, m);
                }
            }
        }
        for (List<FunctionSymbol> group : allIfaceMethods.values()) {
            for (FunctionSymbol sig : group) {
                if (owner.declaresOwnNonPrivateInstanceMethod(sig) || owner.hasConcreteClassOrValueMethod(sig)) {
                    continue;
                }
                List<CompositeSemanticType.InterfaceMethodCandidate> maxSpecific =
                        owner.findMaximallySpecificInterfaceMethods(sig);
                if (maxSpecific.size() > 1) {
                    boolean hasConcreteDefault = maxSpecific.stream()
                            .anyMatch(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT));
                    if (hasConcreteDefault) {
                        conflictedInterfaceSignatures.add(sig);
                        String ifaceNames = String.join(
                                ", ",
                                maxSpecific.stream().map(c -> "'" + c.declaringInterface().name() + "'").toList()
                        );
                        model.diagnostics().error(
                                "E2058",
                                owner.declarationPos(),
                                "Type '" + owner.name() + "' inherits conflicting interface methods for '"
                                        + sig.name() + "(" + formatParamTypes(sig.signature())
                                        + ")' from unrelated interfaces " + ifaceNames
                                        + "; override the method explicitly to resolve the ambiguity."
                        );
                    }
                }
            }
        }

        // 4. Se o tipo for concreto (não abstract e não interface), todos os métodos abstratos devem ser implementados.
        if (!owner.isAbstract()) {
            Map<String, List<FunctionSymbol>> requiredAbstracts = new LinkedHashMap<>();
            if (owner.isEnum()) {
                for (FunctionSymbol m : owner.allDeclaredInstanceMethods()) {
                    if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                        addUniqueSignature(requiredAbstracts, m);
                    }
                }
            }
            collectInheritedAbstractMethods(owner, requiredAbstracts);

            for (List<FunctionSymbol> group : requiredAbstracts.values()) {
                for (FunctionSymbol abstractReq : group) {
                    boolean alreadyConflicted = conflictedInterfaceSignatures.stream()
                            .anyMatch(c -> c.name().equals(abstractReq.name()) && c.hasSameParameterSignature(abstractReq));
                    if (alreadyConflicted) {
                        continue;
                    }
                    boolean implementedAtTypeLevel = false;
                    for (FunctionSymbol candidate : owner.resolveInstanceMethodsInHierarchy(abstractReq.name())) {
                        if (candidate.hasSameParameterSignature(abstractReq)
                                && !candidate.modifiers().contains(TokenType.KW_ABSTRACT)) {
                            implementedAtTypeLevel = true;
                            break;
                        }
                    }
                    if (implementedAtTypeLevel) {
                        continue;
                    }
                    if (owner.isEnum() && !owner.enumVariants().isEmpty()) {
                        for (CompositeSemanticType.EnumVariantInfo variant : owner.enumVariants()) {
                            if (variant.findMethodOverride(abstractReq).isEmpty()) {
                                model.diagnostics().error(
                                        "E2048",
                                        variant.declarationPos(),
                                        "Enum variant '" + variant.name() + "' of '" + owner.name()
                                                + "' must implement abstract method '"
                                                + abstractReq.name() + "(" + formatParamTypes(abstractReq.signature()) + ")'."
                                );
                            }
                        }
                    } else {
                        model.diagnostics().error(
                                "E2048",
                                owner.declarationPos(),
                                "Concrete type '" + owner.name() + "' must implement abstract method '"
                                        + abstractReq.name() + "(" + formatParamTypes(abstractReq.signature()) + ")'."
                        );
                    }
                }
            }
        }

        // 5. Valida unicidade de '@Expose' por tipo de atributo dentro do mesmo tipo (E2066).
        validateUniqueExposeAnnotations(owner);

        // 6. Valida que todo método '@UnsafeCall' possui irmão seguro com mesma assinatura, retorno e visibilidade.
        validateTypeUnsafeCallSiblings(owner);
    }

    private void validateTypeUnsafeCallSiblings(CompositeSemanticType owner) {
        validateUnsafeMethodList(owner, owner.allDeclaredUnsafeInstanceMethods(), false);
        validateUnsafeMethodList(owner, owner.allDeclaredUnsafeStaticMethods(), true);
    }

    private void validateUnsafeMethodList(
            CompositeSemanticType owner,
            List<FunctionSymbol> unsafeMethods,
            boolean isStatic
    ) {
        for (FunctionSymbol um : unsafeMethods) {
            List<FunctionSymbol> safeList = isStatic
                    ? owner.resolveStaticMethods(um.name())
                    : owner.resolveInstanceMethods(um.name());
            FunctionSymbol sibling = null;
            for (FunctionSymbol cand : safeList) {
                if (cand.hasSameParameterSignature(um)) {
                    sibling = cand;
                    break;
                }
            }
            if (sibling == null) {
                model.diagnostics().error(
                        "E2068",
                        um.declarationPos(),
                        "Method '" + owner.name() + "." + um.name() + "' annotated with '@UnsafeCall' requires a matching safe sibling with the exact same signature in '" + owner.name() + "'."
                );
                continue;
            }
            if (!um.signature().returnType().isError() && !sibling.signature().returnType().isError()
                    && !um.signature().returnType().equals(sibling.signature().returnType())) {
                model.diagnostics().error(
                        "E2068",
                        um.declarationPos(),
                        "Method '" + owner.name() + "." + um.name() + "' annotated with '@UnsafeCall' must have the same return type '"
                                + sibling.signature().returnType().displayName() + "' as its safe sibling (got '"
                                + um.signature().returnType().displayName() + "')."
                );
            }
            if (accessLevelRank(um.modifiers()) != accessLevelRank(sibling.modifiers())) {
                model.diagnostics().error(
                        "E2069",
                        um.declarationPos(),
                        "Method '" + owner.name() + "." + um.name() + "' annotated with '@UnsafeCall' must have the same visibility as its safe sibling."
                );
            }
        }
    }

    private void validateTopLevelUnsafeCallSiblings() {
        for (FunctionSymbol um : model.moduleScope().localUnsafeFunctions()) {
            List<FunctionSymbol> safeList = model.moduleScope().resolveLocalFunctions(um.name());
            FunctionSymbol sibling = null;
            for (FunctionSymbol cand : safeList) {
                if (cand.hasSameParameterSignature(um)) {
                    sibling = cand;
                    break;
                }
            }
            if (sibling == null) {
                model.diagnostics().error(
                        "E2068",
                        um.declarationPos(),
                        "Function '" + um.name() + "' annotated with '@UnsafeCall' requires a matching safe sibling with the exact same signature."
                );
                continue;
            }
            if (!um.signature().returnType().isError() && !sibling.signature().returnType().isError()
                    && !um.signature().returnType().equals(sibling.signature().returnType())) {
                model.diagnostics().error(
                        "E2068",
                        um.declarationPos(),
                        "Function '" + um.name() + "' annotated with '@UnsafeCall' must have the same return type '"
                                + sibling.signature().returnType().displayName() + "' as its safe sibling (got '"
                                + um.signature().returnType().displayName() + "')."
                );
            }
            if (accessLevelRank(um.modifiers()) != accessLevelRank(sibling.modifiers())) {
                model.diagnostics().error(
                        "E2069",
                        um.declarationPos(),
                        "Function '" + um.name() + "' annotated with '@UnsafeCall' must have the same visibility as its safe sibling."
                );
            }
            model.recordUnsafeFunctionVariant(sibling, um);
        }
    }

    private void validateUniqueExposeAnnotations(CompositeSemanticType owner) {
        Map<SemanticType, String> seenExposedTypes = new LinkedHashMap<>();

        for (FieldSymbol f : owner.instanceFields()) {
            if (!owner.isExposedField(f)) continue;
            checkDuplicateExpose(owner, f.type(), f.name(), f.declarationPos(), seenExposedTypes);
            if (f.type() instanceof FunctionSemanticType fnSig) {
                checkDuplicateExpose(owner, new ManagedRefSemanticType(fnSig), f.name(), f.declarationPos(), seenExposedTypes);
            }
        }
        for (CompositeSemanticType.PropertyInfo p : owner.allDeclaredProperties()) {
            if (p.isStatic() || !owner.isExposedProperty(p)) continue;
            checkDuplicateExpose(owner, p.type(), p.name(), p.declarationPos(), seenExposedTypes);
            if (p.type() instanceof FunctionSemanticType fnSig) {
                checkDuplicateExpose(owner, new ManagedRefSemanticType(fnSig), p.name(), p.declarationPos(), seenExposedTypes);
            }
        }
        for (FunctionSymbol m : owner.allDeclaredInstanceMethods()) {
            if (!owner.isExposedMethod(m)) continue;
            SemanticType delType = new ManagedRefSemanticType(m.signature());
            checkDuplicateExpose(owner, delType, m.name() + "()", m.declarationPos(), seenExposedTypes);
        }
    }

    private void checkDuplicateExpose(
            CompositeSemanticType owner,
            SemanticType attrType,
            String memberDesc,
            Position pos,
            Map<SemanticType, String> seen
    ) {
        if (attrType.isError()) return;
        String prev = seen.putIfAbsent(attrType, memberDesc);
        if (prev != null && !prev.equals(memberDesc)) {
            model.diagnostics().error(
                    "E2066",
                    pos,
                    "Duplicate '@Expose' for attribute type '" + attrType.displayName()
                            + "' in '" + owner.name() + "' (conflicts with '" + prev + "')."
            );
        }
    }

    private void collectInheritedAbstractMethods(
            CompositeSemanticType owner,
            Map<String, List<FunctionSymbol>> out
    ) {
        CompositeSemanticType cur = owner.superClass().orElse(null);
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.allDeclaredInstanceMethods()) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    addUniqueSignature(out, m);
                }
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    addUniqueSignature(out, m);
                }
            }
        }
    }

    private static void addUniqueSignature(Map<String, List<FunctionSymbol>> map, FunctionSymbol fn) {
        List<FunctionSymbol> list = map.computeIfAbsent(fn.name(), _ -> new ArrayList<>());
        for (FunctionSymbol existing : list) {
            if (existing.hasSameParameterSignature(fn)) {
                return;
            }
        }
        list.add(fn);
    }

    private static Optional<FunctionSymbol> findDeclaredExactInstanceMethod(
            CompositeSemanticType owner,
            String methodName,
            List<SemanticType> paramTypes
    ) {
        for (FunctionSymbol fn : owner.resolveInstanceMethods(methodName)) {
            if (!fn.isVariadic() && fn.signature().parameterTypes().equals(paramTypes)) {
                return Optional.of(fn);
            }
        }
        return Optional.empty();
    }

    private static boolean isBuiltInObjectMethod(CompositeSemanticType owner, FunctionSymbol fn) {
        if (fn.isVariadic()) {
            return false;
        }
        List<SemanticType> params = fn.signature().parameterTypes();
        return switch (fn.name()) {
            case "toString" -> params.isEmpty() && fn.signature().returnType() == StringSemanticType.INSTANCE;
            case "hashCode" -> params.isEmpty() && fn.signature().returnType() == PrimitiveType.LONG;
            case "equals" -> params.size() == 1
                    && fn.signature().returnType() == PrimitiveType.BOOLEAN
                    && (params.getFirst().equals(owner) || params.getFirst() == ObjectSemanticType.INSTANCE);
            default -> false;
        };
    }

    private static int accessLevelRank(Set<TokenType> mods) {
        if (mods.contains(TokenType.KW_PRIVATE)) return 0;
        if (mods.contains(TokenType.KW_INTERNAL)) return 1;
        if (mods.contains(TokenType.KW_PROTECTED)) return 2;
        if (mods.contains(TokenType.KW_FAMILY)) return 3;
        return 4; // public (explicit or default)
    }

    private static String formatParamTypes(FunctionSemanticType sig) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sig.parameterTypes().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(sig.parameterTypes().get(i).displayName());
        }
        return sb.toString();
    }

    // ==================== Passo 3: Layouts ====================

    private void computeAllCompositeLayouts() {
        Map<CompositeSemanticType, Integer> state = new IdentityHashMap<>(); // 0=unvisited, 1=visiting, 2=done
        for (CompositeSemanticType composite : model.declaredTypes()) {
            computeLayoutDfs(composite, state);
        }
    }

    private void computeLayoutDfs(CompositeSemanticType composite, Map<CompositeSemanticType, Integer> state) {
        computeLayoutDfs(composite, state, null);
    }

    private void computeLayoutDfs(
            CompositeSemanticType composite,
            Map<CompositeSemanticType, Integer> state,
            Map<ModuleId, DeclarationCollector> collectorsByModule
    ) {
        int current = state.getOrDefault(composite, 0);
        if (current == 2) {
            return;
        }
        if (current == 1) {
            composite.markLayoutInvalid();
            return;
        }

        state.put(composite, 1);

        if ((composite.isClass() || composite.isDummy()) && composite.superClass().isPresent()) {
            CompositeSemanticType superCls = composite.superClass().get();
            if (superCls.ownerModule().equals(model.moduleId())) {
                computeLayoutDfs(superCls, state, collectorsByModule);
            } else if (collectorsByModule != null) {
                DeclarationCollector ownerDc = collectorsByModule.get(superCls.ownerModule());
                if (ownerDc != null) {
                    ownerDc.computeLayoutDfs(superCls, state, collectorsByModule);
                }
            }
            if (superCls.isLayoutInvalid()) {
                composite.markLayoutInvalid();
            }
        }

        for (FieldSymbol field : composite.instanceFields()) {
            SemanticType unwrappedFieldType = field.type();
            while (unwrappedFieldType instanceof FixedArraySemanticType fa) {
                unwrappedFieldType = fa.elementType();
            }
            if (unwrappedFieldType instanceof CompositeSemanticType nested && nested.isValueType() && !nested.isEnum()) {
                if (state.getOrDefault(nested, 0) == 1) {
                    model.diagnostics().error(
                            "E2033",
                            field.declarationPos(),
                            "Cyclic by-value field dependency between '" + composite.name() + "' and '" + nested.name()
                                    + "'; use a pointer ('" + nested.name() + "*') or managed reference ('" + nested.name() + "^')."
                    );
                    composite.markLayoutInvalid();
                    nested.markLayoutInvalid();
                } else if (nested.ownerModule().equals(model.moduleId())) {
                    computeLayoutDfs(nested, state, collectorsByModule);
                    if (nested.isLayoutInvalid()) {
                        composite.markLayoutInvalid();
                    }
                } else if (collectorsByModule != null) {
                    DeclarationCollector ownerDc = collectorsByModule.get(nested.ownerModule());
                    if (ownerDc != null) {
                        ownerDc.computeLayoutDfs(nested, state, collectorsByModule);
                        if (nested.isLayoutInvalid()) {
                            composite.markLayoutInvalid();
                        }
                    }
                }
            }
        }

        if (!composite.isLayoutInvalid()) {
            model.layout().computeCompositeLayout(composite);
        }
        state.put(composite, 2);
    }

    // ==================== Passo 4: Top-Level Functions & Globals ====================

    private void collectFunction(FunctionDeclarationStatement fn) {
        Set<TokenType> modifiers = fn.modifiers();
        String name = fn.name().lexeme();
        Position namePos = fn.name().pos();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);

        validateTopLevelModifiers(modifiers, namePos, isExtern);
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", namePos, "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }
        if (modifiers.contains(TokenType.KW_SYNCHRONIZED)) {
            model.diagnostics().error("E2030", namePos, "Top-level function '" + name + "' cannot be 'synchronized'; use a 'synchronized (lockObj) { ... }' block.");
        }

        Optional<AnnotationUse> fullArgsAnno = findAnnotation(fn.annotations(), "FullArgs");

        WildcardDesugarer.Result desugared = WildcardDesugarer.desugar(fn);
        if (!desugared.allTypeParameters().isEmpty()) {
            if (fullArgsAnno.isPresent()) {
                model.diagnostics().error(
                        "E2052",
                        fullArgsAnno.get().pos(),
                        "'@FullArgs' can only be applied to the entry-point function 'main(string[] args)'."
                );
            }
            validateTypeParameterDeclarations(desugared.allTypeParameters(), name);
            if (isExtern) {
                model.diagnostics().error("E1018", namePos, "Extern function '" + name + "' cannot be generic.");
            } else if (fn.body() == null) {
                model.diagnostics().error("E2005", namePos, "Generic function '" + name + "' must have a body.");
            }
            if ("main".equals(name)) {
                model.diagnostics().error("E2012", namePos, "Entry point 'main' cannot be generic.");
            }
            GenericFunctionTemplate tpl = new GenericFunctionTemplate(
                    name,
                    modifiers,
                    namePos,
                    desugared.allTypeParameters(),
                    desugared.explicitTypeParamCount(),
                    desugared.rewrittenAst(),
                    null,
                    false,
                    model.moduleId(),
                    model,
                    Map.of()
            );
            model.bindDocFromAst(fn, tpl);
            model.declareGenericFunction(tpl);
            return;
        }

        Optional<AnnotationUse> overrideAnno = findAnnotation(fn.annotations(), "Override");
        if (overrideAnno.isPresent()) {
            model.diagnostics().error(
                    "E2052",
                    overrideAnno.get().pos(),
                    "'@Override' can only be applied to instance methods inside types."
            );
        }

        boolean isExpect = PlatformFilter.hasExpect(fn.annotations());
        boolean isActual = PlatformFilter.hasActual(fn.annotations());
        Optional<AnnotationUse> intrinsicAnno = findAnnotation(fn.annotations(), "Intrinsic");
        boolean isIntrinsic = intrinsicAnno.isPresent();
        if (isExpect && isActual) {
            model.diagnostics().error("E2070", namePos, "Function '" + name + "' cannot be annotated with both '@Expect' and '@Actual'.");
        }
        if (isIntrinsic) {
            if (fn.body() != null) {
                model.diagnostics().error("E2074", intrinsicAnno.get().pos(), "'@Intrinsic' function '" + name + "' must not have a body.");
            }
            if (isExtern || isExpect || isActual) {
                model.diagnostics().error("E2074", intrinsicAnno.get().pos(), "'@Intrinsic' function '" + name + "' cannot also be 'extern', '@Expect', or '@Actual'.");
            }
        } else if (isExtern) {
            if (fn.body() != null) {
                model.diagnostics().error("E2002", namePos, "Extern function '" + name + "' cannot have a body.");
            }
        } else if (isExpect) {
            if (fn.body() != null) {
                model.diagnostics().error("E2070", namePos, "'@Expect' function '" + name + "' must not have a body.");
            }
        } else if (fn.body() == null) {
            model.diagnostics().error("E2005", namePos, (isActual ? "'@Actual' function '" : "Non-extern function '") + name + "' must have a body.");
        }

        boolean isAsync = modifiers.contains(TokenType.KW_ASYNC);
        if (isAsync) {
            if (isExtern) {
                model.diagnostics().error("E2002", namePos, "Extern function '" + name + "' cannot be 'async'.");
            } else if (isExpect || fn.body() == null) {
                model.diagnostics().error("E2005", namePos, "Async function '" + name + "' must have a body.");
            }
            if ("main".equals(name)) {
                model.diagnostics().error("E2012", namePos, "Entry-point function 'main' cannot be 'async'; call 'block_on(...)' inside 'main'.");
            }
        }
        SemanticType logicalReturnType = typeResolver.resolve(fn.returnType());
        SemanticType returnType = logicalReturnType;
        SemanticModel.AsyncCallableInfo asyncFnInfo = null;
        if (isAsync && !logicalReturnType.isError() && !isExtern) {
            SemanticType elemType = logicalReturnType.isVoid() ? BuiltinTypes.UNIT : logicalReturnType;
            SemanticType prom = model.genericInstantiator().instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), fn.returnType().pos());
            SemanticType poll = model.genericInstantiator().instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), fn.returnType().pos());
            if (prom instanceof CompositeSemanticType promComp && poll instanceof CompositeSemanticType pollComp) {
                returnType = promComp;
                asyncFnInfo = new SemanticModel.AsyncCallableInfo(logicalReturnType, elemType, promComp, pollComp);
            } else {
                returnType = ErrorType.INSTANCE;
            }
        }
        boolean isCoreInternalHook = isExtern
                && name.startsWith("__mar_")
                && "core".equals(model.moduleId().qualifiedName());
        if (isExtern && !isCoreInternalHook && !TypeCompatibility.isCApiCompatible(returnType, true, false)) {
            model.diagnostics().error(
                    "E2006",
                    fn.returnType().pos(),
                    "Extern function return type '" + returnType.displayName() + "' is not compatible with the C ABI."
            );
        }

        Optional<AnnotationUse> unsafeCallAnno = findAnnotation(fn.annotations(), "UnsafeCall");
        boolean isUnsafeCall = unsafeCallAnno.isPresent();
        if (isUnsafeCall && isExtern) {
            model.diagnostics().error("E2067", unsafeCallAnno.get().pos(), "'@UnsafeCall' cannot be applied to extern function '" + name + "'.");
            return;
        }
        if (isUnsafeCall && "main".equals(name)) {
            model.diagnostics().error("E2067", unsafeCallAnno.get().pos(), "'@UnsafeCall' cannot be applied to entry point 'main'.");
            return;
        }

        ResolvedParams resolved = resolveParameters(name, fn.parameters(), isExtern && !isCoreInternalHook);
        FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());
        List<CompositeSemanticType> thrownTypes = resolveThrownTypes(fn.thrownTypes());
        String intrinsicName = null;
        if (isIntrinsic) {
            if (isAsync) {
                model.diagnostics().error("E2074", intrinsicAnno.get().pos(), "'@Intrinsic' function '" + name + "' cannot be 'async'.");
            }
            if (isUnsafeCall) {
                model.diagnostics().error("E2074", intrinsicAnno.get().pos(), "'@Intrinsic' function '" + name + "' cannot be annotated with '@UnsafeCall'.");
            }
            intrinsicName = extractIntrinsicName(intrinsicAnno.get(), name, signature);
        }
        FunctionSymbol.InlineMode fnInline = extractInlineMode(fn.annotations(), fn.body() == null && !isIntrinsic, isExtern, isExpect || isIntrinsic, "function '" + name + "'");
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                resolved.names(),
                modifiers,
                namePos,
                fn.body() != null,
                thrownTypes,
                isUnsafeCall,
                fnInline,
                intrinsicName
        );

        List<FunctionSymbol> existing = model.moduleScope().resolveLocalFunctions(name);
        if (isExtern && !existing.isEmpty()) {
            model.diagnostics().error(
                    "E2009",
                    namePos,
                    "Cannot overload extern function '" + name + "'; C linkage requires unique symbol names."
            );
            return;
        }
        if (!isExtern && existing.stream().anyMatch(FunctionSymbol::isExtern)) {
            model.diagnostics().error(
                    "E2009",
                    namePos,
                    "Function '" + name + "' conflicts with an extern function of the same name."
            );
            return;
        }

        if ("main".equals(name)) {
            if (!existing.isEmpty()) {
                model.diagnostics().error(
                        "E2011",
                        namePos,
                        "Entry-point function 'main' cannot be overloaded or redeclared."
                );
                return;
            }
            if (isExtern) {
                model.diagnostics().error("E2013", namePos, "Entry-point function 'main' cannot be 'extern'.");
            }
            if (!TypeCompatibility.isValidMainSignature(signature)) {
                model.diagnostics().error(
                        "E2012",
                        namePos,
                        "Invalid 'main' signature '" + signature.displayName()
                                + "'. Allowed forms: int main(), void main(), int main(string[] args), void main(string[] args)."
                );
            } else {
                model.setMainFunction(symbol);
                if (fullArgsAnno.isPresent()) {
                    if (signature.parameterTypes().isEmpty()) {
                        model.diagnostics().error(
                                "E2052",
                                fullArgsAnno.get().pos(),
                                "'@FullArgs' can only be applied to 'main(string[] args)' (main() takes no arguments)."
                        );
                    } else {
                        model.setMainFullArgs(true);
                    }
                }
            }
        } else if (fullArgsAnno.isPresent()) {
            model.diagnostics().error(
                    "E2052",
                    fullArgsAnno.get().pos(),
                    "'@FullArgs' can only be applied to the entry-point function 'main(string[] args)'."
            );
        }

        if (!isActual && !model.moduleScope().declareFunction(symbol)) {
            if (isUnsafeCall) {
                model.diagnostics().error(
                        "E2070",
                        namePos,
                        "Duplicate '@UnsafeCall' function '" + name + "' with signature '" + signature.displayName() + "'."
                );
            } else {
                model.diagnostics().error(
                        "E2010",
                        namePos,
                        "Function '" + name + "' with signature '" + signature.displayName() + "' is already declared."
                );
            }
            return;
        }

        if (isActual) {
            FunctionSymbol matchedExpect = null;
            for (FunctionSymbol cand : existing) {
                if (model.isExpectFunction(cand) && cand.hasSameParameterSignature(symbol)) {
                    matchedExpect = cand;
                    break;
                }
            }
            if (matchedExpect == null) {
                model.diagnostics().error(
                        "E2071",
                        namePos,
                        "'@Actual' function '" + name + "' has no matching '@Expect' declaration."
                );
                return;
            }
            if (!matchedExpect.signature().returnType().equals(symbol.signature().returnType())) {
                model.diagnostics().error(
                        "E2071",
                        namePos,
                        "'@Actual' function '" + name + "' return type '" + symbol.signature().returnType().displayName()
                                + "' does not match '@Expect' return type '" + matchedExpect.signature().returnType().displayName() + "'."
                );
                return;
            }
            if (!model.markExpectFunctionFulfilled(matchedExpect)) {
                model.diagnostics().error(
                        "E2071",
                        namePos,
                        "Duplicate '@Actual' implementation for '@Expect' function '" + name + "'."
                );
                return;
            }
            model.recordSymbol(fn, matchedExpect);
            return;
        }

        model.recordSymbol(fn, symbol);
        if (asyncFnInfo != null) {
            model.recordAsyncCallable(symbol, asyncFnInfo);
        }
        model.bindDocFromAst(fn, symbol);
        recordDeprecatedIfPresent(symbol, fn.annotations());
        model.recordSymbolPlatformMask(symbol, PlatformFilter.getEffectivePlatformMask(fn));
        if (isExpect) {
            model.recordExpectFunction(symbol);
        }
    }

    private record ResolvedParams(List<SemanticType> types, List<String> names, boolean variadic) {
    }

    private ResolvedParams resolveParameters(String fnName, List<Parameter> rawParams, boolean isExtern) {
        List<SemanticType> paramTypes = new ArrayList<>(rawParams.size());
        List<String> paramNames = new ArrayList<>(rawParams.size());
        Set<String> seenNames = new HashSet<>();
        boolean variadic = false;

        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            if (param.isDestructured()) {
                SemanticType destructType = resolveDestructuredParameterType(fnName, param, seenNames, isExtern);
                paramTypes.add(destructType);
                paramNames.add(param.name().lexeme());
                continue;
            }
            String paramName = param.name().lexeme();

            if (!Scope.isUnnamed(paramName) && !seenNames.add(paramName)) {
                model.diagnostics().error(
                        "E2008",
                        param.name().pos(),
                        "Duplicate parameter name '" + paramName + "' in function '" + fnName + "'."
                );
            }

            if (param.variadic()) {
                if (i != rawParams.size() - 1) {
                    model.diagnostics().error(
                            "E2018",
                            param.name().pos(),
                            "Variadic parameter '" + paramName + "' must be the last parameter."
                    );
                } else {
                    variadic = true;
                }
            }

            SemanticType paramType = typeResolver.resolve(param.type());
            if (paramType.isVoid()) {
                model.diagnostics().error(
                        "E2019",
                        param.type().pos(),
                        "Parameter '" + paramName + "' cannot have type 'void'."
                );
                paramType = ErrorType.INSTANCE;
            } else if (isExtern && !TypeCompatibility.isCApiCompatible(paramType, false, param.variadic())) {
                model.diagnostics().error(
                        "E2007",
                        param.type().pos(),
                        "Extern parameter type '" + paramType.displayName() + "' is not compatible with the C ABI."
                );
            }

            validateParameterModifiers(param, paramType);
            paramTypes.add(paramType);
            paramNames.add(paramName);
        }

        return new ResolvedParams(paramTypes, paramNames, variadic);
    }

    private void collectGlobalVariable(VariableDeclarationStatement decl) {
        for (VariableDeclarator d : decl.declarators()) {
            if (Scope.isUnnamed(d.name().lexeme())) {
                model.diagnostics().error("E2075", d.name().pos(), "Unnamed identifier '_' cannot be used as a global variable name.");
            }
        }
        Set<TokenType> modifiers = decl.modifiers();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);

        validateTopLevelModifiers(modifiers, decl.pos(), isExtern);
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", decl.pos(), "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }
        if (modifiers.contains(TokenType.KW_ASYNC)) {
            model.diagnostics().error("E2030", decl.pos(), "Modifier 'async' is only allowed on functions, methods, blocks, and lambdas.");
        }
        if (modifiers.contains(TokenType.KW_SEALED) || modifiers.contains(TokenType.KW_NONSEALED)) {
            model.diagnostics().error("E2030", decl.pos(), "Modifier 'sealed'/'nonsealed' is only allowed on 'class' or 'interface' declarations.");
        }

        if (modifiers.contains(TokenType.KW_VOLATILE) && isConst && !isExtern) {
            model.diagnostics().error("E2031", decl.pos(), "Variable cannot be declared both 'const' and 'volatile'.");
        }

        if (isVarType(decl)) {
            if (isExtern) {
                model.diagnostics().error("E2016", decl.pos(), "Extern variable cannot use 'var' type inference.");
            }
            return;
        }

        SemanticType varType = typeResolver.resolve(decl.type());
        if (varType.isVoid()) {
            model.diagnostics().error("E2015", decl.type().pos(), "Variable cannot have type 'void'.");
            varType = ErrorType.INSTANCE;
        }
        if (isExtern && !TypeCompatibility.isCApiCompatible(varType, false, false)) {
            model.diagnostics().error(
                    "E2007",
                    decl.type().pos(),
                    "Extern variable type '" + varType.displayName() + "' is not compatible with the C ABI."
            );
        }
        if (isWeak && !isWeakCompatible(varType)) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        boolean isExpect = PlatformFilter.hasExpect(decl.annotations());
        boolean isActual = PlatformFilter.hasActual(decl.annotations());
        if (isExpect && isActual) {
            model.diagnostics().error("E2070", decl.pos(), "Variable declaration cannot have both '@Expect' and '@Actual'.");
        }
        int effectiveMask = PlatformFilter.getEffectivePlatformMask(decl);

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (isExtern && declarator.initializer() != null) {
                model.diagnostics().error(
                        "E2016",
                        name.pos(),
                        "Extern variable '" + name.lexeme() + "' cannot have an initializer."
                );
            }
            if (isExpect && declarator.initializer() != null) {
                model.diagnostics().error(
                        "E2070",
                        name.pos(),
                        "'@Expect' variable '" + name.lexeme() + "' must not have an initializer."
                );
            }
            if (isConst && !isExtern && !isExpect && declarator.initializer() == null) {
                model.diagnostics().error(
                        "E2017",
                        name.pos(),
                        "Constant variable '" + name.lexeme() + "' must be initialized."
                );
            }

            if (isActual) {
                Optional<VariableSymbol> existingOpt = model.moduleScope().resolveLocalVariable(name.lexeme());
                if (existingOpt.isEmpty() || !model.isExpectVariable(existingOpt.get())) {
                    model.diagnostics().error(
                            "E2071",
                            name.pos(),
                            "'@Actual' variable '" + name.lexeme() + "' has no matching '@Expect' declaration."
                    );
                    continue;
                }
                VariableSymbol expectSym = existingOpt.get();
                if (!expectSym.type().equals(varType)) {
                    model.diagnostics().error(
                            "E2071",
                            name.pos(),
                            "'@Actual' variable '" + name.lexeme() + "' type '" + varType.displayName()
                                    + "' does not match '@Expect' type '" + expectSym.type().displayName() + "'."
                    );
                    continue;
                }
                if (!model.markExpectVariableFulfilled(expectSym)) {
                    model.diagnostics().error(
                            "E2071",
                            name.pos(),
                            "Duplicate '@Actual' implementation for '@Expect' variable '" + name.lexeme() + "'."
                    );
                    continue;
                }
                model.recordVariableDeclaration(declarator, expectSym);
                continue;
            }

            VariableSymbol symbol = new VariableSymbol(
                    name.lexeme(),
                    varType,
                    modifiers,
                    name.pos(),
                    true,
                    false,
                    false
            );
            if (!model.moduleScope().declareVariable(symbol)) {
                model.diagnostics().error(
                        "E2021",
                        name.pos(),
                        "Global variable '" + name.lexeme() + "' is already declared."
                );
            } else {
                model.recordVariableDeclaration(declarator, symbol);
                model.bindDocFromAst(decl, symbol);
                recordDeprecatedIfPresent(symbol, decl.annotations());
                model.recordSymbolPlatformMask(symbol, effectiveMask);
                if (isExpect) {
                    model.recordExpectVariable(symbol);
                }
            }
        }
    }

    private void validateExpectFulfillment() {
        for (FunctionSymbol fn : model.expectFunctions()) {
            if (!model.isExpectFunctionFulfilled(fn)) {
                model.diagnostics().error(
                        "E2072",
                        fn.declarationPos(),
                        "Missing '@Actual' implementation for '@Expect' function '" + fn.name()
                                + "' on target platform '" + PlatformFilter.currentOs(model.layout().platform()) + "'."
                );
            }
        }
        for (VariableSymbol v : model.expectVariables()) {
            if (!model.isExpectVariableFulfilled(v)) {
                model.diagnostics().error(
                        "E2072",
                        v.declarationPos(),
                        "Missing '@Actual' implementation for '@Expect' variable '" + v.name()
                                + "' on target platform '" + PlatformFilter.currentOs(model.layout().platform()) + "'."
                );
            }
        }
    }

    // ==================== Utilities ====================

    private SemanticType resolveDestructuredParameterType(
            String fnName,
            Parameter param,
            Set<String> seenNames,
            boolean isExtern
    ) {
        Parameter.DestructureInfo info = param.destructure();
        if (isExtern) {
            model.diagnostics().error("E2007", info.pos(), "Extern functions cannot use destructuring parameters.");
            return ErrorType.INSTANCE;
        }
        Set<String> localFieldNames = new HashSet<>();
        for (Parameter.DestructureField f : info.fields()) {
            String fName = f.name().lexeme();
            if (!localFieldNames.add(fName) || !seenNames.add(fName)) {
                model.diagnostics().error(
                        "E2008",
                        f.name().pos(),
                        "Duplicate destructured parameter name '" + fName + "' in function '" + fnName + "'."
                );
            }
        }

        return switch (info.kind()) {
            case STATIC_TYPE -> {
                SemanticType ownerType = typeResolver.resolve(info.ownerType());
                if (ownerType.isError()) {
                    yield ErrorType.INSTANCE;
                }
                if (!(ownerType instanceof CompositeSemanticType comp) || (!comp.isDummy() && !comp.isStruct())) {
                    model.diagnostics().error(
                            "E2007",
                            info.ownerType().pos(),
                            "Destructuring parameter requires a static 'dummy' or 'struct' type (got '" + ownerType.displayName() + "')."
                    );
                    yield ErrorType.INSTANCE;
                }
                for (Parameter.DestructureField f : info.fields()) {
                    String fName = f.name().lexeme();
                    Optional<FieldSymbol> fieldOpt = comp.resolveFieldInHierarchy(fName);
                    if (fieldOpt.isEmpty() || fieldOpt.get().isStatic()) {
                        model.diagnostics().error(
                                "E3066",
                                f.name().pos(),
                                "Type '" + comp.name() + "' has no instance field named '" + fName + "'."
                        );
                        continue;
                    }
                    if (f.hasExplicitType()) {
                        SemanticType expType = typeResolver.resolve(f.explicitType());
                        if (!expType.isError() && !TypeCompatibility.isAssignable(expType, fieldOpt.get().type(), null, false)) {
                            model.diagnostics().error(
                                    "E3048",
                                    f.explicitType().pos(),
                                    "Field '" + fName + "' of '" + comp.name() + "' has type '"
                                            + fieldOpt.get().type().displayName() + "', not '" + expType.displayName() + "'."
                            );
                        }
                    }
                }
                yield comp;
            }
            case DYNAMIC_DUMMY -> {
                for (Parameter.DestructureField f : info.fields()) {
                    if (f.hasExplicitType()) {
                        SemanticType ft = typeResolver.resolve(f.explicitType());
                        if (ft.isVoid()) {
                            model.diagnostics().error("E2019", f.explicitType().pos(), "Destructured field '" + f.name().lexeme() + "' cannot have type 'void'.");
                        }
                    }
                }
                yield DummySemanticType.INSTANCE;
            }
            case STRUCTURAL -> {
                boolean allTyped = !info.fields().isEmpty()
                        && info.fields().stream().allMatch(Parameter.DestructureField::hasExplicitType);
                if (!allTyped) {
                    for (Parameter.DestructureField f : info.fields()) {
                        if (f.hasExplicitType()) {
                            SemanticType ft = typeResolver.resolve(f.explicitType());
                            if (ft.isVoid()) {
                                model.diagnostics().error("E2019", f.explicitType().pos(), "Destructured field '" + f.name().lexeme() + "' cannot have type 'void'.");
                            }
                        }
                    }
                    yield DummySemanticType.INSTANCE;
                }
                List<StructuralDummyType.FieldSpec> specs = new ArrayList<>(info.fields().size());
                boolean hasErr = false;
                for (Parameter.DestructureField f : info.fields()) {
                    SemanticType ft = typeResolver.resolve(f.explicitType());
                    if (ft.isVoid()) {
                        model.diagnostics().error("E2019", f.explicitType().pos(), "Destructured field '" + f.name().lexeme() + "' cannot have type 'void'.");
                        hasErr = true;
                    } else if (ft.isError()) {
                        hasErr = true;
                    } else {
                        specs.add(new StructuralDummyType.FieldSpec(f.name().lexeme(), ft));
                    }
                }
                yield hasErr ? ErrorType.INSTANCE : new StructuralDummyType(specs);
            }
        };
    }

    private void validateParameterModifiers(Parameter param, SemanticType paramType) {
        Set<TokenType> mods = param.modifiers();
        if (mods.isEmpty()) {
            return;
        }
        SemanticType effectiveType = param.variadic() ? new SliceSemanticType(paramType) : paramType;
        for (TokenType mod : mods) {
            if (mod == TokenType.KW_CONST) {
                continue;
            }
            if (mod == TokenType.KW_WEAK) {
                if (!isWeakCompatible(effectiveType)) {
                    model.diagnostics().error(
                            "E3045",
                            param.name().pos(),
                            "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
                    );
                }
                continue;
            }
            model.diagnostics().error(
                    "E2030",
                    param.name().pos(),
                    "Modifier '" + mod.lexeme + "' is not allowed on function parameter '" + param.name().lexeme() + "'."
            );
        }
    }

    private Optional<CompositeSemanticType> getRegisteredComposite(Statement declNode) {
        Optional<Symbol> maybeSym = model.getSymbol(declNode);
        if (maybeSym.isPresent() && maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner)) {
            return Optional.of(owner);
        }
        return Optional.empty();
    }

    private FunctionSymbol.InlineMode extractInlineMode(
            List<AnnotationUse> annotations,
            boolean bodyless,
            boolean isExtern,
            boolean isExpect,
            String targetDesc
    ) {
        Optional<AnnotationUse> inlineAnno = findAnnotation(annotations, "Inline");
        if (inlineAnno.isEmpty()) {
            return FunctionSymbol.InlineMode.NONE;
        }
        AnnotationUse use = inlineAnno.get();
        if (isExtern) {
            model.diagnostics().error("E2003", use.pos(), "Extern " + targetDesc + " cannot be annotated with '@Inline'.");
            return FunctionSymbol.InlineMode.NONE;
        }
        if (isExpect) {
            model.diagnostics().error("E2070", use.pos(), "'@Expect' " + targetDesc + " cannot be annotated with '@Inline'.");
            return FunctionSymbol.InlineMode.NONE;
        }
        if (bodyless) {
            model.diagnostics().error("E2067", use.pos(), "Bodyless/abstract " + targetDesc + " cannot be annotated with '@Inline'.");
            return FunctionSymbol.InlineMode.NONE;
        }
        return parseInlineModeFromAnnotation(use);
    }

    public static FunctionSymbol.InlineMode resolveInlineMode(List<AnnotationUse> annotations) {
        Optional<AnnotationUse> inlineAnno = findAnnotation(annotations, "Inline");
        if (inlineAnno.isEmpty()) {
            return FunctionSymbol.InlineMode.NONE;
        }
        return parseInlineModeFromAnnotation(inlineAnno.get());
    }

    public static FunctionSymbol.InlineMode parseInlineModeFromAnnotation(AnnotationUse use) {
        if (use == null) {
            return FunctionSymbol.InlineMode.NONE;
        }
        if (use.arguments().isEmpty()) {
            return FunctionSymbol.InlineMode.HINT;
        }
        com.mar.compiler.ast.Expression val = use.arguments().getFirst().value();
        if (val instanceof com.mar.compiler.ast.concrete.expression.MemberAccessExpression mem) {
            return switch (mem.identifier().lexeme()) {
                case "HINT" -> FunctionSymbol.InlineMode.HINT;
                case "ALWAYS" -> FunctionSymbol.InlineMode.ALWAYS;
                case "NEVER" -> FunctionSymbol.InlineMode.NEVER;
                default -> FunctionSymbol.InlineMode.HINT;
            };
        }
        return FunctionSymbol.InlineMode.HINT;
    }

    private String extractIntrinsicName(AnnotationUse use, String fnName, FunctionSemanticType signature) {
        List<AnnotationUse.AnnotationArgument> args = use.arguments();
        if (args.size() != 1) {
            model.diagnostics().error("E2074", use.pos(), "'@Intrinsic' on '" + fnName + "' requires exactly 1 string literal argument.");
            return null;
        }
        AnnotationUse.AnnotationArgument arg = args.getFirst();
        if (arg.isNamed() && !"value".equals(arg.name().lexeme())) {
            model.diagnostics().error("E2074", arg.name().pos(), "Unknown argument '" + arg.name().lexeme() + "' on '@Intrinsic'.");
            return null;
        }
        if (!(arg.value() instanceof LiteralExpression lit)) {
            model.diagnostics().error("E2074", arg.value().pos(), "'@Intrinsic' argument must be a string literal.");
            return null;
        }
        DiagnosticBag tmp = new DiagnosticBag();
        LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(lit.token(), tmp);
        if (tmp.hasErrors() || !(dec.decoded() instanceof DecodedLiteral.StringLiteral sl)
                || sl.prefix() == DecodedLiteral.StringPrefix.C) {
            model.diagnostics().error("E2074", arg.value().pos(), "'@Intrinsic' argument must be a Mar string literal.");
            return null;
        }
        String intrinsicName = sl.value();
        Optional<String> validationError = IntrinsicRegistry.validate(intrinsicName, signature);
        if (validationError.isPresent()) {
            model.diagnostics().error("E2074", use.pos(), validationError.get());
            return null;
        }
        return intrinsicName;
    }

    private static Optional<AnnotationUse> findAnnotation(List<AnnotationUse> annotations, String simpleName) {
        for (AnnotationUse use : annotations) {
            if (use.nameSegments().size() == 1 && simpleName.equals(use.simpleName())) {
                return Optional.of(use);
            }
        }
        return Optional.empty();
    }

    private static boolean isWeakCompatible(SemanticType type) {
        return type.isError()
                || type instanceof ManagedRefSemanticType
                || type == ObjectSemanticType.INSTANCE
                || type instanceof DummySemanticType
                || (type instanceof CompositeSemanticType comp && comp.isReferenceType());
    }

    private static boolean hasAnyAccessModifier(Set<TokenType> modifiers) {
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                return true;
            }
        }
        return false;
    }

    private void validateTopLevelModifiers(Set<TokenType> modifiers, Position pos, boolean isExtern) {
        int accessCount = 0;
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                accessCount++;
            }
            if (TOP_LEVEL_DISALLOWED_ACCESS.contains(mod)) {
                model.diagnostics().error(
                        "E2001",
                        pos,
                        "Access modifier '" + mod.lexeme + "' is only allowed inside types."
                );
            }
        }
        if (accessCount > 1) {
            model.diagnostics().error("E2034", pos, "A declaration cannot have more than one access modifier.");
        }
        if (modifiers.contains(TokenType.KW_STATIC)) {
            model.diagnostics().error(
                    "E2004",
                    pos,
                    "'static' is only allowed on type members; use 'private' for file-private top-level declarations."
            );
        }
        // 'private extern' is allowed: C linkage remains external while Mar visibility stays module-private (shared across child/parent parts).
        if (modifiers.contains(TokenType.KW_DEFAULT)) {
            model.diagnostics().error("E2068", pos, "'default' modifier is only allowed on instance methods of an interface.");
        }
    }

    private List<CompositeSemanticType> resolveThrownTypes(List<MarType> thrownAsts) {
        if (thrownAsts.isEmpty()) {
            return List.of();
        }
        List<CompositeSemanticType> result = new ArrayList<>(thrownAsts.size());
        for (MarType ast : thrownAsts) {
            SemanticType resolved = typeResolver.resolve(ast);
            if (resolved.isError()) {
                continue;
            }
            if (!BuiltinTypes.isThrowable(resolved)) {
                model.diagnostics().error(
                        "E3100",
                        ast.pos(),
                        "Type '" + resolved.displayName() + "' in 'throws' clause must extend 'Throwable'."
                );
                continue;
            }
            result.add((CompositeSemanticType) resolved);
        }
        return result;
    }

    private static boolean isAllowedBodylessDefaultReturnType(SemanticType type) {
        if (type.isError()) {
            return true;
        }
        return switch (type) {
            case PrimitiveType _ -> true;
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _,
                 ObjectSemanticType _, DummySemanticType _ -> true;
            case StringSemanticType _ -> true;
            case SliceSemanticType _, SliceViewSemanticType _, RectangularArraySemanticType _ -> true;
            case CompositeSemanticType comp -> comp.isClass() || comp.isInterface() || comp.isDummy();
            default -> false;
        };
    }

    private void validateMemberAccessModifiers(Set<TokenType> modifiers, Position pos) {
        int accessCount = 0;
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                accessCount++;
            }
        }
        if (accessCount > 1) {
            model.diagnostics().error("E2034", pos, "A member cannot have more than one access modifier.");
        }
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", pos, "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }
    }


    static boolean hasPackAnnotation(Statement declNode) {
        List<AnnotationUse> annotations = switch (declNode) {
            case StructDeclarationStatement s -> s.annotations();
            case UnionDeclarationStatement u -> u.annotations();
            case ClassDeclarationStatement c -> c.annotations();
            case DummyDeclarationStatement d -> d.annotations();
            case InterfaceDeclarationStatement i -> i.annotations();
            case EnumDeclarationStatement e -> e.annotations();
            case AnnotationDeclarationStatement a -> a.annotations();
            default -> List.of();
        };
        for (AnnotationUse use : annotations) {
            if ("Pack".equals(use.simpleName())
                    && (use.nameSegments().size() == 1
                    || (use.nameSegments().size() == 2 && "core".equals(use.nameSegments().getFirst())))) {
                return true;
            }
        }
        return false;
    }

    static boolean isVarType(VariableDeclarationStatement decl) {
        return decl.type() instanceof SimpleType simple && simple.type().type() == TokenType.KW_VAR;
    }
}
