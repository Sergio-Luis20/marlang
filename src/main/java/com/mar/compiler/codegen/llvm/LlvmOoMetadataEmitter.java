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

    LlvmOoMetadataEmitter(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    void emitOoMetadataIfNeeded(Statement typeDecl) {
        emitOoMetadataForType(cg.getCompositeOwner(typeDecl));
    }

    void emitOoMetadataForType(CompositeSemanticType owner) {
        if (owner.isAnnotation()) {
            return;
        }
        if (owner.isDummy()) {
            boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
            boolean isLinkonce = cg.isLinkonceType(owner);
            runtime.declareOoTypes();
            runtime.requireDummyTypeInfo();

            cg.dummyGen.emitStaticDummyCloneFunction(owner);
            cg.dummyGen.emitStaticDummyDescriptor(owner);

            AttrTableRef attrTable = cg.hasGen.emitAttrEntriesForType(owner);
            String typeInfoRaw = NameMangler.mangleTypeInfo(owner);
            StringGlobal nameStr = module.internString(owner.name());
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
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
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
            StringGlobal nameStr = module.internString(owner.name());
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
                Optional<OoLayoutBuilder.ResolvedImpl> implOpt =
                        OoLayoutBuilder.resolveConcreteImplementation(owner, req);
                if (implOpt.isEmpty()) {
                    elems.append("ptr null");
                } else {
                    OoLayoutBuilder.ResolvedImpl impl = implOpt.get();
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner, req, impl.method(), impl.owner(), impl.isInterfaceDefault()
                    ));
                }
            }
            int arrayLen = 1 + ifaceSlots.size();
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
        StringGlobal nameStr = module.internString(owner.name());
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
            }
            int vtLen = 1 + slots.size();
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

        if (!LlvmTypeMapper.map(implRet).equals(LlvmTypeMapper.map(slotRet))) {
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
        int len = cls.isDummy() ? 2 : (1 + OoLayoutBuilder.computeClassVtable(cls).size());
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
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
        int len = 1 + OoLayoutBuilder.computeInterfaceSlots(iface).size();
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
    }
}