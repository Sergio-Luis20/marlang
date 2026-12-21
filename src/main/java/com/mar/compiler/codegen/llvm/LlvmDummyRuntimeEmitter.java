package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits LLVM IR runtime helpers for dynamic and static {@code dummy} reflection and dynamic value formatting.
 */
final class LlvmDummyRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmDummyRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
    }

    void emitDynamicDummyHelpers() {
        runtime.declareCalloc();
        runtime.declareMalloc();
        runtime.declareMemcpy();
        runtime.declareStrlen();
        StringGlobal nullTypeName = module.internString("null");

        // 1. __mar_dummy_new() -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_NEW_FN + "()");
            String d = fn.nextTemp("d");
            fn.emit(d + " = call ptr @calloc(i64 1, i64 24)");
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_set(ptr %d, string %name, %__mar_dyn_val %val) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal void @" + DUMMY_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String retLbl = fn.nextLabel("ds.ret");
            String bodyInit = fn.nextLabel("ds.init");
            String loopCond = fn.nextLabel("ds.cond");
            String loopBody = fn.nextLabel("ds.body");
            String hitLbl = fn.nextLabel("ds.hit");
            String stepLbl = fn.nextLabel("ds.step");
            String appendLbl = fn.nextLabel("ds.app");
            String growLbl = fn.nextLabel("ds.grow");
            String storeNewLbl = fn.nextLabel("ds.snew");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retLbl + ", label %" + bodyInit);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(loopCond);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + loopBody + ", label %" + appendLbl);

            fn.startBlock(loopBody);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + vp);
            fn.emitTerminator("ret void");

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(appendLbl);
            String cap = fn.nextTemp("cap");
            String needGrow = fn.nextTemp("ng");
            fn.emit(cap + " = load i64, ptr " + capP);
            fn.emit(needGrow + " = icmp uge i64 " + len + ", " + cap);
            fn.emitTerminator("br i1 " + needGrow + ", label %" + growLbl + ", label %" + storeNewLbl);

            fn.startBlock(growLbl);
            String isZeroCap = fn.nextTemp("izc");
            String dblCap = fn.nextTemp("dcap");
            String newCap = fn.nextTemp("ncap");
            String newBuf = fn.nextTemp("nbuf");
            String copyBytes = fn.nextTemp("cby");
            String hasOld = fn.nextTemp("hold");
            String doCopyLbl = fn.nextLabel("ds.cp");
            String doneGrowLbl = fn.nextLabel("ds.dg");
            fn.emit(isZeroCap + " = icmp eq i64 " + cap + ", 0");
            fn.emit(dblCap + " = mul i64 " + cap + ", 2");
            fn.emit(newCap + " = select i1 " + isZeroCap + ", i64 8, i64 " + dblCap);
            fn.emit(newBuf + " = call ptr @calloc(i64 " + newCap + ", i64 48)");
            fn.emit(hasOld + " = icmp ne i64 " + len + ", 0");
            fn.emitTerminator("br i1 " + hasOld + ", label %" + doCopyLbl + ", label %" + doneGrowLbl);

            fn.startBlock(doCopyLbl);
            fn.emit(copyBytes + " = mul i64 " + len + ", 48");
            fn.emit("call ptr @memcpy(ptr " + newBuf + ", ptr " + entP + ", i64 " + copyBytes + ")");
            fn.emitTerminator("br label %" + doneGrowLbl);

            fn.startBlock(doneGrowLbl);
            fn.emit("store ptr " + newBuf + ", ptr " + entPP);
            fn.emit("store i64 " + newCap + ", ptr " + capP);
            fn.emitTerminator("br label %" + storeNewLbl);

            fn.startBlock(storeNewLbl);
            String curEnts = fn.nextTemp("cents");
            String slot = fn.nextTemp("slot");
            String skp = fn.nextTemp("skp");
            String svp = fn.nextTemp("svp");
            String nlen = fn.nextTemp("nlen");
            fn.emit(curEnts + " = load ptr, ptr " + entPP);
            fn.emit(slot + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + curEnts + ", i64 " + len);
            fn.emit(skp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 0");
            fn.emit(svp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 1");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, ptr " + skp);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + svp);
            fn.emit(nlen + " = add i64 " + len + ", 1");
            fn.emit("store i64 " + nlen + ", ptr " + lenP);
            fn.emitTerminator("ret void");

            fn.startBlock(retLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 3. __mar_dummy_has(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String falseLbl = fn.nextLabel("dh.false");
            String initLbl = fn.nextLabel("dh.init");
            String condLbl = fn.nextLabel("dh.cond");
            String bodyLbl = fn.nextLabel("dh.body");
            String trueLbl = fn.nextLabel("dh.true");
            String stepLbl = fn.nextLabel("dh.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + trueLbl + ", label %" + stepLbl);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(trueLbl);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(falseLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 4. __mar_dummy_set_if_absent
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_SET_IF_ABSENT_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String has = fn.nextTemp("has");
            String existsLbl = fn.nextLabel("dsa.ex");
            String setLbl = fn.nextLabel("dsa.set");
            fn.emit(has + " = call i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + has + ", label %" + existsLbl + ", label %" + setLbl);
            fn.startBlock(existsLbl);
            fn.emitTerminator("ret i1 false");
            fn.startBlock(setLbl);
            fn.emit("call void @" + DUMMY_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, "
                    + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emitTerminator("ret i1 true");
            module.addFunction(fn);
        }

        // 5. __mar_dummy_get(ptr %d, string %name) -> %__mar_dyn_val
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String missLbl = fn.nextLabel("dg.miss");
            String initLbl = fn.nextLabel("dg.init");
            String condLbl = fn.nextLabel("dg.cond");
            String bodyLbl = fn.nextLabel("dg.body");
            String hitLbl = fn.nextLabel("dg.hit");
            String stepLbl = fn.nextLabel("dg.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + missLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            String val = fn.nextTemp("val");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(val + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            String m0 = fn.nextTemp("m0");
            String m1 = fn.nextTemp("m1");
            fn.emit(m0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " zeroinitializer, i32 0, 0");
            fn.emit(m1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + m0 + ", ptr " + nullTypeName.globalName() + ", 1");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + m1);
            module.addFunction(fn);
        }

        // 6. __mar_dummy_remove(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_REMOVE_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String jAddr = fn.emitEntryAlloca("i64", "j");
            String isNull = fn.nextTemp("isnull");
            String falseLbl = fn.nextLabel("dr.false");
            String initLbl = fn.nextLabel("dr.init");
            String condLbl = fn.nextLabel("dr.cond");
            String bodyLbl = fn.nextLabel("dr.body");
            String hitLbl = fn.nextLabel("dr.hit");
            String shiftCond = fn.nextLabel("dr.sc");
            String shiftBody = fn.nextLabel("dr.sb");
            String doneRem = fn.nextLabel("dr.done");
            String stepLbl = fn.nextLabel("dr.step");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String lm1 = fn.nextTemp("lm1");
            fn.emit(lm1 + " = sub i64 " + len + ", 1");
            fn.emit("store i64 " + i + ", ptr " + jAddr);
            fn.emitTerminator("br label %" + shiftCond);

            fn.startBlock(shiftCond);
            String j = fn.nextTemp("j");
            String jLt = fn.nextTemp("jlt");
            fn.emit(j + " = load i64, ptr " + jAddr);
            fn.emit(jLt + " = icmp ult i64 " + j + ", " + lm1);
            fn.emitTerminator("br i1 " + jLt + ", label %" + shiftBody + ", label %" + doneRem);

            fn.startBlock(shiftBody);
            String jp1 = fn.nextTemp("jp1");
            String dstE = fn.nextTemp("de");
            String srcE = fn.nextTemp("se");
            String ev = fn.nextTemp("ev");
            fn.emit(jp1 + " = add i64 " + j + ", 1");
            fn.emit(dstE + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + j);
            fn.emit(srcE + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + jp1);
            fn.emit(ev + " = load " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + srcE);
            fn.emit("store " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + " " + ev + ", ptr " + dstE);
            fn.emit("store i64 " + jp1 + ", ptr " + jAddr);
            fn.emitTerminator("br label %" + shiftCond);

            fn.startBlock(doneRem);
            fn.emit("store i64 " + lm1 + ", ptr " + lenP);
            fn.emitTerminator("ret i1 true");

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(falseLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 7. __mar_dummy_type_of(ptr %d, string %name) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TYPE_OF_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String val = fn.nextTemp("v");
            String tn = fn.nextTemp("tn");
            String isNull = fn.nextTemp("isn");
            String safeTn = fn.nextTemp("stn");
            String slen = fn.nextTemp("sl");
            fn.emit(val + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                    + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + tn + ", null");
            fn.emit(safeTn + " = select i1 " + isNull + ", ptr " + nullTypeName.globalName() + ", ptr " + tn);
            fn.emit(slen + " = call i64 @strlen(ptr " + safeTn + ")");
            String packed = packSlice(fn, safeTn, slen, "ts");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
            module.addFunction(fn);
        }

        // 8. __mar_dummy_field_count(ptr %d) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + DUMMY_FIELD_COUNT_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dfc.n");
            String okLbl = fn.nextLabel("dfc.ok");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + okLbl);
            fn.startBlock(nullLbl);
            fn.emitTerminator("ret i64 0");
            fn.startBlock(okLbl);
            String lp = fn.nextTemp("lp");
            String len = fn.nextTemp("len");
            fn.emit(lp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(len + " = load i64, ptr " + lp);
            fn.emitTerminator("ret i64 " + len);
            module.addFunction(fn);
        }

        // 9. __mar_dummy_fields(ptr %d) -> string[]
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_FIELDS_FN + "(ptr %d)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String emptyLbl = fn.nextLabel("df.emp");
            String initLbl = fn.nextLabel("df.init");
            String allocLbl = fn.nextLabel("df.alloc");
            String condLbl = fn.nextLabel("df.cond");
            String bodyLbl = fn.nextLabel("df.body");
            String doneLbl = fn.nextLabel("df.done");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + emptyLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            String isZero = fn.nextTemp("iz");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit(isZero + " = icmp eq i64 " + len + ", 0");
            fn.emitTerminator("br i1 " + isZero + ", label %" + emptyLbl + ", label %" + allocLbl);

            fn.startBlock(allocLbl);
            String outBuf = fn.nextTemp("obuf");
            fn.emit(outBuf + " = call ptr @calloc(i64 " + len + ", i64 16)");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String dst = fn.nextTemp("dst");
            String ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(dst + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + outBuf + ", i64 " + i);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", ptr " + dst);
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            String packed = packSlice(fn, outBuf, len, "fs");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);

            fn.startBlock(emptyLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");
            module.addFunction(fn);
        }
    }

    void emitStaticDummyHelpers() {
        runtime.declareStrlen();
        StringGlobal nullTypeName = module.internString("null");

        // 1. __mar_static_dummy_has(ptr %desc, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + STATIC_DUMMY_HAS_FN + "(ptr %desc, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdh.c");
            String bodyLbl = fn.nextLabel("sdh.b");
            String hitLbl = fn.nextLabel("sdh.h");
            String stepLbl = fn.nextLabel("sdh.s");
            String missLbl = fn.nextLabel("sdh.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);
            fn.startBlock(missLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 2. __mar_static_dummy_type_of(ptr %desc, string %name) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STATIC_DUMMY_TYPE_OF_FN
                            + "(ptr %desc, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdt.c");
            String bodyLbl = fn.nextLabel("sdt.b");
            String hitLbl = fn.nextLabel("sdt.h");
            String stepLbl = fn.nextLabel("sdt.s");
            String missLbl = fn.nextLabel("sdt.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp");
            String tv = fn.nextTemp("tv");
            String slen = fn.nextTemp("sl");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(tv + " = load ptr, ptr " + tp);
            fn.emit(slen + " = call i64 @strlen(ptr " + tv + ")");
            String packed = packSlice(fn, tv, slen, "ts");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            LlvmValue nul = buildConstantStringValue(nullTypeName, fn);
            fn.emitTerminator("ret " + nul.typed());
            module.addFunction(fn);
        }

        // 3. __mar_static_dummy_get(ptr %desc, ptr %obj, string %name) -> %__mar_dyn_val
        // Static field tag encoding (high bits carry bit width for ints/floats):
        //   101=i8, 102=i16, 103=i32, 104=i64, 105=i128 (signed -> dyn tag 1)
        //   201=u8, 202=u16, 203=u32, 204=u64, 205=u128 (unsigned -> dyn tag 2)
        //   301=half, 302=bhalf, 303=float, 304=double (float64 -> dyn tag 3), 305=fp128 (dyn tag 4)
        //   5=bool, 6=char, 7=string, 8=ptr, 9=fat16, 10=composite
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                            + "(ptr %desc, ptr %obj, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdg.c");
            String bodyLbl = fn.nextLabel("sdg.b");
            String hitLbl = fn.nextLabel("sdg.h");
            String stepLbl = fn.nextLabel("sdg.s");
            String missLbl = fn.nextLabel("sdg.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp");
            String op = fn.nextTemp("op");
            String gp = fn.nextTemp("gp");
            String tn = fn.nextTemp("tn");
            String off = fn.nextTemp("off");
            String ftag = fn.nextTemp("ftag");
            String fptr = fn.nextTemp("fptr");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(op + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
            fn.emit(gp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 3");
            fn.emit(tn + " = load ptr, ptr " + tp);
            fn.emit(off + " = load i64, ptr " + op);
            fn.emit(ftag + " = load i32, ptr " + gp);
            fn.emit(fptr + " = getelementptr i8, ptr %obj, i64 " + off);

            String l101 = fn.nextLabel("t101"), l102 = fn.nextLabel("t102"), l103 = fn.nextLabel("t103"), l104 = fn.nextLabel("t104"), l105 = fn.nextLabel("t105");
            String l201 = fn.nextLabel("t201"), l202 = fn.nextLabel("t202"), l203 = fn.nextLabel("t203"), l204 = fn.nextLabel("t204"), l205 = fn.nextLabel("t205");
            String l301 = fn.nextLabel("t301"), l302 = fn.nextLabel("t302"), l303 = fn.nextLabel("t303"), l304 = fn.nextLabel("t304"), l305 = fn.nextLabel("t305");
            String l5 = fn.nextLabel("t5"), l6 = fn.nextLabel("t6"), l7 = fn.nextLabel("t7"), l8 = fn.nextLabel("t8"), l9 = fn.nextLabel("t9");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + missLbl + " [ "
                    + "i32 101, label %" + l101 + " i32 102, label %" + l102 + " i32 103, label %" + l103 + " i32 104, label %" + l104 + " i32 105, label %" + l105
                    + " i32 201, label %" + l201 + " i32 202, label %" + l202 + " i32 203, label %" + l203 + " i32 204, label %" + l204 + " i32 205, label %" + l205
                    + " i32 301, label %" + l301 + " i32 302, label %" + l302 + " i32 303, label %" + l303 + " i32 304, label %" + l304 + " i32 305, label %" + l305
                    + " i32 5, label %" + l5 + " i32 6, label %" + l6 + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " i32 9, label %" + l9 + " ]");

            // Signed ints
            emitStaticFieldReadInt(fn, l101, fptr, "i8", true, tn);
            emitStaticFieldReadInt(fn, l102, fptr, "i16", true, tn);
            emitStaticFieldReadInt(fn, l103, fptr, "i32", true, tn);
            emitStaticFieldReadInt(fn, l104, fptr, "i64", true, tn);
            emitStaticFieldReadInt(fn, l105, fptr, "i128", true, tn);
            // Unsigned ints
            emitStaticFieldReadInt(fn, l201, fptr, "i8", false, tn);
            emitStaticFieldReadInt(fn, l202, fptr, "i16", false, tn);
            emitStaticFieldReadInt(fn, l203, fptr, "i32", false, tn);
            emitStaticFieldReadInt(fn, l204, fptr, "i64", false, tn);
            emitStaticFieldReadInt(fn, l205, fptr, "i128", false, tn);
            // Floats
            emitStaticFieldReadFloat(fn, l301, fptr, "half", tn);
            emitStaticFieldReadFloat(fn, l302, fptr, "bfloat", tn);
            emitStaticFieldReadFloat(fn, l303, fptr, "float", tn);
            emitStaticFieldReadFloat(fn, l304, fptr, "double", tn);
            emitStaticFieldReadFp128(fn, l305, fptr, tn);

            // Bool (5)
            fn.startBlock(l5);
            String bv = fn.nextTemp("bv"), bv64 = fn.nextTemp("bv64");
            fn.emit(bv + " = load i1, ptr " + fptr + ", align 1");
            fn.emit(bv64 + " = zext i1 " + bv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 5, tn, bv64, "0"));

            // Char (6)
            fn.startBlock(l6);
            String cv = fn.nextTemp("cv"), cv64 = fn.nextTemp("cv64");
            fn.emit(cv + " = load i32, ptr " + fptr + ", align 1");
            fn.emit(cv64 + " = zext i32 " + cv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 6, tn, cv64, "0"));

            // String (7)
            fn.startBlock(l7);
            String sv = fn.nextTemp("sv"), sp = fn.nextTemp("sp"), sl = fn.nextTemp("sl"), spi = fn.nextTemp("spi");
            fn.emit(sv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + fptr + ", align 1");
            fn.emit(sp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 0");
            fn.emit(sl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 1");
            fn.emit(spi + " = ptrtoint ptr " + sp + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 7, tn, spi, sl));

            // Ptr (8)
            fn.startBlock(l8);
            String pv = fn.nextTemp("pv"), pvi = fn.nextTemp("pvi");
            fn.emit(pv + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit(pvi + " = ptrtoint ptr " + pv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, tn, pvi, "0"));

            // Fat16 (9)
            fn.startBlock(l9);
            String f0p = fptr, f1p = fn.nextTemp("f1p"), w0 = fn.nextTemp("w0"), w1 = fn.nextTemp("w1");
            fn.emit(w0 + " = load i64, ptr " + f0p + ", align 1");
            fn.emit(f1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(w1 + " = load i64, ptr " + f1p + ", align 1");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 9, tn, w0, w1));

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 0, nullTypeName.globalName(), "0", "0"));
            module.addFunction(fn);
        }
    }

    private static String packDynVal(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi) {
        String d0 = fn.nextTemp("dv0");
        String d1 = fn.nextTemp("dv1");
        String d2 = fn.nextTemp("dv2");
        String d3 = fn.nextTemp("dv");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " undef, i32 " + tag + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d0 + ", ptr " + typeNamePtr + ", 1");
        fn.emit(d2 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d1 + ", i64 " + lo + ", 2");
        fn.emit(d3 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d2 + ", i64 " + hi + ", 3");
        return d3;
    }

    private static void emitStaticFieldReadInt(FunctionBuilder fn, String lbl, String fptr, String intTy, boolean signed, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        fn.emit(v + " = load " + intTy + ", ptr " + fptr + ", align 1");
        String v128 = v;
        if (!"i128".equals(intTy)) {
            v128 = fn.nextTemp("v128");
            fn.emit(v128 + " = " + (signed ? "sext " : "zext ") + intTy + " " + v + " to i128");
        }
        String lo = fn.nextTemp("lo");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        fn.emit(lo + " = trunc i128 " + v128 + " to i64");
        fn.emit(hi128 + " = lshr i128 " + v128 + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, signed ? 1 : 2, tn, lo, hi));
    }

    private static void emitStaticFieldReadFloat(FunctionBuilder fn, String lbl, String fptr, String flTy, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        fn.emit(v + " = load " + flTy + ", ptr " + fptr + ", align 1");
        String d = v;
        if (!"double".equals(flTy)) {
            d = fn.nextTemp("d");
            fn.emit(d + " = fpext " + flTy + " " + v + " to double");
        }
        String bits = fn.nextTemp("fb");
        fn.emit(bits + " = bitcast double " + d + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 3, tn, bits, "0"));
    }

    private static void emitStaticFieldReadFp128(FunctionBuilder fn, String lbl, String fptr, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        String b = fn.nextTemp("b");
        String lo = fn.nextTemp("lo");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        fn.emit(v + " = load fp128, ptr " + fptr + ", align 1");
        fn.emit(b + " = bitcast fp128 " + v + " to i128");
        fn.emit(lo + " = trunc i128 " + b + " to i64");
        fn.emit(hi128 + " = lshr i128 " + b + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 4, tn, lo, hi));
    }

    void emitDynValToStrHelper() {
        StringGlobal nul = module.internString("null");
        StringGlobal tru = module.internString("true");
        StringGlobal fls = module.internString("false");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_TO_STR_FN
                        + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v)"
        );
        String tag = fn.nextTemp("tag");
        String lo = fn.nextTemp("lo");
        String hi = fn.nextTemp("hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 3");

        String l0 = fn.nextLabel("dvs.0"), l1 = fn.nextLabel("dvs.1"), l2 = fn.nextLabel("dvs.2");
        String l3 = fn.nextLabel("dvs.3"), l4 = fn.nextLabel("dvs.4"), l5 = fn.nextLabel("dvs.5");
        String l6 = fn.nextLabel("dvs.6"), l7 = fn.nextLabel("dvs.7"), l8 = fn.nextLabel("dvs.8");
        fn.emitTerminator("switch i32 " + tag + ", label %" + l0 + " [ "
                + "i32 1, label %" + l1 + " i32 2, label %" + l2 + " i32 3, label %" + l3
                + " i32 4, label %" + l4 + " i32 5, label %" + l5 + " i32 6, label %" + l6
                + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " ]");

        fn.startBlock(l0);
        fn.emitTerminator("ret " + buildConstantStringValue(nul, fn).typed());

        fn.startBlock(l1);
        String sLo = fn.nextTemp("slo"), sHi = fn.nextTemp("shi"), sHiSh = fn.nextTemp("shis"), s128 = fn.nextTemp("s128"), sRes = fn.nextTemp("sres");
        fn.emit(sLo + " = zext i64 " + lo + " to i128");
        fn.emit(sHi + " = zext i64 " + hi + " to i128");
        fn.emit(sHiSh + " = shl i128 " + sHi + ", 64");
        fn.emit(s128 + " = or i128 " + sHiSh + ", " + sLo);
        fn.emit(sRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + I128_TO_STR_FN + "(i128 " + s128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sRes);

        fn.startBlock(l2);
        String uLo = fn.nextTemp("ulo"), uHi = fn.nextTemp("uhi"), uHiSh = fn.nextTemp("uhis"), u128 = fn.nextTemp("u128"), uRes = fn.nextTemp("ures");
        fn.emit(uLo + " = zext i64 " + lo + " to i128");
        fn.emit(uHi + " = zext i64 " + hi + " to i128");
        fn.emit(uHiSh + " = shl i128 " + uHi + ", 64");
        fn.emit(u128 + " = or i128 " + uHiSh + ", " + uLo);
        fn.emit(uRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + U128_TO_STR_FN + "(i128 " + u128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + uRes);

        fn.startBlock(l3);
        String dv = fn.nextTemp("dv"), dRes = fn.nextTemp("dres");
        fn.emit(dv + " = bitcast i64 " + lo + " to double");
        fn.emit(dRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double " + dv + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dRes);

        fn.startBlock(l4);
        String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv"), qRes = fn.nextTemp("qres");
        fn.emit(qLo + " = zext i64 " + lo + " to i128");
        fn.emit(qHi + " = zext i64 " + hi + " to i128");
        fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
        fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
        fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
        fn.emit(qRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F128_TO_STR_FN + "(fp128 " + qv + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + qRes);

        fn.startBlock(l5);
        String bCond = fn.nextTemp("bc"), bRes = fn.nextTemp("bres");
        LlvmValue tv = buildConstantStringValue(tru, fn);
        LlvmValue fv = buildConstantStringValue(fls, fn);
        fn.emit(bCond + " = icmp ne i64 " + lo + ", 0");
        fn.emit(bRes + " = select i1 " + bCond + ", " + tv.typed() + ", " + fv.typed());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + bRes);

        fn.startBlock(l6);
        String cp = fn.nextTemp("cp"), cRes = fn.nextTemp("cres");
        fn.emit(cp + " = trunc i64 " + lo + " to i32");
        fn.emit(cRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 " + cp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cRes);

        fn.startBlock(l7);
        String sp = fn.nextTemp("sp");
        fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, sp, hi, "ss"));

        fn.startBlock(l8);
        String pp = fn.nextTemp("pp"), pRes = fn.nextTemp("pres");
        fn.emit(pp + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(pRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr " + pp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + pRes);
        module.addFunction(fn);
    }

}