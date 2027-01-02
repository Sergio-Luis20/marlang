package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.OverloadResolver;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;

/**
 * Monomorphization, bound validation, wildcard unification, and type/diamond inference engine.
 */
public final class GenericInstantiator {

    private static final int MAX_INSTANTIATION_DEPTH = 64;
    private static final int MAX_SAME_TEMPLATE_DEPTH = 8;

    private record TypeSpecKey(GenericTypeTemplate template, List<SemanticType> args) {
    }

    private record FnSpecKey(GenericFunctionTemplate template, List<SemanticType> args) {
    }

    public sealed interface GenericCallResult permits ResolvedGeneric, AmbiguousGeneric, NoMatchGeneric {
    }

    public record ResolvedGeneric(FunctionSymbol function) implements GenericCallResult {
    }

    public record AmbiguousGeneric(List<GenericFunctionTemplate> candidates) implements GenericCallResult {
    }

    public record NoMatchGeneric(List<GenericFunctionTemplate> candidates, boolean errorAlreadyReported) implements GenericCallResult {
    }

    private final SemanticModel model;
    private final Map<TypeSpecKey, CompositeSemanticType> typeCache = new HashMap<>();
    private final Map<FnSpecKey, FunctionSymbol> fnCache = new HashMap<>();
    private final List<CompositeSemanticType> pendingLayoutTypes = new ArrayList<>();
    private int activeDepth = 0;
    private final Map<GenericTypeTemplate, Integer> activeTemplateDepths = new IdentityHashMap<>();
    private boolean recursionAbortedInRoot = false;
    private boolean deferLayoutToCollectionPass = false;

    public GenericInstantiator(SemanticModel model) {
        this.model = Objects.requireNonNull(model, "model cannot be null");
    }

    public void setDeferLayoutToCollectionPass(boolean defer) {
        this.deferLayoutToCollectionPass = defer;
        if (!defer && activeDepth == 0 && !pendingLayoutTypes.isEmpty()) {
            flushPendingLayouts();
        }
    }

    public Optional<CompositeSemanticType> findCachedType(GenericTypeTemplate template, List<SemanticType> typeArgs) {
        return Optional.ofNullable(typeCache.get(new TypeSpecKey(template, List.copyOf(typeArgs))));
    }

    public Optional<FunctionSymbol> findCachedFunction(GenericFunctionTemplate template, List<SemanticType> typeArgs) {
        return Optional.ofNullable(fnCache.get(new FnSpecKey(template, List.copyOf(typeArgs))));
    }

    private void queueNestedLayouts(CompositeSemanticType owner) {
        for (TypeSymbol nt : model.getDirectNestedTypes(owner)) {
            pendingLayoutTypes.add(nt.type());
            queueNestedLayouts(nt.type());
        }
    }

    private void flushPendingLayouts() {
        List<CompositeSemanticType> batch = new ArrayList<>(pendingLayoutTypes);
        pendingLayoutTypes.clear();
        new DeclarationCollector(model).computeLayoutsFor(batch);
    }

    // ==================== Type Monomorphization ====================

