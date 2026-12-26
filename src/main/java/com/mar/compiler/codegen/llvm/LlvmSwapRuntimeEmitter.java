package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;

import java.util.Locale;

import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits the portable LLVM IR synchronization runtime for {@code swap (executor)}:
 * <ul>
 *   <li>Lock-free fast path (zero syscalls, zero thread sleep, zero deadlock when the executor runs
 *       inline on the calling thread or finishes before {@code execute(Runnable)} returns);</li>
 *   <li>OS-level blocking slow path ({@code CreateEventA}/{@code WaitForSingleObject}/{@code SetEvent}
 *       on Windows via {@code kernel32}, or {@code sched_yield} loop on POSIX) using a race-free
 *       4-state atomic machine ({@code 0=PENDING, 1=DONE, 2=WAIT_INIT, 3=WAITING, 4=SIGNALLING})
 *       with full {@code acq_rel}/{@code acquire}/{@code release} happens-before guarantees.</li>
 * </ul>
 */
final class LlvmSwapRuntimeEmitter {

    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private final IrModuleBuilder module;
    private final LlvmCodeGenerator cg;
    private boolean emittedSwapType = false;

    LlvmSwapRuntimeEmitter(IrModuleBuilder module, LlvmCodeGenerator cg) {
        this.module = module;
        this.cg = cg;
    }

    void declareSwapTypes() {
        if (emittedSwapType) {
            return;
        }
        emittedSwapType = true;
        // { i32 state, ptr eventHandle }
        module.addTypeDefinition(SWAP_SYNC_LLVM_TYPE + " = type { i32, ptr }");
    }

    void emitSwapRuntimeHelpers() {
        declareSwapTypes();
        if (IS_WINDOWS) {
            module.declareExtern("CreateEventA", "declare ptr @CreateEventA(ptr, i32, i32, ptr)");
            module.declareExtern("WaitForSingleObject", "declare i32 @WaitForSingleObject(ptr, i32)");
            module.declareExtern("SetEvent", "declare i32 @SetEvent(ptr)");
            module.declareExtern("CloseHandle", "declare i32 @CloseHandle(ptr)");
            emitWindowsSwapSignal();
            emitWindowsSwapWait();
        } else {
            module.declareExtern("sched_yield", "declare i32 @sched_yield()");
            emitPosixSwapSignal();
            emitPosixSwapWait();
        }
    }

