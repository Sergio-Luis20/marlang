package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;
import java.util.function.Supplier;

/**
 * Orchestrates Automatic Reference Counting (ARC) code generation:
 * <ul>
 *   <li>Type classification (determining which types hold managed heap references);</li>
 *   <li>On-demand {@code linkonce_odr} drop function emission for classes, value composites with managed
 *       fields, heap/stack arrays of managed elements, and structural dummies;</li>
 *   <li>Retain-before-release slot writes, statement-level temporary pools, and pattern-binding slot lifetimes.</li>
 * </ul>
 */
final class LlvmArcCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    private final Deque<CodegenContext> activeTempCtxs = new ArrayDeque<>();

    private final Set<CompositeSemanticType> pendingCompositeDrops = new LinkedHashSet<>();
    private final Set<CompositeSemanticType> emittedCompositeDrops =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private final Map<String, SemanticType> pendingArrayDrops = new LinkedHashMap<>();
    private final Set<String> emittedArrayDrops = new HashSet<>();

    private final Map<String, SemanticType> pendingStackArrayDrops = new LinkedHashMap<>();
    private final Set<String> emittedStackArrayDrops = new HashSet<>();

    private final Map<String, SemanticType> pendingArrayBufferDrops = new LinkedHashMap<>();
    private final Set<String> emittedArrayBufferDrops = new HashSet<>();

    private final Map<String, FixedArraySemanticType> pendingFixedArrayDrops = new LinkedHashMap<>();
    private final Set<String> emittedFixedArrayDrops = new HashSet<>();

    private final Map<String, SemanticType> pendingSliceClones = new LinkedHashMap<>();
    private final Set<String> emittedSliceClones = new HashSet<>();

    private final Map<String, StructuralDummyType> pendingStructuralDrops = new LinkedHashMap<>();
    private final Set<String> emittedStructuralDrops = new HashSet<>();

    private final Map<String, OptionalSemanticType> pendingOptionalDrops = new LinkedHashMap<>();
    private final Set<String> emittedOptionalDrops = new HashSet<>();

    LlvmArcCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    // ==================== Type Classification ====================

    boolean needsArc(SemanticType type) {
        return needsArc(type, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private boolean needsArc(SemanticType type, Set<SemanticType> visiting) {
        if (type == null || type.isError() || type.isVoid() || type == NullType.INSTANCE) {
            return false;
        }
        return switch (type) {
            case PrimitiveType _, PointerSemanticType _, FunctionSemanticType _, TypeSemanticType _ -> false;
            case ObjectSemanticType _, DummySemanticType _, ManagedRefSemanticType _,
                 StringSemanticType _, SliceSemanticType _, SliceViewSemanticType _, RectangularArraySemanticType _,
                 DynamicValueType _ -> true;
            case QualifiedSemanticType q -> needsArc(q.innerType(), visiting);
            case OptionalSemanticType opt -> needsArc(opt.innerType(), visiting);
            case FixedArraySemanticType fa -> needsArc(fa.elementType(), visiting);
            case CompositeSemanticType c -> {
                if (c.isClass() || c.isInterface() || c.isDummy()) {
                    yield true;
                }
                if (c.isStruct()) {
                    if (!visiting.add(c)) {
                        yield false;
                    }
                    for (FieldSymbol f : c.instanceFields()) {
                        if (needsArc(f.type(), visiting)) {
                            yield true;
                        }
                    }
                }
                yield false;
            }
            case StructuralDummyType sd -> {
                if (!visiting.add(sd)) {
                    yield false;
                }
                for (StructuralDummyType.FieldSpec fs : sd.fields()) {
                    if (needsArc(fs.type(), visiting)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ErrorType _, NullType _ -> false;
        };
    }

    boolean hasManagedFields(CompositeSemanticType owner) {
        if (owner == null) {
            return false;
        }
        if (owner.isClass() || owner.isDummy()) {
            for (FieldSymbol f : owner.allInstanceFields()) {
                if (needsArc(f.type())) {
                    return true;
                }
            }
            return false;
        }
        if (owner.isStruct()) {
            for (FieldSymbol f : owner.instanceFields()) {
                if (needsArc(f.type())) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    // ==================== Drop Function Scheduling & Emission ====================

    String getDropFnOperand(CompositeSemanticType owner) {
        if (!hasManagedFields(owner)) {
            return "null";
        }
        runtime.requireArcRuntime();
        if (!emittedCompositeDrops.contains(owner)) {
            pendingCompositeDrops.add(owner);
        }
        return "@" + NameMangler.mangleDropFunction(owner);
    }

    String getArrayDropFnOperand(SemanticType elemType) {
        runtime.requireArcRuntime();
        String name = NameMangler.mangleArrayDropFunction(elemType);
        if (!emittedArrayDrops.contains(name)) {
            pendingArrayDrops.putIfAbsent(name, elemType);
        }
        return "@" + name;
    }

    String getArrayBufferDropFnOperand(SemanticType elemType) {
        if (!needsArc(elemType)) {
            return "null";
        }
        runtime.requireArcRuntime();
        String name = NameMangler.mangleArrayBufferDropFunction(elemType);
        if (!emittedArrayBufferDrops.contains(name)) {
            pendingArrayBufferDrops.putIfAbsent(name, elemType);
        }
        return "@" + name;
    }

    String getStackArrayDropFnOperand(SemanticType elemType) {
        runtime.requireArcRuntime();
        String name = NameMangler.mangleStackArrayDropFunction(elemType);
        if (!emittedStackArrayDrops.contains(name)) {
            pendingStackArrayDrops.putIfAbsent(name, elemType);
        }
        return "@" + name;
    }

    String getFixedArrayDropFnOperand(FixedArraySemanticType fa) {
        if (!needsArc(fa.elementType())) {
            return "null";
        }
        runtime.requireArcRuntime();
        String name = NameMangler.mangleFixedArrayDropFunction(fa);
        if (!emittedFixedArrayDrops.contains(name)) {
            pendingFixedArrayDrops.putIfAbsent(name, fa);
        }
        return "@" + name;
    }

    String getSliceCloneFnOperand(SemanticType elemType) {
        runtime.requireArcRuntime();
        String name = NameMangler.mangleSliceCloneFunction(elemType);
        if (!emittedSliceClones.contains(name)) {
            pendingSliceClones.putIfAbsent(name, elemType);
        }
        return "@" + name;
    }

    String getOptionalDropFnOperand(OptionalSemanticType opt) {
        if (!needsArc(opt.innerType())) {
            return "null";
        }
        runtime.requireArcRuntime();
        String name = NameMangler.mangleOptionalDropFunction(opt);
        if (!emittedOptionalDrops.contains(name)) {
            pendingOptionalDrops.putIfAbsent(name, opt);
        }
        return "@" + name;
    }

    String getStructuralDropFnOperand(StructuralDummyType sd) {
        runtime.requireArcRuntime();
        String name = NameMangler.mangleStructuralDropFunction(sd);
        if (!emittedStructuralDrops.contains(name)) {
            pendingStructuralDrops.putIfAbsent(name, sd);
        }
        return "@" + name;
    }

    String getSlotReleaseFnOperand(SemanticType type, boolean isWeak) {
        runtime.requireArcRuntime();
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireArcDynVal();
            return "@" + LlvmRuntimeEmitter.ARC_SLOT_RELEASE_DYNVAL_FN;
        }
        if (TypeCompatibility.isDelegateType(type)) {
            return "@" + (isWeak
                    ? LlvmRuntimeEmitter.ARC_SLOT_RELEASE_WEAK_FAT1_FN
                    : LlvmRuntimeEmitter.ARC_SLOT_RELEASE_FAT1_FN);
        }
        if (type == StringSemanticType.INSTANCE
                || type instanceof SliceSemanticType
                || (type instanceof CompositeSemanticType c && c.isInterface())) {
            return "@" + (isWeak
                    ? LlvmRuntimeEmitter.ARC_SLOT_RELEASE_WEAK_FAT0_FN
                    : LlvmRuntimeEmitter.ARC_SLOT_RELEASE_FAT0_FN);
        }
        if (type instanceof SliceViewSemanticType) {
            return "@" + (isWeak
                    ? LlvmRuntimeEmitter.ARC_SLOT_RELEASE_WEAK_SLICE_VIEW_FN
                    : LlvmRuntimeEmitter.ARC_SLOT_RELEASE_SLICE_VIEW_FN);
        }
        if (type instanceof FixedArraySemanticType fa) {
            return getFixedArrayDropFnOperand(fa);
        }
        if (type instanceof CompositeSemanticType c && c.isStruct()) {
            return getDropFnOperand(c);
        }
        if (type instanceof QualifiedSemanticType q) {
            return getSlotReleaseFnOperand(q.innerType(), isWeak || q.isWeak());
        }
        if (type instanceof OptionalSemanticType opt) {
            return getOptionalDropFnOperand(opt);
        }
        if (type instanceof StructuralDummyType sd) {
            return getStructuralDropFnOperand(sd);
        }
        return "@" + (isWeak
                ? LlvmRuntimeEmitter.ARC_SLOT_RELEASE_WEAK_PTR_FN
                : LlvmRuntimeEmitter.ARC_SLOT_RELEASE_PTR_FN);
    }

    boolean emitPendingDropFunctions() {
        boolean emittedAny = false;

        if (!pendingCompositeDrops.isEmpty()) {
            List<CompositeSemanticType> batch = new ArrayList<>(pendingCompositeDrops);
            pendingCompositeDrops.clear();
            for (CompositeSemanticType owner : batch) {
                if (emittedCompositeDrops.add(owner)) {
                    emitCompositeDropFunction(owner);
                    emittedAny = true;
                }
            }
        }

        if (!pendingArrayDrops.isEmpty()) {
            Map<String, SemanticType> batch = new LinkedHashMap<>(pendingArrayDrops);
            pendingArrayDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedArrayDrops.add(entry.getKey())) {
                    emitArrayDropFunction(entry.getKey(), entry.getValue(), true);
                    emittedAny = true;
                }
            }
        }

        if (!pendingStackArrayDrops.isEmpty()) {
            Map<String, SemanticType> batch = new LinkedHashMap<>(pendingStackArrayDrops);
            pendingStackArrayDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedStackArrayDrops.add(entry.getKey())) {
                    emitArrayDropFunction(entry.getKey(), entry.getValue(), false);
                    emittedAny = true;
                }
            }
        }

        if (!pendingArrayBufferDrops.isEmpty()) {
            Map<String, SemanticType> batch = new LinkedHashMap<>(pendingArrayBufferDrops);
            pendingArrayBufferDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedArrayBufferDrops.add(entry.getKey())) {
                    emitArrayBufferDropFunction(entry.getKey(), entry.getValue());
                    emittedAny = true;
                }
            }
        }

        if (!pendingFixedArrayDrops.isEmpty()) {
            Map<String, FixedArraySemanticType> batch = new LinkedHashMap<>(pendingFixedArrayDrops);
            pendingFixedArrayDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedFixedArrayDrops.add(entry.getKey())) {
                    emitFixedArrayDropFunction(entry.getKey(), entry.getValue());
                    emittedAny = true;
                }
            }
        }

        if (!pendingSliceClones.isEmpty()) {
            Map<String, SemanticType> batch = new LinkedHashMap<>(pendingSliceClones);
            pendingSliceClones.clear();
            for (var entry : batch.entrySet()) {
                if (emittedSliceClones.add(entry.getKey())) {
                    emitSliceCloneFunction(entry.getKey(), entry.getValue());
                    emittedAny = true;
                }
            }
        }

        if (!pendingStructuralDrops.isEmpty()) {
            Map<String, StructuralDummyType> batch = new LinkedHashMap<>(pendingStructuralDrops);
            pendingStructuralDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedStructuralDrops.add(entry.getKey())) {
                    emitStructuralDropFunction(entry.getKey(), entry.getValue());
                    emittedAny = true;
                }
            }
        }

        if (!pendingOptionalDrops.isEmpty()) {
            Map<String, OptionalSemanticType> batch = new LinkedHashMap<>(pendingOptionalDrops);
            pendingOptionalDrops.clear();
            for (var entry : batch.entrySet()) {
                if (emittedOptionalDrops.add(entry.getKey())) {
                    emitOptionalDropFunction(entry.getKey(), entry.getValue());
                    emittedAny = true;
                }
            }
        }

        return emittedAny;
    }

    private void emitCompositeDropFunction(CompositeSemanticType owner) {
        runtime.requireArcRuntime();
        if (owner.isBuiltin()) {
            cg.requireBuiltinType(owner);
        }
        boolean priv = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        boolean linkonce = !priv;
        String mangled = NameMangler.mangleDropFunction(owner);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %this", priv, linkonce, false)
        );

        List<FieldSymbol> fields = (owner.isClass() || owner.isDummy()) ? owner.allInstanceFields() : owner.instanceFields();
        for (int i = fields.size() - 1; i >= 0; i--) {
            FieldSymbol field = fields.get(i);
            if (!needsArc(field.type())) {
                continue;
            }
            boolean isWeak = field.modifiers().contains(TokenType.KW_WEAK);
            String fPtr = cg.emitFieldPtr("%this", owner, field, fn);
            LlvmValue cur = cg.loadSlot(fPtr, field.type(), "drop." + field.name(), owner.isPacked(), fn);
            cg.emitStore(cur.llvmType(), LlvmTypeMapper.zeroValue(field.type()), fPtr, owner.isPacked(), fn);
            emitReleaseValue(cur.operand(), field.type(), isWeak, fn);
        }

        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitArrayDropFunction(String mangled, SemanticType elemType, boolean freeBackingBuffer) {
        runtime.requireArcRuntime();
        if (freeBackingBuffer) {
            runtime.declareFree();
        }
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %sliceBox", false, true, false)
        );
        String sliceVal = fn.nextTemp("sl");
        String dataPtr = fn.nextTemp("dp");
        String len = fn.nextTemp("len");
        String hasData = fn.nextTemp("hd");
        String workLbl = fn.nextLabel("ad.work");
        String doneLbl = fn.nextLabel("ad.done");

        fn.emit(sliceVal + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr %sliceBox");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr %sliceBox");
        fn.emit(dataPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sliceVal + ", 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sliceVal + ", 1");
        fn.emit(hasData + " = icmp ne ptr " + dataPtr + ", null");
        fn.emitTerminator("br i1 " + hasData + ", label %" + workLbl + ", label %" + doneLbl);

        fn.startBlock(workLbl);
        if (needsArc(elemType)) {
            String elemLlvm = LlvmTypeMapper.map(elemType);
            String idxSlot = fn.emitEntryAlloca("i64", "idx");
            String condLbl = fn.nextLabel("ad.cond");
            String bodyLbl = fn.nextLabel("ad.body");
            String afterLoopLbl = fn.nextLabel("ad.after");
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + afterLoopLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + dataPtr + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(ep, elemType, "elem", fn);
            cg.emitStore(ev.llvmType(), LlvmTypeMapper.zeroValue(elemType), ep, false, fn);
            emitReleaseValue(ev.operand(), elemType, QualifiedSemanticType.isWeak(elemType), fn);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(afterLoopLbl);
        }
        if (freeBackingBuffer) {
            fn.emit("call void @" + LlvmRuntimeEmitter.RAW_FREE_FN + "(ptr " + dataPtr + ")");
        }
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitArrayBufferDropFunction(String mangled, SemanticType elemType) {
        runtime.requireArcRuntime();
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %buf", false, true, false)
        );
        String len = fn.nextTemp("len");
        String hasElems = fn.nextTemp("he");
        String initLbl = fn.nextLabel("abd.init");
        String condLbl = fn.nextLabel("abd.cond");
        String bodyLbl = fn.nextLabel("abd.body");
        String doneLbl = fn.nextLabel("abd.done");

        fn.emit(len + " = call i64 @" + LlvmRuntimeEmitter.ARC_GET_AUX_FN + "(ptr %buf)");
        fn.emit(hasElems + " = icmp ne i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + hasElems + ", label %" + initLbl + ", label %" + doneLbl);

        fn.startBlock(initLbl);
        String elemLlvm = LlvmTypeMapper.map(elemType);
        String idxSlot = fn.emitEntryAlloca("i64", "idx");
        fn.emit("store i64 0, ptr " + idxSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + idxSlot);
        fn.emit(more + " = icmp ult i64 " + i + ", " + len);
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String ep = fn.nextTemp("ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr %buf, i64 " + i);
        LlvmValue ev = cg.loadSlot(ep, elemType, "elem", fn);
        cg.emitStore(ev.llvmType(), LlvmTypeMapper.zeroValue(elemType), ep, false, fn);
        emitReleaseValue(ev.operand(), elemType, QualifiedSemanticType.isWeak(elemType), fn);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitFixedArrayDropFunction(String mangled, FixedArraySemanticType fa) {
        runtime.requireArcRuntime();
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %arrSlot", false, true, false)
        );
        if (fa.length() == 0) {
            fn.emitTerminator("ret void");
            module.addFunction(fn);
            return;
        }
        String elemLlvm = LlvmTypeMapper.map(fa.elementType());
        String idxSlot = fn.emitEntryAlloca("i64", "idx");
        String condLbl = fn.nextLabel("fad.cond");
        String bodyLbl = fn.nextLabel("fad.body");
        String doneLbl = fn.nextLabel("fad.done");
        fn.emit("store i64 0, ptr " + idxSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + idxSlot);
        fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String ep = fn.nextTemp("ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr %arrSlot, i64 " + i);
        LlvmValue ev = cg.loadSlot(ep, fa.elementType(), "elem", fn);
        cg.emitStore(ev.llvmType(), LlvmTypeMapper.zeroValue(fa.elementType()), ep, false, fn);
        emitReleaseValue(ev.operand(), fa.elementType(), QualifiedSemanticType.isWeak(fa.elementType()), fn);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitSliceCloneFunction(String mangled, SemanticType elemType) {
        runtime.requireArcRuntime();
        runtime.declareMemcpy();
        module.declareExtern("llvm.umul.with.overflow.i64", "declare { i64, i1 } @llvm.umul.with.overflow.i64(i64, i64)");
        long elemSize = model.layout().sizeOf(elemType).orElseThrow();
        String elemLlvm = LlvmTypeMapper.map(elemType);
        String dropOp = getArrayBufferDropFnOperand(elemType);

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %srcBuf, i64 %len", false, true, false)
        );
        String isZero = fn.nextTemp("iz");
        String emptyLbl = fn.nextLabel("scl.empty");
        String chkNullLbl = fn.nextLabel("scl.chkn");
        String allocLbl = fn.nextLabel("scl.alloc");
        String ovfLbl = fn.nextLabel("scl.ovf");
        String copyLbl = fn.nextLabel("scl.copy");

        fn.emit(isZero + " = icmp eq i64 %len, 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + emptyLbl + ", label %" + chkNullLbl);

        fn.startBlock(chkNullLbl);
        String srcNull = fn.nextTemp("sn");
        fn.emit(srcNull + " = icmp eq ptr %srcBuf, null");
        fn.emitTerminator("br i1 " + srcNull + ", label %" + emptyLbl + ", label %" + allocLbl);

        fn.startBlock(emptyLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(allocLbl);
        String mulRes = fn.nextTemp("mulr");
        String totalBytes = fn.nextTemp("tbytes");
        String ovf = fn.nextTemp("ovf");
        fn.emit(mulRes + " = call { i64, i1 } @llvm.umul.with.overflow.i64(i64 %len, i64 " + elemSize + ")");
        fn.emit(totalBytes + " = extractvalue { i64, i1 } " + mulRes + ", 0");
        fn.emit(ovf + " = extractvalue { i64, i1 } " + mulRes + ", 1");
        fn.emitTerminator("br i1 " + ovf + ", label %" + ovfLbl + ", label %" + copyLbl);

        fn.startBlock(ovfLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ALLOCATION_EXCEPTION, "Slice clone allocation size overflow", fn);

        fn.startBlock(copyLbl);
        String dstBuf = fn.nextTemp("dst");
        String cloneAllocFn = needsArc(elemType)
                ? LlvmRuntimeEmitter.ARC_ALLOC_AUX_FN
                : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_AUX_FN;
        fn.emit(dstBuf + " = call ptr @" + cloneAllocFn
                + "(i64 " + totalBytes + ", ptr " + dropOp + ", i64 %len)");
        if (!needsArc(elemType)) {
            fn.emit("call ptr @memcpy(ptr " + dstBuf + ", ptr %srcBuf, i64 " + totalBytes + ")");
            String packed = LlvmRuntimeEmitter.packSlice(fn, dstBuf, "%len", "cln");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        } else {
            String idxSlot = fn.emitEntryAlloca("i64", "idx");
            String condLbl = fn.nextLabel("scl.cond");
            String bodyLbl = fn.nextLabel("scl.body");
            String doneLbl = fn.nextLabel("scl.done");
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", %len");
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String sp = fn.nextTemp("sp");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr " + elemLlvm + ", ptr %srcBuf, i64 " + i);
            fn.emit(dp + " = getelementptr " + elemLlvm + ", ptr " + dstBuf + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(sp, elemType, "ev", fn);
            emitRetainValue(ev.operand(), elemType, QualifiedSemanticType.isWeak(elemType), fn);
            cg.emitStore(ev.llvmType(), ev.operand(), dp, false, fn);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            String packed = LlvmRuntimeEmitter.packSlice(fn, dstBuf, "%len", "cln");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        }
        module.addFunction(fn);
    }

    private void emitOptionalDropFunction(String mangled, OptionalSemanticType opt) {
        runtime.requireArcRuntime();
        String optLlvm = LlvmTypeMapper.map(opt);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %slot", false, true, false)
        );
        String cur = fn.nextTemp("opt.cur");
        String hv = fn.nextTemp("opt.hv");
        String relLbl = fn.nextLabel("opt.rel");
        String doneLbl = fn.nextLabel("opt.done");
        fn.emit(cur + " = load " + optLlvm + ", ptr %slot");
        fn.emit("store " + optLlvm + " zeroinitializer, ptr %slot");
        fn.emit(hv + " = extractvalue " + optLlvm + " " + cur + ", 0");
        fn.emitTerminator("br i1 " + hv + ", label %" + relLbl + ", label %" + doneLbl);

        fn.startBlock(relLbl);
        String innerVal = fn.nextTemp("opt.v");
        fn.emit(innerVal + " = extractvalue " + optLlvm + " " + cur + ", 1");
        emitReleaseValue(innerVal, opt.innerType(), false, fn);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitStructuralDropFunction(String mangled, StructuralDummyType sd) {
        runtime.requireArcRuntime();
        String sdLlvm = LlvmTypeMapper.map(sd);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", mangled, "ptr %slot", false, true, false)
        );
        for (int i = sd.fields().size() - 1; i >= 0; i--) {
            StructuralDummyType.FieldSpec spec = sd.fields().get(i);
            if (!needsArc(spec.type())) {
                continue;
            }
            String fp = fn.nextTemp("sdf");
            fn.emit(fp + " = getelementptr " + sdLlvm + ", ptr %slot, i32 0, i32 " + i);
            LlvmValue cur = cg.loadSlot(fp, spec.type(), spec.name(), fn);
            cg.emitStore(cur.llvmType(), LlvmTypeMapper.zeroValue(spec.type()), fp, false, fn);
            emitReleaseValue(cur.operand(), spec.type(), false, fn);
        }
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    // ==================== Direct Retain / Release Value Operations ====================

    void emitRetainValue(LlvmValue val, FunctionBuilder fn) {
        if (val != null && val.semanticType() != null) {
            emitRetainValue(val.operand(), val.semanticType(), false, fn);
        }
    }

    void emitRetainValue(String operand, SemanticType type, boolean isWeak, FunctionBuilder fn) {
        if (operand == null || type == null || !needsArc(type)) {
            return;
        }
        runtime.requireArcRuntime();
        String ptrOp = isWeak ? LlvmRuntimeEmitter.ARC_WEAK_RETAIN_FN : LlvmRuntimeEmitter.ARC_RETAIN_FN;

        if (type instanceof QualifiedSemanticType q) {
            emitRetainValue(operand, q.innerType(), isWeak || q.isWeak(), fn);
            return;
        }
        if (type instanceof OptionalSemanticType opt) {
            String optLlvm = LlvmTypeMapper.map(opt);
            String hv = fn.nextTemp("arc.ohv");
            String doLbl = fn.nextLabel("arc.or.do");
            String doneLbl = fn.nextLabel("arc.or.done");
            fn.emit(hv + " = extractvalue " + optLlvm + " " + operand + ", 0");
            fn.emitTerminator("br i1 " + hv + ", label %" + doLbl + ", label %" + doneLbl);
            fn.startBlock(doLbl);
            String iv = fn.nextTemp("arc.oiv");
            fn.emit(iv + " = extractvalue " + optLlvm + " " + operand + ", 1");
            emitRetainValue(iv, opt.innerType(), isWeak, fn);
            fn.emitTerminator("br label %" + doneLbl);
            fn.startBlock(doneLbl);
            return;
        }
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireArcDynVal();
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_DYNVAL_FN + "("
                    + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + operand + ")");
            return;
        }
        if (TypeCompatibility.isDelegateType(type)) {
            String env = fn.nextTemp("arc.env");
            fn.emit(env + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + operand + ", 1");
            fn.emit("call void @" + ptrOp + "(ptr " + env + ")");
            return;
        }
        if (type == StringSemanticType.INSTANCE || type instanceof SliceSemanticType) {
            String p = fn.nextTemp("arc.sp");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof RectangularArraySemanticType) {
            String p = fn.nextTemp("arc.rp");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.map(type) + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof SliceViewSemanticType) {
            String own = fn.nextTemp("arc.svo");
            fn.emit(own + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + operand + ", 2");
            fn.emit("call void @" + ptrOp + "(ptr " + own + ")");
            return;
        }
        if (type instanceof FixedArraySemanticType fa) {
            if (fa.length() == 0 || !needsArc(fa.elementType())) {
                return;
            }
            String arrLlvm = LlvmTypeMapper.map(fa);
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            String tmpSlot = fn.emitEntryAlloca(arrLlvm, "arc.fr");
            fn.emit("store " + arrLlvm + " " + operand + ", ptr " + tmpSlot);
            String idxSlot = fn.emitEntryAlloca("i64", "arc.fri");
            String condLbl = fn.nextLabel("arc.fr.c");
            String bodyLbl = fn.nextLabel("arc.fr.b");
            String doneLbl = fn.nextLabel("arc.fr.d");
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + tmpSlot + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(ep, fa.elementType(), "fe", fn);
            emitRetainValue(ev.operand(), fa.elementType(), isWeak || QualifiedSemanticType.isWeak(fa.elementType()), fn);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            return;
        }
        if (type instanceof CompositeSemanticType c && c.isInterface()) {
            String p = fn.nextTemp("arc.io");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof CompositeSemanticType c && c.isStruct()) {
            for (FieldSymbol f : c.instanceFields()) {
                if (!needsArc(f.type())) continue;
                String fv = fn.nextTemp("arc.rf");
                fn.emit(fv + " = extractvalue " + c.llvmTypeName() + " " + operand + ", " + f.fieldIndex());
                emitRetainValue(fv, f.type(), f.modifiers().contains(TokenType.KW_WEAK), fn);
            }
            return;
        }
        if (type instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec spec = sd.fields().get(i);
                if (!needsArc(spec.type())) continue;
                String fv = fn.nextTemp("arc.rsf");
                fn.emit(fv + " = extractvalue " + sdLlvm + " " + operand + ", " + i);
                emitRetainValue(fv, spec.type(), false, fn);
            }
            return;
        }
        // Single-pointer ARC types: class, object, dummy, T^
        fn.emit("call void @" + ptrOp + "(ptr " + operand + ")");
    }

    void emitReleaseValue(LlvmValue val, FunctionBuilder fn) {
        if (val != null && val.semanticType() != null) {
            emitReleaseValue(val.operand(), val.semanticType(), false, fn);
        }
    }

    void emitReleaseValue(String operand, SemanticType type, boolean isWeak, FunctionBuilder fn) {
        if (operand == null || type == null || !needsArc(type)) {
            return;
        }
        runtime.requireArcRuntime();
        String ptrOp = isWeak ? LlvmRuntimeEmitter.ARC_WEAK_RELEASE_FN : LlvmRuntimeEmitter.ARC_RELEASE_FN;

        if (type instanceof QualifiedSemanticType q) {
            emitReleaseValue(operand, q.innerType(), isWeak || q.isWeak(), fn);
            return;
        }
        if (type instanceof OptionalSemanticType opt) {
            String optLlvm = LlvmTypeMapper.map(opt);
            String hv = fn.nextTemp("arc.odhv");
            String doLbl = fn.nextLabel("arc.od.do");
            String doneLbl = fn.nextLabel("arc.od.done");
            fn.emit(hv + " = extractvalue " + optLlvm + " " + operand + ", 0");
            fn.emitTerminator("br i1 " + hv + ", label %" + doLbl + ", label %" + doneLbl);
            fn.startBlock(doLbl);
            String iv = fn.nextTemp("arc.odiv");
            fn.emit(iv + " = extractvalue " + optLlvm + " " + operand + ", 1");
            emitReleaseValue(iv, opt.innerType(), isWeak, fn);
            fn.emitTerminator("br label %" + doneLbl);
            fn.startBlock(doneLbl);
            return;
        }
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireArcDynVal();
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_DYNVAL_FN + "("
                    + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + operand + ")");
            return;
        }
        if (TypeCompatibility.isDelegateType(type)) {
            String env = fn.nextTemp("arc.env");
            fn.emit(env + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + operand + ", 1");
            fn.emit("call void @" + ptrOp + "(ptr " + env + ")");
            return;
        }
        if (type == StringSemanticType.INSTANCE || type instanceof SliceSemanticType) {
            String p = fn.nextTemp("arc.sp");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof RectangularArraySemanticType) {
            String p = fn.nextTemp("arc.rp");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.map(type) + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof SliceViewSemanticType) {
            String own = fn.nextTemp("arc.svo");
            fn.emit(own + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + operand + ", 2");
            fn.emit("call void @" + ptrOp + "(ptr " + own + ")");
            return;
        }
        if (type instanceof FixedArraySemanticType fa) {
            if (fa.length() == 0 || !needsArc(fa.elementType())) {
                return;
            }
            String arrLlvm = LlvmTypeMapper.map(fa);
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            String tmpSlot = fn.emitEntryAlloca(arrLlvm, "arc.fd");
            fn.emit("store " + arrLlvm + " " + operand + ", ptr " + tmpSlot);
            String idxSlot = fn.emitEntryAlloca("i64", "arc.fdi");
            String condLbl = fn.nextLabel("arc.fd.c");
            String bodyLbl = fn.nextLabel("arc.fd.b");
            String doneLbl = fn.nextLabel("arc.fd.d");
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + tmpSlot + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(ep, fa.elementType(), "fe", fn);
            emitReleaseValue(ev.operand(), fa.elementType(), isWeak || QualifiedSemanticType.isWeak(fa.elementType()), fn);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            return;
        }
        if (type instanceof CompositeSemanticType c && c.isInterface()) {
            String p = fn.nextTemp("arc.io");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + operand + ", 0");
            fn.emit("call void @" + ptrOp + "(ptr " + p + ")");
            return;
        }
        if (type instanceof CompositeSemanticType c && c.isStruct()) {
            List<FieldSymbol> fields = c.instanceFields();
            for (int i = fields.size() - 1; i >= 0; i--) {
                FieldSymbol f = fields.get(i);
                if (!needsArc(f.type())) continue;
                String fv = fn.nextTemp("arc.df");
                fn.emit(fv + " = extractvalue " + c.llvmTypeName() + " " + operand + ", " + f.fieldIndex());
                emitReleaseValue(fv, f.type(), f.modifiers().contains(TokenType.KW_WEAK), fn);
            }
            return;
        }
        if (type instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            for (int i = sd.fields().size() - 1; i >= 0; i--) {
                StructuralDummyType.FieldSpec spec = sd.fields().get(i);
                if (!needsArc(spec.type())) continue;
                String fv = fn.nextTemp("arc.dsf");
                fn.emit(fv + " = extractvalue " + sdLlvm + " " + operand + ", " + i);
                emitReleaseValue(fv, spec.type(), false, fn);
            }
            return;
        }
        fn.emit("call void @" + ptrOp + "(ptr " + operand + ")");
    }

    // ==================== Weak Reference Safe Promotion ====================

    LlvmValue emitLoadSlot(
            String slotPtr,
            SemanticType type,
            String hint,
            boolean unaligned,
            boolean isWeak,
            boolean trackAsTemp,
            FunctionBuilder fn
    ) {
        LlvmValue raw = cg.loadSlot(slotPtr, type, hint, unaligned, fn);
        if (!isWeak || !needsArc(type)) {
            return raw;
        }
        return emitWeakLockValue(raw, trackAsTemp, fn);
    }

    LlvmValue emitWeakLockValue(LlvmValue rawVal, boolean trackAsTemp, FunctionBuilder fn) {
        if (rawVal == null || rawVal.semanticType() == null || !needsArc(rawVal.semanticType())) {
            return rawVal;
        }
        SemanticType type = rawVal.semanticType();
        runtime.requireArcRuntime();

        if (type instanceof CompositeSemanticType c && c.isInterface()) {
            String obj = fn.nextTemp("wl.iobj");
            String it = fn.nextTemp("wl.iit");
            String locked = fn.nextTemp("wl.ilock");
            String isNull = fn.nextTemp("wl.inull");
            String finalIt = fn.nextTemp("wl.ifit");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawVal.operand() + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawVal.operand() + ", 1");
            fn.emit(locked + " = call ptr @" + LlvmRuntimeEmitter.ARC_WEAK_LOCK_FN + "(ptr " + obj + ")");
            fn.emit(isNull + " = icmp eq ptr " + locked + ", null");
            fn.emit(finalIt + " = select i1 " + isNull + ", ptr null, ptr " + it);
            String packed = LlvmRuntimeEmitter.packInterface(fn, locked, finalIt, "wl.if");
            LlvmValue promoted = new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, packed, type);
            return trackAsTemp ? trackOwnedTemp(promoted, fn) : promoted;
        }

        if (TypeCompatibility.isDelegateType(type)) {
            String fp = fn.nextTemp("wl.dfp");
            String env = fn.nextTemp("wl.denv");
            String lockedEnv = fn.nextTemp("wl.dlock");
            String hadEnv = fn.nextTemp("wl.dhe");
            String envDied = fn.nextTemp("wl.ddied");
            String failed = fn.nextTemp("wl.dfail");
            String finalFp = fn.nextTemp("wl.dffp");
            String finalEnv = fn.nextTemp("wl.dfenv");
            fn.emit(fp + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + rawVal.operand() + ", 0");
            fn.emit(env + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + rawVal.operand() + ", 1");
            fn.emit(lockedEnv + " = call ptr @" + LlvmRuntimeEmitter.ARC_WEAK_LOCK_FN + "(ptr " + env + ")");
            fn.emit(hadEnv + " = icmp ne ptr " + env + ", null");
            fn.emit(envDied + " = icmp eq ptr " + lockedEnv + ", null");
            fn.emit(failed + " = and i1 " + hadEnv + ", " + envDied);
            fn.emit(finalFp + " = select i1 " + failed + ", ptr null, ptr " + fp);
            fn.emit(finalEnv + " = select i1 " + failed + ", ptr null, ptr " + lockedEnv);
            String packed = LlvmRuntimeEmitter.packDelegate(fn, finalFp, finalEnv, "wl.del");
            LlvmValue promoted = new LlvmValue(LlvmTypeMapper.DELEGATE_LLVM_TYPE, packed, type);
            return trackAsTemp ? trackOwnedTemp(promoted, fn) : promoted;
        }

        if ("ptr".equals(rawVal.llvmType())) {
            String locked = fn.nextTemp("wl.ptr");
            fn.emit(locked + " = call ptr @" + LlvmRuntimeEmitter.ARC_WEAK_LOCK_FN + "(ptr " + rawVal.operand() + ")");
            LlvmValue promoted = new LlvmValue("ptr", locked, type);
            return trackAsTemp ? trackOwnedTemp(promoted, fn) : promoted;
        }

        return rawVal;
    }

    // ==================== Retain-Before-Release Slot Writes ====================

    void emitStoreManagedSlot(
            String slotPtr,
            SemanticType targetType,
            LlvmValue newVal,
            boolean isWeak,
            boolean unaligned,
            boolean releaseOld,
            FunctionBuilder fn
    ) {
        String llvmType = LlvmTypeMapper.map(targetType);
        if (!needsArc(targetType)) {
            cg.emitStore(llvmType, newVal.operand(), slotPtr, unaligned, fn);
            return;
        }
        LlvmValue oldVal = releaseOld ? cg.loadSlot(slotPtr, targetType, "arc.old", unaligned, fn) : null;
        emitRetainValue(newVal.operand(), targetType, isWeak, fn);
        cg.emitStore(llvmType, newVal.operand(), slotPtr, unaligned, fn);
        if (oldVal != null) {
            emitReleaseValue(oldVal.operand(), targetType, isWeak, fn);
        }
    }

    void emitStoreZeroManagedSlot(
            String slotPtr,
            SemanticType targetType,
            boolean isWeak,
            boolean unaligned,
            boolean releaseOld,
            FunctionBuilder fn
    ) {
        String llvmType = LlvmTypeMapper.map(targetType);
        String zero = LlvmTypeMapper.zeroValue(targetType);
        if (!needsArc(targetType) || !releaseOld) {
            cg.emitStore(llvmType, zero, slotPtr, unaligned, fn);
            return;
        }
        LlvmValue oldVal = cg.loadSlot(slotPtr, targetType, "arc.old", unaligned, fn);
        cg.emitStore(llvmType, zero, slotPtr, unaligned, fn);
        emitReleaseValue(oldVal.operand(), targetType, isWeak, fn);
    }

    // ==================== Scope Chain, Temporaries & Pattern Slots ====================

    String emitArcMark(FunctionBuilder fn) {
        runtime.requireArcRuntime();
        String mark = fn.nextTemp("arc.mark");
        fn.emit(mark + " = load ptr, ptr @" + LlvmRuntimeEmitter.ARC_TOP_GLOBAL);
        return mark;
    }

    String initFunctionEntryArcMark(FunctionBuilder fn) {
        runtime.requireArcRuntime();
        String mark = fn.nextTemp("arc.fnmark");
        fn.setEntryArcMarkLine(mark + " = load ptr, ptr @" + LlvmRuntimeEmitter.ARC_TOP_GLOBAL);
        return mark;
    }

    void emitArcUnwindTo(String mark, FunctionBuilder fn) {
        if (mark == null || fn.isTerminated()) {
            return;
        }
        runtime.requireArcRuntime();
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_UNWIND_TO_FN + "(ptr " + mark + ")");
    }

    void registerSlotCleanup(String slotPtr, SemanticType type, boolean isWeak, FunctionBuilder fn) {
        if (!needsArc(type)) {
            return;
        }
        runtime.requireArcRuntime();
        String relFn = getSlotReleaseFnOperand(type, isWeak);
        String node = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "arc.node");
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                + "(ptr " + node + ", ptr " + slotPtr + ", ptr " + relFn + ")");
    }

    void registerStackArrayCleanup(String bufPtr, String lenOperand, SemanticType elemType, CodegenContext ctx) {
        if (!needsArc(elemType)) {
            return;
        }
        FunctionBuilder fn = ctx.fn();
        runtime.requireArcRuntime();
        String sliceSlot = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "arc.sarr");
        String relFn = getStackArrayDropFnOperand(elemType);
        String packed = LlvmRuntimeEmitter.packSlice(fn, bufPtr, lenOperand, "arc.sarr.sl");
        if (ctx.hasFunctionArcMark) {
            String node = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "arc.sarr.node");
            fn.emitEntryArcInit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + sliceSlot);
            fn.emitEntryArcInit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                    + "(ptr " + node + ", ptr " + sliceSlot + ", ptr " + relFn + ")");
            // If re-executed in a loop, drop previous iteration's stack-array elements first
            fn.emit("call void " + relFn + "(ptr " + sliceSlot + ")");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + sliceSlot);
        } else {
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + sliceSlot);
            String node = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "arc.sarr.node");
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                    + "(ptr " + node + ", ptr " + sliceSlot + ", ptr " + relFn + ")");
        }
    }

    String getOrCreatePatternBindingSlot(VariableSymbol sym, CodegenContext ctx) {
        String existing = ctx.localAddresses.get(sym);
        if (existing != null) {
            return existing;
        }
        FunctionBuilder fn = ctx.fn();
        String llvmType = LlvmTypeMapper.map(sym.type());
        String slot = fn.emitEntryAlloca(llvmType, cg.sanitizeHint(sym.name()));
        ctx.localAddresses.put(sym, slot);
        if (needsArc(sym.type()) && ctx.hasFunctionArcMark) {
            runtime.requireArcRuntime();
            boolean isWeak = sym.modifiers().contains(TokenType.KW_WEAK);
            String relFn = getSlotReleaseFnOperand(sym.type(), isWeak);
            String node = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "arc.pat");
            fn.emitEntryArcInit("store " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type()) + ", ptr " + slot);
            fn.emitEntryArcInit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                    + "(ptr " + node + ", ptr " + slot + ", ptr " + relFn + ")");
        }
        return slot;
    }

    boolean isTempScopeActiveFor(FunctionBuilder fn) {
        return !activeTempCtxs.isEmpty() && activeTempCtxs.peek().fn() == fn;
    }

    LlvmValue trackOwnedTemp(LlvmValue ownedVal, FunctionBuilder fn) {
        if (ownedVal == null || ownedVal.semanticType() == null
                || !needsArc(ownedVal.semanticType()) || !isTempScopeActiveFor(fn)) {
            return ownedVal;
        }
        runtime.requireArcRuntime();
        String llvmType = LlvmTypeMapper.map(ownedVal.semanticType());
        String tmpSlot = fn.emitEntryAlloca(llvmType, "arc.tmp");
        String tmpNode = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "arc.tnode");
        String relFn = getSlotReleaseFnOperand(ownedVal.semanticType(), false);
        fn.emit("store " + llvmType + " " + ownedVal.operand() + ", ptr " + tmpSlot);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                + "(ptr " + tmpNode + ", ptr " + tmpSlot + ", ptr " + relFn + ")");
        return ownedVal;
    }

    void trackOwnedSlotTemp(String slotPtr, SemanticType type, FunctionBuilder fn) {
        if (!needsArc(type) || !isTempScopeActiveFor(fn)) {
            return;
        }
        registerSlotCleanup(slotPtr, type, false, fn);
    }

    void pushTempContext(CodegenContext ctx) {
        activeTempCtxs.push(ctx);
    }

    void popTempContext() {
        activeTempCtxs.pop();
    }

    private void emitAsyncTempUnwind(String markSlot, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        String saved = fn.nextTemp("async.tm");
        String bodyMark = fn.nextTemp("async.bm");
        String isNull = fn.nextTemp("async.tmn");
        String effMark = fn.nextTemp("async.tmeff");
        fn.emit(saved + " = load ptr, ptr " + markSlot);
        fn.emit(bodyMark + " = load ptr, ptr " + ctx.asyncState.bodyArcMarkSlot());
        fn.emit(isNull + " = icmp eq ptr " + saved + ", null");
        fn.emit(effMark + " = select i1 " + isNull + ", ptr " + bodyMark + ", ptr " + saved);
        emitArcUnwindTo(effMark, fn);
    }

    void runInTempScope(CodegenContext ctx, Runnable body) {
        FunctionBuilder fn = ctx.fn();
        if (ctx.isAsyncPoll()) {
            String markSlot = fn.emitEntryAlloca("ptr", "async.tmark");
            fn.emitEntryArcInit("store ptr null, ptr " + markSlot);
            String mark = emitArcMark(fn);
            fn.emit("store ptr " + mark + ", ptr " + markSlot);
            activeTempCtxs.push(ctx);
            try {
                body.run();
            } finally {
                activeTempCtxs.pop();
            }
            if (!fn.isTerminated()) {
                emitAsyncTempUnwind(markSlot, ctx);
            }
            return;
        }
        String mark = emitArcMark(fn);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(mark));
        activeTempCtxs.push(ctx);
        try {
            body.run();
        } finally {
            activeTempCtxs.pop();
            ctx.popCleanup();
        }
        if (!fn.isTerminated()) {
            emitArcUnwindTo(mark, fn);
        }
    }

    LlvmValue evalInTempScope(CodegenContext ctx, Supplier<LlvmValue> body) {
        FunctionBuilder fn = ctx.fn();
        if (ctx.isAsyncPoll()) {
            String markSlot = fn.emitEntryAlloca("ptr", "async.tmark");
            fn.emitEntryArcInit("store ptr null, ptr " + markSlot);
            String mark = emitArcMark(fn);
            fn.emit("store ptr " + mark + ", ptr " + markSlot);
            activeTempCtxs.push(ctx);
            LlvmValue val;
            try {
                val = body.get();
            } finally {
                activeTempCtxs.pop();
            }
            if (!fn.isTerminated()) {
                emitAsyncTempUnwind(markSlot, ctx);
            }
            return val;
        }
        String mark = emitArcMark(fn);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(mark));
        activeTempCtxs.push(ctx);
        LlvmValue val;
        try {
            val = body.get();
        } finally {
            activeTempCtxs.pop();
            ctx.popCleanup();
        }
        if (!fn.isTerminated()) {
            emitArcUnwindTo(mark, fn);
        }
        return val;
    }

    /**
     * Evaluates {@code body} inside a fresh statement temporary scope, retains the resulting
     * value BEFORE unwinding temporaries, and returns the retained (+1) value to the caller.
     */
    LlvmValue evalInTempScopeAndRetain(
            CodegenContext ctx,
            SemanticType targetType,
            boolean isWeak,
            Supplier<LlvmValue> body
    ) {
        FunctionBuilder fn = ctx.fn();
        if (ctx.isAsyncPoll()) {
            String markSlot = fn.emitEntryAlloca("ptr", "async.tmark");
            fn.emitEntryArcInit("store ptr null, ptr " + markSlot);
            String mark = emitArcMark(fn);
            fn.emit("store ptr " + mark + ", ptr " + markSlot);
            activeTempCtxs.push(ctx);
            LlvmValue val;
            try {
                val = body.get();
            } finally {
                activeTempCtxs.pop();
            }
            if (!fn.isTerminated()) {
                if (needsArc(targetType)) {
                    emitRetainValue(val.operand(), targetType, isWeak, fn);
                }
                emitAsyncTempUnwind(markSlot, ctx);
            }
            return val;
        }
        String mark = emitArcMark(fn);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(mark));
        activeTempCtxs.push(ctx);
        LlvmValue val;
        try {
            val = body.get();
        } finally {
            activeTempCtxs.pop();
            ctx.popCleanup();
        }
        if (!fn.isTerminated()) {
            if (needsArc(targetType)) {
                emitRetainValue(val.operand(), targetType, isWeak, fn);
            }
            emitArcUnwindTo(mark, fn);
        }
        return val;
    }

    void runInBlockScope(CodegenContext ctx, Runnable body) {
        if (ctx.isAsyncPoll()) {
            body.run();
            return;
        }
        FunctionBuilder fn = ctx.fn();
        String mark = emitArcMark(fn);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(mark));
        try {
            body.run();
        } finally {
            ctx.popCleanup();
        }
        if (!fn.isTerminated()) {
            emitArcUnwindTo(mark, fn);
        }
    }
}
