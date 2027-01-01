package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;

/**
 * Stackless {@code async}/{@code await} state machine LLVM IR code generator
 * targeting {@code core.Promise<T>}, {@code core.Poll<T>}, and {@code core.TaskContext}.
 *
 * <p>Each {@code async} function, method, block ({@code async { ... }}), or lambda
 * ({@code async (...) -> ...}) lowers to:
 * <ol>
 *   <li>An ARC-managed heap state struct {@code %__mar_async_sm_<id>} holding:
 *       state tag ({@code i32}), active exception handler state ({@code i32}),
 *       pending exception ({@code ptr}), optional {@code this}, captures, parameters,
 *       all local variables, try-with-resources init flags, active awaited sub-promises,
 *       and dynamic cross-await expression spill slots;</li>
 *   <li>An idempotent ARC drop function {@code @__mar_async_drop_<id>(ptr %sm)} releasing
 *       every live ARC field cleanly both on completion and on early cancellation;</li>
 *   <li>A synthetic {@code Promise<P>} itable + {@code TypeInfo};</li>
 *   <li>A state-machine {@code poll(ptr %sm, ptr %cx) -> Poll<P>} function dispatching via
 *       a single trailing {@code switch i32} block (and single outer {@code _setjmp} loop
 *       when the body contains {@code try}/{@code catch}/{@code finally} or TWR).</li>
 * </ol>
 */
