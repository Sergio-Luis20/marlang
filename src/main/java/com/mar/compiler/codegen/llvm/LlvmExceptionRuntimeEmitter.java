package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.type.CompositeSemanticType;

import java.util.Locale;

/**
 * Emits the portable LLVM IR exception runtime (frame stack backed by {@code _setjmp}/{@code longjmp},
 * {@code __mar_throw}, {@code __mar_throw_builtin}, and {@code __mar_uncaught_exception}).
 * Package-private collaborator of {@link LlvmRuntimeEmitter}.
 */
final class LlvmExceptionRuntimeEmitter {

    static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    private boolean emittedFrameType = false;
    private boolean emittedSetjmpDecl = false;

    LlvmExceptionRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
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

    void emitExceptionRuntimeHelpers() {
        declareExceptionFrameType();
        declareSetjmpAndLongjmp();
        runtime.requireArcRuntime();
        runtime.declareCalloc();
        runtime.declareStrlen();
        runtime.declarePrintf();
        runtime.declareFflush();
        runtime.declareExit();
        cg.requireBuiltinType(BuiltinTypes.THROWABLE);
        cg.requireBuiltinType(BuiltinTypes.NULL_POINTER_EXCEPTION);

        // Thread-local exception stacks so every OS thread maintains an independent try/catch chain
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_TOP_GLOBAL, true, false, "thread_local global ptr null");
        cg.addGlobalDef(LlvmRuntimeEmitter.EX_CURRENT_GLOBAL, true, false, "thread_local global ptr null");

        emitExPushHelper();
        emitExPopHelper();
        emitUncaughtExceptionHelper();
        emitThrowHelper();
        emitThrowBuiltinHelper();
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
        StringGlobal fmt = module.internString("Uncaught exception: %.*s\n");
        int toStrSlot = OoLayoutBuilder.findClassVtableSlotIndex(
                BuiltinTypes.THROWABLE, BuiltinTypes.THROWABLE_TO_STRING
        );

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_UNCAUGHT_FN, "ptr %ex", false, true, false)
        );
        String vt = fn.nextTemp("vt");
        String slotPtr = fn.nextTemp("slot");
        String toStrFn = fn.nextTemp("tostr.fn");
        String strVal = fn.nextTemp("str");
        String buf = fn.nextTemp("buf");
        String len64 = fn.nextTemp("len64");
        String len32 = fn.nextTemp("len32");
        fn.emit(vt + " = load ptr, ptr %ex");
        fn.emit(slotPtr + " = getelementptr ptr, ptr " + vt + ", i64 " + toStrSlot);
        fn.emit(toStrFn + " = load ptr, ptr " + slotPtr);
        fn.emit(strVal + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + toStrFn + "(ptr %ex)");
        fn.emit(buf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strVal + ", 0");
        fn.emit(len64 + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strVal + ", 1");
        fn.emit(len32 + " = trunc i64 " + len64 + " to i32");
        fn.emit("call i32 (ptr, ...) @printf(ptr " + fmt.globalName() + ", i32 " + len32 + ", ptr " + buf + ")");
        fn.emit("call i32 @fflush(ptr null)");
        fn.emit("call void @exit(i32 1)");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitThrowHelper() {
        StringGlobal nullMsg = module.internString("Cannot throw null");
        String npeVt = "@" + NameMangler.mangleVtable(BuiltinTypes.NULL_POINTER_EXCEPTION);

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.EX_THROW_FN, "ptr %ex", false, true, false)
        );
        String isNull = fn.nextTemp("ex.null");
        String nullLbl = fn.nextLabel("throw.null");
        String checkTopLbl = fn.nextLabel("throw.top");
        String uncaughtLbl = fn.nextLabel("throw.uncaught");
        String unwindLbl = fn.nextLabel("throw.unwind");

        fn.emit(isNull + " = icmp eq ptr %ex, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkTopLbl);

        fn.startBlock(nullLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_BUILTIN_FN + "(ptr " + npeVt + ", ptr " + nullMsg.globalName() + ")");
        fn.emitTerminator("unreachable");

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
        // Track the +1 allocation on the ARC scope chain so __mar_throw's retain+unwind hands off exactly +1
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