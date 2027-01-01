package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.semantic.model.BuiltinTypes;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits the LLVM IR Automatic Reference Counting (ARC) runtime:
 * <ul>
 *   <li>16-byte inline header ({@code %__mar_arc_header = { i64 strongCount, i64 weakCount }}, unsigned {@code ulong})
 *       placed immediately before the 16-byte-aligned payload pointer;</li>
 *   <li>Open-addressing hash table ({@code @__mar_arc_entries}, 24 bytes/entry: {@code { ptr payload, ptr dropFn, i64 aux }})
 *       mapping live/weak payload pointers to their {@code dropFn} and auxiliary metadata (such as heap array element
 *       count) without ever dereferencing arbitrary non-ARC pointers ({@code .rodata}, {@code .text}, stack, or raw
 *       {@code malloc});</li>
 *   <li>Overflow-checked atomic {@code retain}/{@code release}/{@code weak_retain}/{@code weak_release}/{@code weak_lock}
 *       throwing {@code Error} on {@code ulong} counter overflow and {@code AllocationException} on allocation failure;</li>
 *   <li>Stack-allocated cleanup node chain ({@code %__mar_arc_node}) for deterministic unwinding across
 *       block exits, {@code return}/{@code break}/{@code continue}/{@code yield}, and {@code longjmp} exceptions.</li>
 * </ul>
 * Package-private collaborator of {@link LlvmRuntimeEmitter}.
 */
final class LlvmArcRuntimeEmitter {

    static final int ARC_HEADER_SIZE_BYTES = 16; // { i64 strongCount, i64 weakCount }
    static final int ARC_ENTRY_SIZE_BYTES = 24;  // { ptr payload, ptr dropFn, i64 aux }
    private static final long HASH_MULT = -7046029254386353131L; // 0x9E3779B97F4A7C15L

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    private boolean emittedArcTypes = false;

    LlvmArcRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
    }

    void declareArcTypes() {
        if (emittedArcTypes) {
            return;
        }
        emittedArcTypes = true;
        module.addTypeDefinition(ARC_HEADER_LLVM_TYPE + " = type { i64, i64 }");
        module.addTypeDefinition(ARC_ENTRY_LLVM_TYPE + " = type { ptr, ptr, i64 }");
        module.addTypeDefinition(ARC_NODE_LLVM_TYPE + " = type { ptr, ptr, ptr }");
    }

    void emitArcRuntimeHelpers() {
        declareArcTypes();
        runtime.requireAllocatorRuntime();
        cg.requireBuiltinType(BuiltinTypes.ALLOCATION_EXCEPTION);
        cg.requireBuiltinType(BuiltinTypes.ERROR);

        // Shared cross-module ARC registry (protected by atomic spinlock) and thread-local scope stack
        cg.addGlobalDef(ARC_LOCK_GLOBAL, true, false, "global i32 0");
        cg.addGlobalDef(ARC_ENTRIES_GLOBAL, true, false, "global ptr null");
        cg.addGlobalDef(ARC_CAP_GLOBAL, true, false, "global i64 0");
        cg.addGlobalDef(ARC_USED_GLOBAL, true, false, "global i64 0");
        cg.addGlobalDef(ARC_LIVE_GLOBAL, true, false, "global i64 0");
        cg.addGlobalDef(ARC_HEADERS_GLOBAL, true, false, "global i64 0");
        cg.addGlobalDef(ARC_TOP_GLOBAL, true, false, "thread_local global ptr null");

        emitArcLockHelpers();
        emitTableFindSlotUnlockedHelper();
        emitTableFindSlotHelper();
        emitTableRehashHelper();
        emitTableInsertHelper();
        emitTableRemoveHelper();
        emitTakeDropFnHelper();
        emitGetAuxHelper();

        emitTryAllocAuxVariant(ARC_TRY_ALLOC_AUX_FN, true);
        emitTryAllocVariant(ARC_TRY_ALLOC_FN, ARC_TRY_ALLOC_AUX_FN);
        emitAllocAuxVariant(ARC_ALLOC_AUX_FN, ARC_TRY_ALLOC_AUX_FN);
        emitAllocVariant(ARC_ALLOC_FN, ARC_ALLOC_AUX_FN);
        emitTryAllocAuxVariant(ARC_TRY_ALLOC_UNINIT_AUX_FN, false);
        emitTryAllocVariant(ARC_TRY_ALLOC_UNINIT_FN, ARC_TRY_ALLOC_UNINIT_AUX_FN);
        emitAllocAuxVariant(ARC_ALLOC_UNINIT_AUX_FN, ARC_TRY_ALLOC_UNINIT_AUX_FN);
        emitAllocVariant(ARC_ALLOC_UNINIT_FN, ARC_ALLOC_UNINIT_AUX_FN);
        emitRetainHelper();
        emitWeakRetainHelper();
        emitWeakReleaseHelper();
        emitReleaseHelper();
        emitWeakLockHelper();
        emitIsManagedHelper();
        emitLiveCountHelper();
        emitHeaderCountHelper();

        emitScopePushHelper();
        emitUnwindToHelper();

        emitSlotReleasePtrHelper(ARC_SLOT_RELEASE_PTR_FN, ARC_RELEASE_FN);
        emitSlotReleaseFatHelper(ARC_SLOT_RELEASE_FAT0_FN, 0, ARC_RELEASE_FN);
        emitSlotReleaseFatHelper(ARC_SLOT_RELEASE_FAT1_FN, 1, ARC_RELEASE_FN);
        emitSlotReleaseSliceViewHelper(ARC_SLOT_RELEASE_SLICE_VIEW_FN, ARC_RELEASE_FN);
        emitSlotReleasePtrHelper(ARC_SLOT_RELEASE_WEAK_PTR_FN, ARC_WEAK_RELEASE_FN);
        emitSlotReleaseFatHelper(ARC_SLOT_RELEASE_WEAK_FAT0_FN, 0, ARC_WEAK_RELEASE_FN);
        emitSlotReleaseFatHelper(ARC_SLOT_RELEASE_WEAK_FAT1_FN, 1, ARC_WEAK_RELEASE_FN);
        emitSlotReleaseSliceViewHelper(ARC_SLOT_RELEASE_WEAK_SLICE_VIEW_FN, ARC_WEAK_RELEASE_FN);
    }

    void emitArcDynValHelpers() {
        runtime.declareDummyTypes();
        runtime.requireArcRuntime();

        emitDynValArcOpHelper(ARC_RETAIN_DYNVAL_FN, ARC_RETAIN_FN);
        emitDynValArcOpHelper(ARC_RELEASE_DYNVAL_FN, ARC_RELEASE_FN);

        // __mar_arc_slot_release_dynval(ptr %slot) -> void
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_SLOT_RELEASE_DYNVAL_FN, "ptr %slot", false, true, false)
        );
        String val = fn.nextTemp("dv");
        fn.emit(val + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr %slot");
        fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " zeroinitializer, ptr %slot");
        fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ")");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitDynValArcOpHelper(String fnName, String ptrOpFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", fnName, LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v", false, true, false)
        );
        String tag = fn.nextTemp("tag");
        String lo = fn.nextTemp("lo");
        String hi = fn.nextTemp("hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 3");

        String loLbl = fn.nextLabel("dv.lo");
        String fatLbl = fn.nextLabel("dv.fat");
        String doneLbl = fn.nextLabel("dv.done");
        fn.emitTerminator("switch i32 " + tag + ", label %" + doneLbl + " [ "
                + "i32 7, label %" + loLbl
                + " i32 8, label %" + loLbl
                + " i32 10, label %" + loLbl
                + " i32 11, label %" + loLbl
                + " i32 9, label %" + fatLbl + " ]");

        fn.startBlock(loLbl);
        String p0 = fn.nextTemp("p0");
        fn.emit(p0 + " = inttoptr i64 " + lo + " to ptr");
        fn.emit("call void @" + ptrOpFn + "(ptr " + p0 + ")");
        fn.emitTerminator("ret void");

        fn.startBlock(fatLbl);
        String fp0 = fn.nextTemp("fp0");
        String fp1 = fn.nextTemp("fp1");
        fn.emit(fp0 + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(fp1 + " = inttoptr i64 " + hi + " to ptr");
        fn.emit("call void @" + ptrOpFn + "(ptr " + fp0 + ")");
        fn.emit("call void @" + ptrOpFn + "(ptr " + fp1 + ")");
        fn.emitTerminator("ret void");

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    // ==================== Open-Addressing Hash Table Helpers ====================

    private static String emitPointerHash(FunctionBuilder fn, String ptrOperand, String maskOperand, String hint) {
        String pi = fn.nextTemp(hint + ".pi");
        String s4 = fn.nextTemp(hint + ".s4");
        String mul = fn.nextTemp(hint + ".mul");
        String s32 = fn.nextTemp(hint + ".s32");
        String mix = fn.nextTemp(hint + ".mix");
        String idx = fn.nextTemp(hint + ".idx");
        fn.emit(pi + " = ptrtoint ptr " + ptrOperand + " to i64");
        fn.emit(s4 + " = lshr i64 " + pi + ", 4");
        fn.emit(mul + " = mul i64 " + s4 + ", " + HASH_MULT);
        fn.emit(s32 + " = lshr i64 " + mul + ", 32");
        fn.emit(mix + " = xor i64 " + mul + ", " + s32);
        fn.emit(idx + " = and i64 " + mix + ", " + maskOperand);
        return idx;
    }

    private void emitArcLockHelpers() {
        // Acquire spinlock with acquire ordering (establishes happens-before with previous unlock)
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", ARC_LOCK_ACQUIRE_FN, "", false, true, false)
            );
            String loopLbl = fn.nextLabel("alock.spin");
            String doneLbl = fn.nextLabel("alock.ok");
            fn.emitTerminator("br label %" + loopLbl);

            fn.startBlock(loopLbl);
            String cas = fn.nextTemp("cas");
            String ok = fn.nextTemp("ok");
            fn.emit(cas + " = cmpxchg ptr @" + ARC_LOCK_GLOBAL + ", i32 0, i32 1 acquire monotonic, align 4");
            fn.emit(ok + " = extractvalue { i32, i1 } " + cas + ", 1");
            fn.emitTerminator("br i1 " + ok + ", label %" + doneLbl + ", label %" + loopLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }
        // Release spinlock with release ordering
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", ARC_LOCK_RELEASE_FN, "", false, true, false)
            );
            fn.emit("store atomic i32 0, ptr @" + ARC_LOCK_GLOBAL + " release, align 4");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }
    }

    private void emitTableFindSlotHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", ARC_TABLE_FIND_FN, "ptr %p", false, true, false)
        );
        fn.emit("call void @" + ARC_LOCK_ACQUIRE_FN + "()");
        String slot = fn.nextTemp("slot");
        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_UNLOCKED_FN + "(ptr %p)");
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret i64 " + slot);
        module.addFunction(fn);
    }

    private void emitTableFindSlotUnlockedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", ARC_TABLE_FIND_UNLOCKED_FN, "ptr %p", false, true, false)
        );
        String idxSlot = fn.emitEntryAlloca("i64", "idx");
        String cntSlot = fn.emitEntryAlloca("i64", "cnt");

        String pi = fn.nextTemp("pi");
        String badPtr = fn.nextTemp("bp");
        String cap = fn.nextTemp("cap");
        String capZero = fn.nextTemp("cz");
        String earlyMiss = fn.nextTemp("em");

        String missLbl = fn.nextLabel("af.miss");
        String initLbl = fn.nextLabel("af.init");
        String condLbl = fn.nextLabel("af.cond");
        String bodyLbl = fn.nextLabel("af.body");
        String hitCheck = fn.nextLabel("af.hitc");
        String hitLbl = fn.nextLabel("af.hit");
        String stepLbl = fn.nextLabel("af.step");

        fn.emit(pi + " = ptrtoint ptr %p to i64");
        fn.emit(badPtr + " = icmp ule i64 " + pi + ", 1");
        fn.emit(cap + " = load i64, ptr @" + ARC_CAP_GLOBAL);
        fn.emit(capZero + " = icmp eq i64 " + cap + ", 0");
        fn.emit(earlyMiss + " = or i1 " + badPtr + ", " + capZero);
        fn.emitTerminator("br i1 " + earlyMiss + ", label %" + missLbl + ", label %" + initLbl);

        fn.startBlock(initLbl);
        String entries = fn.nextTemp("ents");
        String mask = fn.nextTemp("mask");
        fn.emit(entries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(mask + " = sub i64 " + cap + ", 1");
        String startIdx = emitPointerHash(fn, "%p", mask, "fh");
        fn.emit("store i64 " + startIdx + ", ptr " + idxSlot);
        fn.emit("store i64 0, ptr " + cntSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String cnt = fn.nextTemp("c");
        String more = fn.nextTemp("more");
        fn.emit(cnt + " = load i64, ptr " + cntSlot);
        fn.emit(more + " = icmp ult i64 " + cnt + ", " + cap);
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

        fn.startBlock(bodyLbl);
        String curIdx = fn.nextTemp("ci");
        String ep = fn.nextTemp("ep");
        String kp = fn.nextTemp("kp");
        String k = fn.nextTemp("k");
        String isNull = fn.nextTemp("kn");
        fn.emit(curIdx + " = load i64, ptr " + idxSlot);
        fn.emit(ep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + entries + ", i64 " + curIdx);
        fn.emit(kp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(k + " = load ptr, ptr " + kp);
        fn.emit(isNull + " = icmp eq ptr " + k + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + missLbl + ", label %" + hitCheck);

        fn.startBlock(hitCheck);
        String eq = fn.nextTemp("eq");
        fn.emit(eq + " = icmp eq ptr " + k + ", %p");
        fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

        fn.startBlock(hitLbl);
        fn.emitTerminator("ret i64 " + curIdx);

        fn.startBlock(stepLbl);
        String p1 = fn.nextTemp("p1");
        String nIdx = fn.nextTemp("ni");
        String nCnt = fn.nextTemp("nc");
        fn.emit(p1 + " = add i64 " + curIdx + ", 1");
        fn.emit(nIdx + " = and i64 " + p1 + ", " + mask);
        fn.emit("store i64 " + nIdx + ", ptr " + idxSlot);
        fn.emit(nCnt + " = add i64 " + cnt + ", 1");
        fn.emit("store i64 " + nCnt + ", ptr " + cntSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(missLbl);
        fn.emitTerminator("ret i64 -1");
        module.addFunction(fn);
    }

    private void emitTableRehashHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", ARC_TABLE_REHASH_FN, "", false, true, false)
        );
        String iSlot = fn.emitEntryAlloca("i64", "i");
        String jSlot = fn.emitEntryAlloca("i64", "j");
        String newUsedSlot = fn.emitEntryAlloca("i64", "nused");

        String oldEntries = fn.nextTemp("oent");
        String oldCap = fn.nextTemp("ocap");
        String headers = fn.nextTemp("hdrs");
        String isZero = fn.nextTemp("iz");
        String hdrs2 = fn.nextTemp("h2");
        String needGrow = fn.nextTemp("ng");
        String dblCap = fn.nextTemp("dcap");
        String grownOrSame = fn.nextTemp("gos");
        String newCap = fn.nextTemp("ncap");
        String newEntries = fn.nextTemp("nent");
        String allocFail = fn.nextTemp("afail");

        String failLbl = fn.nextLabel("ar.fail");
        String copyInitLbl = fn.nextLabel("ar.cinit");
        String outerCond = fn.nextLabel("ar.oc");
        String outerBody = fn.nextLabel("ar.ob");
        String probeInit = fn.nextLabel("ar.pi");
        String probeCond = fn.nextLabel("ar.pc");
        String probeStore = fn.nextLabel("ar.ps");
        String probeStep = fn.nextLabel("ar.pst");
        String outerStep = fn.nextLabel("ar.os");
        String finishLbl = fn.nextLabel("ar.fin");
        String freeOldLbl = fn.nextLabel("ar.free");
        String retOkLbl = fn.nextLabel("ar.ok");

        fn.emit(oldEntries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(oldCap + " = load i64, ptr @" + ARC_CAP_GLOBAL);
        fn.emit(headers + " = load i64, ptr @" + ARC_HEADERS_GLOBAL);
        fn.emit(isZero + " = icmp eq i64 " + oldCap + ", 0");
        fn.emit(hdrs2 + " = mul i64 " + headers + ", 2");
        fn.emit(needGrow + " = icmp uge i64 " + hdrs2 + ", " + oldCap);
        fn.emit(dblCap + " = mul i64 " + oldCap + ", 2");
        fn.emit(grownOrSame + " = select i1 " + needGrow + ", i64 " + dblCap + ", i64 " + oldCap);
        fn.emit(newCap + " = select i1 " + isZero + ", i64 64, i64 " + grownOrSame);
        fn.emit(newEntries + " = call ptr @" + RAW_CALLOC_FN + "(i64 " + newCap + ", i64 " + ARC_ENTRY_SIZE_BYTES + ")");
        fn.emit(allocFail + " = icmp eq ptr " + newEntries + ", null");
        fn.emitTerminator("br i1 " + allocFail + ", label %" + failLbl + ", label %" + copyInitLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret i1 false");

        fn.startBlock(copyInitLbl);
        String newMask = fn.nextTemp("nmask");
        fn.emit(newMask + " = sub i64 " + newCap + ", 1");
        fn.emit("store i64 0, ptr " + iSlot);
        fn.emit("store i64 0, ptr " + newUsedSlot);
        fn.emitTerminator("br label %" + outerCond);

        fn.startBlock(outerCond);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + iSlot);
        fn.emit(more + " = icmp ult i64 " + i + ", " + oldCap);
        fn.emitTerminator("br i1 " + more + ", label %" + outerBody + ", label %" + finishLbl);

        fn.startBlock(outerBody);
        String oep = fn.nextTemp("oep");
        String okp = fn.nextTemp("okp");
        String odp = fn.nextTemp("odp");
        String oap = fn.nextTemp("oap");
        String ok = fn.nextTemp("ok");
        String oki = fn.nextTemp("oki");
        String skipEntry = fn.nextTemp("skip");
        fn.emit(oep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + oldEntries + ", i64 " + i);
        fn.emit(okp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + oep + ", i32 0, i32 0");
        fn.emit(ok + " = load ptr, ptr " + okp);
        fn.emit(oki + " = ptrtoint ptr " + ok + " to i64");
        fn.emit(skipEntry + " = icmp ule i64 " + oki + ", 1");
        fn.emitTerminator("br i1 " + skipEntry + ", label %" + outerStep + ", label %" + probeInit);

        fn.startBlock(probeInit);
        String od = fn.nextTemp("od");
        String oa = fn.nextTemp("oa");
        fn.emit(odp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + oep + ", i32 0, i32 1");
        fn.emit(oap + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + oep + ", i32 0, i32 2");
        fn.emit(od + " = load ptr, ptr " + odp);
        fn.emit(oa + " = load i64, ptr " + oap);
        String hIdx = emitPointerHash(fn, ok, newMask, "rh");
        fn.emit("store i64 " + hIdx + ", ptr " + jSlot);
        fn.emitTerminator("br label %" + probeCond);

        fn.startBlock(probeCond);
        String j = fn.nextTemp("j");
        String nep = fn.nextTemp("nep");
        String nkp = fn.nextTemp("nkp");
        String nk = fn.nextTemp("nk");
        String slotFree = fn.nextTemp("sf");
        fn.emit(j + " = load i64, ptr " + jSlot);
        fn.emit(nep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + newEntries + ", i64 " + j);
        fn.emit(nkp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + nep + ", i32 0, i32 0");
        fn.emit(nk + " = load ptr, ptr " + nkp);
        fn.emit(slotFree + " = icmp eq ptr " + nk + ", null");
        fn.emitTerminator("br i1 " + slotFree + ", label %" + probeStore + ", label %" + probeStep);

        fn.startBlock(probeStep);
        String jp1 = fn.nextTemp("jp1");
        String nj = fn.nextTemp("nj");
        fn.emit(jp1 + " = add i64 " + j + ", 1");
        fn.emit(nj + " = and i64 " + jp1 + ", " + newMask);
        fn.emit("store i64 " + nj + ", ptr " + jSlot);
        fn.emitTerminator("br label %" + probeCond);

        fn.startBlock(probeStore);
        String ndp = fn.nextTemp("ndp");
        String nap = fn.nextTemp("nap");
        String curNu = fn.nextTemp("cnu");
        String nextNu = fn.nextTemp("nnu");
        fn.emit("store ptr " + ok + ", ptr " + nkp);
        fn.emit(ndp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + nep + ", i32 0, i32 1");
        fn.emit("store ptr " + od + ", ptr " + ndp);
        fn.emit(nap + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + nep + ", i32 0, i32 2");
        fn.emit("store i64 " + oa + ", ptr " + nap);
        fn.emit(curNu + " = load i64, ptr " + newUsedSlot);
        fn.emit(nextNu + " = add i64 " + curNu + ", 1");
        fn.emit("store i64 " + nextNu + ", ptr " + newUsedSlot);
        fn.emitTerminator("br label %" + outerStep);

        fn.startBlock(outerStep);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + iSlot);
        fn.emitTerminator("br label %" + outerCond);

        fn.startBlock(finishLbl);
        String finUsed = fn.nextTemp("fnu");
        String hasOld = fn.nextTemp("hold");
        fn.emit(finUsed + " = load i64, ptr " + newUsedSlot);
        fn.emit("store ptr " + newEntries + ", ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit("store i64 " + newCap + ", ptr @" + ARC_CAP_GLOBAL);
        fn.emit("store i64 " + finUsed + ", ptr @" + ARC_USED_GLOBAL);
        fn.emit(hasOld + " = icmp ne ptr " + oldEntries + ", null");
        fn.emitTerminator("br i1 " + hasOld + ", label %" + freeOldLbl + ", label %" + retOkLbl);

        fn.startBlock(freeOldLbl);
        fn.emit("call void @" + RAW_FREE_FN + "(ptr " + oldEntries + ")");
        fn.emitTerminator("br label %" + retOkLbl);

        fn.startBlock(retOkLbl);
        fn.emitTerminator("ret i1 true");
        module.addFunction(fn);
    }

    private void emitTableInsertHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", ARC_TABLE_INSERT_FN, "ptr %p, ptr %dropFn, i64 %aux", false, true, false)
        );
        String idxSlot = fn.emitEntryAlloca("i64", "idx");

        String cap0 = fn.nextTemp("cap0");
        String used0 = fn.nextTemp("used0");
        String capZero = fn.nextTemp("cz");
        String u1 = fn.nextTemp("u1");
        String lhs = fn.nextTemp("lhs");
        String rhs = fn.nextTemp("rhs");
        String overLoad = fn.nextTemp("ol");
        String needRehash = fn.nextTemp("nrh");

        String rehashLbl = fn.nextLabel("ai.rh");
        String failLbl = fn.nextLabel("ai.fail");
        String probeInit = fn.nextLabel("ai.pi");
        String probeLoop = fn.nextLabel("ai.pl");
        String storeNew = fn.nextLabel("ai.sn");
        String storeReuse = fn.nextLabel("ai.sr");
        String stepLbl = fn.nextLabel("ai.st");

        fn.emit("call void @" + ARC_LOCK_ACQUIRE_FN + "()");
        fn.emit(cap0 + " = load i64, ptr @" + ARC_CAP_GLOBAL);
        fn.emit(used0 + " = load i64, ptr @" + ARC_USED_GLOBAL);
        fn.emit(capZero + " = icmp eq i64 " + cap0 + ", 0");
        fn.emit(u1 + " = add i64 " + used0 + ", 1");
        fn.emit(lhs + " = mul i64 " + u1 + ", 10");
        fn.emit(rhs + " = mul i64 " + cap0 + ", 7");
        fn.emit(overLoad + " = icmp uge i64 " + lhs + ", " + rhs);
        fn.emit(needRehash + " = or i1 " + capZero + ", " + overLoad);
        fn.emitTerminator("br i1 " + needRehash + ", label %" + rehashLbl + ", label %" + probeInit);

        fn.startBlock(rehashLbl);
        String rhOk = fn.nextTemp("rhok");
        fn.emit(rhOk + " = call i1 @" + ARC_TABLE_REHASH_FN + "()");
        fn.emitTerminator("br i1 " + rhOk + ", label %" + probeInit + ", label %" + failLbl);

        fn.startBlock(failLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(probeInit);
        String entries = fn.nextTemp("ents");
        String cap = fn.nextTemp("cap");
        String mask = fn.nextTemp("mask");
        fn.emit(entries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(cap + " = load i64, ptr @" + ARC_CAP_GLOBAL);
        fn.emit(mask + " = sub i64 " + cap + ", 1");
        String startIdx = emitPointerHash(fn, "%p", mask, "ih");
        fn.emit("store i64 " + startIdx + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLoop);

        fn.startBlock(probeLoop);
        String curIdx = fn.nextTemp("ci");
        String ep = fn.nextTemp("ep");
        String kp = fn.nextTemp("kp");
        String k = fn.nextTemp("k");
        String isNull = fn.nextTemp("kn");
        String chkTombLbl = fn.nextLabel("ai.ct");
        fn.emit(curIdx + " = load i64, ptr " + idxSlot);
        fn.emit(ep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + entries + ", i64 " + curIdx);
        fn.emit(kp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(k + " = load ptr, ptr " + kp);
        fn.emit(isNull + " = icmp eq ptr " + k + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + storeNew + ", label %" + chkTombLbl);

        fn.startBlock(chkTombLbl);
        String ki = fn.nextTemp("ki");
        String isTomb = fn.nextTemp("tomb");
        String isSame = fn.nextTemp("same");
        String canReuse = fn.nextTemp("reuse");
        fn.emit(ki + " = ptrtoint ptr " + k + " to i64");
        fn.emit(isTomb + " = icmp eq i64 " + ki + ", 1");
        fn.emit(isSame + " = icmp eq ptr " + k + ", %p");
        fn.emit(canReuse + " = or i1 " + isTomb + ", " + isSame);
        fn.emitTerminator("br i1 " + canReuse + ", label %" + storeReuse + ", label %" + stepLbl);

        fn.startBlock(stepLbl);
        String p1 = fn.nextTemp("p1");
        String nIdx = fn.nextTemp("ni");
        fn.emit(p1 + " = add i64 " + curIdx + ", 1");
        fn.emit(nIdx + " = and i64 " + p1 + ", " + mask);
        fn.emit("store i64 " + nIdx + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLoop);

        fn.startBlock(storeNew);
        String curU = fn.nextTemp("cu");
        String nextU = fn.nextTemp("nu");
        fn.emit(curU + " = load i64, ptr @" + ARC_USED_GLOBAL);
        fn.emit(nextU + " = add i64 " + curU + ", 1");
        fn.emit("store i64 " + nextU + ", ptr @" + ARC_USED_GLOBAL);
        fn.emitTerminator("br label %" + storeReuse);

        fn.startBlock(storeReuse);
        String dp = fn.nextTemp("dp");
        String ap = fn.nextTemp("ap");
        fn.emit("store ptr %p, ptr " + kp);
        fn.emit(dp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit("store ptr %dropFn, ptr " + dp);
        fn.emit(ap + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit("store i64 %aux, ptr " + ap);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret i1 true");
        module.addFunction(fn);
    }

    private void emitTableRemoveHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_TABLE_REMOVE_FN, "ptr %p", false, true, false)
        );
        fn.emit("call void @" + ARC_LOCK_ACQUIRE_FN + "()");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String remLbl = fn.nextLabel("arm.rem");
        String doneLbl = fn.nextLabel("arm.done");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_UNLOCKED_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + remLbl + ", label %" + doneLbl);

        fn.startBlock(remLbl);
        String entries = fn.nextTemp("ents");
        String ep = fn.nextTemp("ep");
        String kp = fn.nextTemp("kp");
        String dp = fn.nextTemp("dp");
        String ap = fn.nextTemp("ap");
        fn.emit(entries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(ep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + entries + ", i64 " + slot);
        fn.emit(kp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(dp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit(ap + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit("store ptr inttoptr (i64 1 to ptr), ptr " + kp);
        fn.emit("store ptr null, ptr " + dp);
        fn.emit("store i64 0, ptr " + ap);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitTakeDropFnHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", ARC_TAKE_DROP_FN, "ptr %p", false, true, false)
        );
        fn.emit("call void @" + ARC_LOCK_ACQUIRE_FN + "()");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String hitLbl = fn.nextLabel("atd.hit");
        String missLbl = fn.nextLabel("atd.miss");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_UNLOCKED_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + hitLbl + ", label %" + missLbl);

        fn.startBlock(hitLbl);
        String entries = fn.nextTemp("ents");
        String ep = fn.nextTemp("ep");
        String dp = fn.nextTemp("dp");
        String dropFn = fn.nextTemp("dfn");
        fn.emit(entries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(ep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + entries + ", i64 " + slot);
        fn.emit(dp + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit(dropFn + " = load ptr, ptr " + dp);
        fn.emit("store ptr null, ptr " + dp);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret ptr " + dropFn);

        fn.startBlock(missLbl);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitGetAuxHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", ARC_GET_AUX_FN, "ptr %p", false, true, false)
        );
        fn.emit("call void @" + ARC_LOCK_ACQUIRE_FN + "()");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String hitLbl = fn.nextLabel("aux.hit");
        String missLbl = fn.nextLabel("aux.miss");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_UNLOCKED_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + hitLbl + ", label %" + missLbl);

        fn.startBlock(hitLbl);
        String entries = fn.nextTemp("ents");
        String ep = fn.nextTemp("ep");
        String ap = fn.nextTemp("ap");
        String val = fn.nextTemp("aux");
        fn.emit(entries + " = load ptr, ptr @" + ARC_ENTRIES_GLOBAL);
        fn.emit(ep + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + entries + ", i64 " + slot);
        fn.emit(ap + " = getelementptr " + ARC_ENTRY_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit(val + " = load i64, ptr " + ap);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret i64 " + val);

        fn.startBlock(missLbl);
        fn.emit("call void @" + ARC_LOCK_RELEASE_FN + "()");
        fn.emitTerminator("ret i64 0");
        module.addFunction(fn);
    }

    // ==================== Core ARC Allocation & Refcounting ====================

    private void emitTryAllocAuxVariant(String fnName, boolean zeroInit) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", fnName, "i64 %payloadSize, ptr %dropFn, i64 %aux", false, true, false)
        );
        String ovf = fn.nextTemp("ovf");
        String failLbl = fn.nextLabel("ata.fail");
        String allocLbl = fn.nextLabel("ata.alloc");
        String regLbl = fn.nextLabel("ata.reg");
        String regFailLbl = fn.nextLabel("ata.rfail");
        String okLbl = fn.nextLabel("ata.ok");

        fn.emit(ovf + " = icmp ugt i64 %payloadSize, " + (-1L - ARC_HEADER_SIZE_BYTES));
        fn.emitTerminator("br i1 " + ovf + ", label %" + failLbl + ", label %" + allocLbl);

        fn.startBlock(allocLbl);
        String total = fn.nextTemp("total");
        String raw = fn.nextTemp("raw");
        String isNull = fn.nextTemp("isn");
        fn.emit(total + " = add i64 %payloadSize, " + ARC_HEADER_SIZE_BYTES);
        if (zeroInit) {
            fn.emit(raw + " = call ptr @" + RAW_CALLOC_FN + "(i64 1, i64 " + total + ")");
        } else {
            fn.emit(raw + " = call ptr @" + RAW_ALLOC_FN + "(i64 " + total + ")");
        }
        fn.emit(isNull + " = icmp eq ptr " + raw + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + failLbl + ", label %" + regLbl);

        fn.startBlock(regLbl);
        String sp = fn.nextTemp("sp");
        String wp = fn.nextTemp("wp");
        String payload = fn.nextTemp("pay");
        String insOk = fn.nextTemp("ins");
        fn.emit(sp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + raw + ", i32 0, i32 0");
        fn.emit(wp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + raw + ", i32 0, i32 1");
        fn.emit("store i64 1, ptr " + sp + ", align 8");
        fn.emit("store i64 1, ptr " + wp + ", align 8");
        fn.emit(payload + " = getelementptr i8, ptr " + raw + ", i64 " + ARC_HEADER_SIZE_BYTES);
        fn.emit(insOk + " = call i1 @" + ARC_TABLE_INSERT_FN + "(ptr " + payload + ", ptr %dropFn, i64 %aux)");
        fn.emitTerminator("br i1 " + insOk + ", label %" + okLbl + ", label %" + regFailLbl);

        fn.startBlock(regFailLbl);
        fn.emit("call void @" + RAW_FREE_FN + "(ptr " + raw + ")");
        fn.emitTerminator("br label %" + failLbl);

        fn.startBlock(okLbl);
        String oldLive = fn.nextTemp("olive");
        String oldHdrs = fn.nextTemp("ohdrs");
        fn.emit(oldLive + " = atomicrmw add ptr @" + ARC_LIVE_GLOBAL + ", i64 1 acq_rel, align 8");
        fn.emit(oldHdrs + " = atomicrmw add ptr @" + ARC_HEADERS_GLOBAL + ", i64 1 acq_rel, align 8");
        fn.emitTerminator("ret ptr " + payload);

        fn.startBlock(failLbl);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitTryAllocVariant(String fnName, String tryAllocAuxFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", fnName, "i64 %payloadSize, ptr %dropFn", false, true, false)
        );
        String p = fn.nextTemp("p");
        fn.emit(p + " = call ptr @" + tryAllocAuxFn + "(i64 %payloadSize, ptr %dropFn, i64 0)");
        fn.emitTerminator("ret ptr " + p);
        module.addFunction(fn);
    }

    private void emitAllocAuxVariant(String fnName, String tryAllocAuxFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", fnName, "i64 %payloadSize, ptr %dropFn, i64 %aux", false, true, false)
        );
        String p = fn.nextTemp("p");
        String isNull = fn.nextTemp("isn");
        String errLbl = fn.nextLabel("aa.err");
        String okLbl = fn.nextLabel("aa.ok");

        fn.emit(p + " = call ptr @" + tryAllocAuxFn + "(i64 %payloadSize, ptr %dropFn, i64 %aux)");
        fn.emit(isNull + " = icmp eq ptr " + p + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + errLbl + ", label %" + okLbl);

        fn.startBlock(errLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ALLOCATION_EXCEPTION, "ARC heap allocation failed", fn);

        fn.startBlock(okLbl);
        fn.emitTerminator("ret ptr " + p);
        module.addFunction(fn);
    }

    private void emitAllocVariant(String fnName, String allocAuxFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", fnName, "i64 %payloadSize, ptr %dropFn", false, true, false)
        );
        String p = fn.nextTemp("p");
        fn.emit(p + " = call ptr @" + allocAuxFn + "(i64 %payloadSize, ptr %dropFn, i64 0)");
        fn.emitTerminator("ret ptr " + p);
        module.addFunction(fn);
    }

    private void emitRetainHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_RETAIN_FN, "ptr %p", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("i64", "cur");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String doneLbl = fn.nextLabel("aret.done");
        String initLbl = fn.nextLabel("aret.init");
        String loopLbl = fn.nextLabel("aret.loop");
        String chkMaxLbl = fn.nextLabel("aret.max");
        String ovfLbl = fn.nextLabel("aret.ovf");
        String casLbl = fn.nextLabel("aret.cas");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + initLbl + ", label %" + doneLbl);

        fn.startBlock(initLbl);
        String hdr = fn.nextTemp("hdr");
        String sp = fn.nextTemp("sp");
        String initVal = fn.nextTemp("iv");
        fn.emit(hdr + " = getelementptr i8, ptr %p, i64 -" + ARC_HEADER_SIZE_BYTES);
        fn.emit(sp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + hdr + ", i32 0, i32 0");
        fn.emit(initVal + " = load atomic i64, ptr " + sp + " monotonic, align 8");
        fn.emit("store i64 " + initVal + ", ptr " + curSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isZero = fn.nextTemp("iz");
        fn.emit(cur + " = load i64, ptr " + curSlot);
        fn.emit(isZero + " = icmp eq i64 " + cur + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + chkMaxLbl);

        fn.startBlock(chkMaxLbl);
        String isMax = fn.nextTemp("imax");
        fn.emit(isMax + " = icmp eq i64 " + cur + ", -1");
        fn.emitTerminator("br i1 " + isMax + ", label %" + ovfLbl + ", label %" + casLbl);

        fn.startBlock(ovfLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ERROR, "ARC strong reference count overflow", fn);

        fn.startBlock(casLbl);
        String next = fn.nextTemp("nxt");
        String cas = fn.nextTemp("cas");
        String actual = fn.nextTemp("act");
        String ok = fn.nextTemp("ok");
        fn.emit(next + " = add i64 " + cur + ", 1");
        fn.emit(cas + " = cmpxchg ptr " + sp + ", i64 " + cur + ", i64 " + next + " monotonic monotonic, align 8");
        fn.emit(actual + " = extractvalue { i64, i1 } " + cas + ", 0");
        fn.emit(ok + " = extractvalue { i64, i1 } " + cas + ", 1");
        fn.emit("store i64 " + actual + ", ptr " + curSlot);
        fn.emitTerminator("br i1 " + ok + ", label %" + doneLbl + ", label %" + loopLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitWeakRetainHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_WEAK_RETAIN_FN, "ptr %p", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("i64", "cur");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String doneLbl = fn.nextLabel("awret.done");
        String initLbl = fn.nextLabel("awret.init");
        String loopLbl = fn.nextLabel("awret.loop");
        String chkMaxLbl = fn.nextLabel("awret.max");
        String ovfLbl = fn.nextLabel("awret.ovf");
        String casLbl = fn.nextLabel("awret.cas");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + initLbl + ", label %" + doneLbl);

        fn.startBlock(initLbl);
        String hdr = fn.nextTemp("hdr");
        String wp = fn.nextTemp("wp");
        String initVal = fn.nextTemp("iv");
        fn.emit(hdr + " = getelementptr i8, ptr %p, i64 -" + ARC_HEADER_SIZE_BYTES);
        fn.emit(wp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + hdr + ", i32 0, i32 1");
        fn.emit(initVal + " = load atomic i64, ptr " + wp + " monotonic, align 8");
        fn.emit("store i64 " + initVal + ", ptr " + curSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isZero = fn.nextTemp("iz");
        fn.emit(cur + " = load i64, ptr " + curSlot);
        fn.emit(isZero + " = icmp eq i64 " + cur + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + chkMaxLbl);

        fn.startBlock(chkMaxLbl);
        String isMax = fn.nextTemp("imax");
        fn.emit(isMax + " = icmp eq i64 " + cur + ", -1");
        fn.emitTerminator("br i1 " + isMax + ", label %" + ovfLbl + ", label %" + casLbl);

        fn.startBlock(ovfLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ERROR, "ARC weak reference count overflow", fn);

        fn.startBlock(casLbl);
        String next = fn.nextTemp("nxt");
        String cas = fn.nextTemp("cas");
        String actual = fn.nextTemp("act");
        String ok = fn.nextTemp("ok");
        fn.emit(next + " = add i64 " + cur + ", 1");
        fn.emit(cas + " = cmpxchg ptr " + wp + ", i64 " + cur + ", i64 " + next + " monotonic monotonic, align 8");
        fn.emit(actual + " = extractvalue { i64, i1 } " + cas + ", 0");
        fn.emit(ok + " = extractvalue { i64, i1 } " + cas + ", 1");
        fn.emit("store i64 " + actual + ", ptr " + curSlot);
        fn.emitTerminator("br i1 " + ok + ", label %" + doneLbl + ", label %" + loopLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitWeakReleaseHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_WEAK_RELEASE_FN, "ptr %p", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("i64", "cur");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String doneLbl = fn.nextLabel("awrel.done");
        String initLbl = fn.nextLabel("awrel.init");
        String loopLbl = fn.nextLabel("awrel.loop");
        String casLbl = fn.nextLabel("awrel.cas");
        String decOkLbl = fn.nextLabel("awrel.decok");
        String freeLbl = fn.nextLabel("awrel.free");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + initLbl + ", label %" + doneLbl);

        fn.startBlock(initLbl);
        String hdr = fn.nextTemp("hdr");
        String wp = fn.nextTemp("wp");
        String initVal = fn.nextTemp("iv");
        fn.emit(hdr + " = getelementptr i8, ptr %p, i64 -" + ARC_HEADER_SIZE_BYTES);
        fn.emit(wp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + hdr + ", i32 0, i32 1");
        fn.emit(initVal + " = load atomic i64, ptr " + wp + " monotonic, align 8");
        fn.emit("store i64 " + initVal + ", ptr " + curSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isZero = fn.nextTemp("iz");
        fn.emit(cur + " = load i64, ptr " + curSlot);
        fn.emit(isZero + " = icmp eq i64 " + cur + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + casLbl);

        fn.startBlock(casLbl);
        String next = fn.nextTemp("nxt");
        String cas = fn.nextTemp("cas");
        String actual = fn.nextTemp("act");
        String ok = fn.nextTemp("ok");
        fn.emit(next + " = sub i64 " + cur + ", 1");
        fn.emit(cas + " = cmpxchg ptr " + wp + ", i64 " + cur + ", i64 " + next + " acq_rel monotonic, align 8");
        fn.emit(actual + " = extractvalue { i64, i1 } " + cas + ", 0");
        fn.emit(ok + " = extractvalue { i64, i1 } " + cas + ", 1");
        fn.emit("store i64 " + actual + ", ptr " + curSlot);
        fn.emitTerminator("br i1 " + ok + ", label %" + decOkLbl + ", label %" + loopLbl);

        fn.startBlock(decOkLbl);
        String wasOne = fn.nextTemp("w1");
        fn.emit(wasOne + " = icmp eq i64 " + cur + ", 1");
        fn.emitTerminator("br i1 " + wasOne + ", label %" + freeLbl + ", label %" + doneLbl);

        fn.startBlock(freeLbl);
        String oldHdrs = fn.nextTemp("ohdrs");
        fn.emit(oldHdrs + " = atomicrmw sub ptr @" + ARC_HEADERS_GLOBAL + ", i64 1 acq_rel, align 8");
        fn.emit("call void @" + ARC_TABLE_REMOVE_FN + "(ptr %p)");
        fn.emit("call void @" + RAW_FREE_FN + "(ptr " + hdr + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitReleaseHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_RELEASE_FN, "ptr %p", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("i64", "cur");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String doneLbl = fn.nextLabel("arel.done");
        String initLbl = fn.nextLabel("arel.init");
        String loopLbl = fn.nextLabel("arel.loop");
        String casLbl = fn.nextLabel("arel.cas");
        String decOkLbl = fn.nextLabel("arel.decok");
        String dropLbl = fn.nextLabel("arel.drop");
        String callDropLbl = fn.nextLabel("arel.cdrop");
        String relWeakLbl = fn.nextLabel("arel.relw");

        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + initLbl + ", label %" + doneLbl);

        fn.startBlock(initLbl);
        String hdr = fn.nextTemp("hdr");
        String sp = fn.nextTemp("sp");
        String initVal = fn.nextTemp("iv");
        fn.emit(hdr + " = getelementptr i8, ptr %p, i64 -" + ARC_HEADER_SIZE_BYTES);
        fn.emit(sp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + hdr + ", i32 0, i32 0");
        fn.emit(initVal + " = load atomic i64, ptr " + sp + " monotonic, align 8");
        fn.emit("store i64 " + initVal + ", ptr " + curSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isZero = fn.nextTemp("iz");
        fn.emit(cur + " = load i64, ptr " + curSlot);
        fn.emit(isZero + " = icmp eq i64 " + cur + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + casLbl);

        fn.startBlock(casLbl);
        String next = fn.nextTemp("nxt");
        String cas = fn.nextTemp("cas");
        String actual = fn.nextTemp("act");
        String ok = fn.nextTemp("ok");
        fn.emit(next + " = sub i64 " + cur + ", 1");
        fn.emit(cas + " = cmpxchg ptr " + sp + ", i64 " + cur + ", i64 " + next + " acq_rel monotonic, align 8");
        fn.emit(actual + " = extractvalue { i64, i1 } " + cas + ", 0");
        fn.emit(ok + " = extractvalue { i64, i1 } " + cas + ", 1");
        fn.emit("store i64 " + actual + ", ptr " + curSlot);
        fn.emitTerminator("br i1 " + ok + ", label %" + decOkLbl + ", label %" + loopLbl);

        fn.startBlock(decOkLbl);
        String wasOne = fn.nextTemp("w1");
        fn.emit(wasOne + " = icmp eq i64 " + cur + ", 1");
        fn.emitTerminator("br i1 " + wasOne + ", label %" + dropLbl + ", label %" + doneLbl);

        fn.startBlock(dropLbl);
        String oldLive = fn.nextTemp("olive");
        String dropFn = fn.nextTemp("dfn");
        String hasDrop = fn.nextTemp("hdfn");
        fn.emit(oldLive + " = atomicrmw sub ptr @" + ARC_LIVE_GLOBAL + ", i64 1 acq_rel, align 8");
        fn.emit(dropFn + " = call ptr @" + ARC_TAKE_DROP_FN + "(ptr %p)");
        fn.emit(hasDrop + " = icmp ne ptr " + dropFn + ", null");
        fn.emitTerminator("br i1 " + hasDrop + ", label %" + callDropLbl + ", label %" + relWeakLbl);

        fn.startBlock(callDropLbl);
        fn.emit("call void " + dropFn + "(ptr %p)");
        fn.emitTerminator("br label %" + relWeakLbl);

        fn.startBlock(relWeakLbl);
        fn.emit("call void @" + ARC_WEAK_RELEASE_FN + "(ptr %p)");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitWeakLockHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", ARC_WEAK_LOCK_FN, "ptr %p", false, true, false)
        );
        String curSlot = fn.emitEntryAlloca("i64", "cur");
        String slot = fn.nextTemp("slot");
        String found = fn.nextTemp("found");
        String retNullLbl = fn.nextLabel("awl.null");
        String initLbl = fn.nextLabel("awl.init");
        String loopLbl = fn.nextLabel("awl.loop");
        String chkMaxLbl = fn.nextLabel("awl.max");
        String ovfLbl = fn.nextLabel("awl.ovf");
        String casLbl = fn.nextLabel("awl.cas");
        String retOkLbl = fn.nextLabel("awl.ok");

        String isNull = fn.nextTemp("isnull");
        String findLbl = fn.nextLabel("awl.find");
        fn.emit(isNull + " = icmp eq ptr %p, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + retNullLbl + ", label %" + findLbl);

        fn.startBlock(findLbl);
        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(found + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("br i1 " + found + ", label %" + initLbl + ", label %" + retOkLbl);

        fn.startBlock(initLbl);
        String hdr = fn.nextTemp("hdr");
        String sp = fn.nextTemp("sp");
        String initVal = fn.nextTemp("iv");
        fn.emit(hdr + " = getelementptr i8, ptr %p, i64 -" + ARC_HEADER_SIZE_BYTES);
        fn.emit(sp + " = getelementptr " + ARC_HEADER_LLVM_TYPE + ", ptr " + hdr + ", i32 0, i32 0");
        fn.emit(initVal + " = load atomic i64, ptr " + sp + " monotonic, align 8");
        fn.emit("store i64 " + initVal + ", ptr " + curSlot);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isDead = fn.nextTemp("dead");
        fn.emit(cur + " = load i64, ptr " + curSlot);
        fn.emit(isDead + " = icmp eq i64 " + cur + ", 0");
        fn.emitTerminator("br i1 " + isDead + ", label %" + retNullLbl + ", label %" + chkMaxLbl);

        fn.startBlock(chkMaxLbl);
        String isMax = fn.nextTemp("imax");
        fn.emit(isMax + " = icmp eq i64 " + cur + ", -1");
        fn.emitTerminator("br i1 " + isMax + ", label %" + ovfLbl + ", label %" + casLbl);

        fn.startBlock(ovfLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ERROR, "ARC strong reference count overflow during weak lock", fn);

        fn.startBlock(casLbl);
        String next = fn.nextTemp("nxt");
        String cas = fn.nextTemp("cas");
        String actual = fn.nextTemp("act");
        String ok = fn.nextTemp("ok");
        fn.emit(next + " = add i64 " + cur + ", 1");
        fn.emit(cas + " = cmpxchg ptr " + sp + ", i64 " + cur + ", i64 " + next + " acq_rel monotonic, align 8");
        fn.emit(actual + " = extractvalue { i64, i1 } " + cas + ", 0");
        fn.emit(ok + " = extractvalue { i64, i1 } " + cas + ", 1");
        fn.emit("store i64 " + actual + ", ptr " + curSlot);
        fn.emitTerminator("br i1 " + ok + ", label %" + retOkLbl + ", label %" + loopLbl);

        fn.startBlock(retOkLbl);
        fn.emitTerminator("ret ptr %p");

        fn.startBlock(retNullLbl);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitIsManagedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", ARC_IS_MANAGED_FN, "ptr %p", false, true, false)
        );
        String slot = fn.nextTemp("slot");
        String res = fn.nextTemp("res");
        fn.emit(slot + " = call i64 @" + ARC_TABLE_FIND_FN + "(ptr %p)");
        fn.emit(res + " = icmp sge i64 " + slot + ", 0");
        fn.emitTerminator("ret i1 " + res);
        module.addFunction(fn);
    }

    private void emitLiveCountHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", ARC_LIVE_COUNT_FN, "", false, true, false)
        );
        String v = fn.nextTemp("live");
        fn.emit(v + " = load atomic i64, ptr @" + ARC_LIVE_GLOBAL + " acquire, align 8");
        fn.emitTerminator("ret i64 " + v);
        module.addFunction(fn);
    }

    private void emitHeaderCountHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", ARC_HEADER_COUNT_FN, "", false, true, false)
        );
        String v = fn.nextTemp("hdrs");
        fn.emit(v + " = load atomic i64, ptr @" + ARC_HEADERS_GLOBAL + " acquire, align 8");
        fn.emitTerminator("ret i64 " + v);
        module.addFunction(fn);
    }

    // ==================== Scope Cleanup Stack ====================

    private void emitScopePushHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_SCOPE_PUSH_FN, "ptr %node, ptr %slotPtr, ptr %releaseFn", false, true, false)
        );
        String prev = fn.nextTemp("prev");
        String p0 = fn.nextTemp("p0");
        String p1 = fn.nextTemp("p1");
        String p2 = fn.nextTemp("p2");
        fn.emit(prev + " = load ptr, ptr @" + ARC_TOP_GLOBAL);
        fn.emit(p0 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr %node, i32 0, i32 0");
        fn.emit(p1 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr %node, i32 0, i32 1");
        fn.emit(p2 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr %node, i32 0, i32 2");
        fn.emit("store ptr " + prev + ", ptr " + p0);
        fn.emit("store ptr %slotPtr, ptr " + p1);
        fn.emit("store ptr %releaseFn, ptr " + p2);
        fn.emit("store ptr %node, ptr @" + ARC_TOP_GLOBAL);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitUnwindToHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", ARC_UNWIND_TO_FN, "ptr %mark", false, true, false)
        );
        String loopLbl = fn.nextLabel("auw.loop");
        String bodyLbl = fn.nextLabel("auw.body");
        String callLbl = fn.nextLabel("auw.call");
        String doneLbl = fn.nextLabel("auw.done");

        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("cur");
        String isMark = fn.nextTemp("im");
        String isNull = fn.nextTemp("in");
        String stop = fn.nextTemp("stop");
        fn.emit(cur + " = load ptr, ptr @" + ARC_TOP_GLOBAL);
        fn.emit(isMark + " = icmp eq ptr " + cur + ", %mark");
        fn.emit(isNull + " = icmp eq ptr " + cur + ", null");
        fn.emit(stop + " = or i1 " + isMark + ", " + isNull);
        fn.emitTerminator("br i1 " + stop + ", label %" + doneLbl + ", label %" + bodyLbl);

        fn.startBlock(bodyLbl);
        String p0 = fn.nextTemp("p0");
        String p1 = fn.nextTemp("p1");
        String p2 = fn.nextTemp("p2");
        String prev = fn.nextTemp("prev");
        String slotPtr = fn.nextTemp("sp");
        String relFn = fn.nextTemp("rf");
        String hasFn = fn.nextTemp("hrf");
        fn.emit(p0 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr " + cur + ", i32 0, i32 0");
        fn.emit(p1 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr " + cur + ", i32 0, i32 1");
        fn.emit(p2 + " = getelementptr " + ARC_NODE_LLVM_TYPE + ", ptr " + cur + ", i32 0, i32 2");
        fn.emit(prev + " = load ptr, ptr " + p0);
        fn.emit(slotPtr + " = load ptr, ptr " + p1);
        fn.emit(relFn + " = load ptr, ptr " + p2);
        fn.emit("store ptr " + prev + ", ptr @" + ARC_TOP_GLOBAL);
        fn.emit(hasFn + " = icmp ne ptr " + relFn + ", null");
        fn.emitTerminator("br i1 " + hasFn + ", label %" + callLbl + ", label %" + loopLbl);

        fn.startBlock(callLbl);
        fn.emit("call void " + relFn + "(ptr " + slotPtr + ")");
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitSlotReleasePtrHelper(String fnName, String releaseFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", fnName, "ptr %slot", false, true, false)
        );
        String p = fn.nextTemp("p");
        fn.emit(p + " = load ptr, ptr %slot");
        fn.emit("store ptr null, ptr %slot");
        fn.emit("call void @" + releaseFn + "(ptr " + p + ")");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitSlotReleaseFatHelper(String fnName, int fieldIdx, String releaseFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", fnName, "ptr %slot", false, true, false)
        );
        String p1 = fn.nextTemp("p1");
        String targetPtr = (fieldIdx == 0) ? "%slot" : p1;
        String val = fn.nextTemp("p");
        fn.emit(p1 + " = getelementptr i8, ptr %slot, i64 8");
        fn.emit(val + " = load ptr, ptr " + targetPtr);
        fn.emit("store i64 0, ptr %slot");
        fn.emit("store i64 0, ptr " + p1);
        fn.emit("call void @" + releaseFn + "(ptr " + val + ")");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitSlotReleaseSliceViewHelper(String fnName, String releaseFn) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", fnName, "ptr %slot", false, true, false)
        );
        String p1 = fn.nextTemp("p1");
        String p2 = fn.nextTemp("p2");
        String owner = fn.nextTemp("own");
        fn.emit(p1 + " = getelementptr i8, ptr %slot, i64 8");
        fn.emit(p2 + " = getelementptr i8, ptr %slot, i64 16");
        fn.emit(owner + " = load ptr, ptr " + p2);
        fn.emit("store i64 0, ptr %slot");
        fn.emit("store i64 0, ptr " + p1);
        fn.emit("store i64 0, ptr " + p2);
        fn.emit("call void @" + releaseFn + "(ptr " + owner + ")");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    void emitAllocatorRuntimeHelpers() {
        runtime.declareMalloc();
        runtime.declareCalloc();
        runtime.declareRealloc();
        runtime.declareFree();

        cg.addGlobalDef(ALLOC_HOOK_GLOBAL, true, false, "global ptr null");
        cg.addGlobalDef(CALLOC_HOOK_GLOBAL, true, false, "global ptr null");
        cg.addGlobalDef(REALLOC_HOOK_GLOBAL, true, false, "global ptr null");
        cg.addGlobalDef(FREE_HOOK_GLOBAL, true, false, "global ptr null");

        // __mar_raw_alloc(i64 %size) -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("ptr", RAW_ALLOC_FN, "i64 %size", false, true, false)
            );
            String hook = fn.nextTemp("hk");
            String isNull = fn.nextTemp("isn");
            String target = fn.nextTemp("tgt");
            String res = fn.nextTemp("res");
            fn.emit(hook + " = load atomic ptr, ptr @" + ALLOC_HOOK_GLOBAL + " acquire, align 8");
            fn.emit(isNull + " = icmp eq ptr " + hook + ", null");
            fn.emit(target + " = select i1 " + isNull + ", ptr @malloc, ptr " + hook);
            fn.emit(res + " = call ptr " + target + "(i64 %size)");
            fn.emitTerminator("ret ptr " + res);
            module.addFunction(fn);
        }

        // __mar_raw_calloc(i64 %count, i64 %elemSize) -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("ptr", RAW_CALLOC_FN, "i64 %count, i64 %elemSize", false, true, false)
            );
            String hook = fn.nextTemp("hk");
            String isNull = fn.nextTemp("isn");
            String target = fn.nextTemp("tgt");
            String res = fn.nextTemp("res");
            fn.emit(hook + " = load atomic ptr, ptr @" + CALLOC_HOOK_GLOBAL + " acquire, align 8");
            fn.emit(isNull + " = icmp eq ptr " + hook + ", null");
            fn.emit(target + " = select i1 " + isNull + ", ptr @calloc, ptr " + hook);
            fn.emit(res + " = call ptr " + target + "(i64 %count, i64 %elemSize)");
            fn.emitTerminator("ret ptr " + res);
            module.addFunction(fn);
        }

        // __mar_raw_realloc(ptr %p, i64 %newSize) -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("ptr", RAW_REALLOC_FN, "ptr %p, i64 %newSize", false, true, false)
            );
            String hook = fn.nextTemp("hk");
            String isNull = fn.nextTemp("isn");
            String target = fn.nextTemp("tgt");
            String res = fn.nextTemp("res");
            fn.emit(hook + " = load atomic ptr, ptr @" + REALLOC_HOOK_GLOBAL + " acquire, align 8");
            fn.emit(isNull + " = icmp eq ptr " + hook + ", null");
            fn.emit(target + " = select i1 " + isNull + ", ptr @realloc, ptr " + hook);
            fn.emit(res + " = call ptr " + target + "(ptr %p, i64 %newSize)");
            fn.emitTerminator("ret ptr " + res);
            module.addFunction(fn);
        }

        // __mar_raw_free(ptr %p) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", RAW_FREE_FN, "ptr %p", false, true, false)
            );
            String hook = fn.nextTemp("hk");
            String isNull = fn.nextTemp("isn");
            String target = fn.nextTemp("tgt");
            fn.emit(hook + " = load atomic ptr, ptr @" + FREE_HOOK_GLOBAL + " acquire, align 8");
            fn.emit(isNull + " = icmp eq ptr " + hook + ", null");
            fn.emit(target + " = select i1 " + isNull + ", ptr @free, ptr " + hook);
            fn.emit("call void " + target + "(ptr %p)");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // __mar_set_allocator(ptr %allocFn, ptr %callocFn, ptr %reallocFn, ptr %freeFn) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", SET_ALLOCATOR_FN, "ptr %a, ptr %c, ptr %r, ptr %f", false, true, false)
            );
            fn.emit("store atomic ptr %a, ptr @" + ALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr %c, ptr @" + CALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr %r, ptr @" + REALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr %f, ptr @" + FREE_HOOK_GLOBAL + " release, align 8");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // __mar_reset_allocator() -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", RESET_ALLOCATOR_FN, "", false, true, false)
            );
            fn.emit("store atomic ptr null, ptr @" + ALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr null, ptr @" + CALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr null, ptr @" + REALLOC_HOOK_GLOBAL + " release, align 8");
            fn.emit("store atomic ptr null, ptr @" + FREE_HOOK_GLOBAL + " release, align 8");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }
    }
}