final class LlvmAsyncCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmAsyncCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    // ==================== Spill & State Machine Context ====================

    record SpillSlot(int fieldIndex, SemanticType semanticType, String llvmType, boolean isRawPtr) {
    }

    static final class AsyncStateContext {
        final String smStructName;
        final String dropFnName;
        final String pollFnArcMark;
        final String bodyArcMarkSlot;    // entry alloca ptr populated AFTER emitTraceFrameEntry
        final String cxParam;
        final SemanticType logicalReturnType;
        final SemanticType promiseElemType;
        final CompositeSemanticType promiseType;
        final CompositeSemanticType pollType;
        final String pollLlvmType;
        final boolean hasTry;
        final String pollExFrame;        // non-null iff hasTry
        final String dispatchSlot;       // entry alloca i32
        final String dispatchLbl;        // trailing dispatch / setjmp label
        final String switchLbl;          // master switch label (no extra ex_push)
        final List<String> fieldLlvmTypes = new ArrayList<>();
        final List<ArcFieldEntry> arcFields = new ArrayList<>();
        final LinkedHashMap<Integer, String> dispatchTable = new LinkedHashMap<>();
        final Map<VariableSymbol, Integer> localFieldIndices = new IdentityHashMap<>();
        final Map<VariableSymbol, Integer> resInitFlagIndices = new IdentityHashMap<>();
        int nextStateId = 1;
        int currentHandlerId = 0;

        record ArcFieldEntry(int fieldIndex, SemanticType type, boolean isWeak, boolean isBoxedCell) {
        }

        AsyncStateContext(
                String smStructName,
                String dropFnName,
                String pollFnArcMark,
                String bodyArcMarkSlot,
                String cxParam,
                SemanticType logicalReturnType,
                SemanticType promiseElemType,
                CompositeSemanticType promiseType,
                CompositeSemanticType pollType,
                boolean hasTry,
                String pollExFrame,
                String dispatchSlot,
                String dispatchLbl,
                String switchLbl
        ) {
            this.smStructName = smStructName;
            this.dropFnName = dropFnName;
            this.pollFnArcMark = pollFnArcMark;
            this.bodyArcMarkSlot = bodyArcMarkSlot;
            this.cxParam = cxParam;
            this.logicalReturnType = logicalReturnType;
            this.promiseElemType = promiseElemType;
            this.promiseType = promiseType;
            this.pollType = pollType;
            this.pollLlvmType = LlvmTypeMapper.map(pollType);
            this.hasTry = hasTry;
            this.pollExFrame = pollExFrame;
            this.dispatchSlot = dispatchSlot;
            this.dispatchLbl = dispatchLbl;
            this.switchLbl = switchLbl;
        }

        int addField(String llvmType) {
            int idx = fieldLlvmTypes.size();
            fieldLlvmTypes.add(llvmType);
            return idx;
        }

        int addArcField(SemanticType type, boolean isWeak, boolean isBoxedCell) {
            int idx = fieldLlvmTypes.size();
            fieldLlvmTypes.add(isBoxedCell ? "ptr" : LlvmTypeMapper.map(type));
            arcFields.add(new ArcFieldEntry(idx, isBoxedCell ? ObjectSemanticType.INSTANCE : type, isWeak, isBoxedCell));
            return idx;
        }

        int allocateStateId(String label) {
            int id = nextStateId++;
            dispatchTable.put(id, label);
            return id;
        }

        String pollArcMark() {
            return pollFnArcMark;
        }

        String bodyArcMarkSlot() {
            return bodyArcMarkSlot;
        }
    }

    // ==================== Field GEP & Spill Helpers ====================

    String emitFieldGep(AsyncStateContext st, int fieldIdx, String hint, FunctionBuilder fn) {
        String p = fn.nextTemp(hint);
        fn.emit(p + " = getelementptr " + st.smStructName + ", ptr %sm, i32 0, i32 " + fieldIdx);
        return p;
    }

    void emitStoreHandlerState(int handlerId, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        if (st == null || ctx.fn().isTerminated()) {
            return;
        }
        st.currentHandlerId = handlerId;
        String hp = emitFieldGep(st, 1, "sm.hp", ctx.fn());
        ctx.fn().emit("store i32 " + handlerId + ", ptr " + hp);
    }

    SpillSlot spillValue(LlvmValue val, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        SemanticType semTy = val.semanticType();
        boolean needsArc = semTy != null && cg.arcGen.needsArc(semTy);
        int idx = needsArc
                ? st.addArcField(semTy, false, false)
                : st.addField(val.llvmType());
        if (needsArc) {
            cg.arcGen.emitRetainValue(val.operand(), semTy, false, fn);
        }
        String fp = emitFieldGep(st, idx, "sp.p", fn);
        cg.emitStore(val.llvmType(), val.operand(), fp, semTy != null && LlvmCodeGenerator.isPackedValueType(semTy), fn);
        return new SpillSlot(idx, semTy, val.llvmType(), false);
    }

    LlvmValue reloadSpilled(SpillSlot slot, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        String fp = emitFieldGep(st, slot.fieldIndex(), "sp.rp", fn);
        boolean packed = slot.semanticType() != null && LlvmCodeGenerator.isPackedValueType(slot.semanticType());
        LlvmValue loaded = cg.loadSlot(fp, slot.semanticType() != null ? slot.semanticType() : TypeCompatibility.VOID_POINTER_TYPE, "sp.v", packed, fn);
        if (slot.semanticType() != null && cg.arcGen.needsArc(slot.semanticType())) {
            cg.emitStore(slot.llvmType(), LlvmTypeMapper.zeroValue(slot.semanticType()), fp, packed, fn);
            return cg.arcGen.trackOwnedTemp(loaded, fn);
        }
        return loaded;
    }

    int spillRawPtr(String ptrOperand, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        int idx = st.addField("ptr");
        String fp = emitFieldGep(st, idx, "sp.pp", fn);
        fn.emit("store ptr " + ptrOperand + ", ptr " + fp);
        return idx;
    }

    String reloadRawPtr(int fieldIdx, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        String fp = emitFieldGep(st, fieldIdx, "sp.rpp", fn);
        String v = fn.nextTemp("sp.pv");
        fn.emit(v + " = load ptr, ptr " + fp);
        return v;
    }

    // ==================== Entry Point 1: Async Functions & Methods ====================

    void emitAsyncCallableDefinition(
            CompositeSemanticType owner,
            FunctionSymbol sym,
            String mangled,
            List<Parameter> rawParams,
            BlockStatement body,
            boolean hasThis,
            boolean internalLinkage,
            boolean linkonceOdr,
            boolean isEnumStorageThis,
            SemanticModel.AsyncCallableInfo asyncInfo
    ) {
        String id = model.allocateAsyncId();
        String traceName = (owner != null) ? (owner.name() + "." + sym.name()) : sym.name();
        ModuleId originMod = (owner != null && owner.ownerModule() != null)
                ? owner.ownerModule()
                : model.getFunctionSpecialization(sym)
                .map(spec -> spec.template().ownerModule())
                .orElse(model.moduleId());

        List<VariableSymbol> paramSymbols = new ArrayList<>(rawParams.size());
        List<String> paramArgNames = new ArrayList<>(rawParams.size());
        StringBuilder paramHeader = new StringBuilder();
        if (hasThis) {
            String thisLlvm = (owner != null && owner.isInterface()) ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            paramHeader.append(thisLlvm).append(" %this");
        }
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter p = rawParams.get(i);
            VariableSymbol pSym = model.getParameterDeclaration(p).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for async parameter '" + p.name().lexeme() + "'")
            );
            String pLlvm = LlvmTypeMapper.map(pSym.type());
            String argName = "%arg." + cg.sanitizeHint(pSym.name()) + "." + i;
            if (!paramHeader.isEmpty()) {
                paramHeader.append(", ");
            }
            paramHeader.append(pLlvm).append(' ').append(argName);
            paramSymbols.add(pSym);
            paramArgNames.add(argName);
        }

        StateMachineArtifacts sm = emitStateMachine(
                id,
                asyncInfo.logicalReturnType(),
                asyncInfo.promiseElemType(),
                asyncInfo.promiseType(),
                asyncInfo.pollType(),
                hasThis,
                owner,
                isEnumStorageThis,
                List.of(),
                paramSymbols,
                rawParams,
                body,
                null,
                sym.isUnsafeCall(),
                traceName,
                sym.declarationPos(),
                originMod
        );

        // Emit creator function with the original signature returning Promise<P> ({ ptr, ptr })
        FunctionBuilder creator = new FunctionBuilder(
                cg.buildFunctionHeader(
                        LlvmTypeMapper.IFACE_LLVM_TYPE,
                        mangled,
                        paramHeader.toString(),
                        internalLinkage,
                        linkonceOdr,
                        sym.inlineMode(),
                        false
                )
        );
        String smPtr = emitAllocateStateMachine(sm, creator);
        if (hasThis && sm.thisFieldIdx >= 0) {
            String tp = creator.nextTemp("asm.thp");
            String thisLlvm = owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            creator.emit(tp + " = getelementptr " + sm.structName + ", ptr " + smPtr + ", i32 0, i32 " + sm.thisFieldIdx);
            if (owner.isReferenceType()) {
                cg.arcGen.emitRetainValue("%this", owner, false, creator);
            }
            creator.emit("store " + thisLlvm + " %this, ptr " + tp);
        }
        for (int i = 0; i < paramSymbols.size(); i++) {
            VariableSymbol pSym = paramSymbols.get(i);
            String argVal = paramArgNames.get(i);
            int fIdx = sm.paramFieldIndices.get(i);
            storeParamIntoStateMachine(sm.structName, smPtr, fIdx, pSym, argVal, creator);
        }
        String packed = LlvmRuntimeEmitter.packInterface(creator, smPtr, "@" + sm.itableRaw, "async.prom");
        creator.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(creator);
    }

    // ==================== Entry Point 2: Async Block Expression ====================

    LlvmValue emitAsyncBlockExpression(AsyncBlockExpression expr, CodegenContext ctx) {
        SemanticModel.AsyncBlockPlan plan = model.getAsyncBlockPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing AsyncBlockPlan at " + expr.pos())
        );
        String traceName = (plan.capturedThisOwner() != null)
                ? (plan.capturedThisOwner().name() + ".<async>")
                : "<async>";

        StateMachineArtifacts sm = emitStateMachine(
                plan.uniqueId(),
                plan.logicalReturnType(),
                plan.promiseElemType(),
                plan.promiseType(),
                plan.pollType(),
                plan.capturesThis(),
                plan.capturedThisOwner(),
                plan.capturedThisIsEnumStorage(),
                plan.capturedVariables(),
                List.of(),
                List.of(),
                expr.body(),
                null,
                ctx.inUnsafe,
                traceName,
                expr.pos(),
                model.moduleId()
        );

        FunctionBuilder fn = ctx.fn();
        String smPtr = emitAllocateStateMachine(sm, fn);
        storeCapturesIntoStateMachine(sm, smPtr, plan.capturesThis(), plan.capturedThisOwner(), plan.capturedVariables(), ctx);
        String packed = LlvmRuntimeEmitter.packInterface(fn, smPtr, "@" + sm.itableRaw, "ab.prom");
        return cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, packed, plan.promiseType()), fn);
    }

    // ==================== Entry Point 3: Async Lambda Expression ====================

    LlvmValue emitAsyncLambdaExpression(LambdaExpression expr, SemanticModel.LambdaPlan plan, CodegenContext ctx) {
        SemanticModel.AsyncCallableInfo asyncInfo = plan.asyncInfo();
        String id = plan.uniqueId();
        String modPrefix = model.moduleId().manglePrefix();
        String lambdaFnName = "__mar_lambda_" + modPrefix + id;
        FunctionSemanticType sig = plan.signature();

        List<VariableSymbol> captures = plan.capturedVariables();
        boolean hasCaptures = plan.hasCaptures();
        String envStructName = "%__mar_closure_" + modPrefix + id;
        String envDropFnName = "__mar_drop_closure_" + modPrefix + id;
        boolean needEnvDrop = false;

        // 1. Emit closure env struct if lambda captures outer variables or `this`
        if (hasCaptures) {
            runtime.requireArcRuntime();
            List<String> envFields = new ArrayList<>();
            if (plan.capturesThis()) {
                envFields.add(plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
                if (plan.capturedThisOwner().isReferenceType()) {
                    needEnvDrop = true;
                }
            }
            for (VariableSymbol cap : captures) {
                if (model.isBoxedCaptureVariable(cap)) {
                    envFields.add("ptr");
                    needEnvDrop = true;
                } else {
                    envFields.add(LlvmTypeMapper.map(cap.type()));
                    if (cg.arcGen.needsArc(cap.type())) {
                        needEnvDrop = true;
                    }
                }
            }
            module.addTypeDefinition(envStructName + " = type { " + String.join(", ", envFields) + " }");
            if (needEnvDrop) {
                FunctionBuilder dropFn = new FunctionBuilder("define internal void @" + envDropFnName + "(ptr %env)");
                int fIdx = 0;
                if (plan.capturesThis()) {
                    if (plan.capturedThisOwner().isReferenceType()) {
                        String fp = dropFn.nextTemp("dt.p");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
                        String tv = dropFn.nextTemp("dt.v");
                        dropFn.emit(tv + " = load " + thisLlvm + ", ptr " + fp);
                        cg.arcGen.emitReleaseValue(tv, plan.capturedThisOwner(), false, dropFn);
                    }
                    fIdx++;
                }
                for (VariableSymbol cap : captures) {
                    if (model.isBoxedCaptureVariable(cap)) {
                        String fp = dropFn.nextTemp("dc.p");
                        String cv = dropFn.nextTemp("dc.v");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        dropFn.emit(cv + " = load ptr, ptr " + fp);
                        dropFn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + cv + ")");
                    } else if (cg.arcGen.needsArc(cap.type())) {
                        boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
                        String fp = dropFn.nextTemp("dc.p");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        LlvmValue cv = cg.loadSlot(fp, cap.type(), "dc.v", LlvmCodeGenerator.isPackedValueType(cap.type()), dropFn);
                        cg.arcGen.emitReleaseValue(cv.operand(), cap.type(), isWeakCap, dropFn);
                    }
                    fIdx++;
                }
                dropFn.emitTerminator("ret void");
                module.addFunction(dropFn);
            }
        }

        // 2. Emit state machine for the async lambda body
        String smId = model.allocateAsyncId();
        String traceName = (plan.capturedThisOwner() != null)
                ? (plan.capturedThisOwner().name() + ".<async-lambda>")
                : "<async-lambda>";
        StateMachineArtifacts sm = emitStateMachine(
                smId,
                asyncInfo.logicalReturnType(),
                asyncInfo.promiseElemType(),
                asyncInfo.promiseType(),
                asyncInfo.pollType(),
                plan.capturesThis(),
                plan.capturedThisOwner(),
                plan.capturedThisIsEnumStorage(),
                captures,
                plan.parameterSymbols(),
                List.of(),
                expr.isBlockBody() ? expr.blockBody() : null,
                expr.isBlockBody() ? null : expr.expressionBody(),
                false,
                traceName,
                expr.pos(),
                model.moduleId()
        );

        // 3. Emit lambda entry function that allocates and initializes the Promise<P> state machine
        StringBuilder paramHeader = new StringBuilder();
        if (plan.isDelegate()) {
            paramHeader.append("ptr %__env");
        }
        List<VariableSymbol> paramSyms = plan.parameterSymbols();
        List<String> paramArgNames = new ArrayList<>(paramSyms.size());
        for (int i = 0; i < paramSyms.size(); i++) {
            VariableSymbol pSym = paramSyms.get(i);
            String pLlvm = LlvmTypeMapper.map(pSym.type());
            String argName = "%larg." + cg.sanitizeHint(pSym.name()) + "." + i;
            if (!paramHeader.isEmpty()) {
                paramHeader.append(", ");
            }
            paramHeader.append(pLlvm).append(' ').append(argName);
            paramArgNames.add(argName);
        }

        FunctionBuilder lfn = new FunctionBuilder(
                cg.buildFunctionHeader(LlvmTypeMapper.IFACE_LLVM_TYPE, lambdaFnName, paramHeader.toString(), true, false, false, false)
        );
        String smPtr = emitAllocateStateMachine(sm, lfn);
        int envIdx = 0;
        if (plan.capturesThis()) {
            String srcP = lfn.nextTemp("al.sthp");
            String dstP = lfn.nextTemp("al.dthp");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            lfn.emit(srcP + " = getelementptr " + envStructName + ", ptr %__env, i32 0, i32 " + envIdx);
            String tv = lfn.nextTemp("al.thv");
            lfn.emit(tv + " = load " + thisLlvm + ", ptr " + srcP);
            if (plan.capturedThisOwner().isReferenceType()) {
                cg.arcGen.emitRetainValue(tv, plan.capturedThisOwner(), false, lfn);
            }
            lfn.emit(dstP + " = getelementptr " + sm.structName + ", ptr " + smPtr + ", i32 0, i32 " + sm.thisFieldIdx);
            lfn.emit("store " + thisLlvm + " " + tv + ", ptr " + dstP);
            envIdx++;
        }
        for (int i = 0; i < captures.size(); i++) {
            VariableSymbol cap = captures.get(i);
            int dstIdx = sm.captureFieldIndices.get(i);
            String srcP = lfn.nextTemp("al.scp");
            String dstP = lfn.nextTemp("al.dcp");
            lfn.emit(srcP + " = getelementptr " + envStructName + ", ptr %__env, i32 0, i32 " + envIdx);
            lfn.emit(dstP + " = getelementptr " + sm.structName + ", ptr " + smPtr + ", i32 0, i32 " + dstIdx);
            if (model.isBoxedCaptureVariable(cap)) {
                String cv = lfn.nextTemp("al.ccell");
                lfn.emit(cv + " = load ptr, ptr " + srcP);
                lfn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + cv + ")");
                lfn.emit("store ptr " + cv + ", ptr " + dstP);
            } else {
                boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
                boolean packed = LlvmCodeGenerator.isPackedValueType(cap.type());
                LlvmValue cv = cg.loadSlot(srcP, cap.type(), "al.cv", packed, lfn);
                cg.arcGen.emitRetainValue(cv.operand(), cap.type(), isWeakCap, lfn);
                cg.emitStore(cv.llvmType(), cv.operand(), dstP, packed, lfn);
            }
            envIdx++;
        }
        for (int i = 0; i < paramSyms.size(); i++) {
            storeParamIntoStateMachine(sm.structName, smPtr, sm.paramFieldIndices.get(i), paramSyms.get(i), paramArgNames.get(i), lfn);
        }
        String packed = LlvmRuntimeEmitter.packInterface(lfn, smPtr, "@" + sm.itableRaw, "al.prom");
        lfn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(lfn);

        // 4. Produce callable value at creation site
        FunctionBuilder fn = ctx.fn();
        if (!plan.isDelegate()) {
            return new LlvmValue("ptr", "@" + lambdaFnName, sig);
        }
        String szPtr = fn.nextTemp("acl.szp");
        String sz = fn.nextTemp("acl.sz");
        String envPtr = fn.nextTemp("acl.env");
        fn.emit(szPtr + " = getelementptr " + envStructName + ", ptr null, i32 1");
        fn.emit(sz + " = ptrtoint ptr " + szPtr + " to i64");
        String dropOp = needEnvDrop ? ("@" + envDropFnName) : "null";
        String allocFn = needEnvDrop ? LlvmRuntimeEmitter.ARC_ALLOC_FN : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN;
        fn.emit(envPtr + " = call ptr @" + allocFn + "(i64 " + sz + ", ptr " + dropOp + ")");

        int storeIdx = 0;
        if (plan.capturesThis()) {
            String fp = fn.nextTemp("acl.thp");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            fn.emit(fp + " = getelementptr " + envStructName + ", ptr " + envPtr + ", i32 0, i32 " + storeIdx);
            if (plan.capturedThisOwner().isReferenceType()) {
                cg.arcGen.emitRetainValue(ctx.thisPtr, plan.capturedThisOwner(), false, fn);
            }
            fn.emit("store " + thisLlvm + " " + ctx.thisPtr + ", ptr " + fp);
            storeIdx++;
        }
        for (VariableSymbol cap : captures) {
            String fp = fn.nextTemp("acl.fp");
            fn.emit(fp + " = getelementptr " + envStructName + ", ptr " + envPtr + ", i32 0, i32 " + storeIdx);
            boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
            if (model.isBoxedCaptureVariable(cap)) {
                String srcCellSlot = ctx.boxedLocalPtrSlots.get(cap);
                String cellPtr = fn.nextTemp("acl.cell");
                fn.emit(cellPtr + " = load ptr, ptr " + srcCellSlot);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + cellPtr + ")");
                fn.emit("store ptr " + cellPtr + ", ptr " + fp);
            } else {
                String srcAddr = cg.resolveVariableAddress(cap, ctx);
                LlvmValue val = cg.arcGen.emitLoadSlot(srcAddr, cap.type(), cap.name(), false, isWeakCap, false, fn);
                cg.arcGen.emitRetainValue(val.operand(), cap.type(), isWeakCap, fn);
                cg.emitStore(val.llvmType(), val.operand(), fp, LlvmCodeGenerator.isPackedValueType(cap.type()), fn);
            }
            storeIdx++;
        }

        SemanticType delType = new ManagedRefSemanticType(sig);
        LlvmValue packedDel = new LlvmValue(
                LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                LlvmRuntimeEmitter.packDelegate(fn, "@" + lambdaFnName, envPtr, "alam"),
                delType
        );
        return cg.arcGen.trackOwnedTemp(packedDel, fn);
    }

    // ==================== Core State Machine Builder ====================

    private record StateMachineArtifacts(
            String structName,
            String dropFnName,
            String pollFnName,
            String itableRaw,
            int thisFieldIdx,
            List<Integer> captureFieldIndices,
            List<Integer> paramFieldIndices
    ) {
    }

    private StateMachineArtifacts emitStateMachine(
            String id,
            SemanticType logicalReturnType,
            SemanticType promiseElemType,
            CompositeSemanticType promiseType,
            CompositeSemanticType pollType,
            boolean hasThis,
            CompositeSemanticType thisOwner,
            boolean thisIsEnumStorage,
            List<VariableSymbol> captures,
            List<VariableSymbol> paramSymbols,
            List<Parameter> rawParams,
            BlockStatement blockBody,
            Expression exprBody,
            boolean inUnsafe,
            String traceDisplayName,
            Position declPos,
            ModuleId originMod
    ) {
        runtime.requireArcRuntime();
        runtime.requireExceptionRuntime();
        runtime.declareOoTypes();
        cg.requireBuiltinType(BuiltinTypes.UNIT);
        cg.requireBuiltinType(BuiltinTypes.WAKER);
        cg.requireBuiltinType(BuiltinTypes.TASK_CONTEXT);
        cg.requireBuiltinType(BuiltinTypes.THROWABLE);
        cg.requireBuiltinType(BuiltinTypes.ILLEGAL_STATE_EXCEPTION);
        cg.ensureTypeDefinitionsFor(promiseType);
        cg.ensureTypeDefinitionsFor(pollType);
        cg.ensureTypeDefinitionsFor(promiseElemType);
        cg.ooMeta.ensureIfaceIdDeclared(promiseType);

        String modPrefix = model.moduleId().manglePrefix();
        String structName = "%__mar_async_sm_" + modPrefix + id;
        String dropFnName = "__mar_async_drop_" + modPrefix + id;
        String pollFnName = "__mar_async_poll_" + modPrefix + id;
        String tiRaw = "__mar_ti_async_" + modPrefix + id;
        String entriesRaw = "__mar_ifentries_async_" + modPrefix + id;
        String itableRaw = "__mar_itable_async_" + modPrefix + id;

        // Emit synthetic Promise<P> itable & TypeInfo (3 ptrs: TypeInfo, safe poll, unsafe poll)
        StringGlobal nameStr = module.internString("AsyncPromise$" + id);
        module.addGlobalDefinition(
                "@" + itableRaw + " = internal constant [3 x ptr] [ ptr @" + tiRaw
                        + ", ptr @" + pollFnName + ", ptr @" + pollFnName + " ]"
        );
        module.addGlobalDefinition(
                "@" + entriesRaw + " = internal constant [1 x " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                        + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " { ptr @" + NameMangler.mangleIfaceId(promiseType)
                        + ", ptr @" + itableRaw + " } ]"
        );
        module.addGlobalDefinition(
                "@" + tiRaw + " = internal constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                        + " { ptr " + nameStr.globalName()
                        + ", ptr null, i64 1, ptr @" + entriesRaw + ", i64 0, ptr null }"
        );

        boolean hasTry = blockBody != null
                ? LlvmExceptionCodegen.containsTryStatement(blockBody, model)
                : LlvmExceptionCodegen.containsTryExpression(exprBody);

        String pollLlvmType = LlvmTypeMapper.map(pollType);
        FunctionBuilder pfn = new FunctionBuilder(
                cg.buildFunctionHeader(pollLlvmType, pollFnName, "ptr %sm, ptr %cx", true, false, false, hasTry)
        );

        String pollArcMark = cg.arcGen.initFunctionEntryArcMark(pfn);
        String bodyArcMarkSlot = pfn.emitEntryAlloca("ptr", "async.bmark");
        String dispatchSlot = pfn.emitEntryAlloca("i32", "async.disp");
        String pollExFrame = hasTry ? pfn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "async.exframe") : null;
        String dispatchLbl = pfn.nextLabel("async.dispatch");
        String switchLbl = pfn.nextLabel("async.switch");
        String state0Lbl = pfn.nextLabel("async.s0");

        AsyncStateContext st = new AsyncStateContext(
                structName, dropFnName, pollArcMark, bodyArcMarkSlot, "%cx",
                logicalReturnType, promiseElemType, promiseType, pollType,
                hasTry, pollExFrame, dispatchSlot, dispatchLbl, switchLbl
        );
        st.dispatchTable.put(0, state0Lbl);

        // Fixed header fields:
        //   0: i32 __state
        //   1: i32 __handler
        //   2: ptr __pending_ex (ARC Throwable)
        st.addField("i32");
        st.addField("i32");
        st.addArcField(BuiltinTypes.THROWABLE, false, false);

        // Optional `this` field
        int thisFieldIdx = -1;
        String pollThisPtr = null;
        if (hasThis && thisOwner != null) {
            if (thisOwner.isReferenceType()) {
                thisFieldIdx = st.addArcField(thisOwner, false, false);
            } else {
                thisFieldIdx = st.addField("ptr");
            }
            String tp = pfn.nextTemp("sm.this.p");
            String tv = pfn.nextTemp("sm.this");
            String thisLlvm = thisOwner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            pfn.emitEntryArcInit(tp + " = getelementptr " + structName + ", ptr %sm, i32 0, i32 " + thisFieldIdx);
            pfn.emitEntryArcInit(tv + " = load " + thisLlvm + ", ptr " + tp);
            pollThisPtr = tv;
        }

        Map<VariableSymbol, String> localsMap = new IdentityHashMap<>();
        CodegenContext pollCtx = new CodegenContext(
                pfn, localsMap, logicalReturnType, pollThisPtr, thisOwner, thisIsEnumStorage
        );
        pollCtx.hasFunctionArcMark = true;
        pollCtx.inUnsafe = inUnsafe;
        pollCtx.asyncState = st;

        // Captured variables
        List<Integer> captureFieldIndices = new ArrayList<>(captures.size());
        for (VariableSymbol cap : captures) {
            boolean isBoxed = model.isBoxedCaptureVariable(cap);
            boolean isWeak = cap.modifiers().contains(TokenType.KW_WEAK);
            int idx = (isBoxed || cg.arcGen.needsArc(cap.type()))
                    ? st.addArcField(cap.type(), isWeak, isBoxed)
                    : st.addField(LlvmTypeMapper.map(cap.type()));
            captureFieldIndices.add(idx);
            String fp = pfn.nextTemp("sm.cap." + cg.sanitizeHint(cap.name()));
            pfn.emitEntryArcInit(fp + " = getelementptr " + structName + ", ptr %sm, i32 0, i32 " + idx);
            if (isBoxed) {
                pollCtx.boxedLocalPtrSlots.put(cap, fp);
            } else {
                localsMap.put(cap, fp);
            }
        }

        // Parameters
        List<Integer> paramFieldIndices = new ArrayList<>(paramSymbols.size());
        for (VariableSymbol pSym : paramSymbols) {
            boolean isBoxed = model.isBoxedCaptureVariable(pSym);
            boolean isWeak = pSym.modifiers().contains(TokenType.KW_WEAK);
            int idx = (isBoxed || cg.arcGen.needsArc(pSym.type()))
                    ? st.addArcField(pSym.type(), isWeak, isBoxed)
                    : st.addField(LlvmTypeMapper.map(pSym.type()));
            paramFieldIndices.add(idx);
            String fp = pfn.nextTemp("sm.par." + cg.sanitizeHint(pSym.name()));
            pfn.emitEntryArcInit(fp + " = getelementptr " + structName + ", ptr %sm, i32 0, i32 " + idx);
            if (isBoxed) {
                pollCtx.boxedLocalPtrSlots.put(pSym, fp);
            } else {
                localsMap.put(pSym, fp);
            }
        }

        // Pre-scan all local variables, try-with-resources, catch vars, and pattern bindings in body
        LinkedHashSet<VariableSymbol> bodyLocals = new LinkedHashSet<>();
        LinkedHashSet<VariableSymbol> twrResources = new LinkedHashSet<>();
        if (blockBody != null) {
            collectBodyLocals(blockBody, bodyLocals, twrResources);
        } else if (exprBody != null) {
            collectExprLocals(exprBody, bodyLocals, twrResources);
        }
        // Also collect destructure bindings on parameters
        for (Parameter rp : rawParams) {
            model.getDestructureBinding(rp).ifPresent(db -> {
                for (SemanticModel.DestructureBinding.DestructuredFieldBinding df : db.fields()) {
                    bodyLocals.add(df.localSymbol());
                }
            });
        }

        for (VariableSymbol loc : bodyLocals) {
            if (localsMap.containsKey(loc) || pollCtx.boxedLocalPtrSlots.containsKey(loc)) {
                continue;
            }
            boolean isBoxed = model.isBoxedCaptureVariable(loc);
            boolean isWeak = loc.modifiers().contains(TokenType.KW_WEAK);
            int idx = (isBoxed || cg.arcGen.needsArc(loc.type()))
                    ? st.addArcField(loc.type(), isWeak, isBoxed)
                    : st.addField(LlvmTypeMapper.map(loc.type()));
            st.localFieldIndices.put(loc, idx);
            String fp = pfn.nextTemp("sm.loc." + cg.sanitizeHint(loc.name()));
            pfn.emitEntryArcInit(fp + " = getelementptr " + structName + ", ptr %sm, i32 0, i32 " + idx);
            if (isBoxed) {
                pollCtx.boxedLocalPtrSlots.put(loc, fp);
            } else {
                localsMap.put(loc, fp);
            }
        }
        for (VariableSymbol res : twrResources) {
            int flagIdx = st.addField("i1");
            st.resInitFlagIndices.put(res, flagIdx);
        }

        // Entry block: push trace frame (popped automatically on pollArcMark unwind), save bodyArcMark AFTER trace.node, load __state, branch to dispatchLbl
        cg.emitTraceFrameEntry(traceDisplayName, declPos, originMod, pollCtx);
        String bodyArcMarkVal = cg.arcGen.emitArcMark(pfn);
        pfn.emit("store ptr " + bodyArcMarkVal + ", ptr " + bodyArcMarkSlot);
        String stPtrEntry = emitFieldGep(st, 0, "sm.stp", pfn);
        String curSt = pfn.nextTemp("sm.st");
        pfn.emit(curSt + " = load i32, ptr " + stPtrEntry);
        pfn.emit("store i32 " + curSt + ", ptr " + dispatchSlot);
        pfn.emitTerminator("br label %" + dispatchLbl);

        // State 0: emit async body
        pfn.startBlock(state0Lbl);
        // Destructure prologue for parameters (if any)
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter rp = rawParams.get(i);
            Optional<SemanticModel.DestructureBinding> dBindOpt = model.getDestructureBinding(rp);
            if (dBindOpt.isPresent()) {
                VariableSymbol pSym = paramSymbols.get(i);
                String pAddr = cg.resolveVariableAddress(pSym, pollCtx);
                LlvmValue pVal = cg.loadSlot(pAddr, pSym.type(), "dpar", LlvmCodeGenerator.isPackedValueType(pSym.type()), pfn);
                cg.dummyGen.emitDestructurePrologue(dBindOpt.get(), pVal.operand(), pAddr, localsMap, pfn);
            }
        }

        boolean prevUnsafe = cg.currentlyUnsafe;
        cg.currentlyUnsafe = inUnsafe;
        cg.arcGen.pushTempContext(pollCtx);
        try {
            if (blockBody != null) {
                cg.emitStatementList(blockBody.statements(), pollCtx);
                if (!pfn.isTerminated()) {
                    if (logicalReturnType.isVoid()) {
                        emitCompleteReady(null, pollCtx);
                    } else {
                        emitCompleteReady(new LlvmValue(LlvmTypeMapper.map(promiseElemType), LlvmTypeMapper.zeroValue(promiseElemType), promiseElemType), pollCtx);
                    }
                }
            } else if (exprBody != null) {
                if (logicalReturnType.isVoid()) {
                    cg.arcGen.runInTempScope(pollCtx, () -> cg.eval(exprBody, pollCtx));
                    if (!pfn.isTerminated()) {
                        emitCompleteReady(null, pollCtx);
                    }
                } else {
                    LlvmValue resVal = cg.arcGen.evalInTempScopeAndRetain(
                            pollCtx, promiseElemType, false,
                            () -> cg.evalConverted(exprBody, promiseElemType, pollCtx)
                    );
                    if (!pfn.isTerminated()) {
                        emitCompleteReady(resVal, pollCtx);
                    }
                }
            }
        } finally {
            cg.arcGen.popTempContext();
            cg.currentlyUnsafe = prevUnsafe;
        }

        // Trailing dispatch block (+ outer setjmp/exception router if hasTry)
        String invalidLbl = pfn.nextLabel("async.invalid");
        pfn.startBlock(dispatchLbl);
        if (hasTry) {
            String onThrowLbl = pfn.nextLabel("async.on_throw");
            pfn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + pollExFrame + ")");
            String sj = pfn.nextTemp("async.sj");
            runtime.emitSetjmpCall(sj, pollExFrame, pfn);
            String isEx = pfn.nextTemp("async.isex");
            pfn.emit(isEx + " = icmp ne i32 " + sj + ", 0");
            pfn.emitTerminator("br i1 " + isEx + ", label %" + onThrowLbl + ", label %" + switchLbl);

            // Exception landing pad: route to active handler state or cleanup & rethrow
            pfn.startBlock(onThrowLbl);
            String caught = pfn.nextTemp("async.ex");
            pfn.emit(caught + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
            pfn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
            String hPtr = emitFieldGep(st, 1, "async.hp", pfn);
            String hVal = pfn.nextTemp("async.h");
            pfn.emit(hVal + " = load i32, ptr " + hPtr);
            String isUncaught = pfn.nextTemp("async.unc");
            String uncaughtLbl = pfn.nextLabel("async.uncaught");
            String routeHandlerLbl = pfn.nextLabel("async.route_handler");
            pfn.emit(isUncaught + " = icmp eq i32 " + hVal + ", 0");
            pfn.emitTerminator("br i1 " + isUncaught + ", label %" + uncaughtLbl + ", label %" + routeHandlerLbl);

            pfn.startBlock(uncaughtLbl);
            String stPtrUnc = emitFieldGep(st, 0, "async.ustp", pfn);
            pfn.emit("store i32 -1, ptr " + stPtrUnc);
            pfn.emit("call void @" + dropFnName + "(ptr %sm)");
            cg.arcGen.emitArcUnwindTo(pollArcMark, pfn);
            pfn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + caught + ")");
            pfn.emitTerminator("unreachable");

            pfn.startBlock(routeHandlerLbl);
            String pexPtr = emitFieldGep(st, 2, "async.pexp", pfn);
            String oldEx = pfn.nextTemp("async.oldex");
            pfn.emit(oldEx + " = load ptr, ptr " + pexPtr);
            pfn.emit("store ptr " + caught + ", ptr " + pexPtr);
            pfn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + oldEx + ")");
            pfn.emit("store i32 " + hVal + ", ptr " + dispatchSlot);
            pfn.emitTerminator("br label %" + dispatchLbl);
        } else {
            pfn.emitTerminator("br label %" + switchLbl);
        }

        // Master switch block
        pfn.startBlock(switchLbl);
        String swTarget = pfn.nextTemp("async.sw");
        pfn.emit(swTarget + " = load i32, ptr " + dispatchSlot);
        StringBuilder sw = new StringBuilder("switch i32 ").append(swTarget)
                .append(", label %").append(invalidLbl).append(" [");
        for (Map.Entry<Integer, String> entry : st.dispatchTable.entrySet()) {
            sw.append(" i32 ").append(entry.getKey()).append(", label %").append(entry.getValue());
        }
        sw.append(" ]");
        pfn.emitTerminator(sw.toString());

        // Invalid / completed re-poll trap
        pfn.startBlock(invalidLbl);
        if (hasTry) {
            pfn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + pollExFrame + ")");
        }
        cg.arcGen.emitArcUnwindTo(pollArcMark, pfn);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_STATE_EXCEPTION, "Promise polled after completion", pfn);

        // Now that all spill & await fields have been added to st.fieldLlvmTypes, emit struct definition & drop function!
        module.addTypeDefinition(structName + " = type { " + String.join(", ", st.fieldLlvmTypes) + " }");
        emitDropFunction(st);
        module.addFunction(pfn);

        return new StateMachineArtifacts(
                structName, dropFnName, pollFnName, itableRaw,
                thisFieldIdx, captureFieldIndices, paramFieldIndices
        );
    }

    private void emitDropFunction(AsyncStateContext st) {
        FunctionBuilder dfn = new FunctionBuilder("define internal void @" + st.dropFnName + "(ptr %sm)");
        for (int i = st.arcFields.size() - 1; i >= 0; i--) {
            AsyncStateContext.ArcFieldEntry entry = st.arcFields.get(i);
            String fp = dfn.nextTemp("ad.p");
            dfn.emit(fp + " = getelementptr " + st.smStructName + ", ptr %sm, i32 0, i32 " + entry.fieldIndex());
            if (entry.isBoxedCell()) {
                String cv = dfn.nextTemp("ad.c");
                dfn.emit(cv + " = load ptr, ptr " + fp);
                dfn.emit("store ptr null, ptr " + fp);
                dfn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + cv + ")");
            } else {
                boolean packed = LlvmCodeGenerator.isPackedValueType(entry.type());
                LlvmValue cur = cg.loadSlot(fp, entry.type(), "ad.v", packed, dfn);
                cg.emitStore(cur.llvmType(), LlvmTypeMapper.zeroValue(entry.type()), fp, packed, dfn);
                cg.arcGen.emitReleaseValue(cur.operand(), entry.type(), entry.isWeak(), dfn);
            }
        }
        dfn.emitTerminator("ret void");
        module.addFunction(dfn);
    }

    private String emitAllocateStateMachine(StateMachineArtifacts sm, FunctionBuilder fn) {
        String szPtr = fn.nextTemp("asm.szp");
        String sz = fn.nextTemp("asm.sz");
        String smPtr = fn.nextTemp("asm.ptr");
        fn.emit(szPtr + " = getelementptr " + sm.structName + ", ptr null, i32 1");
        fn.emit(sz + " = ptrtoint ptr " + szPtr + " to i64");
        fn.emit(smPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN + "(i64 " + sz + ", ptr @" + sm.dropFnName + ")");
        return smPtr;
    }

    private void storeParamIntoStateMachine(
            String structName,
            String smPtr,
            int fieldIdx,
            VariableSymbol pSym,
            String argVal,
            FunctionBuilder fn
    ) {
        boolean isWeak = pSym.modifiers().contains(TokenType.KW_WEAK);
        String fp = fn.nextTemp("asm.pp");
        fn.emit(fp + " = getelementptr " + structName + ", ptr " + smPtr + ", i32 0, i32 " + fieldIdx);
        if (model.isBoxedCaptureVariable(pSym)) {
            long cellSize = Math.max(1L, model.layout().sizeOf(pSym.type()).orElse(8L));
            String cellDrop = cg.arcGen.needsArc(pSym.type())
                    ? cg.arcGen.getSlotReleaseFnOperand(pSym.type(), isWeak) : "null";
            String cellPtr = fn.nextTemp("asm.pbox");
            fn.emit(cellPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                    + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
            cg.arcGen.emitRetainValue(argVal, pSym.type(), isWeak, fn);
            cg.emitStore(LlvmTypeMapper.map(pSym.type()), argVal, cellPtr, LlvmCodeGenerator.isPackedValueType(pSym.type()), fn);
            fn.emit("store ptr " + cellPtr + ", ptr " + fp);
        } else {
            cg.arcGen.emitRetainValue(argVal, pSym.type(), isWeak, fn);
            cg.emitStore(LlvmTypeMapper.map(pSym.type()), argVal, fp, LlvmCodeGenerator.isPackedValueType(pSym.type()), fn);
        }
    }

    private void storeCapturesIntoStateMachine(
            StateMachineArtifacts sm,
            String smPtr,
            boolean capturesThis,
            CompositeSemanticType thisOwner,
            List<VariableSymbol> captures,
            CodegenContext outerCtx
    ) {
        FunctionBuilder fn = outerCtx.fn();
        if (capturesThis && sm.thisFieldIdx >= 0) {
            String fp = fn.nextTemp("ab.thp");
            String thisLlvm = thisOwner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            fn.emit(fp + " = getelementptr " + sm.structName + ", ptr " + smPtr + ", i32 0, i32 " + sm.thisFieldIdx);
            if (thisOwner.isReferenceType()) {
                cg.arcGen.emitRetainValue(outerCtx.thisPtr, thisOwner, false, fn);
            }
            fn.emit("store " + thisLlvm + " " + outerCtx.thisPtr + ", ptr " + fp);
        }
        for (int i = 0; i < captures.size(); i++) {
            VariableSymbol cap = captures.get(i);
            int fIdx = sm.captureFieldIndices.get(i);
            String fp = fn.nextTemp("ab.cp");
            fn.emit(fp + " = getelementptr " + sm.structName + ", ptr " + smPtr + ", i32 0, i32 " + fIdx);
            boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
            if (model.isBoxedCaptureVariable(cap)) {
                String srcCellSlot = outerCtx.boxedLocalPtrSlots.get(cap);
                String cellPtr = fn.nextTemp("ab.cell");
                fn.emit(cellPtr + " = load ptr, ptr " + srcCellSlot);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + cellPtr + ")");
                fn.emit("store ptr " + cellPtr + ", ptr " + fp);
            } else {
                String srcAddr = cg.resolveVariableAddress(cap, outerCtx);
                LlvmValue val = cg.arcGen.emitLoadSlot(srcAddr, cap.type(), cap.name(), false, isWeakCap, false, fn);
                cg.arcGen.emitRetainValue(val.operand(), cap.type(), isWeakCap, fn);
                cg.emitStore(val.llvmType(), val.operand(), fp, LlvmCodeGenerator.isPackedValueType(cap.type()), fn);
            }
        }
    }

    // ==================== Await, Return, Local Decl, and Try Inside poll() ====================

    LlvmValue emitAwaitExpression(AwaitExpression expr, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        if (st == null) {
            throw new IllegalStateException("AwaitExpression outside async poll codegen at " + expr.pos());
        }
        SemanticModel.AwaitInfo info = model.getAwaitInfo(expr).orElseThrow(
                () -> new IllegalStateException("Missing AwaitInfo at " + expr.pos())
        );
        FunctionBuilder fn = ctx.fn();
        cg.ensureTypeDefinitionsFor(info.promiseType());
        cg.ensureTypeDefinitionsFor(info.pollType());

        // 1. Evaluate operand and convert to Promise<U> interface value ({ ptr, ptr })
        LlvmValue promVal = cg.evalConverted(expr.operand(), info.promiseType(), ctx);

        // 2. Store sub-promise into dedicated ARC field in %sm
        int subFieldIdx = st.addArcField(info.promiseType(), false, false);
        String subPtrInit = emitFieldGep(st, subFieldIdx, "aw.subp", fn);
        cg.arcGen.emitStoreManagedSlot(subPtrInit, info.promiseType(), promVal, false, false, true, fn);

        // 3. Allocate resume state ID & labels
        String resumeLbl = fn.nextLabel("await.resume");
        String pendingLbl = fn.nextLabel("await.pending");
        String readyLbl = fn.nextLabel("await.ready");
        int resumeStateId = st.allocateStateId(resumeLbl);

        // Branch directly into resumeLbl for the first poll attempt (zero extra state bounce!)
        fn.emitTerminator("br label %" + resumeLbl);

        // 4. Poll sub-promise inside resumeLbl (reached both on initial fallthrough and on resume via switch!)
        fn.startBlock(resumeLbl);
        String subPtrPoll = emitFieldGep(st, subFieldIdx, "aw.sub", fn);
        LlvmValue activeProm = cg.loadSlot(subPtrPoll, info.promiseType(), "aw.prom", false, fn);
        FunctionSymbol pollMethod = info.promiseType().resolveInstanceMethods("poll").getFirst();
        LlvmValue cxVal = new LlvmValue("ptr", st.cxParam, BuiltinTypes.TASK_CONTEXT);
        LlvmValue pollRes = cg.emitInterfaceMethodCall(info.promiseType(), pollMethod, activeProm, List.of(cxVal), null, fn);

        String isReady = fn.nextTemp("aw.rdy");
        fn.emit(isReady + " = extractvalue " + pollRes.llvmType() + " " + pollRes.operand() + ", 0");
        fn.emitTerminator("br i1 " + isReady + ", label %" + readyLbl + ", label %" + pendingLbl);

        // 5. Pending path: save resumeStateId, pop outer exframe, unwind pollArcMark, return Poll.pending()
        fn.startBlock(pendingLbl);
        String stPtrPend = emitFieldGep(st, 0, "aw.stp", fn);
        fn.emit("store i32 " + resumeStateId + ", ptr " + stPtrPend);
        if (st.hasTry) {
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + st.pollExFrame + ")");
        }
        cg.arcGen.emitArcUnwindTo(st.pollFnArcMark, fn);
        fn.emitTerminator("ret " + st.pollLlvmType + " zeroinitializer");

        // 6. Ready path: clear & release sub-promise slot, extract payload
        fn.startBlock(readyLbl);
        String subPtrDone = emitFieldGep(st, subFieldIdx, "aw.subd", fn);
        cg.arcGen.emitStoreZeroManagedSlot(subPtrDone, info.promiseType(), false, false, true, fn);
        if (info.resultType().isVoid()) {
            return LlvmValue.VOID;
        }
        String valLlvm = LlvmTypeMapper.map(info.resultType());
        String extracted = fn.nextTemp("aw.val");
        fn.emit(extracted + " = extractvalue " + pollRes.llvmType() + " " + pollRes.operand() + ", 1");
        // Note: pollRes itself is already tracked as an owned temp by emitInterfaceMethodCall!
        return new LlvmValue(valLlvm, extracted, info.resultType());
    }

    LlvmValue emitAsyncReturn(ReturnStatement stmt, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        if (stmt.value() == null) {
            cg.excGen.unwindCleanupsTo(0, ctx);
            if (!fn.isTerminated()) {
                emitCompleteReady(null, ctx);
            }
            return LlvmValue.VOID;
        }
        LlvmValue converted = cg.arcGen.evalInTempScopeAndRetain(
                ctx, st.promiseElemType, false,
                () -> cg.evalConverted(stmt.value(), st.promiseElemType, ctx)
        );
        if (fn.isTerminated()) {
            return LlvmValue.VOID;
        }
        // If there are cleanups (finally / TWR close) that might contain await or run code,
        // spill the +1 owned return value into %sm so it survives cleanups cleanly!
        boolean hasCleanups = ctx.cleanupDepth() > 0;
        SpillSlot retSpill = null;
        if (hasCleanups) {
            retSpill = spillValue(converted, ctx);
            // spillValue retained an extra +1; release the evalInTempScopeAndRetain +1 so %sm holds exact +1
            if (cg.arcGen.needsArc(st.promiseElemType)) {
                cg.arcGen.emitReleaseValue(converted.operand(), st.promiseElemType, false, fn);
            }
            cg.excGen.unwindCleanupsTo(0, ctx);
            if (fn.isTerminated()) {
                return LlvmValue.VOID;
            }
            String fp = emitFieldGep(st, retSpill.fieldIndex(), "ret.rp", fn);
            boolean packed = LlvmCodeGenerator.isPackedValueType(st.promiseElemType);
            converted = cg.loadSlot(fp, st.promiseElemType, "ret.v", packed, fn);
            if (cg.arcGen.needsArc(st.promiseElemType)) {
                // Transfer +1 ownership directly from %sm slot to the returned Poll<T> (zero slot so drop won't release it!)
                cg.emitStore(converted.llvmType(), LlvmTypeMapper.zeroValue(st.promiseElemType), fp, packed, fn);
            }
        }
        emitCompleteReady(converted, ctx);
        return LlvmValue.VOID;
    }

    private void emitCompleteReady(LlvmValue ownedValueOrNullForUnit, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        // Mark state = -1 (completed), release all state machine fields immediately, pop exframe, unwind temps
        String stPtr = emitFieldGep(st, 0, "done.stp", fn);
        fn.emit("store i32 -1, ptr " + stPtr);
        fn.emit("call void @" + st.dropFnName + "(ptr %sm)");
        if (st.hasTry) {
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + st.pollExFrame + ")");
        }
        cg.arcGen.emitArcUnwindTo(st.pollFnArcMark, fn);

        String p0 = fn.nextTemp("poll.r0");
        fn.emit(p0 + " = insertvalue " + st.pollLlvmType + " zeroinitializer, i1 true, 0");
        if (ownedValueOrNullForUnit == null) {
            fn.emitTerminator("ret " + st.pollLlvmType + " " + p0);
        } else {
            String p1 = fn.nextTemp("poll.r1");
            fn.emit(p1 + " = insertvalue " + st.pollLlvmType + " " + p0 + ", " + ownedValueOrNullForUnit.typed() + ", 1");
            fn.emitTerminator("ret " + st.pollLlvmType + " " + p1);
        }
    }

    LlvmValue emitAsyncLocalVarDecl(VariableDeclarationStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();
        for (VariableDeclarator declarator : stmt.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for async local '" + declarator.name().lexeme() + "'")
            );
            String llvmType = LlvmTypeMapper.map(sym.type());
            boolean isWeak = sym.modifiers().contains(TokenType.KW_WEAK);
            if (model.isBoxedCaptureVariable(sym)) {
                runtime.requireArcRuntime();
                String cellPtrSlot = ctx.boxedLocalPtrSlots.get(sym);
                long cellSize = Math.max(1L, model.layout().sizeOf(sym.type()).orElse(8L));
                String cellDrop = cg.arcGen.needsArc(sym.type())
                        ? cg.arcGen.getSlotReleaseFnOperand(sym.type(), isWeak) : "null";
                String cellPtr = fn.nextTemp(cg.sanitizeHint(sym.name()) + ".box");
                String cellAllocFn = cg.arcGen.needsArc(sym.type())
                        ? LlvmRuntimeEmitter.ARC_ALLOC_FN
                        : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN;
                fn.emit(cellPtr + " = call ptr @" + cellAllocFn + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
                // Release any old cell from previous loop iteration before storing new cell (+1 owned)
                String oldCell = fn.nextTemp("old.cell");
                fn.emit(oldCell + " = load ptr, ptr " + cellPtrSlot);
                fn.emit("store ptr " + cellPtr + ", ptr " + cellPtrSlot);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + oldCell + ")");
                if (declarator.initializer() != null) {
                    boolean packed = LlvmCodeGenerator.isPackedValueType(sym.type());
                    LlvmValue initVal = model.isZeroInitialized(declarator.initializer())
                            ? new LlvmValue(llvmType, LlvmTypeMapper.zeroValue(sym.type()), sym.type())
                            : cg.arcGen.evalInTempScopeAndRetain(ctx, sym.type(), isWeak, () -> cg.evalConverted(declarator.initializer(), sym.type(), ctx));
                    if (!fn.isTerminated()) {
                        String curCell = fn.nextTemp("cur.cell");
                        fn.emit(curCell + " = load ptr, ptr " + cellPtrSlot);
                        cg.emitStore(llvmType, initVal.operand(), curCell, packed, fn);
                    }
                }
                continue;
            }

            String slot = ctx.localAddresses.get(sym);
            boolean isVolatile = sym.modifiers().contains(TokenType.KW_VOLATILE);
            boolean packed = LlvmCodeGenerator.isPackedValueType(sym.type());
            if (declarator.initializer() != null) {
                LlvmValue initVal = model.isZeroInitialized(declarator.initializer())
                        ? new LlvmValue(llvmType, LlvmTypeMapper.zeroValue(sym.type()), sym.type())
                        : cg.arcGen.evalInTempScopeAndRetain(ctx, sym.type(), isWeak, () -> cg.evalConverted(declarator.initializer(), sym.type(), ctx));
                if (!fn.isTerminated()) {
                    if (isVolatile) {
                        cg.emitVolatileStoreSlot(slot, sym.type(), initVal, isWeak, true, fn);
                    } else {
                        // initVal already has +1 from evalInTempScopeAndRetain; release old loop value and store directly
                        if (cg.arcGen.needsArc(sym.type())) {
                            LlvmValue oldVal = cg.loadSlot(slot, sym.type(), "old.loc", packed, fn);
                            cg.emitStore(llvmType, initVal.operand(), slot, packed, fn);
                            cg.arcGen.emitReleaseValue(oldVal.operand(), sym.type(), isWeak, fn);
                        } else {
                            cg.emitStore(llvmType, initVal.operand(), slot, packed, fn);
                        }
                    }
                }
            } else if (cg.arcGen.needsArc(sym.type())) {
                cg.arcGen.emitStoreZeroManagedSlot(slot, sym.type(), isWeak, packed, true, fn);
            }
        }
        return LlvmValue.VOID;
    }

    // ==================== Async Try / Catch / Finally / Try-With-Resources ====================

    LlvmValue emitAsyncTryStatement(TryStatement stmt, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        int outerHandlerId = st.currentHandlerId;
        boolean hasOuterHandlers = !stmt.catchClauses().isEmpty() || stmt.hasFinally();

        String catchDispatchLbl = fn.nextLabel("atry.catch");
        String finallyNormLbl = stmt.hasFinally() ? fn.nextLabel("atry.fin.norm") : null;
        String finallyExLbl = stmt.hasFinally() ? fn.nextLabel("atry.fin.ex") : null;
        String afterTryLbl = fn.nextLabel("atry.after");
        boolean afterReachable = false;
        boolean finNormReachable = false;
        boolean finExReachable = false;

        int tryHandlerId = st.allocateStateId(catchDispatchLbl);

        // Prepare try-with-resources slots in %sm (if any)
        List<LlvmExceptionCodegen.ResourceSlot> resSlots = new ArrayList<>();
        if (stmt.hasResources()) {
            for (VariableDeclarationStatement resDecl : stmt.resources()) {
                VariableSymbol rSym = model.getTryResource(resDecl).orElseThrow(
                        () -> new IllegalStateException("Missing try-resource symbol at " + resDecl.pos())
                );
                String valSlot = ctx.localAddresses.get(rSym);
                int initIdx = st.resInitFlagIndices.get(rSym);
                String initFlagPtr = emitFieldGep(st, initIdx, "ares.initp", fn);
                fn.emit("store i1 false, ptr " + initFlagPtr);
                if (cg.arcGen.needsArc(rSym.type())) {
                    cg.arcGen.emitStoreZeroManagedSlot(valSlot, rSym.type(), rSym.modifiers().contains(TokenType.KW_WEAK), false, true, fn);
                }
                // Note: pass a fresh GEP on each use or entry-allocated GEP; let's emit entry GEP for initFlagPtr!
                String entryFlagPtr = fn.nextTemp("sm.rflag." + cg.sanitizeHint(rSym.name()));
                fn.emitEntryArcInit(entryFlagPtr + " = getelementptr " + st.smStructName + ", ptr %sm, i32 0, i32 " + initIdx);
                resSlots.add(new LlvmExceptionCodegen.ResourceSlot(rSym, valSlot, entryFlagPtr));
            }
        }

        // 1. Try body
        emitStoreHandlerState(tryHandlerId, ctx);
        if (stmt.hasFinally()) {
            ctx.pushCleanup(new CodegenContext.FinallyCleanup(stmt.finallyBlock()));
        }
        if (!resSlots.isEmpty()) {
            ctx.pushCleanup(new CodegenContext.ResourceCleanup(resSlots));
        }
        ctx.pushCleanup(new CodegenContext.AsyncHandlerRestore(outerHandlerId));
        try {
            if (!resSlots.isEmpty()) {
                for (int i = 0; i < stmt.resources().size(); i++) {
                    VariableDeclarationStatement resDecl = stmt.resources().get(i);
                    LlvmExceptionCodegen.ResourceSlot rSlot = resSlots.get(i);
                    VariableDeclarator declarator = resDecl.declarators().getFirst();
                    LlvmValue resVal = cg.arcGen.evalInTempScopeAndRetain(
                            ctx, rSlot.symbol().type(), rSlot.symbol().modifiers().contains(TokenType.KW_WEAK),
                            () -> cg.evalConverted(declarator.initializer(), rSlot.symbol().type(), ctx)
                    );
                    if (fn.isTerminated()) break;
                    boolean isWeak = rSlot.symbol().modifiers().contains(TokenType.KW_WEAK);
                    boolean packed = LlvmCodeGenerator.isPackedValueType(rSlot.symbol().type());
                    if (cg.arcGen.needsArc(rSlot.symbol().type())) {
                        LlvmValue oldVal = cg.loadSlot(rSlot.valueSlotPtr(), rSlot.symbol().type(), "old.res", packed, fn);
                        cg.emitStore(resVal.llvmType(), resVal.operand(), rSlot.valueSlotPtr(), packed, fn);
                        cg.arcGen.emitReleaseValue(oldVal.operand(), rSlot.symbol().type(), isWeak, fn);
                    } else {
                        cg.emitStore(resVal.llvmType(), resVal.operand(), rSlot.valueSlotPtr(), packed, fn);
                    }
                    fn.emit("store i1 true, ptr " + rSlot.initFlagPtr());
                }
            }
            if (!fn.isTerminated()) {
                cg.emitStatementList(stmt.tryBlock().statements(), ctx);
            }
        } finally {
            ctx.popCleanup(); // AsyncHandlerRestore
            if (!resSlots.isEmpty()) {
                ctx.popCleanup(); // ResourceCleanup
            }
            if (stmt.hasFinally()) {
                ctx.popCleanup(); // FinallyCleanup
            }
        }

        if (!fn.isTerminated()) {
            emitStoreHandlerState(outerHandlerId, ctx);
            if (!resSlots.isEmpty()) {
                cg.excGen.emitCloseResourcesReverse(resSlots, null, ctx);
            }
            if (!fn.isTerminated()) {
                if (stmt.hasFinally()) {
                    fn.emitTerminator("br label %" + finallyNormLbl);
                    finNormReachable = true;
                } else {
                    fn.emitTerminator("br label %" + afterTryLbl);
                    afterReachable = true;
                }
            }
        }

        // 2. Exception landing pad (reached via switch when poll.on_throw routes to tryHandlerId)
        fn.startBlock(catchDispatchLbl);
        emitStoreHandlerState(outerHandlerId, ctx);
        String pexPtr = emitFieldGep(st, 2, "atry.pexp", fn);
        if (!resSlots.isEmpty()) {
            cg.excGen.emitCloseResourcesReverse(resSlots, pexPtr, ctx);
        }

        if (!hasOuterHandlers) {
            // Pure try-with-resources: propagate pending exception to outerHandlerId (or rethrow)
            emitRethrowPendingEx(outerHandlerId, ctx);
        } else {
            for (int i = 0; i < stmt.catchClauses().size(); i++) {
                TryStatement.CatchClause clause = stmt.catchClauses().get(i);
                SemanticModel.CatchPlan plan = model.getCatchPlan(clause).orElseThrow(
                        () -> new IllegalStateException("Missing CatchPlan at " + clause.pos())
                );
                String matchedLbl = fn.nextLabel("acatch.body." + i);
                String nextCheckLbl = fn.nextLabel("acatch.next." + i);
                String curEx = fn.nextTemp("acatch.ex");
                String pexCheckPtr = emitFieldGep(st, 2, "acatch.pexp", fn);
                fn.emit(curEx + " = load ptr, ptr " + pexCheckPtr);

                runtime.requireOoIsClass();
                String matchAcc = null;
                for (CompositeSemanticType exType : plan.exceptionTypes()) {
                    cg.ooMeta.ensureTypeInfoDeclared(exType);
                    String isMatch = fn.nextTemp("acm");
                    fn.emit(isMatch + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_CLASS_FN
                            + "(ptr " + curEx + ", ptr @" + NameMangler.mangleTypeInfo(exType) + ")");
                    if (matchAcc == null) {
                        matchAcc = isMatch;
                    } else {
                        String comb = fn.nextTemp("acm.or");
                        fn.emit(comb + " = or i1 " + matchAcc + ", " + isMatch);
                        matchAcc = comb;
                    }
                }
                if (matchAcc == null) {
                    matchAcc = "false";
                }
                fn.emitTerminator("br i1 " + matchAcc + ", label %" + matchedLbl + ", label %" + nextCheckLbl);

                fn.startBlock(matchedLbl);
                VariableSymbol catchVar = plan.variableSymbol();
                String varSlot = ctx.localAddresses.get(catchVar);
                // Move ownership from __pending_ex into catchVar slot in %sm
                String moveExPtr = emitFieldGep(st, 2, "acatch.mp", fn);
                String movedEx = fn.nextTemp("acatch.mex");
                fn.emit(movedEx + " = load ptr, ptr " + moveExPtr);
                fn.emit("store ptr null, ptr " + moveExPtr);
                String oldCatchVar = fn.nextTemp("acatch.oldv");
                fn.emit(oldCatchVar + " = load ptr, ptr " + varSlot);
                fn.emit("store ptr " + movedEx + ", ptr " + varSlot);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + oldCatchVar + ")");

                if (stmt.hasFinally()) {
                    int catchFinHandlerId = st.allocateStateId(finallyExLbl);
                    emitStoreHandlerState(catchFinHandlerId, ctx);
                    ctx.pushCleanup(new CodegenContext.FinallyCleanup(stmt.finallyBlock()));
                    ctx.pushCleanup(new CodegenContext.AsyncHandlerRestore(outerHandlerId));
                    try {
                        cg.emitStatementList(clause.body().statements(), ctx);
                    } finally {
                        ctx.popCleanup();
                        ctx.popCleanup();
                    }
                    if (!fn.isTerminated()) {
                        emitStoreHandlerState(outerHandlerId, ctx);
                        fn.emitTerminator("br label %" + finallyNormLbl);
                        finNormReachable = true;
                    }
                    finExReachable = true;
                } else {
                    cg.emitStatementList(clause.body().statements(), ctx);
                    if (!fn.isTerminated()) {
                        fn.emitTerminator("br label %" + afterTryLbl);
                        afterReachable = true;
                    }
                }

                fn.startBlock(nextCheckLbl);
            }

            // No catch matched -> run finally (if any) then propagate pending exception
            if (stmt.hasFinally()) {
                fn.emitTerminator("br label %" + finallyExLbl);
                finExReachable = true;
            } else {
                emitRethrowPendingEx(outerHandlerId, ctx);
            }
        }

        // 3. Finally (normal path)
        if (stmt.hasFinally() && finNormReachable) {
            fn.startBlock(finallyNormLbl);
            emitStoreHandlerState(outerHandlerId, ctx);
            cg.emitStatementList(stmt.finallyBlock().statements(), ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + afterTryLbl);
                afterReachable = true;
            }
        }

        // 4. Finally (exception path)
        if (stmt.hasFinally() && finExReachable) {
            fn.startBlock(finallyExLbl);
            emitStoreHandlerState(outerHandlerId, ctx);
            // Save pending_ex to a dedicated spill slot in %sm so nested try inside finally can't clobber it!
            String fpPending = emitFieldGep(st, 2, "afin.pexp", fn);
            String savedEx = fn.nextTemp("afin.ex");
            fn.emit(savedEx + " = load ptr, ptr " + fpPending);
            fn.emit("store ptr null, ptr " + fpPending);
            int savedExIdx = st.addArcField(BuiltinTypes.THROWABLE, false, false);
            String savedSlot = emitFieldGep(st, savedExIdx, "afin.sp", fn);
            fn.emit("store ptr " + savedEx + ", ptr " + savedSlot);

            cg.emitStatementList(stmt.finallyBlock().statements(), ctx);
            if (!fn.isTerminated()) {
                String savedSlotReload = emitFieldGep(st, savedExIdx, "afin.srp", fn);
                String reEx = fn.nextTemp("afin.reex");
                fn.emit(reEx + " = load ptr, ptr " + savedSlotReload);
                fn.emit("store ptr null, ptr " + savedSlotReload);
                String fpPending2 = emitFieldGep(st, 2, "afin.pexp2", fn);
                fn.emit("store ptr " + reEx + ", ptr " + fpPending2);
                emitRethrowPendingEx(outerHandlerId, ctx);
            }
        }

        // Restore compile-time handler ID before continuing after try
        st.currentHandlerId = outerHandlerId;
        if (afterReachable) {
            fn.startBlock(afterTryLbl);
        }
        return LlvmValue.VOID;
    }

    private void emitRethrowPendingEx(int outerHandlerId, CodegenContext ctx) {
        AsyncStateContext st = ctx.asyncState;
        FunctionBuilder fn = ctx.fn();
        if (outerHandlerId > 0) {
            fn.emit("store i32 " + outerHandlerId + ", ptr " + st.dispatchSlot);
            fn.emitTerminator("br label %" + st.switchLbl);
        } else {
            String pexPtr = emitFieldGep(st, 2, "are.pexp", fn);
            String ex = fn.nextTemp("are.ex");
            fn.emit(ex + " = load ptr, ptr " + pexPtr);
            fn.emit("store ptr null, ptr " + pexPtr);
            String stPtr = emitFieldGep(st, 0, "are.stp", fn);
            fn.emit("store i32 -1, ptr " + stPtr);
            fn.emit("call void @" + st.dropFnName + "(ptr %sm)");
            if (st.hasTry) {
                fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + st.pollExFrame + ")");
            }
            cg.arcGen.emitArcUnwindTo(st.pollFnArcMark, fn);
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + ex + ")");
            fn.emitTerminator("unreachable");
        }
    }

    // ==================== AST Pre-Scanners (Locals & Await Detection) ====================

    private void collectBodyLocals(Statement stmt, Set<VariableSymbol> locals, Set<VariableSymbol> twrResources) {
        if (stmt == null) return;
        switch (stmt) {
            case BlockStatement b -> {
                for (Statement s : b.statements()) collectBodyLocals(s, locals, twrResources);
            }
            case SafetyBlockStatement sb -> collectBodyLocals(sb.body(), locals, twrResources);
            case VariableDeclarationStatement v -> {
                for (VariableDeclarator d : v.declarators()) {
                    model.getVariableDeclaration(d).ifPresent(locals::add);
                    if (d.initializer() != null) collectExprLocals(d.initializer(), locals, twrResources);
                }
            }
            case ExpressionStatement e -> collectExprLocals(e.expression(), locals, twrResources);
            case IfStatement i -> {
                if (i.isConst()) {
                    Optional<Boolean> dec = model.getConstIfDecision(i);
                    if (dec.isPresent()) {
                        if (dec.get()) {
                            collectBodyLocals(i.thenBranch(), locals, twrResources);
                        } else {
                            collectBodyLocals(i.elseBranch(), locals, twrResources);
                        }
                        break;
                    }
                }
                collectExprLocals(i.condition(), locals, twrResources);
                collectBodyLocals(i.thenBranch(), locals, twrResources);
                collectBodyLocals(i.elseBranch(), locals, twrResources);
            }
            case WhileStatement w -> {
                collectExprLocals(w.condition(), locals, twrResources);
                collectBodyLocals(w.body(), locals, twrResources);
                collectBodyLocals(w.elseBody(), locals, twrResources);
            }
            case DoWhileStatement d -> {
                collectBodyLocals(d.body(), locals, twrResources);
                collectExprLocals(d.condition(), locals, twrResources);
            }
            case ForStatement f -> {
                collectBodyLocals(f.initializer(), locals, twrResources);
                collectExprLocals(f.condition(), locals, twrResources);
                for (Expression u : f.updates()) collectExprLocals(u, locals, twrResources);
                collectBodyLocals(f.body(), locals, twrResources);
            }
            case ForEachStatement fe -> {
                collectExprLocals(fe.iterable(), locals, twrResources);
                if (fe.hasIndex()) {
                    model.getVariableDeclaration(fe.indexDeclarator()).ifPresent(locals::add);
                }
                model.getVariableDeclaration(fe.elementDeclarator()).ifPresent(locals::add);
                collectBodyLocals(fe.body(), locals, twrResources);
            }
            case SwitchStatement sw -> {
                collectExprLocals(sw.condition(), locals, twrResources);
                for (SwitchCase c : sw.cases()) {
                    for (Expression ce : c.expressions()) collectExprLocals(ce, locals, twrResources);
                    model.getSwitchTypePatternPlan(c).ifPresent(plan -> {
                        if (plan.bindingSymbol() != null) {
                            locals.add(plan.bindingSymbol());
                        }
                    });
                    if (c.hasGuard()) collectExprLocals(c.guard(), locals, twrResources);
                    for (Statement cs : c.statements()) collectBodyLocals(cs, locals, twrResources);
                }
            }
            case LabeledStatement l -> collectBodyLocals(l.statement(), locals, twrResources);
            case ReturnStatement r -> collectExprLocals(r.value(), locals, twrResources);
            case ThrowStatement t -> collectExprLocals(t.expression(), locals, twrResources);
            case YieldStatement y -> collectExprLocals(y.expression(), locals, twrResources);
            case SynchronizedStatement s -> {
                collectExprLocals(s.lockExpression(), locals, twrResources);
                collectBodyLocals(s.body(), locals, twrResources);
            }
            case TryStatement t -> {
                for (VariableDeclarationStatement res : t.resources()) {
                    model.getTryResource(res).ifPresent(sym -> {
                        locals.add(sym);
                        twrResources.add(sym);
                    });
                    for (VariableDeclarator d : res.declarators()) {
                        if (d.initializer() != null) collectExprLocals(d.initializer(), locals, twrResources);
                    }
                }
                collectBodyLocals(t.tryBlock(), locals, twrResources);
                for (TryStatement.CatchClause c : t.catchClauses()) {
                    model.getCatchPlan(c).ifPresent(cp -> locals.add(cp.variableSymbol()));
                    collectBodyLocals(c.body(), locals, twrResources);
                }
                collectBodyLocals(t.finallyBlock(), locals, twrResources);
            }
            default -> {
            }
        }
    }

    private void collectExprLocals(Expression expr, Set<VariableSymbol> locals, Set<VariableSymbol> twrResources) {
        if (expr == null) return;
        switch (expr) {
            case AwaitExpression aw -> collectExprLocals(aw.operand(), locals, twrResources);
            case AsyncBlockExpression _, LambdaExpression _ -> {
                // Separate state machine / closure
            }
            case BlockExpression b -> {
                for (Statement s : b.statements()) collectBodyLocals(s, locals, twrResources);
            }
            case SafetyBlockExpression sb -> {
                for (Statement s : sb.statements()) collectBodyLocals(s, locals, twrResources);
            }
            case BinaryExpression b -> {
                collectExprLocals(b.left(), locals, twrResources);
                collectExprLocals(b.right(), locals, twrResources);
            }
            case UnaryExpression u -> collectExprLocals(u.operand(), locals, twrResources);
            case AssignmentExpression a -> {
                collectExprLocals(a.target(), locals, twrResources);
                collectExprLocals(a.value(), locals, twrResources);
            }
            case TernaryExpression t -> {
                collectExprLocals(t.condition(), locals, twrResources);
                collectExprLocals(t.thenBranch(), locals, twrResources);
                collectExprLocals(t.elseBranch(), locals, twrResources);
            }
            case CallExpression c -> {
                collectExprLocals(c.callee(), locals, twrResources);
                for (Expression a : c.arguments()) collectExprLocals(a, locals, twrResources);
            }
            case MemberAccessExpression m -> collectExprLocals(m.object(), locals, twrResources);
            case IndexExpression i -> {
                collectExprLocals(i.target(), locals, twrResources);
                for (Expression ix : i.indices()) collectExprLocals(ix, locals, twrResources);
            }
            case SliceExpression s -> {
                collectExprLocals(s.target(), locals, twrResources);
                collectExprLocals(s.start(), locals, twrResources);
                collectExprLocals(s.end(), locals, twrResources);
            }
            case CastExpression c -> collectExprLocals(c.expression(), locals, twrResources);
            case NullAssertionExpression n -> collectExprLocals(n.expression(), locals, twrResources);
            case PipelineExpression p -> {
                collectExprLocals(p.left(), locals, twrResources);
                collectExprLocals(p.right(), locals, twrResources);
            }
            case TypeCheckExpression tc -> {
                collectExprLocals(tc.expression(), locals, twrResources);
                model.getPatternBinding(tc).ifPresent(locals::add);
            }
            case AsBindingExpression ab -> {
                collectExprLocals(ab.expression(), locals, twrResources);
                model.getPatternBinding(ab).ifPresent(locals::add);
            }
            case NewObjectExpression no -> {
                for (Expression a : no.arguments()) collectExprLocals(a, locals, twrResources);
            }
            case NewArrayExpression na -> {
                for (Expression d : na.dimensions()) collectExprLocals(d, locals, twrResources);
            }
            case NewValueExpression nv -> collectExprLocals(nv.value(), locals, twrResources);
            case NewBraceExpression nb -> collectExprLocals(nb.initializer(), locals, twrResources);
            case InitializerExpression in -> {
                for (var f : in.fields()) collectExprLocals(f.value(), locals, twrResources);
            }
            case DummyLiteralExpression dl -> {
                for (var f : dl.fields()) collectExprLocals(f.value(), locals, twrResources);
            }
            case StringInterpolationExpression si -> {
                for (Expression e : si.expressions()) collectExprLocals(e, locals, twrResources);
            }
            case SwapExpression sw -> collectExprLocals(sw.executor(), locals, twrResources);
            default -> {
            }
        }
    }

    static boolean containsAwait(Expression expr) {
        if (expr == null) return false;
        return switch (expr) {
            case AwaitExpression _ -> true;
            case AsyncBlockExpression _, LambdaExpression _ -> false; // inner boundary
            case BinaryExpression b -> containsAwait(b.left()) || containsAwait(b.right());
            case UnaryExpression u -> containsAwait(u.operand());
            case AssignmentExpression a -> containsAwait(a.target()) || containsAwait(a.value());
            case TernaryExpression t -> containsAwait(t.condition()) || containsAwait(t.thenBranch()) || containsAwait(t.elseBranch());
            case CallExpression c -> containsAwait(c.callee()) || c.arguments().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
            case MemberAccessExpression m -> containsAwait(m.object());
            case IndexExpression i -> containsAwait(i.target()) || i.indices().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
            case SliceExpression s -> containsAwait(s.target()) || containsAwait(s.start()) || containsAwait(s.end());
            case CastExpression c -> containsAwait(c.expression());
            case NullAssertionExpression n -> containsAwait(n.expression());
            case PipelineExpression p -> containsAwait(p.left()) || containsAwait(p.right());
            case TypeCheckExpression tc -> containsAwait(tc.expression());
            case AsBindingExpression ab -> containsAwait(ab.expression());
            case HasCheckExpression hc -> containsAwait(hc.expression());
            case NewObjectExpression no -> no.arguments().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
            case NewArrayExpression na -> na.dimensions().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
            case NewValueExpression nv -> containsAwait(nv.value());
            case NewBraceExpression nb -> containsAwait(nb.initializer());
            case InitializerExpression in -> in.fields().stream().anyMatch(f -> containsAwait(f.value()));
            case DummyLiteralExpression dl -> dl.fields().stream().anyMatch(f -> containsAwait(f.value()));
            case StringInterpolationExpression si -> si.expressions().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
            case BlockExpression b -> b.statements().stream().anyMatch(LlvmAsyncCodegen::containsAwaitStmt);
            case SafetyBlockExpression sb -> sb.statements().stream().anyMatch(LlvmAsyncCodegen::containsAwaitStmt);
            case SwapExpression sw -> containsAwait(sw.executor());
            default -> false;
        };
    }

    static boolean containsAwaitStmt(Statement stmt) {
        if (stmt == null) return false;
        return switch (stmt) {
            case BlockStatement b -> b.statements().stream().anyMatch(LlvmAsyncCodegen::containsAwaitStmt);
            case SafetyBlockStatement sb -> containsAwaitStmt(sb.body());
            case ExpressionStatement e -> containsAwait(e.expression());
            case VariableDeclarationStatement v -> v.declarators().stream().anyMatch(d -> containsAwait(d.initializer()));
            case IfStatement i -> containsAwait(i.condition()) || containsAwaitStmt(i.thenBranch()) || containsAwaitStmt(i.elseBranch());
            case WhileStatement w -> containsAwait(w.condition()) || containsAwaitStmt(w.body()) || containsAwaitStmt(w.elseBody());
            case DoWhileStatement d -> containsAwaitStmt(d.body()) || containsAwait(d.condition());
            case ForStatement f -> containsAwaitStmt(f.initializer()) || containsAwait(f.condition())
                    || f.updates().stream().anyMatch(LlvmAsyncCodegen::containsAwait) || containsAwaitStmt(f.body());
            case ForEachStatement fe -> containsAwait(fe.iterable()) || containsAwaitStmt(fe.body());
            case SwitchStatement sw -> containsAwait(sw.condition()) || sw.cases().stream().anyMatch(c ->
                    c.expressions().stream().anyMatch(LlvmAsyncCodegen::containsAwait)
                            || (c.hasGuard() && containsAwait(c.guard()))
                            || c.statements().stream().anyMatch(LlvmAsyncCodegen::containsAwaitStmt));
            case LabeledStatement l -> containsAwaitStmt(l.statement());
            case ReturnStatement r -> containsAwait(r.value());
            case ThrowStatement t -> containsAwait(t.expression());
            case YieldStatement y -> containsAwait(y.expression());
            case TryStatement t -> t.resources().stream().anyMatch(LlvmAsyncCodegen::containsAwaitStmt)
                    || containsAwaitStmt(t.tryBlock())
                    || t.catchClauses().stream().anyMatch(c -> containsAwaitStmt(c.body()))
                    || containsAwaitStmt(t.finallyBlock());
            default -> false;
        };
    }
}
