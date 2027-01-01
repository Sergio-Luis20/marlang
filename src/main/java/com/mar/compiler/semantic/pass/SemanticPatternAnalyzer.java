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
        boolean inGeneric = !context.typeBindings().isEmpty();
        TypeCheckKind kind = classifyTypeCheck(
                sourceType, targetType, expr.hasBinding() && !Scope.isUnnamed(expr.bindingName().lexeme()), inGeneric, expr.operator().pos()
        );
        model.recordTypeCheckKind(expr, kind);

        if (expr.hasBinding() && !Scope.isUnnamed(expr.bindingName().lexeme())) {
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
        if (Scope.isUnnamed(name)) {
            sa.recordFlow(expr, FlowBindings.unconditionalOf(uncond, innerFlow.unconditionalHasSet()));
            return valueType;
        }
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

        if (expr.hasBinding() && !Scope.isUnnamed(expr.bindingName().lexeme())) {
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

        if (base == ObjectSemanticType.INSTANCE || base instanceof DummySemanticType) {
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

        // Non-record classes, interfaces, and static dummies are polymorphic -> dynamic lookup via TypeInfo at runtime.
        if ((comp.isClass() && !comp.isRecord()) || comp.isInterface() || comp.isDummy()) {
            return HasResolution.dynamic(true);
        }

        // Concrete final types: struct, union, enum, record class -> static resolution!
        return StaticHasResolver.resolveStaticHas(comp, attrType, needRead, needWrite, needsNullCheck, model.moduleId(), context.currentType(), model);
    }

    TypeCheckKind classifyTypeCheck(
            SemanticType source,
            SemanticType target,
            boolean hasBinding,
            boolean inGeneric,
            Position pos
    ) {
        if (source instanceof QualifiedSemanticType q) {
            source = q.innerType();
        }
        if (target instanceof QualifiedSemanticType q) {
            target = q.innerType();
        }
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
            if (inGeneric) {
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

        // Stack optionals T?: unwrap check (e.g., 'int? opt; if (opt is int v)', 'opt is FloatingPoint')
        if (source instanceof OptionalSemanticType(SemanticType rawInner)) {
            SemanticType inner = rawInner instanceof QualifiedSemanticType q ? q.innerType() : rawInner;
            if (inner.equals(target)) {
                return TypeCheckKind.NON_NULL_ONLY;
            }
            if (inner instanceof PrimitiveType p && target instanceof CompositeSemanticType tc && BuiltinTypes.isNumericProtocol(tc)) {
                if (hasBinding) {
                    model.diagnostics().error(
                            "E3063",
                            pos,
                            "Numeric protocol '" + tc.displayName()
                                    + "' cannot be used with a pattern binding variable; omit the binding or match a concrete primitive type."
                    );
                    return TypeCheckKind.ALWAYS_FALSE;
                }
                if (BuiltinTypes.satisfiesNumericProtocol(p, tc)) {
                    return TypeCheckKind.NON_NULL_ONLY;
                }
                if (p.isNumeric() || inGeneric) {
                    return TypeCheckKind.ALWAYS_FALSE;
                }
            }
            if (inner instanceof PrimitiveType p && target instanceof PrimitiveType tp) {
                if ((p.isNumeric() && tp.isNumeric()) || inGeneric) {
                    return TypeCheckKind.ALWAYS_FALSE;
                }
            }
            if (target instanceof CompositeSemanticType tc && tc.isInterface()
                    && ((inner instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc))
                    || BuiltinTypes.satisfiesCompanionInterface(inner, tc))) {
                return TypeCheckKind.NON_NULL_ONLY;
            }
            if (inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether '"
                            + source.displayName() + "' is '" + target.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }

        // Primitives against numeric protocols (Number, Integer, SignedNumber, Signed, Unsigned, FloatingPoint)
        if (source instanceof PrimitiveType sp && target instanceof CompositeSemanticType tc && BuiltinTypes.isNumericProtocol(tc)) {
            if (hasBinding) {
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Numeric protocol '" + tc.displayName()
                                + "' cannot be used with a pattern binding variable; omit the binding or match a concrete primitive type."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (BuiltinTypes.satisfiesNumericProtocol(sp, tc)) {
                return TypeCheckKind.ALWAYS_TRUE;
            }
            if (sp.isNumeric() || inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: '" + sp.displayName()
                            + "' is not a numeric type compatible with '" + tc.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }

        // Distinct primitive types (numeric-to-numeric or inside monomorphized generics -> ALWAYS_FALSE)
        if (source instanceof PrimitiveType sp && target instanceof PrimitiveType tp) {
            if ((sp.isNumeric() && tp.isNumeric()) || inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether '"
                            + sp.displayName() + "' is '" + tp.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }

        if (target == ObjectSemanticType.INSTANCE) {
            if (source == ObjectSemanticType.INSTANCE
                    || source instanceof DummySemanticType
                    || (source instanceof CompositeSemanticType sc && sc.isReferenceType())) {
                return TypeCheckKind.NON_NULL_ONLY;
            }
            if (inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: '" + source.displayName() + "' is not a reference type compatible with 'object'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source == ObjectSemanticType.INSTANCE) {
            if (target instanceof DummySemanticType) {
                return TypeCheckKind.CLASS_CHECK;
            }
            if (target instanceof CompositeSemanticType tc) {
                if (tc.isClass() || tc.isDummy()) return TypeCheckKind.CLASS_CHECK;
                if (tc.isInterface()) return TypeCheckKind.OBJ_TO_IFACE_CHECK;
            }
            if (inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether 'object' is '" + target.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source instanceof DummySemanticType) {
            if (target instanceof CompositeSemanticType tc && tc.isDummy()) {
                return TypeCheckKind.CLASS_CHECK;
            }
            if (inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether 'dummy' is '" + target.displayName() + "'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (target instanceof DummySemanticType) {
            if (source instanceof CompositeSemanticType sc && sc.isDummy()) {
                return TypeCheckKind.NON_NULL_ONLY;
            }
            if (inGeneric) {
                return TypeCheckKind.ALWAYS_FALSE;
            }
            model.diagnostics().error(
                    "E3063",
                    pos,
                    "Incompatible types in 'is' check: cannot test whether '" + source.displayName() + "' is 'dummy'."
            );
            return TypeCheckKind.ALWAYS_FALSE;
        }
        if (source instanceof CompositeSemanticType sc && target instanceof CompositeSemanticType tc) {
            if (sc.isClass() && tc.isClass()) {
                if (sc.isSubtypeOf(tc)) return TypeCheckKind.NON_NULL_ONLY;
                if (tc.isSubtypeOf(sc)) return TypeCheckKind.CLASS_CHECK;
                if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Inconvertible types: cannot test whether '" + sc.displayName() + "' is '" + tc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (sc.isDummy() && tc.isDummy()) {
                if (sc.isSubtypeOf(tc)) return TypeCheckKind.NON_NULL_ONLY;
                if (tc.isSubtypeOf(sc)) return TypeCheckKind.CLASS_CHECK;
                if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Inconvertible types: cannot test whether '" + sc.displayName() + "' is '" + tc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (sc.isClass() && tc.isInterface()) {
                if (sc.isRecord() && !sc.isSubtypeOf(tc)) {
                    if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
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
                    if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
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
                if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Value type '" + sc.displayName() + "' does not implement interface '" + tc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
            if (sc.isInterface() && tc.isValueType()) {
                if (tc.isSubtypeOf(sc)) return TypeCheckKind.IFACE_TO_CLASS_OR_VALUE_CHECK;
                if (inGeneric) return TypeCheckKind.ALWAYS_FALSE;
                model.diagnostics().error(
                        "E3063",
                        pos,
                        "Value type '" + tc.displayName() + "' does not implement interface '" + sc.displayName() + "'."
                );
                return TypeCheckKind.ALWAYS_FALSE;
            }
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.satisfiesCompanionInterface(source, tc)) {
            return source.isNullable() ? TypeCheckKind.NON_NULL_ONLY : TypeCheckKind.ALWAYS_TRUE;
        }
        if (source instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType sc && sc.isValueType()
                && target instanceof CompositeSemanticType tc && tc.isInterface()
                && sc.isSubtypeOf(tc)) {
            return TypeCheckKind.NON_NULL_ONLY;
        }
        if (inGeneric) {
            return TypeCheckKind.ALWAYS_FALSE;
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