    private void emitWindowsSwapSignal() {
        // State machine: 0=PENDING, 1=DONE, 2=WAIT_INIT, 3=WAITING, 4=SIGNALLING
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", SWAP_SIGNAL_FN, "ptr %sync", false, true, false)
        );
        String statePtr = fn.nextTemp("sp");
        fn.emit(statePtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 0");

        // Fast path: PENDING (0) -> DONE (1) with acq_rel
        String cas0 = fn.nextTemp("cas0");
        String cur0 = fn.nextTemp("cur0");
        String ok0 = fn.nextTemp("ok0");
        String doneLbl = fn.nextLabel("ss.done");
        String slowLbl = fn.nextLabel("ss.slow");
        fn.emit(cas0 + " = cmpxchg ptr " + statePtr + ", i32 0, i32 1 acq_rel acquire, align 4");
        fn.emit(cur0 + " = extractvalue { i32, i1 } " + cas0 + ", 0");
        fn.emit(ok0 + " = extractvalue { i32, i1 } " + cas0 + ", 1");
        fn.emitTerminator("br i1 " + ok0 + ", label %" + doneLbl + ", label %" + slowLbl);

        // Slow path: caller is either in WAIT_INIT (2) or WAITING (3)
        fn.startBlock(slowLbl);
        String isInit = fn.nextTemp("isinit");
        String tryInitLbl = fn.nextLabel("ss.tryinit");
        String wakeLbl = fn.nextLabel("ss.wake");
        fn.emit(isInit + " = icmp eq i32 " + cur0 + ", 2");
        fn.emitTerminator("br i1 " + isInit + ", label %" + tryInitLbl + ", label %" + wakeLbl);

        // Caller was creating event: try WAIT_INIT (2) -> DONE (1)
        fn.startBlock(tryInitLbl);
        String cas2 = fn.nextTemp("cas2");
        String ok2 = fn.nextTemp("ok2");
        fn.emit(cas2 + " = cmpxchg ptr " + statePtr + ", i32 2, i32 1 acq_rel acquire, align 4");
        fn.emit(ok2 + " = extractvalue { i32, i1 } " + cas2 + ", 1");
        fn.emitTerminator("br i1 " + ok2 + ", label %" + doneLbl + ", label %" + wakeLbl);

        // State is WAITING (3): transition to SIGNALLING (4), SetEvent(ev), then publish DONE (1) with release
        fn.startBlock(wakeLbl);
        fn.emit("store atomic i32 4, ptr " + statePtr + " release, align 4");
        String evPtr = fn.nextTemp("evp");
        String ev = fn.nextTemp("ev");
        fn.emit(evPtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 1");
        fn.emit(ev + " = load ptr, ptr " + evPtr);
        fn.emit("call i32 @SetEvent(ptr " + ev + ")");
        fn.emit("store atomic i32 1, ptr " + statePtr + " release, align 4");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitWindowsSwapWait() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", SWAP_WAIT_FN, "ptr %sync", false, true, false)
        );
        String statePtr = fn.nextTemp("sp");
        fn.emit(statePtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 0");

        // Fast path: PENDING (0) -> WAIT_INIT (2). If already DONE (1), fails with acquire and returns immediately!
        String cas0 = fn.nextTemp("cas0");
        String ok0 = fn.nextTemp("ok0");
        String doneLbl = fn.nextLabel("sw.done");
        String initLbl = fn.nextLabel("sw.init");
        fn.emit(cas0 + " = cmpxchg ptr " + statePtr + ", i32 0, i32 2 acq_rel acquire, align 4");
        fn.emit(ok0 + " = extractvalue { i32, i1 } " + cas0 + ", 1");
        fn.emitTerminator("br i1 " + ok0 + ", label %" + initLbl + ", label %" + doneLbl);

        // Slow path: lazily create manual-reset event, store handle, try WAIT_INIT (2) -> WAITING (3)
        fn.startBlock(initLbl);
        String ev = fn.nextTemp("ev");
        String evPtr = fn.nextTemp("evp");
        String cas2 = fn.nextTemp("cas2");
        String ok2 = fn.nextTemp("ok2");
        String sleepLbl = fn.nextLabel("sw.sleep");
        String closeLbl = fn.nextLabel("sw.close");
        fn.emit(ev + " = call ptr @CreateEventA(ptr null, i32 1, i32 0, ptr null)");
        fn.emit(evPtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 1");
        fn.emit("store ptr " + ev + ", ptr " + evPtr);
        fn.emit(cas2 + " = cmpxchg ptr " + statePtr + ", i32 2, i32 3 acq_rel acquire, align 4");
        fn.emit(ok2 + " = extractvalue { i32, i1 } " + cas2 + ", 1");
        fn.emitTerminator("br i1 " + ok2 + ", label %" + sleepLbl + ", label %" + closeLbl);

        // Block OS thread until worker calls SetEvent, then spin briefly until state == DONE (1) with acquire
        // so worker has completely exited SetEvent before we CloseHandle and destroy the stack frame.
        fn.startBlock(sleepLbl);
        fn.emit("call i32 @WaitForSingleObject(ptr " + ev + ", i32 -1)");
        String finSpinLbl = fn.nextLabel("sw.fspin");
        fn.emitTerminator("br label %" + finSpinLbl);

        fn.startBlock(finSpinLbl);
        String st = fn.nextTemp("st");
        String isDone = fn.nextTemp("isdone");
        fn.emit(st + " = load atomic i32, ptr " + statePtr + " acquire, align 4");
        fn.emit(isDone + " = icmp eq i32 " + st + ", 1");
        fn.emitTerminator("br i1 " + isDone + ", label %" + closeLbl + ", label %" + finSpinLbl);

        fn.startBlock(closeLbl);
        fn.emit("call i32 @CloseHandle(ptr " + ev + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitPosixSwapSignal() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", SWAP_SIGNAL_FN, "ptr %sync", false, true, false)
        );
        String statePtr = fn.nextTemp("sp");
        fn.emit(statePtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 0");
        fn.emit("store atomic i32 1, ptr " + statePtr + " release, align 4");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitPosixSwapWait() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", SWAP_WAIT_FN, "ptr %sync", false, true, false)
        );
        String statePtr = fn.nextTemp("sp");
        String loopLbl = fn.nextLabel("sw.loop");
        String yieldLbl = fn.nextLabel("sw.yield");
        String doneLbl = fn.nextLabel("sw.done");
        fn.emit(statePtr + " = getelementptr " + SWAP_SYNC_LLVM_TYPE + ", ptr %sync, i32 0, i32 0");
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String st = fn.nextTemp("st");
        String isDone = fn.nextTemp("isdone");
        fn.emit(st + " = load atomic i32, ptr " + statePtr + " acquire, align 4");
        fn.emit(isDone + " = icmp eq i32 " + st + ", 1");
        fn.emitTerminator("br i1 " + isDone + ", label %" + doneLbl + ", label %" + yieldLbl);

        fn.startBlock(yieldLbl);
        fn.emit("call i32 @sched_yield()");
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }
}
