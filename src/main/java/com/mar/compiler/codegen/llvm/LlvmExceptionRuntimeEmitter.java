package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.StringSemanticType;

import java.util.Locale;

/**
 * Emits the portable LLVM IR exception and shadow-stack trace runtime:
 * <ul>
 *   <li>Lightweight per-thread shadow call stack ({@code @__mar_trace_top} + {@code %__mar_trace_frame})
 *       allocated directly on the native stack with zero heap overhead on the normal path;</li>
 *   <li>On-demand stack trace capture ({@code @__mar_capture_stack_trace}), recursive formatting with
 *       {@code Suppressed:} and {@code Caused by:} chains ({@code @__mar_format_stack_trace_rec}),
 *       and portable {@code stderr} output ({@code @__mar_write_stderr});</li>
 *   <li>Portable {@code _setjmp}/{@code longjmp} exception frames, {@code @__mar_throw},
 *       {@code @__mar_throw_builtin}, and {@code @__mar_uncaught_exception}.</li>
 * </ul>
 * Package-private collaborator of {@link LlvmRuntimeEmitter}.
 */
final class LlvmExceptionRuntimeEmitter {

    static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private static final int MAX_TRACE_DEPTH = 256;
    private static final int MAX_FORMAT_CAUSE_DEPTH = 16;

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
        // { ptr prev, ptr fnNamePtr, i64 fnNameLen, ptr modNamePtr, i64 modNameLen, i32 line }
        module.addTypeDefinition(LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE + " = type { ptr, ptr, i64, ptr, i64, i32 }");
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
        if (IS_WINDOWS) {
            module.declareExtern("_setjmp", "declare i32 @_setjmp(ptr, ptr) returns_twice");
        } else {
            module.declareExtern("_setjmp", "declare i32 @_setjmp(ptr) returns_twice");
        }
        module.declareExtern("longjmp", "declare void @longjmp(ptr, i32) noreturn");
    }

    void emitSetjmpCall(String resultTemp, String framePtr, FunctionBuilder fn) {
        declareExceptionFrameType();
        declareSetjmpAndLongjmp();
        if (IS_WINDOWS) {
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
    }

    // ==================== Full Exception + Stack Trace Runtime ====================

    void emitExceptionRuntimeHelpers() {
        declareTraceFrameType();
        declareExceptionFrameType();
        declareSetjmpAndLongjmp();
        runtime.requireArcRuntime();
        runtime.requireStrConcat();
        runtime.requireI64ToStr();
        runtime.declareCalloc();
        runtime.declareStrlen();
        runtime.declareExit();
        cg.requireBuiltinType(BuiltinTypes.STACK_TRACE_ELEMENT);
        cg.requireBuiltinType(BuiltinTypes.THROWABLE);
        cg.requireBuiltinType(BuiltinTypes.NULL_POINTER_EXCEPTION);

        // Thread-local exception stacks so every OS thread maintains an independent try/catch chain
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_TOP_GLOBAL, true, false, "thread_local global ptr null");
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_CURRENT_GLOBAL, true, false, "thread_local global ptr null");

        emitWriteStderrHelper();
        emitCaptureStackTraceHelper();
        emitFormatStackTraceRecHelper();
        emitExPushHelper();
        emitExPopHelper();
        emitUncaughtExceptionHelper();
        emitThrowHelper();
        emitThrowBuiltinHelper();
    }

    private void emitWriteStderrHelper() {
        if (IS_WINDOWS) {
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
        if (IS_WINDOWS) {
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

    private void emitCaptureStackTraceHelper() {
        String traceTy = LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE;
        String tLlvm = BuiltinTypes.THROWABLE.llvmTypeName();
        String steLlvm = BuiltinTypes.STACK_TRACE_ELEMENT.llvmTypeName();
        long steSize = BuiltinTypes.STACK_TRACE_ELEMENT.sizeBytes();
        int stFieldIdx = BuiltinTypes.THROWABLE_STACK_TRACE_FIELD.fieldIndex();

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN, "ptr %ex", false, true, false)
        );
        String isNull = fn.nextTemp("isn");
        String doneLbl = fn.nextLabel("cst.done");
        String clearOldLbl = fn.nextLabel("cst.clear");
        String countInitLbl = fn.nextLabel("cst.cinit");
        String countCondLbl = fn.nextLabel("cst.ccond");
        String countBodyLbl = fn.nextLabel("cst.cbody");
        String allocLbl = fn.nextLabel("cst.alloc");
        String fillInitLbl = fn.nextLabel("cst.finit");
        String fillCondLbl = fn.nextLabel("cst.fcond");
        String fillBodyLbl = fn.nextLabel("cst.fbody");
        String storeLbl = fn.nextLabel("cst.store");

        fn.emit(isNull + " = icmp eq ptr %ex, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + clearOldLbl);

        // 1. Release any previously captured stackTrace slice buffer
        fn.startBlock(clearOldLbl);
        String stPtr = fn.nextTemp("st.ptr");
        String oldSlice = fn.nextTemp("st.old");
        String oldBuf = fn.nextTemp("st.obuf");
        fn.emit(stPtr + " = getelementptr " + tLlvm + ", ptr %ex, i32 0, i32 " + stFieldIdx);
        fn.emit(oldSlice + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + stPtr);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + stPtr);
        fn.emit(oldBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + oldSlice + ", 0");
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + oldBuf + ")");
        fn.emitTerminator("br label %" + countInitLbl);

        // 2. Count frames on @__mar_trace_top (capped at MAX_TRACE_DEPTH)
        fn.startBlock(countInitLbl);
        String curSlot = fn.emitEntryAlloca("ptr", "cur");
        String cntSlot = fn.emitEntryAlloca("i64", "cnt");
        String top0 = fn.nextTemp("top0");
        fn.emit(top0 + " = load ptr, ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("store ptr " + top0 + ", ptr " + curSlot);
        fn.emit("store i64 0, ptr " + cntSlot);
        fn.emitTerminator("br label %" + countCondLbl);

        fn.startBlock(countCondLbl);
        String cPtr = fn.nextTemp("cp"), cCnt = fn.nextTemp("cc");
        String nonNull = fn.nextTemp("nn"), belowCap = fn.nextTemp("bc"), keepGoing = fn.nextTemp("kg");
        fn.emit(cPtr + " = load ptr, ptr " + curSlot);
        fn.emit(cCnt + " = load i64, ptr " + cntSlot);
        fn.emit(nonNull + " = icmp ne ptr " + cPtr + ", null");
        fn.emit(belowCap + " = icmp ult i64 " + cCnt + ", " + MAX_TRACE_DEPTH);
        fn.emit(keepGoing + " = and i1 " + nonNull + ", " + belowCap);
        fn.emitTerminator("br i1 " + keepGoing + ", label %" + countBodyLbl + ", label %" + allocLbl);

        fn.startBlock(countBodyLbl);
        String nxt = fn.nextTemp("nxt"), nCnt = fn.nextTemp("nc");
        fn.emit(nxt + " = load ptr, ptr " + cPtr);
        fn.emit(nCnt + " = add i64 " + cCnt + ", 1");
        fn.emit("store ptr " + nxt + ", ptr " + curSlot);
        fn.emit("store i64 " + nCnt + ", ptr " + cntSlot);
        fn.emitTerminator("br label %" + countCondLbl);

        // 3. Allocate ARC buffer for N StackTraceElement structs (all strings are static globals -> drop fn = null)
        fn.startBlock(allocLbl);
        String total = fn.nextTemp("total");
        String hasAny = fn.nextTemp("hany");
        fn.emit(total + " = load i64, ptr " + cntSlot);
        fn.emit(hasAny + " = icmp ugt i64 " + total + ", 0");
        fn.emitTerminator("br i1 " + hasAny + ", label %" + fillInitLbl + ", label %" + doneLbl);

        fn.startBlock(fillInitLbl);
        String totalBytes = fn.nextTemp("tbytes");
        String arrBuf = fn.nextTemp("abuf");
        String allocOk = fn.nextTemp("aok");
        fn.emit(totalBytes + " = mul i64 " + total + ", " + steSize);
        fn.emit(arrBuf + " = call ptr @" + LlvmRuntimeEmitter.ARC_TRY_ALLOC_AUX_FN
                + "(i64 " + totalBytes + ", ptr null, i64 " + total + ")");
        fn.emit(allocOk + " = icmp ne ptr " + arrBuf + ", null");
        String idxSlot = fn.emitEntryAlloca("i64", "idx");
        fn.emit("store ptr " + top0 + ", ptr " + curSlot);
        fn.emit("store i64 0, ptr " + idxSlot);
        fn.emitTerminator("br i1 " + allocOk + ", label %" + fillCondLbl + ", label %" + doneLbl);

        fn.startBlock(fillCondLbl);
        String fi = fn.nextTemp("fi"), more = fn.nextTemp("fmore");
        fn.emit(fi + " = load i64, ptr " + idxSlot);
        fn.emit(more + " = icmp ult i64 " + fi + ", " + total);
        fn.emitTerminator("br i1 " + more + ", label %" + fillBodyLbl + ", label %" + storeLbl);

        fn.startBlock(fillBodyLbl);
        String fp = fn.nextTemp("fp");
        String fnPP = fn.nextTemp("fnpp"), fnLP = fn.nextTemp("fnlp");
        String modPP = fn.nextTemp("mpp"), modLP = fn.nextTemp("mlp");
        String lineP = fn.nextTemp("lnp");
        String fnPtrVal = fn.nextTemp("fnp"), fnLenVal = fn.nextTemp("fnl");
        String modPtrVal = fn.nextTemp("mp"), modLenVal = fn.nextTemp("ml");
        String lineVal = fn.nextTemp("ln");
        String dstElem = fn.nextTemp("de");
        String dstFn = fn.nextTemp("dfn"), dstMod = fn.nextTemp("dmod"), dstLine = fn.nextTemp("dln");
        fn.emit(fp + " = load ptr, ptr " + curSlot);
        fn.emit(fnPP + " = getelementptr " + traceTy + ", ptr " + fp + ", i32 0, i32 1");
        fn.emit(fnLP + " = getelementptr " + traceTy + ", ptr " + fp + ", i32 0, i32 2");
        fn.emit(modPP + " = getelementptr " + traceTy + ", ptr " + fp + ", i32 0, i32 3");
        fn.emit(modLP + " = getelementptr " + traceTy + ", ptr " + fp + ", i32 0, i32 4");
        fn.emit(lineP + " = getelementptr " + traceTy + ", ptr " + fp + ", i32 0, i32 5");
        fn.emit(fnPtrVal + " = load ptr, ptr " + fnPP);
        fn.emit(fnLenVal + " = load i64, ptr " + fnLP);
        fn.emit(modPtrVal + " = load ptr, ptr " + modPP);
        fn.emit(modLenVal + " = load i64, ptr " + modLP);
        fn.emit(lineVal + " = load i32, ptr " + lineP);

        String fnSlice = LlvmRuntimeEmitter.packSlice(fn, fnPtrVal, fnLenVal, "fns");
        String modSlice = LlvmRuntimeEmitter.packSlice(fn, modPtrVal, modLenVal, "mods");

        fn.emit(dstElem + " = getelementptr " + steLlvm + ", ptr " + arrBuf + ", i64 " + fi);
        fn.emit(dstFn + " = getelementptr " + steLlvm + ", ptr " + dstElem + ", i32 0, i32 " + BuiltinTypes.STE_FUNCTION_FIELD.fieldIndex());
        fn.emit(dstMod + " = getelementptr " + steLlvm + ", ptr " + dstElem + ", i32 0, i32 " + BuiltinTypes.STE_MODULE_FIELD.fieldIndex());
        fn.emit(dstLine + " = getelementptr " + steLlvm + ", ptr " + dstElem + ", i32 0, i32 " + BuiltinTypes.STE_LINE_FIELD.fieldIndex());
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fnSlice + ", ptr " + dstFn);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + modSlice + ", ptr " + dstMod);
        fn.emit("store i32 " + lineVal + ", ptr " + dstLine);

        String fNext = fn.nextTemp("fnxt"), fiNext = fn.nextTemp("finxt");
        fn.emit(fNext + " = load ptr, ptr " + fp);
        fn.emit(fiNext + " = add i64 " + fi + ", 1");
        fn.emit("store ptr " + fNext + ", ptr " + curSlot);
        fn.emit("store i64 " + fiNext + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + fillCondLbl);

        fn.startBlock(storeLbl);
        String finalSlice = LlvmRuntimeEmitter.packSlice(fn, arrBuf, total, "st.fin");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + finalSlice + ", ptr " + stPtr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitFormatStackTraceRecHelper() {
        String tLlvm = BuiltinTypes.THROWABLE.llvmTypeName();
        String steLlvm = BuiltinTypes.STACK_TRACE_ELEMENT.llvmTypeName();
        String steToStr = NameMangler.mangleMemberFunction(
                BuiltinTypes.STACK_TRACE_ELEMENT, BuiltinTypes.STE_TO_STRING, false, false
        );
        int toStrSlot = OoLayoutBuilder.findClassVtableSlotIndex(
                BuiltinTypes.THROWABLE, BuiltinTypes.THROWABLE_TO_STRING
        );
        int causeIdx = BuiltinTypes.THROWABLE_CAUSE_FIELD.fieldIndex();
        int supIdx = BuiltinTypes.THROWABLE_SUPPRESSED_FIELD.fieldIndex();
        int stIdx = BuiltinTypes.THROWABLE_STACK_TRACE_FIELD.fieldIndex();

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(
                        LlvmTypeMapper.SLICE_LLVM_TYPE,
                        LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN,
                        "ptr %ex, i32 %depth, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %prefix",
                        false, true, false
                )
        );
        String isNull = fn.nextTemp("isn");
        String emptyLbl = fn.nextLabel("fst.empty");
        String workLbl = fn.nextLabel("fst.work");
        fn.emit(isNull + " = icmp eq ptr %ex, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + emptyLbl + ", label %" + workLbl);

        fn.startBlock(emptyLbl);
        LlvmValue emptyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
        fn.emitTerminator("ret " + emptyStr.typed());

        fn.startBlock(workLbl);
        String accSlot = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "acc");
        // Header: <prefix><ex.toString()>\n
        String vt = fn.nextTemp("vt"), slotPtr = fn.nextTemp("slot"), toStrFn = fn.nextTemp("tsfn"), ts = fn.nextTemp("ts");
        fn.emit(vt + " = load ptr, ptr %ex");
        fn.emit(slotPtr + " = getelementptr ptr, ptr " + vt + ", i64 " + toStrSlot);
        fn.emit(toStrFn + " = load ptr, ptr " + slotPtr);
        fn.emit(ts + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + toStrFn + "(ptr %ex)");

        LlvmValue nl = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("\n"), fn);
        String h1 = fn.nextTemp("h1"), h2 = fn.nextTemp("h2");
        fn.emit(h1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %prefix, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + ts + ")");
        cg.arcGen.emitReleaseValue(ts, StringSemanticType.INSTANCE, false, fn);
        fn.emit(h2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + h1 + ", " + nl.typed() + ")");
        cg.arcGen.emitReleaseValue(h1, StringSemanticType.INSTANCE, false, fn);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + h2 + ", ptr " + accSlot);

        // Append each stack frame: "    <elem.toString()>\n"
        String stFieldP = fn.nextTemp("stp"), stVal = fn.nextTemp("stv"), stBuf = fn.nextTemp("stb"), stLen = fn.nextTemp("stl");
        fn.emit(stFieldP + " = getelementptr " + tLlvm + ", ptr %ex, i32 0, i32 " + stIdx);
        fn.emit(stVal + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + stFieldP);
        fn.emit(stBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + stVal + ", 0");
        fn.emit(stLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + stVal + ", 1");

        String iSlot = fn.emitEntryAlloca("i64", "fi");
        fn.emit("store i64 0, ptr " + iSlot);
        String fCondLbl = fn.nextLabel("fst.fc");
        String fBodyLbl = fn.nextLabel("fst.fb");
        String afterFramesLbl = fn.nextLabel("fst.afterf");
        fn.emitTerminator("br label %" + fCondLbl);

        fn.startBlock(fCondLbl);
        String i = fn.nextTemp("i"), moreF = fn.nextTemp("mf");
        fn.emit(i + " = load i64, ptr " + iSlot);
        fn.emit(moreF + " = icmp ult i64 " + i + ", " + stLen);
        fn.emitTerminator("br i1 " + moreF + ", label %" + fBodyLbl + ", label %" + afterFramesLbl);

        fn.startBlock(fBodyLbl);
        LlvmValue indent = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("    "), fn);
        String ep = fn.nextTemp("ep"), lineStr = fn.nextTemp("lstr");
        String a0 = fn.nextTemp("a0"), a1 = fn.nextTemp("a1"), a2 = fn.nextTemp("a2"), a3 = fn.nextTemp("a3");
        fn.emit(ep + " = getelementptr " + steLlvm + ", ptr " + stBuf + ", i64 " + i);
        fn.emit(lineStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + steToStr + "(ptr " + ep + ")");
        fn.emit(a0 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
        fn.emit(a1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0 + ", " + indent.typed() + ")");
        cg.arcGen.emitReleaseValue(a0, StringSemanticType.INSTANCE, false, fn);
        fn.emit(a2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a1 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + lineStr + ")");
        cg.arcGen.emitReleaseValue(a1, StringSemanticType.INSTANCE, false, fn);
        cg.arcGen.emitReleaseValue(lineStr, StringSemanticType.INSTANCE, false, fn);
        fn.emit(a3 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a2 + ", " + nl.typed() + ")");
        cg.arcGen.emitReleaseValue(a2, StringSemanticType.INSTANCE, false, fn);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a3 + ", ptr " + accSlot);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + iSlot);
        fn.emitTerminator("br label %" + fCondLbl);

        // Suppressed & Cause (guarded by depth < MAX_FORMAT_CAUSE_DEPTH)
        fn.startBlock(afterFramesLbl);
        String canRecurse = fn.nextTemp("crec");
        String supInitLbl = fn.nextLabel("fst.sinit");
        String doneLbl = fn.nextLabel("fst.done");
        fn.emit(canRecurse + " = icmp slt i32 %depth, " + MAX_FORMAT_CAUSE_DEPTH);
        fn.emitTerminator("br i1 " + canRecurse + ", label %" + supInitLbl + ", label %" + doneLbl);

        fn.startBlock(supInitLbl);
        String nextDepth = fn.nextTemp("ndep");
        fn.emit(nextDepth + " = add i32 %depth, 1");
        String supFP = fn.nextTemp("supfp"), supVal = fn.nextTemp("supv"), supBuf = fn.nextTemp("supb"), supLen = fn.nextTemp("supl");
        fn.emit(supFP + " = getelementptr " + tLlvm + ", ptr %ex, i32 0, i32 " + supIdx);
        fn.emit(supVal + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + supFP);
        fn.emit(supBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + supVal + ", 0");
        fn.emit(supLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + supVal + ", 1");
        String siSlot = fn.emitEntryAlloca("i64", "si");
        fn.emit("store i64 0, ptr " + siSlot);
        String sCondLbl = fn.nextLabel("fst.sc");
        String sBodyLbl = fn.nextLabel("fst.sb");
        String causeChkLbl = fn.nextLabel("fst.cchk");
        fn.emitTerminator("br label %" + sCondLbl);

        fn.startBlock(sCondLbl);
        String si = fn.nextTemp("si"), moreS = fn.nextTemp("ms");
        fn.emit(si + " = load i64, ptr " + siSlot);
        fn.emit(moreS + " = icmp ult i64 " + si + ", " + supLen);
        fn.emitTerminator("br i1 " + moreS + ", label %" + sBodyLbl + ", label %" + causeChkLbl);

        fn.startBlock(sBodyLbl);
        LlvmValue supPrefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("    Suppressed: "), fn);
        String sep = fn.nextTemp("sep"), supEx = fn.nextTemp("supex"), supStr = fn.nextTemp("supstr");
        String sa0 = fn.nextTemp("sa0"), sa1 = fn.nextTemp("sa1"), nsi = fn.nextTemp("nsi");
        fn.emit(sep + " = getelementptr ptr, ptr " + supBuf + ", i64 " + si);
        fn.emit(supEx + " = load ptr, ptr " + sep);
        fn.emit(supStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN
                + "(ptr " + supEx + ", i32 " + nextDepth + ", " + supPrefix.typed() + ")");
        fn.emit(sa0 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
        fn.emit(sa1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sa0 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + supStr + ")");
        cg.arcGen.emitReleaseValue(sa0, StringSemanticType.INSTANCE, false, fn);
        cg.arcGen.emitReleaseValue(supStr, StringSemanticType.INSTANCE, false, fn);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sa1 + ", ptr " + accSlot);
        fn.emit(nsi + " = add i64 " + si + ", 1");
        fn.emit("store i64 " + nsi + ", ptr " + siSlot);
        fn.emitTerminator("br label %" + sCondLbl);

        // Cause chain
        fn.startBlock(causeChkLbl);
        String cFP = fn.nextTemp("cfp"), causeVal = fn.nextTemp("cval"), hasCause = fn.nextTemp("hc");
        String causeBodyLbl = fn.nextLabel("fst.cbody");
        fn.emit(cFP + " = getelementptr " + tLlvm + ", ptr %ex, i32 0, i32 " + causeIdx);
        fn.emit(causeVal + " = load ptr, ptr " + cFP);
        fn.emit(hasCause + " = icmp ne ptr " + causeVal + ", null");
        fn.emitTerminator("br i1 " + hasCause + ", label %" + causeBodyLbl + ", label %" + doneLbl);

        fn.startBlock(causeBodyLbl);
        LlvmValue causePrefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("Caused by: "), fn);
        String cStr = fn.nextTemp("cstr"), ca0 = fn.nextTemp("ca0"), ca1 = fn.nextTemp("ca1");
        fn.emit(cStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN
                + "(ptr " + causeVal + ", i32 " + nextDepth + ", " + causePrefix.typed() + ")");
        fn.emit(ca0 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
        fn.emit(ca1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + ca0 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cStr + ")");
        cg.arcGen.emitReleaseValue(ca0, StringSemanticType.INSTANCE, false, fn);
        cg.arcGen.emitReleaseValue(cStr, StringSemanticType.INSTANCE, false, fn);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + ca1 + ", ptr " + accSlot);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String result = fn.nextTemp("res");
        fn.emit(result + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + result);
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
        LlvmValue prefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("Uncaught exception: "), fn);
        String formatted = fn.nextTemp("fmt");
        String buf = fn.nextTemp("buf");
        String len = fn.nextTemp("len");
        fn.emit(formatted + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN
                + "(ptr %ex, i32 0, " + prefix.typed() + ")");
        fn.emit(buf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted + ", 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted + ", 1");
        fn.emit("call void @" + LlvmRuntimeEmitter.WRITE_STDERR_FN + "(ptr " + buf + ", i64 " + len + ")");
        cg.arcGen.emitReleaseValue(formatted, StringSemanticType.INSTANCE, false, fn);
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
        fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %ex)");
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
        String throwableLlvm = BuiltinTypes.THROWABLE.llvmTypeName();

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_THROW_BUILTIN_FN, "ptr %vtable, ptr %cstrMsg", false, true, false)
        );
        String obj = fn.nextTemp("ex.obj");
        String msgLen = fn.nextTemp("ex.mlen");
        String msgFieldPtr = fn.nextTemp("ex.mptr");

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
        fn.emit(msgFieldPtr + " = getelementptr " + throwableLlvm + ", ptr " + obj + ", i32 0, i32 "
                + BuiltinTypes.THROWABLE_MESSAGE_FIELD.fieldIndex());
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packedMsg + ", ptr " + msgFieldPtr);
        fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr " + obj + ")");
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