    public SemanticType instantiateType(
            GenericTypeTemplate template,
            List<SemanticType> typeArgs,
            Position usePos
    ) {
        if (typeArgs.size() != template.arity()) {
            model.diagnostics().error(
                    "E1010",
                    usePos,
                    "Generic type '" + template.name() + "' expects " + template.arity()
                            + " type argument(s), got " + typeArgs.size() + "."
            );
            return ErrorType.INSTANCE;
        }

        for (SemanticType arg : typeArgs) {
            if (arg.isError()) {
                return ErrorType.INSTANCE;
            }
            if (arg.isVoid()) {
                model.diagnostics().error(
                        "E1012",
                        usePos,
                        "Type 'void' cannot be used as a generic type argument for '" + template.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            if (arg instanceof CompositeSemanticType ac && ac.isAnnotation()) {
                model.diagnostics().error(
                        "E1009",
                        usePos,
                        "Annotation type '" + ac.name() + "' cannot be used as a generic type argument."
                );
                return ErrorType.INSTANCE;
            }
        }

        TypeSpecKey key = new TypeSpecKey(template, List.copyOf(typeArgs));
        CompositeSemanticType cached = typeCache.get(key);
        if (cached != null) {
            return cached;
        }

        if (template.declaringModel() != null && template.declaringModel() != model) {
            Optional<CompositeSemanticType> fromDeclaring =
                    template.declaringModel().genericInstantiator().findCachedType(template, typeArgs);
            if (fromDeclaring.isPresent()) {
                CompositeSemanticType existing = fromDeclaring.get();
                typeCache.put(key, existing);
                model.importTypeMetadata(existing, template.declaringModel());
                return existing;
            }
        }

        if (recursionAbortedInRoot) {
            return ErrorType.INSTANCE;
        }

        int sameTemplateDepth = activeTemplateDepths.getOrDefault(template, 0);
        if (activeDepth >= MAX_INSTANTIATION_DEPTH || sameTemplateDepth >= MAX_SAME_TEMPLATE_DEPTH) {
            recursionAbortedInRoot = true;
            model.diagnostics().error(
                    "E1015",
                    usePos,
                    "Generic instantiation depth limit exceeded while instantiating '"
                            + formatSpecializedName(template.name(), typeArgs)
                            + "' (possible infinite generic recursion)."
            );
            return ErrorType.INSTANCE;
        }

        String specName = formatSpecializedName(template.name(), typeArgs);
        CompositeSemanticType concrete = new CompositeSemanticType(
                specName,
                template.kind(),
                template.modifiers(),
                template.declarationPos()
        );
        concrete.setOwnerModule(template.ownerModule());
        if (DeclarationCollector.hasPackAnnotation(template.declarationAst())) {
            concrete.markPacked();
        }
        if (template.isBuiltin()) {
            concrete.markBuiltin();
        }
        concrete.setGenericOrigin(template, typeArgs);

        // Insert into cache BEFORE bound validation & member population to support self-referential & F-bounded types.
        typeCache.put(key, concrete);

        Map<String, SemanticType> bindings = buildBindings(template.typeParameters(), typeArgs, Map.of());

        activeDepth++;
        activeTemplateDepths.put(template, sameTemplateDepth + 1);
        model.pushTemplateContext(template.declaringModel());
        try {
            // 1. Validate bounds and 'has'/'has set' constraints on each type parameter.
            List<SemanticModel.GenericHasBinding> hasBindings = new ArrayList<>();
            validateTypeParameterBounds(
                    template.name(), template.typeParameters(), typeArgs, bindings, usePos,
                    template.ownerModule(), null, hasBindings
            );

            // 2. Clone AST as a concrete non-generic type declaration and populate via DeclarationCollector.
            Statement clonedAst = AstCloner.cloneAsConcreteType(template.declarationAst());
            model.recordSymbol(clonedAst, new TypeSymbol(concrete));
            model.registerDeclaredType(concrete);
            model.recordSpecializationHasBindings(clonedAst, hasBindings);
            model.recordTypeHasBindings(concrete, hasBindings);

            DeclarationCollector collector = new DeclarationCollector(model, new TypeResolver(model, bindings, concrete));
            collector.populateSpecializedTypeMembers(concrete, clonedAst);
            pendingLayoutTypes.add(concrete);
            queueNestedLayouts(concrete);

            if (template.declaringModel() != null) {
                template.declaringModel().getDocComment(template).ifPresent(doc -> model.recordDocComment(concrete, doc));
            }
            model.recordTypeSpecialization(new GenericSpecialization.TypeSpecialization(
                    template, typeArgs, concrete, clonedAst, bindings
            ));
            return concrete;
        } finally {
            model.popTemplateContext(template.declaringModel());
            if (sameTemplateDepth == 0) {
                activeTemplateDepths.remove(template);
            } else {
                activeTemplateDepths.put(template, sameTemplateDepth);
            }
            activeDepth--;
            if (activeDepth == 0) {
                recursionAbortedInRoot = false;
                if (!deferLayoutToCollectionPass && !pendingLayoutTypes.isEmpty()) {
                    flushPendingLayouts();
                }
            }
        }
    }

    // ==================== Diamond Inference: new Box<>(args) / Pair<>(args) ====================

    public SemanticType inferDiamondType(
            GenericTypeTemplate template,
            SemanticType expectedType,
            List<OverloadResolver.CallArgument> ctorArgs,
            Position usePos,
            TypeResolver callerResolver
    ) {
        Set<String> paramNames = new LinkedHashSet<>();
        for (TypeParameter tp : template.typeParameters()) {
            paramNames.add(tp.name().lexeme());
        }
        Map<String, SemanticType> inferred = new LinkedHashMap<>();

        // 1. Infer from contextual expectedType (e.g. Map<string, int> m = new HashMap<>(); or Box<int>^ b = new Box<>();)
        if (expectedType != null && !expectedType.isError()) {
            SemanticType target = expectedType;
            if (target instanceof ManagedRefSemanticType(SemanticType inner)
                    && (template.kind() == CompositeSemanticType.Kind.STRUCT
                    || template.kind() == CompositeSemanticType.Kind.UNION)) {
                target = inner;
            }
            if (target instanceof CompositeSemanticType expectedComp) {
                if (expectedComp.genericTemplate().map(t -> t == template).orElse(false)) {
                    List<SemanticType> expArgs = expectedComp.genericTypeArguments();
                    for (int i = 0; i < Math.min(template.arity(), expArgs.size()); i++) {
                        inferred.putIfAbsent(template.typeParameters().get(i).name().lexeme(), expArgs.get(i));
                    }
                } else {
                    unifyTemplateSupertypesWithExpected(template, expectedComp, paramNames, inferred, callerResolver);
                }
            }
        }

        // 2. Infer remaining type params from constructor arguments (or record components)
        if (inferred.size() < template.arity() && !ctorArgs.isEmpty()) {
            List<List<MarType>> candidateCtorParamTypes = collectTemplateConstructorParamTypes(template);
            for (List<MarType> ctorParamTypes : candidateCtorParamTypes) {
                if (ctorParamTypes.size() != ctorArgs.size()) {
                    continue;
                }
                Map<String, SemanticType> trial = new LinkedHashMap<>(inferred);
                boolean ok = true;
                for (int i = 0; i < ctorParamTypes.size(); i++) {
                    if (!unifyType(ctorParamTypes.get(i), ctorArgs.get(i).type(), paramNames, trial, callerResolver)) {
                        ok = false;
                        break;
                    }
                }
                if (ok && trial.size() == template.arity()) {
                    inferred.putAll(trial);
                    break;
                }
            }
        }

        if (inferred.size() < template.arity()) {
            List<String> missing = new ArrayList<>();
            for (TypeParameter tp : template.typeParameters()) {
                if (!inferred.containsKey(tp.name().lexeme())) {
                    missing.add(tp.name().lexeme());
                }
            }
            model.diagnostics().error(
                    "E1016",
                    usePos,
                    "Cannot infer type argument(s) " + String.join(", ", missing)
                            + " for '" + template.name() + "<>'; specify type arguments explicitly."
            );
            return ErrorType.INSTANCE;
        }

        List<SemanticType> ordered = new ArrayList<>(template.arity());
        for (TypeParameter tp : template.typeParameters()) {
            ordered.add(inferred.get(tp.name().lexeme()));
        }
        return instantiateType(template, ordered, usePos);
    }

    private void unifyTemplateSupertypesWithExpected(
            GenericTypeTemplate template,
            CompositeSemanticType expectedComp,
            Set<String> paramNames,
            Map<String, SemanticType> inferred,
            TypeResolver callerResolver
    ) {
        List<MarType> declaredSupers = new ArrayList<>();
        switch (template.declarationAst()) {
            case ClassDeclarationStatement c -> {
                if (c.superClass() != null) declaredSupers.add(c.superClass());
                declaredSupers.addAll(c.implementedInterfaces());
            }
            case StructDeclarationStatement s -> declaredSupers.addAll(s.implementedInterfaces());
            case UnionDeclarationStatement u -> declaredSupers.addAll(u.implementedInterfaces());
            case InterfaceDeclarationStatement i -> declaredSupers.addAll(i.extendedInterfaces());
            default -> {
            }
        }
        for (MarType supAst : declaredSupers) {
            unifyType(supAst, expectedComp, paramNames, inferred, callerResolver);
        }
    }

    private List<List<MarType>> collectTemplateConstructorParamTypes(GenericTypeTemplate template) {
        List<Statement> members = switch (template.declarationAst()) {
            case StructDeclarationStatement s -> s.members();
            case UnionDeclarationStatement u -> u.members();
            case ClassDeclarationStatement c -> c.members();
            default -> List.of();
        };
        List<List<MarType>> ctors = new ArrayList<>();
        for (Statement m : members) {
            if (m instanceof ConstructorDeclarationStatement ctor) {
                List<MarType> paramTypes = new ArrayList<>(ctor.parameters().size());
                for (Parameter p : ctor.parameters()) {
                    paramTypes.add(p.type());
                }
                ctors.add(paramTypes);
            }
        }
        if (ctors.isEmpty() && template.modifiers().contains(TokenType.KW_RECORD)) {
            List<MarType> fieldTypes = new ArrayList<>();
            for (Statement m : members) {
                if (m instanceof VariableDeclarationStatement v && !v.modifiers().contains(TokenType.KW_STATIC)) {
                    for (int i = 0; i < v.declarators().size(); i++) {
                        fieldTypes.add(v.type());
                    }
                }
            }
            ctors.add(fieldTypes);
        }
        return ctors;
    }

    // ==================== Generic Function / Method Resolution & Monomorphization ====================

    public GenericCallResult resolveAndInstantiateCall(
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            SemanticType expectedReturnType,
            Position callPos,
            TypeResolver callerResolver
    ) {
        if (templates.isEmpty()) {
            return new NoMatchGeneric(List.of(), false);
        }

        record ScoredCandidate(
                GenericFunctionTemplate template,
                List<SemanticType> resolvedTypeArgs,
                int score
        ) {
        }

        List<ScoredCandidate> matching = new ArrayList<>();
        boolean sawBoundError = false;
        boolean sawInferenceError = false;

        for (GenericFunctionTemplate tpl : templates) {
            if (!explicitTypeArgs.isEmpty() && explicitTypeArgs.size() != tpl.explicitTypeParamCount()) {
                continue;
            }
            if (!arityMatchesCall(tpl.declarationAst().parameters(), callArgs.size())) {
                continue;
            }

            List<SemanticType> inferredArgs = inferFunctionTypeArguments(
                    tpl, explicitTypeArgs, callArgs, expectedReturnType, callerResolver
            );
            if (inferredArgs == null) {
                sawInferenceError = true;
                continue;
            }

            boolean badArg = false;
            for (SemanticType a : inferredArgs) {
                if (a.isError() || a.isVoid() || (a instanceof CompositeSemanticType ac && ac.isAnnotation())) {
                    badArg = true;
                    break;
                }
            }
            if (badArg) {
                continue;
            }

            Map<String, SemanticType> bindings = buildBindings(
                    tpl.typeParameters(), inferredArgs, tpl.enclosingTypeBindings()
            );

            if (templates.size() == 1) {
                if (!validateTypeParameterBounds(
                        tpl.name(), tpl.typeParameters(), inferredArgs, bindings, callPos,
                        tpl.ownerModule(), tpl.ownerType(), null)) {
                    return new NoMatchGeneric(templates, true);
                }
            } else {
                if (!checkTypeParameterBoundsSilently(
                        tpl.typeParameters(), inferredArgs, bindings, tpl.ownerModule(), tpl.ownerType())) {
                    sawBoundError = true;
                    continue;
                }
            }

            int score = scoreInstantiatedCall(tpl, bindings, callArgs);
            if (score >= 0) {
                matching.add(new ScoredCandidate(tpl, inferredArgs, score));
            }
        }

        if (matching.isEmpty()) {
            if (templates.size() == 1) {
                GenericFunctionTemplate only = templates.getFirst();
                if (!explicitTypeArgs.isEmpty() && explicitTypeArgs.size() != only.explicitTypeParamCount()) {
                    model.diagnostics().error(
                            "E1010",
                            callPos,
                            "Generic function '" + only.name() + "' expects " + only.explicitTypeParamCount()
                                    + " type argument(s), got " + explicitTypeArgs.size() + "."
                    );
                    return new NoMatchGeneric(templates, true);
                }
                if (sawInferenceError) {
                    model.diagnostics().error(
                            "E1016",
                            callPos,
                            "Cannot infer type arguments for generic function '" + only.name()
                                    + "'; specify type arguments explicitly."
                    );
                    return new NoMatchGeneric(templates, true);
                }
            }
            if (sawBoundError) {
                model.diagnostics().error(
                        "E1013",
                        callPos,
                        "Type arguments do not satisfy generic bounds for '" + templates.getFirst().name() + "'."
                );
                return new NoMatchGeneric(templates, true);
            }
            return new NoMatchGeneric(templates, false);
        }

        int bestScore = Integer.MAX_VALUE;
        List<ScoredCandidate> best = new ArrayList<>();
        for (ScoredCandidate sc : matching) {
            if (sc.score() < bestScore) {
                bestScore = sc.score();
                best.clear();
                best.add(sc);
            } else if (sc.score() == bestScore) {
                best.add(sc);
            }
        }

        if (best.size() > 1) {
            List<ScoredCandidate> mostSpecific = new ArrayList<>();
            for (ScoredCandidate cand : best) {
                CompositeSemanticType candOwner = cand.template().ownerType();
                boolean shadowed = false;
                if (candOwner != null) {
                    for (ScoredCandidate other : best) {
                        if (other == cand) {
                            continue;
                        }
                        CompositeSemanticType otherOwner = other.template().ownerType();
                        if (otherOwner != null
                                && otherOwner != candOwner
                                && other.template().isStatic() == cand.template().isStatic()
                                && otherOwner.isSubtypeOf(candOwner)) {
                            shadowed = true;
                            break;
                        }
                    }
                }
                if (!shadowed) {
                    mostSpecific.add(cand);
                }
            }
            if (mostSpecific.size() == 1) {
                best = mostSpecific;
            } else {
                return new AmbiguousGeneric(mostSpecific.stream().map(ScoredCandidate::template).toList());
            }
        }

        ScoredCandidate winner = best.getFirst();
        FunctionSymbol concrete = instantiateFunction(winner.template(), winner.resolvedTypeArgs(), callPos);
        if (concrete == null) {
            return new NoMatchGeneric(templates, true);
        }
        return new ResolvedGeneric(concrete);
    }

    public FunctionSymbol instantiateFunction(
            GenericFunctionTemplate template,
            List<SemanticType> typeArgs,
            Position usePos
    ) {
        FnSpecKey key = new FnSpecKey(template, List.copyOf(typeArgs));
        FunctionSymbol cached = fnCache.get(key);
        if (cached != null) {
            return cached;
        }

        if (template.declaringModel() != model) {
            Optional<FunctionSymbol> fromDeclaring =
                    template.declaringModel().genericInstantiator().findCachedFunction(template, typeArgs);
            if (fromDeclaring.isPresent()) {
                FunctionSymbol existing = fromDeclaring.get();
                fnCache.put(key, existing);
                if (template.isMemberMethod()) {
                    model.recordMethodOwner(existing, template.ownerType(), template.isStatic());
                }
                model.registerExternalSymbol(existing, template.ownerModule());
                return existing;
            }
        }

        if (activeDepth >= MAX_INSTANTIATION_DEPTH) {
            model.diagnostics().error(
                    "E1015",
                    usePos,
                    "Generic instantiation depth limit exceeded while instantiating '"
                            + formatSpecializedName(template.name(), typeArgs) + "'."
            );
            return null;
        }

        Map<String, SemanticType> bindings = buildBindings(
                template.typeParameters(), typeArgs, template.enclosingTypeBindings()
        );

        activeDepth++;
        model.pushTemplateContext(template.declaringModel());
        try {
            FunctionDeclarationStatement clonedAst = AstCloner.cloneAsConcreteFunction(template.declarationAst());
            TypeResolver resolver = new TypeResolver(model, bindings);

            SemanticType logicalRetType = resolver.resolve(clonedAst.returnType());
            SemanticType retType = logicalRetType;
            SemanticModel.AsyncCallableInfo asyncSpecInfo = null;
            if (template.modifiers().contains(TokenType.KW_ASYNC) && !logicalRetType.isError()) {
                SemanticType elemType = logicalRetType.isVoid() ? BuiltinTypes.UNIT : logicalRetType;
                SemanticType prom = instantiateType(BuiltinTypes.PROMISE_TEMPLATE, List.of(elemType), usePos);
                SemanticType poll = instantiateType(BuiltinTypes.POLL_TEMPLATE, List.of(elemType), usePos);
                if (prom instanceof CompositeSemanticType promComp && poll instanceof CompositeSemanticType pollComp) {
                    retType = promComp;
                    asyncSpecInfo = new SemanticModel.AsyncCallableInfo(logicalRetType, elemType, promComp, pollComp);
                } else {
                    retType = ErrorType.INSTANCE;
                }
            }
            List<SemanticType> paramTypes = new ArrayList<>(clonedAst.parameters().size());
            List<String> paramNames = new ArrayList<>(clonedAst.parameters().size());
            boolean variadic = false;
            for (Parameter p : clonedAst.parameters()) {
                SemanticType pType = resolver.resolve(p.type());
                if (pType.isVoid()) {
                    model.diagnostics().error("E2007", p.type().pos(), "Parameter '" + p.name().lexeme() + "' cannot have type 'void'.");
                    pType = ErrorType.INSTANCE;
                }
                for (TokenType mod : p.modifiers()) {
                    if (mod == TokenType.KW_CONST) {
                        continue;
                    }
                    if (mod == TokenType.KW_WEAK) {
                        SemanticType effType = p.variadic() ? new SliceSemanticType(pType) : pType;
                        boolean weakOk = effType.isError()
                                || effType instanceof ManagedRefSemanticType
                                || effType == ObjectSemanticType.INSTANCE
                                || effType instanceof DummySemanticType
                                || (effType instanceof CompositeSemanticType comp && comp.isReferenceType());
                        if (!weakOk) {
                            model.diagnostics().error(
                                    "E3045",
                                    p.name().pos(),
                                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
                            );
                        }
                        continue;
                    }
                    model.diagnostics().error(
                            "E2030",
                            p.name().pos(),
                            "Modifier '" + mod.lexeme + "' is not allowed on function parameter '" + p.name().lexeme() + "'."
                    );
                }
                paramTypes.add(pType);
                paramNames.add(p.name().lexeme());
                if (p.variadic()) {
                    variadic = true;
                }
            }

            List<CompositeSemanticType> thrownTypes = new ArrayList<>();
            for (MarType thrownAst : clonedAst.thrownTypes()) {
                SemanticType tRes = resolver.resolve(thrownAst);
                if (BuiltinTypes.isThrowable(tRes)) {
                    thrownTypes.add((CompositeSemanticType) tRes);
                }
            }

            FunctionSemanticType sig = new FunctionSemanticType(retType, paramTypes, variadic);
            String specializedFnName = formatSpecializedName(template.name(), typeArgs);
            FunctionSymbol.InlineMode genInline = DeclarationCollector.resolveInlineMode(clonedAst.annotations());
            FunctionSymbol concreteSym = new FunctionSymbol(
                    specializedFnName,
                    sig,
                    paramNames,
                    template.modifiers(),
                    template.declarationPos(),
                    clonedAst.body() != null,
                    thrownTypes,
                    false,
                    genInline
            );

            List<SemanticModel.GenericHasBinding> hasBindings = new ArrayList<>();
            if (template.isMemberMethod() && template.ownerType() != null) {
                hasBindings.addAll(model.getTypeHasBindings(template.ownerType()));
            }
            collectGenericHasBindingsSilently(
                    template.typeParameters(), typeArgs, bindings,
                    template.ownerModule(), template.ownerType(), hasBindings
            );
            model.recordSpecializationHasBindings(clonedAst, hasBindings);

            fnCache.put(key, concreteSym);
            model.recordSymbol(clonedAst, concreteSym);
            if (asyncSpecInfo != null) {
                model.recordAsyncCallable(concreteSym, asyncSpecInfo);
            }
            if (template.isMemberMethod()) {
                model.recordMethodOwner(concreteSym, template.ownerType(), template.isStatic());
            }
            if (!template.ownerModule().equals(model.moduleId())) {
                model.registerExternalSymbol(concreteSym, template.ownerModule());
            }

            if (template.declaringModel() != null) {
                template.declaringModel().getDocComment(template).ifPresent(doc -> model.recordDocComment(concreteSym, doc));
            }
            model.recordFunctionSpecialization(new GenericSpecialization.FunctionSpecialization(
                    template, typeArgs, concreteSym, clonedAst, bindings
            ));
            return concreteSym;
        } finally {
            model.popTemplateContext(template.declaringModel());
            activeDepth--;
            if (activeDepth == 0 && !deferLayoutToCollectionPass && !pendingLayoutTypes.isEmpty()) {
                flushPendingLayouts();
            }
        }
    }

    // ==================== Bound Validation ====================

    private boolean validateTypeParameterBounds(
            String ownerName,
            List<TypeParameter> typeParams,
            List<SemanticType> typeArgs,
            Map<String, SemanticType> bindings,
            Position usePos,
            ModuleId callerModule,
            CompositeSemanticType callerType,
            List<SemanticModel.GenericHasBinding> bindingSink
    ) {
        TypeResolver boundResolver = new TypeResolver(model, bindings);
        boolean allOk = true;

        for (int i = 0; i < typeParams.size(); i++) {
            TypeParameter tp = typeParams.get(i);
            SemanticType arg = typeArgs.get(i);
            if (arg.isError()) {
                continue;
            }
            if (tp.hasBounds()) {
                if (tp.boundKind() == TypeParameter.BoundKind.EXTENDS) {
                    for (MarType boundAst : tp.bounds()) {
                        SemanticType boundType = boundResolver.resolve(boundAst);
                        if (!boundType.isError() && !satisfiesUpperBound(arg, boundType)) {
                            model.diagnostics().error(
                                    "E1013",
                                    usePos,
                                    "Type argument '" + arg.displayName() + "' for type parameter '" + tp.name().lexeme()
                                            + "' of '" + ownerName + "' does not satisfy bound 'extends "
                                            + boundType.displayName() + "'."
                            );
                            allOk = false;
                        }
                    }
                } else if (tp.boundKind() == TypeParameter.BoundKind.SUPER) {
                    SemanticType boundType = boundResolver.resolve(tp.bounds().getFirst());
                    if (!boundType.isError() && !satisfiesLowerBound(arg, boundType)) {
                        model.diagnostics().error(
                                "E1014",
                                usePos,
                                "Type argument '" + arg.displayName() + "' for type parameter '" + tp.name().lexeme()
                                        + "' of '" + ownerName + "' does not satisfy bound 'super "
                                        + boundType.displayName() + "'."
                        );
                        allOk = false;
                    }
                }
            }
            if (tp.hasHasConstraints()) {
                for (TypeParameter.HasConstraint hc : tp.hasConstraints()) {
                    SemanticType attrType = boundResolver.resolve(hc.attributeType());
                    if (attrType.isError()) {
                        allOk = false;
                        continue;
                    }
                    if (attrType.isVoid()) {
                        model.diagnostics().error("E3064", hc.attributeType().pos(), "Generic 'has' constraint cannot use attribute type 'void'.");
                        allOk = false;
                        continue;
                    }
                    HasResolution res = StaticHasResolver.resolveForConstraint(
                            arg, attrType, true, hc.writable(), callerModule, callerType, model
                    );
                    if (res.kind() == HasResolution.Kind.ALWAYS_FALSE) {
                        model.diagnostics().error(
                                "E1019",
                                usePos,
                                "Type argument '" + arg.displayName() + "' for type parameter '" + tp.name().lexeme()
                                        + "' of '" + ownerName + "' does not satisfy constraint 'has"
                                        + (hc.writable() ? " set " : " ") + attrType.displayName() + "'."
                        );
                        allOk = false;
                    } else if (bindingSink != null && hc.hasBinding() && res.resolvedOwner() != null) {
                        bindingSink.add(new SemanticModel.GenericHasBinding(
                                tp.name().lexeme(),
                                res.resolvedOwner(),
                                hc.bindingName().lexeme(),
                                attrType,
                                hc.writable(),
                                res
                        ));
                    }
                }
            }
        }
        return allOk;
    }

    private boolean checkTypeParameterBoundsSilently(
            List<TypeParameter> typeParams,
            List<SemanticType> typeArgs,
            Map<String, SemanticType> bindings,
            ModuleId callerModule,
            CompositeSemanticType callerType
    ) {
        TypeResolver boundResolver = new TypeResolver(model, bindings);
        for (int i = 0; i < typeParams.size(); i++) {
            TypeParameter tp = typeParams.get(i);
            SemanticType arg = typeArgs.get(i);
            if (arg.isError()) {
                continue;
            }
            if (tp.hasBounds()) {
                if (tp.boundKind() == TypeParameter.BoundKind.EXTENDS) {
                    for (MarType boundAst : tp.bounds()) {
                        SemanticType boundType = boundResolver.resolve(boundAst);
                        if (!boundType.isError() && !satisfiesUpperBound(arg, boundType)) {
                            return false;
                        }
                    }
                } else if (tp.boundKind() == TypeParameter.BoundKind.SUPER) {
                    SemanticType boundType = boundResolver.resolve(tp.bounds().getFirst());
                    if (!boundType.isError() && !satisfiesLowerBound(arg, boundType)) {
                        return false;
                    }
                }
            }
            if (tp.hasHasConstraints()) {
                for (TypeParameter.HasConstraint hc : tp.hasConstraints()) {
                    SemanticType attrType = boundResolver.resolve(hc.attributeType());
                    if (attrType.isError() || attrType.isVoid()) {
                        return false;
                    }
                    HasResolution res = StaticHasResolver.resolveForConstraint(
                            arg, attrType, true, hc.writable(), callerModule, callerType, model
                    );
                    if (res.kind() == HasResolution.Kind.ALWAYS_FALSE) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void collectGenericHasBindingsSilently(
            List<TypeParameter> typeParams,
            List<SemanticType> typeArgs,
            Map<String, SemanticType> bindings,
            ModuleId callerModule,
            CompositeSemanticType callerType,
            List<SemanticModel.GenericHasBinding> bindingSink
    ) {
        TypeResolver boundResolver = new TypeResolver(model, bindings);
        for (int i = 0; i < typeParams.size(); i++) {
            TypeParameter tp = typeParams.get(i);
            if (!tp.hasHasConstraints()) continue;
            SemanticType arg = typeArgs.get(i);
            if (arg.isError()) continue;
            for (TypeParameter.HasConstraint hc : tp.hasConstraints()) {
                if (!hc.hasBinding()) continue;
                SemanticType attrType = boundResolver.resolve(hc.attributeType());
                if (attrType.isError() || attrType.isVoid()) continue;
                HasResolution res = StaticHasResolver.resolveForConstraint(
                        arg, attrType, true, hc.writable(), callerModule, callerType, model
                );
                if (res.kind() != HasResolution.Kind.ALWAYS_FALSE && res.resolvedOwner() != null) {
                    bindingSink.add(new SemanticModel.GenericHasBinding(
                            tp.name().lexeme(),
                            res.resolvedOwner(),
                            hc.bindingName().lexeme(),
                            attrType,
                            hc.writable(),
                            res
                    ));
                }
            }
        }
    }

    public static boolean satisfiesUpperBound(SemanticType arg, SemanticType upperBound) {
        if (arg.isError() || upperBound.isError()) {
            return true;
        }
        if (arg.equals(upperBound)) {
            return true;
        }
        if (upperBound == ObjectSemanticType.INSTANCE) {
            return arg == ObjectSemanticType.INSTANCE
                    || (arg instanceof CompositeSemanticType ac && ac.isReferenceType());
        }
        if (upperBound instanceof CompositeSemanticType bc && arg instanceof CompositeSemanticType ac) {
            return ac.isSubtypeOf(bc)
                    || (bc.isInterface() && BuiltinTypes.satisfiesBuiltInEnumProtocol(ac, bc));
        }
        if (upperBound instanceof CompositeSemanticType bc && bc.isInterface()
                && arg instanceof ManagedRefSemanticType(SemanticType target)
                && target instanceof CompositeSemanticType ac && ac.isValueType()) {
            return ac.isSubtypeOf(bc);
        }
        if (upperBound instanceof CompositeSemanticType bc && bc.isInterface()
                && BuiltinTypes.satisfiesNumericProtocol(arg, bc)) {
            return true;
        }
        if (upperBound instanceof CompositeSemanticType bc && bc.isInterface()
                && BuiltinTypes.satisfiesBuiltInArrayProtocol(arg, bc)) {
            return true;
        }
        if (upperBound instanceof CompositeSemanticType bc && bc.isInterface()
                && (BuiltinTypes.satisfiesBuiltInComparableProtocol(arg, bc)
                || BuiltinTypes.satisfiesCompanionInterface(arg, bc))) {
            return true;
        }
        if (upperBound instanceof CompositeSemanticType bc && bc.isInterface()
                && BuiltinTypes.isSamConvertible(bc, arg)) {
            return true;
        }
        return false;
    }

    public static boolean satisfiesLowerBound(SemanticType arg, SemanticType lowerBound) {
        return satisfiesUpperBound(lowerBound, arg);
    }

    // ==================== Unification & Scoring ====================

    private boolean arityMatchesCall(List<Parameter> params, int argCount) {
        if (params.isEmpty()) {
            return argCount == 0;
        }
        boolean variadic = params.getLast().variadic();
        if (!variadic) {
            return argCount == params.size();
        }
        return argCount >= params.size() - 1;
    }

    private List<SemanticType> inferFunctionTypeArguments(
            GenericFunctionTemplate template,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            SemanticType expectedReturnType,
            TypeResolver callerResolver
    ) {
        List<TypeParameter> allTps = template.typeParameters();
        Set<String> inferSet = new LinkedHashSet<>();
        Map<String, SemanticType> inferred = new LinkedHashMap<>();

        for (int i = 0; i < allTps.size(); i++) {
            String tpName = allTps.get(i).name().lexeme();
            if (i < explicitTypeArgs.size()) {
                inferred.put(tpName, explicitTypeArgs.get(i));
            } else {
                inferSet.add(tpName);
            }
        }

        TypeResolver unifiedResolver = callerResolver.withBindings(
                mergeMaps(template.enclosingTypeBindings(), inferred)
        );

        List<Parameter> params = template.declarationAst().parameters();
        int fixedCount = (!params.isEmpty() && params.getLast().variadic()) ? params.size() - 1 : params.size();

        for (int i = 0; i < fixedCount && i < callArgs.size(); i++) {
            unifyType(params.get(i).type(), callArgs.get(i).type(), inferSet, inferred, unifiedResolver);
        }
        if (fixedCount < params.size()) {
            MarType varElemPat = params.getLast().type();
            if (callArgs.size() == params.size()
                    && callArgs.getLast().type() instanceof SliceSemanticType) {
                unifyType(new ArrayType(varElemPat), callArgs.getLast().type(), inferSet, inferred, unifiedResolver);
            } else {
                for (int i = fixedCount; i < callArgs.size(); i++) {
                    unifyType(varElemPat, callArgs.get(i).type(), inferSet, inferred, unifiedResolver);
                }
            }
        }

        if (inferred.size() < allTps.size() && expectedReturnType != null && !expectedReturnType.isError()) {
            unifyType(template.declarationAst().returnType(), expectedReturnType, inferSet, inferred, unifiedResolver);
        }

        if (inferred.size() < allTps.size()) {
            return null;
        }

        List<SemanticType> ordered = new ArrayList<>(allTps.size());
        for (TypeParameter tp : allTps) {
            ordered.add(inferred.get(tp.name().lexeme()));
        }
        return ordered;
    }

    private boolean unifyType(
            MarType pattern,
            SemanticType actual,
            Set<String> inferParams,
            Map<String, SemanticType> inferred,
            TypeResolver resolver
    ) {
        if (actual == null || actual.isError() || actual == NullType.INSTANCE) {
            return true;
        }

        return switch (pattern) {
            case SimpleType st -> {
                if (!st.isQualified() && inferParams.contains(st.type().lexeme())) {
                    String name = st.type().lexeme();
                    SemanticType existing = inferred.get(name);
                    if (existing == null) {
                        inferred.put(name, actual);
                        yield true;
                    }
                    SemanticType unified = unifyConcreteTypes(existing, actual);
                    if (unified == null) {
                        yield false;
                    }
                    inferred.put(name, unified);
                    yield true;
                }
                yield true;
            }
            case QualifiedType qt -> unifyType(qt.baseType(), QualifiedSemanticType.unwrap(actual), inferParams, inferred, resolver);
            case OptionalType opt -> actual instanceof OptionalSemanticType(SemanticType inner)
                    && unifyType(opt.baseType(), inner, inferParams, inferred, resolver);
            case PointerType ptr -> actual instanceof PointerSemanticType(SemanticType pointee)
                    && unifyType(ptr.baseType(), QualifiedSemanticType.unwrap(pointee), inferParams, inferred, resolver);
            case ArrayType arr -> {
                if (arr.isRectangular()) {
                    yield actual instanceof RectangularArraySemanticType(SemanticType elem, int rank)
                            && rank == arr.rank()
                            && unifyType(arr.baseType(), elem, inferParams, inferred, resolver);
                }
                yield actual instanceof SliceSemanticType(SemanticType elem)
                        && unifyType(arr.baseType(), elem, inferParams, inferred, resolver);
            }
            case ManagedReferenceType mref -> {
                if (actual instanceof ManagedRefSemanticType(SemanticType target)) {
                    yield unifyType(mref.baseType(), target, inferParams, inferred, resolver);
                }
                if (mref.baseType() instanceof FunctionType fnPat && actual instanceof FunctionSemanticType fnAct) {
                    yield unifyType(fnPat, fnAct, inferParams, inferred, resolver);
                }
                yield false;
            }
            case FunctionType fnPat -> {
                if (!(actual instanceof FunctionSemanticType fnAct)) {
                    yield false;
                }
                if (fnPat.parameterTypes().size() != fnAct.parameterTypes().size()) {
                    yield false;
                }
                if (!unifyType(fnPat.returnType(), fnAct.returnType(), inferParams, inferred, resolver)) {
                    yield false;
                }
                for (int i = 0; i < fnPat.parameterTypes().size(); i++) {
                    if (!unifyType(fnPat.parameterTypes().get(i), fnAct.parameterTypes().get(i), inferParams, inferred, resolver)) {
                        yield false;
                    }
                }
                yield true;
            }
            case ParameterizedType pt -> {
                if (!(pt.baseType() instanceof SimpleType baseSimple)) {
                    yield false;
                }
                // Built-in Slice<T> unification
                if (!baseSimple.isQualified() && "Slice".equals(baseSimple.type().lexeme())
                        && pt.parameterTypes().size() == 1) {
                    if (actual instanceof SliceViewSemanticType(SemanticType elem)) {
                        yield unifyType(pt.parameterTypes().getFirst(), elem, inferParams, inferred, resolver);
                    }
                    if (actual instanceof SliceSemanticType(SemanticType elem)) {
                        yield unifyType(pt.parameterTypes().getFirst(), elem, inferParams, inferred, resolver);
                    }
                    if (actual instanceof FixedArraySemanticType(SemanticType elem, long _)) {
                        yield unifyType(pt.parameterTypes().getFirst(), elem, inferParams, inferred, resolver);
                    }
                }
                Optional<GenericTypeTemplate> tplOpt = resolver.resolveGenericTypeTemplate(baseSimple);
                if (tplOpt.isEmpty()) {
                    yield false;
                }
                GenericTypeTemplate targetTpl = tplOpt.get();
                // Built-in arrays/slices/views unifying with Indexable/WritableIndexable/Sliceable/WritableSliceable
                Optional<SemanticType> builtInElem = BuiltinTypes.builtInArrayElementType(actual);
                if (builtInElem.isPresent() && BuiltinTypes.isProtocolTemplate(targetTpl)) {
                    if ((targetTpl == BuiltinTypes.INDEXABLE_TEMPLATE || targetTpl == BuiltinTypes.WRITABLE_INDEXABLE_TEMPLATE)
                            && pt.parameterTypes().size() == 2) {
                        yield unifyType(pt.parameterTypes().get(0), PrimitiveType.ULONG, inferParams, inferred, resolver)
                                && unifyType(pt.parameterTypes().get(1), builtInElem.get(), inferParams, inferred, resolver);
                    }
                    if ((targetTpl == BuiltinTypes.SLICEABLE_TEMPLATE || targetTpl == BuiltinTypes.WRITABLE_SLICEABLE_TEMPLATE)
                            && pt.parameterTypes().size() == 1) {
                        yield unifyType(pt.parameterTypes().get(0), builtInElem.get(), inferParams, inferred, resolver);
                    }
                    yield false;
                }
                if (targetTpl == BuiltinTypes.COMPARABLE_TEMPLATE
                        && pt.parameterTypes().size() == 1
                        && BuiltinTypes.isBuiltInComparable(actual)) {
                    yield unifyType(pt.parameterTypes().getFirst(), actual, inferParams, inferred, resolver);
                }
                FunctionSemanticType fnActForSam = switch (actual) {
                    case FunctionSemanticType fn -> fn;
                    case ManagedRefSemanticType(SemanticType inner) when inner instanceof FunctionSemanticType fn -> fn;
                    default -> null;
                };
                if (fnActForSam != null && targetTpl.kind() == CompositeSemanticType.Kind.INTERFACE) {
                    yield unifySamTemplateWithFunction(pt, targetTpl, fnActForSam, inferParams, inferred, resolver);
                }
                CompositeSemanticType actualComp = switch (actual) {
                    case CompositeSemanticType c -> c;
                    case ManagedRefSemanticType(SemanticType inner) when inner instanceof CompositeSemanticType c -> c;
                    default -> BuiltinTypes.primitiveCompanionOf(actual);
                };
                if (actualComp == null) {
                    yield false;
                }
                CompositeSemanticType match = findSpecializationInHierarchy(actualComp, targetTpl);
                if (match == null || match.genericTypeArguments().size() != pt.parameterTypes().size()) {
                    yield false;
                }
                for (int i = 0; i < pt.parameterTypes().size(); i++) {
                    if (!unifyType(pt.parameterTypes().get(i), match.genericTypeArguments().get(i), inferParams, inferred, resolver)) {
                        yield false;
                    }
                }
                yield true;
            }
            default -> true;
        };
    }

    public Optional<AnalysisContext.LambdaTargetHint> inferLambdaTargetHint(
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> partialArgs,
            int totalArgCount,
            int lambdaArgIndex,
            int lambdaParamCount,
            SemanticType expectedReturnType,
            TypeResolver callerResolver
    ) {
        for (GenericFunctionTemplate tpl : templates) {
            if (!explicitTypeArgs.isEmpty() && explicitTypeArgs.size() != tpl.explicitTypeParamCount()) {
                continue;
            }
            if (!arityMatchesCall(tpl.declarationAst().parameters(), totalArgCount)) {
                continue;
            }
            List<TypeParameter> allTps = tpl.typeParameters();
            Set<String> inferSet = new LinkedHashSet<>();
            Map<String, SemanticType> inferred = new LinkedHashMap<>();
            for (int i = 0; i < allTps.size(); i++) {
                String tpName = allTps.get(i).name().lexeme();
                if (i < explicitTypeArgs.size()) {
                    inferred.put(tpName, explicitTypeArgs.get(i));
                } else {
                    inferSet.add(tpName);
                }
            }
            TypeResolver unifiedResolver = callerResolver.withBindings(
                    mergeMaps(tpl.enclosingTypeBindings(), inferred)
            );
            List<Parameter> params = tpl.declarationAst().parameters();
            int fixedCount = (!params.isEmpty() && params.getLast().variadic()) ? params.size() - 1 : params.size();
            for (int i = 0; i < fixedCount && i < partialArgs.size(); i++) {
                OverloadResolver.CallArgument pa = partialArgs.get(i);
                if (pa != null) {
                    unifyType(params.get(i).type(), pa.type(), inferSet, inferred, unifiedResolver);
                }
            }
            if (expectedReturnType != null && !expectedReturnType.isError()) {
                unifyType(tpl.declarationAst().returnType(), expectedReturnType, inferSet, inferred, unifiedResolver);
            }

            MarType targetParamAst = lambdaArgIndex < fixedCount
                    ? params.get(lambdaArgIndex).type()
                    : params.getLast().type();
            Map<String, SemanticType> knownBindings = mergeMaps(tpl.enclosingTypeBindings(), inferred);
            Optional<AnalysisContext.LambdaTargetHint> hint = extractLambdaHintFromAstType(
                    targetParamAst, knownBindings, lambdaParamCount, callerResolver
            );
            if (hint.isPresent()) {
                return hint;
            }
        }
        return Optional.empty();
    }

    private Optional<AnalysisContext.LambdaTargetHint> extractLambdaHintFromAstType(
            MarType paramAst,
            Map<String, SemanticType> knownBindings,
            int lambdaParamCount,
            TypeResolver callerResolver
    ) {
        MarType unwrapped = paramAst;
        if (unwrapped instanceof ManagedReferenceType mref && mref.baseType() instanceof FunctionType) {
            unwrapped = mref.baseType();
        }
        if (unwrapped instanceof FunctionType fnAst) {
            if (fnAst.parameterTypes().size() != lambdaParamCount) {
                return Optional.empty();
            }
            List<SemanticType> resolvedParams = new ArrayList<>(lambdaParamCount);
            for (MarType pAst : fnAst.parameterTypes()) {
                resolvedParams.add(tryResolvePartially(pAst, knownBindings, callerResolver));
            }
            SemanticType resolvedRet = tryResolvePartially(fnAst.returnType(), knownBindings, callerResolver);
            return Optional.of(new AnalysisContext.LambdaTargetHint(resolvedParams, resolvedRet));
        }
        if (unwrapped instanceof SimpleType st) {
            SemanticType resolved = tryResolvePartially(st, knownBindings, callerResolver);
            if (resolved instanceof CompositeSemanticType comp && comp.isInterface()) {
                Optional<FunctionSymbol> samOpt = BuiltinTypes.findSamMethod(comp);
                if (samOpt.isPresent() && samOpt.get().signature().parameterTypes().size() == lambdaParamCount) {
                    FunctionSemanticType sig = samOpt.get().signature();
                    return Optional.of(new AnalysisContext.LambdaTargetHint(sig.parameterTypes(), sig.returnType()));
                }
            }
            return Optional.empty();
        }
        if (unwrapped instanceof ParameterizedType pt && pt.baseType() instanceof SimpleType baseSimple) {
            Optional<GenericTypeTemplate> tplOpt = callerResolver.resolveGenericTypeTemplate(baseSimple);
            if (tplOpt.isEmpty() || tplOpt.get().kind() != CompositeSemanticType.Kind.INTERFACE) {
                return Optional.empty();
            }
            GenericTypeTemplate ifaceTpl = tplOpt.get();
            Optional<FunctionDeclarationStatement> samAstOpt = findTemplateSamAstMethod(ifaceTpl);
            if (samAstOpt.isEmpty() || samAstOpt.get().parameters().size() != lambdaParamCount) {
                return Optional.empty();
            }
            FunctionDeclarationStatement samAst = samAstOpt.get();
            Map<String, MarType> subst = buildAstSubstitution(ifaceTpl, pt);
            List<SemanticType> resolvedParams = new ArrayList<>(lambdaParamCount);
            for (Parameter sp : samAst.parameters()) {
                MarType subbed = substituteAstType(sp.type(), subst);
                resolvedParams.add(tryResolvePartially(subbed, knownBindings, callerResolver));
            }
            MarType subbedRet = substituteAstType(samAst.returnType(), subst);
            SemanticType resolvedRet = tryResolvePartially(subbedRet, knownBindings, callerResolver);
            return Optional.of(new AnalysisContext.LambdaTargetHint(resolvedParams, resolvedRet));
        }
        return Optional.empty();
    }

    private SemanticType tryResolvePartially(MarType astType, Map<String, SemanticType> bindings, TypeResolver baseResolver) {
        if (astType == null || containsUnboundTypeVar(astType, bindings, baseResolver)) {
            return null;
        }
        SemanticType res = baseResolver.withBindings(bindings).resolve(astType);
        return res.isError() ? null : res;
    }

    private boolean containsUnboundTypeVar(MarType ast, Map<String, SemanticType> bindings, TypeResolver baseResolver) {
        return switch (ast) {
            case SimpleType st -> {
                if (st.isPrimitive() || st.isQualified()) yield false;
                String name = st.type().lexeme();
                if (bindings.containsKey(name)) yield false;
                if ("string".equals(name) || "object".equals(name) || "dummy".equals(name)) yield false;
                boolean knownType = model.moduleScope().resolveType(name).isPresent()
                        || !model.resolveImportedTypes(name).isEmpty()
                        || model.resolveLocalGenericType(name).isPresent()
                        || model.resolveBuiltinGenericType(name).isPresent();
                yield !knownType;
            }
            case PointerType p -> containsUnboundTypeVar(p.baseType(), bindings, baseResolver);
            case ManagedReferenceType m -> containsUnboundTypeVar(m.baseType(), bindings, baseResolver);
            case ArrayType a -> containsUnboundTypeVar(a.baseType(), bindings, baseResolver);
            case ParameterizedType pt -> pt.parameterTypes().stream()
                    .anyMatch(a -> containsUnboundTypeVar(a, bindings, baseResolver));
            case MemberType mt -> containsUnboundTypeVar(mt.owner(), bindings, baseResolver);
            case QualifiedType qt -> containsUnboundTypeVar(qt.baseType(), bindings, baseResolver);
            case OptionalType opt -> containsUnboundTypeVar(opt.baseType(), bindings, baseResolver);
            case FunctionType ft -> containsUnboundTypeVar(ft.returnType(), bindings, baseResolver)
                    || ft.parameterTypes().stream().anyMatch(p -> containsUnboundTypeVar(p, bindings, baseResolver));
            default -> false;
        };
    }

    private boolean unifySamTemplateWithFunction(
            ParameterizedType pt,
            GenericTypeTemplate targetTpl,
            FunctionSemanticType fnAct,
            Set<String> inferParams,
            Map<String, SemanticType> inferred,
            TypeResolver resolver
    ) {
        Optional<FunctionDeclarationStatement> samAstOpt = findTemplateSamAstMethod(targetTpl);
        if (samAstOpt.isEmpty()) {
            return false;
        }
        FunctionDeclarationStatement samAst = samAstOpt.get();
        if (samAst.parameters().size() != fnAct.parameterTypes().size()) {
            return false;
        }
        Map<String, MarType> subst = buildAstSubstitution(targetTpl, pt);
        for (int i = 0; i < samAst.parameters().size(); i++) {
            MarType patParam = substituteAstType(samAst.parameters().get(i).type(), subst);
            if (!unifyType(patParam, fnAct.parameterTypes().get(i), inferParams, inferred, resolver)) {
                return false;
            }
        }
        MarType patRet = substituteAstType(samAst.returnType(), subst);
        return unifyType(patRet, fnAct.returnType(), inferParams, inferred, resolver);
    }

    private static Optional<FunctionDeclarationStatement> findTemplateSamAstMethod(GenericTypeTemplate tpl) {
        if (!(tpl.declarationAst() instanceof InterfaceDeclarationStatement iface)
                || !iface.extendedInterfaces().isEmpty()) {
            return Optional.empty();
        }
        List<FunctionDeclarationStatement> abstracts = new ArrayList<>();
        for (Statement m : iface.members()) {
            if (m instanceof FunctionDeclarationStatement fn
                    && !fn.modifiers().contains(TokenType.KW_STATIC)
                    && !fn.modifiers().contains(TokenType.KW_PRIVATE)
                    && !fn.modifiers().contains(TokenType.KW_DEFAULT)
                    && fn.body() == null) {
                abstracts.add(fn);
            }
        }
        return abstracts.size() == 1 ? Optional.of(abstracts.getFirst()) : Optional.empty();
    }

    private static Map<String, MarType> buildAstSubstitution(GenericTypeTemplate tpl, ParameterizedType pt) {
        Map<String, MarType> map = new LinkedHashMap<>();
        int n = Math.min(tpl.typeParameters().size(), pt.parameterTypes().size());
        for (int i = 0; i < n; i++) {
            map.put(tpl.typeParameters().get(i).name().lexeme(), pt.parameterTypes().get(i));
        }
        return map;
    }

    private static MarType substituteAstType(MarType ast, Map<String, MarType> subst) {
        return switch (ast) {
            case SimpleType st when !st.isPrimitive() && !st.isQualified() && subst.containsKey(st.type().lexeme()) ->
                    subst.get(st.type().lexeme());
            case PointerType p -> new PointerType(substituteAstType(p.baseType(), subst));
            case ManagedReferenceType m -> new ManagedReferenceType(substituteAstType(m.baseType(), subst));
            case ArrayType a -> new ArrayType(
                    substituteAstType(a.baseType(), subst),
                    a.sizeToken(),
                    a.closeBracketToken(),
                    a.rank()
            );
            case ParameterizedType pt -> new ParameterizedType(
                    pt.baseType(),
                    pt.parameterTypes().stream().map(a -> substituteAstType(a, subst)).toList()
            );
            case MemberType mt -> new MemberType(substituteAstType(mt.owner(), subst), mt.name());
            case QualifiedType qt -> new QualifiedType(substituteAstType(qt.baseType(), subst), qt.isConst(), qt.isWeak(), qt.pos());
            case OptionalType opt -> new OptionalType(substituteAstType(opt.baseType(), subst), opt.questionToken());
            case FunctionType ft -> new FunctionType(
                    substituteAstType(ft.returnType(), subst),
                    ft.parameterTypes().stream().map(p -> substituteAstType(p, subst)).toList(),
                    ft.variadic()
            );
            default -> ast;
        };
    }

    private CompositeSemanticType findSpecializationInHierarchy(
            CompositeSemanticType start,
            GenericTypeTemplate targetTemplate
    ) {
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        CompositeSemanticType cur = start;
        while (cur != null && visited.add(cur)) {
            if (cur.genericTemplate().map(t -> t == targetTemplate).orElse(false)) {
                return cur;
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : start.allSuperInterfaces()) {
            if (iface.genericTemplate().map(t -> t == targetTemplate).orElse(false)) {
                return iface;
            }
        }
        return null;
    }

    private SemanticType unifyConcreteTypes(SemanticType a, SemanticType b) {
        if (a.equals(b)) return a;
        if (TypeCompatibility.isAssignable(a, b, null, false)) return a;
        if (TypeCompatibility.isAssignable(b, a, null, false)) return b;
        Optional<PrimitiveType> commonNum = TypeCompatibility.commonNumericType(a, b);
        if (commonNum.isPresent()) return commonNum.get();
        if (a instanceof CompositeSemanticType ac && ac.isClass()
                && b instanceof CompositeSemanticType bc && bc.isClass()) {
            Set<CompositeSemanticType> anc = Collections.newSetFromMap(new IdentityHashMap<>());
            CompositeSemanticType cur = ac;
            while (cur != null && anc.add(cur)) {
                cur = cur.superClass().orElse(null);
            }
            cur = bc;
            while (cur != null) {
                if (anc.contains(cur)) return cur;
                cur = cur.superClass().orElse(null);
            }
            return ObjectSemanticType.INSTANCE;
        }
        return null;
    }

    private int scoreInstantiatedCall(
            GenericFunctionTemplate template,
            Map<String, SemanticType> bindings,
            List<OverloadResolver.CallArgument> callArgs
    ) {
        TypeResolver resolver = new TypeResolver(model, bindings);
        List<Parameter> params = template.declarationAst().parameters();
        boolean variadic = !params.isEmpty() && params.getLast().variadic();
        int fixedCount = variadic ? params.size() - 1 : params.size();

        int totalCost = 0;
        for (int i = 0; i < fixedCount; i++) {
            SemanticType expected = resolver.resolve(params.get(i).type());
            int cost = scoreArg(expected, callArgs.get(i));
            if (cost < 0) return -1;
            totalCost += cost;
        }
        if (variadic) {
            SemanticType elemType = resolver.resolve(params.getLast().type());
            if (callArgs.size() == params.size()
                    && callArgs.getLast().type().equals(new SliceSemanticType(elemType))) {
                totalCost += 1;
            } else {
                totalCost += 100;
                for (int i = fixedCount; i < callArgs.size(); i++) {
                    int cost = scoreArg(elemType, callArgs.get(i));
                    if (cost < 0) return -1;
                    totalCost += cost;
                }
            }
        }
        return totalCost;
    }

    private int scoreArg(SemanticType expected, OverloadResolver.CallArgument arg) {
        SemanticType source = arg.type();
        if (expected.isError() || source.isError()) return 0;
        if (expected.equals(source)) return 0;
        if (source == NullType.INSTANCE) return expected.isNullable() ? 1 : -1;
        if (arg.intLiteralRange() != null
                && expected instanceof PrimitiveType tp && tp.isInteger()
                && source instanceof PrimitiveType sp && (sp.isInteger() || sp.isChar())) {
            return arg.intLiteralRange().fitsIn(tp) ? 1 : -1;
        }
        if (arg.floatLiteral() != null
                && expected instanceof PrimitiveType tp && tp.isFloating()
                && source instanceof PrimitiveType sp && sp.isFloating()) {
            return arg.floatLiteral().fitsFloat(tp) ? 1 : -1;
        }
        if (TypeCompatibility.isAssignable(expected, source, null, null, false)) return 2;
        return -1;
    }

    // ==================== Formatting & Helpers ====================

    public static String formatSpecializedName(String baseName, List<SemanticType> typeArgs) {
        StringBuilder sb = new StringBuilder(baseName).append('<');
        for (int i = 0; i < typeArgs.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(typeArgs.get(i).displayName());
        }
        sb.append('>');
        return sb.toString();
    }

    private static Map<String, SemanticType> buildBindings(
            List<TypeParameter> params,
            List<SemanticType> args,
            Map<String, SemanticType> enclosing
    ) {
        Map<String, SemanticType> map = new LinkedHashMap<>(enclosing);
        for (int i = 0; i < params.size(); i++) {
            map.put(params.get(i).name().lexeme(), args.get(i));
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, SemanticType> mergeMaps(Map<String, SemanticType> a, Map<String, SemanticType> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        Map<String, SemanticType> out = new LinkedHashMap<>(a);
        out.putAll(b);
        return out;
    }
}