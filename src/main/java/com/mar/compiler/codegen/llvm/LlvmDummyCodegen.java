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

/**
 * Emits LLVM IR for initializer expressions, static/dynamic {@code dummy} literals, destructuring prologues, and {@code dyn_val} boxing/unboxing.
 */
final class LlvmDummyCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmDummyCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    LlvmValue emitInitializerExpression(InitializerExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        Optional<SemanticModel.FixedArrayInitPlan> faPlanOpt = model.getFixedArrayInitPlan(expr);
        if (faPlanOpt.isPresent()) {
            SemanticModel.FixedArrayInitPlan faPlan = faPlanOpt.get();
            FixedArraySemanticType target = faPlan.targetType();
            String arrLlvm = LlvmTypeMapper.map(target);
            String slot = fn.emitEntryAlloca(arrLlvm, "farr.init");
            fn.emit("store " + arrLlvm + " zeroinitializer, ptr " + slot);
            for (int i = 0; i < faPlan.elements().size(); i++) {
                String elemPtr = fn.nextTemp("fi." + i);
                fn.emit(elemPtr + " = getelementptr " + arrLlvm + ", ptr " + slot + ", i32 0, i64 " + i);
                cg.storeInitializedSlot(faPlan.elements().get(i), target.elementType(), elemPtr, false, false, ctx);
            }
            LlvmValue res = cg.loadSlot(slot, target, "farr", fn);
            cg.arcGen.trackOwnedSlotTemp(slot, target, fn);
            return res;
        }
        Optional<SemanticModel.SliceInitPlan> slicePlanOpt = model.getSliceInitPlan(expr);
        if (slicePlanOpt.isPresent()) {
            SemanticModel.SliceInitPlan slicePlan = slicePlanOpt.get();
            SliceSemanticType target = slicePlan.targetType();
            int count = slicePlan.elements().size();
            if (count == 0) {
                String packed = LlvmRuntimeEmitter.packSlice(fn, "null", "0", "slice.init");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, target);
            }
            runtime.requireArcRuntime();
            SemanticType elemType = target.elementType();
            long elemSize = model.layout().sizeOf(elemType).orElseThrow();
            long totalBytes = Math.multiplyExact((long) count, elemSize);
            String elemLlvm = LlvmTypeMapper.map(elemType);
            String dropOp = cg.arcGen.getArrayBufferDropFnOperand(elemType);
            String allocData = fn.nextTemp("sinit.data");
            String sliceAllocFn = cg.arcGen.needsArc(elemType)
                    ? LlvmRuntimeEmitter.ARC_ALLOC_AUX_FN
                    : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_AUX_FN;
            fn.emit(allocData + " = call ptr @" + sliceAllocFn
                    + "(i64 " + totalBytes + ", ptr " + dropOp + ", i64 " + count + ")");
            String packed = LlvmRuntimeEmitter.packSlice(fn, allocData, String.valueOf(count), "slice.init");
            LlvmValue sliceVal = cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, target), fn);
            for (int i = 0; i < count; i++) {
                String elemPtr = fn.nextTemp("si." + i);
                fn.emit(elemPtr + " = getelementptr " + elemLlvm + ", ptr " + allocData + ", i64 " + i);
                cg.storeInitializedSlot(slicePlan.elements().get(i), elemType, elemPtr, false, false, ctx);
            }
            return sliceVal;
        }
        SemanticModel.InitializerPlan plan = model.getInitializerPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing InitializerPlan at " + expr.pos())
        );
        CompositeSemanticType target = plan.targetType();
        if (target.isDummy()) {
            runtime.requireArcRuntime();
            String dropOp = cg.arcGen.getDropFnOperand(target);
            String heapPtr = fn.nextTemp("dinit." + cg.sanitizeHint(target.name()));
            fn.emit(heapPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                    + "(i64 " + target.sizeBytes() + ", ptr " + dropOp + ")");
            cg.ooMeta.ensureVtableDeclared(target);
            fn.emit("store ptr @" + NameMangler.mangleVtable(target) + ", ptr " + heapPtr);
            LlvmValue dVal = cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", heapPtr, target), fn);
            cg.emitDummyFieldInitChain(target, heapPtr, fn);
            for (var entry : plan.fieldValues().entrySet()) {
                FieldSymbol field = entry.getKey();
                Expression valExpr = entry.getValue();
                String fieldPtr = cg.emitFieldPtr(heapPtr, target, field, fn);
                storeStaticDummyField(valExpr, field, fieldPtr, target, ctx);
            }
            return dVal;
        }
        String llvmType = target.llvmTypeName();
        String slot = fn.emitEntryAlloca(llvmType, "init." + cg.sanitizeHint(target.name()));
        fn.emit("store " + llvmType + " zeroinitializer, ptr " + slot);
        if (target.hasInstanceFieldInitializers()) {
            cg.emitFieldInitializerCall(target, slot, fn);
        }
        for (var entry : plan.fieldValues().entrySet()) {
            FieldSymbol field = entry.getKey();
            Expression valExpr = entry.getValue();
            String fieldPtr = cg.emitFieldPtr(slot, target, field, fn);
            cg.storeInitializedSlot(valExpr, field.type(), fieldPtr, target.isPacked(), field.modifiers().contains(TokenType.KW_WEAK), ctx);
        }
        LlvmValue res = cg.loadSlot(slot, target, target.name(), fn);
        cg.arcGen.trackOwnedSlotTemp(slot, target, fn);
        return res;
    }

    LlvmValue emitNewBraceExpression(NewBraceExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireArcRuntime();
        CompositeSemanticType target = model.getNewBraceTarget(expr).orElseThrow(
                () -> new IllegalStateException("Missing new-brace target at " + expr.pos())
        );
        LlvmValue initVal = cg.eval(expr.initializer(), ctx);
        String dropOp = cg.arcGen.getDropFnOperand(target);
        String heapPtr = fn.nextTemp("new.pod");
        fn.emit(heapPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                + "(i64 " + target.sizeBytes() + ", ptr " + dropOp + ")");
        cg.arcGen.emitRetainValue(initVal, fn);
        fn.emit("store " + initVal.typed() + ", ptr " + heapPtr);
        return cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", heapPtr, new ManagedRefSemanticType(target)), fn);
    }

    private void storeStaticDummyField(
            Expression valExpr,
            FieldSymbol field,
            String fieldPtr,
            CompositeSemanticType owner,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        boolean isWeak = field.modifiers().contains(TokenType.KW_WEAK);
        boolean releaseOld = cg.hasAnyFieldInitializersInHierarchy(owner);
        if (model.isZeroInitialized(valExpr)) {
            cg.arcGen.emitStoreZeroManagedSlot(fieldPtr, field.type(), isWeak, owner.isPacked(), releaseOld, fn);
        } else {
            LlvmValue val = cg.opGen.convertValue(cg.eval(valExpr, ctx), field.type(), fn);
            cg.arcGen.emitStoreManagedSlot(fieldPtr, field.type(), val, isWeak, owner.isPacked(), releaseOld, fn);
        }
    }

    void emitStaticDummyCloneFunction(CompositeSemanticType owner) {
        runtime.requireArcRuntime();
        runtime.requireExceptionRuntime();
        runtime.declareMemcpy();
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        boolean isLinkonce = cg.isLinkonceType(owner) && !isPrivate;
        String mangled = NameMangler.mangleDummyCloneFunction(owner);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", mangled, "ptr %src", isPrivate, isLinkonce, false)
        );
        String isNull = fn.nextTemp("isn");
        String nullLbl = fn.nextLabel("sdcln.null");
        String copyLbl = fn.nextLabel("sdcln.copy");
        fn.emit(isNull + " = icmp eq ptr %src, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + copyLbl);

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot clone null dummy", fn);

        fn.startBlock(copyLbl);
        String dropOp = cg.arcGen.getDropFnOperand(owner);
        String dst = fn.nextTemp("dst");
        fn.emit(dst + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                + "(i64 " + owner.sizeBytes() + ", ptr " + dropOp + ")");
        fn.emit("call ptr @memcpy(ptr " + dst + ", ptr %src, i64 " + owner.sizeBytes() + ")");
        for (FieldSymbol field : owner.allInstanceFields()) {
            if (!cg.arcGen.needsArc(field.type())) {
                continue;
            }
            String fp = cg.emitFieldPtr(dst, owner, field, fn);
            LlvmValue fv = cg.loadSlot(fp, field.type(), "cln." + field.name(), owner.isPacked(), fn);
            cg.arcGen.emitRetainValue(fv.operand(), field.type(), field.modifiers().contains(TokenType.KW_WEAK), fn);
        }
        fn.emitTerminator("ret ptr " + dst);
        module.addFunction(fn);
    }

    void ensureStaticDummyCloneDeclared(CompositeSemanticType owner) {
        if (cg.isDefinedInThisModule(owner)) {
            return;
        }
        String fnName = NameMangler.mangleDummyCloneFunction(owner);
        module.declareExtern(fnName, "declare ptr @" + fnName + "(ptr)");
    }

    LlvmValue emitDummyLiteralExpression(DummyLiteralExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticModel.DummyLiteralPlan plan = model.getDummyLiteralPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing DummyLiteralPlan at " + expr.pos())
        );
        SemanticType targetType = plan.targetType();

        // 1. Static dummy literal (always heap-allocated via ARC, with vtable at slot 0)
        if (targetType instanceof CompositeSemanticType comp && comp.isDummy()) {
            runtime.requireArcRuntime();
            String dropOp = cg.arcGen.getDropFnOperand(comp);
            String heapPtr = fn.nextTemp("dinit." + cg.sanitizeHint(comp.name()));
            fn.emit(heapPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                    + "(i64 " + comp.sizeBytes() + ", ptr " + dropOp + ")");
            cg.ooMeta.ensureVtableDeclared(comp);
            fn.emit("store ptr @" + NameMangler.mangleVtable(comp) + ", ptr " + heapPtr);
            LlvmValue dVal = cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", heapPtr, comp), fn);
            cg.emitDummyFieldInitChain(comp, heapPtr, fn);
            for (SemanticModel.DummyLiteralPlan.DummyFieldPlan fp : plan.fields()) {
                if (fp.staticField() != null && fp.value() != null) {
                    String fPtr = cg.emitFieldPtr(heapPtr, comp, fp.staticField(), fn);
                    storeStaticDummyField(fp.value(), fp.staticField(), fPtr, comp, ctx);
                }
            }
            return dVal;
        }

        // 2. Structural dummy literal
        if (targetType instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            String slot = fn.emitEntryAlloca(sdLlvm, "sdinit");
            fn.emit("store " + sdLlvm + " zeroinitializer, ptr " + slot);
            Map<String, SemanticModel.DummyLiteralPlan.DummyFieldPlan> byName = new LinkedHashMap<>();
            for (var fp : plan.fields()) {
                byName.put(fp.name(), fp);
            }
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec spec = sd.fields().get(i);
                var fp = byName.get(spec.name());
                if (fp != null && fp.value() != null) {
                    String fPtr = fn.nextTemp("sdf." + cg.sanitizeHint(spec.name()));
                    fn.emit(fPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                    cg.storeInitializedSlot(fp.value(), spec.type(), fPtr, false, ctx);
                }
            }
            LlvmValue sdRes = cg.loadSlot(slot, sd, "sd", fn);
            cg.arcGen.trackOwnedSlotTemp(slot, sd, fn);
            return sdRes;
        }

        // 3. Dynamic dummy literal
        runtime.requireDummyRuntime();
        String d = fn.nextTemp("dnew");
        fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
        LlvmValue dVal = cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", d, DummySemanticType.INSTANCE), fn);
        for (SemanticModel.DummyLiteralPlan.DummyFieldPlan fp : plan.fields()) {
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(fp.name()), fn);
            LlvmValue boxed;
            if (fp.value() == null) {
                LlvmValue zeroVal = new LlvmValue(LlvmTypeMapper.map(fp.fieldType()), LlvmTypeMapper.zeroValue(fp.fieldType()), fp.fieldType());
                boxed = emitBoxDynamicValue(zeroVal, fp.fieldType(), fn);
            } else if (model.isZeroInitialized(fp.value())) {
                LlvmValue zeroVal = new LlvmValue(LlvmTypeMapper.map(fp.fieldType()), LlvmTypeMapper.zeroValue(fp.fieldType()), fp.fieldType());
                boxed = emitBoxDynamicValue(zeroVal, fp.fieldType(), fn);
            } else {
                LlvmValue rawVal = cg.eval(fp.value(), ctx);
                LlvmValue typedVal = cg.opGen.convertValue(rawVal, fp.fieldType(), fn);
                boxed = emitBoxDynamicValue(typedVal, fp.fieldType(), fn);
            }
            fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_FORCE_SET_FN + "(ptr " + d + ", " + keyStr.typed() + ", " + boxed.typed() + ")");
        }
        return dVal;
    }

    void emitDestructurePrologue(
            SemanticModel.DestructureBinding binding,
            String paramArgOperand,
            String paramSlotPtr,
            Map<VariableSymbol, String> locals,
            FunctionBuilder fn
    ) {
        SemanticType paramType = binding.paramType();
        if (paramType instanceof CompositeSemanticType comp && (comp.isDummy() || comp.isStruct())) {
            String basePtr = comp.isDummy() ? paramArgOperand : paramSlotPtr;
            for (var fb : binding.fields()) {
                String locLlvm = LlvmTypeMapper.map(fb.fieldType());
                String locSlot = fn.emitEntryAlloca(locLlvm, cg.sanitizeHint(fb.fieldName()));
                locals.put(fb.localSymbol(), locSlot);
                String fPtr = cg.emitFieldPtr(basePtr, comp, fb.staticField(), fn);
                boolean srcWeak = fb.staticField().modifiers().contains(TokenType.KW_WEAK);
                boolean dstWeak = fb.localSymbol().modifiers().contains(TokenType.KW_WEAK);
                LlvmValue loaded = cg.arcGen.emitLoadSlot(fPtr, fb.staticField().type(), fb.fieldName(), comp.isPacked(), srcWeak, false, fn);
                LlvmValue conv = cg.opGen.convertValue(loaded, fb.fieldType(), fn);
                if (!srcWeak || dstWeak || !fb.staticField().type().equals(fb.fieldType())) {
                    cg.arcGen.emitRetainValue(conv.operand(), fb.fieldType(), dstWeak, fn);
                }
                fn.emit("store " + locLlvm + " " + conv.operand() + ", ptr " + locSlot);
                if (srcWeak && (dstWeak || !fb.staticField().type().equals(fb.fieldType()))) {
                    cg.arcGen.emitReleaseValue(loaded, fn);
                }
                cg.arcGen.registerSlotCleanup(locSlot, fb.fieldType(), dstWeak, fn);
            }
            return;
        }
        if (paramType instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            for (int i = 0; i < binding.fields().size(); i++) {
                var fb = binding.fields().get(i);
                String locLlvm = LlvmTypeMapper.map(fb.fieldType());
                String locSlot = fn.emitEntryAlloca(locLlvm, cg.sanitizeHint(fb.fieldName()));
                locals.put(fb.localSymbol(), locSlot);
                String extracted = fn.nextTemp("ds." + cg.sanitizeHint(fb.fieldName()));
                fn.emit(extracted + " = extractvalue " + sdLlvm + " " + paramArgOperand + ", " + i);
                cg.arcGen.emitRetainValue(extracted, fb.fieldType(), false, fn);
                fn.emit("store " + locLlvm + " " + extracted + ", ptr " + locSlot);
                cg.arcGen.registerSlotCleanup(locSlot, fb.fieldType(), fb.localSymbol().modifiers().contains(TokenType.KW_WEAK), fn);
            }
            return;
        }
        // Dynamic dummy (dummy { ... } or untyped { x, y })
        runtime.requireDummyRuntime();
        for (var fb : binding.fields()) {
            String locLlvm = LlvmTypeMapper.map(fb.fieldType());
            String locSlot = fn.emitEntryAlloca(locLlvm, cg.sanitizeHint(fb.fieldName()));
            locals.put(fb.localSymbol(), locSlot);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(fb.fieldName()), fn);
            String rawDyn = fn.nextTemp("dd." + cg.sanitizeHint(fb.fieldName()));
            fn.emit(rawDyn + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + paramArgOperand + ", " + keyStr.typed() + ")");
            LlvmValue dynVal = new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, rawDyn, DynamicValueType.INSTANCE);
            if (fb.fieldType() == DynamicValueType.INSTANCE) {
                fn.emit("store " + locLlvm + " " + dynVal.operand() + ", ptr " + locSlot);
            } else {
                LlvmValue finalVal = emitUnboxDynamicValue(dynVal, fb.fieldType(), false, fn);
                cg.arcGen.emitRetainValue(finalVal, fn);
                fn.emit("store " + locLlvm + " " + finalVal.operand() + ", ptr " + locSlot);
                cg.arcGen.emitReleaseValue(dynVal, fn);
            }
            cg.arcGen.registerSlotCleanup(locSlot, fb.fieldType(), fb.localSymbol().modifiers().contains(TokenType.KW_WEAK), fn);
        }
    }

    LlvmValue emitDynamicDummyFieldAssignment(
            AssignmentExpression expr,
            MemberAccessExpression mem,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireDummyRuntime();
        ResolvedMember member = model.getResolvedMember(mem).orElseThrow();
        LlvmValue obj = cg.eval(mem.object(), ctx);
        LlvmValue recv = obj.semanticType() == DynamicValueType.INSTANCE
                ? emitUnboxDynValToNonNullDummy(obj, fn)
                : cg.builtInGen.autoDerefIfNeeded(obj, member, fn);
        LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(member.name()), fn);
        LlvmValue rhs = cg.eval(expr.value(), ctx);
        LlvmValue boxed = emitBoxDynamicValue(rhs, rhs.semanticType(), fn);
        String changed = fn.nextTemp("dset.ch");
        fn.emit(changed + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                + "(ptr " + recv.operand() + ", " + keyStr.typed() + ", " + boxed.typed() + ", i1 true)");
        return boxed;
    }

    LlvmValue emitDynamicDummyFieldCall(
            LlvmValue calleeDynVal,
            FunctionSemanticType callSig,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        runtime.declareDummyTypes();
        String tag = fn.nextTemp("dfc.tag");
        String lo = fn.nextTemp("dfc.lo");
        String hi = fn.nextTemp("dfc.hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 3");

        String rawFnLbl = fn.nextLabel("dfc.raw");
        String delLbl = fn.nextLabel("dfc.del");
        String nullTrapLbl = fn.nextLabel("dfc.null");
        String castTrapLbl = fn.nextLabel("dfc.cast");
        String doneLbl = fn.nextLabel("dfc.done");
        fn.emitTerminator("switch i32 " + tag + ", label %" + castTrapLbl
                + " [ i32 0, label %" + nullTrapLbl + " i32 8, label %" + rawFnLbl + " i32 9, label %" + delLbl + " ]");

        SemanticType retType = callSig.returnType();
        String retLlvm = LlvmTypeMapper.map(retType);
        String resSlot = retType.isVoid() ? null : fn.emitEntryAlloca(retLlvm, "dfc.res");

        // Raw function pointer (tag 8)
        fn.startBlock(rawFnLbl);
        String rawPtr = fn.nextTemp("dfc.rp");
        String rpNull = fn.nextTemp("dfc.rpn");
        String rawCallLbl = fn.nextLabel("dfc.rcall");
        fn.emit(rawPtr + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(rpNull + " = icmp eq ptr " + rawPtr + ", null");
        fn.emitTerminator("br i1 " + rpNull + ", label %" + nullTrapLbl + ", label %" + rawCallLbl);

        fn.startBlock(rawCallLbl);
        LlvmValue rawRes = cg.emitIndirectPointerCall(rawPtr, retType, args, "dfcr", fn);
        if (resSlot != null) {
            fn.emit("store " + retLlvm + " " + rawRes.operand() + ", ptr " + resSlot);
        }
        fn.emitTerminator("br label %" + doneLbl);

        // Managed delegate (tag 9)
        fn.startBlock(delLbl);
        String dFnPtr = fn.nextTemp("dfc.dp");
        String dEnvPtr = fn.nextTemp("dfc.ep");
        String dpNull = fn.nextTemp("dfc.dpn");
        String delCallLbl = fn.nextLabel("dfc.dcall");
        fn.emit(dFnPtr + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(dEnvPtr + " = inttoptr i64 " + hi + " to ptr");
        fn.emit(dpNull + " = icmp eq ptr " + dFnPtr + ", null");
        fn.emitTerminator("br i1 " + dpNull + ", label %" + nullTrapLbl + ", label %" + delCallLbl);

        fn.startBlock(delCallLbl);
        List<LlvmValue> delArgs = new ArrayList<>(1 + args.size());
        delArgs.add(new LlvmValue("ptr", dEnvPtr, TypeCompatibility.VOID_POINTER_TYPE));
        delArgs.addAll(args);
        LlvmValue delRes = cg.emitIndirectPointerCall(dFnPtr, retType, delArgs, "dfcd", fn);
        if (resSlot != null) {
            fn.emit("store " + retLlvm + " " + delRes.operand() + ", ptr " + resSlot);
        }
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(nullTrapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot invoke null or missing dynamic field", fn);

        fn.startBlock(castTrapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Dynamic field is not callable", fn);

        fn.startBlock(doneLbl);
        return resSlot == null ? LlvmValue.VOID : cg.loadSlot(resSlot, retType, "dfc.val", fn);
    }

    void emitStaticDummyDescriptor(CompositeSemanticType owner) {
        runtime.declareDummyTypes();
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        boolean isLinkonce = cg.isLinkonceType(owner);
        List<FieldSymbol> fields = owner.allInstanceFields();

        String metaRaw = NameMangler.mangleDummyMetaArray(owner);
        String namesRaw = NameMangler.mangleDummyNamesArray(owner);
        String descRaw = NameMangler.mangleDummyDesc(owner);

        String cloneFnOperand = "@" + NameMangler.mangleDummyCloneFunction(owner);
        if (fields.isEmpty()) {
            cg.addGlobalDef(descRaw, isLinkonce, isPrivate,
                    "constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " { i64 0, ptr null, ptr null, ptr " + cloneFnOperand + " }");
            return;
        }

        List<String> metaEntries = new ArrayList<>(fields.size());
        List<String> nameEntries = new ArrayList<>(fields.size());
        for (FieldSymbol f : fields) {
            StringGlobal fNameStr = module.internString(f.name());
            StringGlobal fTypeStr = module.internString(f.type().displayName());
            int staticTag = staticDummyFieldTag(f.type());
            String nameSliceLit = LlvmTypeMapper.SLICE_LLVM_TYPE + " { ptr " + fNameStr.globalName()
                    + ", i64 " + fNameStr.utf8ByteLength() + " }";
            nameEntries.add(nameSliceLit);
            String tiOperand = "null";
            if (f.type() instanceof CompositeSemanticType fc && (fc.isClass() || fc.isDummy())) {
                cg.ooMeta.ensureTypeInfoDeclared(fc);
                tiOperand = "@" + NameMangler.mangleTypeInfo(fc);
            } else if (f.type() instanceof DummySemanticType) {
                runtime.requireDummyTypeInfo();
                tiOperand = "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
            } else if (f.type() instanceof SliceSemanticType(SemanticType sliceElem)) {
                tiOperand = ensureDynSliceDescriptor(sliceElem);
            }
            long fSize = model.layout().sizeOf(f.type()).orElse(8L);
            metaEntries.add(LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + " { "
                    + nameSliceLit + ", ptr " + fTypeStr.globalName()
                    + ", i64 " + f.byteOffset()
                    + ", i32 " + staticTag
                    + ", ptr " + tiOperand
                    + ", i64 " + fSize + " }");
        }

        cg.addGlobalDef(metaRaw, isLinkonce, isPrivate,
                "constant [" + fields.size() + " x " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + "] [ "
                        + String.join(", ", metaEntries) + " ]");
        cg.addGlobalDef(namesRaw, isLinkonce, isPrivate,
                "constant [" + fields.size() + " x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "] [ "
                        + String.join(", ", nameEntries) + " ]");
        cg.addGlobalDef(descRaw, isLinkonce, isPrivate,
                "constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " { i64 " + fields.size()
                        + ", ptr @" + metaRaw + ", ptr @" + namesRaw + ", ptr " + cloneFnOperand + " }");
    }

    void ensureStaticDummyDescriptorDeclared(CompositeSemanticType owner) {
        runtime.declareDummyTypes();
        if (cg.isDefinedInThisModule(owner)) {
            return;
        }
        String descName = "@" + NameMangler.mangleDummyDesc(owner);
        module.declareExtern(descName, descName + " = external constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE);
        List<FieldSymbol> allFields = owner.allInstanceFields();
        if (!allFields.isEmpty()) {
            String namesName = "@" + NameMangler.mangleDummyNamesArray(owner);
            module.declareExtern(namesName, namesName + " = external constant ["
                    + allFields.size() + " x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "]");
        }
    }

    private static int staticDummyFieldTag(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BYTE -> 101;
                case SHORT -> 102;
                case INT -> 103;
                case LONG -> 104;
                case CENT -> 105;
                case UBYTE -> 201;
                case USHORT -> 202;
                case UINT -> 203;
                case ULONG -> 204;
                case UCENT -> 205;
                case HALF -> 301;
                case FLOAT -> 303;
                case DOUBLE -> 304;
                case DECIMAL -> 305;
                case BOOLEAN -> 5;
                case CHAR -> 6;
                case VOID -> 0;
            };
            case StringSemanticType _ -> 7;
            case QualifiedSemanticType q -> staticDummyFieldTag(q.innerType());
            case OptionalSemanticType _ -> 10;
            case PointerSemanticType _, FunctionSemanticType _, DummySemanticType _, ObjectSemanticType _, TypeSemanticType _ -> 8;
            case ManagedRefSemanticType r -> r.target() instanceof FunctionSemanticType ? 9 : 8;
            case SliceSemanticType _ -> 11;
            case SliceViewSemanticType _, FixedArraySemanticType _, RectangularArraySemanticType _ -> 10;
            case CompositeSemanticType c -> switch (c.kind()) {
                case CLASS, DUMMY -> 8;
                case INTERFACE -> 9;
                case ENUM -> staticDummyFieldTag(c.enumBackingType());
                default -> 10;
            };
            default -> 0;
        };
    }

    LlvmValue emitPromoteStaticDummyToDynamic(LlvmValue val, CompositeSemanticType sc, FunctionBuilder fn) {
        runtime.requireDummyRuntime();
        String d = fn.nextTemp("dprom");
        fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
        for (FieldSymbol field : sc.instanceFields()) {
            String fLlvm = LlvmTypeMapper.map(field.type());
            String fv = fn.nextTemp("dpf");
            fn.emit(fv + " = extractvalue " + sc.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
            LlvmValue boxed = emitBoxDynamicValue(new LlvmValue(fLlvm, fv, field.type()), field.type(), fn);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(field.name()), fn);
            fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_FORCE_SET_FN + "(ptr " + d + ", " + keyStr.typed() + ", " + boxed.typed() + ")");
        }
        return cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", d, DummySemanticType.INSTANCE), fn);
    }

    LlvmValue emitConvertToStructuralDummy(LlvmValue val, StructuralDummyType sd, FunctionBuilder fn) {
        String sdLlvm = LlvmTypeMapper.map(sd);
        String slot = fn.emitEntryAlloca(sdLlvm, "sdconv");
        fn.emit("store " + sdLlvm + " zeroinitializer, ptr " + slot);

        if (val.semanticType() instanceof CompositeSemanticType sc && (sc.isDummy() || sc.isStruct())) {
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec req = sd.fields().get(i);
                FieldSymbol srcField = sc.resolveFieldInHierarchy(req.name()).orElseThrow();
                LlvmValue loadedField;
                if (sc.isDummy()) {
                    String fp = cg.emitFieldPtr(val.operand(), sc, srcField, fn);
                    loadedField = cg.arcGen.emitLoadSlot(
                            fp, srcField.type(), req.name(), sc.isPacked(),
                            srcField.modifiers().contains(TokenType.KW_WEAK), true, fn
                    );
                } else {
                    String srcLlvm = LlvmTypeMapper.map(srcField.type());
                    String fv = fn.nextTemp("sdc.f");
                    fn.emit(fv + " = extractvalue " + sc.llvmTypeName() + " " + val.operand() + ", " + srcField.fieldIndex());
                    loadedField = new LlvmValue(srcLlvm, fv, srcField.type());
                }
                LlvmValue conv = cg.opGen.convertValue(loadedField, req.type(), fn);
                cg.arcGen.emitRetainValue(conv, fn);
                String dstPtr = fn.nextTemp("sdc.p");
                fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                fn.emit("store " + conv.typed() + ", ptr " + dstPtr);
            }
            LlvmValue sdRes = cg.loadSlot(slot, sd, "sd", fn);
            cg.arcGen.trackOwnedSlotTemp(slot, sd, fn);
            return sdRes;
        }

        if (val.semanticType() instanceof StructuralDummyType srcSd) {
            String srcLlvm = LlvmTypeMapper.map(srcSd);
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec req = sd.fields().get(i);
                int srcIdx = -1;
                SemanticType srcFieldType = null;
                for (int j = 0; j < srcSd.fields().size(); j++) {
                    if (srcSd.fields().get(j).name().equals(req.name())) {
                        srcIdx = j;
                        srcFieldType = srcSd.fields().get(j).type();
                        break;
                    }
                }
                String fv = fn.nextTemp("sdc.f");
                fn.emit(fv + " = extractvalue " + srcLlvm + " " + val.operand() + ", " + srcIdx);
                LlvmValue conv = cg.opGen.convertValue(new LlvmValue(LlvmTypeMapper.map(srcFieldType), fv, srcFieldType), req.type(), fn);
                String dstPtr = fn.nextTemp("sdc.p");
                fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                fn.emit("store " + conv.typed() + ", ptr " + dstPtr);
            }
            return cg.loadSlot(slot, sd, "sd", fn);
        }

        // Dynamic dummy -> StructuralDummyType (runtime checked per field)
        runtime.requireDummyRuntime();
        for (int i = 0; i < sd.fields().size(); i++) {
            StructuralDummyType.FieldSpec req = sd.fields().get(i);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(req.name()), fn);
            String raw = fn.nextTemp("sdd.g");
            fn.emit(raw + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + val.operand() + ", " + keyStr.typed() + ")");
            LlvmValue dynRaw = new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, raw, DynamicValueType.INSTANCE);
            LlvmValue unboxed = emitUnboxDynamicValue(dynRaw, req.type(), false, fn);
            cg.arcGen.emitRetainValue(unboxed, fn);
            String dstPtr = fn.nextTemp("sdd.p");
            fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
            fn.emit("store " + unboxed.typed() + ", ptr " + dstPtr);
            cg.arcGen.emitReleaseValue(dynRaw, fn);
        }
        LlvmValue sdRes = cg.loadSlot(slot, sd, "sd", fn);
        cg.arcGen.trackOwnedSlotTemp(slot, sd, fn);
        return sdRes;
    }

    LlvmValue emitBoxDynamicValue(LlvmValue val, SemanticType type, FunctionBuilder fn) {
        runtime.declareDummyTypes();
        if (type == DynamicValueType.INSTANCE) {
            return val;
        }
        if (type == NullType.INSTANCE) {
            StringGlobal nul = module.internString("null");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, packDynValIr(fn, 0, nul.globalName(), "0", "0"), DynamicValueType.INSTANCE);
        }
        StringGlobal typeName = module.internString(type.displayName());
        if (type instanceof PrimitiveType p) {
            if (p.isInteger()) {
                boolean signed = p.isSignedInteger();
                String v128 = val.operand();
                if (LlvmTypeMapper.intBitWidth(p) < 128) {
                    v128 = fn.nextTemp("b128");
                    fn.emit(v128 + " = " + (signed ? "sext " : "zext ") + val.typed() + " to i128");
                }
                String lo = fn.nextTemp("blo"), hi128 = fn.nextTemp("bhi128"), hi = fn.nextTemp("bhi");
                fn.emit(lo + " = trunc i128 " + v128 + " to i64");
                fn.emit(hi128 + " = lshr i128 " + v128 + ", 64");
                fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, signed ? 1 : 2, typeName.globalName(), lo, hi), DynamicValueType.INSTANCE);
            }
            if (p == PrimitiveType.DECIMAL) {
                String b128 = fn.nextTemp("bq128"), lo = fn.nextTemp("bqlo"), hi128 = fn.nextTemp("bqhi128"), hi = fn.nextTemp("bqhi");
                fn.emit(b128 + " = bitcast fp128 " + val.operand() + " to i128");
                fn.emit(lo + " = trunc i128 " + b128 + " to i64");
                fn.emit(hi128 + " = lshr i128 " + b128 + ", 64");
                fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 4, typeName.globalName(), lo, hi), DynamicValueType.INSTANCE);
            }
            if (p.isFloating()) {
                LlvmValue d = cg.opGen.convertValue(val, PrimitiveType.DOUBLE, fn);
                String bits = fn.nextTemp("bfb");
                fn.emit(bits + " = bitcast double " + d.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 3, typeName.globalName(), bits, "0"), DynamicValueType.INSTANCE);
            }
            if (p.isBoolean()) {
                String lo = fn.nextTemp("bbool");
                fn.emit(lo + " = zext i1 " + val.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 5, typeName.globalName(), lo, "0"), DynamicValueType.INSTANCE);
            }
            if (p.isChar()) {
                String lo = fn.nextTemp("bchr");
                fn.emit(lo + " = zext i32 " + val.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 6, typeName.globalName(), lo, "0"), DynamicValueType.INSTANCE);
            }
        }
        if (type == StringSemanticType.INSTANCE) {
            String sp = fn.nextTemp("bsp"), sl = fn.nextTemp("bsl"), spi = fn.nextTemp("bspi");
            fn.emit(sp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(sl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(spi + " = ptrtoint ptr " + sp + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 7, typeName.globalName(), spi, sl), DynamicValueType.INSTANCE);
        }
        if ("ptr".equals(val.llvmType())) {
            String pi = fn.nextTemp("bpi");
            fn.emit(pi + " = ptrtoint ptr " + val.operand() + " to i64");
            String tiOperand = "null";
            if (type instanceof CompositeSemanticType cls && (cls.isClass() || cls.isDummy())) {
                cg.ooMeta.ensureTypeInfoDeclared(cls);
                tiOperand = "@" + NameMangler.mangleTypeInfo(cls);
            } else if (type instanceof DummySemanticType) {
                runtime.requireDummyTypeInfo();
                tiOperand = "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
            } else if (type == ObjectSemanticType.INSTANCE) {
                String isNull = fn.nextTemp("bonull");
                String loadTiLbl = fn.nextLabel("bo.ti");
                String doneTiLbl = fn.nextLabel("bo.done");
                String startBlk = fn.currentBlock();
                fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneTiLbl + ", label %" + loadTiLbl);
                fn.startBlock(loadTiLbl);
                String bvt = fn.nextTemp("bvt"), bti = fn.nextTemp("bti");
                fn.emit(bvt + " = load ptr, ptr " + val.operand());
                fn.emit(bti + " = load ptr, ptr " + bvt);
                fn.emitTerminator("br label %" + doneTiLbl);
                fn.startBlock(doneTiLbl);
                tiOperand = fn.nextTemp("boti");
                fn.emit(tiOperand + " = phi ptr [ null, %" + startBlk + " ], [ " + bti + ", %" + loadTiLbl + " ]");
            }
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 8, typeName.globalName(), pi, "0", tiOperand), DynamicValueType.INSTANCE);
        }
        if (type instanceof SliceSemanticType(SemanticType sliceElem) && LlvmTypeMapper.SLICE_LLVM_TYPE.equals(val.llvmType())) {
            String p = fn.nextTemp("bfp"), l = fn.nextTemp("bfl"), pi = fn.nextTemp("bfpi");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(l + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            String descPtr = ensureDynSliceDescriptor(sliceElem);
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 11, typeName.globalName(), pi, l, descPtr), DynamicValueType.INSTANCE);
        }
        if (LlvmTypeMapper.SLICE_LLVM_TYPE.equals(val.llvmType())) {
            String p = fn.nextTemp("bfp"), l = fn.nextTemp("bfl"), pi = fn.nextTemp("bfpi");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(l + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 9, typeName.globalName(), pi, l), DynamicValueType.INSTANCE);
        }
        if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(val.llvmType())) {
            String p0 = fn.nextTemp("bp0"), p1 = fn.nextTemp("bp1"), i0 = fn.nextTemp("bi0"), i1 = fn.nextTemp("bi1");
            fn.emit(p0 + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(p1 + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(i0 + " = ptrtoint ptr " + p0 + " to i64");
            fn.emit(i1 + " = ptrtoint ptr " + p1 + " to i64");
            String tiOperand = "null";
            if (type instanceof CompositeSemanticType ic && ic.isInterface()) {
                cg.ooMeta.ensureTypeInfoDeclared(ic);
                String itNull = fn.nextTemp("bitn");
                String loadTiLbl = fn.nextLabel("bi.ti");
                String doneTiLbl = fn.nextLabel("bi.done");
                String startBlk = fn.currentBlock();
                fn.emit(itNull + " = icmp eq ptr " + p1 + ", null");
                fn.emitTerminator("br i1 " + itNull + ", label %" + doneTiLbl + ", label %" + loadTiLbl);
                fn.startBlock(loadTiLbl);
                String loadedTi = fn.nextTemp("blti");
                fn.emit(loadedTi + " = load ptr, ptr " + p1);
                fn.emitTerminator("br label %" + doneTiLbl);
                fn.startBlock(doneTiLbl);
                tiOperand = fn.nextTemp("biti");
                fn.emit(tiOperand + " = phi ptr [ @" + NameMangler.mangleTypeInfo(ic) + ", %" + startBlk
                        + " ], [ " + loadedTi + ", %" + loadTiLbl + " ]");
            }
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 9, typeName.globalName(), i0, i1, tiOperand), DynamicValueType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp && comp.isEnum()) {
            return emitBoxDynamicValue(new LlvmValue(val.llvmType(), val.operand(), comp.enumBackingType()), comp.enumBackingType(), fn);
        }
        // Box arbitrary value composite (struct/union/static dummy) on ARC heap
        runtime.requireArcRuntime();
        long sz = model.layout().sizeOf(type).orElse(8L);
        String dropOp = cg.arcGen.needsArc(type) ? cg.arcGen.getSlotReleaseFnOperand(type, false) : "null";
        String heapPtr = fn.nextTemp("bcomp");
        String pi = fn.nextTemp("bcpi");
        fn.emit(heapPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN + "(i64 " + sz + ", ptr " + dropOp + ")");
        cg.arcGen.emitRetainValue(val, fn);
        fn.emit("store " + val.typed() + ", ptr " + heapPtr);
        cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", heapPtr, ObjectSemanticType.INSTANCE), fn);
        fn.emit(pi + " = ptrtoint ptr " + heapPtr + " to i64");
        return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                packDynValIr(fn, 10, typeName.globalName(), pi, Long.toString(sz)), DynamicValueType.INSTANCE);
    }

    private static String packDynValIr(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi) {
        return packDynValIr(fn, tag, typeNamePtr, lo, hi, "null");
    }

    private static String packDynValIr(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi, String typeInfoPtr) {
        String d0 = fn.nextTemp("dv0"), d1 = fn.nextTemp("dv1"), d2 = fn.nextTemp("dv2"), d3 = fn.nextTemp("dv3"), d4 = fn.nextTemp("dv");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " undef, i32 " + tag + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d0 + ", ptr " + typeNamePtr + ", 1");
        fn.emit(d2 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d1 + ", i64 " + lo + ", 2");
        fn.emit(d3 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d2 + ", i64 " + hi + ", 3");
        fn.emit(d4 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d3 + ", ptr " + typeInfoPtr + ", 4");
        return d4;
    }

    LlvmValue emitUnboxDynamicValue(LlvmValue dynVal, SemanticType targetType, boolean explicitCast, FunctionBuilder fn) {
        runtime.declareDummyTypes();
        if (targetType == DynamicValueType.INSTANCE) {
            return dynVal;
        }
        String dstLlvm = LlvmTypeMapper.map(targetType);
        String resSlot = fn.emitEntryAlloca(dstLlvm, "ubx");

        String tag = fn.nextTemp("utag");
        String tn = fn.nextTemp("utn");
        String lo = fn.nextTemp("ulo");
        String hi = fn.nextTemp("uhi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 0");
        fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 1");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 3");

        String missingLbl = fn.nextLabel("ubx.miss");
        String presentLbl = fn.nextLabel("ubx.pres");
        String trapLbl = fn.nextLabel("ubx.trap");
        String doneLbl = fn.nextLabel("ubx.done");

        String isMiss = fn.nextTemp("umiss");
        fn.emit(isMiss + " = icmp eq i32 " + tag + ", 0");
        fn.emitTerminator("br i1 " + isMiss + ", label %" + missingLbl + ", label %" + presentLbl);

        // Missing / null handling: explicit cast or nullable target -> zero value; strict non-nullable -> trap (CastException)
        fn.startBlock(missingLbl);
        if (explicitCast || targetType.isNullable()) {
            fn.emit("store " + dstLlvm + " " + LlvmTypeMapper.zeroValue(targetType) + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot unbox null or missing dynamic field", fn);
        }

        fn.startBlock(presentLbl);
        if (targetType instanceof PrimitiveType tp) {
            if (tp.isInteger()) {
                String intLbl = fn.nextLabel("ubx.int");
                String flLbl = fn.nextLabel("ubx.fl");
                String decLbl = fn.nextLabel("ubx.dec");
                String chrLbl = fn.nextLabel("ubx.chr");
                if (explicitCast) {
                    fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                            + " [ i32 1, label %" + intLbl + " i32 2, label %" + intLbl
                            + " i32 3, label %" + flLbl + " i32 4, label %" + decLbl + " i32 6, label %" + chrLbl + " ]");
                } else {
                    fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                            + " [ i32 1, label %" + intLbl + " i32 2, label %" + intLbl + " ]");
                }

                fn.startBlock(intLbl);
                String wLo = fn.nextTemp("wlo"), wHi = fn.nextTemp("whi"), wHiSh = fn.nextTemp("whis"), w128 = fn.nextTemp("w128");
                fn.emit(wLo + " = zext i64 " + lo + " to i128");
                fn.emit(wHi + " = zext i64 " + hi + " to i128");
                fn.emit(wHiSh + " = shl i128 " + wHi + ", 64");
                fn.emit(w128 + " = or i128 " + wHiSh + ", " + wLo);
                LlvmValue convI = cg.opGen.convertValue(new LlvmValue("i128", w128, tp.isSignedInteger() ? PrimitiveType.CENT : PrimitiveType.UCENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convI.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                if (explicitCast) {
                    fn.startBlock(flLbl);
                    String dv = fn.nextTemp("udv");
                    fn.emit(dv + " = bitcast i64 " + lo + " to double");
                    LlvmValue convF = cg.opGen.convertValue(new LlvmValue("double", dv, PrimitiveType.DOUBLE), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convF.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(decLbl);
                    String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv");
                    fn.emit(qLo + " = zext i64 " + lo + " to i128");
                    fn.emit(qHi + " = zext i64 " + hi + " to i128");
                    fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
                    fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
                    fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
                    LlvmValue convQ = cg.opGen.convertValue(new LlvmValue("fp128", qv, PrimitiveType.DECIMAL), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convQ.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(chrLbl);
                    String c32 = fn.nextTemp("uc32");
                    fn.emit(c32 + " = trunc i64 " + lo + " to i32");
                    LlvmValue convC = cg.opGen.convertValue(new LlvmValue("i32", c32, PrimitiveType.CHAR), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convC.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);
                }
            } else if (tp.isFloating()) {
                String flLbl = fn.nextLabel("ubx.fl");
                String decLbl = fn.nextLabel("ubx.dec");
                String siLbl = fn.nextLabel("ubx.si");
                String uiLbl = fn.nextLabel("ubx.ui");
                fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                        + " [ i32 3, label %" + flLbl + " i32 4, label %" + decLbl
                        + " i32 1, label %" + siLbl + " i32 2, label %" + uiLbl + " ]");

                fn.startBlock(flLbl);
                String dv = fn.nextTemp("udv");
                fn.emit(dv + " = bitcast i64 " + lo + " to double");
                LlvmValue convF = cg.opGen.convertValue(new LlvmValue("double", dv, PrimitiveType.DOUBLE), tp, fn);
                fn.emit("store " + dstLlvm + " " + convF.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(decLbl);
                String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv");
                fn.emit(qLo + " = zext i64 " + lo + " to i128");
                fn.emit(qHi + " = zext i64 " + hi + " to i128");
                fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
                fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
                fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
                LlvmValue convQ = cg.opGen.convertValue(new LlvmValue("fp128", qv, PrimitiveType.DECIMAL), tp, fn);
                fn.emit("store " + dstLlvm + " " + convQ.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(siLbl);
                String sLo = fn.nextTemp("slo"), sHi = fn.nextTemp("shi"), sHiSh = fn.nextTemp("shis"), s128 = fn.nextTemp("s128");
                fn.emit(sLo + " = zext i64 " + lo + " to i128");
                fn.emit(sHi + " = zext i64 " + hi + " to i128");
                fn.emit(sHiSh + " = shl i128 " + sHi + ", 64");
                fn.emit(s128 + " = or i128 " + sHiSh + ", " + sLo);
                LlvmValue convS = cg.opGen.convertValue(new LlvmValue("i128", s128, PrimitiveType.CENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convS.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(uiLbl);
                String uLo = fn.nextTemp("ulo"), uHi = fn.nextTemp("uhi"), uHiSh = fn.nextTemp("uhis"), u128 = fn.nextTemp("u128");
                fn.emit(uLo + " = zext i64 " + lo + " to i128");
                fn.emit(uHi + " = zext i64 " + hi + " to i128");
                fn.emit(uHiSh + " = shl i128 " + uHi + ", 64");
                fn.emit(u128 + " = or i128 " + uHiSh + ", " + uLo);
                LlvmValue convU = cg.opGen.convertValue(new LlvmValue("i128", u128, PrimitiveType.UCENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convU.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else if (tp.isBoolean()) {
                String okLbl = fn.nextLabel("ubx.bool");
                String ok = fn.nextTemp("ubok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 5");
                fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
                fn.startBlock(okLbl);
                String bv = fn.nextTemp("ubv");
                fn.emit(bv + " = icmp ne i64 " + lo + ", 0");
                fn.emit("store i1 " + bv + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else if (tp.isChar()) {
                String okLbl = fn.nextLabel("ubx.chr");
                String ok = fn.nextTemp("ucok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 6");
                fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
                fn.startBlock(okLbl);
                String cv = fn.nextTemp("ucv");
                fn.emit(cv + " = trunc i64 " + lo + " to i32");
                fn.emit("store i32 " + cv + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else {
                fn.emitTerminator("br label %" + trapLbl);
            }
        } else if (targetType == StringSemanticType.INSTANCE) {
            String okLbl = fn.nextLabel("ubx.str");
            String ok = fn.nextTemp("usok");
            fn.emit(ok + " = icmp eq i32 " + tag + ", 7");
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String sp = fn.nextTemp("usp");
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            String packed = LlvmRuntimeEmitter.packSlice(fn, sp, hi, "us");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else if ("ptr".equals(dstLlvm)) {
            String okLbl = fn.nextLabel("ubx.ptr");
            String ifToObjLbl = fn.nextLabel("ubx.ifobj");
            if (targetType == ObjectSemanticType.INSTANCE) {
                fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                        + " [ i32 8, label %" + okLbl + " i32 9, label %" + ifToObjLbl + " ]");
            } else {
                String ok = fn.nextTemp("upok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 8");
                fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            }
            fn.startBlock(okLbl);
            String pv = fn.nextTemp("upv");
            fn.emit(pv + " = inttoptr i64 " + lo + " to ptr");
            if (targetType instanceof CompositeSemanticType tc && (tc.isClass() || tc.isDummy())) {
                runtime.requireOoCheckClassCast();
                cg.ooMeta.ensureTypeInfoDeclared(tc);
                fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                        + "(ptr " + pv + ", ptr @" + NameMangler.mangleTypeInfo(tc) + ")");
            } else if (targetType instanceof DummySemanticType) {
                runtime.requireOoCheckClassCast();
                runtime.requireDummyTypeInfo();
                fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                        + "(ptr " + pv + ", ptr @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL + ")");
            }
            fn.emit("store ptr " + pv + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
            if (targetType == ObjectSemanticType.INSTANCE) {
                fn.startBlock(ifToObjLbl);
                String iobj = fn.nextTemp("uiobj");
                fn.emit(iobj + " = inttoptr i64 " + lo + " to ptr");
                fn.emit("store ptr " + iobj + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            }
        } else if (LlvmTypeMapper.SLICE_LLVM_TYPE.equals(dstLlvm)) {
            String okLbl = fn.nextLabel("ubx.sl");
            fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                    + " [ i32 11, label %" + okLbl + " i32 9, label %" + okLbl + " ]");
            fn.startBlock(okLbl);
            String sp = fn.nextTemp("uslp");
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            String packed = LlvmRuntimeEmitter.packSlice(fn, sp, hi, "usl");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(dstLlvm)) {
            String t9Lbl = fn.nextLabel("ubx.if9");
            String t8Lbl = fn.nextLabel("ubx.if8");
            boolean isIfaceTarget = targetType instanceof CompositeSemanticType tc && tc.isInterface();
            boolean isDelTarget = TypeCompatibility.isDelegateType(targetType);
            if (isIfaceTarget || isDelTarget) {
                fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                        + " [ i32 9, label %" + t9Lbl + " i32 8, label %" + t8Lbl + " ]");
            } else {
                String ok = fn.nextTemp("uifok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 9");
                fn.emitTerminator("br i1 " + ok + ", label %" + t9Lbl + ", label %" + trapLbl);
            }
            fn.startBlock(t9Lbl);
            String p0 = fn.nextTemp("uip0"), p1 = fn.nextTemp("uip1");
            fn.emit(p0 + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(p1 + " = inttoptr i64 " + hi + " to ptr");
            String packed = LlvmRuntimeEmitter.packInterface(fn, p0, p1, "uif");
            if (isIfaceTarget) {
                CompositeSemanticType tc = (CompositeSemanticType) targetType;
                runtime.requireOoIfaceCast();
                cg.ooMeta.ensureIfaceIdDeclared(tc);
                String castIf = fn.nextTemp("uifcast");
                fn.emit(castIf + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                        + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + castIf + ", ptr " + resSlot);
            } else {
                fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            }
            fn.emitTerminator("br label %" + doneLbl);
            if (isIfaceTarget) {
                CompositeSemanticType tc = (CompositeSemanticType) targetType;
                fn.startBlock(t8Lbl);
                runtime.requireOoDynToIface();
                cg.ooMeta.ensureIfaceIdDeclared(tc);
                String opv = fn.nextTemp("uiopv");
                String convIf = fn.nextTemp("uiconvif");
                fn.emit(opv + " = inttoptr i64 " + lo + " to ptr");
                fn.emit(convIf + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                        + "(ptr " + opv + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + convIf + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else if (isDelTarget) {
                FunctionSemanticType fnSig = (FunctionSemanticType) ((ManagedRefSemanticType) targetType).target();
                fn.startBlock(t8Lbl);
                String rawFp = fn.nextTemp("udfp");
                fn.emit(rawFp + " = inttoptr i64 " + lo + " to ptr");
                LlvmValue delVal = cg.opGen.convertValue(new LlvmValue("ptr", rawFp, fnSig), targetType, fn);
                fn.emit("store " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + delVal.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            }
        } else if (targetType instanceof OptionalSemanticType(SemanticType optInner)) {
            // Either an already-boxed T? (tag 10 with matching typeName, e.g. from a static dummy field)
            // OR a direct value of T (e.g. string -> string?, long -> long?) wrapped as present { i1 true, val }.
            runtime.requireCstrEq();
            StringGlobal expTn = module.internString(targetType.displayName());
            String isT10 = fn.nextTemp("uot10"), sameTn = fn.nextTemp("uostn"), isBoxedOpt = fn.nextTemp("uobx");
            String boxedOptLbl = fn.nextLabel("ubx.bopt");
            String wrapInnerLbl = fn.nextLabel("ubx.wopt");
            fn.emit(isT10 + " = icmp eq i32 " + tag + ", 10");
            fn.emit(sameTn + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + tn + ", ptr " + expTn.globalName() + ")");
            fn.emit(isBoxedOpt + " = and i1 " + isT10 + ", " + sameTn);
            fn.emitTerminator("br i1 " + isBoxedOpt + ", label %" + boxedOptLbl + ", label %" + wrapInnerLbl);

            fn.startBlock(boxedOptLbl);
            String cp = fn.nextTemp("uocp");
            fn.emit(cp + " = inttoptr i64 " + lo + " to ptr");
            LlvmValue loadedOpt = cg.loadSlot(cp, targetType, "uoval", fn);
            fn.emit("store " + dstLlvm + " " + loadedOpt.operand() + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(wrapInnerLbl);
            LlvmValue innerVal = emitUnboxDynamicValue(dynVal, optInner, explicitCast, fn);
            String w0 = fn.nextTemp("uow0"), w1 = fn.nextTemp("uow1");
            fn.emit(w0 + " = insertvalue " + dstLlvm + " undef, i1 true, 0");
            fn.emit(w1 + " = insertvalue " + dstLlvm + " " + w0 + ", " + innerVal.typed() + ", 1");
            fn.emit("store " + dstLlvm + " " + w1 + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            // Composite value type (tag 10, verified by typeName)
            runtime.requireCstrEq();
            StringGlobal expTn = module.internString(targetType.displayName());
            String isT10 = fn.nextTemp("ut10"), sameTn = fn.nextTemp("ustn"), ok = fn.nextTemp("ucok");
            String okLbl = fn.nextLabel("ubx.comp");
            fn.emit(isT10 + " = icmp eq i32 " + tag + ", 10");
            fn.emit(sameTn + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + tn + ", ptr " + expTn.globalName() + ")");
            fn.emit(ok + " = and i1 " + isT10 + ", " + sameTn);
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String cp = fn.nextTemp("ucp");
            fn.emit(cp + " = inttoptr i64 " + lo + " to ptr");
            LlvmValue loaded = cg.loadSlot(cp, targetType, "ucval", fn);
            fn.emit("store " + dstLlvm + " " + loaded.operand() + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        }

        if (!(targetType instanceof OptionalSemanticType)) {
            fn.startBlock(trapLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Incompatible dynamic field type", fn);
        }

        fn.startBlock(doneLbl);
        return cg.loadSlot(resSlot, targetType, "ubx.res", fn);
    }

    // ==================== DynamicValue Direct Chaining & Slice Descriptors ====================

    private String ensureDynSliceDescriptor(SemanticType elemType) {
        runtime.declareDummyTypes();
        runtime.requireArcDynVal();
        cg.ensureTypeDefinitionsFor(elemType);

        String descRaw = NameMangler.mangleDynSliceDesc(elemType);
        String descName = "@" + descRaw;
        if (!cg.emittedThunks.add(descRaw)) {
            return descName;
        }

        SemanticType uElem = QualifiedSemanticType.unwrap(elemType);
        boolean elemConst = QualifiedSemanticType.isConst(elemType);
        boolean elemWeak = QualifiedSemanticType.isWeak(elemType);
        String elemLlvm = LlvmTypeMapper.map(uElem);

        // 1. getElemFn(ptr %data, i64 %len, i64 %idx) -> %__mar_dyn_val
        String getRaw = NameMangler.mangleDynSliceGet(elemType);
        {
            FunctionBuilder gfn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, getRaw, "ptr %data, i64 %len, i64 %idx", false, true, false)
            );
            String mark = cg.arcGen.initFunctionEntryArcMark(gfn);
            String oob = gfn.nextTemp("dsg.oob");
            String oobLbl = gfn.nextLabel("dsg.trap");
            String okLbl = gfn.nextLabel("dsg.ok");
            gfn.emit(oob + " = icmp uge i64 %idx, %len");
            gfn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            gfn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Dynamic slice index out of bounds", gfn);

            gfn.startBlock(okLbl);
            String ep = gfn.nextTemp("dsg.ep");
            gfn.emit(ep + " = getelementptr " + elemLlvm + ", ptr %data, i64 %idx");
            LlvmValue elemVal = cg.arcGen.emitLoadSlot(ep, uElem, "dsg.el", false, elemWeak, true, gfn);
            LlvmValue boxed = emitBoxDynamicValue(elemVal, uElem, gfn);
            gfn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_DYNVAL_FN + "(" + boxed.typed() + ")");
            cg.arcGen.emitArcUnwindTo(mark, gfn);
            gfn.emitTerminator("ret " + boxed.typed());
            module.addFunction(gfn);
        }

        // 2. setElemFn(ptr %data, i64 %len, i64 %idx, %__mar_dyn_val %val) -> void
        String setRaw = NameMangler.mangleDynSliceSet(elemType);
        {
            FunctionBuilder sfn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", setRaw, "ptr %data, i64 %len, i64 %idx, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val", false, true, false)
            );
            if (elemConst) {
                runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot mutate element of read-only slice", sfn);
            } else {
                String mark = cg.arcGen.initFunctionEntryArcMark(sfn);
                String oob = sfn.nextTemp("dss.oob");
                String oobLbl = sfn.nextLabel("dss.trap");
                String okLbl = sfn.nextLabel("dss.ok");
                sfn.emit(oob + " = icmp uge i64 %idx, %len");
                sfn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

                sfn.startBlock(oobLbl);
                runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Dynamic slice index out of bounds", sfn);

                sfn.startBlock(okLbl);
                LlvmValue unboxed = emitUnboxDynamicValue(
                        new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, "%val", DynamicValueType.INSTANCE),
                        uElem, false, sfn
                );
                String ep = sfn.nextTemp("dss.ep");
                sfn.emit(ep + " = getelementptr " + elemLlvm + ", ptr %data, i64 %idx");
                cg.arcGen.emitStoreManagedSlot(ep, uElem, unboxed, elemWeak, false, true, sfn);
                cg.arcGen.emitArcUnwindTo(mark, sfn);
                sfn.emitTerminator("ret void");
            }
            module.addFunction(sfn);
        }

        cg.addGlobalDef(
                descRaw, true, false,
                "constant " + LlvmTypeMapper.DYN_SLICE_DESC_LLVM_TYPE + " { ptr @" + getRaw + ", ptr @" + setRaw + " }"
        );
        return descName;
    }

    LlvmValue emitUnboxDynValToNonNullDummy(LlvmValue dynVal, FunctionBuilder fn) {
        LlvmValue dumPtr = emitUnboxDynamicValue(dynVal, DummySemanticType.INSTANCE, false, fn);
        String isNull = fn.nextTemp("dch.null");
        String trapLbl = fn.nextLabel("dch.npe");
        String okLbl = fn.nextLabel("dch.ok");
        fn.emit(isNull + " = icmp eq ptr " + dumPtr.operand() + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

        fn.startBlock(trapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot access member on null dynamic dummy value", fn);

        fn.startBlock(okLbl);
        return dumPtr;
    }

    LlvmValue emitDynamicValueFieldRead(LlvmValue dynVal, String fieldName, boolean safe, FunctionBuilder fn) {
        runtime.requireDummyRuntime();
        runtime.requireOoCheckClassCast();
        runtime.requireDummyTypeInfo();

        String resSlot = fn.emitEntryAlloca(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, "dch.res");
        String tag = fn.nextTemp("dch.tag");
        String lo = fn.nextTemp("dch.lo");
        String hi = fn.nextTemp("dch.hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 3");

        String nullLbl = fn.nextLabel("dch.null");
        String dumLbl = fn.nextLabel("dch.dum");
        String castLbl = fn.nextLabel("dch.cast");
        String doneLbl = fn.nextLabel("dch.done");
        boolean isLength = "length".equals(fieldName);
        String lenLbl = isLength ? fn.nextLabel("dch.len") : null;

        StringBuilder sw = new StringBuilder();
        sw.append("switch i32 ").append(tag).append(", label %").append(castLbl).append(" [ ")
                .append("i32 0, label %").append(nullLbl)
                .append(" i32 8, label %").append(dumLbl);
        if (isLength) {
            sw.append(" i32 7, label %").append(lenLbl)
                    .append(" i32 11, label %").append(lenLbl);
        }
        sw.append(" ]");
        fn.emitTerminator(sw.toString());

        fn.startBlock(nullLbl);
        if (safe) {
            String nulTn = module.internString("null").globalName();
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynValIr(fn, 0, nulTn, "0", "0") + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot read field '" + fieldName + "' on null or missing dynamic value", fn);
        }

        if (isLength) {
            fn.startBlock(lenLbl);
            String uTn = module.internString("ulong").globalName();
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynValIr(fn, 2, uTn, hi, "0") + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        }

        fn.startBlock(dumLbl);
        String pv = fn.nextTemp("dch.pv");
        String pvNull = fn.nextTemp("dch.pvn");
        String dumNonNull = fn.nextLabel("dch.dumnn");
        fn.emit(pv + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(pvNull + " = icmp eq ptr " + pv + ", null");
        fn.emitTerminator("br i1 " + pvNull + ", label %" + nullLbl + ", label %" + dumNonNull);

        fn.startBlock(dumNonNull);
        fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                + "(ptr " + pv + ", ptr @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL + ")");
        LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(fieldName), fn);
        String dRes = fn.nextTemp("dch.get");
        fn.emit(dRes + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                + "(ptr " + pv + ", " + keyStr.typed() + ")");
        fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dRes + ", ptr " + resSlot);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(castLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Dynamic value does not support member access '." + fieldName + "'", fn);

        fn.startBlock(doneLbl);
        String loaded = fn.nextTemp("dch.out");
        fn.emit(loaded + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + resSlot);
        return cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, loaded, DynamicValueType.INSTANCE), fn);
    }

    LlvmValue emitDynamicValueIndexRead(IndexExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireDummyRuntime();
        LlvmValue dynVal = cg.eval(expr.target(), ctx);
        LlvmValue idxVal = cg.eval(expr.index(), ctx);

        if (QualifiedSemanticType.unwrap(idxVal.semanticType()) == StringSemanticType.INSTANCE) {
            LlvmValue dum = emitUnboxDynValToNonNullDummy(dynVal, fn);
            String res = fn.nextTemp("didx.get");
            fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + dum.operand() + ", " + idxVal.typed() + ")");
            return cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE), fn);
        }

        LlvmValue idx64 = cg.opGen.convertValue(idxVal, PrimitiveType.ULONG, fn);
        String resSlot = fn.emitEntryAlloca(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, "didx.res");
        String tag = fn.nextTemp("didx.tag");
        String lo = fn.nextTemp("didx.lo");
        String hi = fn.nextTemp("didx.hi");
        String ti = fn.nextTemp("didx.ti");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 3");
        fn.emit(ti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 4");

        String nullLbl = fn.nextLabel("didx.null");
        String sliceLbl = fn.nextLabel("didx.sl");
        String strLbl = fn.nextLabel("didx.str");
        String castLbl = fn.nextLabel("didx.cast");
        String doneLbl = fn.nextLabel("didx.done");

        fn.emitTerminator("switch i32 " + tag + ", label %" + castLbl + " [ "
                + "i32 0, label %" + nullLbl
                + " i32 11, label %" + sliceLbl
                + " i32 7, label %" + strLbl + " ]");

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot index null or missing dynamic value", fn);

        fn.startBlock(sliceLbl);
        String descOk = fn.nextTemp("didx.dok");
        String sliceGo = fn.nextLabel("didx.slgo");
        fn.emit(descOk + " = icmp ne ptr " + ti + ", null");
        fn.emitTerminator("br i1 " + descOk + ", label %" + sliceGo + ", label %" + castLbl);

        fn.startBlock(sliceGo);
        String getFnPtr = fn.nextTemp("didx.gfp"), getFn = fn.nextTemp("didx.gf"), dataP = fn.nextTemp("didx.dp"), slVal = fn.nextTemp("didx.slv");
        fn.emit(getFnPtr + " = getelementptr " + LlvmTypeMapper.DYN_SLICE_DESC_LLVM_TYPE + ", ptr " + ti + ", i32 0, i32 0");
        fn.emit(getFn + " = load ptr, ptr " + getFnPtr);
        fn.emit(dataP + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(slVal + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + getFn
                + "(ptr " + dataP + ", i64 " + hi + ", i64 " + idx64.operand() + ")");
        fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + slVal + ", ptr " + resSlot);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(strLbl);
        String sOob = fn.nextTemp("didx.soob");
        String sOobLbl = fn.nextLabel("didx.strap");
        String sOkLbl = fn.nextLabel("didx.sok");
        fn.emit(sOob + " = icmp uge i64 " + idx64.operand() + ", " + hi);
        fn.emitTerminator("br i1 " + sOob + ", label %" + sOobLbl + ", label %" + sOkLbl);

        fn.startBlock(sOobLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Dynamic string index out of bounds", fn);

        fn.startBlock(sOkLbl);
        String sp = fn.nextTemp("didx.sp"), sbp = fn.nextTemp("didx.sbp"), sb = fn.nextTemp("didx.sb"), sb64 = fn.nextTemp("didx.sb64");
        fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(sbp + " = getelementptr i8, ptr " + sp + ", i64 " + idx64.operand());
        fn.emit(sb + " = load i8, ptr " + sbp);
        fn.emit(sb64 + " = zext i8 " + sb + " to i64");
        String ubTn = module.internString("ubyte").globalName();
        fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynValIr(fn, 2, ubTn, sb64, "0") + ", ptr " + resSlot);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(castLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Dynamic value is not indexable", fn);

        fn.startBlock(doneLbl);
        String out = fn.nextTemp("didx.out");
        fn.emit(out + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + resSlot);
        return cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, out, DynamicValueType.INSTANCE), fn);
    }

    LlvmValue emitDynamicValueIndexAssignment(AssignmentExpression expr, IndexExpression idxExpr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireDummyRuntime();
        LlvmValue dynVal = cg.eval(idxExpr.target(), ctx);
        LlvmValue idxVal = cg.eval(idxExpr.index(), ctx);
        LlvmValue rhs = cg.eval(expr.value(), ctx);
        LlvmValue boxed = emitBoxDynamicValue(rhs, rhs.semanticType(), fn);

        if (QualifiedSemanticType.unwrap(idxVal.semanticType()) == StringSemanticType.INSTANCE) {
            LlvmValue dum = emitUnboxDynValToNonNullDummy(dynVal, fn);
            String ch = fn.nextTemp("didxs.ch");
            fn.emit(ch + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                    + "(ptr " + dum.operand() + ", " + idxVal.typed() + ", " + boxed.typed() + ", i1 true)");
            return boxed;
        }

        LlvmValue idx64 = cg.opGen.convertValue(idxVal, PrimitiveType.ULONG, fn);
        String tag = fn.nextTemp("didxs.tag");
        String lo = fn.nextTemp("didxs.lo");
        String hi = fn.nextTemp("didxs.hi");
        String ti = fn.nextTemp("didxs.ti");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 3");
        fn.emit(ti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 4");

        String nullLbl = fn.nextLabel("didxs.null");
        String sliceLbl = fn.nextLabel("didxs.sl");
        String castLbl = fn.nextLabel("didxs.cast");
        String doneLbl = fn.nextLabel("didxs.done");

        fn.emitTerminator("switch i32 " + tag + ", label %" + castLbl + " [ "
                + "i32 0, label %" + nullLbl
                + " i32 11, label %" + sliceLbl + " ]");

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot assign indexed element on null dynamic value", fn);

        fn.startBlock(sliceLbl);
        String descOk = fn.nextTemp("didxs.dok");
        String sliceGo = fn.nextLabel("didxs.slgo");
        fn.emit(descOk + " = icmp ne ptr " + ti + ", null");
        fn.emitTerminator("br i1 " + descOk + ", label %" + sliceGo + ", label %" + castLbl);

        fn.startBlock(sliceGo);
        String setFnPtr = fn.nextTemp("didxs.sfp"), setFn = fn.nextTemp("didxs.sf"), dataP = fn.nextTemp("didxs.dp");
        fn.emit(setFnPtr + " = getelementptr " + LlvmTypeMapper.DYN_SLICE_DESC_LLVM_TYPE + ", ptr " + ti + ", i32 0, i32 1");
        fn.emit(setFn + " = load ptr, ptr " + setFnPtr);
        fn.emit(dataP + " = inttoptr i64 " + lo + " to ptr");
        fn.emit("call void " + setFn + "(ptr " + dataP + ", i64 " + hi + ", i64 " + idx64.operand() + ", " + boxed.typed() + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(castLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Dynamic value does not support indexed assignment", fn);

        fn.startBlock(doneLbl);
        return boxed;
    }
}
