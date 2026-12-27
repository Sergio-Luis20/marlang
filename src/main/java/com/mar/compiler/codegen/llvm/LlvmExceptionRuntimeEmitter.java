package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.StringSemanticType;

import java.util.List;

/**
 * Emits the portable LLVM IR exception and shadow-stack trace runtime:
 * <ul>
 *   <li>Lightweight per-thread shadow call stack ({@code @__mar_trace_top} + {@code %__mar_trace_frame})
 *       allocated directly on the native stack with zero heap overhead on the normal path;</li>
 *   <li>Minimal C-ABI inspection hooks consumed by {@code core/throwable.mar}
 *       ({@code @__mar_trace_depth}, {@code @__mar_trace_fn}, {@code @__mar_trace_mod},
 *       {@code @__mar_trace_file}, {@code @__mar_trace_line}, and {@code @__mar_write_stderr});</li>
 *   <li>Portable {@code _setjmp}/{@code longjmp} exception frames, {@code @__mar_throw},
 *       {@code @__mar_throw_builtin}, and {@code @__mar_uncaught_exception}.</li>
 * </ul>
 * Package-private collaborator of {@link LlvmRuntimeEmitter}.
 */
final class LlvmExceptionRuntimeEmitter {

    private static final int MAX_TRACE_DEPTH = 256;

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    private boolean emittedFrameType = false;
    private boolean emittedTraceFrameType = false;
    private boolean emittedSetjmpDecl = false;

    LlvmExceptionRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
    }

    void declareTraceFrameType() {
        if (emittedTraceFrameType) {
            return;
        }
        emittedTraceFrameType = true;
        // { ptr prev, ptr fnNamePtr, i64 fnNameLen, ptr modNamePtr, i64 modNameLen, ptr fileNamePtr, i32 line }
        module.addTypeDefinition(LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE + " = type { ptr, ptr, i64, ptr, i64, ptr, i32 }");
    }

    void declareExceptionFrameType() {
        if (emittedFrameType) {
            return;
        }
        emittedFrameType = true;
        // 20 x <2 x i64> = 320 bytes with natural 16-byte alignment (required by Windows x64 _setjmp movdqa),
        // followed by prev frame pointer and saved ARC cleanup stack top pointer.
        module.addTypeDefinition(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + " = type { [20 x <2 x i64>], ptr, ptr }");
    }

    void declareSetjmpAndLongjmp() {
        if (emittedSetjmpDecl) {
            return;
        }
        emittedSetjmpDecl = true;
        if (cg.targetPlatform().isWindows()) {
            module.declareExtern("_setjmp", "declare i32 @_setjmp(ptr, ptr) returns_twice");
        } else {
            module.declareExtern("_setjmp", "declare i32 @_setjmp(ptr) returns_twice");
        }
        module.declareExtern("longjmp", "declare void @longjmp(ptr, i32) noreturn");
    }

    void emitSetjmpCall(String resultTemp, String framePtr, FunctionBuilder fn) {
        declareExceptionFrameType();
        declareSetjmpAndLongjmp();
        if (cg.targetPlatform().isWindows()) {
            fn.emit(resultTemp + " = call i32 @_setjmp(ptr " + framePtr + ", ptr null)");
        } else {
            fn.emit(resultTemp + " = call i32 @_setjmp(ptr " + framePtr + ")");
        }
    }

    void emitThrowBuiltin(CompositeSemanticType exceptionClass, String message, FunctionBuilder fn) {
        runtime.requireExceptionRuntime();
        cg.requireBuiltinType(exceptionClass);
        StringGlobal msgStr = module.internString(message);
        String vtableName = "@" + NameMangler.mangleVtable(exceptionClass);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_BUILTIN_FN
                + "(ptr " + vtableName + ", ptr " + msgStr.globalName() + ")");
        fn.emitTerminator("unreachable");
    }

    // ==================== Lightweight Shadow Call Stack Helpers ====================

    void emitTraceRuntimeHelpers() {
        declareTraceFrameType();
        cg.addGlobalDef(LlvmRuntimeEmitter.TRACE_TOP_GLOBAL, true, false, "thread_local global ptr null");

        // @__mar_trace_pop_frame(ptr %frame): restores @__mar_trace_top = %frame->prev
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.TRACE_POP_FRAME_FN, "ptr %frame", false, true, false)
        );
        String prev = fn.nextTemp("prev");
        fn.emit(prev + " = load ptr, ptr %frame");
        fn.emit("store ptr " + prev + ", ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emitTerminator("ret void");
        module.addFunction(fn);

        emitTraceDepthHelper();
        emitTracePtrFieldHelper(LlvmRuntimeEmitter.TRACE_FN_FN, 1);
        emitTracePtrFieldHelper(LlvmRuntimeEmitter.TRACE_MOD_FN, 3);
        emitTracePtrFieldHelper(LlvmRuntimeEmitter.TRACE_FILE_FN, 5);
        emitTraceLineHelper();
    }

    private void emitTraceDepthHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", LlvmRuntimeEmitter.TRACE_DEPTH_FN, "", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("ptr", "cur");
        String cntSlot = fn.emitEntryAlloca("i64", "cnt");
        String top0 = fn.nextTemp("top0");
        fn.emit(top0 + " = load ptr, ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("store ptr " + top0 + ", ptr " + curSlot);
        fn.emit("store i64 0, ptr " + cntSlot);

        String condLbl = fn.nextLabel("td.cond");
        String bodyLbl = fn.nextLabel("td.body");
        String doneLbl = fn.nextLabel("td.done");
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String cur = fn.nextTemp("cur");
        String cnt = fn.nextTemp("cnt");
        String notNull = fn.nextTemp("nn");
        String underCap = fn.nextTemp("uc");
        String keep = fn.nextTemp("keep");
        fn.emit(cur + " = load ptr, ptr " + curSlot);
        fn.emit(cnt + " = load i64, ptr " + cntSlot);
        fn.emit(notNull + " = icmp ne ptr " + cur + ", null");
        fn.emit(underCap + " = icmp ult i64 " + cnt + ", " + MAX_TRACE_DEPTH);
        fn.emit(keep + " = and i1 " + notNull + ", " + underCap);
        fn.emitTerminator("br i1 " + keep + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String nextCur = fn.nextTemp("next");
        String nextCnt = fn.nextTemp("ncnt");
        fn.emit(nextCur + " = load ptr, ptr " + cur);
        fn.emit(nextCnt + " = add i64 " + cnt + ", 1");
        fn.emit("store ptr " + nextCur + ", ptr " + curSlot);
        fn.emit("store i64 " + nextCnt + ", ptr " + cntSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(doneLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = load i64, ptr " + cntSlot);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    private void emitTracePtrFieldHelper(String helperName, int fieldIdx) {
        String traceTy = LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE;
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", helperName, "i64 %index", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("ptr", "cur");
        String remSlot = fn.emitEntryAlloca("i64", "rem");
        String top0 = fn.nextTemp("top0");
        fn.emit(top0 + " = load ptr, ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("store ptr " + top0 + ", ptr " + curSlot);
        fn.emit("store i64 %index, ptr " + remSlot);

        String loopLbl = fn.nextLabel("tf.loop");
        String checkIdxLbl = fn.nextLabel("tf.chk");
        String stepLbl = fn.nextLabel("tf.step");
        String foundLbl = fn.nextLabel("tf.found");
        String nullLbl = fn.nextLabel("tf.null");
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("cur");
        String isNull = fn.nextTemp("isn");
        fn.emit(cur + " = load ptr, ptr " + curSlot);
        fn.emit(isNull + " = icmp eq ptr " + cur + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkIdxLbl);

        fn.startBlock(checkIdxLbl);
        String rem = fn.nextTemp("rem");
        String isZero = fn.nextTemp("isz");
        fn.emit(rem + " = load i64, ptr " + remSlot);
        fn.emit(isZero + " = icmp eq i64 " + rem + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + foundLbl + ", label %" + stepLbl);

        fn.startBlock(stepLbl);
        String prev = fn.nextTemp("prev");
        String nrem = fn.nextTemp("nrem");
        fn.emit(prev + " = load ptr, ptr " + cur);
        fn.emit(nrem + " = sub i64 " + rem + ", 1");
        fn.emit("store ptr " + prev + ", ptr " + curSlot);
        fn.emit("store i64 " + nrem + ", ptr " + remSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(foundLbl);
        String fldPtr = fn.nextTemp("fp");
        String val = fn.nextTemp("val");
        fn.emit(fldPtr + " = getelementptr " + traceTy + ", ptr " + cur + ", i32 0, i32 " + fieldIdx);
        fn.emit(val + " = load ptr, ptr " + fldPtr);
        fn.emitTerminator("ret ptr " + val);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitTraceLineHelper() {
        String traceTy = LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE;
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i32", LlvmRuntimeEmitter.TRACE_LINE_FN, "i64 %index", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("ptr", "cur");
        String remSlot = fn.emitEntryAlloca("i64", "rem");
        String top0 = fn.nextTemp("top0");
        fn.emit(top0 + " = load ptr, ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("store ptr " + top0 + ", ptr " + curSlot);
        fn.emit("store i64 %index, ptr " + remSlot);

        String loopLbl = fn.nextLabel("tl.loop");
        String checkIdxLbl = fn.nextLabel("tl.chk");
        String stepLbl = fn.nextLabel("tl.step");
        String foundLbl = fn.nextLabel("tl.found");
        String nullLbl = fn.nextLabel("tl.null");
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("cur");
        String isNull = fn.nextTemp("isn");
        fn.emit(cur + " = load ptr, ptr " + curSlot);
        fn.emit(isNull + " = icmp eq ptr " + cur + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkIdxLbl);

        fn.startBlock(checkIdxLbl);
        String rem = fn.nextTemp("rem");
        String isZero = fn.nextTemp("isz");
        fn.emit(rem + " = load i64, ptr " + remSlot);
        fn.emit(isZero + " = icmp eq i64 " + rem + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + foundLbl + ", label %" + stepLbl);

        fn.startBlock(stepLbl);
        String prev = fn.nextTemp("prev");
        String nrem = fn.nextTemp("nrem");
        fn.emit(prev + " = load ptr, ptr " + cur);
        fn.emit(nrem + " = sub i64 " + rem + ", 1");
        fn.emit("store ptr " + prev + ", ptr " + curSlot);
        fn.emit("store i64 " + nrem + ", ptr " + remSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(foundLbl);
        String lnPtr = fn.nextTemp("lp");
        String ln = fn.nextTemp("ln");
        fn.emit(lnPtr + " = getelementptr " + traceTy + ", ptr " + cur + ", i32 0, i32 6");
        fn.emit(ln + " = load i32, ptr " + lnPtr);
        fn.emitTerminator("ret i32 " + ln);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret i32 0");
        module.addFunction(fn);
    }

    // ==================== Full Exception Runtime ====================

    void emitExceptionRuntimeHelpers() {
        declareTraceFrameType();
        declareExceptionFrameType();
        declareSetjmpAndLongjmp();
        runtime.requireArcRuntime();
        runtime.declareStrlen();
        runtime.declareExit();
        cg.requireBuiltinType(BuiltinTypes.STACK_TRACE_ELEMENT);
        cg.requireBuiltinType(BuiltinTypes.THROWABLE);
        cg.requireBuiltinType(BuiltinTypes.NULL_POINTER_EXCEPTION);

        // Thread-local exception stacks so every OS thread maintains an independent try/catch chain
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_TOP_GLOBAL, true, false, "thread_local global ptr null");
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_CURRENT_GLOBAL, true, false, "thread_local global ptr null");

        emitWriteStderrHelper();
        emitExPushHelper();
        emitExPopHelper();
        emitUncaughtExceptionHelper();
        emitThrowHelper();
        emitThrowBuiltinHelper();
    }

    private void emitWriteStderrHelper() {
        if (cg.targetPlatform().isWindows()) {
            module.declareExtern("_write", "declare i32 @_write(i32, ptr, i32)");
        } else {
            module.declareExtern("write", "declare i64 @write(i32, ptr, i64)");
        }

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.WRITE_STDERR_FN, "ptr %buf, i64 %len", false, true, false)
        );
        String okPtr = fn.nextTemp("okp");
        String okLen = fn.nextTemp("okl");
        String ok = fn.nextTemp("ok");
        String writeLbl = fn.nextLabel("se.write");
        String doneLbl = fn.nextLabel("se.done");

        fn.emit(okPtr + " = icmp ne ptr %buf, null");
        fn.emit(okLen + " = icmp sgt i64 %len, 0");
        fn.emit(ok + " = and i1 " + okPtr + ", " + okLen);
        fn.emitTerminator("br i1 " + ok + ", label %" + writeLbl + ", label %" + doneLbl);

        fn.startBlock(writeLbl);
        if (cg.targetPlatform().isWindows()) {
            String len32 = fn.nextTemp("l32");
            fn.emit(len32 + " = trunc i64 %len to i32");
            fn.emit("call i32 @_write(i32 2, ptr %buf, i32 " + len32 + ")");
        } else {
            fn.emit("call i64 @write(i32 2, ptr %buf, i64 %len)");
        }
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitExPushHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_PUSH_FN, "ptr %frame", false, true, false)
        );
        String prev = fn.nextTemp("prev");
        String prevSlot = fn.nextTemp("prev.slot");
        String arcTop = fn.nextTemp("arc.top");
        String arcSlot = fn.nextTemp("arc.slot");
        fn.emit(prev + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_TOP_GLOBAL);
        fn.emit(prevSlot + " = getelementptr " + LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + ", ptr %frame, i32 0, i32 1");
        fn.emit("store ptr " + prev + ", ptr " + prevSlot);
        fn.emit(arcTop + " = load ptr, ptr @" + LlvmRuntimeEmitter.ARC_TOP_GLOBAL);
        fn.emit(arcSlot + " = getelementptr " + LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + ", ptr %frame, i32 0, i32 2");
        fn.emit("store ptr " + arcTop + ", ptr " + arcSlot);
        fn.emit("store ptr %frame, ptr @" + LlvmRuntimeEmitter.EX_TOP_GLOBAL);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitExPopHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_POP_FN, "ptr %frame", false, true, false)
        );
        String prevSlot = fn.nextTemp("prev.slot");
        String prev = fn.nextTemp("prev");
        fn.emit(prevSlot + " = getelementptr " + LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + ", ptr %frame, i32 0, i32 1");
        fn.emit(prev + " = load ptr, ptr " + prevSlot);
        fn.emit("store ptr " + prev + ", ptr @" + LlvmRuntimeEmitter.EX_TOP_GLOBAL);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitUncaughtExceptionHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_UNCAUGHT_FN, "ptr %ex", false, true, false)
        );
        StringGlobal prefix = module.internString("Uncaught exception: ");
        fn.emit("call void @" + LlvmRuntimeEmitter.WRITE_STDERR_FN
                + "(ptr " + prefix.globalName() + ", i64 " + prefix.utf8ByteLength() + ")");

        LlvmValue formatted = cg.emitClassMethodCall(
                BuiltinTypes.THROWABLE,
                BuiltinTypes.THROWABLE_FORMAT_STACK_TRACE,
                "%ex",
                List.of(),
                null,
                fn
        );
        String buf = fn.nextTemp("buf");
        String len = fn.nextTemp("len");
        fn.emit(buf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted.operand() + ", 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted.operand() + ", 1");
        fn.emit("call void @" + LlvmRuntimeEmitter.WRITE_STDERR_FN + "(ptr " + buf + ", i64 " + len + ")");
        cg.arcGen.emitReleaseValue(formatted.operand(), StringSemanticType.INSTANCE, false, fn);
        fn.emit("call void @exit(i32 1)");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitThrowHelper() {
        StringGlobal nullMsg = module.internString("Cannot throw null");
        String npeVt = "@" + NameMangler.mangleVtable(BuiltinTypes.NULL_POINTER_EXCEPTION);
        String tLlvm = BuiltinTypes.THROWABLE.llvmTypeName();
        int stIdx = BuiltinTypes.THROWABLE_STACK_TRACE_FIELD.fieldIndex();

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_THROW_FN, "ptr %ex", false, true, false)
        );
        String isNull = fn.nextTemp("ex.null");
        String nullLbl = fn.nextLabel("throw.null");
        String ensureTraceLbl = fn.nextLabel("throw.trace");
        String captureLbl = fn.nextLabel("throw.cap");
        String checkTopLbl = fn.nextLabel("throw.top");
        String uncaughtLbl = fn.nextLabel("throw.uncaught");
        String unwindLbl = fn.nextLabel("throw.unwind");

        fn.emit(isNull + " = icmp eq ptr %ex, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + ensureTraceLbl);

        fn.startBlock(nullLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_BUILTIN_FN + "(ptr " + npeVt + ", ptr " + nullMsg.globalName() + ")");
        fn.emitTerminator("unreachable");

        // Capture stack trace on demand if not yet captured (before unwinding the shadow stack!)
        fn.startBlock(ensureTraceLbl);
        String stFP = fn.nextTemp("stfp"), stCur = fn.nextTemp("stcur"), stLen = fn.nextTemp("stlen"), noTrace = fn.nextTemp("notr");
        fn.emit(stFP + " = getelementptr " + tLlvm + ", ptr %ex, i32 0, i32 " + stIdx);
        fn.emit(stCur + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + stFP);
        fn.emit(stLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + stCur + ", 1");
        fn.emit(noTrace + " = icmp eq i64 " + stLen + ", 0");
        fn.emitTerminator("br i1 " + noTrace + ", label %" + captureLbl + ", label %" + checkTopLbl);

        fn.startBlock(captureLbl);
        LlvmValue capRet = cg.emitClassMethodCall(
                BuiltinTypes.THROWABLE,
                BuiltinTypes.THROWABLE_FILL_IN_STACK_TRACE,
                "%ex",
                List.of(),
                null,
                fn
        );
        cg.arcGen.emitReleaseValue(capRet.operand(), BuiltinTypes.THROWABLE, false, fn);
        fn.emitTerminator("br label %" + checkTopLbl);

        fn.startBlock(checkTopLbl);
        String top = fn.nextTemp("top");
        String topNull = fn.nextTemp("top.null");
        fn.emit(top + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_TOP_GLOBAL);
        fn.emit(topNull + " = icmp eq ptr " + top + ", null");
        fn.emitTerminator("br i1 " + topNull + ", label %" + uncaughtLbl + ", label %" + unwindLbl);

        fn.startBlock(uncaughtLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_UNCAUGHT_FN + "(ptr %ex)");
        fn.emitTerminator("unreachable");

        fn.startBlock(unwindLbl);
        String prevSlot = fn.nextTemp("prev.slot");
        String prev = fn.nextTemp("prev");
        String arcSlot = fn.nextTemp("arc.slot");
        String savedArcTop = fn.nextTemp("arc.saved");
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr %ex)");
        fn.emit(prevSlot + " = getelementptr " + LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + ", ptr " + top + ", i32 0, i32 1");
        fn.emit(prev + " = load ptr, ptr " + prevSlot);
        fn.emit(arcSlot + " = getelementptr " + LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE + ", ptr " + top + ", i32 0, i32 2");
        fn.emit(savedArcTop + " = load ptr, ptr " + arcSlot);
        fn.emit("store ptr " + prev + ", ptr @" + LlvmRuntimeEmitter.EX_TOP_GLOBAL);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_UNWIND_TO_FN + "(ptr " + savedArcTop + ")");
        fn.emit("store ptr %ex, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        fn.emit("call void @longjmp(ptr " + top + ", i32 1)");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitThrowBuiltinHelper() {
        long throwableSize = BuiltinTypes.THROWABLE.sizeBytes();
        String ctorMangled = NameMangler.mangleMemberFunction(
                BuiltinTypes.THROWABLE, BuiltinTypes.THROWABLE_CTOR_MSG, true, false
        );

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_THROW_BUILTIN_FN, "ptr %vtable, ptr %cstrMsg", false, true, false)
        );
        String obj = fn.nextTemp("ex.obj");
        String msgLen = fn.nextTemp("ex.mlen");

        String oomLbl = fn.nextLabel("ex.oom");
        String initLbl = fn.nextLabel("ex.init");
        String isNull = fn.nextTemp("ex.null");
        String dropOp = cg.arcGen.getDropFnOperand(BuiltinTypes.THROWABLE);
        fn.emit(obj + " = call ptr @" + LlvmRuntimeEmitter.ARC_TRY_ALLOC_FN + "(i64 " + throwableSize + ", ptr " + dropOp + ")");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + oomLbl + ", label %" + initLbl);

        fn.startBlock(oomLbl);
        fn.emit("call void @exit(i32 1)");
        fn.emitTerminator("unreachable");

        fn.startBlock(initLbl);
        fn.emit("store ptr %vtable, ptr " + obj);
        fn.emit(msgLen + " = call i64 @strlen(ptr %cstrMsg)");
        String packedMsg = LlvmRuntimeEmitter.packSlice(fn, "%cstrMsg", msgLen, "ex.msg");
        fn.emit("call void @" + ctorMangled + "(ptr " + obj + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packedMsg + ")");

        String exSlot = fn.emitEntryAlloca("ptr", "ex.slot");
        String exNode = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "ex.node");
        fn.emit("store ptr " + obj + ", ptr " + exSlot);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                + "(ptr " + exNode + ", ptr " + exSlot + ", ptr @" + LlvmRuntimeEmitter.ARC_SLOT_RELEASE_PTR_FN + ")");
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + obj + ")");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }
}
