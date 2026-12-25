package com.mar.compiler.semantic.pass;

import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.model.HasResolution;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;

/**
 * Shared compile-time static {@code has} / {@code has set} attribute resolver used by
 * both {@link SemanticPatternAnalyzer} and {@link GenericInstantiator} (for {@code <T has U>} constraints).
 */
final class StaticHasResolver {

    private record Candidate(
            HasResolution resolution,
            boolean exposed,
            boolean exactMatch
    ) {
    }

    private StaticHasResolver() {
    }

    static HasResolution resolveForConstraint(
            SemanticType receiverType,
            SemanticType attrType,
            boolean needRead,
            boolean needWrite,
            ModuleId callerModule,
            CompositeSemanticType callerType,
            SemanticModel model
    ) {
        if (receiverType == null || receiverType.isError() || attrType == null || attrType.isError()
                || attrType.isVoid() || receiverType == NullType.INSTANCE) {
            return HasResolution.alwaysFalse();
        }
        boolean needsNullCheck = receiverType.isNullable();
        SemanticType base = receiverType;
        if (receiverType instanceof PointerSemanticType(SemanticType pointee)) {
            base = pointee;
            needsNullCheck = true;
        } else if (receiverType instanceof ManagedRefSemanticType(SemanticType target)
                && !TypeCompatibility.isDelegateType(receiverType)) {
            base = target;
            needsNullCheck = true;
        }
        if (!(base instanceof CompositeSemanticType comp) || comp.isAnnotation()) {
            return HasResolution.alwaysFalse();
        }
        return resolveStaticHas(comp, attrType, needRead, needWrite, true, needsNullCheck, callerModule, callerType, model);
    }

    static HasResolution resolveStaticHas(
            CompositeSemanticType owner,
            SemanticType attrType,
            boolean needRead,
            boolean needWrite,
            boolean needsNullCheck,
            ModuleId callerModule,
            CompositeSemanticType callerType,
            SemanticModel model
    ) {
        return resolveStaticHas(owner, attrType, needRead, needWrite, false, needsNullCheck, callerModule, callerType, model);
    }

    private static HasResolution resolveStaticHas(
            CompositeSemanticType owner,
            SemanticType attrType,
            boolean needRead,
            boolean needWrite,
            boolean invariantWrite,
            boolean needsNullCheck,
            ModuleId callerModule,
            CompositeSemanticType callerType,
            SemanticModel model
    ) {
        List<Candidate> candidates = new ArrayList<>();

        // 1. Instance fields (excluding synthetic property backing fields '$field$...').
        for (FieldSymbol field : owner.allInstanceFields()) {
            if (field.name().startsWith("$field$")) {
                continue;
            }
            if (owner.isRecord()) {
                if (needWrite) continue;
                Set<TokenType> accMods = owner.recordComponentAccessorModifiers(field);
                if (!isAccessible(accMods, owner, owner, true, callerModule, callerType)) continue;
                int matchKind = classifyAttributeTypeMatch(field.type(), attrType, needWrite, invariantWrite);
                if (matchKind == 0) continue;
                Optional<FunctionSymbol> accessorOpt = owner.findExactInstanceMethod(field.name(), List.of());
                if (accessorOpt.isEmpty()) continue;
                boolean exposed = owner.isExposedField(field) || owner.isExposedMethod(accessorOpt.get());
                candidates.add(new Candidate(
                        HasResolution.staticRecordAccessor(owner, accessorOpt.get(), field.type(), needsNullCheck),
                        exposed,
                        matchKind == 2
                ));
                continue;
            }

            if (!isAccessible(field.modifiers(), field.owner(), owner, true, callerModule, callerType)) {
                continue;
            }
            if (needWrite && field.isConst()) {
                continue;
            }
            int matchKind = classifyAttributeTypeMatch(field.type(), attrType, needWrite, invariantWrite);
            if (matchKind == 0) {
                continue;
            }
            boolean exposed = field.owner().isExposedField(field);
            candidates.add(new Candidate(
                    HasResolution.staticField(owner, field, needsNullCheck),
                    exposed,
                    matchKind == 2
            ));
        }

        // 2. Instance properties (deduplicated across superclass chain and superinterfaces).
        Set<String> seenProps = new LinkedHashSet<>();
        CompositeSemanticType curPropOwner = owner;
        Set<CompositeSemanticType> visitedPropOwners = Collections.newSetFromMap(new IdentityHashMap<>());
        while (curPropOwner != null && visitedPropOwners.add(curPropOwner)) {
            for (CompositeSemanticType.PropertyInfo p : curPropOwner.allDeclaredProperties()) {
                if (!p.isStatic()) seenProps.add(p.name());
            }
            curPropOwner = curPropOwner.superClass().orElse(null);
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
                if (!isAccessible(getter.modifiers(), declOwner, owner, true, callerModule, callerType)) continue;
            }
            if (needWrite) {
                if (prop.setter().isEmpty()) continue;
                FunctionSymbol setter = prop.setter().get();
                CompositeSemanticType declOwner = model.getMemberOwner(setter).orElse(prop.owner());
                if (!isAccessible(setter.modifiers(), declOwner, owner, true, callerModule, callerType)) continue;
            }
            int matchKind = classifyAttributeTypeMatch(prop.type(), attrType, needWrite, invariantWrite);
            if (matchKind == 0) continue;
            boolean exposed = prop.owner().isExposedProperty(prop);
            candidates.add(new Candidate(
                    HasResolution.staticProperty(owner, prop, needsNullCheck),
                    exposed,
                    matchKind == 2
            ));
        }

