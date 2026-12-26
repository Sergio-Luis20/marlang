package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;

import java.util.*;

/**
 * Computes deterministic, declaration-order-independent vtable and itable layouts directly
 * from {@link CompositeSemanticType} metadata so separate modules agree on slot indices.
 * <p>
 * Every logical virtual/interface method occupies a paired slot in the emitted LLVM array:
 * {@code 1 + 2*k} for the safe implementation and {@code 1 + 2*k + 1} for the {@code @UnsafeCall}
 * implementation (automatically falling back to the safe implementation when no concrete
 * {@code @UnsafeCall} variant is provided, without requiring interfaces to declare {@code @UnsafeCall}).
 */
final class OoLayoutBuilder {

    record VtableSlot(
            FunctionSymbol slotSignature,
            FunctionSymbol implementation,
            CompositeSemanticType implOwner,
            boolean isInterfaceDefault,
            FunctionSymbol unsafeImplementation,
            CompositeSemanticType unsafeImplOwner,
            boolean unsafeIsInterfaceDefault
    ) {
        boolean isAbstract() {
            return implementation == null || implementation.modifiers().contains(TokenType.KW_ABSTRACT);
        }

        boolean isUnsafeAbstract() {
            return unsafeImplementation == null || unsafeImplementation.modifiers().contains(TokenType.KW_ABSTRACT);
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

    static List<VtableSlot> computeClassVtable(CompositeSemanticType cls) {
        if (!cls.isClass()) {
            return List.of();
        }
        List<VtableSlot> slots = new ArrayList<>();
        if (cls.superClass().isPresent()) {
            slots.addAll(computeClassVtable(cls.superClass().get()));
        }

        for (FunctionSymbol method : cls.allDeclaredInstanceMethods()) {
            if (method.modifiers().contains(TokenType.KW_PRIVATE)) {
                continue;
            }
            Optional<FunctionSymbol> ownUnsafe = cls.findOwnUnsafeVariant(method, false)
                    .filter(u -> !u.modifiers().contains(TokenType.KW_PRIVATE) && !u.modifiers().contains(TokenType.KW_ABSTRACT));
            FunctionSymbol unsafeImpl = ownUnsafe.orElse(method);
            int existingIdx = findMatchingSlotIndex(slots, method);
            if (existingIdx >= 0) {
                VtableSlot prev = slots.get(existingIdx);
                slots.set(existingIdx, new VtableSlot(
                        prev.slotSignature(),
                        method, cls, false,
                        unsafeImpl, cls, false
                ));
            } else {
                slots.add(new VtableSlot(
                        method,
                        method, cls, false,
                        unsafeImpl, cls, false
                ));
            }
        }

        List<FunctionSymbol> ifaceSignatures = new ArrayList<>();
        for (CompositeSemanticType iface : cls.allSuperInterfaces()) {
            for (FunctionSymbol ifaceMethod : iface.allDeclaredInstanceMethods()) {
                if (ifaceMethod.modifiers().contains(TokenType.KW_PRIVATE)) {
                    continue;
                }
                if (findMatchingMethodIndex(ifaceSignatures, ifaceMethod) < 0) {
                    ifaceSignatures.add(ifaceMethod);
                }
            }
        }

        for (FunctionSymbol sig : ifaceSignatures) {
            if (cls.hasConcreteClassOrValueMethod(sig)) {
                continue;
            }
            Optional<CompositeSemanticType.InterfaceMethodCandidate> bestDefault =
                    cls.findMaximallySpecificInterfaceMethods(sig).stream()
                            .filter(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT))
                            .findFirst();
            if (bestDefault.isEmpty()) {
                continue;
            }
            CompositeSemanticType.InterfaceMethodCandidate best = bestDefault.get();
            FunctionSymbol unsafeDef = best.declaringInterface()
                    .findOwnUnsafeVariant(best.method(), false)
                    .filter(u -> !u.modifiers().contains(TokenType.KW_ABSTRACT))
                    .orElse(best.method());
            int existingIdx = findMatchingSlotIndex(slots, sig);
            if (existingIdx >= 0) {
                VtableSlot prev = slots.get(existingIdx);
                if (prev.isAbstract() || prev.isInterfaceDefault()) {
                    slots.set(existingIdx, new VtableSlot(
                            prev.slotSignature(),
                            best.method(), best.declaringInterface(), true,
                            unsafeDef, best.declaringInterface(), true
                    ));
                }
            } else {
                slots.add(new VtableSlot(
                        best.method(),
                        best.method(), best.declaringInterface(), true,
                        unsafeDef, best.declaringInterface(), true
                ));
            }
        }

        return Collections.unmodifiableList(slots);
    }

    static int findClassVtableSlotIndex(CompositeSemanticType cls, FunctionSymbol target, boolean unsafeCall) {
        List<VtableSlot> slots = computeClassVtable(cls);
        int idx = findMatchingSlotIndex(slots, target);
        return idx < 0 ? -1 : (1 + idx * 2 + (unsafeCall ? 1 : 0));
    }

    static int findClassVtableSlotIndex(CompositeSemanticType cls, FunctionSymbol target) {
        return findClassVtableSlotIndex(cls, target, target.isUnsafeCall());
    }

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

    static int findInterfaceSlotIndex(CompositeSemanticType iface, FunctionSymbol target, boolean unsafeCall) {
        List<FunctionSymbol> slots = computeInterfaceSlots(iface);
        int idx = findMatchingMethodIndex(slots, target);
        return idx < 0 ? -1 : (1 + idx * 2 + (unsafeCall ? 1 : 0));
    }

    static int findInterfaceSlotIndex(CompositeSemanticType iface, FunctionSymbol target) {
        return findInterfaceSlotIndex(iface, target, target.isUnsafeCall());
    }

    static Optional<ResolvedImpl> resolveConcreteImplementation(
            CompositeSemanticType concreteType,
            FunctionSymbol requiredMethod
    ) {
        return resolveConcreteImplementation(concreteType, requiredMethod, false);
    }

    static Optional<ResolvedImpl> resolveConcreteImplementation(
            CompositeSemanticType concreteType,
            FunctionSymbol requiredMethod,
            boolean unsafeCall
    ) {
        if (unsafeCall) {
            CompositeSemanticType cur = concreteType;
            Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            while (cur != null && visited.add(cur)) {
                for (FunctionSymbol cand : cur.resolveUnsafeInstanceMethods(requiredMethod.name())) {
                    if (!cand.modifiers().contains(TokenType.KW_PRIVATE)
                            && !cand.modifiers().contains(TokenType.KW_ABSTRACT)
                            && cand.hasSameParameterSignature(requiredMethod)) {
                        return Optional.of(new ResolvedImpl(cand, cur, false));
                    }
                }
                for (FunctionSymbol safeCand : cur.resolveInstanceMethods(requiredMethod.name())) {
                    if (!safeCand.modifiers().contains(TokenType.KW_PRIVATE)
                            && !safeCand.modifiers().contains(TokenType.KW_ABSTRACT)
                            && safeCand.hasSameParameterSignature(requiredMethod)) {
                        return Optional.of(new ResolvedImpl(safeCand, cur, false));
                    }
                }
                cur = cur.superClass().orElse(null);
            }

            if (concreteType.isEnum() && concreteType.hasVariantOverrideFor(requiredMethod)) {
                return Optional.of(new ResolvedImpl(requiredMethod, concreteType, false));
            }

            return concreteType.findMaximallySpecificInterfaceMethods(requiredMethod).stream()
                    .filter(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT))
                    .findFirst()
                    .map(c -> {
                        FunctionSymbol unsafeDef = c.declaringInterface()
                                .findOwnUnsafeVariant(c.method(), false)
                                .filter(u -> !u.modifiers().contains(TokenType.KW_ABSTRACT))
                                .orElse(c.method());
                        return new ResolvedImpl(unsafeDef, c.declaringInterface(), true);
                    });
        }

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

        if (concreteType.isEnum() && concreteType.hasVariantOverrideFor(requiredMethod)) {
            return Optional.of(new ResolvedImpl(requiredMethod, concreteType, false));
        }

        return concreteType.findMaximallySpecificInterfaceMethods(requiredMethod).stream()
                .filter(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT))
                .findFirst()
                .map(c -> new ResolvedImpl(c.method(), c.declaringInterface(), true));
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
