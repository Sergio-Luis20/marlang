package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.PropertyReceiver;

/**
 * Emits LLVM IR for attribute reflection tables, getter/setter thunks, delegates, and static/dynamic {@code has} / {@code has set} checks.
 */
final class LlvmHasCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmHasCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    record AttrTableRef(int count, String ptrOperand) {
    }

    private record HasQuerySpec(
            String queryTagGlobal,
            int queryKind,
            String queryTargetOperand,
            String targetIfaceIdForConv
    ) {
    }

    private static final int ATTR_FLAG_READABLE = 1;

    private static final int ATTR_FLAG_WRITABLE = 2;

    private static final int ATTR_FLAG_EXPOSED = 4;

    private static final int ATTR_FLAG_IS_REF = 8;

    private static final int ATTR_FLAG_IS_RAW_FN = 16;

    private static int accessKindOf(Set<TokenType> mods) {
        if (mods.contains(TokenType.KW_PRIVATE)) return 1;
        if (mods.contains(TokenType.KW_INTERNAL)) return 2;
        if (mods.contains(TokenType.KW_PROTECTED)) return 3;
        if (mods.contains(TokenType.KW_FAMILY)) return 4;
        return 0; // public (explicit or default)
    }

    private static String directoryOf(ModuleId id) {
        if (id.isAnonymous()) {
            return "";
        }
        String q = id.qualifiedName();
        int dot = q.lastIndexOf('.');
        return dot < 0 ? "" : q.substring(0, dot);
    }

    private static boolean isAttrRefType(SemanticType type) {
        return type == ObjectSemanticType.INSTANCE
                || type instanceof DummySemanticType
                || (type instanceof CompositeSemanticType c && c.isReferenceType());
    }

    AttrTableRef emitAttrEntriesForType(CompositeSemanticType owner) {
        List<String> entryLiterals = new ArrayList<>();
        int nextIdx = 0;

        // 1. Instance fields (including inherited fields for classes, excluding '$field$...' property backing fields).
        for (FieldSymbol field : owner.allInstanceFields()) {
            if (field.name().startsWith("$field$")) {
                continue;
            }
            if (field.type().isError() || field.type().isVoid()) {
                continue;
            }
            if (owner.isRecord()) {
                Optional<FunctionSymbol> accOpt = owner.findExactInstanceMethod(field.name(), List.of());
                if (accOpt.isEmpty()) continue;
                FunctionSymbol accessor = accOpt.get();
                int idx = nextIdx++;
                String getterName = emitRecordAccessorAttrGetterThunk(owner, accessor, field.type(), idx);
                int accKind = accessKindOf(owner.recordComponentAccessorModifiers(field));
                boolean exposed = owner.isExposedField(field) || owner.isExposedMethod(accessor);
                int flags = ATTR_FLAG_READABLE
                        | (exposed ? ATTR_FLAG_EXPOSED : 0)
                        | (isAttrRefType(field.type()) ? ATTR_FLAG_IS_REF : 0)
                        | (field.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
                entryLiterals.add(buildAttrEntryLiteral(
                        field.type(), flags, accKind, owner, "@" + getterName, "null"
                ));
                continue;
            }

            int idx = nextIdx++;
            boolean writable = !field.isConst();
            String getterName = emitFieldAttrGetterThunk(owner, field, idx);
            String setterName = writable ? "@" + emitFieldAttrSetterThunk(owner, field, idx) : "null";
            int accKind = accessKindOf(field.modifiers());
            int packedAccess = (accKind << 16) | accKind;
            boolean exposed = field.owner().isExposedField(field);
            int flags = ATTR_FLAG_READABLE
                    | (writable ? ATTR_FLAG_WRITABLE : 0)
                    | (exposed ? ATTR_FLAG_EXPOSED : 0)
                    | (isAttrRefType(field.type()) ? ATTR_FLAG_IS_REF : 0)
                    | (field.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
            entryLiterals.add(buildAttrEntryLiteral(
                    field.type(), flags, packedAccess, field.owner(), "@" + getterName, setterName
            ));
        }

        // 2. Instance properties (deduplicated across owner, superclass chain, and superinterfaces).
        Set<String> propNames = new LinkedHashSet<>();
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (CompositeSemanticType.PropertyInfo p : cur.allDeclaredProperties()) {
                if (!p.isStatic()) propNames.add(p.name());
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (CompositeSemanticType.PropertyInfo p : iface.allDeclaredProperties()) {
                if (!p.isStatic() && !p.modifiers().contains(TokenType.KW_PRIVATE)) propNames.add(p.name());
            }
        }

        for (String propName : propNames) {
            Optional<CompositeSemanticType.PropertyInfo> propOpt = owner.resolvePropertyInHierarchy(propName);
            if (propOpt.isEmpty()) continue;
            CompositeSemanticType.PropertyInfo prop = propOpt.get();
            if (prop.isStatic() || prop.type().isError() || prop.type().isVoid()) continue;

            FunctionSymbol getterSym = prop.getter().orElse(null);
            if (getterSym != null && isCrossModulePrivateMethod(getterSym)) {
                getterSym = null;
            }
            FunctionSymbol setterSym = prop.setter().orElse(null);
            if (setterSym != null && isCrossModulePrivateMethod(setterSym)) {
                setterSym = null;
            }
            if (getterSym == null && setterSym == null) continue;

            int idx = nextIdx++;
            String getterPtr = getterSym != null
                    ? "@" + emitPropertyAttrGetterThunk(owner, prop, getterSym, idx)
                    : "null";
            String setterPtr = setterSym != null
                    ? "@" + emitPropertyAttrSetterThunk(owner, prop, setterSym, idx)
                    : "null";

            int getAcc = getterSym != null ? accessKindOf(getterSym.modifiers()) : 1;
            int setAcc = setterSym != null ? accessKindOf(setterSym.modifiers()) : 1;
            int packedAccess = (setAcc << 16) | getAcc;
            boolean exposed = isPropertyExposedInHierarchy(owner, propName);
            int flags = (getterSym != null ? ATTR_FLAG_READABLE : 0)
                    | (setterSym != null ? ATTR_FLAG_WRITABLE : 0)
                    | (exposed ? ATTR_FLAG_EXPOSED : 0)
                    | (isAttrRefType(prop.type()) ? ATTR_FLAG_IS_REF : 0)
                    | (prop.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
            CompositeSemanticType propDeclOwner = getterSym != null
                    ? model.getMemberOwner(getterSym).orElse(prop.owner())
                    : model.getMemberOwner(setterSym).orElse(prop.owner());
            entryLiterals.add(buildAttrEntryLiteral(
                    prop.type(), flags, packedAccess, propDeclOwner, getterPtr, setterPtr
            ));
        }

        // 3. Concrete instance methods (exposed as read-only managed delegates Ret(P...)^).
        Set<String> methodNames = new LinkedHashSet<>();
        cur = owner;
        visited.clear();
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.allDeclaredInstanceMethods()) methodNames.add(m.name());
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) methodNames.add(m.name());
            }
        }
        for (String mName : methodNames) {
            if (mName.startsWith("$get$") || mName.startsWith("$set$")) continue;
            if ("toString".equals(mName) || "hashCode".equals(mName) || "equals".equals(mName)) continue;
            for (FunctionSymbol m : owner.resolveInstanceMethodsInHierarchy(mName)) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT) || m.isVariadic()) continue;
                if (isCrossModulePrivateMethod(m)) continue;
                if (hasErrorInSignature(m.signature())) continue;

                CompositeSemanticType declOwner = model.getMemberOwner(m).orElse(owner);
                SemanticType delType = new ManagedRefSemanticType(m.signature());
                int idx = nextIdx++;
                String getterName = emitMethodAttrGetterThunk(owner, m, idx);
                int accKind = accessKindOf(m.modifiers());
                boolean exposed = isMethodExposedInHierarchy(owner, m);
                int flags = ATTR_FLAG_READABLE | (exposed ? ATTR_FLAG_EXPOSED : 0);
                entryLiterals.add(buildAttrEntryLiteral(
                        delType, flags, accKind, declOwner, "@" + getterName, "null"
                ));
            }
        }

        if (entryLiterals.isEmpty()) {
            return new AttrTableRef(0, "null");
        }
        String tableName = "@" + NameMangler.mangleAttrEntries(owner);
        module.addGlobalDefinition(
                tableName + " = internal constant [" + entryLiterals.size() + " x "
                        + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + "] [ "
                        + String.join(", ", entryLiterals) + " ]"
        );
        return new AttrTableRef(entryLiterals.size(), tableName);
    }

    private boolean isCrossModulePrivateMethod(FunctionSymbol sym) {
        if (!sym.modifiers().contains(TokenType.KW_PRIVATE)) {
            return false;
        }
        CompositeSemanticType declOwner = model.getMemberOwner(sym).orElse(null);
        return declOwner != null && !cg.isDefinedInThisModule(declOwner);
    }

    private boolean hasErrorInSignature(FunctionSemanticType sig) {
        if (sig.returnType().isError()) return true;
        for (SemanticType p : sig.parameterTypes()) {
            if (p.isError()) return true;
        }
        return false;
    }

    private boolean isPropertyExposedInHierarchy(CompositeSemanticType owner, String propName) {
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            Optional<CompositeSemanticType.PropertyInfo> p = cur.resolveProperty(propName);
            if (p.isPresent() && cur.isExposedProperty(p.get())) {
                return true;
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            Optional<CompositeSemanticType.PropertyInfo> p = iface.resolveProperty(propName);
            if (p.isPresent() && iface.isExposedProperty(p.get())) {
                return true;
            }
        }
        return false;
    }

    private boolean isMethodExposedInHierarchy(CompositeSemanticType owner, FunctionSymbol sigMethod) {
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.resolveInstanceMethods(sigMethod.name())) {
                if (m.hasSameParameterSignature(sigMethod) && cur.isExposedMethod(m)) {
                    return true;
                }
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(sigMethod.name())) {
                if (m.hasSameParameterSignature(sigMethod) && iface.isExposedMethod(m)) {
                    return true;
                }
            }
        }
        return false;
    }

    private String buildAttrEntryLiteral(
            SemanticType attrType,
            int flags,
            int packedAccess,
            CompositeSemanticType declOwner,
            String getterPtr,
            String setterPtr
    ) {
        StringGlobal tagStr = module.internString(NameMangler.encodeType(attrType));

        String attrTiPtr = "null";
        String attrIfaceIdPtr = "null";
        if (attrType instanceof CompositeSemanticType comp && !comp.isAnnotation()) {
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            attrTiPtr = "@" + NameMangler.mangleTypeInfo(comp);
            if (comp.isInterface()) {
                cg.ooMeta.ensureIfaceIdDeclared(comp);
                attrIfaceIdPtr = "@" + NameMangler.mangleIfaceId(comp);
            }
        } else if (attrType instanceof DummySemanticType) {
            runtime.requireDummyTypeInfo();
            attrTiPtr = "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
        } else if (attrType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType()) {
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            attrTiPtr = "@" + NameMangler.mangleTypeInfo(comp);
        }

        cg.ooMeta.ensureTypeInfoDeclared(declOwner);
        String ownerTiPtr = "@" + NameMangler.mangleTypeInfo(declOwner);
        StringGlobal ownerDirStr = module.internString(directoryOf(declOwner.ownerModule()));

        return LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + " { "
                + "ptr " + tagStr.globalName()
                + ", ptr " + attrTiPtr
                + ", ptr " + attrIfaceIdPtr
                + ", i32 " + flags
                + ", i32 " + packedAccess
                + ", ptr " + ownerTiPtr
                + ", ptr " + ownerDirStr.globalName()
                + ", ptr " + getterPtr
                + ", ptr " + setterPtr + " }";
    }

    private String emitFieldAttrGetterThunk(CompositeSemanticType owner, FieldSymbol field, int idx) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        String fieldPtr = cg.emitFieldPtr("%obj", owner, field, fn);
        LlvmValue val;
        if (field.modifiers().contains(TokenType.KW_WEAK)) {
            val = cg.arcGen.emitLoadSlot(fieldPtr, field.type(), field.name(), owner.isPacked(), true, false, fn);
        } else {
            val = cg.loadSlot(fieldPtr, field.type(), field.name(), owner.isPacked(), fn);
            cg.arcGen.emitRetainValue(val, fn);
        }
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitRecordAccessorAttrGetterThunk(
            CompositeSemanticType owner,
            FunctionSymbol accessor,
            SemanticType fieldType,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        LlvmValue val = owner.isClass()
                ? cg.emitClassMethodCall(owner, accessor, "%obj", List.of(), null, fn)
                : cg.emitValueMethodCall(owner, accessor, "%obj", List.of(), null, fn);
        val = cg.opGen.convertValue(val, fieldType, fn);
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitPropertyAttrGetterThunk(
            CompositeSemanticType owner,
            CompositeSemanticType.PropertyInfo prop,
            FunctionSymbol getterSym,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        LlvmValue val = owner.isClass()
                ? cg.emitClassMethodCall(owner, getterSym, "%obj", List.of(), null, fn)
                : cg.emitValueMethodCall(owner, getterSym, "%obj", List.of(), null, fn);
        val = cg.opGen.convertValue(val, prop.type(), fn);
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitMethodAttrGetterThunk(CompositeSemanticType owner, FunctionSymbol method, int idx) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        String tramp = emitMethodDelegateTrampoline(owner, method);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        runtime.requireArcRuntime();
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr %obj)");
        String packed = LlvmRuntimeEmitter.packDelegate(fn, "@" + tramp, "%obj", "del");
        fn.emit("store " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + packed + ", ptr %outBuf");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    /**
     * Stores an attribute value into %outBuf applying dynamic conversion mode:
     * 0 = exact (bit-identical or class upcast ptr), 1 = to object (ptr), 2 = to interface ({ ptr, ptr }), 3 = raw fn -> delegate ({ ptr, ptr }).
     */
    private void emitAttrGetterStoreConverted(
            LlvmValue val,
            String outBuf,
            String convMode,
            String targetIfaceId,
            FunctionBuilder fn
    ) {
        SemanticType mType = val.semanticType();

        // Class -> 0/1: store ptr; 2: dyn_to_iface
        if (mType instanceof CompositeSemanticType comp && comp.isClass()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoDynToIface();
            String ifVal = fn.nextTemp("hg.ifv");
            fn.emit(ifVal + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + val.operand() + ", ptr " + targetIfaceId + ")");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifVal + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Interface -> 0: store { ptr, ptr }; 1: extract obj ptr; 2: iface_cast
        if (mType instanceof CompositeSemanticType comp && comp.isInterface()) {
            String directLbl = fn.nextLabel("hg.direct");
            String objLbl = fn.nextLabel("hg.obj");
            String ifaceLbl = fn.nextLabel("hg.iface");
            fn.emitTerminator("switch i32 " + convMode + ", label %" + directLbl
                    + " [ i32 1, label %" + objLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(directLbl);
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(objLbl);
            String objPtr = fn.nextTemp("hg.objp");
            fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit("store ptr " + objPtr + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(ifaceLbl);
            runtime.requireOoIfaceCast();
            String castVal = fn.nextTemp("hg.castv");
            fn.emit(castVal + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                    + "(" + val.typed() + ", ptr " + targetIfaceId + ")");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + castVal + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Value type implementing interfaces -> 0: store value; 2: box/enumData + lookup_itable
        if (mType instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoLookupItable();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String dataPtr;
            if (comp.isEnum()) {
                dataPtr = cg.enumGen.emitEnumDataEntryPtr(comp, val.operand(), fn);
            } else {
                runtime.requireArcRuntime();
                String dropOp = cg.arcGen.getDropFnOperand(comp);
                dataPtr = fn.nextTemp("hg.box");
                fn.emit(dataPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                        + "(i64 " + comp.sizeBytes() + ", ptr " + dropOp + ")");
                fn.emit("store " + val.typed() + ", ptr " + dataPtr);
            }
            String itable = fn.nextTemp("hg.it");
            fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_LOOKUP_ITABLE_FN
                    + "(ptr @" + NameMangler.mangleTypeInfo(comp) + ", ptr " + targetIfaceId + ")");
            String packed = LlvmRuntimeEmitter.packInterface(fn, dataPtr, itable, "hg.if");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store " + val.typed() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // ManagedRef(ValueType implementing interfaces) -> 0: store ptr; 2: pack { ptr, lookup_itable }
        if (mType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            String isNull = fn.nextTemp("hg.isnull");
            String nullLbl = fn.nextLabel("hg.null");
            String nnLbl = fn.nextLabel("hg.nn");
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nnLbl);

            fn.startBlock(nullLbl);
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer, ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(nnLbl);
            runtime.requireOoLookupItable();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String objPtr = val.operand();
            if (comp.isEnum()) {
                LlvmValue enumVal = cg.loadSlot(val.operand(), comp, "hg.enum", fn);
                objPtr = cg.enumGen.emitEnumDataEntryPtr(comp, enumVal.operand(), fn);
            }
            String itable = fn.nextTemp("hg.it");
            fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_LOOKUP_ITABLE_FN
                    + "(ptr @" + NameMangler.mangleTypeInfo(comp) + ", ptr " + targetIfaceId + ")");
            String packed = LlvmRuntimeEmitter.packInterface(fn, objPtr, itable, "hg.if");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Raw function pointer -> 0: store ptr; 3: promote to delegate { ptr @rawTramp, ptr val }
        if (mType instanceof FunctionSemanticType fnSig) {
            String isDel = fn.nextTemp("cm.del");
            String delLbl = fn.nextLabel("hg.del");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isDel + " = icmp eq i32 " + convMode + ", 3");
            fn.emitTerminator("br i1 " + isDel + ", label %" + delLbl + ", label %" + directLbl);

            fn.startBlock(delLbl);
            LlvmValue delVal = cg.opGen.convertValue(val, new ManagedRefSemanticType(fnSig), fn);
            fn.emit("store " + delVal.typed() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Exact-only types
        fn.emit("store " + val.typed() + ", ptr " + outBuf);
        fn.emitTerminator("ret void");
    }

    private String emitFieldAttrSetterThunk(CompositeSemanticType owner, FieldSymbol field, int idx) {
        String thunkName = NameMangler.mangleAttrSetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %inBuf, i32 %srcKind)"
        );
        LlvmValue val = emitAttrSetterLoadChecked(field.type(), "%inBuf", "%srcKind", fn);
        String fieldPtr = cg.emitFieldPtr("%obj", owner, field, fn);
        cg.arcGen.emitStoreManagedSlot(
                fieldPtr, field.type(), val,
                field.modifiers().contains(TokenType.KW_WEAK), owner.isPacked(), true, fn
        );
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    private String emitPropertyAttrSetterThunk(
            CompositeSemanticType owner,
            CompositeSemanticType.PropertyInfo prop,
            FunctionSymbol setterSym,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrSetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %inBuf, i32 %srcKind)"
        );
        LlvmValue val = emitAttrSetterLoadChecked(prop.type(), "%inBuf", "%srcKind", fn);
        if (owner.isClass()) {
            cg.emitClassMethodCall(owner, setterSym, "%obj", List.of(val), null, fn);
        } else {
            cg.emitValueMethodCall(owner, setterSym, "%obj", List.of(val), null, fn);
        }
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    /**
     * Loads and runtime-checks a value from %inBuf before writing to a member of type mType:
     * srcKind: 0 = exact, 1 = ptr (SuperClass or object), 2 = interface ({ ptr, ptr }).
     */
    private LlvmValue emitAttrSetterLoadChecked(
            SemanticType mType,
            String inBuf,
            String srcKind,
            FunctionBuilder fn
    ) {
        String mLlvm = LlvmTypeMapper.map(mType);

        if (mType instanceof DummySemanticType) {
            String exactLbl = fn.nextLabel("hs.dexact");
            String ptrLbl = fn.nextLabel("hs.dptr");
            String doneLbl = fn.nextLabel("hs.ddone");
            String isPtr = fn.nextTemp("dsk");
            fn.emit(isPtr + " = icmp eq i32 " + srcKind + ", 1");
            fn.emitTerminator("br i1 " + isPtr + ", label %" + ptrLbl + ", label %" + exactLbl);

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("dv0");
            fn.emit(v0 + " = load ptr, ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ptrLbl);
            runtime.requireOoCheckClassCast();
            runtime.requireDummyTypeInfo();
            String rawPtr = fn.nextTemp("drptr");
            String v1 = fn.nextTemp("dv1");
            fn.emit(rawPtr + " = load ptr, ptr " + inBuf);
            fn.emit(v1 + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + rawPtr + ", ptr @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("dval");
            fn.emit(phi + " = phi ptr [ " + v0 + ", %" + exactLbl + " ], [ " + v1 + ", %" + ptrLbl + " ]");
            return new LlvmValue("ptr", phi, DummySemanticType.INSTANCE);
        }

        if (mType instanceof CompositeSemanticType comp && (comp.isClass() || comp.isDummy())) {
            String exactLbl = fn.nextLabel("hs.exact");
            String ptrLbl = fn.nextLabel("hs.ptr");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emitTerminator("switch i32 " + srcKind + ", label %" + exactLbl
                    + " [ i32 1, label %" + ptrLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load ptr, ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ptrLbl);
            runtime.requireOoCheckClassCast();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String rawPtr = fn.nextTemp("rptr");
            String v1 = fn.nextTemp("v1");
            fn.emit(rawPtr + " = load ptr, ptr " + inBuf);
            fn.emit(v1 + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + rawPtr + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String iObj = fn.nextTemp("ic.obj");
            String iIt = fn.nextTemp("ic.it");
            String iNull = fn.nextTemp("ic.isnull");
            String iChkLbl = fn.nextLabel("ic.chk");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(iObj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(iIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(iNull + " = icmp eq ptr " + iObj + ", null");
            fn.emitTerminator("br i1 " + iNull + ", label %" + doneLbl + ", label %" + iChkLbl);

            fn.startBlock(iChkLbl);
            String actualTi = fn.nextTemp("ic.ti");
            fn.emit(actualTi + " = load ptr, ptr " + iIt);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi ptr [ " + v0 + ", %" + exactLbl + " ], [ " + v1 + ", %" + ptrLbl
                    + " ], [ null, %" + ifaceLbl + " ], [ " + iObj + ", %" + iChkLbl + " ]");
            return new LlvmValue("ptr", phi, comp);
        }

        if (mType instanceof CompositeSemanticType comp && comp.isInterface()) {
            String exactLbl = fn.nextLabel("hs.exact");
            String ptrLbl = fn.nextLabel("hs.ptr");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emitTerminator("switch i32 " + srcKind + ", label %" + exactLbl
                    + " [ i32 1, label %" + ptrLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ptrLbl);
            runtime.requireOoDynToIface();
            cg.ooMeta.ensureIfaceIdDeclared(comp);
            String rawPtr = fn.nextTemp("rptr");
            String v1 = fn.nextTemp("v1");
            fn.emit(rawPtr + " = load ptr, ptr " + inBuf);
            fn.emit(v1 + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + rawPtr + ", ptr @" + NameMangler.mangleIfaceId(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoIfaceCast();
            cg.ooMeta.ensureIfaceIdDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String v2 = fn.nextTemp("v2");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(v2 + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                    + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", ptr @" + NameMangler.mangleIfaceId(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi " + LlvmTypeMapper.IFACE_LLVM_TYPE + " [ " + v0 + ", %" + exactLbl
                    + " ], [ " + v1 + ", %" + ptrLbl + " ], [ " + v2 + ", %" + ifaceLbl + " ]");
            return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, phi, comp);
        }

        if (mType instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("sk.if");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String exactLbl = fn.nextLabel("hs.exact");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emit(isIface + " = icmp eq i32 " + srcKind + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + exactLbl);

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load " + mLlvm + ", ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String trapLbl = fn.nextLabel("ub.trap");
            String okLbl = fn.nextLabel("ub.ok");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

            fn.startBlock(trapLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot unbox null interface to value type", fn);

            fn.startBlock(okLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            LlvmValue unboxed = cg.loadSlot(obj, comp, "ub.val", fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi " + mLlvm + " [ " + v0 + ", %" + exactLbl + " ], [ " + unboxed.operand() + ", %" + okLbl + " ]");
            return new LlvmValue(mLlvm, phi, comp);
        }

        if (mType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("sk.if");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String exactLbl = fn.nextLabel("hs.exact");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emit(isIface + " = icmp eq i32 " + srcKind + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + exactLbl);

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load ptr, ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            cg.ooMeta.ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String chkLbl = fn.nextLabel("ub.chk");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + chkLbl);

            fn.startBlock(chkLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi ptr [ " + v0 + ", %" + exactLbl + " ], [ null, %" + ifaceLbl + " ], [ " + obj + ", %" + chkLbl + " ]");
            return new LlvmValue("ptr", phi, mType);
        }

        return cg.loadSlot(inBuf, mType, "sval", fn);
    }

    String emitRawFnDelegateTrampoline(FunctionSemanticType sig) {
        String trampName = NameMangler.mangleRawFnDelegateTrampoline(sig);
        if (!cg.emittedThunks.add(trampName)) {
            return trampName;
        }
        String retLlvm = LlvmTypeMapper.map(sig.returnType());
        StringBuilder headerParams = new StringBuilder("ptr %rawFn");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = cg.ooMeta.llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            if (i > 0) callArgs.append(", ");
            callArgs.append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + retLlvm + " @" + trampName + "(" + headerParams + ")"
        );
        if (sig.returnType().isVoid()) {
            fn.emit("call void %rawFn(" + callArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String res = fn.nextTemp("r");
            fn.emit(res + " = call " + retLlvm + " %rawFn(" + callArgs + ")");
            fn.emitTerminator("ret " + retLlvm + " " + res);
        }
        module.addFunction(fn);
        return trampName;
    }

    private String emitMethodDelegateTrampoline(CompositeSemanticType owner, FunctionSymbol method) {
        String trampName = NameMangler.mangleMethodDelegateTrampoline(owner, method);
        if (!cg.emittedThunks.add(trampName)) {
            return trampName;
        }
        FunctionSemanticType sig = method.signature();
        String retLlvm = LlvmTypeMapper.map(sig.returnType());
        StringBuilder headerParams = new StringBuilder("ptr %this");
        List<String> paramLlvmTypes = cg.ooMeta.llvmParamTypes(sig);
        List<LlvmValue> paramVals = new ArrayList<>(paramLlvmTypes.size());
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            paramVals.add(new LlvmValue(pType, "%p" + i, sig.parameterTypes().get(i)));
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + retLlvm + " @" + trampName + "(" + headerParams + ")"
        );
        LlvmValue res = owner.isClass()
                ? cg.emitClassMethodCall(owner, method, "%this", paramVals, null, fn)
                : cg.emitValueMethodCall(owner, method, "%this", paramVals, null, fn);
        if (sig.returnType().isVoid()) {
            fn.emitTerminator("ret void");
        } else {
            LlvmValue conv = cg.opGen.convertValue(res, sig.returnType(), fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return trampName;
    }

    private HasQuerySpec buildHasQuerySpec(SemanticType attrType) {
        StringGlobal tagStr = module.internString(NameMangler.encodeType(attrType));
        if (attrType == ObjectSemanticType.INSTANCE) {
            return new HasQuerySpec(tagStr.globalName(), 1, "null", "null");
        }
        if (attrType instanceof DummySemanticType) {
            runtime.requireDummyTypeInfo();
            return new HasQuerySpec(tagStr.globalName(), 2, "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL, "null");
        }
        if (attrType instanceof CompositeSemanticType comp) {
            if (comp.isClass() || comp.isDummy()) {
                cg.ooMeta.ensureTypeInfoDeclared(comp);
                return new HasQuerySpec(tagStr.globalName(), 2, "@" + NameMangler.mangleTypeInfo(comp), "null");
            }
            if (comp.isInterface()) {
                cg.ooMeta.ensureIfaceIdDeclared(comp);
                String ifId = "@" + NameMangler.mangleIfaceId(comp);
                return new HasQuerySpec(tagStr.globalName(), 3, ifId, ifId);
            }
        }
        if (attrType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType fnSig) {
            StringGlobal rawFnTag = module.internString(NameMangler.encodeType(fnSig));
            return new HasQuerySpec(tagStr.globalName(), 4, rawFnTag.globalName(), "null");
        }
        return new HasQuerySpec(tagStr.globalName(), 0, "null", "null");
    }

    LlvmValue emitStaticHasCheck(
            HasCheckExpression expr,
            HasResolution res,
            SemanticType attrType,
            String bindingSlot,
            HasSetBinding hsBinding,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        CompositeSemanticType owner = res.resolvedOwner();
        SemanticType rawRecvType = cg.exprType(expr.expression());
        boolean isPtrOrRef = rawRecvType instanceof PointerSemanticType
                || rawRecvType instanceof ManagedRefSemanticType
                || (rawRecvType instanceof CompositeSemanticType c && (c.isClass() || c.isDummy()));

        String recvPtr;
        if (isPtrOrRef) {
            recvPtr = cg.eval(expr.expression(), ctx).operand();
        } else if (owner.isEnum()) {
            LlvmValue enumVal = cg.eval(expr.expression(), ctx);
            recvPtr = cg.enumGen.emitEnumDataEntryPtr(owner, enumVal.operand(), fn);
        } else if (expr.expression() instanceof AsBindingExpression asExpr) {
            cg.eval(asExpr, ctx);
            VariableSymbol sym = model.getPatternBinding(asExpr).orElseThrow();
            recvPtr = ctx.localAddresses.get(sym);
        } else if (cg.isAddressableForCodegen(expr.expression())) {
            recvPtr = cg.emitLValueAddress(expr.expression(), ctx);
        } else {
            recvPtr = cg.spillToTempSlot(cg.eval(expr.expression(), ctx), fn);
        }

        String matchedOperand = "true";
        String doneLbl = null;
        if (res.needsNullCheck()) {
            String isNull = fn.nextTemp("sh.isnull");
            matchedOperand = fn.nextTemp("sh.ok");
            fn.emit(isNull + " = icmp eq ptr " + recvPtr + ", null");
            fn.emit(matchedOperand + " = xor i1 " + isNull + ", true");
            if (bindingSlot != null || hsBinding != null) {
                String bindLbl = fn.nextLabel("sh.bind");
                doneLbl = fn.nextLabel("sh.done");
                fn.emitTerminator("br i1 " + matchedOperand + ", label %" + bindLbl + ", label %" + doneLbl);
                fn.startBlock(bindLbl);
            }
        }

        // For Enum* / Enum^, recvPtr points to the scalar backing integer, not %enum_data.<E>.
        // After the null guard above, load the scalar and map it to the static per-variant table entry.
        String effectiveRecvPtr = recvPtr;
        if (owner.isEnum() && isPtrOrRef && (bindingSlot != null || hsBinding != null)) {
            LlvmValue enumVal = cg.loadSlot(recvPtr, owner, "sh.enum", fn);
            effectiveRecvPtr = cg.enumGen.emitEnumDataEntryPtr(owner, enumVal.operand(), fn);
        }

        if (hsBinding != null) {
            String recvSlot = ctx.localAddresses.computeIfAbsent(
                    hsBinding.handleReceiverSlot(),
                    s -> fn.emitEntryAlloca("ptr", cg.sanitizeHint(s.name()))
            );
            fn.emit("store ptr " + effectiveRecvPtr + ", ptr " + recvSlot);
        }

        if (bindingSlot != null) {
            LlvmValue rawVal = switch (res.kind()) {
                case STATIC_FIELD -> {
                    String fPtr = cg.emitFieldPtr(effectiveRecvPtr, owner, res.field(), fn);
                    yield cg.arcGen.emitLoadSlot(
                            fPtr, res.field().type(), res.field().name(),
                            owner.isPacked(), res.field().modifiers().contains(TokenType.KW_WEAK), true, fn
                    );
                }
                case STATIC_PROPERTY -> {
                    PropertyReceiver propRecv = new PropertyReceiver(owner, false, false, null, effectiveRecvPtr);
                    yield cg.emitPropertyGetWithReceiver(res.property(), propRecv, fn);
                }
                case STATIC_RECORD_ACCESSOR -> owner.isClass()
                        ? cg.emitClassMethodCall(owner, res.method(), effectiveRecvPtr, List.of(), null, fn)
                        : cg.emitValueMethodCall(owner, res.method(), effectiveRecvPtr, List.of(), null, fn);
                case STATIC_METHOD -> {
                    String tramp = emitMethodDelegateTrampoline(owner, res.method());
                    String boundPtr = effectiveRecvPtr;
                    if (owner.isValueType() && !owner.isEnum() && !(rawRecvType instanceof ManagedRefSemanticType)) {
                        runtime.requireArcRuntime();
                        String dropOp = cg.arcGen.getDropFnOperand(owner);
                        LlvmValue copy = cg.loadSlot(effectiveRecvPtr, owner, "del.copy", fn);
                        boundPtr = fn.nextTemp("del.box");
                        fn.emit(boundPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                                + "(i64 " + owner.sizeBytes() + ", ptr " + dropOp + ")");
                        cg.arcGen.emitRetainValue(copy, fn);
                        fn.emit("store " + copy.typed() + ", ptr " + boundPtr);
                        cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", boundPtr, ObjectSemanticType.INSTANCE), fn);
                    }
                    yield new LlvmValue(
                            LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                            LlvmRuntimeEmitter.packDelegate(fn, "@" + tramp, boundPtr, "del"),
                            attrType
                    );
                }
                default -> throw new IllegalStateException("Unexpected static HasResolution kind: " + res.kind());
            };
            LlvmValue conv = cg.opGen.convertValue(rawVal, attrType, fn);
            cg.arcGen.emitStoreManagedSlot(bindingSlot, attrType, conv, false, false, true, fn);
        }

        if (doneLbl != null) {
            fn.emitTerminator("br label %" + doneLbl);
            fn.startBlock(doneLbl);
        }

        return new LlvmValue("i1", matchedOperand, PrimitiveType.BOOLEAN);
    }

    LlvmValue emitDynamicHasCheck(
            HasCheckExpression expr,
            SemanticType attrType,
            String bindingSlot,
            HasSetBinding hsBinding,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireHasLookup();

        LlvmValue rawVal = cg.eval(expr.expression(), ctx);
        SemanticType rawType = rawVal.semanticType();

        // Unwrap pointer or managed ref to class/interface/object if needed, checking null at each step
        String objPtrSlot = fn.emitEntryAlloca("ptr", "dh.obj");
        String tiPtrSlot = fn.emitEntryAlloca("ptr", "dh.ti");
        fn.emit("store ptr null, ptr " + objPtrSlot);
        fn.emit("store ptr null, ptr " + tiPtrSlot);

        String doLookupLbl = fn.nextLabel("dh.lookup");
        String afterExtractLbl = fn.nextLabel("dh.after");

        SemanticType innerType = rawType;
        LlvmValue innerVal = rawVal;
        if (rawType instanceof PointerSemanticType(SemanticType pointee)) {
            String outerNull = fn.nextTemp("dh.onull");
            String derefLbl = fn.nextLabel("dh.deref");
            fn.emit(outerNull + " = icmp eq ptr " + rawVal.operand() + ", null");
            fn.emitTerminator("br i1 " + outerNull + ", label %" + afterExtractLbl + ", label %" + derefLbl);
            fn.startBlock(derefLbl);
            innerVal = cg.loadSlot(rawVal.operand(), pointee, "dh.val", fn);
            innerType = pointee;
        } else if (rawType instanceof ManagedRefSemanticType(SemanticType target) && !TypeCompatibility.isDelegateType(rawType)) {
            String outerNull = fn.nextTemp("dh.onull");
            String derefLbl = fn.nextLabel("dh.deref");
            fn.emit(outerNull + " = icmp eq ptr " + rawVal.operand() + ", null");
            fn.emitTerminator("br i1 " + outerNull + ", label %" + afterExtractLbl + ", label %" + derefLbl);
            fn.startBlock(derefLbl);
            innerVal = cg.loadSlot(rawVal.operand(), target, "dh.val", fn);
            innerType = target;
        }

        if (innerType instanceof CompositeSemanticType ic && ic.isInterface()) {
            String obj = fn.nextTemp("dh.iobj");
            String it = fn.nextTemp("dh.iit");
            String isNull = fn.nextTemp("dh.inull");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + innerVal.operand() + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + innerVal.operand() + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + afterExtractLbl + ", label %" + doLookupLbl);

            fn.startBlock(doLookupLbl);
            String ti = fn.nextTemp("dh.iti");
            fn.emit(ti + " = load ptr, ptr " + it);
            fn.emit("store ptr " + obj + ", ptr " + objPtrSlot);
            fn.emit("store ptr " + ti + ", ptr " + tiPtrSlot);
            fn.emitTerminator("br label %" + afterExtractLbl);
        } else {
            String isNull = fn.nextTemp("dh.cnull");
            fn.emit(isNull + " = icmp eq ptr " + innerVal.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + afterExtractLbl + ", label %" + doLookupLbl);

            fn.startBlock(doLookupLbl);
            String vt = fn.nextTemp("dh.vt");
            String ti = fn.nextTemp("dh.cti");
            fn.emit(vt + " = load ptr, ptr " + innerVal.operand());
            fn.emit(ti + " = load ptr, ptr " + vt);
            fn.emit("store ptr " + innerVal.operand() + ", ptr " + objPtrSlot);
            fn.emit("store ptr " + ti + ", ptr " + tiPtrSlot);
            fn.emitTerminator("br label %" + afterExtractLbl);
        }

        fn.startBlock(afterExtractLbl);
        String actualObj = fn.nextTemp("dh.aobj");
        String actualTi = fn.nextTemp("dh.ati");
        fn.emit(actualObj + " = load ptr, ptr " + objPtrSlot);
        fn.emit(actualTi + " = load ptr, ptr " + tiPtrSlot);

        HasQuerySpec q = buildHasQuerySpec(attrType);
        boolean needRead = !expr.writable() || expr.hasBinding();
        int needFlags = (needRead ? 1 : 0) | (expr.writable() ? 2 : 0);

        String callerTi = "null";
        if (ctx.currentType != null && !ctx.currentType.isAnnotation()) {
            cg.ooMeta.ensureTypeInfoDeclared(ctx.currentType);
            callerTi = "@" + NameMangler.mangleTypeInfo(ctx.currentType);
        }
        StringGlobal callerDir = module.internString(directoryOf(model.moduleId()));

        runtime.requireDummyHasLookup();
        String isDynDummy = fn.nextTemp("dh.isdyn");
        String dynBranchLbl = fn.nextLabel("dh.dyn");
        String stdBranchLbl = fn.nextLabel("dh.std");
        String mergeAllLbl = fn.nextLabel("dh.merge");

        fn.emit(isDynDummy + " = icmp eq ptr " + actualTi + ", @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL);
        fn.emitTerminator("br i1 " + isDynDummy + ", label %" + dynBranchLbl + ", label %" + stdBranchLbl);

        // Path A: Dynamic dummy field lookup
        fn.startBlock(dynBranchLbl);
        StringGlobal qDispName = module.internString(attrType.displayName());
        String dynQueryTarget = q.queryTargetOperand();
        if (q.queryKind() == 4 && attrType instanceof ManagedRefSemanticType(SemanticType refTgt)
                && refTgt instanceof FunctionSemanticType rawFnSig) {
            dynQueryTarget = module.internString(rawFnSig.displayName()).globalName();
        }
        String dIdx = fn.nextTemp("dh.didx");
        String dMatched = fn.nextTemp("dh.dok");
        fn.emit(dIdx + " = call i64 @" + LlvmRuntimeEmitter.DUMMY_HAS_LOOKUP_FN
                + "(ptr " + actualObj
                + ", ptr " + qDispName.globalName()
                + ", i32 " + q.queryKind()
                + ", ptr " + dynQueryTarget
                + ", i32 " + needFlags + ")");
        fn.emit(dMatched + " = icmp sge i64 " + dIdx + ", 0");

        if (bindingSlot != null || hsBinding != null) {
            String dBindLbl = fn.nextLabel("dh.dbind");
            String dDoneLbl = fn.nextLabel("dh.ddone");
            fn.emitTerminator("br i1 " + dMatched + ", label %" + dBindLbl + ", label %" + dDoneLbl);

            fn.startBlock(dBindLbl);
            if (hsBinding != null) {
                String entrySlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleEntrySlot(),
                        s -> fn.emitEntryAlloca("ptr", cg.sanitizeHint(s.name()))
                );
                String recvSlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleReceiverSlot(),
                        s -> fn.emitEntryAlloca("ptr", cg.sanitizeHint(s.name()))
                );
                String idxAsPtr = fn.nextTemp("dh.idxp");
                fn.emit(idxAsPtr + " = inttoptr i64 " + dIdx + " to ptr");
                fn.emit("store ptr " + idxAsPtr + ", ptr " + entrySlot);
                fn.emit("store ptr " + actualObj + ", ptr " + recvSlot);
            }
            if (bindingSlot != null) {
                String entPP = fn.nextTemp("dh.epp"), entP = fn.nextTemp("dh.ep");
                String ent = fn.nextTemp("dh.e"), vp = fn.nextTemp("dh.vp"), dv = fn.nextTemp("dh.dv");
                fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr " + actualObj + ", i32 0, i32 1");
                fn.emit(entP + " = load ptr, ptr " + entPP);
                fn.emit(ent + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + dIdx);
                fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + ent + ", i32 0, i32 1");
                fn.emit(dv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
                LlvmValue dynVal = new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, dv, DynamicValueType.INSTANCE);
                LlvmValue unboxed = cg.dummyGen.emitUnboxDynamicValue(dynVal, attrType, false, fn);
                cg.arcGen.emitStoreManagedSlot(bindingSlot, attrType, unboxed, false, false, true, fn);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
            }
            fn.emitTerminator("br label %" + dDoneLbl);

            fn.startBlock(dDoneLbl);
        }
        String dynEndBlk = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeAllLbl);

        // Path B: Standard TypeInfo attrEntries lookup (classes, interfaces, static dummies)
        fn.startBlock(stdBranchLbl);
        String entryPtr = fn.nextTemp("dh.ent");
        String stdMatched = fn.nextTemp("dh.ok");
        fn.emit(entryPtr + " = call ptr @" + LlvmRuntimeEmitter.HAS_LOOKUP_FN
                + "(ptr " + actualTi
                + ", ptr " + q.queryTagGlobal()
                + ", i32 " + q.queryKind()
                + ", ptr " + q.queryTargetOperand()
                + ", i32 " + needFlags
                + ", ptr " + callerTi
                + ", ptr " + callerDir.globalName() + ")");
        fn.emit(stdMatched + " = icmp ne ptr " + entryPtr + ", null");

        if (bindingSlot != null || hsBinding != null) {
            String bindLbl = fn.nextLabel("dh.bind");
            String doneLbl = fn.nextLabel("dh.done");
            fn.emitTerminator("br i1 " + stdMatched + ", label %" + bindLbl + ", label %" + doneLbl);

            fn.startBlock(bindLbl);
            if (hsBinding != null) {
                String entrySlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleEntrySlot(),
                        s -> fn.emitEntryAlloca("ptr", cg.sanitizeHint(s.name()))
                );
                String recvSlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleReceiverSlot(),
                        s -> fn.emitEntryAlloca("ptr", cg.sanitizeHint(s.name()))
                );
                fn.emit("store ptr " + entryPtr + ", ptr " + entrySlot);
                fn.emit("store ptr " + actualObj + ", ptr " + recvSlot);
            }
            if (bindingSlot != null) {
                if (cg.arcGen.needsArc(attrType)) {
                    LlvmValue prevBind = cg.loadSlot(bindingSlot, attrType, "dh.prev", fn);
                    cg.arcGen.emitStoreZeroManagedSlot(bindingSlot, attrType, false, false, false, fn);
                    cg.arcGen.emitReleaseValue(prevBind, fn);
                }
                emitInvokeDynamicHasGetter(entryPtr, actualObj, bindingSlot, attrType, q, fn);
            }
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
        }
        String stdEndBlk = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeAllLbl);

        fn.startBlock(mergeAllLbl);
        String finalMatched = fn.nextTemp("dh.matched");
        fn.emit(finalMatched + " = phi i1 [ " + dMatched + ", %" + dynEndBlk + " ], [ " + stdMatched + ", %" + stdEndBlk + " ]");
        return new LlvmValue("i1", finalMatched, PrimitiveType.BOOLEAN);
    }

    private void emitInvokeDynamicHasGetter(
            String entryPtr,
            String objPtr,
            String outBuf,
            SemanticType queryType,
            HasQuerySpec q,
            FunctionBuilder fn
    ) {
        runtime.requireCstrEq();
        String getterPtrAddr = fn.nextTemp("dg.gp");
        String getterFn = fn.nextTemp("dg.fn");
        fn.emit(getterPtrAddr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 7");
        fn.emit(getterFn + " = load ptr, ptr " + getterPtrAddr);

        int nonExactConvMode = switch (q.queryKind()) {
            case 1 -> 1; // object
            case 3 -> 2; // Interface
            case 4 -> 3; // raw fn -> Delegate
            default -> 0;
        };

        String convModeOperand;
        if (nonExactConvMode == 0) {
            convModeOperand = "0";
        } else {
            String tagPtr = fn.nextTemp("dg.tp");
            String entTag = fn.nextTemp("dg.tag");
            String isExact = fn.nextTemp("dg.ex");
            convModeOperand = fn.nextTemp("dg.cm");
            fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
            fn.emit(entTag + " = load ptr, ptr " + tagPtr);
            fn.emit(isExact + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + entTag + ", ptr " + q.queryTagGlobal() + ")");
            fn.emit(convModeOperand + " = select i1 " + isExact + ", i32 0, i32 " + nonExactConvMode);
        }

        fn.emit("call void " + getterFn + "(ptr " + objPtr + ", ptr " + outBuf
                + ", i32 " + convModeOperand + ", ptr " + q.targetIfaceIdForConv() + ")");
    }

    LlvmValue emitHasSetGet(HasSetBinding hs, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = model.getHasResolution(hs.originExpr()).orElseThrow();
        SemanticType attrType = hs.attributeType();
        String recvSlot = ctx.localAddresses.get(hs.handleReceiverSlot());
        String recvPtr = cg.loadPtr(recvSlot, fn);

        if (res.kind() == HasResolution.Kind.STATIC_FIELD) {
            String fPtr = cg.emitFieldPtr(recvPtr, res.resolvedOwner(), res.field(), fn);
            LlvmValue raw = cg.arcGen.emitLoadSlot(
                    fPtr, res.field().type(), res.field().name(),
                    res.resolvedOwner().isPacked(), res.field().modifiers().contains(TokenType.KW_WEAK), true, fn
            );
            return cg.opGen.convertValue(raw, attrType, fn);
        }
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY) {
            PropertyReceiver propRecv = new PropertyReceiver(res.resolvedOwner(), false, false, null, recvPtr);
            LlvmValue raw = cg.emitPropertyGetWithReceiver(res.property(), propRecv, fn);
            return cg.opGen.convertValue(raw, attrType, fn);
        }

        runtime.requireDummyHasLookup();
        String entrySlot = ctx.localAddresses.get(hs.handleEntrySlot());
        String entryPtr = cg.loadPtr(entrySlot, fn);
        String outBuf = fn.emitEntryAlloca(LlvmTypeMapper.map(attrType), "hs.get");
        String vt = fn.nextTemp("hsg.vt"), ti = fn.nextTemp("hsg.ti"), isDyn = fn.nextTemp("hsg.dyn");
        String dynLbl = fn.nextLabel("hsg.dyn"), stdLbl = fn.nextLabel("hsg.std"), doneLbl = fn.nextLabel("hsg.done");
        fn.emit(vt + " = load ptr, ptr " + recvPtr);
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(isDyn + " = icmp eq ptr " + ti + ", @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL);
        fn.emitTerminator("br i1 " + isDyn + ", label %" + dynLbl + ", label %" + stdLbl);

        fn.startBlock(dynLbl);
        String idx = fn.nextTemp("hsg.idx"), entPP = fn.nextTemp("hsg.epp"), entP = fn.nextTemp("hsg.ep");
        String ent = fn.nextTemp("hsg.e"), vp = fn.nextTemp("hsg.vp"), dv = fn.nextTemp("hsg.dv");
        fn.emit(idx + " = ptrtoint ptr " + entryPtr + " to i64");
        fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr " + recvPtr + ", i32 0, i32 1");
        fn.emit(entP + " = load ptr, ptr " + entPP);
        fn.emit(ent + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + idx);
        fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + ent + ", i32 0, i32 1");
        fn.emit(dv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
        LlvmValue dynVal = new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, dv, DynamicValueType.INSTANCE);
        LlvmValue unboxed = cg.dummyGen.emitUnboxDynamicValue(dynVal, attrType, false, fn);
        cg.arcGen.emitRetainValue(unboxed, fn);
        fn.emit("store " + unboxed.typed() + ", ptr " + outBuf);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(stdLbl);
        HasQuerySpec q = buildHasQuerySpec(attrType);
        emitInvokeDynamicHasGetter(entryPtr, recvPtr, outBuf, attrType, q, fn);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        LlvmValue loaded = cg.loadSlot(outBuf, attrType, "hs.val", fn);
        return cg.arcGen.trackOwnedTemp(loaded, fn);
    }

    void emitHasSetSet(HasSetBinding hs, LlvmValue val, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = model.getHasResolution(hs.originExpr()).orElseThrow();
        SemanticType attrType = hs.attributeType();
        LlvmValue typedVal = cg.opGen.convertValue(val, attrType, fn);
        String recvSlot = ctx.localAddresses.get(hs.handleReceiverSlot());
        String recvPtr = cg.loadPtr(recvSlot, fn);

        if (res.kind() == HasResolution.Kind.STATIC_FIELD) {
            LlvmValue checked = typedVal.semanticType().equals(res.field().type())
                    ? typedVal
                    : cg.opGen.emitPolymorphicOrRefCast(typedVal, res.field().type(), fn);
            String fPtr = cg.emitFieldPtr(recvPtr, res.resolvedOwner(), res.field(), fn);
            cg.arcGen.emitStoreManagedSlot(
                    fPtr, res.field().type(), checked,
                    res.field().modifiers().contains(TokenType.KW_WEAK), res.resolvedOwner().isPacked(), true, fn
            );
            return;
        }
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY) {
            LlvmValue checked = typedVal.semanticType().equals(res.property().type())
                    ? typedVal
                    : cg.opGen.emitPolymorphicOrRefCast(typedVal, res.property().type(), fn);
            PropertyReceiver propRecv = new PropertyReceiver(res.resolvedOwner(), false, false, null, recvPtr);
            cg.emitPropertySetWithReceiver(res.property(), propRecv, checked, fn);
            return;
        }

        runtime.requireCstrEq();
        runtime.requireDummyHasLookup();
        String entrySlot = ctx.localAddresses.get(hs.handleEntrySlot());
        String entryPtr = cg.loadPtr(entrySlot, fn);

        String hvt = fn.nextTemp("hss.vt"), hti = fn.nextTemp("hss.ti"), hIsDyn = fn.nextTemp("hss.dyn");
        String dynSetLbl = fn.nextLabel("hss.dyn"), stdSetLbl = fn.nextLabel("hss.std"), doneSetLbl = fn.nextLabel("hss.done");
        fn.emit(hvt + " = load ptr, ptr " + recvPtr);
        fn.emit(hti + " = load ptr, ptr " + hvt);
        fn.emit(hIsDyn + " = icmp eq ptr " + hti + ", @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL);
        fn.emitTerminator("br i1 " + hIsDyn + ", label %" + dynSetLbl + ", label %" + stdSetLbl);

        fn.startBlock(dynSetLbl);
        String didx = fn.nextTemp("hss.idx"), dentPP = fn.nextTemp("hss.epp"), dentP = fn.nextTemp("hss.ep");
        String dent = fn.nextTemp("hss.e"), dkp = fn.nextTemp("hss.kp"), dkv = fn.nextTemp("hss.kv");
        fn.emit(didx + " = ptrtoint ptr " + entryPtr + " to i64");
        fn.emit(dentPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr " + recvPtr + ", i32 0, i32 1");
        fn.emit(dentP + " = load ptr, ptr " + dentPP);
        fn.emit(dent + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + dentP + ", i64 " + didx);
        fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + dent + ", i32 0, i32 0");
        fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
        LlvmValue dBoxed = cg.dummyGen.emitBoxDynamicValue(typedVal, attrType, fn);
        String dCh = fn.nextTemp("hss.ch");
        fn.emit(dCh + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                + "(ptr " + recvPtr + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv
                + ", " + dBoxed.typed() + ", i1 false)");
        fn.emitTerminator("br label %" + doneSetLbl);

        fn.startBlock(stdSetLbl);
        String setterPtrAddr = fn.nextTemp("ds.sp");
        String setterFn = fn.nextTemp("ds.fn");
        fn.emit(setterPtrAddr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 8");
        fn.emit(setterFn + " = load ptr, ptr " + setterPtrAddr);

        String inBuf = cg.spillToTempSlot(typedVal, fn);
        HasQuerySpec q = buildHasQuerySpec(attrType);
        int nonExactSrcKind = switch (q.queryKind()) {
            case 1, 2 -> 1; // object or Class ptr
            case 3 -> 2;    // Interface { ptr, ptr }
            default -> 0;
        };

        String srcKindOperand;
        if (nonExactSrcKind == 0) {
            srcKindOperand = "0";
        } else {
            String tagPtr = fn.nextTemp("ds.tp");
            String entTag = fn.nextTemp("ds.tag");
            String isExact = fn.nextTemp("ds.ex");
            srcKindOperand = fn.nextTemp("ds.sk");
            fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
            fn.emit(entTag + " = load ptr, ptr " + tagPtr);
            fn.emit(isExact + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + entTag + ", ptr " + q.queryTagGlobal() + ")");
            fn.emit(srcKindOperand + " = select i1 " + isExact + ", i32 0, i32 " + nonExactSrcKind);
        }

        fn.emit("call void " + setterFn + "(ptr " + recvPtr + ", ptr " + inBuf + ", i32 " + srcKindOperand + ")");
        fn.emitTerminator("br label %" + doneSetLbl);
        fn.startBlock(doneSetLbl);
    }

    LlvmValue emitHasSetAssignment(AssignmentExpression expr, HasSetBinding hs, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = hs.attributeType();
        String targetLlvm = LlvmTypeMapper.map(targetType);

        if (op == TokenType.ASSIGN) {
            LlvmValue val = (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value()))
                    ? new LlvmValue(targetLlvm, LlvmTypeMapper.zeroValue(targetType), targetType)
                    : cg.opGen.convertValue(cg.eval(expr.value(), ctx), targetType, fn);
            emitHasSetSet(hs, val, ctx);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = emitHasSetGet(hs, ctx);
            String isNull = cg.emitIsNull(cur, fn);
            String assignLbl = fn.nextLabel("hcoal.assign");
            String doneLbl = fn.nextLabel("hcoal.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = cg.opGen.convertValue(cg.eval(expr.value(), ctx), targetType, fn);
            emitHasSetSet(hs, rhs, ctx);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("hcoal");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            LlvmValue cur = emitHasSetGet(hs, ctx);
            String rhsLbl = fn.nextLabel("hlog.rhs");
            String doneLbl = fn.nextLabel("hlog.done");
            String startBlock = fn.currentBlock();
            if (isAnd) {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = cg.eval(expr.value(), ctx);
            emitHasSetSet(hs, rhs, ctx);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("hlog");
            fn.emit(phi + " = phi i1 [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue cur = emitHasSetGet(hs, ctx);
        LlvmValue rhs = cg.eval(expr.value(), ctx);
        TokenType binOp = switch (op) {
            case PLUS_EQ -> TokenType.PLUS;
            case DASH_EQ -> TokenType.DASH;
            case STAR_EQ -> TokenType.STAR;
            case SLASH_EQ -> TokenType.SLASH;
            case PERCENT_EQ -> TokenType.PERCENT;
            case AMPERSAND_EQ -> TokenType.AMPERSAND;
            case BAR_EQ -> TokenType.BAR;
            case XOR_EQ -> TokenType.XOR;
            case BIT_LSHIFT_EQ -> TokenType.BIT_LSHIFT;
            case BIT_RSHIFT_EQ -> TokenType.BIT_RSHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + op);
        };
        LlvmValue converted = cg.opGen.convertValue(cg.opGen.emitBinaryOp(binOp, cur, rhs, targetType, fn), targetType, fn);
        emitHasSetSet(hs, converted, ctx);
        return converted;
    }

    // ==================== Generic 'has' / 'has set' Constraint Member Dispatch ====================

    private String emitGenericHasReceiverPtr(
            Expression objExpr,
            CompositeSemanticType owner,
            boolean autoDeref,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        if (owner.isClass() || owner.isDummy()) {
            return cg.emitClassReceiverPtr(objExpr, autoDeref, ctx);
        }
        if (owner.isEnum()) {
            LlvmValue enumVal = autoDeref
                    ? cg.loadSlot(cg.eval(objExpr, ctx).operand(), owner, "gh.enum", fn)
                    : cg.eval(objExpr, ctx);
            return cg.enumGen.emitEnumDataEntryPtr(owner, enumVal.operand(), fn);
        }
        return cg.emitCompositeAddress(objExpr, autoDeref, ctx);
    }

    LlvmValue emitGenericHasGet(
            MemberAccessExpression expr,
            SemanticModel.GenericHasBinding ghb,
            boolean autoDeref,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = ghb.resolution();
        CompositeSemanticType owner = ghb.concreteOwner();
        SemanticType attrType = ghb.attributeType();
        String recvPtr = emitGenericHasReceiverPtr(expr.object(), owner, autoDeref, ctx);

        LlvmValue rawVal = switch (res.kind()) {
            case STATIC_FIELD -> {
                String fPtr = cg.emitFieldPtr(recvPtr, owner, res.field(), fn);
                yield cg.arcGen.emitLoadSlot(
                        fPtr, res.field().type(), res.field().name(),
                        owner.isPacked(), res.field().modifiers().contains(TokenType.KW_WEAK), true, fn
                );
            }
            case STATIC_PROPERTY -> {
                PropertyReceiver propRecv = new PropertyReceiver(owner, false, false, null, recvPtr);
                yield cg.emitPropertyGetWithReceiver(res.property(), propRecv, fn);
            }
            case STATIC_RECORD_ACCESSOR -> owner.isClass()
                    ? cg.emitClassMethodCall(owner, res.method(), recvPtr, List.of(), null, fn)
                    : cg.emitValueMethodCall(owner, res.method(), recvPtr, List.of(), null, fn);
            case STATIC_METHOD -> {
                String tramp = emitMethodDelegateTrampoline(owner, res.method());
                String boundPtr = recvPtr;
                SemanticType rawRecvType = cg.exprType(expr.object());
                if (owner.isValueType() && !owner.isEnum() && !(rawRecvType instanceof ManagedRefSemanticType)) {
                    runtime.requireArcRuntime();
                    String dropOp = cg.arcGen.getDropFnOperand(owner);
                    LlvmValue copy = cg.loadSlot(recvPtr, owner, "del.copy", fn);
                    boundPtr = fn.nextTemp("del.box");
                    fn.emit(boundPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                            + "(i64 " + owner.sizeBytes() + ", ptr " + dropOp + ")");
                    cg.arcGen.emitRetainValue(copy, fn);
                    fn.emit("store " + copy.typed() + ", ptr " + boundPtr);
                    cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", boundPtr, ObjectSemanticType.INSTANCE), fn);
                }
                yield new LlvmValue(
                        LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packDelegate(fn, "@" + tramp, boundPtr, "del"),
                        attrType
                );
            }
            default -> throw new IllegalStateException("Unexpected GenericHasBinding kind: " + res.kind());
        };
        return cg.opGen.convertValue(rawVal, attrType, fn);
    }

    LlvmValue emitGenericHasAssignment(
            AssignmentExpression expr,
            MemberAccessExpression mem,
            SemanticModel.GenericHasBinding ghb,
            boolean autoDeref,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = ghb.resolution();
        CompositeSemanticType owner = ghb.concreteOwner();
        SemanticType targetType = ghb.attributeType();
        String targetLlvm = LlvmTypeMapper.map(targetType);
        String recvPtr = emitGenericHasReceiverPtr(mem.object(), owner, autoDeref, ctx);

        LlvmValue val = (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value()))
                ? new LlvmValue(targetLlvm, LlvmTypeMapper.zeroValue(targetType), targetType)
                : cg.opGen.convertValue(cg.eval(expr.value(), ctx), targetType, fn);

        if (res.kind() == HasResolution.Kind.STATIC_FIELD) {
            LlvmValue checked = val.semanticType().equals(res.field().type())
                    ? val
                    : cg.opGen.emitPolymorphicOrRefCast(val, res.field().type(), fn);
            String fPtr = cg.emitFieldPtr(recvPtr, owner, res.field(), fn);
            cg.arcGen.emitStoreManagedSlot(
                    fPtr, res.field().type(), checked,
                    res.field().modifiers().contains(TokenType.KW_WEAK), owner.isPacked(), true, fn
            );
            return val;
        }
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY) {
            LlvmValue checked = val.semanticType().equals(res.property().type())
                    ? val
                    : cg.opGen.emitPolymorphicOrRefCast(val, res.property().type(), fn);
            PropertyReceiver propRecv = new PropertyReceiver(owner, false, false, null, recvPtr);
            cg.emitPropertySetWithReceiver(res.property(), propRecv, checked, fn);
            return val;
        }
        throw new IllegalStateException("Non-writable GenericHasBinding target: " + res.kind());
    }
}