        // 3. Instance methods when querying a delegate type Ret(P...)^ and read-only.
        if (!needWrite && attrType instanceof ManagedRefSemanticType(SemanticType delTarget)
                && delTarget instanceof FunctionSemanticType targetFnSig) {
            Set<String> methodNames = new LinkedHashSet<>();
            CompositeSemanticType curMethOwner = owner;
            Set<CompositeSemanticType> visitedMethOwners = Collections.newSetFromMap(new IdentityHashMap<>());
            while (curMethOwner != null && visitedMethOwners.add(curMethOwner)) {
                for (FunctionSymbol m : curMethOwner.allDeclaredInstanceMethods()) methodNames.add(m.name());
                curMethOwner = curMethOwner.superClass().orElse(null);
            }
            for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
                for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) methodNames.add(m.name());
            }
            for (String mName : methodNames) {
                if (mName.startsWith("$get$") || mName.startsWith("$set$")) continue;
                if ("toString".equals(mName) || "hashCode".equals(mName) || "equals".equals(mName)) continue;
                for (FunctionSymbol m : owner.resolveInstanceMethodsInHierarchy(mName)) {
                    if (!owner.isInterface() && m.modifiers().contains(TokenType.KW_ABSTRACT)) continue;
                    CompositeSemanticType declOwner = model.getMemberOwner(m).orElse(owner);
                    if (!isAccessible(m.modifiers(), declOwner, owner, true, callerModule, callerType)) continue;
                    if (!m.signature().equals(targetFnSig)) continue;
                    boolean exposed = declOwner.isExposedMethod(m);
                    candidates.add(new Candidate(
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
        List<Candidate> exposedList = candidates.stream().filter(Candidate::exposed).toList();
        if (exposedList.size() == 1) {
            return exposedList.getFirst().resolution();
        }
        if (exposedList.size() > 1) {
            return HasResolution.alwaysFalse();
        }
        if (candidates.size() == 1) {
            return candidates.getFirst().resolution();
        }
        List<Candidate> exactList = candidates.stream().filter(Candidate::exactMatch).toList();
        if (exactList.size() == 1) {
            return exactList.getFirst().resolution();
        }
        return HasResolution.alwaysFalse();
    }

    static boolean isAccessible(
            Set<TokenType> memberModifiers,
            CompositeSemanticType declaringOwner,
            CompositeSemanticType receiverType,
            boolean isInstanceMember,
            ModuleId callerModule,
            CompositeSemanticType callerType
    ) {
        if (callerType != null && callerType == declaringOwner) {
            return true;
        }
        if (memberModifiers.contains(TokenType.KW_PRIVATE)) {
            return false;
        }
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

    /**
     * Returns 2 for exact match, 1 for subtype/delegate-promotion match, 0 for no match.
     */
    static int classifyAttributeTypeMatch(SemanticType memberType, SemanticType queryType, boolean needWrite) {
        return classifyAttributeTypeMatch(memberType, queryType, needWrite, false);
    }

    static int classifyAttributeTypeMatch(
            SemanticType memberType,
            SemanticType queryType,
            boolean needWrite,
            boolean invariantWrite
    ) {
        if (memberType.equals(queryType)) {
            return 2;
        }
        // Writable generic constraints ('has set T') require invariance so reads yield T and writes accept any T safely.
        if (needWrite && invariantWrite) {
            return 0;
        }
        if (queryType == ObjectSemanticType.INSTANCE) {
            if (memberType instanceof DummySemanticType
                    || (memberType instanceof CompositeSemanticType mc && mc.isReferenceType())) {
                return 1;
            }
            return 0;
        }
        if (queryType instanceof DummySemanticType) {
            return (memberType instanceof CompositeSemanticType mc && mc.isDummy()) ? 1 : 0;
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
}