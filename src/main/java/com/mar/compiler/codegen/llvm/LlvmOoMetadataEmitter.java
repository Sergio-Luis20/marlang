package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.codegen.llvm.LlvmHasCodegen.AttrTableRef;

/**
 * Emits LLVM OO metadata (vtables, TypeInfo, interface itables, default-method bridges, and covariant return thunks).
 */
final class LlvmOoMetadataEmitter {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final Set<String> emittedBuiltInArrayTypeInfos = new HashSet<>();
    private final Set<String> emittedBuiltInArrayItables = new HashSet<>();
    private final Set<String> emittedBuiltInComparableTypeInfos = new HashSet<>();
    private final Set<String> emittedBuiltInComparableItables = new HashSet<>();
    private final Set<String> emittedSamTypeInfos = new HashSet<>();
    private final Set<String> emittedSamItables = new HashSet<>();
    private final Set<String> emittedRuntimeTypeInfos = new HashSet<>();

    LlvmOoMetadataEmitter(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    private static String qualifiedTypeInfoName(CompositeSemanticType owner) {
        if (owner.ownerModule() != null && !owner.ownerModule().isAnonymous()) {
            return owner.ownerModule().qualifiedName() + "." + owner.name();
        }
        return owner.name();
    }

    void emitOoMetadataIfNeeded(Statement typeDecl) {
        emitOoMetadataForType(cg.getCompositeOwner(typeDecl));
    }

    void emitOoMetadataForType(CompositeSemanticType owner) {
        if (owner.isAnnotation()) {
            return;
        }
        if (owner.isDummy()) {
            boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
            boolean isLinkonce = cg.isLinkonceType(owner);
            runtime.declareOoTypes();
            runtime.requireDummyTypeInfo();

            cg.dummyGen.emitStaticDummyCloneFunction(owner);
            cg.dummyGen.emitStaticDummyDescriptor(owner);

            AttrTableRef attrTable = cg.hasGen.emitAttrEntriesForType(owner);
            String typeInfoRaw = NameMangler.mangleTypeInfo(owner);
            StringGlobal nameStr = module.internString(qualifiedTypeInfoName(owner));
            String superTiPtr = "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
            if (owner.superClass().isPresent()) {
                CompositeSemanticType superDum = owner.superClass().get();
                ensureTypeInfoDeclared(superDum);
                superTiPtr = "@" + NameMangler.mangleTypeInfo(superDum);
            }
            cg.addGlobalDef(
                    typeInfoRaw, isLinkonce, isPrivate,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr " + superTiPtr
                            + ", i64 0, ptr null"
                            + ", i64 " + attrTable.count()
                            + ", ptr " + attrTable.ptrOperand() + " }"
            );
            String vtRaw = NameMangler.mangleVtable(owner);
            cg.addGlobalDef(
                    vtRaw, isLinkonce, isPrivate,
                    "constant [2 x ptr] [ ptr @" + typeInfoRaw + ", ptr @" + NameMangler.mangleDummyDesc(owner) + " ]"
            );
            return;
        }
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        boolean isLinkonce = cg.isLinkonceType(owner);

        runtime.declareOoTypes();
        String typeInfoRaw = NameMangler.mangleTypeInfo(owner);
        String typeInfoName = "@" + typeInfoRaw;

        if (owner.isInterface()) {
            String ifaceIdRaw = NameMangler.mangleIfaceId(owner);
            cg.addGlobalDef(ifaceIdRaw, isLinkonce, isPrivate, "constant i8 0");

            Set<CompositeSemanticType> superIfaces = owner.allSuperInterfaces();
            List<String> superEntries = new ArrayList<>(superIfaces.size());
            for (CompositeSemanticType sup : superIfaces) {
                ensureIfaceIdDeclared(sup);
                String supId = "@" + NameMangler.mangleIfaceId(sup);
                superEntries.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " { ptr " + supId + ", ptr " + supId + " }");
            }
            String entriesPtr = "null";
            if (!superEntries.isEmpty()) {
                String entriesName = "@" + NameMangler.mangleIfaceEntries(owner);
                module.addGlobalDefinition(
                        entriesName + " = internal constant [" + superEntries.size() + " x "
                                + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                                + String.join(", ", superEntries) + " ]"
                );
                entriesPtr = entriesName;
            }
            StringGlobal nameStr = module.internString(qualifiedTypeInfoName(owner));
            cg.addGlobalDef(
                    typeInfoRaw, isLinkonce, isPrivate,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null"
                            + ", i64 " + superEntries.size()
                            + ", ptr " + entriesPtr
                            + ", i64 0, ptr null }"
            );
            return;
        }

        Set<CompositeSemanticType> allIfaces = owner.allSuperInterfaces();

        // 1. Emit an itable global for every implemented interface (direct or transitive).
        List<String> entryLiterals = new ArrayList<>(allIfaces.size());
        for (CompositeSemanticType iface : allIfaces) {
            String itableRaw = NameMangler.mangleItable(owner, iface);
            String itableName = "@" + itableRaw;
            List<FunctionSymbol> ifaceSlots = OoLayoutBuilder.computeInterfaceSlots(iface);
            StringBuilder elems = new StringBuilder();
            elems.append("ptr ").append(typeInfoName);
            for (FunctionSymbol req : ifaceSlots) {
                elems.append(", ");
                Optional<OoLayoutBuilder.ResolvedImpl> safeOpt =
                        OoLayoutBuilder.resolveConcreteImplementation(owner, req, false);
                if (safeOpt.isEmpty()) {
                    elems.append("ptr null");
                } else {
                    OoLayoutBuilder.ResolvedImpl impl = safeOpt.get();
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner, req, impl.method(), impl.owner(), impl.isInterfaceDefault()
                    ));
                }
                elems.append(", ");
                Optional<OoLayoutBuilder.ResolvedImpl> unsafeOpt =
                        OoLayoutBuilder.resolveConcreteImplementation(owner, req, true);
                if (unsafeOpt.isEmpty()) {
                    elems.append("ptr null");
                } else {
                    OoLayoutBuilder.ResolvedImpl impl = unsafeOpt.get();
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner, req, impl.method(), impl.owner(), impl.isInterfaceDefault()
                    ));
                }
            }
            int arrayLen = 1 + ifaceSlots.size() * 2;
            cg.addGlobalDef(itableRaw, isLinkonce, isPrivate, "constant [" + arrayLen + " x ptr] [ " + elems + " ]");

            ensureIfaceIdDeclared(iface);
            entryLiterals.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE
                    + " { ptr @" + NameMangler.mangleIfaceId(iface) + ", ptr " + itableName + " }");
        }

        String entriesPtr = "null";
        if (!entryLiterals.isEmpty()) {
            String entriesName = "@" + NameMangler.mangleIfaceEntries(owner);
            module.addGlobalDefinition(
                    entriesName + " = internal constant [" + entryLiterals.size() + " x "
                            + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                            + String.join(", ", entryLiterals) + " ]"
            );
            entriesPtr = entriesName;
        }

        // 1.5. Emit attribute metadata table for runtime 'has' / 'has set' on concrete types.
        AttrTableRef attrTable = owner.isAbstract()
                ? new AttrTableRef(0, "null")
                : cg.hasGen.emitAttrEntriesForType(owner);

        // 2. Emit TypeInfo global.
        StringGlobal nameStr = module.internString(qualifiedTypeInfoName(owner));
        String superTiPtr = "null";
        if (owner.isClass() && owner.superClass().isPresent()) {
            CompositeSemanticType superCls = owner.superClass().get();
            ensureTypeInfoDeclared(superCls);
            superTiPtr = "@" + NameMangler.mangleTypeInfo(superCls);
        }
        cg.addGlobalDef(
                typeInfoRaw, isLinkonce, isPrivate,
                "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                        + " { ptr " + nameStr.globalName()
                        + ", ptr " + superTiPtr
                        + ", i64 " + entryLiterals.size()
                        + ", ptr " + entriesPtr
                        + ", i64 " + attrTable.count()
                        + ", ptr " + attrTable.ptrOperand() + " }"
        );

        // 3. For classes, emit the vtable global [1 + N x ptr].
        if (owner.isClass()) {
            List<OoLayoutBuilder.VtableSlot> slots = OoLayoutBuilder.computeClassVtable(owner);
            StringBuilder elems = new StringBuilder();
            elems.append("ptr ").append(typeInfoName);
            for (OoLayoutBuilder.VtableSlot slot : slots) {
                elems.append(", ");
                if (slot.isAbstract()) {
                    elems.append("ptr null");
                } else {
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner,
                            slot.slotSignature(),
                            slot.implementation(),
                            slot.implOwner(),
                            slot.isInterfaceDefault()
                    ));
                }
                elems.append(", ");
                if (slot.isUnsafeAbstract()) {
                    elems.append("ptr null");
                } else {
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner,
                            slot.slotSignature(),
                            slot.unsafeImplementation(),
                            slot.unsafeImplOwner(),
                            slot.unsafeIsInterfaceDefault()
                    ));
                }
            }
            int vtLen = 1 + slots.size() * 2;
            String vtRaw = NameMangler.mangleVtable(owner);
            cg.addGlobalDef(vtRaw, isLinkonce, isPrivate, "constant [" + vtLen + " x ptr] [ " + elems + " ]");
        }
    }

    private String resolveDispatchEntryPointer(
            CompositeSemanticType concreteOwner,
            FunctionSymbol slotSignature,
            FunctionSymbol implMethod,
            CompositeSemanticType implOwner,
            boolean isInterfaceDefault
    ) {
        SemanticType slotRet = slotSignature.signature().returnType();
        SemanticType implRet = implMethod.signature().returnType();

        if (isInterfaceDefault) {
            return "@" + emitInterfaceDefaultBridge(concreteOwner, implOwner, implMethod, slotRet);
        }

        cg.ensureMemberFunctionDeclared(implOwner, implMethod, false, false);
        String implMangled = NameMangler.mangleMemberFunction(implOwner, implMethod, false, false);

        boolean needsIfaceRewrap = slotRet instanceof CompositeSemanticType sr && sr.isInterface()
                && !implRet.equals(slotRet);
        if (needsIfaceRewrap || !LlvmTypeMapper.map(implRet).equals(LlvmTypeMapper.map(slotRet))) {
            return "@" + emitCovariantReturnThunk(concreteOwner, implOwner, implMethod, slotRet);
        }
        return "@" + implMangled;
    }

    String emitInterfaceDefaultBridge(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol defaultMethod,
            SemanticType slotReturnType
    ) {
        String bridgeName = NameMangler.mangleDefaultMethodBridge(concreteOwner, ifaceOwner, defaultMethod, slotReturnType);
        if (!cg.emittedThunks.add(bridgeName)) {
            return bridgeName;
        }

        cg.ensureMemberFunctionDeclared(ifaceOwner, defaultMethod, false, false);
        FunctionSemanticType sig = defaultMethod.signature();
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());

        StringBuilder headerParams = new StringBuilder("ptr %this");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            callArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + slotRetLlvm + " @" + bridgeName + "(" + headerParams + ")"
        );
        String itableRef = "@" + NameMangler.mangleItable(concreteOwner, ifaceOwner);
        String ifacePacked = LlvmRuntimeEmitter.packInterface(fn, "%this", itableRef, "iface");
        String implMangled = NameMangler.mangleMemberFunction(ifaceOwner, defaultMethod, false, false);

        if (sig.returnType().isVoid()) {
            fn.emit("call void @" + implMangled + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String raw = fn.nextTemp("raw");
            fn.emit(raw + " = call " + implRetLlvm + " @" + implMangled
                    + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            LlvmValue conv = cg.opGen.convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return bridgeName;
    }

    private String emitCovariantReturnThunk(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType implOwner,
            FunctionSymbol implMethod,
            SemanticType slotReturnType
    ) {
        String thunkName = NameMangler.mangleCovariantThunk(concreteOwner, implMethod, slotReturnType);
        if (!cg.emittedThunks.add(thunkName)) {
            return thunkName;
        }

        cg.ensureMemberFunctionDeclared(implOwner, implMethod, false, false);
        FunctionSemanticType sig = implMethod.signature();
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());

        StringBuilder headerParams = new StringBuilder("ptr %this");
        StringBuilder callArgs = new StringBuilder("ptr %this");
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            callArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + slotRetLlvm + " @" + thunkName + "(" + headerParams + ")"
        );
        String implMangled = NameMangler.mangleMemberFunction(implOwner, implMethod, false, false);
        String raw = fn.nextTemp("raw");
        fn.emit(raw + " = call " + implRetLlvm + " @" + implMangled + "(" + callArgs + ")");
        LlvmValue conv = cg.opGen.convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
        fn.emitTerminator("ret " + conv.typed());
        module.addFunction(fn);
        return thunkName;
    }

    List<String> llvmParamTypes(FunctionSemanticType sig) {
        int count = sig.parameterTypes().size();
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (sig.variadic() && i == count - 1) {
                out.add(LlvmTypeMapper.SLICE_LLVM_TYPE);
            } else {
                out.add(LlvmTypeMapper.map(sig.parameterTypes().get(i)));
            }
        }
        return out;
    }

    void ensureVtableDeclared(CompositeSemanticType cls) {
        if (cls.isBuiltin()) {
            cg.requireBuiltinType(cls);
            return;
        }
        if (cg.isDefinedInThisModule(cls)) {
            return;
        }
        String name = "@" + NameMangler.mangleVtable(cls);
        int len = cls.isDummy() ? 2 : (1 + OoLayoutBuilder.computeClassVtable(cls).size() * 2);
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
    }

    String ensureAnyTypeInfoPtr(SemanticType type) {
        runtime.declareOoTypes();
        if (type instanceof CompositeSemanticType comp && !comp.isAnnotation()) {
            ensureTypeInfoDeclared(comp);
            return "@" + NameMangler.mangleTypeInfo(comp);
        }
        if (type instanceof DummySemanticType) {
            runtime.requireDummyTypeInfo();
            return "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
        }
        String raw = NameMangler.mangleRuntimeTypeInfo(type);
        if (emittedRuntimeTypeInfos.add(raw)) {
            StringGlobal nameStr = module.internString(type.displayName());
            cg.addGlobalDef(
                    raw, true, false,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null, i64 0, ptr null, i64 0, ptr null }"
            );
        }
        return "@" + raw;
    }

    void ensureTypeInfoDeclared(CompositeSemanticType type) {
        runtime.declareOoTypes();
        if (type.isBuiltin()) {
            cg.requireBuiltinType(type);
            return;
        }
        if (cg.isDefinedInThisModule(type)) {
            return;
        }
        String name = "@" + NameMangler.mangleTypeInfo(type);
        module.declareExtern(name, name + " = external constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE);
    }

    void ensureIfaceIdDeclared(CompositeSemanticType iface) {
        if (iface.isBuiltin()) {
            cg.requireBuiltinType(iface);
            return;
        }
        if (cg.isDefinedInThisModule(iface)) {
            return;
        }
        String name = "@" + NameMangler.mangleIfaceId(iface);
        module.declareExtern(name, name + " = external constant i8");
    }

    void ensureItableDeclared(CompositeSemanticType concrete, CompositeSemanticType iface) {
        if (iface.isBuiltin()) {
            cg.requireBuiltinType(iface);
        }
        if (concrete.isBuiltin()) {
            cg.requireBuiltinType(concrete);
            return;
        }
        if (cg.isDefinedInThisModule(concrete)) {
            return;
        }
        String name = "@" + NameMangler.mangleItable(concrete, iface);
        int len = 1 + OoLayoutBuilder.computeInterfaceSlots(iface).size() * 2;
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
    }

    // ==================== Built-in Array/Slice/FixedArray ISP Protocol Itables ====================

    String ensureBuiltInArrayProtocolItable(SemanticType arrayType, CompositeSemanticType targetIface) {
        runtime.declareOoTypes();
        SemanticType elemType = BuiltinTypes.builtInArrayElementType(arrayType).orElseThrow();
        String tiRaw = NameMangler.mangleBuiltInArrayTypeInfo(arrayType);
        String tiName = "@" + tiRaw;

        // Collect all protocol interfaces instantiated for elemType (plus targetIface & its superinterfaces)
        Set<CompositeSemanticType> protocolIfaces = new LinkedHashSet<>();
        protocolIfaces.add(targetIface);
        protocolIfaces.addAll(targetIface.allSuperInterfaces());
        model.genericInstantiator().findCachedType(BuiltinTypes.INDEXABLE_TEMPLATE, List.of(PrimitiveType.ULONG, elemType))
                .ifPresent(protocolIfaces::add);
        model.genericInstantiator().findCachedType(BuiltinTypes.WRITABLE_INDEXABLE_TEMPLATE, List.of(PrimitiveType.ULONG, elemType))
                .ifPresent(protocolIfaces::add);
        model.genericInstantiator().findCachedType(BuiltinTypes.SLICEABLE_TEMPLATE, List.of(elemType))
                .ifPresent(protocolIfaces::add);
        model.genericInstantiator().findCachedType(BuiltinTypes.WRITABLE_SLICEABLE_TEMPLATE, List.of(elemType))
                .ifPresent(protocolIfaces::add);

        List<String> ifaceEntries = new ArrayList<>(protocolIfaces.size());
        for (CompositeSemanticType iface : protocolIfaces) {
            ensureIfaceIdDeclared(iface);
            String itRaw = emitSingleBuiltInArrayItable(arrayType, elemType, iface, tiName);
            ifaceEntries.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE
                    + " { ptr @" + NameMangler.mangleIfaceId(iface) + ", ptr @" + itRaw + " }");
        }

        if (emittedBuiltInArrayTypeInfos.add(tiRaw)) {
            String entriesPtr = "null";
            if (!ifaceEntries.isEmpty()) {
                String entriesRaw = NameMangler.mangleBuiltInArrayIfaceEntries(arrayType);
                cg.addGlobalDef(entriesRaw, true, false,
                        "constant [" + ifaceEntries.size() + " x " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                                + String.join(", ", ifaceEntries) + " ]");
                entriesPtr = "@" + entriesRaw;
            }
            StringGlobal nameStr = module.internString(arrayType.displayName());
            cg.addGlobalDef(
                    tiRaw, true, false,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null"
                            + ", i64 " + ifaceEntries.size()
                            + ", ptr " + entriesPtr
                            + ", i64 0, ptr null }"
            );
        }

        return "@" + NameMangler.mangleBuiltInArrayItable(arrayType, targetIface);
    }

    String ensureBuiltInComparableItable(SemanticType valueType, CompositeSemanticType targetIface) {
        runtime.declareOoTypes();
        ensureIfaceIdDeclared(targetIface);
        String tiRaw = NameMangler.mangleBuiltInComparableTypeInfo(valueType);
        String tiName = "@" + tiRaw;
        String itRaw = NameMangler.mangleBuiltInComparableItable(valueType, targetIface);

        if (emittedBuiltInComparableItables.add(itRaw)) {
            String thunk = emitBuiltInComparableCompareToThunk(valueType);
            List<FunctionSymbol> slots = OoLayoutBuilder.computeInterfaceSlots(targetIface);
            StringBuilder elems = new StringBuilder();
            elems.append("ptr ").append(tiName);
            for (FunctionSymbol req : slots) {
                if ("compareTo".equals(req.name())) {
                    elems.append(", ptr @").append(thunk).append(", ptr @").append(thunk);
                } else {
                    throw new IllegalStateException("Unexpected Comparable method slot: " + req.name());
                }
            }
            cg.addGlobalDef(itRaw, true, false, "constant [" + (1 + slots.size() * 2) + " x ptr] [ " + elems + " ]");
        }

        if (emittedBuiltInComparableTypeInfos.add(tiRaw)) {
            String entriesRaw = NameMangler.mangleBuiltInComparableIfaceEntries(valueType);
            String entryVal = LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE
                    + " { ptr @" + NameMangler.mangleIfaceId(targetIface) + ", ptr @" + itRaw + " }";
            cg.addGlobalDef(entriesRaw, true, false,
                    "constant [1 x " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ " + entryVal + " ]");
            StringGlobal nameStr = module.internString(valueType.displayName());
            cg.addGlobalDef(
                    tiRaw, true, false,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null, i64 1, ptr @" + entriesRaw + ", i64 0, ptr null }"
            );
        }

        return "@" + itRaw;
    }

    private String emitBuiltInComparableCompareToThunk(SemanticType valueType) {
        String fnName = NameMangler.mangleBuiltInComparableThunk(valueType);
        if (!cg.emittedThunks.add(fnName)) {
            return fnName;
        }
        String valLlvm = LlvmTypeMapper.map(valueType);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i32", fnName, "ptr %box, " + valLlvm + " %other", false, true, false)
        );
        LlvmValue selfVal = cg.loadSlot("%box", valueType, "self", fn);
        LlvmValue otherVal = new LlvmValue(valLlvm, "%other", valueType);
        LlvmValue cmp = cg.builtInGen.emitCompareTo(selfVal, otherVal, fn);
        fn.emitTerminator("ret " + cmp.typed());
        module.addFunction(fn);
        return fnName;
    }

    private String emitSingleBuiltInArrayItable(
            SemanticType arrayType,
            SemanticType elemType,
            CompositeSemanticType iface,
            String tiName
    ) {
        String itRaw = NameMangler.mangleBuiltInArrayItable(arrayType, iface);
        if (!emittedBuiltInArrayItables.add(itRaw)) {
            return itRaw;
        }
        List<FunctionSymbol> slots = OoLayoutBuilder.computeInterfaceSlots(iface);
        StringBuilder elems = new StringBuilder();
        elems.append("ptr ").append(tiName);
        for (FunctionSymbol req : slots) {
            switch (req.name()) {
                case "get" -> {
                    elems.append(", ptr @").append(emitBuiltInArrayGetThunk(arrayType, elemType, false));
                    elems.append(", ptr @").append(emitBuiltInArrayGetThunk(arrayType, elemType, true));
                }
                case "size" -> {
                    String sz = emitBuiltInArraySizeThunk(arrayType);
                    elems.append(", ptr @").append(sz).append(", ptr @").append(sz);
                }
                case "set" -> {
                    elems.append(", ptr @").append(emitBuiltInArraySetThunk(arrayType, elemType, false));
                    elems.append(", ptr @").append(emitBuiltInArraySetThunk(arrayType, elemType, true));
                }
                case "slice" -> {
                    CompositeSemanticType retIf = (CompositeSemanticType) req.signature().returnType();
                    elems.append(", ptr @").append(emitBuiltInArraySliceThunk(arrayType, elemType, retIf, false));
                    elems.append(", ptr @").append(emitBuiltInArraySliceThunk(arrayType, elemType, retIf, true));
                }
                default -> throw new IllegalStateException("Unexpected protocol method on built-in array: " + req.name());
            }
        }
        cg.addGlobalDef(itRaw, true, false, "constant [" + (1 + slots.size() * 2) + " x ptr] [ " + elems + " ]");
        return itRaw;
    }

    private String emitBuiltInArrayGetThunk(SemanticType arrayType, SemanticType elemType, boolean unchecked) {
        String fnName = NameMangler.mangleBuiltInArrayProtocolThunk(arrayType, unchecked ? "get_u" : "get", null);
        if (!cg.emittedThunks.add(fnName)) {
            return fnName;
        }
        String elemLlvm = LlvmTypeMapper.map(elemType);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(elemLlvm, fnName, "ptr %box, i64 %idx", false, true, false)
        );
        String basePtr;
        String lenOp;
        if (arrayType instanceof FixedArraySemanticType fa) {
            basePtr = "%box";
            lenOp = Long.toString(fa.length());
        } else {
            String srcLlvm = (arrayType instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                    : LlvmTypeMapper.SLICE_LLVM_TYPE;
            String raw = fn.nextTemp("raw");
            basePtr = fn.nextTemp("buf");
            lenOp = fn.nextTemp("len");
            fn.emit(raw + " = load " + srcLlvm + ", ptr %box");
            fn.emit(basePtr + " = extractvalue " + srcLlvm + " " + raw + ", 0");
            fn.emit(lenOp + " = extractvalue " + srcLlvm + " " + raw + ", 1");
        }
        if (!unchecked) {
            String oob = fn.nextTemp("oob");
            String oobLbl = fn.nextLabel("ag.oob");
            String okLbl = fn.nextLabel("ag.ok");
            fn.emit(oob + " = icmp uge i64 %idx, " + lenOp);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Array index out of bounds", fn);

            fn.startBlock(okLbl);
        }
        String ep = fn.nextTemp("ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 %idx");
        LlvmValue val = cg.loadSlot(ep, elemType, "ev", fn);
        cg.arcGen.emitRetainValue(val, fn);
        fn.emitTerminator("ret " + val.typed());
        module.addFunction(fn);
        return fnName;
    }

    private String emitBuiltInArraySizeThunk(SemanticType arrayType) {
        String fnName = NameMangler.mangleBuiltInArrayProtocolThunk(arrayType, "size", null);
        if (!cg.emittedThunks.add(fnName)) {
            return fnName;
        }
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", fnName, "ptr %box", false, true, false)
        );
        if (arrayType instanceof FixedArraySemanticType fa) {
            fn.emitTerminator("ret i64 " + fa.length());
        } else {
            String lp = fn.nextTemp("lp");
            String len = fn.nextTemp("len");
            fn.emit(lp + " = getelementptr i8, ptr %box, i64 8");
            fn.emit(len + " = load i64, ptr " + lp);
            fn.emitTerminator("ret i64 " + len);
        }
        module.addFunction(fn);
        return fnName;
    }

    private String emitBuiltInArraySetThunk(SemanticType arrayType, SemanticType elemType, boolean unchecked) {
        String fnName = NameMangler.mangleBuiltInArrayProtocolThunk(arrayType, unchecked ? "set_u" : "set", null);
        if (!cg.emittedThunks.add(fnName)) {
            return fnName;
        }
        String elemLlvm = LlvmTypeMapper.map(elemType);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", fnName, "ptr %box, i64 %idx, " + elemLlvm + " %val", false, true, false)
        );
        String basePtr;
        String lenOp;
        if (arrayType instanceof FixedArraySemanticType fa) {
            basePtr = "%box";
            lenOp = Long.toString(fa.length());
        } else {
            String srcLlvm = (arrayType instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                    : LlvmTypeMapper.SLICE_LLVM_TYPE;
            String raw = fn.nextTemp("raw");
            basePtr = fn.nextTemp("buf");
            lenOp = fn.nextTemp("len");
            fn.emit(raw + " = load " + srcLlvm + ", ptr %box");
            fn.emit(basePtr + " = extractvalue " + srcLlvm + " " + raw + ", 0");
            fn.emit(lenOp + " = extractvalue " + srcLlvm + " " + raw + ", 1");
        }
        if (!unchecked) {
            String oob = fn.nextTemp("oob");
            String oobLbl = fn.nextLabel("as.oob");
            String okLbl = fn.nextLabel("as.ok");
            fn.emit(oob + " = icmp uge i64 %idx, " + lenOp);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Array index out of bounds", fn);

            fn.startBlock(okLbl);
        }
        String ep = fn.nextTemp("ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 %idx");
        cg.arcGen.emitStoreManagedSlot(ep, elemType, new LlvmValue(elemLlvm, "%val", elemType), false, false, true, fn);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return fnName;
    }

    private String emitBuiltInArraySliceThunk(
            SemanticType arrayType,
            SemanticType elemType,
            CompositeSemanticType retIface,
            boolean unchecked
    ) {
        String fnName = NameMangler.mangleBuiltInArrayProtocolThunk(arrayType, unchecked ? "slice_u" : "slice", retIface);
        if (!cg.emittedThunks.add(fnName)) {
            return fnName;
        }
        runtime.requireArcRuntime();
        SliceViewSemanticType viewType = new SliceViewSemanticType(elemType);
        String viewItable = ensureBuiltInArrayProtocolItable(viewType, retIface);
        String elemLlvm = LlvmTypeMapper.map(elemType);

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(LlvmTypeMapper.IFACE_LLVM_TYPE, fnName, "ptr %box, i64 %start, i64 %end", false, true, false)
        );
        String basePtr;
        String lenOp;
        String ownerPtr;
        if (arrayType instanceof FixedArraySemanticType fa) {
            basePtr = "%box";
            lenOp = Long.toString(fa.length());
            ownerPtr = "%box";
        } else if (arrayType instanceof SliceViewSemanticType) {
            String raw = fn.nextTemp("raw");
            basePtr = fn.nextTemp("buf");
            lenOp = fn.nextTemp("len");
            ownerPtr = fn.nextTemp("own");
            fn.emit(raw + " = load " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + ", ptr %box");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + raw + ", 0");
            fn.emit(lenOp + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + raw + ", 1");
            fn.emit(ownerPtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + raw + ", 2");
        } else {
            String raw = fn.nextTemp("raw");
            basePtr = fn.nextTemp("buf");
            lenOp = fn.nextTemp("len");
            fn.emit(raw + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr %box");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + raw + ", 0");
            fn.emit(lenOp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + raw + ", 1");
            ownerPtr = basePtr;
        }

        if (!unchecked) {
            String bs = fn.nextTemp("bs"), be = fn.nextTemp("be"), oob = fn.nextTemp("oob");
            String oobLbl = fn.nextLabel("asl.oob");
            String okLbl = fn.nextLabel("asl.ok");
            fn.emit(bs + " = icmp ugt i64 %start, %end");
            fn.emit(be + " = icmp ugt i64 %end, " + lenOp);
            fn.emit(oob + " = or i1 " + bs + ", " + be);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Slice bounds out of range", fn);

            fn.startBlock(okLbl);
        }
        String subPtr = fn.nextTemp("subp");
        String subLen = fn.nextTemp("subl");
        String viewBox = fn.nextTemp("vbox");
        fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 %start");
        fn.emit(subLen + " = sub i64 %end, %start");
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + ownerPtr + ")");
        fn.emit(viewBox + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                + "(i64 24, ptr @" + LlvmRuntimeEmitter.ARC_SLOT_RELEASE_SLICE_VIEW_FN + ")");
        String packedView = LlvmRuntimeEmitter.packSliceView(fn, subPtr, subLen, ownerPtr, "sv");
        fn.emit("store " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + packedView + ", ptr " + viewBox);
        String packedIface = LlvmRuntimeEmitter.packInterface(fn, viewBox, viewItable, "svif");
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packedIface);
        module.addFunction(fn);
        return fnName;
    }

    // ==================== SAM Interface Itables (Raw Function Pointers & Delegates -> SAM Interfaces) ====================

    String ensureSamItable(SemanticType callableType, CompositeSemanticType targetIface) {
        runtime.declareOoTypes();
        FunctionSymbol samMethod = BuiltinTypes.findSamMethod(targetIface).orElseThrow(
                () -> new IllegalStateException("Interface '" + targetIface.name() + "' is not a SAM interface.")
        );
        String tiRaw = NameMangler.mangleSamTypeInfo(callableType, targetIface);
        String tiName = "@" + tiRaw;

        Set<CompositeSemanticType> allIfaces = new LinkedHashSet<>();
        allIfaces.add(targetIface);
        allIfaces.addAll(targetIface.allSuperInterfaces());

        List<String> ifaceEntries = new ArrayList<>(allIfaces.size());
        for (CompositeSemanticType slotIface : allIfaces) {
            ensureIfaceIdDeclared(slotIface);
            String itRaw = emitSingleSamItable(callableType, targetIface, slotIface, samMethod, tiName);
            ifaceEntries.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE
                    + " { ptr @" + NameMangler.mangleIfaceId(slotIface) + ", ptr @" + itRaw + " }");
        }

        if (emittedSamTypeInfos.add(tiRaw)) {
            String entriesPtr = "null";
            if (!ifaceEntries.isEmpty()) {
                String entriesRaw = NameMangler.mangleSamIfaceEntries(callableType, targetIface);
                cg.addGlobalDef(entriesRaw, true, false,
                        "constant [" + ifaceEntries.size() + " x " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                                + String.join(", ", ifaceEntries) + " ]");
                entriesPtr = "@" + entriesRaw;
            }
            StringGlobal nameStr = module.internString(targetIface.name() + "$lambda");
            cg.addGlobalDef(
                    tiRaw, true, false,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null"
                            + ", i64 " + ifaceEntries.size()
                            + ", ptr " + entriesPtr
                            + ", i64 0, ptr null }"
            );
        }

        return "@" + NameMangler.mangleSamItable(callableType, targetIface, targetIface);
    }

    private String emitSingleSamItable(
            SemanticType callableType,
            CompositeSemanticType targetIface,
            CompositeSemanticType slotIface,
            FunctionSymbol samMethod,
            String tiName
    ) {
        String itRaw = NameMangler.mangleSamItable(callableType, targetIface, slotIface);
        if (!emittedSamItables.add(itRaw)) {
            return itRaw;
        }
        List<FunctionSymbol> slots = OoLayoutBuilder.computeInterfaceSlots(slotIface);
        StringBuilder elems = new StringBuilder();
        elems.append("ptr ").append(tiName);
        for (FunctionSymbol req : slots) {
            if (req.name().equals(samMethod.name()) && req.hasSameParameterSignature(samMethod)) {
                String thunk = emitSamInvokeThunk(callableType, targetIface, samMethod, req.signature().returnType());
                elems.append(", ptr @").append(thunk).append(", ptr @").append(thunk);
            } else {
                // Default interface method on targetIface or superinterface
                Optional<OoLayoutBuilder.ResolvedImpl> safeDef = resolveSamDefault(targetIface, req, false);
                Optional<OoLayoutBuilder.ResolvedImpl> unsafeDef = resolveSamDefault(targetIface, req, true);
                if (safeDef.isEmpty()) {
                    elems.append(", ptr null");
                } else {
                    String br = emitSamDefaultBridge(callableType, targetIface, safeDef.get().owner(), safeDef.get().method(), req.signature().returnType());
                    elems.append(", ptr @").append(br);
                }
                if (unsafeDef.isEmpty()) {
                    elems.append(", ptr null");
                } else {
                    String br = emitSamDefaultBridge(callableType, targetIface, unsafeDef.get().owner(), unsafeDef.get().method(), req.signature().returnType());
                    elems.append(", ptr @").append(br);
                }
            }
        }
        cg.addGlobalDef(itRaw, true, false, "constant [" + (1 + slots.size() * 2) + " x ptr] [ " + elems + " ]");
        return itRaw;
    }

    private Optional<OoLayoutBuilder.ResolvedImpl> resolveSamDefault(
            CompositeSemanticType targetIface,
            FunctionSymbol req,
            boolean unsafeCall
    ) {
        for (FunctionSymbol own : targetIface.resolveInstanceMethods(req.name())) {
            if (!own.modifiers().contains(TokenType.KW_PRIVATE)
                    && !own.modifiers().contains(TokenType.KW_ABSTRACT)
                    && own.hasSameParameterSignature(req)) {
                FunctionSymbol chosen = unsafeCall
                        ? targetIface.findOwnUnsafeVariant(own, false).filter(u -> !u.modifiers().contains(TokenType.KW_ABSTRACT)).orElse(own)
                        : own;
                return Optional.of(new OoLayoutBuilder.ResolvedImpl(chosen, targetIface, true));
            }
        }
        return targetIface.findMaximallySpecificInterfaceMethods(req).stream()
                .filter(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT))
                .findFirst()
                .map(c -> {
                    FunctionSymbol chosen = unsafeCall
                            ? c.declaringInterface().findOwnUnsafeVariant(c.method(), false).filter(u -> !u.modifiers().contains(TokenType.KW_ABSTRACT)).orElse(c.method())
                            : c.method();
                    return new OoLayoutBuilder.ResolvedImpl(chosen, c.declaringInterface(), true);
                });
    }

    private String emitSamDefaultBridge(
            SemanticType callableType,
            CompositeSemanticType targetIface,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol defaultMethod,
            SemanticType slotReturnType
    ) {
        String bridgeName = NameMangler.mangleSamDefaultBridge(callableType, targetIface, ifaceOwner, defaultMethod, slotReturnType);
        if (!cg.emittedThunks.add(bridgeName)) {
            return bridgeName;
        }
        cg.ensureMemberFunctionDeclared(ifaceOwner, defaultMethod, false, false);
        FunctionSemanticType sig = defaultMethod.signature();
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());

        StringBuilder headerParams = new StringBuilder("ptr %box");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            callArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(slotRetLlvm, bridgeName, headerParams.toString(), false, true, false)
        );
        String itableRef = "@" + NameMangler.mangleSamItable(callableType, targetIface, ifaceOwner);
        String ifacePacked = LlvmRuntimeEmitter.packInterface(fn, "%box", itableRef, "sam.iface");
        String implMangled = NameMangler.mangleMemberFunction(ifaceOwner, defaultMethod, false, false);

        if (sig.returnType().isVoid()) {
            fn.emit("call void @" + implMangled + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String raw = fn.nextTemp("raw");
            fn.emit(raw + " = call " + implRetLlvm + " @" + implMangled
                    + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            LlvmValue conv = cg.opGen.convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return bridgeName;
    }

    private String emitSamInvokeThunk(
            SemanticType callableType,
            CompositeSemanticType targetIface,
            FunctionSymbol samMethod,
            SemanticType slotReturnType
    ) {
        String thunkName = NameMangler.mangleSamThunk(callableType, targetIface)
                + "__R" + NameMangler.encodeType(slotReturnType);
        if (!cg.emittedThunks.add(thunkName)) {
            return thunkName;
        }
        boolean isDelegate = TypeCompatibility.isDelegateType(callableType);
        FunctionSemanticType sig = samMethod.signature();
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);

        StringBuilder headerParams = new StringBuilder("ptr %box");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            if (!callArgs.isEmpty()) callArgs.append(", ");
            callArgs.append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(slotRetLlvm, thunkName, headerParams.toString(), false, true, false)
        );
        String fnPtr;
        String finalArgs;
        if (isDelegate) {
            String del = fn.nextTemp("sdel");
            fnPtr = fn.nextTemp("sfn");
            String envPtr = fn.nextTemp("senv");
            fn.emit(del + " = load " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + ", ptr %box");
            fn.emit(fnPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + del + ", 0");
            fn.emit(envPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + del + ", 1");
            finalArgs = callArgs.isEmpty() ? ("ptr " + envPtr) : ("ptr " + envPtr + ", " + callArgs);
        } else {
            fnPtr = fn.nextTemp("sfn");
            fn.emit(fnPtr + " = load ptr, ptr %box");
            finalArgs = callArgs.toString();
        }

        if (sig.returnType().isVoid()) {
            fn.emit("call void " + fnPtr + "(" + finalArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String raw = fn.nextTemp("sret");
            fn.emit(raw + " = call " + implRetLlvm + " " + fnPtr + "(" + finalArgs + ")");
            LlvmValue conv = cg.opGen.convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return thunkName;
    }
}