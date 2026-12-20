package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;

import java.util.*;

/**
 * Computes deterministic vtable and itable layouts directly from {@link CompositeSemanticType}
 * metadata so separate modules agree on slot indices without sharing codegen state.
 */
final class OoLayoutBuilder {

    record VtableSlot(
            FunctionSymbol slotSignature,
            FunctionSymbol implementation,
            CompositeSemanticType implOwner,
            boolean isInterfaceDefault
    ) {
        boolean isAbstract() {
            return implementation == null || implementation.modifiers().contains(TokenType.KW_ABSTRACT);
        }
    }

    record ResolvedImpl(
            FunctionSymbol method,
            CompositeSemanticType owner,
            boolean isInterfaceDefault
    ) {
    }

    private OoLayoutBuilder() {
    }

    /**
     * Returns the ordered virtual method slots of a class (1-based in the LLVM vtable array,
     * because slot 0 holds the class's {@code %__mar_typeinfo*} pointer).
     */
    static List<VtableSlot> computeClassVtable(CompositeSemanticType cls) {
        if (!cls.isClass()) {
            return List.of();
        }
        List<VtableSlot> slots = new ArrayList<>();
        if (cls.superClass().isPresent()) {
            slots.addAll(computeClassVtable(cls.superClass().get()));
        }

        // Apply overrides and append new non-private virtual methods declared by this class.
        for (FunctionSymbol method : cls.allDeclaredInstanceMethods()) {
            if (method.modifiers().contains(TokenType.KW_PRIVATE)) {
                continue;
            }
            int existingIdx = findMatchingSlotIndex(slots, method);
            if (existingIdx >= 0) {
                VtableSlot prev = slots.get(existingIdx);
                slots.set(existingIdx, new VtableSlot(prev.slotSignature(), method, cls, false));
            } else {
                slots.add(new VtableSlot(method, method, cls, false));
            }
        }

        // Fill or append concrete default methods from implemented interfaces when not already overridden.
        for (CompositeSemanticType iface : cls.allSuperInterfaces()) {
            for (FunctionSymbol ifaceMethod : iface.allDeclaredInstanceMethods()) {
                if (ifaceMethod.modifiers().contains(TokenType.KW_PRIVATE)
                        || ifaceMethod.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    continue;
                }
                int existingIdx = findMatchingSlotIndex(slots, ifaceMethod);
                if (existingIdx >= 0) {
                    if (slots.get(existingIdx).isAbstract()) {
                        VtableSlot prev = slots.get(existingIdx);
                        slots.set(existingIdx, new VtableSlot(prev.slotSignature(), ifaceMethod, iface, true));
                    }
                } else {
                    slots.add(new VtableSlot(ifaceMethod, ifaceMethod, iface, true));
                }
            }
        }

        return Collections.unmodifiableList(slots);
    }

    /**
     * Returns the 1-based LLVM vtable array index for {@code target} in {@code cls}, or -1 if not virtual.
     */
    static int findClassVtableSlotIndex(CompositeSemanticType cls, FunctionSymbol target) {
        List<VtableSlot> slots = computeClassVtable(cls);
        int idx = findMatchingSlotIndex(slots, target);
        return idx < 0 ? -1 : idx + 1;
    }

    /**
     * Returns the ordered instance method slots of an interface (1-based in the LLVM itable array,
     * because slot 0 holds the concrete type's {@code %__mar_typeinfo*} pointer).
     */
    static List<FunctionSymbol> computeInterfaceSlots(CompositeSemanticType iface) {
        if (!iface.isInterface()) {
            return List.of();
        }
        List<FunctionSymbol> slots = new ArrayList<>();
        collectInterfaceSlots(iface, slots, Collections.newSetFromMap(new IdentityHashMap<>()));
        return Collections.unmodifiableList(slots);
    }

    private static void collectInterfaceSlots(
            CompositeSemanticType current,
            List<FunctionSymbol> out,
            Set<CompositeSemanticType> visited
    ) {
        if (!visited.add(current)) {
            return;
        }
        for (CompositeSemanticType parent : current.interfaces()) {
            collectInterfaceSlots(parent, out, visited);
        }
        for (FunctionSymbol method : current.allDeclaredInstanceMethods()) {
            if (method.modifiers().contains(TokenType.KW_PRIVATE)) {
                continue;
            }
            if (findMatchingMethodIndex(out, method) < 0) {
                out.add(method);
            }
        }
    }

    /**
     * Returns the 1-based LLVM itable array index for {@code target} in {@code iface}, or -1 if not found.
     */
    static int findInterfaceSlotIndex(CompositeSemanticType iface, FunctionSymbol target) {
        List<FunctionSymbol> slots = computeInterfaceSlots(iface);
        int idx = findMatchingMethodIndex(slots, target);
        return idx < 0 ? -1 : idx + 1;
    }

    /**
     * Resolves the concrete method implementation of {@code requiredMethod} for {@code concreteType}
     * (walking concreteType -> superclass chain first, then implemented interface default methods).
     */
    static Optional<ResolvedImpl> resolveConcreteImplementation(
            CompositeSemanticType concreteType,
            FunctionSymbol requiredMethod
    ) {
        CompositeSemanticType cur = concreteType;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol candidate : cur.resolveInstanceMethods(requiredMethod.name())) {
                if (!candidate.modifiers().contains(TokenType.KW_PRIVATE)
                        && !candidate.modifiers().contains(TokenType.KW_ABSTRACT)
                        && candidate.hasSameParameterSignature(requiredMethod)) {
                    return Optional.of(new ResolvedImpl(candidate, cur, false));
                }
            }
            cur = cur.superClass().orElse(null);
        }

        for (CompositeSemanticType iface : concreteType.allSuperInterfaces()) {
            for (FunctionSymbol candidate : iface.resolveInstanceMethods(requiredMethod.name())) {
                if (!candidate.modifiers().contains(TokenType.KW_PRIVATE)
                        && !candidate.modifiers().contains(TokenType.KW_ABSTRACT)
                        && candidate.hasSameParameterSignature(requiredMethod)) {
                    return Optional.of(new ResolvedImpl(candidate, iface, true));
                }
            }
        }

        return Optional.empty();
    }

    private static int findMatchingSlotIndex(List<VtableSlot> slots, FunctionSymbol target) {
        for (int i = 0; i < slots.size(); i++) {
            FunctionSymbol sig = slots.get(i).slotSignature();
            if (sig.name().equals(target.name()) && sig.hasSameParameterSignature(target)) {
                return i;
            }
        }
        return -1;
    }

    private static int findMatchingMethodIndex(List<FunctionSymbol> methods, FunctionSymbol target) {
        for (int i = 0; i < methods.size(); i++) {
            FunctionSymbol sig = methods.get(i);
            if (sig.name().equals(target.name()) && sig.hasSameParameterSignature(target)) {
                return i;
            }
        }
        return -1;
    }
}