package com.mar.compiler.semantic.symbol;

import java.util.*;

public final class Scope {

    private final ScopeKind kind;
    private final Scope parent;
    private final Map<String, VariableSymbol> variables = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> functions = new LinkedHashMap<>();
    private final Map<String, TypeSymbol> types = new LinkedHashMap<>();

    public Scope(ScopeKind kind, Scope parent) {
        this.kind = Objects.requireNonNull(kind, "kind cannot be null");
        this.parent = parent;
    }

    public ScopeKind kind() {
        return kind;
    }

    public Scope parent() {
        return parent;
    }

    public boolean declareVariable(VariableSymbol symbol) {
        return variables.putIfAbsent(symbol.name(), symbol) == null;
    }

    public Optional<VariableSymbol> resolveLocalVariable(String name) {
        return Optional.ofNullable(variables.get(name));
    }

    public Optional<VariableSymbol> resolveVariable(String name) {
        for (Scope current = this; current != null; current = current.parent) {
            VariableSymbol found = current.variables.get(name);
            if (found != null) {
                return Optional.of(found);
            }
        }
        return Optional.empty();
    }

    public boolean declareFunction(FunctionSymbol symbol) {
        List<FunctionSymbol> overloads = functions.computeIfAbsent(symbol.name(), _ -> new ArrayList<>());
        for (FunctionSymbol existing : overloads) {
            if (existing.hasSameParameterSignature(symbol)) {
                return false;
            }
        }
        overloads.add(symbol);
        return true;
    }

    public List<FunctionSymbol> resolveLocalFunctions(String name) {
        List<FunctionSymbol> overloads = functions.get(name);
        return overloads == null ? List.of() : List.copyOf(overloads);
    }

    public List<FunctionSymbol> resolveFunctions(String name) {
        for (Scope current = this; current != null; current = current.parent) {
            List<FunctionSymbol> overloads = current.functions.get(name);
            if (overloads != null && !overloads.isEmpty()) {
                return List.copyOf(overloads);
            }
        }
        return List.of();
    }

    public boolean isInside(ScopeKind targetKind) {
        for (Scope current = this; current != null; current = current.parent) {
            if (current.kind == targetKind) {
                return true;
            }
        }
        return false;
    }

    public Collection<VariableSymbol> localVariables() {
        return Collections.unmodifiableCollection(variables.values());
    }

    public List<FunctionSymbol> localFunctions() {
        List<FunctionSymbol> all = new ArrayList<>();
        for (List<FunctionSymbol> list : functions.values()) {
            all.addAll(list);
        }
        return Collections.unmodifiableList(all);
    }

    public boolean declareType(TypeSymbol symbol) {
        return types.putIfAbsent(symbol.name(), symbol) == null;
    }

    public Optional<TypeSymbol> resolveLocalType(String name) {
        return Optional.ofNullable(types.get(name));
    }

    public Optional<TypeSymbol> resolveType(String name) {
        for (Scope current = this; current != null; current = current.parent) {
            TypeSymbol found = current.types.get(name);
            if (found != null) {
                return Optional.of(found);
            }
        }
        return Optional.empty();
    }

    public Collection<TypeSymbol> localTypes() {
        return Collections.unmodifiableCollection(types.values());
    }
}