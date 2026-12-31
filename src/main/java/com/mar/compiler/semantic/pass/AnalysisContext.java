package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.semantic.model.HasSetBinding;
import java.util.LinkedHashSet;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.FloatLiteralGroup;
import com.mar.compiler.semantic.type.IntLiteralRange;
import com.mar.compiler.semantic.type.SemanticType;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class AnalysisContext {

    public record YieldEntry(
            SemanticType type,
            IntLiteralRange intLiteralRange,
            FloatLiteralGroup floatLiteralGroup,
            Expression sourceExpr
    ) {
        public YieldEntry(SemanticType type, IntLiteralRange intLiteralRange) {
            this(type, intLiteralRange, null, null);
        }
    }

    public record HasSetKey(VariableSymbol receiver, String name) {
    }

    public record LambdaTargetHint(List<SemanticType> parameterTypes, SemanticType returnType) {
        public LambdaTargetHint {
            parameterTypes = parameterTypes == null ? null : Collections.unmodifiableList(new ArrayList<>(parameterTypes));
        }
    }

    public static final class DeferFrame {
        private final Scope deferScope;
        private final DeferFrame parent;
        private final LinkedHashSet<VariableSymbol> capturedVariables = new LinkedHashSet<>();
        private boolean capturesThis = false;

        public DeferFrame(Scope deferScope, DeferFrame parent) { this.deferScope = deferScope; this.parent = parent; }
        public Scope deferScope() { return deferScope; }
        public DeferFrame parent() { return parent; }
        public List<VariableSymbol> capturedVariables() { return List.copyOf(capturedVariables); }
        public boolean capturesThis() { return capturesThis; }
        public void markCapturesThis() { for (DeferFrame f = this; f != null; f = f.parent) f.capturesThis = true; }
        public void recordCaptureIfExternal(VariableSymbol var, Scope currentScope) {
            if (var == null || var.isGlobal()) return;
            for (DeferFrame f = this; f != null; f = f.parent) {
                if (isDeclaredInside(var, currentScope, f.deferScope)) break;
                f.capturedVariables.add(var);
                currentScope = f.deferScope.parent();
            }
        }
        private static boolean isDeclaredInside(VariableSymbol var, Scope from, Scope boundary) {
            for (Scope s = from; s != null; s = s.parent()) {
                if (s.resolveLocalVariable(var.name()).map(v -> v == var).orElse(false)) return true;
                if (s == boundary) return false;
            }
            return false;
        }
    }

    public static final class SwapFrame {
        private final Scope swapScope;
        private final SwapFrame parent;
        private final LinkedHashSet<VariableSymbol> capturedVariables = new LinkedHashSet<>();
        private boolean capturesThis = false;

        public SwapFrame(Scope swapScope, SwapFrame parent) {
            this.swapScope = swapScope;
            this.parent = parent;
        }

        public Scope swapScope() { return swapScope; }
        public SwapFrame parent() { return parent; }
        public List<VariableSymbol> capturedVariables() { return List.copyOf(capturedVariables); }
        public boolean capturesThis() { return capturesThis; }

        public void markCapturesThis() {
            for (SwapFrame f = this; f != null; f = f.parent) {
                f.capturesThis = true;
            }
        }

        public void recordCaptureIfExternal(VariableSymbol var, Scope currentScope) {
            if (var == null || var.isGlobal()) {
                return;
            }
            for (SwapFrame f = this; f != null; f = f.parent) {
                if (isDeclaredInside(var, currentScope, f.swapScope)) {
                    break;
                }
                f.capturedVariables.add(var);
                currentScope = f.swapScope.parent();
            }
        }

        private static boolean isDeclaredInside(VariableSymbol var, Scope from, Scope boundary) {
            for (Scope s = from; s != null; s = s.parent()) {
                if (s.resolveLocalVariable(var.name()).map(v -> v == var).orElse(false)) {
                    return true;
                }
                if (s == boundary) {
                    return false;
                }
            }
            return false;
        }
    }

    public static final class LambdaFrame {
        public record ReturnEntry(SemanticType type, IntLiteralRange intLiteralRange, Position pos) {
        }

        private final Scope lambdaScope;
        private final LambdaFrame parent;
        private final SemanticType expectedReturnType;
        private final LinkedHashSet<VariableSymbol> capturedVariables = new LinkedHashSet<>();
        private boolean capturesThis = false;
        private final List<ReturnEntry> returnEntries = new ArrayList<>();

        public LambdaFrame(Scope lambdaScope, LambdaFrame parent, SemanticType expectedReturnType) {
            this.lambdaScope = lambdaScope;
            this.parent = parent;
            this.expectedReturnType = expectedReturnType;
        }

        public Scope lambdaScope() { return lambdaScope; }
        public LambdaFrame parent() { return parent; }
        public SemanticType expectedReturnType() { return expectedReturnType; }
        public List<VariableSymbol> capturedVariables() { return List.copyOf(capturedVariables); }
        public boolean capturesThis() { return capturesThis; }
        public List<ReturnEntry> returnEntries() { return Collections.unmodifiableList(returnEntries); }

        public void recordReturn(SemanticType type, IntLiteralRange intLiteralRange, Position pos) {
            returnEntries.add(new ReturnEntry(type, intLiteralRange, pos));
        }

        public void markCapturesThis() {
            for (LambdaFrame f = this; f != null; f = f.parent) {
                f.capturesThis = true;
            }
        }

        public void recordCaptureIfExternal(VariableSymbol var, Scope currentScope) {
            if (var == null || var.isGlobal()) {
                return;
            }
            for (LambdaFrame f = this; f != null; f = f.parent) {
                if (isDeclaredInside(var, currentScope, f.lambdaScope)) {
                    break;
                }
                f.capturedVariables.add(var);
                currentScope = f.lambdaScope.parent();
            }
        }

        private static boolean isDeclaredInside(VariableSymbol var, Scope from, Scope boundary) {
            for (Scope s = from; s != null; s = s.parent()) {
                if (s.resolveLocalVariable(var.name()).map(v -> v == var).orElse(false)) {
                    return true;
                }
                if (s == boundary) {
                    return false;
                }
            }
            return false;
        }
    }

    public static final class YieldCollector {
        private final List<YieldEntry> entries = new ArrayList<>();

        public void record(SemanticType type, IntLiteralRange intLiteralRange) {
            entries.add(new YieldEntry(type, intLiteralRange, null, null));
        }

        public void record(SemanticType type, IntLiteralRange intLiteralRange, FloatLiteralGroup floatLiteralGroup, Expression sourceExpr) {
            entries.add(new YieldEntry(type, intLiteralRange, floatLiteralGroup, sourceExpr));
        }

        public List<YieldEntry> entries() {
            return Collections.unmodifiableList(entries);
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }

    private final Scope scope;
    private final FunctionSymbol currentFunction;
    private final CompositeSemanticType currentType;
    private final CompositeSemanticType.EnumVariantInfo currentEnumVariant;
    private final CompositeSemanticType.PropertyInfo currentProperty;
    private final boolean allowThis;
    private final SemanticType expectedType;
    private final boolean expectingCallee;
    private final boolean writeOnlyTarget;
    private final int loopDepth;
    private final int switchDepth;
    private final Map<String, Boolean> activeLabels;
    private final Map<HasSetKey, HasSetBinding> activeHasSetBindings;
    private final YieldCollector yieldCollector;
    private final Map<String, SemanticType> typeBindings;
    private final boolean unsafeContext;
    private final Map<VariableSymbol, VariableSymbol> boundedLoopArrays;
    private final Map<VariableSymbol, Long> boundedLoopLimits;
    private final LambdaFrame lambdaFrame;
    private final LambdaTargetHint lambdaTargetHint;
    private final SwapFrame swapFrame;
    private final DeferFrame deferFrame;
    private final boolean inAsyncContext;
    private final int synchronizedDepth;
    private final SemanticType asyncLogicalReturnType;
    private final LambdaFrame asyncBlockFrame;

    private AnalysisContext(
            Scope scope, FunctionSymbol currentFunction, CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant, CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis, SemanticType expectedType, boolean expectingCallee, boolean writeOnlyTarget,
            int loopDepth, int switchDepth, Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings, YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings, boolean unsafeContext,
            Map<VariableSymbol, VariableSymbol> boundedLoopArrays, Map<VariableSymbol, Long> boundedLoopLimits,
            LambdaFrame lambdaFrame, LambdaTargetHint lambdaTargetHint, SwapFrame swapFrame, DeferFrame deferFrame,
            boolean inAsyncContext, int synchronizedDepth, SemanticType asyncLogicalReturnType, LambdaFrame asyncBlockFrame
    ) {
        this.scope = scope;
        this.currentFunction = currentFunction;
        this.currentType = currentType;
        this.currentEnumVariant = currentEnumVariant;
        this.currentProperty = currentProperty;
        this.allowThis = allowThis;
        this.expectedType = expectedType;
        this.expectingCallee = expectingCallee;
        this.writeOnlyTarget = writeOnlyTarget;
        this.loopDepth = loopDepth;
        this.switchDepth = switchDepth;
        this.activeLabels = activeLabels;
        this.activeHasSetBindings = activeHasSetBindings;
        this.yieldCollector = yieldCollector;
        this.typeBindings = typeBindings == null ? Map.of() : typeBindings;
        this.unsafeContext = unsafeContext;
        this.boundedLoopArrays = boundedLoopArrays == null ? Map.of() : boundedLoopArrays;
        this.boundedLoopLimits = boundedLoopLimits == null ? Map.of() : boundedLoopLimits;
        this.lambdaFrame = lambdaFrame;
        this.lambdaTargetHint = lambdaTargetHint;
        this.swapFrame = swapFrame;
        this.deferFrame = deferFrame;
        this.inAsyncContext = inAsyncContext;
        this.synchronizedDepth = synchronizedDepth;
        this.asyncLogicalReturnType = asyncLogicalReturnType;
        this.asyncBlockFrame = asyncBlockFrame;
    }

    private AnalysisContext(
            Scope scope, FunctionSymbol currentFunction, CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant, CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis, SemanticType expectedType, boolean expectingCallee, boolean writeOnlyTarget,
            int loopDepth, int switchDepth, Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings, YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings, boolean unsafeContext,
            Map<VariableSymbol, VariableSymbol> boundedLoopArrays, Map<VariableSymbol, Long> boundedLoopLimits,
            LambdaFrame lambdaFrame, LambdaTargetHint lambdaTargetHint, SwapFrame swapFrame, DeferFrame deferFrame
    ) {
        this(scope, currentFunction, currentType, currentEnumVariant, currentProperty, allowThis,
                expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays,
                boundedLoopLimits, lambdaFrame, lambdaTargetHint, swapFrame, deferFrame,
                false, 0, null, null);
    }

    private AnalysisContext(
            Scope scope, FunctionSymbol currentFunction, CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant, CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis, SemanticType expectedType, boolean expectingCallee, boolean writeOnlyTarget,
            int loopDepth, int switchDepth, Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings, YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings, boolean unsafeContext,
            Map<VariableSymbol, VariableSymbol> boundedLoopArrays, Map<VariableSymbol, Long> boundedLoopLimits,
            LambdaFrame lambdaFrame, LambdaTargetHint lambdaTargetHint, SwapFrame swapFrame
    ) {
        this(scope, currentFunction, currentType, currentEnumVariant, currentProperty, allowThis,
                expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays,
                boundedLoopLimits, lambdaFrame, lambdaTargetHint, swapFrame, null);
    }

    private AnalysisContext(
            Scope scope,
            FunctionSymbol currentFunction,
            CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant,
            CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis,
            SemanticType expectedType,
            boolean expectingCallee,
            boolean writeOnlyTarget,
            int loopDepth,
            int switchDepth,
            Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings,
            YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings,
            boolean unsafeContext,
            Map<VariableSymbol, VariableSymbol> boundedLoopArrays,
            Map<VariableSymbol, Long> boundedLoopLimits,
            LambdaFrame lambdaFrame,
            LambdaTargetHint lambdaTargetHint
    ) {
        this(scope, currentFunction, currentType, currentEnumVariant, currentProperty, allowThis,
                expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays,
                boundedLoopLimits, lambdaFrame, lambdaTargetHint, null);
    }

    private AnalysisContext(
            Scope scope,
            FunctionSymbol currentFunction,
            CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant,
            CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis,
            SemanticType expectedType,
            boolean expectingCallee,
            boolean writeOnlyTarget,
            int loopDepth,
            int switchDepth,
            Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings,
            YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings,
            boolean unsafeContext,
            Map<VariableSymbol, VariableSymbol> boundedLoopArrays,
            Map<VariableSymbol, Long> boundedLoopLimits
    ) {
        this(scope, currentFunction, currentType, currentEnumVariant, currentProperty, allowThis,
                expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits,
                null, null);
    }

    private AnalysisContext(
            Scope scope,
            FunctionSymbol currentFunction,
            CompositeSemanticType currentType,
            CompositeSemanticType.EnumVariantInfo currentEnumVariant,
            CompositeSemanticType.PropertyInfo currentProperty,
            boolean allowThis,
            SemanticType expectedType,
            boolean expectingCallee,
            boolean writeOnlyTarget,
            int loopDepth,
            int switchDepth,
            Map<String, Boolean> activeLabels,
            Map<HasSetKey, HasSetBinding> activeHasSetBindings,
            YieldCollector yieldCollector,
            Map<String, SemanticType> typeBindings
    ) {
        this(scope, currentFunction, currentType, currentEnumVariant, currentProperty, allowThis,
                expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, false, Map.of(), Map.of());
    }

    public static AnalysisContext forModule(Scope moduleScope) {
        return new AnalysisContext(moduleScope, null, null, null, null, false, null, false, false, 0, 0, Map.of(), Map.of(), null, Map.of());
    }

    public Scope scope() { return scope; }
    public FunctionSymbol currentFunction() { return currentFunction; }
    public CompositeSemanticType currentType() { return currentType; }
    public CompositeSemanticType.EnumVariantInfo currentEnumVariant() { return currentEnumVariant; }
    public CompositeSemanticType.PropertyInfo currentProperty() { return currentProperty; }
    public boolean isThisAllowed() { return allowThis && currentType != null; }
    public SemanticType expectedType() { return expectedType; }
    public boolean isExpectingCallee() { return expectingCallee; }
    public boolean isWriteOnlyTarget() { return writeOnlyTarget; }
    public boolean isInsideLoop() { return loopDepth > 0; }
    public boolean isInsideSwitch() { return switchDepth > 0; }
    public boolean hasLabel(String name) { return activeLabels.containsKey(name); }
    public boolean isLoopLabel(String name) { return Boolean.TRUE.equals(activeLabels.get(name)); }
    public Map<HasSetKey, HasSetBinding> activeHasSetBindings() { return activeHasSetBindings; }
    public YieldCollector yieldCollector() { return yieldCollector; }
    public Map<String, SemanticType> typeBindings() { return typeBindings; }
    public boolean isUnsafeContext() { return unsafeContext; }
    public LambdaFrame lambdaFrame() { return lambdaFrame; }
    public LambdaTargetHint lambdaTargetHint() { return lambdaTargetHint; }
    public SwapFrame swapFrame() { return swapFrame; }
    public DeferFrame deferFrame() { return deferFrame; }

    public AnalysisContext enterDefer(Scope deferScope, DeferFrame frame) {
        return new AnalysisContext(
                deferScope, null, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), activeHasSetBindings,
                null, typeBindings, unsafeContext, Map.of(), Map.of(), lambdaFrame, null, swapFrame, frame
        );
    }

    public AnalysisContext enterSwap(Scope swapScope, YieldCollector newCollector, SwapFrame frame) {
        return new AnalysisContext(
                swapScope, null, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), activeHasSetBindings,
                newCollector, typeBindings, false, Map.of(), Map.of(), lambdaFrame, null, frame, deferFrame
        );
    }

    public AnalysisContext withLambdaTargetHint(LambdaTargetHint hint) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext,
                boundedLoopArrays, boundedLoopLimits, lambdaFrame, hint, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext enterLambda(Scope lambdaScope, FunctionSymbol synthFn, LambdaFrame frame) {
        return new AnalysisContext(
                lambdaScope, synthFn, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), activeHasSetBindings,
                null, typeBindings, false, Map.of(), Map.of(), frame, null, swapFrame, deferFrame
        );
    }
    public boolean isBoundedForArray(VariableSymbol idxVar, VariableSymbol arrVar) {
        return boundedLoopArrays.get(idxVar) == arrVar;
    }
    public Optional<Long> getBoundedUpperLimit(VariableSymbol idxVar) {
        return Optional.ofNullable(boundedLoopLimits.get(idxVar));
    }

    public AnalysisContext withUnsafeContext(boolean newUnsafe) {
        if (this.unsafeContext == newUnsafe) {
            return this;
        }
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth,
                activeLabels, activeHasSetBindings, yieldCollector, typeBindings,
                newUnsafe, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withBoundedLoopArray(VariableSymbol idxVar, VariableSymbol arrVar) {
        Map<VariableSymbol, VariableSymbol> copy = new LinkedHashMap<>(boundedLoopArrays);
        copy.put(idxVar, arrVar);
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth,
                activeLabels, activeHasSetBindings, yieldCollector, typeBindings,
                unsafeContext, Collections.unmodifiableMap(copy), boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withBoundedLoopLimit(VariableSymbol idxVar, long upperBoundExclusive) {
        Map<VariableSymbol, Long> copy = new LinkedHashMap<>(boundedLoopLimits);
        copy.put(idxVar, upperBoundExclusive);
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth,
                activeLabels, activeHasSetBindings, yieldCollector, typeBindings,
                unsafeContext, boundedLoopArrays, Collections.unmodifiableMap(copy), lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public Optional<HasSetBinding> resolveHasSetBinding(VariableSymbol receiver, String bindingName) {
        return Optional.ofNullable(activeHasSetBindings.get(new HasSetKey(receiver, bindingName)));
    }

    public AnalysisContext withTypeBindings(Map<String, SemanticType> newBindings) {
        Map<String, SemanticType> copy = (newBindings == null || newBindings.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(newBindings));
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth,
                activeLabels, activeHasSetBindings, yieldCollector, copy, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withScope(Scope newScope) {
        return new AnalysisContext(
                newScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withScopeAndHasSetBindings(Scope newScope, Map<HasSetKey, HasSetBinding> extraBindings) {
        if (extraBindings.isEmpty()) {
            return withScope(newScope);
        }
        Map<HasSetKey, HasSetBinding> merged = new LinkedHashMap<>(activeHasSetBindings);
        merged.putAll(extraBindings);
        return new AnalysisContext(
                newScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels,
                Collections.unmodifiableMap(merged), yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext forFunction(Scope functionScope, FunctionSymbol function) {
        return new AnalysisContext(
                functionScope, function, null, null, null, false, null, false, false, 0, 0, Map.of(), Map.of(), null, typeBindings
        );
    }

    public AnalysisContext forMemberFunction(
            Scope functionScope,
            FunctionSymbol function,
            CompositeSemanticType owner,
            boolean allowThis
    ) {
        return new AnalysisContext(
                functionScope, function, owner, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), Map.of(), null, typeBindings
        );
    }

    public AnalysisContext forType(Scope scope, CompositeSemanticType owner) {
        return new AnalysisContext(
                scope, null, owner, null, null, false, null, false, false, 0, 0, Map.of(), Map.of(), null, typeBindings
        );
    }

    public AnalysisContext enterLoop(Scope loopScope) {
        return new AnalysisContext(
                loopScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth + 1, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext enterSwitch(Scope switchScope) {
        return new AnalysisContext(
                switchScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth + 1, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext enterBlockExpression(Scope blockScope, YieldCollector newCollector) {
        return new AnalysisContext(
                blockScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels, activeHasSetBindings, newCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withExpectedType(SemanticType newExpectedType) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, newExpectedType, false, false, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withExpectingCallee(boolean newExpectingCallee) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, newExpectingCallee, false, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withWriteOnlyTarget(boolean newWriteOnlyTarget) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, newWriteOnlyTarget, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withoutCalleeAndExpectedType() {
        if (!expectingCallee && expectedType == null && !writeOnlyTarget && lambdaTargetHint == null) {
            return this;
        }
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withLabel(String labelName, boolean isLoop) {
        Map<String, Boolean> updated = new LinkedHashMap<>(activeLabels);
        updated.put(labelName, isLoop);
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, Collections.unmodifiableMap(updated), activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withEnumVariant(CompositeSemanticType.EnumVariantInfo variant) {
        return new AnalysisContext(
                scope, currentFunction, currentType, variant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public AnalysisContext withProperty(CompositeSemanticType.PropertyInfo property) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, property,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth, activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext, boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame, inAsyncContext, synchronizedDepth, asyncLogicalReturnType, asyncBlockFrame
        );
    }

    public boolean isInAsyncContext() { return inAsyncContext; }
    public int synchronizedDepth() { return synchronizedDepth; }
    public SemanticType asyncLogicalReturnType() { return asyncLogicalReturnType; }
    public LambdaFrame asyncBlockFrame() { return asyncBlockFrame; }

    public AnalysisContext withAsyncFunction(SemanticType logicalReturnType) {
        return new AnalysisContext(
                scope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, expectedType, expectingCallee, writeOnlyTarget, loopDepth, switchDepth,
                activeLabels, activeHasSetBindings, yieldCollector, typeBindings, unsafeContext,
                boundedLoopArrays, boundedLoopLimits, lambdaFrame, lambdaTargetHint, swapFrame, deferFrame,
                true, 0, logicalReturnType, null
        );
    }

    public AnalysisContext enterAsyncBlock(Scope blockScope, LambdaFrame frame) {
        return new AnalysisContext(
                blockScope, null, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), activeHasSetBindings,
                null, typeBindings, false, Map.of(), Map.of(), lambdaFrame, null, swapFrame, deferFrame,
                true, 0, frame.expectedReturnType(), frame
        );
    }

    public AnalysisContext enterAsyncLambda(Scope lambdaScope, FunctionSymbol synthFn, LambdaFrame frame, SemanticType logicalReturnType) {
        return new AnalysisContext(
                lambdaScope, synthFn, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, 0, 0, Map.of(), activeHasSetBindings,
                null, typeBindings, false, Map.of(), Map.of(), frame, null, swapFrame, deferFrame,
                true, 0, logicalReturnType, null
        );
    }

    public AnalysisContext enterSynchronized(Scope syncScope) {
        return new AnalysisContext(
                syncScope, currentFunction, currentType, currentEnumVariant, currentProperty,
                allowThis, null, false, false, loopDepth, switchDepth, activeLabels,
                activeHasSetBindings, yieldCollector, typeBindings, unsafeContext,
                boundedLoopArrays, boundedLoopLimits, lambdaFrame, null, swapFrame, deferFrame,
                inAsyncContext, synchronizedDepth + 1, asyncLogicalReturnType, asyncBlockFrame
        );
    }
}
