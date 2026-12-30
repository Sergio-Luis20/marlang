package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.BuiltinTypes;

/**
 * Emits on-demand LLVM IR runtime helpers for Stage 14d-2:
 * <ul>
 *   <li>Reentrant object monitors ({@code @__mar_monitor_enter}, {@code @__mar_monitor_exit},
 *       {@code @__mar_monitor_exit_slot}) backed by an external open-addressed monitor table
 *       (zero object header bloat, full seq_cst happens-before barriers, cross-platform Windows/POSIX);</li>
 *   <li>First-class {@code type} reflection helpers ({@code @__mar_type_name}, {@code @__mar_type_eq},
 *       {@code @__mar_type_super}, {@code @__mar_type_is_subtype});</li>
 *   <li>Safe manual {@code free(ptr)} guard ({@code @__mar_safe_free}) rejecting ARC-managed and stack pointers
 *       with {@code IllegalArgumentException} outside {@code unsafe} contexts.</li>
 * </ul>
 */
final class LlvmSyncRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    private boolean declaredMonitorTypes = false;

    LlvmSyncRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
    }

    void declareMonitorTypes() {
        if (declaredMonitorTypes) {
            return;
        }
        declaredMonitorTypes = true;
        // { ptr key, i64 ownerTid, i64 recursionDepth }
        module.addTypeDefinition(LlvmRuntimeEmitter.MON_ENTRY_LLVM_TYPE + " = type { ptr, i64, i64 }");
    }

    private void declareOsYield() {
        if (cg.targetPlatform().isWindows()) {
            module.declareExtern("SwitchToThread", "declare i32 @SwitchToThread()");
        } else {
            module.declareExtern("sched_yield", "declare i32 @sched_yield()");
        }
    }

    private void emitOsYield(FunctionBuilder fn) {
        if (cg.targetPlatform().isWindows()) {
            fn.emit("call i32 @SwitchToThread()");
        } else {
            fn.emit("call i32 @sched_yield()");
        }
    }

    void emitMonitorHelpers() {
        declareMonitorTypes();
        declareOsYield();
        runtime.requireExceptionRuntime();

        // Thread-unique address anchor (zero syscalls, unique non-zero ID per OS thread)
        cg.addGlobalDef("__mar_sync_tid_anchor", true, false, "thread_local global i8 0");
        cg.addGlobalDef("__mar_mon_lock", true, false, "global i32 0");
        cg.addGlobalDef("__mar_mon_entries", true, false, "global ptr null");
        cg.addGlobalDef("__mar_mon_cap", true, false, "global i64 0");
        cg.addGlobalDef("__mar_mon_used", true, false, "global i64 0");

        emitMonitorSpinLockHelpers();
        emitMonitorRehashHelper();
        emitMonitorEnterHelper();
        emitMonitorExitHelper();
        emitMonitorExitSlotHelper();
    }

    private void emitMonitorSpinLockHelpers() {
        FunctionBuilder acq = new FunctionBuilder(
                cg.buildFunctionHeader("void", "__mar_mon_lock_acquire", "", false, true, false)
        );
        String loop = acq.nextLabel("ml.loop");
        String spin = acq.nextLabel("ml.spin");
        String done = acq.nextLabel("ml.done");
        acq.emitTerminator("br label %" + loop);

        acq.startBlock(loop);
        String old = acq.nextTemp("old");
        String ok = acq.nextTemp("ok");
        acq.emit(old + " = atomicrmw xchg ptr @__mar_mon_lock, i32 1 acquire");
        acq.emit(ok + " = icmp eq i32 " + old + ", 0");
        acq.emitTerminator("br i1 " + ok + ", label %" + done + ", label %" + spin);

        acq.startBlock(spin);
        emitOsYield(acq);
        acq.emitTerminator("br label %" + loop);

        acq.startBlock(done);
        acq.emitTerminator("ret void");
        module.addFunction(acq);

        FunctionBuilder rel = new FunctionBuilder(
                cg.buildFunctionHeader("void", "__mar_mon_lock_release", "", false, true, false)
        );
        rel.emit("store atomic i32 0, ptr @__mar_mon_lock release, align 4");
        rel.emitTerminator("ret void");
        module.addFunction(rel);
    }

    private void emitMonitorRehashHelper() {
        String entryTy = LlvmRuntimeEmitter.MON_ENTRY_LLVM_TYPE;
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", "__mar_mon_rehash", "", false, true, false)
        );
        String oldCap = fn.nextTemp("ocap");
        String isZero = fn.nextTemp("iz");
        String doubled = fn.nextTemp("dbl");
        String newCap = fn.nextTemp("ncap");
        String newArr = fn.nextTemp("narr");
        String oldArr = fn.nextTemp("oarr");
        String hasOld = fn.nextTemp("ho");
        String copyInit = fn.nextLabel("mr.cinit");
        String copyCond = fn.nextLabel("mr.ccond");
        String copyBody = fn.nextLabel("mr.cbody");
        String insInit = fn.nextLabel("mr.iinit");
        String insProbe = fn.nextLabel("mr.iprobe");
        String insPlace = fn.nextLabel("mr.iplace");
        String insNext = fn.nextLabel("mr.inext");
        String copyStep = fn.nextLabel("mr.cstep");
        String finish = fn.nextLabel("mr.fin");

        fn.emit(oldCap + " = load i64, ptr @__mar_mon_cap");
        fn.emit(isZero + " = icmp eq i64 " + oldCap + ", 0");
        fn.emit(doubled + " = shl i64 " + oldCap + ", 1");
        fn.emit(newCap + " = select i1 " + isZero + ", i64 64, i64 " + doubled);
        fn.emit(newArr + " = call ptr @" + LlvmRuntimeEmitter.RAW_CALLOC_FN + "(i64 " + newCap + ", i64 24)");
        fn.emit(oldArr + " = load ptr, ptr @__mar_mon_entries");
        String newUsedSlot = fn.emitEntryAlloca("i64", "nused");
        fn.emit("store i64 0, ptr " + newUsedSlot);
        fn.emit(hasOld + " = icmp ne ptr " + oldArr + ", null");
        fn.emitTerminator("br i1 " + hasOld + ", label %" + copyInit + ", label %" + finish);

        fn.startBlock(copyInit);
        String iSlot = fn.emitEntryAlloca("i64", "ci");
        fn.emit("store i64 0, ptr " + iSlot);
        fn.emitTerminator("br label %" + copyCond);

        fn.startBlock(copyCond);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("m");
        fn.emit(i + " = load i64, ptr " + iSlot);
        fn.emit(more + " = icmp ult i64 " + i + ", " + oldCap);
        fn.emitTerminator("br i1 " + more + ", label %" + copyBody + ", label %" + finish);

        fn.startBlock(copyBody);
        String ep = fn.nextTemp("ep");
        String kp = fn.nextTemp("kp"), key = fn.nextTemp("key");
        String op = fn.nextTemp("op"), own = fn.nextTemp("own");
        String dp = fn.nextTemp("dp"), dep = fn.nextTemp("dep");
        String alive = fn.nextTemp("alive");
        fn.emit(ep + " = getelementptr " + entryTy + ", ptr " + oldArr + ", i64 " + i);
        fn.emit(kp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(key + " = load ptr, ptr " + kp);
        fn.emit(op + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit(own + " = load i64, ptr " + op);
        fn.emit(dp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit(dep + " = load i64, ptr " + dp);
        // Only preserve actively-locked entries (ownerTid != 0), garbage-collecting idle monitors!
        fn.emit(alive + " = icmp ne i64 " + own + ", 0");
        fn.emitTerminator("br i1 " + alive + ", label %" + insInit + ", label %" + copyStep);

        fn.startBlock(insInit);
        String ki = fn.nextTemp("ki"), kh = fn.nextTemp("kh"), mask = fn.nextTemp("mask"), startSlot = fn.nextTemp("ss");
        fn.emit(ki + " = ptrtoint ptr " + key + " to i64");
        fn.emit(kh + " = lshr i64 " + ki + ", 4");
        fn.emit(mask + " = sub i64 " + newCap + ", 1");
        fn.emit(startSlot + " = and i64 " + kh + ", " + mask);
        String pSlot = fn.emitEntryAlloca("i64", "ps");
        fn.emit("store i64 " + startSlot + ", ptr " + pSlot);
        fn.emitTerminator("br label %" + insProbe);

        fn.startBlock(insProbe);
        String p = fn.nextTemp("p");
        String nep = fn.nextTemp("nep"), nkp = fn.nextTemp("nkp"), nk = fn.nextTemp("nk"), empty = fn.nextTemp("emp");
        fn.emit(p + " = load i64, ptr " + pSlot);
        fn.emit(nep + " = getelementptr " + entryTy + ", ptr " + newArr + ", i64 " + p);
        fn.emit(nkp + " = getelementptr " + entryTy + ", ptr " + nep + ", i32 0, i32 0");
        fn.emit(nk + " = load ptr, ptr " + nkp);
        fn.emit(empty + " = icmp eq ptr " + nk + ", null");
        fn.emitTerminator("br i1 " + empty + ", label %" + insPlace + ", label %" + insNext);

        fn.startBlock(insPlace);
        String nop = fn.nextTemp("nop"), ndp = fn.nextTemp("ndp"), cu = fn.nextTemp("cu"), nu = fn.nextTemp("nu");
        fn.emit("store ptr " + key + ", ptr " + nkp);
        fn.emit(nop + " = getelementptr " + entryTy + ", ptr " + nep + ", i32 0, i32 1");
        fn.emit("store i64 " + own + ", ptr " + nop);
        fn.emit(ndp + " = getelementptr " + entryTy + ", ptr " + nep + ", i32 0, i32 2");
        fn.emit("store i64 " + dep + ", ptr " + ndp);
        fn.emit(cu + " = load i64, ptr " + newUsedSlot);
        fn.emit(nu + " = add i64 " + cu + ", 1");
        fn.emit("store i64 " + nu + ", ptr " + newUsedSlot);
        fn.emitTerminator("br label %" + copyStep);

        fn.startBlock(insNext);
        String p1 = fn.nextTemp("p1"), p2 = fn.nextTemp("p2");
        fn.emit(p1 + " = add i64 " + p + ", 1");
        fn.emit(p2 + " = and i64 " + p1 + ", " + mask);
        fn.emit("store i64 " + p2 + ", ptr " + pSlot);
        fn.emitTerminator("br label %" + insProbe);

        fn.startBlock(copyStep);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + iSlot);
        fn.emitTerminator("br label %" + copyCond);

        fn.startBlock(finish);
        String freeOldLbl = fn.nextLabel("mr.free");
        String storeNewLbl = fn.nextLabel("mr.store");
        fn.emitTerminator("br i1 " + hasOld + ", label %" + freeOldLbl + ", label %" + storeNewLbl);

        fn.startBlock(freeOldLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.RAW_FREE_FN + "(ptr " + oldArr + ")");
        fn.emitTerminator("br label %" + storeNewLbl);

        fn.startBlock(storeNewLbl);
        String finUsed = fn.nextTemp("fused");
        fn.emit(finUsed + " = load i64, ptr " + newUsedSlot);
        fn.emit("store ptr " + newArr + ", ptr @__mar_mon_entries");
        fn.emit("store i64 " + newCap + ", ptr @__mar_mon_cap");
        fn.emit("store i64 " + finUsed + ", ptr @__mar_mon_used");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitMonitorEnterHelper() {
        String entryTy = LlvmRuntimeEmitter.MON_ENTRY_LLVM_TYPE;
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.MON_ENTER_FN, "ptr %obj", false, true, false)
        );
        String isNull = fn.nextTemp("isn");
        String nullLbl = fn.nextLabel("me.null");
        String startLbl = fn.nextLabel("me.start");
        String retryLbl = fn.nextLabel("me.retry");
        String needGrowLbl = fn.nextLabel("me.grow");
        String probeInitLbl = fn.nextLabel("me.pinit");
        String probeLbl = fn.nextLabel("me.probe");
        String insertLbl = fn.nextLabel("me.ins");
        String matchLbl = fn.nextLabel("me.match");
        String reentLbl = fn.nextLabel("me.reent");
        String checkFreeLbl = fn.nextLabel("me.chkfree");
        String claimLbl = fn.nextLabel("me.claim");
        String contendedLbl = fn.nextLabel("me.contend");
        String nextSlotLbl = fn.nextLabel("me.next");
        String doneLbl = fn.nextLabel("me.done");

        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + startLbl);

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot synchronize on null object", fn);

        fn.startBlock(startLbl);
        String tid = fn.nextTemp("tid");
        fn.emit(tid + " = ptrtoint ptr @__mar_sync_tid_anchor to i64");
        String idxSlot = fn.emitEntryAlloca("i64", "pidx");
        fn.emitTerminator("br label %" + retryLbl);

        fn.startBlock(retryLbl);
        fn.emit("call void @__mar_mon_lock_acquire()");
        String cap = fn.nextTemp("cap");
        String used = fn.nextTemp("used");
        String used2 = fn.nextTemp("used2");
        String capZero = fn.nextTemp("cz");
        String full = fn.nextTemp("full");
        String grow = fn.nextTemp("grow");
        fn.emit(cap + " = load i64, ptr @__mar_mon_cap");
        fn.emit(used + " = load i64, ptr @__mar_mon_used");
        fn.emit(used2 + " = shl i64 " + used + ", 1");
        fn.emit(capZero + " = icmp eq i64 " + cap + ", 0");
        fn.emit(full + " = icmp uge i64 " + used2 + ", " + cap);
        fn.emit(grow + " = or i1 " + capZero + ", " + full);
        fn.emitTerminator("br i1 " + grow + ", label %" + needGrowLbl + ", label %" + probeInitLbl);

        fn.startBlock(needGrowLbl);
        fn.emit("call void @__mar_mon_rehash()");
        fn.emitTerminator("br label %" + probeInitLbl);

        fn.startBlock(probeInitLbl);
        String arr = fn.nextTemp("arr");
        String curCap = fn.nextTemp("ccap");
        String mask = fn.nextTemp("mask");
        String oi = fn.nextTemp("oi");
        String oh = fn.nextTemp("oh");
        String s0 = fn.nextTemp("s0");
        fn.emit(arr + " = load ptr, ptr @__mar_mon_entries");
        fn.emit(curCap + " = load i64, ptr @__mar_mon_cap");
        fn.emit(mask + " = sub i64 " + curCap + ", 1");
        fn.emit(oi + " = ptrtoint ptr %obj to i64");
        fn.emit(oh + " = lshr i64 " + oi + ", 4");
        fn.emit(s0 + " = and i64 " + oh + ", " + mask);
        fn.emit("store i64 " + s0 + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLbl);

        fn.startBlock(probeLbl);
        String idx = fn.nextTemp("idx");
        String ep = fn.nextTemp("ep");
        String kp = fn.nextTemp("kp");
        String k = fn.nextTemp("k");
        String isEmp = fn.nextTemp("isemp");
        String isHit = fn.nextTemp("ishit");
        String chkHitLbl = fn.nextLabel("me.chkhit");
        fn.emit(idx + " = load i64, ptr " + idxSlot);
        fn.emit(ep + " = getelementptr " + entryTy + ", ptr " + arr + ", i64 " + idx);
        fn.emit(kp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(k + " = load ptr, ptr " + kp);
        fn.emit(isEmp + " = icmp eq ptr " + k + ", null");
        fn.emitTerminator("br i1 " + isEmp + ", label %" + insertLbl + ", label %" + chkHitLbl);

        fn.startBlock(chkHitLbl);
        fn.emit(isHit + " = icmp eq ptr " + k + ", %obj");
        fn.emitTerminator("br i1 " + isHit + ", label %" + matchLbl + ", label %" + nextSlotLbl);

        fn.startBlock(insertLbl);
        String iop = fn.nextTemp("iop"), idp = fn.nextTemp("idp"), u0 = fn.nextTemp("u0"), u1 = fn.nextTemp("u1");
        fn.emit("store ptr %obj, ptr " + kp);
        fn.emit(iop + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit("store i64 " + tid + ", ptr " + iop);
        fn.emit(idp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit("store i64 1, ptr " + idp);
        fn.emit(u0 + " = load i64, ptr @__mar_mon_used");
        fn.emit(u1 + " = add i64 " + u0 + ", 1");
        fn.emit("store i64 " + u1 + ", ptr @__mar_mon_used");
        fn.emit("call void @__mar_mon_lock_release()");
        fn.emit("fence seq_cst");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(matchLbl);
        String mop = fn.nextTemp("mop"), mdp = fn.nextTemp("mdp"), own = fn.nextTemp("own"), isMine = fn.nextTemp("mine");
        fn.emit(mop + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit(mdp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit(own + " = load i64, ptr " + mop);
        fn.emit(isMine + " = icmp eq i64 " + own + ", " + tid);
        fn.emitTerminator("br i1 " + isMine + ", label %" + reentLbl + ", label %" + checkFreeLbl);

        fn.startBlock(reentLbl);
        String d0 = fn.nextTemp("d0"), d1 = fn.nextTemp("d1");
        fn.emit(d0 + " = load i64, ptr " + mdp);
        fn.emit(d1 + " = add i64 " + d0 + ", 1");
        fn.emit("store i64 " + d1 + ", ptr " + mdp);
        fn.emit("call void @__mar_mon_lock_release()");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(checkFreeLbl);
        String isFree = fn.nextTemp("free");
        fn.emit(isFree + " = icmp eq i64 " + own + ", 0");
        fn.emitTerminator("br i1 " + isFree + ", label %" + claimLbl + ", label %" + contendedLbl);

        fn.startBlock(claimLbl);
        fn.emit("store i64 " + tid + ", ptr " + mop);
        fn.emit("store i64 1, ptr " + mdp);
        fn.emit("call void @__mar_mon_lock_release()");
        fn.emit("fence seq_cst");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(contendedLbl);
        fn.emit("call void @__mar_mon_lock_release()");
        emitOsYield(fn);
        fn.emitTerminator("br label %" + retryLbl);

        fn.startBlock(nextSlotLbl);
        String n1 = fn.nextTemp("n1"), n2 = fn.nextTemp("n2");
        fn.emit(n1 + " = add i64 " + idx + ", 1");
        fn.emit(n2 + " = and i64 " + n1 + ", " + mask);
        fn.emit("store i64 " + n2 + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitMonitorExitHelper() {
        String entryTy = LlvmRuntimeEmitter.MON_ENTRY_LLVM_TYPE;
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.MON_EXIT_FN, "ptr %obj", false, true, false)
        );
        String isNull = fn.nextTemp("isn");
        String workLbl = fn.nextLabel("mx.work");
        String probeLbl = fn.nextLabel("mx.probe");
        String chkHitLbl = fn.nextLabel("mx.chkhit");
        String hitLbl = fn.nextLabel("mx.hit");
        String unlockLbl = fn.nextLabel("mx.unlock");
        String nextLbl = fn.nextLabel("mx.next");
        String relLockLbl = fn.nextLabel("mx.rellock");
        String doneLbl = fn.nextLabel("mx.done");

        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + workLbl);

        fn.startBlock(workLbl);
        fn.emit("fence seq_cst");
        fn.emit("call void @__mar_mon_lock_acquire()");
        String arr = fn.nextTemp("arr"), cap = fn.nextTemp("cap"), hasArr = fn.nextTemp("ha");
        String pInitLbl = fn.nextLabel("mx.pinit");
        fn.emit(arr + " = load ptr, ptr @__mar_mon_entries");
        fn.emit(cap + " = load i64, ptr @__mar_mon_cap");
        fn.emit(hasArr + " = icmp ne ptr " + arr + ", null");
        fn.emitTerminator("br i1 " + hasArr + ", label %" + pInitLbl + ", label %" + relLockLbl);

        fn.startBlock(pInitLbl);
        String mask = fn.nextTemp("mask"), oi = fn.nextTemp("oi"), oh = fn.nextTemp("oh"), s0 = fn.nextTemp("s0");
        String idxSlot = fn.emitEntryAlloca("i64", "xidx");
        fn.emit(mask + " = sub i64 " + cap + ", 1");
        fn.emit(oi + " = ptrtoint ptr %obj to i64");
        fn.emit(oh + " = lshr i64 " + oi + ", 4");
        fn.emit(s0 + " = and i64 " + oh + ", " + mask);
        fn.emit("store i64 " + s0 + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLbl);

        fn.startBlock(probeLbl);
        String idx = fn.nextTemp("idx"), ep = fn.nextTemp("ep"), kp = fn.nextTemp("kp"), k = fn.nextTemp("k");
        String isEmp = fn.nextTemp("emp");
        fn.emit(idx + " = load i64, ptr " + idxSlot);
        fn.emit(ep + " = getelementptr " + entryTy + ", ptr " + arr + ", i64 " + idx);
        fn.emit(kp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 0");
        fn.emit(k + " = load ptr, ptr " + kp);
        fn.emit(isEmp + " = icmp eq ptr " + k + ", null");
        fn.emitTerminator("br i1 " + isEmp + ", label %" + relLockLbl + ", label %" + chkHitLbl);

        fn.startBlock(chkHitLbl);
        String hit = fn.nextTemp("hit");
        fn.emit(hit + " = icmp eq ptr " + k + ", %obj");
        fn.emitTerminator("br i1 " + hit + ", label %" + hitLbl + ", label %" + nextLbl);

        fn.startBlock(hitLbl);
        String dp = fn.nextTemp("dp"), d0 = fn.nextTemp("d0"), pos = fn.nextTemp("pos"), d1 = fn.nextTemp("d1"), zeroNow = fn.nextTemp("zn");
        String decLbl = fn.nextLabel("mx.dec");
        fn.emit(dp + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 2");
        fn.emit(d0 + " = load i64, ptr " + dp);
        fn.emit(pos + " = icmp ugt i64 " + d0 + ", 0");
        fn.emitTerminator("br i1 " + pos + ", label %" + decLbl + ", label %" + relLockLbl);

        fn.startBlock(decLbl);
        fn.emit(d1 + " = sub i64 " + d0 + ", 1");
        fn.emit("store i64 " + d1 + ", ptr " + dp);
        fn.emit(zeroNow + " = icmp eq i64 " + d1 + ", 0");
        fn.emitTerminator("br i1 " + zeroNow + ", label %" + unlockLbl + ", label %" + relLockLbl);

        fn.startBlock(unlockLbl);
        String op = fn.nextTemp("op");
        fn.emit(op + " = getelementptr " + entryTy + ", ptr " + ep + ", i32 0, i32 1");
        fn.emit("store i64 0, ptr " + op);
        fn.emitTerminator("br label %" + relLockLbl);

        fn.startBlock(nextLbl);
        String n1 = fn.nextTemp("n1"), n2 = fn.nextTemp("n2");
        fn.emit(n1 + " = add i64 " + idx + ", 1");
        fn.emit(n2 + " = and i64 " + n1 + ", " + mask);
        fn.emit("store i64 " + n2 + ", ptr " + idxSlot);
        fn.emitTerminator("br label %" + probeLbl);

        fn.startBlock(relLockLbl);
        fn.emit("call void @__mar_mon_lock_release()");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitMonitorExitSlotHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.MON_EXIT_SLOT_FN, "ptr %slot", false, true, false)
        );
        String obj = fn.nextTemp("obj");
        String nonNull = fn.nextTemp("nn");
        String exitLbl = fn.nextLabel("mxs.exit");
        String doneLbl = fn.nextLabel("mxs.done");
        fn.emit(obj + " = load ptr, ptr %slot");
        fn.emit("store ptr null, ptr %slot");
        fn.emit(nonNull + " = icmp ne ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + nonNull + ", label %" + exitLbl + ", label %" + doneLbl);

        fn.startBlock(exitLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.MON_EXIT_FN + "(ptr " + obj + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    // ==================== First-Class 'type' Reflection Helpers ====================

    void emitTypeHelpers() {
        runtime.declareOoTypes();
        runtime.declareStrlen();
        runtime.requireCstrEq();
        runtime.requireOoIsSubtype();

        // @__mar_type_name(ptr %ti) -> { ptr, i64 }
        FunctionBuilder nameFn = new FunctionBuilder(
                cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, LlvmRuntimeEmitter.TYPE_NAME_FN, "ptr %ti", false, true, false)
        );
        StringGlobal nulStr = module.internString("null");
        String isNull = nameFn.nextTemp("isn");
        String nulLbl = nameFn.nextLabel("tn.null");
        String okLbl = nameFn.nextLabel("tn.ok");
        nameFn.emit(isNull + " = icmp eq ptr %ti, null");
        nameFn.emitTerminator("br i1 " + isNull + ", label %" + nulLbl + ", label %" + okLbl);

        nameFn.startBlock(nulLbl);
        nameFn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " "
                + LlvmRuntimeEmitter.packSlice(nameFn, nulStr.globalName(), "4", "tn.ns"));

        nameFn.startBlock(okLbl);
        String cstrPtr = nameFn.nextTemp("np"), cstr = nameFn.nextTemp("ns"), len = nameFn.nextTemp("nl");
        nameFn.emit(cstrPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 0");
        nameFn.emit(cstr + " = load ptr, ptr " + cstrPtr);
        nameFn.emit(len + " = call i64 @strlen(ptr " + cstr + ")");
        nameFn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " "
                + LlvmRuntimeEmitter.packSlice(nameFn, cstr, len, "tn.s"));
        module.addFunction(nameFn);

        // @__mar_type_eq(ptr %a, ptr %b) -> i1
        FunctionBuilder eqFn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", LlvmRuntimeEmitter.TYPE_EQ_FN, "ptr %a, ptr %b", false, true, false)
        );
        String samePtr = eqFn.nextTemp("sp"), aNull = eqFn.nextTemp("an"), bNull = eqFn.nextTemp("bn"), anyNull = eqFn.nextTemp("anyn");
        String trueLbl = eqFn.nextLabel("te.true");
        String chkNullLbl = eqFn.nextLabel("te.chkn");
        String falseLbl = eqFn.nextLabel("te.false");
        String cmpNameLbl = eqFn.nextLabel("te.cmp");
        eqFn.emit(samePtr + " = icmp eq ptr %a, %b");
        eqFn.emitTerminator("br i1 " + samePtr + ", label %" + trueLbl + ", label %" + chkNullLbl);

        eqFn.startBlock(trueLbl);
        eqFn.emitTerminator("ret i1 true");

        eqFn.startBlock(chkNullLbl);
        eqFn.emit(aNull + " = icmp eq ptr %a, null");
        eqFn.emit(bNull + " = icmp eq ptr %b, null");
        eqFn.emit(anyNull + " = or i1 " + aNull + ", " + bNull);
        eqFn.emitTerminator("br i1 " + anyNull + ", label %" + falseLbl + ", label %" + cmpNameLbl);

        eqFn.startBlock(falseLbl);
        eqFn.emitTerminator("ret i1 false");

        eqFn.startBlock(cmpNameLbl);
        String ap = eqFn.nextTemp("ap"), an = eqFn.nextTemp("anm");
        String bp = eqFn.nextTemp("bp"), bn = eqFn.nextTemp("bnm");
        String ceq = eqFn.nextTemp("ceq");
        eqFn.emit(ap + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %a, i32 0, i32 0");
        eqFn.emit(an + " = load ptr, ptr " + ap);
        eqFn.emit(bp + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %b, i32 0, i32 0");
        eqFn.emit(bn + " = load ptr, ptr " + bp);
        eqFn.emit(ceq + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + an + ", ptr " + bn + ")");
        eqFn.emitTerminator("ret i1 " + ceq);
        module.addFunction(eqFn);

        // @__mar_type_super(ptr %ti) -> ptr
        FunctionBuilder supFn = new FunctionBuilder(
                cg.buildFunctionHeader("ptr", LlvmRuntimeEmitter.TYPE_SUPER_FN, "ptr %ti", false, true, false)
        );
        String sn = supFn.nextTemp("sn"), snLbl = supFn.nextLabel("ts.null"), sokLbl = supFn.nextLabel("ts.ok");
        supFn.emit(sn + " = icmp eq ptr %ti, null");
        supFn.emitTerminator("br i1 " + sn + ", label %" + snLbl + ", label %" + sokLbl);
        supFn.startBlock(snLbl);
        supFn.emitTerminator("ret ptr null");
        supFn.startBlock(sokLbl);
        String spp = supFn.nextTemp("spp"), spv = supFn.nextTemp("spv");
        supFn.emit(spp + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 1");
        supFn.emit(spv + " = load ptr, ptr " + spp);
        supFn.emitTerminator("ret ptr " + spv);
        module.addFunction(supFn);

        // @__mar_type_is_subtype(ptr %sub, ptr %sup) -> i1
        FunctionBuilder subFn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", LlvmRuntimeEmitter.TYPE_IS_SUBTYPE_FN, "ptr %sub, ptr %sup", false, true, false)
        );
        String subN = subFn.nextTemp("subn"), supN = subFn.nextTemp("supn"), eitherN = subFn.nextTemp("en");
        String fLbl = subFn.nextLabel("tis.f"), eqChkLbl = subFn.nextLabel("tis.eq"), tLbl = subFn.nextLabel("tis.t"), chainLbl = subFn.nextLabel("tis.chain");
        subFn.emit(subN + " = icmp eq ptr %sub, null");
        subFn.emit(supN + " = icmp eq ptr %sup, null");
        subFn.emit(eitherN + " = or i1 " + subN + ", " + supN);
        subFn.emitTerminator("br i1 " + eitherN + ", label %" + fLbl + ", label %" + eqChkLbl);

        subFn.startBlock(fLbl);
        subFn.emitTerminator("ret i1 false");

        subFn.startBlock(eqChkLbl);
        String same = subFn.nextTemp("same");
        subFn.emit(same + " = call i1 @" + LlvmRuntimeEmitter.TYPE_EQ_FN + "(ptr %sub, ptr %sup)");
        subFn.emitTerminator("br i1 " + same + ", label %" + tLbl + ", label %" + chainLbl);

        subFn.startBlock(tLbl);
        subFn.emitTerminator("ret i1 true");

        subFn.startBlock(chainLbl);
        String isSub = subFn.nextTemp("issub");
        subFn.emit(isSub + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_SUBTYPE_FN + "(ptr %sub, ptr %sup)");
        subFn.emitTerminator("ret i1 " + isSub);
        module.addFunction(subFn);
    }

    // ==================== Safe Manual free(ptr) Validation Helper ====================

    void emitSafeFreeHelper() {
        runtime.requireArcRuntime();
        runtime.requireExceptionRuntime();
        runtime.declareFree();

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", LlvmRuntimeEmitter.SAFE_FREE_FN, "ptr %p", false, true, false)
        );
        String isNull = fn.nextTemp("isn");
        String doneLbl = fn.nextLabel("sf.done");
        String chkArcLbl = fn.nextLabel("sf.arc");
        String arcTrapLbl = fn.nextLabel("sf.arctrap");
        String chkStackLbl = fn.nextLabel("sf.stk");
        String stkTrapLbl = fn.nextLabel("sf.stktrap");
        String doFreeLbl = fn.nextLabel("sf.free");

        fn.emit(isNull + " = icmp eq ptr %p, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + chkArcLbl);

        fn.startBlock(chkArcLbl);
        String isArc = fn.nextTemp("isarc");
        fn.emit(isArc + " = call i1 @" + LlvmRuntimeEmitter.ARC_IS_MANAGED_FN + "(ptr %p)");
        fn.emitTerminator("br i1 " + isArc + ", label %" + arcTrapLbl + ", label %" + chkStackLbl);

        fn.startBlock(arcTrapLbl);
        runtime.emitThrowBuiltin(
                BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION,
                "Cannot manually free an ARC-managed pointer outside an 'unsafe' block",
                fn
        );

        fn.startBlock(chkStackLbl);
        String marker = fn.emitEntryAlloca("i8", "stk.mark");
        String pInt = fn.nextTemp("pi"), spInt = fn.nextTemp("spi"), diff = fn.nextTemp("sdiff"), inStk = fn.nextTemp("instk");
        fn.emit(pInt + " = ptrtoint ptr %p to i64");
        fn.emit(spInt + " = ptrtoint ptr " + marker + " to i64");
        fn.emit(diff + " = sub i64 " + pInt + ", " + spInt);
        fn.emit(inStk + " = icmp ult i64 " + diff + ", 65536");
        fn.emitTerminator("br i1 " + inStk + ", label %" + stkTrapLbl + ", label %" + doFreeLbl);

        fn.startBlock(stkTrapLbl);
        runtime.emitThrowBuiltin(
                BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION,
                "Cannot manually free a stack pointer outside an 'unsafe' block",
                fn
        );

        fn.startBlock(doFreeLbl);
        fn.emit("call void @" + LlvmRuntimeEmitter.RAW_FREE_FN + "(ptr %p)");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    void emitAtomicHelpers() {
        emitAtomicIntFamily("i32", 4);
        emitAtomicIntFamily("i64", 8);

        FunctionBuilder fenceFn = new FunctionBuilder(
                cg.buildFunctionHeader("void", "__mar_atomic_fence", "", false, true, false)
        );
        fenceFn.emit("fence seq_cst");
        fenceFn.emitTerminator("ret void");
        module.addFunction(fenceFn);
    }

    private void emitAtomicIntFamily(String llvmTy, int align) {
        FunctionBuilder loadFn = new FunctionBuilder(
                cg.buildFunctionHeader(llvmTy, "__mar_atomic_load_" + llvmTy, "ptr %p", false, true, false)
        );
        loadFn.emit("%v = load atomic " + llvmTy + ", ptr %p seq_cst, align " + align);
        loadFn.emitTerminator("ret " + llvmTy + " %v");
        module.addFunction(loadFn);

        FunctionBuilder storeFn = new FunctionBuilder(
                cg.buildFunctionHeader("void", "__mar_atomic_store_" + llvmTy, "ptr %p, " + llvmTy + " %v", false, true, false)
        );
        storeFn.emit("store atomic " + llvmTy + " %v, ptr %p seq_cst, align " + align);
        storeFn.emitTerminator("ret void");
        module.addFunction(storeFn);

        FunctionBuilder xchgFn = new FunctionBuilder(
                cg.buildFunctionHeader(llvmTy, "__mar_atomic_xchg_" + llvmTy, "ptr %p, " + llvmTy + " %v", false, true, false)
        );
        xchgFn.emit("%old = atomicrmw xchg ptr %p, " + llvmTy + " %v seq_cst, align " + align);
        xchgFn.emitTerminator("ret " + llvmTy + " %old");
        module.addFunction(xchgFn);

        FunctionBuilder casFn = new FunctionBuilder(
                cg.buildFunctionHeader("i32", "__mar_atomic_cas_" + llvmTy, "ptr %p, " + llvmTy + " %expected, " + llvmTy + " %desired", false, true, false)
        );
        casFn.emit("%res = cmpxchg ptr %p, " + llvmTy + " %expected, " + llvmTy + " %desired seq_cst seq_cst, align " + align);
        casFn.emit("%ok = extractvalue { " + llvmTy + ", i1 } %res, 1");
        casFn.emit("%ret = zext i1 %ok to i32");
        casFn.emitTerminator("ret i32 %ret");
        module.addFunction(casFn);

        String[] ops = { "add", "sub", "and", "or", "xor" };
        for (String op : ops) {
            FunctionBuilder rmwFn = new FunctionBuilder(
                    cg.buildFunctionHeader(llvmTy, "__mar_atomic_" + op + "_" + llvmTy, "ptr %p, " + llvmTy + " %v", false, true, false)
            );
            rmwFn.emit("%old = atomicrmw " + op + " ptr %p, " + llvmTy + " %v seq_cst, align " + align);
            rmwFn.emitTerminator("ret " + llvmTy + " %old");
            module.addFunction(rmwFn);
        }
    }
}
