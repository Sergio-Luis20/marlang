package com.mar.compiler.semantic.pass;

import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AnalysisContext {

    public record YieldEntry(SemanticType type, BigInteger intLiteralValue) {
    }

    public static final class YieldCollector {
        private final List<YieldEntry> entries = new ArrayList<>();

        public void record(SemanticType type, BigInteger intLiteralValue) {
            entries.add(new YieldEntry(type, intLiteralValue));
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
    private final boolean allowThis;
    private final SemanticType expectedType;
    private final boolean expectingCallee;
    private final int loopDepth;
    private final int switchDepth;
    private final Map<String, Boolean> activeLabels;
    private final YieldCollector yieldCollector;

    private AnalysisContext(
            Scope scope,
            FunctionSymbol currentFunction,
            CompositeSemanticType currentType,
            boolean allowThis,
            SemanticType expectedType,
            boolean expectingCallee,
            int loopDepth,
            int switchDepth,
            Map<String, Boolean> activeLabels,
            YieldCollector yieldCollector
    ) {
        this.scope = scope;
        this.currentFunction = currentFunction;
        this.currentType = currentType;
        this.allowThis = allowThis;
        this.expectedType = expectedType;
        this.expectingCallee = expectingCallee;
        this.loopDepth = loopDepth;
        this.switchDepth = switchDepth;
        this.activeLabels = activeLabels;
        this.yieldCollector = yieldCollector;
    }

    public static AnalysisContext forModule(Scope moduleScope) {
        return new AnalysisContext(moduleScope, null, null, false, null, false, 0, 0, Map.of(), null);
    }

    public Scope scope() {
        return scope;
    }

    public FunctionSymbol currentFunction() {
        return currentFunction;
    }

    public CompositeSemanticType currentType() {
        return currentType;
    }

    public boolean isThisAllowed() {
        return allowThis && currentType != null;
    }

    public SemanticType expectedType() {
        return expectedType;
    }

    public boolean isExpectingCallee() {
        return expectingCallee;
    }

    public boolean isInsideLoop() {
        return loopDepth > 0;
    }

    public boolean isInsideSwitch() {
        return switchDepth > 0;
    }

    public boolean hasLabel(String name) {
        return activeLabels.containsKey(name);
    }

    public boolean isLoopLabel(String name) {
        return Boolean.TRUE.equals(activeLabels.get(name));
    }

    public YieldCollector yieldCollector() {
        return yieldCollector;
    }

    public AnalysisContext withScope(Scope newScope) {
        return new AnalysisContext(
                newScope, currentFunction, currentType, allowThis, null, false, loopDepth, switchDepth, activeLabels, yieldCollector
        );
    }

    public AnalysisContext forFunction(Scope functionScope, FunctionSymbol function) {
        return new AnalysisContext(
                functionScope, function, null, false, null, false, 0, 0, Map.of(), null
        );
    }

    public AnalysisContext forMemberFunction(
            Scope functionScope,
            FunctionSymbol function,
            CompositeSemanticType owner,
            boolean allowThis
    ) {
        return new AnalysisContext(
                functionScope, function, owner, allowThis, null, false, 0, 0, Map.of(), null
        );
    }

    public AnalysisContext forType(Scope scope, CompositeSemanticType owner) {
        return new AnalysisContext(
                scope, null, owner, false, null, false, 0, 0, Map.of(), null
        );
    }

    public AnalysisContext enterLoop(Scope loopScope) {
        return new AnalysisContext(
                loopScope, currentFunction, currentType, allowThis, null, false, loopDepth + 1, switchDepth, activeLabels, yieldCollector
        );
    }

    public AnalysisContext enterSwitch(Scope switchScope) {
        return new AnalysisContext(
                switchScope, currentFunction, currentType, allowThis, null, false, loopDepth, switchDepth + 1, activeLabels, yieldCollector
        );
    }

    public AnalysisContext enterBlockExpression(Scope blockScope, YieldCollector newCollector) {
        return new AnalysisContext(
                blockScope, currentFunction, currentType, allowThis, null, false, loopDepth, switchDepth, activeLabels, newCollector
        );
    }

    public AnalysisContext withExpectedType(SemanticType newExpectedType) {
        return new AnalysisContext(
                scope, currentFunction, currentType, allowThis, newExpectedType, false, loopDepth, switchDepth, activeLabels, yieldCollector
        );
    }

    public AnalysisContext withExpectingCallee(boolean newExpectingCallee) {
        return new AnalysisContext(
                scope, currentFunction, currentType, allowThis, expectedType, newExpectingCallee, loopDepth, switchDepth, activeLabels, yieldCollector
        );
    }

    public AnalysisContext withoutCalleeAndExpectedType() {
        if (!expectingCallee && expectedType == null) {
            return this;
        }
        return new AnalysisContext(
                scope, currentFunction, currentType, allowThis, null, false, loopDepth, switchDepth, activeLabels, yieldCollector
        );
    }

    public AnalysisContext withLabel(String labelName, boolean isLoop) {
        Map<String, Boolean> updated = new LinkedHashMap<>(activeLabels);
        updated.put(labelName, isLoop);
        return new AnalysisContext(
                scope, currentFunction, currentType, allowThis, null, false, loopDepth, switchDepth, Collections.unmodifiableMap(updated), yieldCollector
        );
    }
}