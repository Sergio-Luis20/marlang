package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.semantic.pass.SemanticAnalyzer.FlowBindings;
import com.mar.compiler.semantic.pass.SemanticAnalyzer.HasSetKey;

/**
 * Analyzes {@code is}, {@code as}, and {@code has} / {@code has set} pattern checks and flow-scoped bindings.
 */
final class SemanticPatternAnalyzer {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    SemanticPatternAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    SemanticType analyzeTypeCheck(TypeCheckExpression expr, AnalysisContext context) {
        SemanticType sourceType = sa.visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = sa.flowOf(expr.expression());
        Map<String, VariableSymbol> uncond = innerFlow.unconditional();

        SemanticType targetType = sa.resolver(context).resolve(expr.targetType());
        TypeCheckKind kind = classifyTypeCheck(sourceType, targetType, expr.operator().pos());
        model.recordTypeCheckKind(expr, kind);

        if (expr.hasBinding()) {
            Token nameTok = expr.bindingName();
            String name = nameTok.lexeme();
            if (uncond.containsKey(name) || sa.resolveNonModuleVariable(context.scope(), name).isPresent()) {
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
            sa.recordFlow(expr, new FlowBindings(Collections.unmodifiableMap(whenTrue), uncond, uncondHs, uncondHs));
        } else {
            sa.recordFlow(expr, FlowBindings.unconditionalOf(uncond, innerFlow.unconditionalHasSet()));
        }
        return PrimitiveType.BOOLEAN;
    }

    SemanticType analyzeAsBinding(AsBindingExpression expr, AnalysisContext context) {
        SemanticType valueType = sa.visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = sa.flowOf(expr.expression());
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
        if (uncond.containsKey(name) || sa.resolveNonModuleVariable(context.scope(), name).isPresent()) {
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
        sa.recordFlow(expr, FlowBindings.unconditionalOf(next, innerFlow.unconditionalHasSet()));
        return valueType;
    }

    SemanticType analyzeHasCheck(HasCheckExpression expr, AnalysisContext context) {
        SemanticType sourceType = sa.visitExpression(expr.expression(), context.withoutCalleeAndExpectedType());
        FlowBindings innerFlow = sa.flowOf(expr.expression());
        Map<String, VariableSymbol> uncondVars = innerFlow.unconditional();
        Map<HasSetKey, HasSetBinding> uncondHs = innerFlow.unconditionalHasSet();

        SemanticType attrType = sa.resolver(context).resolve(expr.attributeType());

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
                recvKey = SemanticAnalyzer.THIS_RECEIVER_KEY;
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
            if (uncondVars.containsKey(name) || sa.resolveNonModuleVariable(context.scope(), name).isPresent()) {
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

            sa.recordFlow(expr, new FlowBindings(Collections.unmodifiableMap(whenTrue), uncondVars, hsWhenTrue, uncondHs));
        } else {
            sa.recordFlow(expr, FlowBindings.unconditionalOf(uncondVars, uncondHs));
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
                if (!sa.isMemberAccessible(accMods, owner, owner, true, context)) continue;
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

            if (!sa.isMemberAccessible(field.modifiers(), field.owner(), owner, true, context)) {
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
                if (!sa.isMemberAccessible(getter.modifiers(), declOwner, owner, true, context)) continue;
            }
            if (needWrite) {
                if (prop.setter().isEmpty()) continue;
                FunctionSymbol setter = prop.setter().get();
                CompositeSemanticType declOwner = model.getMemberOwner(setter).orElse(prop.owner());
                if (!sa.isMemberAccessible(setter.modifiers(), declOwner, owner, true, context)) continue;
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
                    if (!sa.isMemberAccessible(m.modifiers(), declOwner, owner, true, context)) continue;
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

    Optional<HasSetBinding> resolveHasSetBinding(Scope scope, Object receiver, String name) {
        HasSetKey key = new HasSetKey(receiver, name);
        for (Scope cur = scope; cur != null; cur = cur.parent()) {
            Map<HasSetKey, HasSetBinding> map = sa.scopeHasSetBindings.get(cur);
            if (map != null && map.containsKey(key)) {
                return Optional.of(map.get(key));
            }
        }
        return Optional.empty();
    }

    Optional<VariableSymbol> resolveVariableForHasSet(String name, AnalysisContext context) {
        Optional<VariableSymbol> local = sa.resolveNonModuleVariable(context.scope(), name);
        if (local.isPresent()) {
            return local;
        }
        return model.moduleScope().resolveLocalVariable(name);
    }
}