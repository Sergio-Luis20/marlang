package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.BuiltinTypes;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits LLVM IR runtime helpers for unified dynamic and zero-copy static-view {@code dummy}
 * operations, static {@code dummy} reflection/mutation, and dynamic value formatting.
 */
final class LlvmDummyRuntimeEmitter {

    private static final int DYN_DUMMY_SIZE_BYTES = 32; // { ptr vtable, ptr entries, i64 len, i64 cap }
    private static final int DYN_ENTRY_SIZE_BYTES = 56; // { { ptr, i64 }, { i32, ptr, i64, i64, ptr } }

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    LlvmDummyRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
    }

    void emitDummyTypeInfoGlobals() {
        runtime.declareOoTypes();
        StringGlobal dummyName = module.internString("dummy");
        cg.addGlobalDef(
                DUMMY_TYPEINFO_GLOBAL, true, false,
                "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                        + " { ptr " + dummyName.globalName() + ", ptr null, i64 0, ptr null, i64 0, ptr null }"
        );
        cg.addGlobalDef(
                DUMMY_VTABLE_GLOBAL, true, false,
                "constant [2 x ptr] [ ptr @" + DUMMY_TYPEINFO_GLOBAL + ", ptr null ]"
        );
    }

    private static String emitLoadStaticDesc(FunctionBuilder fn, String dummyPtr) {
        String vt = fn.nextTemp("vt");
        String dp = fn.nextTemp("dp");
        String desc = fn.nextTemp("desc");
        fn.emit(vt + " = load ptr, ptr " + dummyPtr);
        fn.emit(dp + " = getelementptr ptr, ptr " + vt + ", i64 1");
        fn.emit(desc + " = load ptr, ptr " + dp);
        return desc;
    }

    void emitDynamicDummyHelpers() {
        runtime.requireArcDynVal();
        runtime.declareMemcpy();
        runtime.declareMemcmp();
        runtime.declareStrlen();
        StringGlobal nullTypeName = module.internString("null");
        StringGlobal objectTypeName = module.internString("object");
        StringGlobal voidPtrTypeName = module.internString("void*");

        // 0. __mar_dummy_drop(ptr %d) -> void (ARC destructor for dynamic dummy)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal void @" + DUMMY_DROP_FN + "(ptr %d)");
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String p1 = fn.nextTemp("p1"), lenP = fn.nextTemp("lp");
            String entOrObj = fn.nextTemp("eo"), len = fn.nextTemp("len");
            String condLbl = fn.nextLabel("dd.c"), bodyLbl = fn.nextLabel("dd.b");
            String freeChkLbl = fn.nextLabel("dd.fc"), freeBufLbl = fn.nextLabel("dd.fb"), doneLbl = fn.nextLabel("dd.d");

            fn.emit(p1 + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entOrObj + " = load ptr, ptr " + p1);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + freeChkLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), vp = fn.nextTemp("vp");
            String kv = fn.nextTemp("kv"), kptr = fn.nextTemp("kptr"), vv = fn.nextTemp("vv"), ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entOrObj + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(kptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", 0");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + kptr + ")");
            fn.emit(vv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + vv + ")");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(freeChkLbl);
            String hasBuf = fn.nextTemp("hbuf");
            fn.emit(hasBuf + " = icmp ne ptr " + entOrObj + ", null");
            fn.emitTerminator("br i1 " + hasBuf + ", label %" + freeBufLbl + ", label %" + doneLbl);

            fn.startBlock(freeBufLbl);
            fn.emit("call void @" + RAW_FREE_FN + "(ptr " + entOrObj + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 1. __mar_dummy_new() -> ptr (32 bytes ARC-managed: { vtable=@__mar_vtable_dummy, entries=null, len=0, cap=0 })
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_NEW_FN + "()");
            String d = fn.nextTemp("d");
            fn.emit(d + " = call ptr @" + ARC_ALLOC_FN + "(i64 " + DYN_DUMMY_SIZE_BYTES + ", ptr @" + DUMMY_DROP_FN + ")");
            fn.emit("store ptr @" + DUMMY_VTABLE_GLOBAL + ", ptr " + d);
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_is_dynamic(ptr %d) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i1 @" + DUMMY_IS_DYNAMIC_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String fLbl = fn.nextLabel("did.f");
            String chkLbl = fn.nextLabel("did.c");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + fLbl + ", label %" + chkLbl);
            fn.startBlock(fLbl);
            fn.emitTerminator("ret i1 false");
            fn.startBlock(chkLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String res = fn.nextTemp("isdyn");
            fn.emit(res + " = icmp eq ptr " + desc + ", null");
            fn.emitTerminator("ret i1 " + res);
            module.addFunction(fn);
        }

        // 4. __mar_dummy_force_set(ptr %d, string %name, %__mar_dyn_val %val) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal void @" + DUMMY_FORCE_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String nullLbl = fn.nextLabel("dfs.null");
            String chkStaticLbl = fn.nextLabel("dfs.chks");
            String staticErrLbl = fn.nextLabel("dfs.serr");
            String bodyInit = fn.nextLabel("dfs.init");
            String loopCond = fn.nextLabel("dfs.cond");
            String loopBody = fn.nextLabel("dfs.body");
            String hitLbl = fn.nextLabel("dfs.hit");
            String stepLbl = fn.nextLabel("dfs.step");
            String appendLbl = fn.nextLabel("dfs.app");
            String growLbl = fn.nextLabel("dfs.grow");
            String storeNewLbl = fn.nextLabel("dfs.snew");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);

            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot call forceSet on null dummy", fn);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + bodyInit);

            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call forceSet on static dummy", fn);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(loopCond);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + loopBody + ", label %" + appendLbl);

            fn.startBlock(loopBody);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp"), prevV = fn.nextTemp("pv");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(prevV + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + prevV + ")");
            fn.emitTerminator("ret void");

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(appendLbl);
            emitDynamicAppendEntry(fn, entPP, lenP, capP, entP, len, growLbl, storeNewLbl, false);
            module.addFunction(fn);
        }

        // 5. __mar_dummy_set(ptr %d, string %name, %__mar_dyn_val %val, i1 %allowCreate) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, i1 %allowCreate)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String nullLbl = fn.nextLabel("ds.null");
            String chkStaticLbl = fn.nextLabel("ds.chks");
            String staticDispLbl = fn.nextLabel("ds.sdisp");
            String bodyInit = fn.nextLabel("ds.init");
            String loopCond = fn.nextLabel("ds.cond");
            String loopBody = fn.nextLabel("ds.body");
            String hitLbl = fn.nextLabel("ds.hit");
            String stepLbl = fn.nextLabel("ds.step");
            String missLbl = fn.nextLabel("ds.miss");
            String forbidCreateLbl = fn.nextLabel("ds.fcr");
            String appendLbl = fn.nextLabel("ds.app");
            String growLbl = fn.nextLabel("ds.grow");
            String storeNewLbl = fn.nextLabel("ds.snew");
            String castErrLbl = fn.nextLabel("ds.cerr");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);

            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot set field on null dummy", fn);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + bodyInit);

            fn.startBlock(staticDispLbl);
            String sres = fn.nextTemp("sres");
            fn.emit(sres + " = call i1 @" + STATIC_DUMMY_SET_FN + "(ptr " + desc + ", ptr %d"
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emitTerminator("ret i1 " + sres);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(loopCond);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + loopBody + ", label %" + missLbl);

            fn.startBlock(loopBody);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            // Existing dynamic field: validate type compatibility, preserve declared typeName/typeInfo, return changed
            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            String oldVal = fn.nextTemp("ov");
            String oldTag = fn.nextTemp("otag"), oldTn = fn.nextTemp("otn"), oldLo = fn.nextTemp("olo"), oldHi = fn.nextTemp("ohi"), oldTi = fn.nextTemp("oti");
            String newTag = fn.nextTemp("ntag"), newTn = fn.nextTemp("ntn"), newLo = fn.nextTemp("nlo"), newHi = fn.nextTemp("nhi");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(oldVal + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emit(oldTag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ", 0");
            fn.emit(oldTn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ", 1");
            fn.emit(oldLo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ", 2");
            fn.emit(oldHi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ", 3");
            fn.emit(oldTi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ", 4");
            fn.emit(newTag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 0");
            fn.emit(newTn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 1");
            fn.emit(newLo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 2");
            fn.emit(newHi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 3");

            String h0 = fn.nextLabel("dh.t0"), hInt = fn.nextLabel("dh.tint"), hF64 = fn.nextLabel("dh.tf64"), hF128 = fn.nextLabel("dh.tf128");
            String hBool = fn.nextLabel("dh.tbool"), hChar = fn.nextLabel("dh.tchr"), hStr = fn.nextLabel("dh.tstr");
            String hPtr = fn.nextLabel("dh.tptr"), hFat = fn.nextLabel("dh.tfat"), hComp = fn.nextLabel("dh.tcomp"), hSlice = fn.nextLabel("dh.tslice");
            fn.emitTerminator("switch i32 " + oldTag + ", label %" + castErrLbl + " [ "
                    + "i32 0, label %" + h0 + " i32 1, label %" + hInt + " i32 2, label %" + hInt
                    + " i32 3, label %" + hF64 + " i32 4, label %" + hF128 + " i32 5, label %" + hBool
                    + " i32 6, label %" + hChar + " i32 7, label %" + hStr + " i32 8, label %" + hPtr
                    + " i32 9, label %" + hFat + " i32 10, label %" + hComp + " i32 11, label %" + hSlice + " ]");

            // oldTag == 0 (untyped null): accept anything; changed iff newTag != 0
            fn.startBlock(h0);
            String h0Ch = fn.nextTemp("h0ch");
            fn.emit(h0Ch + " = icmp ne i32 " + newTag + ", 0");
            fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + vp);
            fn.emitTerminator("ret i1 " + h0Ch);

            // oldTag == 1 or 2 (int/uint): accept newTag 1 or 2
            fn.startBlock(hInt);
            String hi1 = fn.nextTemp("hi1"), hi2 = fn.nextTemp("hi2"), hiOk = fn.nextTemp("hiok");
            String hiStore = fn.nextLabel("dh.ints");
            fn.emit(hi1 + " = icmp eq i32 " + newTag + ", 1");
            fn.emit(hi2 + " = icmp eq i32 " + newTag + ", 2");
            fn.emit(hiOk + " = or i1 " + hi1 + ", " + hi2);
            fn.emitTerminator("br i1 " + hiOk + ", label %" + hiStore + ", label %" + castErrLbl);
            fn.startBlock(hiStore);
            String hiLne = fn.nextTemp("hilne"), hiHne = fn.nextTemp("hihne"), hiCh = fn.nextTemp("hich");
            fn.emit(hiLne + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit(hiHne + " = icmp ne i64 " + oldHi + ", " + newHi);
            fn.emit(hiCh + " = or i1 " + hiLne + ", " + hiHne);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynValDynTag(fn, oldTag, oldTn, newLo, newHi, "null") + ", ptr " + vp);
            fn.emitTerminator("ret i1 " + hiCh);

            // oldTag == 3 (float64): accept newTag 3, 1, 2
            fn.startBlock(hF64);
            String hf3 = fn.nextLabel("dh.f3"), hf1 = fn.nextLabel("dh.f1"), hf2 = fn.nextLabel("dh.f2"), hfDone = fn.nextLabel("dh.fd");
            String f64BitsSlot = fn.emitEntryAlloca("i64", "f64b");
            fn.emitTerminator("switch i32 " + newTag + ", label %" + castErrLbl + " [ i32 3, label %" + hf3 + " i32 1, label %" + hf1 + " i32 2, label %" + hf2 + " ]");
            fn.startBlock(hf3);
            fn.emit("store i64 " + newLo + ", ptr " + f64BitsSlot);
            fn.emitTerminator("br label %" + hfDone);
            fn.startBlock(hf1);
            {
                String w128 = combineLoHiTo128(fn, newLo, newHi, "fsi");
                String db = fn.nextTemp("fsdb");
                fn.emit(db + " = call i64 @" + I128_TO_IEEE_BITS_FN + "(i128 " + w128 + ", i1 true, i32 11, i32 52)");
                fn.emit("store i64 " + db + ", ptr " + f64BitsSlot);
                fn.emitTerminator("br label %" + hfDone);
            }
            fn.startBlock(hf2);
            {
                String w128 = combineLoHiTo128(fn, newLo, newHi, "fui");
                String db = fn.nextTemp("fudb");
                fn.emit(db + " = call i64 @" + I128_TO_IEEE_BITS_FN + "(i128 " + w128 + ", i1 false, i32 11, i32 52)");
                fn.emit("store i64 " + db + ", ptr " + f64BitsSlot);
                fn.emitTerminator("br label %" + hfDone);
            }
            fn.startBlock(hfDone);
            String nb64 = fn.nextTemp("nb64"), fCh = fn.nextTemp("fch");
            fn.emit(nb64 + " = load i64, ptr " + f64BitsSlot);
            fn.emit(fCh + " = icmp ne i64 " + oldLo + ", " + nb64);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 3, oldTn, nb64, "0", "null") + ", ptr " + vp);
            fn.emitTerminator("ret i1 " + fCh);

            // oldTag == 4 (fp128/decimal): accept newTag 4, 3, 1, 2
            fn.startBlock(hF128);
            String hq4 = fn.nextLabel("dh.q4"), hq3 = fn.nextLabel("dh.q3"), hq1 = fn.nextLabel("dh.q1"), hq2 = fn.nextLabel("dh.q2"), hqDone = fn.nextLabel("dh.qd");
            String qLoSlot = fn.emitEntryAlloca("i64", "qlo");
            String qHiSlot = fn.emitEntryAlloca("i64", "qhi");
            fn.emitTerminator("switch i32 " + newTag + ", label %" + castErrLbl + " [ i32 4, label %" + hq4 + " i32 3, label %" + hq3 + " i32 1, label %" + hq1 + " i32 2, label %" + hq2 + " ]");
            fn.startBlock(hq4);
            fn.emit("store i64 " + newLo + ", ptr " + qLoSlot);
            fn.emit("store i64 " + newHi + ", ptr " + qHiSlot);
            fn.emitTerminator("br label %" + hqDone);
            fn.startBlock(hq3);
            {
                String dv = fn.nextTemp("qdv"), qv = fn.nextTemp("qqv"), qb = fn.nextTemp("qqb");
                fn.emit(dv + " = bitcast i64 " + newLo + " to double");
                fn.emit(qv + " = call fp128 @" + F64_TO_F128_FN + "(double " + dv + ")");
                fn.emit(qb + " = bitcast fp128 " + qv + " to i128");
                split128ToSlots(fn, qb, qLoSlot, qHiSlot);
                fn.emitTerminator("br label %" + hqDone);
            }
            fn.startBlock(hq1);
            {
                String w128 = combineLoHiTo128(fn, newLo, newHi, "qsi");
                String qv = fn.nextTemp("qsqv"), qb = fn.nextTemp("qsqb");
                fn.emit(qv + " = call fp128 @" + I128_TO_F128_FN + "(i128 " + w128 + ", i1 true)");
                fn.emit(qb + " = bitcast fp128 " + qv + " to i128");
                split128ToSlots(fn, qb, qLoSlot, qHiSlot);
                fn.emitTerminator("br label %" + hqDone);
            }
            fn.startBlock(hq2);
            {
                String w128 = combineLoHiTo128(fn, newLo, newHi, "qui");
                String qv = fn.nextTemp("quqv"), qb = fn.nextTemp("quqb");
                fn.emit(qv + " = call fp128 @" + I128_TO_F128_FN + "(i128 " + w128 + ", i1 false)");
                fn.emit(qb + " = bitcast fp128 " + qv + " to i128");
                split128ToSlots(fn, qb, qLoSlot, qHiSlot);
                fn.emitTerminator("br label %" + hqDone);
            }
            fn.startBlock(hqDone);
            String nqLo = fn.nextTemp("nqlo"), nqHi = fn.nextTemp("nqhi"), qLne = fn.nextTemp("qlne"), qHne = fn.nextTemp("qhne"), qCh = fn.nextTemp("qch");
            fn.emit(nqLo + " = load i64, ptr " + qLoSlot);
            fn.emit(nqHi + " = load i64, ptr " + qHiSlot);
            fn.emit(qLne + " = icmp ne i64 " + oldLo + ", " + nqLo);
            fn.emit(qHne + " = icmp ne i64 " + oldHi + ", " + nqHi);
            fn.emit(qCh + " = or i1 " + qLne + ", " + qHne);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 4, oldTn, nqLo, nqHi, "null") + ", ptr " + vp);
            fn.emitTerminator("ret i1 " + qCh);

            // oldTag == 5 (bool)
            fn.startBlock(hBool);
            String hbOk = fn.nextTemp("hbok"), hbStore = fn.nextLabel("dh.bs");
            fn.emit(hbOk + " = icmp eq i32 " + newTag + ", 5");
            fn.emitTerminator("br i1 " + hbOk + ", label %" + hbStore + ", label %" + castErrLbl);
            fn.startBlock(hbStore);
            String hbCh = fn.nextTemp("hbch");
            fn.emit(hbCh + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 5, oldTn, newLo, "0", "null") + ", ptr " + vp);
            fn.emitTerminator("ret i1 " + hbCh);

            // oldTag == 6 (char)
            fn.startBlock(hChar);
            String hcOk = fn.nextTemp("hcok"), hcStore = fn.nextLabel("dh.cs");
            fn.emit(hcOk + " = icmp eq i32 " + newTag + ", 6");
            fn.emitTerminator("br i1 " + hcOk + ", label %" + hcStore + ", label %" + castErrLbl);
            fn.startBlock(hcStore);
            String hcCh = fn.nextTemp("hcch");
            fn.emit(hcCh + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 6, oldTn, newLo, "0", "null") + ", ptr " + vp);
            fn.emitTerminator("ret i1 " + hcCh);

            // oldTag == 7 (string)
            fn.startBlock(hStr);
            String hsOk = fn.nextTemp("hsok"), hsStore = fn.nextLabel("dh.ss");
            fn.emit(hsOk + " = icmp eq i32 " + newTag + ", 7");
            fn.emitTerminator("br i1 " + hsOk + ", label %" + hsStore + ", label %" + castErrLbl);
            fn.startBlock(hsStore);
            String osp = fn.nextTemp("osp"), nsp = fn.nextTemp("nsp");
            fn.emit(osp + " = inttoptr i64 " + oldLo + " to ptr");
            fn.emit(nsp + " = inttoptr i64 " + newLo + " to ptr");
            String oStr = packSlice(fn, osp, oldHi, "os");
            String nStr = packSlice(fn, nsp, newHi, "ns");
            String sSame = fn.nextTemp("ssame"), sCh = fn.nextTemp("sch");
            fn.emit(sSame + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + oStr
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nStr + ")");
            fn.emit(sCh + " = xor i1 " + sSame + ", true");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + nsp + ")");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 7, oldTn, newLo, newHi, "null") + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + osp + ")");
            fn.emitTerminator("ret i1 " + sCh);

            // oldTag == 8 (ptr / class / managed ref / dummy / fn ptr)
            fn.startBlock(hPtr);
            String hpIsNull = fn.nextTemp("hpnull"), hpSetNull = fn.nextLabel("dh.pn"), hpChk8 = fn.nextLabel("dh.p8");
            String hpChkSub = fn.nextLabel("dh.psub"), hpStore = fn.nextLabel("dh.ps");
            fn.emit(hpIsNull + " = icmp eq i32 " + newTag + ", 0");
            fn.emitTerminator("br i1 " + hpIsNull + ", label %" + hpSetNull + ", label %" + hpChk8);

            fn.startBlock(hpSetNull);
            String hpNch = fn.nextTemp("hpnch"), oldPnP = fn.nextTemp("opnp");
            fn.emit(hpNch + " = icmp ne i64 " + oldLo + ", 0");
            fn.emit(oldPnP + " = inttoptr i64 " + oldLo + " to ptr");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, oldTn, "0", "0", oldTi) + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + oldPnP + ")");
            fn.emitTerminator("ret i1 " + hpNch);

            fn.startBlock(hpChk8);
            String hpIs8 = fn.nextTemp("hp8"), hpChkTy = fn.nextLabel("dh.pty");
            fn.emit(hpIs8 + " = icmp eq i32 " + newTag + ", 8");
            fn.emitTerminator("br i1 " + hpIs8 + ", label %" + hpChkTy + ", label %" + castErrLbl);

            fn.startBlock(hpChkTy);
            String hpSame = fn.nextTemp("hpsame"), hpIsObj = fn.nextTemp("hpobj"), hpIsVp = fn.nextTemp("hpvp");
            String hpNis0 = fn.nextTemp("hpn0"), hpFast1 = fn.nextTemp("hpf1"), hpFast2 = fn.nextTemp("hpf2"), hpFast = fn.nextTemp("hpf");
            fn.emit(hpSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + newTn + ")");
            fn.emit(hpIsObj + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + objectTypeName.globalName() + ")");
            fn.emit(hpIsVp + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + voidPtrTypeName.globalName() + ")");
            fn.emit(hpNis0 + " = icmp eq i64 " + newLo + ", 0");
            fn.emit(hpFast1 + " = or i1 " + hpSame + ", " + hpIsObj);
            fn.emit(hpFast2 + " = or i1 " + hpIsVp + ", " + hpNis0);
            fn.emit(hpFast + " = or i1 " + hpFast1 + ", " + hpFast2);
            fn.emitTerminator("br i1 " + hpFast + ", label %" + hpStore + ", label %" + hpChkSub);

            fn.startBlock(hpChkSub);
            String hasTi = fn.nextTemp("hasti"), hpDoIsCls = fn.nextLabel("dh.pic");
            fn.emit(hasTi + " = icmp ne ptr " + oldTi + ", null");
            fn.emitTerminator("br i1 " + hasTi + ", label %" + hpDoIsCls + ", label %" + castErrLbl);

            fn.startBlock(hpDoIsCls);
            String npObj = fn.nextTemp("npobj"), isSub = fn.nextTemp("issub");
            fn.emit(npObj + " = inttoptr i64 " + newLo + " to ptr");
            fn.emit(isSub + " = call i1 @" + OO_IS_CLASS_FN + "(ptr " + npObj + ", ptr " + oldTi + ")");
            fn.emitTerminator("br i1 " + isSub + ", label %" + hpStore + ", label %" + castErrLbl);

            fn.startBlock(hpStore);
            String hpCh = fn.nextTemp("hpch"), hpNewP = fn.nextTemp("hpnp"), hpOldP = fn.nextTemp("hpop");
            fn.emit(hpCh + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit(hpNewP + " = inttoptr i64 " + newLo + " to ptr");
            fn.emit(hpOldP + " = inttoptr i64 " + oldLo + " to ptr");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + hpNewP + ")");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, oldTn, newLo, "0", oldTi) + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + hpOldP + ")");
            fn.emitTerminator("ret i1 " + hpCh);

            // oldTag == 9 (fat16: slice / interface / delegate)
            fn.startBlock(hFat);
            String hfIsNull = fn.nextTemp("hfn"), hfSetNull = fn.nextLabel("dh.fatn"), hfChk9 = fn.nextLabel("dh.fat9"), hfStore = fn.nextLabel("dh.fats");
            fn.emit(hfIsNull + " = icmp eq i32 " + newTag + ", 0");
            fn.emitTerminator("br i1 " + hfIsNull + ", label %" + hfSetNull + ", label %" + hfChk9);
            fn.startBlock(hfSetNull);
            String hfn0 = fn.nextTemp("hfn0"), hfn1 = fn.nextTemp("hfn1"), hfnCh = fn.nextTemp("hfnch");
            fn.emit(hfn0 + " = icmp ne i64 " + oldLo + ", 0");
            fn.emit(hfn1 + " = icmp ne i64 " + oldHi + ", 0");
            fn.emit(hfnCh + " = or i1 " + hfn0 + ", " + hfn1);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 9, oldTn, "0", "0", "null") + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ")");
            fn.emitTerminator("ret i1 " + hfnCh);
            fn.startBlock(hfChk9);
            String hfIs9 = fn.nextTemp("hf9"), hfSame = fn.nextTemp("hfsame"), hfOk = fn.nextTemp("hfok");
            fn.emit(hfIs9 + " = icmp eq i32 " + newTag + ", 9");
            fn.emit(hfSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + newTn + ")");
            fn.emit(hfOk + " = and i1 " + hfIs9 + ", " + hfSame);
            fn.emitTerminator("br i1 " + hfOk + ", label %" + hfStore + ", label %" + castErrLbl);
            fn.startBlock(hfStore);
            String hfs0 = fn.nextTemp("hfs0"), hfs1 = fn.nextTemp("hfs1"), hfCh = fn.nextTemp("hfch");
            fn.emit(hfs0 + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit(hfs1 + " = icmp ne i64 " + oldHi + ", " + newHi);
            fn.emit(hfCh + " = or i1 " + hfs0 + ", " + hfs1);
            String hfPacked = packDynVal(fn, 9, oldTn, newLo, newHi, "null");
            fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + hfPacked + ")");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + hfPacked + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ")");
            fn.emitTerminator("ret i1 " + hfCh);

            // oldTag == 11 (slice T[])
            fn.startBlock(hSlice);
            String hslIsNull = fn.nextTemp("hsln"), hslSetNull = fn.nextLabel("dh.sln"), hslChk11 = fn.nextLabel("dh.sl11"), hslStore = fn.nextLabel("dh.sls");
            fn.emit(hslIsNull + " = icmp eq i32 " + newTag + ", 0");
            fn.emitTerminator("br i1 " + hslIsNull + ", label %" + hslSetNull + ", label %" + hslChk11);
            fn.startBlock(hslSetNull);
            String hsln0 = fn.nextTemp("hsln0"), hsln1 = fn.nextTemp("hsln1"), hslnCh = fn.nextTemp("hslnch");
            fn.emit(hsln0 + " = icmp ne i64 " + oldLo + ", 0");
            fn.emit(hsln1 + " = icmp ne i64 " + oldHi + ", 0");
            fn.emit(hslnCh + " = or i1 " + hsln0 + ", " + hsln1);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 11, oldTn, "0", "0", oldTi) + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ")");
            fn.emitTerminator("ret i1 " + hslnCh);
            fn.startBlock(hslChk11);
            String hslIs11 = fn.nextTemp("hsl11"), hslSame = fn.nextTemp("hslsame"), hslOk = fn.nextTemp("hslok");
            fn.emit(hslIs11 + " = icmp eq i32 " + newTag + ", 11");
            fn.emit(hslSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + newTn + ")");
            fn.emit(hslOk + " = and i1 " + hslIs11 + ", " + hslSame);
            fn.emitTerminator("br i1 " + hslOk + ", label %" + hslStore + ", label %" + castErrLbl);
            fn.startBlock(hslStore);
            String hsls0 = fn.nextTemp("hsls0"), hsls1 = fn.nextTemp("hsls1"), hslCh = fn.nextTemp("hslch");
            fn.emit(hsls0 + " = icmp ne i64 " + oldLo + ", " + newLo);
            fn.emit(hsls1 + " = icmp ne i64 " + oldHi + ", " + newHi);
            fn.emit(hslCh + " = or i1 " + hsls0 + ", " + hsls1);
            String hslPacked = packDynVal(fn, 11, oldTn, newLo, newHi, oldTi);
            fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + hslPacked + ")");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + hslPacked + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + oldVal + ")");
            fn.emitTerminator("ret i1 " + hslCh);

            // oldTag == 10 (composite value)
            fn.startBlock(hComp);
            String hco10 = fn.nextTemp("hco10"), hcoSame = fn.nextTemp("hcos"), hcoOk = fn.nextTemp("hcook"), hcoStore = fn.nextLabel("dh.cos");
            fn.emit(hco10 + " = icmp eq i32 " + newTag + ", 10");
            fn.emit(hcoSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + oldTn + ", ptr " + newTn + ")");
            fn.emit(hcoOk + " = and i1 " + hco10 + ", " + hcoSame);
            fn.emitTerminator("br i1 " + hcoOk + ", label %" + hcoStore + ", label %" + castErrLbl);
            fn.startBlock(hcoStore);
            String ocp = fn.nextTemp("ocp"), ncp = fn.nextTemp("ncp"), cmpRes = fn.nextTemp("cmpr"), coCh = fn.nextTemp("coch");
            fn.emit(ocp + " = inttoptr i64 " + oldLo + " to ptr");
            fn.emit(ncp + " = inttoptr i64 " + newLo + " to ptr");
            fn.emit(cmpRes + " = call i32 @memcmp(ptr " + ocp + ", ptr " + ncp + ", i64 " + oldHi + ")");
            fn.emit(coCh + " = icmp ne i32 " + cmpRes + ", 0");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + ncp + ")");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 10, oldTn, newLo, newHi, "null") + ", ptr " + vp);
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + ocp + ")");
            fn.emitTerminator("ret i1 " + coCh);

            fn.startBlock(castErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Incompatible value type for dynamic dummy field", fn);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(missLbl);
            fn.emitTerminator("br i1 %allowCreate, label %" + appendLbl + ", label %" + forbidCreateLbl);

            fn.startBlock(forbidCreateLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot add new field to sealed dummy", fn);

            fn.startBlock(appendLbl);
            emitDynamicAppendEntry(fn, entPP, lenP, capP, entP, len, growLbl, storeNewLbl, true);
            module.addFunction(fn);
        }

        // 6. __mar_dummy_has(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String falseLbl = fn.nextLabel("dh.false");
            String chkStaticLbl = fn.nextLabel("dh.chks");
            String staticDispLbl = fn.nextLabel("dh.sdisp");
            String initLbl = fn.nextLabel("dh.init");
            String condLbl = fn.nextLabel("dh.cond");
            String bodyLbl = fn.nextLabel("dh.body");
            String trueLbl = fn.nextLabel("dh.true");
            String stepLbl = fn.nextLabel("dh.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + chkStaticLbl);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + initLbl);

            fn.startBlock(staticDispLbl);
            String sh = fn.nextTemp("sh");
            fn.emit(sh + " = call i1 @" + STATIC_DUMMY_HAS_FN + "(ptr " + desc + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("ret i1 " + sh);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), eq = fn.nextTemp("eq");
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

        // 7. __mar_dummy_set_if_absent(ptr %d, string %name, %__mar_dyn_val %val) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_SET_IF_ABSENT_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dsa.n");
            String chkStaticLbl = fn.nextLabel("dsa.chks");
            String staticErrLbl = fn.nextLabel("dsa.serr");
            String chkHasLbl = fn.nextLabel("dsa.chkh");
            String existsLbl = fn.nextLabel("dsa.ex");
            String setLbl = fn.nextLabel("dsa.set");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);
            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot call setIfAbsent on null dummy", fn);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + chkHasLbl);

            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call setIfAbsent on static dummy", fn);

            fn.startBlock(chkHasLbl);
            String has = fn.nextTemp("has");
            fn.emit(has + " = call i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + has + ", label %" + existsLbl + ", label %" + setLbl);
            fn.startBlock(existsLbl);
            fn.emitTerminator("ret i1 false");
            fn.startBlock(setLbl);
            fn.emit("call void @" + DUMMY_FORCE_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, "
                    + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emitTerminator("ret i1 true");
            module.addFunction(fn);
        }

        // 8. __mar_dummy_get(ptr %d, string %name) -> %__mar_dyn_val
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String missLbl = fn.nextLabel("dg.miss");
            String chkStaticLbl = fn.nextLabel("dg.chks");
            String staticDispLbl = fn.nextLabel("dg.sdisp");
            String initLbl = fn.nextLabel("dg.init");
            String condLbl = fn.nextLabel("dg.cond");
            String bodyLbl = fn.nextLabel("dg.body");
            String hitLbl = fn.nextLabel("dg.hit");
            String stepLbl = fn.nextLabel("dg.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + missLbl + ", label %" + chkStaticLbl);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + initLbl);

            fn.startBlock(staticDispLbl);
            String sg = fn.nextTemp("sg");
            fn.emit(sg + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sg);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp"), val = fn.nextTemp("val");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(val + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " "
                    + packDynVal(fn, 0, nullTypeName.globalName(), "0", "0", "null"));
            module.addFunction(fn);
        }

        // 9. __mar_dummy_remove(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_REMOVE_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String jAddr = fn.emitEntryAlloca("i64", "j");
            String isNull = fn.nextTemp("isnull");
            String nullLbl = fn.nextLabel("dr.null");
            String chkStaticLbl = fn.nextLabel("dr.chks");
            String staticErrLbl = fn.nextLabel("dr.serr");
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
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);
            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot call remove on null dummy", fn);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + initLbl);

            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call remove on static dummy", fn);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String remKptr = fn.nextTemp("rkp"), remVp = fn.nextTemp("rvp"), remVv = fn.nextTemp("rvv");
            fn.emit(remKptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", 0");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + remKptr + ")");
            fn.emit(remVp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(remVv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + remVp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + remVv + ")");
            String lm1 = fn.nextTemp("lm1");
            fn.emit(lm1 + " = sub i64 " + len + ", 1");
            fn.emit("store i64 " + i + ", ptr " + jAddr);
            fn.emitTerminator("br label %" + shiftCond);

            fn.startBlock(shiftCond);
            String j = fn.nextTemp("j"), jLt = fn.nextTemp("jlt");
            fn.emit(j + " = load i64, ptr " + jAddr);
            fn.emit(jLt + " = icmp ult i64 " + j + ", " + lm1);
            fn.emitTerminator("br i1 " + jLt + ", label %" + shiftBody + ", label %" + doneRem);

            fn.startBlock(shiftBody);
            String jp1 = fn.nextTemp("jp1"), dstE = fn.nextTemp("de"), srcE = fn.nextTemp("se"), ev = fn.nextTemp("ev");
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

        // 10. __mar_dummy_clear(ptr %d) -> void
        {
            FunctionBuilder fn = new FunctionBuilder("define internal void @" + DUMMY_CLEAR_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dcl.n");
            String chkStaticLbl = fn.nextLabel("dcl.chks");
            String staticErrLbl = fn.nextLabel("dcl.serr");
            String clearLbl = fn.nextLabel("dcl.ok");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);
            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot call clear on null dummy", fn);
            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + clearLbl);
            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call clear on static dummy", fn);
            fn.startBlock(clearLbl);
            String cIdxAddr = fn.emitEntryAlloca("i64", "cidx");
            String cEntPP = fn.nextTemp("cepp"), cLp = fn.nextTemp("clp"), cEntP = fn.nextTemp("cep"), cLen = fn.nextTemp("clen");
            String cCond = fn.nextLabel("dcl.c"), cBody = fn.nextLabel("dcl.b"), cDone = fn.nextLabel("dcl.d");
            fn.emit(cEntPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(cLp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(cEntP + " = load ptr, ptr " + cEntPP);
            fn.emit(cLen + " = load i64, ptr " + cLp);
            fn.emit("store i64 0, ptr " + cLp);
            fn.emit("store i64 0, ptr " + cIdxAddr);
            fn.emitTerminator("br label %" + cCond);

            fn.startBlock(cCond);
            String ci = fn.nextTemp("ci"), cMore = fn.nextTemp("cm");
            fn.emit(ci + " = load i64, ptr " + cIdxAddr);
            fn.emit(cMore + " = icmp ult i64 " + ci + ", " + cLen);
            fn.emitTerminator("br i1 " + cMore + ", label %" + cBody + ", label %" + cDone);

            fn.startBlock(cBody);
            String ce = fn.nextTemp("ce"), ckp = fn.nextTemp("ckp"), cvp = fn.nextTemp("cvp");
            String ckv = fn.nextTemp("ckv"), ckptr = fn.nextTemp("ckptr"), cvv = fn.nextTemp("cvv"), cni = fn.nextTemp("cni");
            fn.emit(ce + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + cEntP + ", i64 " + ci);
            fn.emit(ckp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + ce + ", i32 0, i32 0");
            fn.emit(cvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + ce + ", i32 0, i32 1");
            fn.emit(ckv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + ckp);
            fn.emit(ckptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + ckv + ", 0");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + ckptr + ")");
            fn.emit(cvv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + cvp);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + cvv + ")");
            fn.emit(cni + " = add i64 " + ci + ", 1");
            fn.emit("store i64 " + cni + ", ptr " + cIdxAddr);
            fn.emitTerminator("br label %" + cCond);

            fn.startBlock(cDone);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 11. __mar_dummy_type_of(ptr %d, string %name) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TYPE_OF_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dto.n");
            String chkStaticLbl = fn.nextLabel("dto.chks");
            String staticDispLbl = fn.nextLabel("dto.sdisp");
            String dynLbl = fn.nextLabel("dto.dyn");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);
            fn.startBlock(nullLbl);
            fn.emitTerminator("ret " + buildConstantStringValue(nullTypeName, fn).typed());

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + dynLbl);

            fn.startBlock(staticDispLbl);
            String st = fn.nextTemp("st");
            fn.emit(st + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STATIC_DUMMY_TYPE_OF_FN
                    + "(ptr " + desc + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + st);

            fn.startBlock(dynLbl);
            String val = fn.nextTemp("v"), tn = fn.nextTemp("tn"), tnNull = fn.nextTemp("tnn");
            String safeTn = fn.nextTemp("stn"), slen = fn.nextTemp("sl");
            fn.emit(val + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                    + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 1");
            fn.emit(tnNull + " = icmp eq ptr " + tn + ", null");
            fn.emit(safeTn + " = select i1 " + tnNull + ", ptr " + nullTypeName.globalName() + ", ptr " + tn);
            fn.emit(slen + " = call i64 @strlen(ptr " + safeTn + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ")");
            String packed = packSlice(fn, safeTn, slen, "ts");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
            module.addFunction(fn);
        }

        // 12. __mar_dummy_field_count(ptr %d) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + DUMMY_FIELD_COUNT_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dfc.n");
            String chkStaticLbl = fn.nextLabel("dfc.chks");
            String staticLbl = fn.nextLabel("dfc.st");
            String okLbl = fn.nextLabel("dfc.ok");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStaticLbl);
            fn.startBlock(nullLbl);
            fn.emitTerminator("ret i64 0");
            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + okLbl);
            fn.startBlock(staticLbl);
            String cp = fn.nextTemp("cp"), cnt = fn.nextTemp("cnt");
            fn.emit(cp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(cnt + " = load i64, ptr " + cp);
            fn.emitTerminator("ret i64 " + cnt);
            fn.startBlock(okLbl);
            String lp = fn.nextTemp("lp"), len = fn.nextTemp("len");
            fn.emit(lp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(len + " = load i64, ptr " + lp);
            fn.emitTerminator("ret i64 " + len);
            module.addFunction(fn);
        }

        // 13. __mar_dummy_fields(ptr %d) -> string[]
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_FIELDS_FN + "(ptr %d)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String emptyLbl = fn.nextLabel("df.emp");
            String chkStaticLbl = fn.nextLabel("df.chks");
            String staticLbl = fn.nextLabel("df.st");
            String initLbl = fn.nextLabel("df.init");
            String allocLbl = fn.nextLabel("df.alloc");
            String condLbl = fn.nextLabel("df.cond");
            String bodyLbl = fn.nextLabel("df.body");
            String doneLbl = fn.nextLabel("df.done");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + emptyLbl + ", label %" + chkStaticLbl);

            fn.startBlock(chkStaticLbl);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + initLbl);

            fn.startBlock(staticLbl);
            String cp = fn.nextTemp("cp"), np = fn.nextTemp("np"), cnt = fn.nextTemp("cnt"), names = fn.nextTemp("names");
            fn.emit(cp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 2");
            fn.emit(cnt + " = load i64, ptr " + cp);
            fn.emit(names + " = load ptr, ptr " + np);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, names, cnt, "sfs"));

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len"), isZero = fn.nextTemp("iz");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit(isZero + " = icmp eq i64 " + len + ", 0");
            fn.emitTerminator("br i1 " + isZero + ", label %" + emptyLbl + ", label %" + allocLbl);

            fn.startBlock(allocLbl);
            String bytes = fn.nextTemp("fbytes");
            String outBuf = fn.nextTemp("obuf");
            String strArrDrop = cg.arcGen.getArrayBufferDropFnOperand(com.mar.compiler.semantic.type.StringSemanticType.INSTANCE);
            fn.emit(bytes + " = mul i64 " + len + ", 16");
            fn.emit(outBuf + " = call ptr @" + ARC_ALLOC_AUX_FN + "(i64 " + bytes + ", ptr " + strArrDrop + ", i64 " + len + ")");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), kptr = fn.nextTemp("kptr"), dst = fn.nextTemp("dst"), ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(kptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", 0");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + kptr + ")");
            fn.emit(dst + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + outBuf + ", i64 " + i);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", ptr " + dst);
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, outBuf, len, "fs"));

            fn.startBlock(emptyLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");
            module.addFunction(fn);
        }

        // 14. __mar_static_dummy_to_dynamic(ptr %desc, ptr %obj) -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + STATIC_DUMMY_TO_DYNAMIC_FN + "(ptr %desc, ptr %obj)");
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("std.n");
            String runLbl = fn.nextLabel("std.r");
            String condLbl = fn.nextLabel("std.c");
            String bodyLbl = fn.nextLabel("std.b");
            String doneLbl = fn.nextLabel("std.d");

            fn.emit(isNull + " = icmp eq ptr %obj, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + runLbl);
            fn.startBlock(nullLbl);
            fn.emitTerminator("ret ptr null");

            fn.startBlock(runLbl);
            String d = fn.nextTemp("d"), cp = fn.nextTemp("cp"), ap = fn.nextTemp("ap"), cnt = fn.nextTemp("cnt"), arr = fn.nextTemp("arr");
            fn.emit(d + " = call ptr @" + DUMMY_NEW_FN + "()");
            fn.emit(cp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(ap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cp);
            fn.emit(arr + " = load ptr, ptr " + ap);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep"), np = fn.nextTemp("np"), nv = fn.nextTemp("nv"), dv = fn.nextTemp("dv"), ni = fn.nextTemp("ni");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(dv + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr %desc, ptr %obj, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv + ")");
            fn.emit("call void @" + DUMMY_FORCE_SET_FN + "(ptr " + d + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dv + ")");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 15. __mar_dummy_to_dynamic(ptr %d) -> ptr (self if dynamic, fresh dynamic copy if static)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_TO_DYNAMIC_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String retSelf = fn.nextLabel("dtd.self");
            String chkStatic = fn.nextLabel("dtd.chks");
            String convStatic = fn.nextLabel("dtd.st");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retSelf + ", label %" + chkStatic);
            fn.startBlock(chkStatic);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + convStatic + ", label %" + retSelf);
            fn.startBlock(convStatic);
            String res = fn.nextTemp("res");
            fn.emit(res + " = call ptr @" + STATIC_DUMMY_TO_DYNAMIC_FN + "(ptr " + desc + ", ptr %d)");
            fn.emitTerminator("ret ptr " + res);
            fn.startBlock(retSelf);
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr %d)");
            fn.emitTerminator("ret ptr %d");
            module.addFunction(fn);
        }

        // 16. __mar_dummy_clone(ptr %d) -> ptr (polymorphic shallow copy for both static and dynamic dummies)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_CLONE_FN + "(ptr %d)");
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dcln.null");
            String chkStatic = fn.nextLabel("dcln.chks");
            String staticLbl = fn.nextLabel("dcln.st");
            String dynLbl = fn.nextLabel("dcln.dyn");
            String condLbl = fn.nextLabel("dcln.c");
            String bodyLbl = fn.nextLabel("dcln.b");
            String doneLbl = fn.nextLabel("dcln.d");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStatic);

            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot clone null dummy", fn);

            fn.startBlock(chkStatic);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + dynLbl);

            fn.startBlock(staticLbl);
            String cfp = fn.nextTemp("cfp"), cfn = fn.nextTemp("cfn"), scopy = fn.nextTemp("scopy");
            fn.emit(cfp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 3");
            fn.emit(cfn + " = load ptr, ptr " + cfp);
            fn.emit(scopy + " = call ptr " + cfn + "(ptr %d)");
            fn.emitTerminator("ret ptr " + scopy);

            fn.startBlock(dynLbl);
            String copy = fn.nextTemp("copy");
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(copy + " = call ptr @" + DUMMY_NEW_FN + "()");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), vp = fn.nextTemp("vp");
            String kv = fn.nextTemp("kv"), vv = fn.nextTemp("vv"), ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(vv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emit("call void @" + DUMMY_FORCE_SET_FN + "(ptr " + copy + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + vv + ")");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret ptr " + copy);
            module.addFunction(fn);
        }

        // 17. __mar_dummy_dynamic_copy(ptr %d) -> ptr (always returns a fresh independent dynamic dummy copy)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_DYNAMIC_COPY_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("ddc.null");
            String chkStatic = fn.nextLabel("ddc.chks");
            String staticLbl = fn.nextLabel("ddc.st");
            String dynLbl = fn.nextLabel("ddc.dyn");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + chkStatic);

            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot copy null dummy", fn);

            fn.startBlock(chkStatic);
            String desc = emitLoadStaticDesc(fn, "%d");
            String isSt = fn.nextTemp("isst");
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + dynLbl);

            fn.startBlock(staticLbl);
            String sCopy = fn.nextTemp("scpy");
            fn.emit(sCopy + " = call ptr @" + STATIC_DUMMY_TO_DYNAMIC_FN + "(ptr " + desc + ", ptr %d)");
            fn.emitTerminator("ret ptr " + sCopy);

            fn.startBlock(dynLbl);
            String dCopy = fn.nextTemp("dcpy");
            fn.emit(dCopy + " = call ptr @" + DUMMY_CLONE_FN + "(ptr %d)");
            fn.emitTerminator("ret ptr " + dCopy);
            module.addFunction(fn);
        }

        // 18. __mar_dummy_add_all(ptr %dst, ptr %src, i1 %overwrite) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal void @" + DUMMY_ADD_ALL_FN + "(ptr %dst, ptr %src, i1 %overwrite)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String dstNull = fn.nextTemp("dn");
            String dstNullLbl = fn.nextLabel("daa.dnull");
            String chkDstSt = fn.nextLabel("daa.dstst");
            String dstStErr = fn.nextLabel("daa.sterr");
            String chkSrcNull = fn.nextLabel("daa.srcn");
            String srcNullLbl = fn.nextLabel("daa.snull");
            String chkSelf = fn.nextLabel("daa.self");
            String chkSrcKind = fn.nextLabel("daa.skind");
            String srcStaticLbl = fn.nextLabel("daa.sst");
            String sCond = fn.nextLabel("daa.sc");
            String sBody = fn.nextLabel("daa.sb");
            String sChkPres = fn.nextLabel("daa.spres");
            String sDoSet = fn.nextLabel("daa.sset");
            String sStep = fn.nextLabel("daa.sstep");
            String srcDynLbl = fn.nextLabel("daa.sdyn");
            String dCond = fn.nextLabel("daa.dc");
            String dBody = fn.nextLabel("daa.db");
            String dChkPres = fn.nextLabel("daa.dpres");
            String dDoSet = fn.nextLabel("daa.dset");
            String dStep = fn.nextLabel("daa.dstep");
            String doneLbl = fn.nextLabel("daa.done");

            fn.emit(dstNull + " = icmp eq ptr %dst, null");
            fn.emitTerminator("br i1 " + dstNull + ", label %" + dstNullLbl + ", label %" + chkDstSt);

            fn.startBlock(dstNullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot call addAll on null dummy", fn);

            fn.startBlock(chkDstSt);
            String dstDesc = emitLoadStaticDesc(fn, "%dst");
            String dstIsSt = fn.nextTemp("dist");
            fn.emit(dstIsSt + " = icmp ne ptr " + dstDesc + ", null");
            fn.emitTerminator("br i1 " + dstIsSt + ", label %" + dstStErr + ", label %" + chkSrcNull);

            fn.startBlock(dstStErr);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call addAll on static dummy", fn);

            fn.startBlock(chkSrcNull);
            String srcNull = fn.nextTemp("sn");
            fn.emit(srcNull + " = icmp eq ptr %src, null");
            fn.emitTerminator("br i1 " + srcNull + ", label %" + srcNullLbl + ", label %" + chkSelf);

            fn.startBlock(srcNullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Source dummy in addAll cannot be null", fn);

            fn.startBlock(chkSelf);
            String isSame = fn.nextTemp("same");
            fn.emit(isSame + " = icmp eq ptr %dst, %src");
            fn.emitTerminator("br i1 " + isSame + ", label %" + doneLbl + ", label %" + chkSrcKind);

            fn.startBlock(chkSrcKind);
            String srcDesc = emitLoadStaticDesc(fn, "%src");
            String srcIsSt = fn.nextTemp("sist");
            fn.emit(srcIsSt + " = icmp ne ptr " + srcDesc + ", null");
            fn.emitTerminator("br i1 " + srcIsSt + ", label %" + srcStaticLbl + ", label %" + srcDynLbl);

            // Source is static dummy
            fn.startBlock(srcStaticLbl);
            String scp = fn.nextTemp("scp"), sap = fn.nextTemp("sap"), scnt = fn.nextTemp("scnt"), sarr = fn.nextTemp("sarr");
            fn.emit(scp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + srcDesc + ", i32 0, i32 0");
            fn.emit(sap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + srcDesc + ", i32 0, i32 1");
            fn.emit(scnt + " = load i64, ptr " + scp);
            fn.emit(sarr + " = load ptr, ptr " + sap);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + sCond);

            fn.startBlock(sCond);
            String si = fn.nextTemp("si"), smore = fn.nextTemp("smore");
            fn.emit(si + " = load i64, ptr " + idxAddr);
            fn.emit(smore + " = icmp ult i64 " + si + ", " + scnt);
            fn.emitTerminator("br i1 " + smore + ", label %" + sBody + ", label %" + doneLbl);

            fn.startBlock(sBody);
            String sep = fn.nextTemp("sep"), snp = fn.nextTemp("snp"), snv = fn.nextTemp("snv");
            fn.emit(sep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sarr + ", i64 " + si);
            fn.emit(snp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 0");
            fn.emit(snv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + snp);
            fn.emitTerminator("br i1 %overwrite, label %" + sDoSet + ", label %" + sChkPres);

            fn.startBlock(sChkPres);
            String sHas = fn.nextTemp("shas");
            fn.emit(sHas + " = call i1 @" + DUMMY_HAS_FN + "(ptr %dst, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            fn.emitTerminator("br i1 " + sHas + ", label %" + sStep + ", label %" + sDoSet);

            fn.startBlock(sDoSet);
            String sdv = fn.nextTemp("sdv");
            fn.emit(sdv + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + srcDesc + ", ptr %src, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            fn.emit("call void @" + DUMMY_FORCE_SET_FN + "(ptr %dst, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sdv + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sdv + ")");
            fn.emitTerminator("br label %" + sStep);

            fn.startBlock(sStep);
            String sni = fn.nextTemp("sni");
            fn.emit(sni + " = add i64 " + si + ", 1");
            fn.emit("store i64 " + sni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + sCond);

            // Source is dynamic dummy
            fn.startBlock(srcDynLbl);
            String depp = fn.nextTemp("depp"), dlp = fn.nextTemp("dlp"), dep = fn.nextTemp("dep"), dlen = fn.nextTemp("dlen");
            fn.emit(depp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %src, i32 0, i32 1");
            fn.emit(dlp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %src, i32 0, i32 2");
            fn.emit(dep + " = load ptr, ptr " + depp);
            fn.emit(dlen + " = load i64, ptr " + dlp);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + dCond);

            fn.startBlock(dCond);
            String di = fn.nextTemp("di"), dmore = fn.nextTemp("dmore");
            fn.emit(di + " = load i64, ptr " + idxAddr);
            fn.emit(dmore + " = icmp ult i64 " + di + ", " + dlen);
            fn.emitTerminator("br i1 " + dmore + ", label %" + dBody + ", label %" + doneLbl);

            fn.startBlock(dBody);
            String de = fn.nextTemp("de"), dkp = fn.nextTemp("dkp"), dvp = fn.nextTemp("dvp"), dkv = fn.nextTemp("dkv"), dvv = fn.nextTemp("dvv");
            fn.emit(de + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + dep + ", i64 " + di);
            fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 0");
            fn.emit(dvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 1");
            fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
            fn.emit(dvv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + dvp);
            fn.emitTerminator("br i1 %overwrite, label %" + dDoSet + ", label %" + dChkPres);

            fn.startBlock(dChkPres);
            String dHas = fn.nextTemp("dhas");
            fn.emit(dHas + " = call i1 @" + DUMMY_HAS_FN + "(ptr %dst, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv + ")");
            fn.emitTerminator("br i1 " + dHas + ", label %" + dStep + ", label %" + dDoSet);

            fn.startBlock(dDoSet);
            fn.emit("call void @" + DUMMY_FORCE_SET_FN + "(ptr %dst, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvv + ")");
            fn.emitTerminator("br label %" + dStep);

            fn.startBlock(dStep);
            String dni = fn.nextTemp("dni");
            fn.emit(dni + " = add i64 " + di + ", 1");
            fn.emit("store i64 " + dni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + dCond);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }
    }

    private void emitDynamicAppendEntry(
            FunctionBuilder fn,
            String entPP, String lenP, String capP,
            String entP, String len,
            String growLbl, String storeNewLbl,
            boolean returnTrueI1
    ) {
        String cap = fn.nextTemp("cap");
        String needGrow = fn.nextTemp("ng");
        fn.emit(cap + " = load i64, ptr " + capP);
        fn.emit(needGrow + " = icmp uge i64 " + len + ", " + cap);
        fn.emitTerminator("br i1 " + needGrow + ", label %" + growLbl + ", label %" + storeNewLbl);

        fn.startBlock(growLbl);
        String isZeroCap = fn.nextTemp("izc"), dblCap = fn.nextTemp("dcap"), newCap = fn.nextTemp("ncap");
        String newBuf = fn.nextTemp("nbuf"), copyBytes = fn.nextTemp("cby"), hasOld = fn.nextTemp("hold");
        String doCopyLbl = fn.nextLabel("da.cp"), doneGrowLbl = fn.nextLabel("da.dg");
        fn.emit(isZeroCap + " = icmp eq i64 " + cap + ", 0");
        fn.emit(dblCap + " = mul i64 " + cap + ", 2");
        fn.emit(newCap + " = select i1 " + isZeroCap + ", i64 8, i64 " + dblCap);
        String newBytes = fn.nextTemp("nbytes");
        fn.emit(newBytes + " = mul i64 " + newCap + ", " + DYN_ENTRY_SIZE_BYTES);
        fn.emit(newBuf + " = call ptr @" + RAW_ALLOC_FN + "(i64 " + newBytes + ")");
        fn.emit(hasOld + " = icmp ne i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + hasOld + ", label %" + doCopyLbl + ", label %" + doneGrowLbl);

        fn.startBlock(doCopyLbl);
        fn.emit(copyBytes + " = mul i64 " + len + ", " + DYN_ENTRY_SIZE_BYTES);
        fn.emit("call ptr @memcpy(ptr " + newBuf + ", ptr " + entP + ", i64 " + copyBytes + ")");
        fn.emitTerminator("br label %" + doneGrowLbl);

        fn.startBlock(doneGrowLbl);
        String hadEntP = fn.nextTemp("hep"), freeOldLbl = fn.nextLabel("da.fo"), afterFreeLbl = fn.nextLabel("da.af");
        fn.emit("store ptr " + newBuf + ", ptr " + entPP);
        fn.emit("store i64 " + newCap + ", ptr " + capP);
        fn.emit(hadEntP + " = icmp ne ptr " + entP + ", null");
        fn.emitTerminator("br i1 " + hadEntP + ", label %" + freeOldLbl + ", label %" + afterFreeLbl);

        fn.startBlock(freeOldLbl);
        fn.emit("call void @" + RAW_FREE_FN + "(ptr " + entP + ")");
        fn.emitTerminator("br label %" + afterFreeLbl);

        fn.startBlock(afterFreeLbl);
        fn.emitTerminator("br label %" + storeNewLbl);

        fn.startBlock(storeNewLbl);
        String curEnts = fn.nextTemp("cents"), slot = fn.nextTemp("slot"), skp = fn.nextTemp("skp"), svp = fn.nextTemp("svp"), nlen = fn.nextTemp("nlen");
        String nkPtr = fn.nextTemp("nkp");
        fn.emit(nkPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, 0");
        fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + nkPtr + ")");
        fn.emit("call void @" + ARC_RETAIN_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
        fn.emit(curEnts + " = load ptr, ptr " + entPP);
        fn.emit(slot + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + curEnts + ", i64 " + len);
        fn.emit(skp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 0");
        fn.emit(svp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 1");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, ptr " + skp);
        fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + svp);
        fn.emit(nlen + " = add i64 " + len + ", 1");
        fn.emit("store i64 " + nlen + ", ptr " + lenP);
        fn.emitTerminator(returnTrueI1 ? "ret i1 true" : "ret void");
    }

    void emitStaticDummyHelpers() {
        runtime.declareMemcpy();
        runtime.declareMemcmp();
        runtime.declareStrlen();
        StringGlobal nullTypeName = module.internString("null");
        StringGlobal objectTypeName = module.internString("object");
        StringGlobal voidPtrTypeName = module.internString("void*");

        // 1. __mar_static_dummy_has(ptr %desc, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + STATIC_DUMMY_HAS_FN + "(ptr %desc, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp"), arrP = fn.nextTemp("ap"), cnt = fn.nextTemp("cnt"), arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdh.c"), bodyLbl = fn.nextLabel("sdh.b"), hitLbl = fn.nextLabel("sdh.h");
            String stepLbl = fn.nextLabel("sdh.s"), missLbl = fn.nextLabel("sdh.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep"), np = fn.nextTemp("np"), nv = fn.nextTemp("nv"), eq = fn.nextTemp("eq");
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
            String cntP = fn.nextTemp("cp"), arrP = fn.nextTemp("ap"), cnt = fn.nextTemp("cnt"), arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdt.c"), bodyLbl = fn.nextLabel("sdt.b"), hitLbl = fn.nextLabel("sdt.h");
            String stepLbl = fn.nextLabel("sdt.s"), missLbl = fn.nextLabel("sdt.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep"), np = fn.nextTemp("np"), nv = fn.nextTemp("nv"), eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp"), tv = fn.nextTemp("tv"), slen = fn.nextTemp("sl");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(tv + " = load ptr, ptr " + tp);
            fn.emit(slen + " = call i64 @strlen(ptr " + tv + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, tv, slen, "ts"));

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            fn.emitTerminator("ret " + buildConstantStringValue(nullTypeName, fn).typed());
            module.addFunction(fn);
        }

        // 3. __mar_static_dummy_get(ptr %desc, ptr %obj, string %name) -> %__mar_dyn_val
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                            + "(ptr %desc, ptr %obj, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp"), arrP = fn.nextTemp("ap"), cnt = fn.nextTemp("cnt"), arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdg.c"), bodyLbl = fn.nextLabel("sdg.b"), hitLbl = fn.nextLabel("sdg.h");
            String stepLbl = fn.nextLabel("sdg.s"), missLbl = fn.nextLabel("sdg.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep"), np = fn.nextTemp("np"), nv = fn.nextTemp("nv"), eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp"), op = fn.nextTemp("op"), gp = fn.nextTemp("gp"), tip = fn.nextTemp("tip"), szp = fn.nextTemp("szp");
            String tn = fn.nextTemp("tn"), off = fn.nextTemp("off"), ftag = fn.nextTemp("ftag"), fti = fn.nextTemp("fti"), fsz = fn.nextTemp("fsz"), fptr = fn.nextTemp("fptr");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(op + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
            fn.emit(gp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 3");
            fn.emit(tip + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 4");
            fn.emit(szp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 5");
            fn.emit(tn + " = load ptr, ptr " + tp);
            fn.emit(off + " = load i64, ptr " + op);
            fn.emit(ftag + " = load i32, ptr " + gp);
            fn.emit(fti + " = load ptr, ptr " + tip);
            fn.emit(fsz + " = load i64, ptr " + szp);
            fn.emit(fptr + " = getelementptr i8, ptr %obj, i64 " + off);

            String l101 = fn.nextLabel("t101"), l102 = fn.nextLabel("t102"), l103 = fn.nextLabel("t103"), l104 = fn.nextLabel("t104"), l105 = fn.nextLabel("t105");
            String l201 = fn.nextLabel("t201"), l202 = fn.nextLabel("t202"), l203 = fn.nextLabel("t203"), l204 = fn.nextLabel("t204"), l205 = fn.nextLabel("t205");
            String l301 = fn.nextLabel("t301"), l303 = fn.nextLabel("t303"), l304 = fn.nextLabel("t304"), l305 = fn.nextLabel("t305");
            String l5 = fn.nextLabel("t5"), l6 = fn.nextLabel("t6"), l7 = fn.nextLabel("t7"), l8 = fn.nextLabel("t8"), l9 = fn.nextLabel("t9"), l10 = fn.nextLabel("t10"), l11 = fn.nextLabel("t11");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + missLbl + " [ "
                    + "i32 101, label %" + l101 + " i32 102, label %" + l102 + " i32 103, label %" + l103 + " i32 104, label %" + l104 + " i32 105, label %" + l105
                    + " i32 201, label %" + l201 + " i32 202, label %" + l202 + " i32 203, label %" + l203 + " i32 204, label %" + l204 + " i32 205, label %" + l205
                    + " i32 301, label %" + l301 + " i32 303, label %" + l303 + " i32 304, label %" + l304 + " i32 305, label %" + l305
                    + " i32 5, label %" + l5 + " i32 6, label %" + l6 + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " i32 9, label %" + l9 + " i32 10, label %" + l10 + " i32 11, label %" + l11 + " ]");

            emitStaticFieldReadInt(fn, l101, fptr, "i8", true, tn);
            emitStaticFieldReadInt(fn, l102, fptr, "i16", true, tn);
            emitStaticFieldReadInt(fn, l103, fptr, "i32", true, tn);
            emitStaticFieldReadInt(fn, l104, fptr, "i64", true, tn);
            emitStaticFieldReadInt(fn, l105, fptr, "i128", true, tn);
            emitStaticFieldReadInt(fn, l201, fptr, "i8", false, tn);
            emitStaticFieldReadInt(fn, l202, fptr, "i16", false, tn);
            emitStaticFieldReadInt(fn, l203, fptr, "i32", false, tn);
            emitStaticFieldReadInt(fn, l204, fptr, "i64", false, tn);
            emitStaticFieldReadInt(fn, l205, fptr, "i128", false, tn);
            emitStaticFieldReadFloat(fn, l301, fptr, "half", tn);
            emitStaticFieldReadFloat(fn, l303, fptr, "float", tn);
            emitStaticFieldReadFloat(fn, l304, fptr, "double", tn);
            emitStaticFieldReadFp128(fn, l305, fptr, tn);

            fn.startBlock(l5);
            String bv = fn.nextTemp("bv"), bv64 = fn.nextTemp("bv64");
            fn.emit(bv + " = load i1, ptr " + fptr + ", align 1");
            fn.emit(bv64 + " = zext i1 " + bv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 5, tn, bv64, "0", "null"));

            fn.startBlock(l6);
            String cv = fn.nextTemp("cv"), cv64 = fn.nextTemp("cv64");
            fn.emit(cv + " = load i32, ptr " + fptr + ", align 1");
            fn.emit(cv64 + " = zext i32 " + cv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 6, tn, cv64, "0", "null"));

            fn.startBlock(l7);
            String sv = fn.nextTemp("sv"), sp = fn.nextTemp("sp"), sl = fn.nextTemp("sl"), spi = fn.nextTemp("spi");
            fn.emit(sv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + fptr + ", align 1");
            fn.emit(sp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 0");
            fn.emit(sl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 1");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + sp + ")");
            fn.emit(spi + " = ptrtoint ptr " + sp + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 7, tn, spi, sl, "null"));

            fn.startBlock(l8);
            String pv = fn.nextTemp("pv"), pvi = fn.nextTemp("pvi");
            String ftiNull = fn.nextTemp("ftin"), pvNn = fn.nextTemp("pvnn"), isObjF = fn.nextTemp("isobjf");
            String needDynTi1 = fn.nextTemp("ndti1"), needDynTi = fn.nextTemp("ndti");
            String l8DynTi = fn.nextLabel("t8.dti"), l8Ret = fn.nextLabel("t8.ret");
            fn.emit(pv + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + pv + ")");
            fn.emit(pvi + " = ptrtoint ptr " + pv + " to i64");
            fn.emit(ftiNull + " = icmp eq ptr " + fti + ", null");
            fn.emit(pvNn + " = icmp ne ptr " + pv + ", null");
            fn.emit(isObjF + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + objectTypeName.globalName() + ")");
            fn.emit(needDynTi1 + " = and i1 " + ftiNull + ", " + pvNn);
            fn.emit(needDynTi + " = and i1 " + needDynTi1 + ", " + isObjF);
            fn.emitTerminator("br i1 " + needDynTi + ", label %" + l8DynTi + ", label %" + l8Ret);

            fn.startBlock(l8DynTi);
            String l8Vt = fn.nextTemp("l8vt"), l8Ti = fn.nextTemp("l8ti");
            fn.emit(l8Vt + " = load ptr, ptr " + pv);
            fn.emit(l8Ti + " = load ptr, ptr " + l8Vt);
            fn.emitTerminator("br label %" + l8Ret);

            fn.startBlock(l8Ret);
            String finalFti = fn.nextTemp("ffti");
            fn.emit(finalFti + " = phi ptr [ " + fti + ", %" + l8 + " ], [ " + l8Ti + ", %" + l8DynTi + " ]");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, tn, pvi, "0", finalFti));

            fn.startBlock(l9);
            String f1p = fn.nextTemp("f1p"), w0 = fn.nextTemp("w0"), w1 = fn.nextTemp("w1");
            String w0p = fn.nextTemp("w0p"), w1p = fn.nextTemp("w1p");
            fn.emit(w0 + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(f1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(w1 + " = load i64, ptr " + f1p + ", align 1");
            fn.emit(w0p + " = inttoptr i64 " + w0 + " to ptr");
            fn.emit(w1p + " = inttoptr i64 " + w1 + " to ptr");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + w0p + ")");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + w1p + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 9, tn, w0, w1, "null"));

            fn.startBlock(l11);
            String s1p = fn.nextTemp("s1p"), sw0 = fn.nextTemp("sw0"), sw1 = fn.nextTemp("sw1"), sw0p = fn.nextTemp("sw0p");
            fn.emit(sw0 + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(s1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(sw1 + " = load i64, ptr " + s1p + ", align 1");
            fn.emit(sw0p + " = inttoptr i64 " + sw0 + " to ptr");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + sw0p + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 11, tn, sw0, sw1, fti));

            fn.startBlock(l10);
            String cbuf = fn.nextTemp("cbuf"), cbi = fn.nextTemp("cbi");
            fn.emit(cbuf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 " + fsz + ", ptr null)");
            fn.emit("call ptr @memcpy(ptr " + cbuf + ", ptr " + fptr + ", i64 " + fsz + ")");
            fn.emit(cbi + " = ptrtoint ptr " + cbuf + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 10, tn, cbi, fsz, "null"));

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " "
                    + packDynVal(fn, 0, nullTypeName.globalName(), "0", "0", "null"));
            module.addFunction(fn);
        }

        // 4. __mar_static_dummy_set(ptr %desc, ptr %obj, string %name, %__mar_dyn_val %val) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + STATIC_DUMMY_SET_FN
                            + "(ptr %desc, ptr %obj, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("sds.n");
            String startLbl = fn.nextLabel("sds.st");
            String condLbl = fn.nextLabel("sds.c");
            String bodyLbl = fn.nextLabel("sds.b");
            String hitLbl = fn.nextLabel("sds.h");
            String stepLbl = fn.nextLabel("sds.s");
            String missLbl = fn.nextLabel("sds.m");
            String castErrLbl = fn.nextLabel("sds.cerr");

            fn.emit(isNull + " = icmp eq ptr %obj, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + startLbl);
            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot set field on null static dummy", fn);

            fn.startBlock(startLbl);
            String cntP = fn.nextTemp("cp"), arrP = fn.nextTemp("ap"), cnt = fn.nextTemp("cnt"), arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep"), np = fn.nextTemp("np"), nv = fn.nextTemp("nv"), eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp"), op = fn.nextTemp("op"), gp = fn.nextTemp("gp"), tip = fn.nextTemp("tip"), szp = fn.nextTemp("szp");
            String tn = fn.nextTemp("tn"), off = fn.nextTemp("off"), ftag = fn.nextTemp("ftag"), fti = fn.nextTemp("fti"), fsz = fn.nextTemp("fsz"), fptr = fn.nextTemp("fptr");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(op + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
            fn.emit(gp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 3");
            fn.emit(tip + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 4");
            fn.emit(szp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 5");
            fn.emit(tn + " = load ptr, ptr " + tp);
            fn.emit(off + " = load i64, ptr " + op);
            fn.emit(ftag + " = load i32, ptr " + gp);
            fn.emit(fti + " = load ptr, ptr " + tip);
            fn.emit(fsz + " = load i64, ptr " + szp);
            fn.emit(fptr + " = getelementptr i8, ptr %obj, i64 " + off);

            String vTag = fn.nextTemp("vtag"), vTn = fn.nextTemp("vtn"), vLo = fn.nextTemp("vlo"), vHi = fn.nextTemp("vhi");
            fn.emit(vTag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 0");
            fn.emit(vTn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 1");
            fn.emit(vLo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 2");
            fn.emit(vHi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, 3");

            String w101 = fn.nextLabel("w101"), w102 = fn.nextLabel("w102"), w103 = fn.nextLabel("w103"), w104 = fn.nextLabel("w104"), w105 = fn.nextLabel("w105");
            String w301 = fn.nextLabel("w301"), w303 = fn.nextLabel("w303"), w304 = fn.nextLabel("w304"), w305 = fn.nextLabel("w305");
            String w5 = fn.nextLabel("w5"), w6 = fn.nextLabel("w6"), w7 = fn.nextLabel("w7"), w8 = fn.nextLabel("w8"), w9 = fn.nextLabel("w9"), w10 = fn.nextLabel("w10"), w11 = fn.nextLabel("w11");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + castErrLbl + " [ "
                    + "i32 101, label %" + w101 + " i32 201, label %" + w101
                    + " i32 102, label %" + w102 + " i32 202, label %" + w102
                    + " i32 103, label %" + w103 + " i32 203, label %" + w103
                    + " i32 104, label %" + w104 + " i32 204, label %" + w104
                    + " i32 105, label %" + w105 + " i32 205, label %" + w105
                    + " i32 301, label %" + w301 + " i32 303, label %" + w303
                    + " i32 304, label %" + w304 + " i32 305, label %" + w305
                    + " i32 5, label %" + w5 + " i32 6, label %" + w6 + " i32 7, label %" + w7
                    + " i32 8, label %" + w8 + " i32 9, label %" + w9 + " i32 10, label %" + w10 + " i32 11, label %" + w11 + " ]");

            emitStaticFieldWriteInt(fn, w101, fptr, "i8", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w102, fptr, "i16", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w103, fptr, "i32", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w104, fptr, "i64", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w105, fptr, "i128", vTag, vLo, vHi, castErrLbl);

            emitStaticFieldWriteFloat(fn, w301, fptr, "half", "i16", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteFloat(fn, w303, fptr, "float", "i32", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteFloat(fn, w304, fptr, "double", "i64", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteFp128(fn, w305, fptr, vTag, vLo, vHi, castErrLbl);

            // Bool (5)
            fn.startBlock(w5);
            String wbOk = fn.nextTemp("wbok"), wbDo = fn.nextLabel("wb.do");
            fn.emit(wbOk + " = icmp eq i32 " + vTag + ", 5");
            fn.emitTerminator("br i1 " + wbOk + ", label %" + wbDo + ", label %" + castErrLbl);
            fn.startBlock(wbDo);
            String oldB = fn.nextTemp("ob"), newB = fn.nextTemp("nb"), chB = fn.nextTemp("chb");
            fn.emit(oldB + " = load i1, ptr " + fptr + ", align 1");
            fn.emit(newB + " = icmp ne i64 " + vLo + ", 0");
            fn.emit(chB + " = icmp ne i1 " + oldB + ", " + newB);
            fn.emit("store i1 " + newB + ", ptr " + fptr + ", align 1");
            fn.emitTerminator("ret i1 " + chB);

            // Char (6)
            fn.startBlock(w6);
            String wcOk = fn.nextTemp("wcok"), wcDo = fn.nextLabel("wc.do");
            fn.emit(wcOk + " = icmp eq i32 " + vTag + ", 6");
            fn.emitTerminator("br i1 " + wcOk + ", label %" + wcDo + ", label %" + castErrLbl);
            fn.startBlock(wcDo);
            String oldC = fn.nextTemp("oc"), newC = fn.nextTemp("nc"), chC = fn.nextTemp("chc");
            fn.emit(oldC + " = load i32, ptr " + fptr + ", align 1");
            fn.emit(newC + " = trunc i64 " + vLo + " to i32");
            fn.emit(chC + " = icmp ne i32 " + oldC + ", " + newC);
            fn.emit("store i32 " + newC + ", ptr " + fptr + ", align 1");
            fn.emitTerminator("ret i1 " + chC);

            // String (7)
            fn.startBlock(w7);
            String wsOk = fn.nextTemp("wsok"), wsDo = fn.nextLabel("ws.do");
            fn.emit(wsOk + " = icmp eq i32 " + vTag + ", 7");
            fn.emitTerminator("br i1 " + wsOk + ", label %" + wsDo + ", label %" + castErrLbl);
            fn.startBlock(wsDo);
            String oldS = fn.nextTemp("os"), nsp = fn.nextTemp("nsp"), eqS = fn.nextTemp("eqs"), chS = fn.nextTemp("chs");
            fn.emit(oldS + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + fptr + ", align 1");
            fn.emit(nsp + " = inttoptr i64 " + vLo + " to ptr");
            String newS = packSlice(fn, nsp, vHi, "ns");
            fn.emit(eqS + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + oldS
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + newS + ")");
            String oldSp = fn.nextTemp("osp");
            fn.emit(oldSp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + oldS + ", 0");
            fn.emit(chS + " = xor i1 " + eqS + ", true");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + nsp + ")");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + newS + ", ptr " + fptr + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + oldSp + ")");
            fn.emitTerminator("ret i1 " + chS);

            // Ptr / Class (8)
            fn.startBlock(w8);
            String wpIs0 = fn.nextTemp("wp0"), wpSetNull = fn.nextLabel("wp.n"), wpChk8 = fn.nextLabel("wp.8");
            String wpChkTy = fn.nextLabel("wp.ty"), wpChkSub = fn.nextLabel("wp.sub"), wpDoCls = fn.nextLabel("wp.cls"), wpDo = fn.nextLabel("wp.do");
            fn.emit(wpIs0 + " = icmp eq i32 " + vTag + ", 0");
            fn.emitTerminator("br i1 " + wpIs0 + ", label %" + wpSetNull + ", label %" + wpChk8);

            fn.startBlock(wpSetNull);
            String oldPn = fn.nextTemp("opn"), chPn = fn.nextTemp("chpn");
            fn.emit(oldPn + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit(chPn + " = icmp ne ptr " + oldPn + ", null");
            fn.emit("store ptr null, ptr " + fptr + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + oldPn + ")");
            fn.emitTerminator("ret i1 " + chPn);

            fn.startBlock(wpChk8);
            String wpIs8 = fn.nextTemp("wp8");
            fn.emit(wpIs8 + " = icmp eq i32 " + vTag + ", 8");
            fn.emitTerminator("br i1 " + wpIs8 + ", label %" + wpChkTy + ", label %" + castErrLbl);

            fn.startBlock(wpChkTy);
            String wpSame = fn.nextTemp("wps"), wpObj = fn.nextTemp("wpo"), wpVp = fn.nextTemp("wpv"), wpN0 = fn.nextTemp("wpn0");
            String wpf1 = fn.nextTemp("wpf1"), wpf2 = fn.nextTemp("wpf2"), wpf = fn.nextTemp("wpf");
            fn.emit(wpSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + vTn + ")");
            fn.emit(wpObj + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + objectTypeName.globalName() + ")");
            fn.emit(wpVp + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + voidPtrTypeName.globalName() + ")");
            fn.emit(wpN0 + " = icmp eq i64 " + vLo + ", 0");
            fn.emit(wpf1 + " = or i1 " + wpSame + ", " + wpObj);
            fn.emit(wpf2 + " = or i1 " + wpVp + ", " + wpN0);
            fn.emit(wpf + " = or i1 " + wpf1 + ", " + wpf2);
            fn.emitTerminator("br i1 " + wpf + ", label %" + wpDo + ", label %" + wpChkSub);

            fn.startBlock(wpChkSub);
            String wHasTi = fn.nextTemp("whti");
            fn.emit(wHasTi + " = icmp ne ptr " + fti + ", null");
            fn.emitTerminator("br i1 " + wHasTi + ", label %" + wpDoCls + ", label %" + castErrLbl);

            fn.startBlock(wpDoCls);
            String wObj = fn.nextTemp("wobj"), wSub = fn.nextTemp("wsub");
            fn.emit(wObj + " = inttoptr i64 " + vLo + " to ptr");
            fn.emit(wSub + " = call i1 @" + OO_IS_CLASS_FN + "(ptr " + wObj + ", ptr " + fti + ")");
            fn.emitTerminator("br i1 " + wSub + ", label %" + wpDo + ", label %" + castErrLbl);

            fn.startBlock(wpDo);
            String oldP = fn.nextTemp("op"), newP = fn.nextTemp("np"), chP = fn.nextTemp("chp");
            fn.emit(oldP + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit(newP + " = inttoptr i64 " + vLo + " to ptr");
            fn.emit(chP + " = icmp ne ptr " + oldP + ", " + newP);
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + newP + ")");
            fn.emit("store ptr " + newP + ", ptr " + fptr + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + oldP + ")");
            fn.emitTerminator("ret i1 " + chP);

            // Fat16 (9)
            fn.startBlock(w9);
            String wfIs0 = fn.nextTemp("wf0"), wfNull = fn.nextLabel("wf.n"), wfChk9 = fn.nextLabel("wf.9"), wfDo = fn.nextLabel("wf.do");
            fn.emit(wfIs0 + " = icmp eq i32 " + vTag + ", 0");
            fn.emitTerminator("br i1 " + wfIs0 + ", label %" + wfNull + ", label %" + wfChk9);
            fn.startBlock(wfNull);
            String wn1p = fn.nextTemp("wn1p"), wo0 = fn.nextTemp("wo0"), wo1 = fn.nextTemp("wo1"), wn0c = fn.nextTemp("wn0c"), wn1c = fn.nextTemp("wn1c"), wnCh = fn.nextTemp("wnch");
            fn.emit(wo0 + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(wn1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(wo1 + " = load i64, ptr " + wn1p + ", align 1");
            fn.emit(wn0c + " = icmp ne i64 " + wo0 + ", 0");
            fn.emit(wn1c + " = icmp ne i64 " + wo1 + ", 0");
            fn.emit(wnCh + " = or i1 " + wn0c + ", " + wn1c);
            String wno0p = fn.nextTemp("wno0p"), wno1p = fn.nextTemp("wno1p");
            fn.emit(wno0p + " = inttoptr i64 " + wo0 + " to ptr");
            fn.emit(wno1p + " = inttoptr i64 " + wo1 + " to ptr");
            fn.emit("store i64 0, ptr " + fptr + ", align 1");
            fn.emit("store i64 0, ptr " + wn1p + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wno0p + ")");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wno1p + ")");
            fn.emitTerminator("ret i1 " + wnCh);
            fn.startBlock(wfChk9);
            String wfIs9 = fn.nextTemp("wf9"), wfSame = fn.nextTemp("wfs"), wfOk = fn.nextTemp("wfok");
            fn.emit(wfIs9 + " = icmp eq i32 " + vTag + ", 9");
            fn.emit(wfSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + vTn + ")");
            fn.emit(wfOk + " = and i1 " + wfIs9 + ", " + wfSame);
            fn.emitTerminator("br i1 " + wfOk + ", label %" + wfDo + ", label %" + castErrLbl);
            fn.startBlock(wfDo);
            String wf1p = fn.nextTemp("wf1p"), wfo0 = fn.nextTemp("wfo0"), wfo1 = fn.nextTemp("wfo1");
            String wf0c = fn.nextTemp("wf0c"), wf1c = fn.nextTemp("wf1c"), wfCh = fn.nextTemp("wfch");
            fn.emit(wfo0 + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(wf1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(wfo1 + " = load i64, ptr " + wf1p + ", align 1");
            fn.emit(wf0c + " = icmp ne i64 " + wfo0 + ", " + vLo);
            fn.emit(wf1c + " = icmp ne i64 " + wfo1 + ", " + vHi);
            fn.emit(wfCh + " = or i1 " + wf0c + ", " + wf1c);
            String wfn0p = fn.nextTemp("wfn0p"), wfn1p = fn.nextTemp("wfn1p");
            String wfo0p = fn.nextTemp("wfo0p"), wfo1p = fn.nextTemp("wfo1p");
            fn.emit(wfn0p + " = inttoptr i64 " + vLo + " to ptr");
            fn.emit(wfn1p + " = inttoptr i64 " + vHi + " to ptr");
            fn.emit(wfo0p + " = inttoptr i64 " + wfo0 + " to ptr");
            fn.emit(wfo1p + " = inttoptr i64 " + wfo1 + " to ptr");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + wfn0p + ")");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + wfn1p + ")");
            fn.emit("store i64 " + vLo + ", ptr " + fptr + ", align 1");
            fn.emit("store i64 " + vHi + ", ptr " + wf1p + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wfo0p + ")");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wfo1p + ")");
            fn.emitTerminator("ret i1 " + wfCh);

            // Slice (11)
            fn.startBlock(w11);
            String wslIs0 = fn.nextTemp("wsl0"), wslNull = fn.nextLabel("wsl.n"), wslChk11 = fn.nextLabel("wsl.11"), wslDo = fn.nextLabel("wsl.do");
            fn.emit(wslIs0 + " = icmp eq i32 " + vTag + ", 0");
            fn.emitTerminator("br i1 " + wslIs0 + ", label %" + wslNull + ", label %" + wslChk11);
            fn.startBlock(wslNull);
            String wsln1p = fn.nextTemp("wsln1p"), wslo0 = fn.nextTemp("wslo0"), wslo1 = fn.nextTemp("wslo1"), wsln0c = fn.nextTemp("wsln0c"), wsln1c = fn.nextTemp("wsln1c"), wslnCh = fn.nextTemp("wslnch");
            fn.emit(wslo0 + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(wsln1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(wslo1 + " = load i64, ptr " + wsln1p + ", align 1");
            fn.emit(wsln0c + " = icmp ne i64 " + wslo0 + ", 0");
            fn.emit(wsln1c + " = icmp ne i64 " + wslo1 + ", 0");
            fn.emit(wslnCh + " = or i1 " + wsln0c + ", " + wsln1c);
            String wslno0p = fn.nextTemp("wslno0p");
            fn.emit(wslno0p + " = inttoptr i64 " + wslo0 + " to ptr");
            fn.emit("store i64 0, ptr " + fptr + ", align 1");
            fn.emit("store i64 0, ptr " + wsln1p + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wslno0p + ")");
            fn.emitTerminator("ret i1 " + wslnCh);
            fn.startBlock(wslChk11);
            String wslIs11 = fn.nextTemp("wsl11"), wslSame = fn.nextTemp("wsls"), wslOk = fn.nextTemp("wslok");
            fn.emit(wslIs11 + " = icmp eq i32 " + vTag + ", 11");
            fn.emit(wslSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + vTn + ")");
            fn.emit(wslOk + " = and i1 " + wslIs11 + ", " + wslSame);
            fn.emitTerminator("br i1 " + wslOk + ", label %" + wslDo + ", label %" + castErrLbl);
            fn.startBlock(wslDo);
            String wsl1p = fn.nextTemp("wsl1p"), wslo0b = fn.nextTemp("wslo0b"), wslo1b = fn.nextTemp("wslo1b");
            String wsl0c = fn.nextTemp("wsl0c"), wsl1c = fn.nextTemp("wsl1c"), wslCh = fn.nextTemp("wslch");
            fn.emit(wslo0b + " = load i64, ptr " + fptr + ", align 1");
            fn.emit(wsl1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(wslo1b + " = load i64, ptr " + wsl1p + ", align 1");
            fn.emit(wsl0c + " = icmp ne i64 " + wslo0b + ", " + vLo);
            fn.emit(wsl1c + " = icmp ne i64 " + wslo1b + ", " + vHi);
            fn.emit(wslCh + " = or i1 " + wsl0c + ", " + wsl1c);
            String wsln0p = fn.nextTemp("wsln0p"), wslo0p = fn.nextTemp("wslo0p");
            fn.emit(wsln0p + " = inttoptr i64 " + vLo + " to ptr");
            fn.emit(wslo0p + " = inttoptr i64 " + wslo0b + " to ptr");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + wsln0p + ")");
            fn.emit("store i64 " + vLo + ", ptr " + fptr + ", align 1");
            fn.emit("store i64 " + vHi + ", ptr " + wsl1p + ", align 1");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + wslo0p + ")");
            fn.emitTerminator("ret i1 " + wslCh);

            // Composite value (10)
            fn.startBlock(w10);
            String wco10 = fn.nextTemp("wco10"), wcoSame = fn.nextTemp("wcos"), wcoOk = fn.nextTemp("wcook"), wcoDo = fn.nextLabel("wco.do");
            fn.emit(wco10 + " = icmp eq i32 " + vTag + ", 10");
            fn.emit(wcoSame + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + vTn + ")");
            fn.emit(wcoOk + " = and i1 " + wco10 + ", " + wcoSame);
            fn.emitTerminator("br i1 " + wcoOk + ", label %" + wcoDo + ", label %" + castErrLbl);
            fn.startBlock(wcoDo);
            String srcP = fn.nextTemp("srcp"), cmpR = fn.nextTemp("cmpr"), chCo = fn.nextTemp("chco");
            fn.emit(srcP + " = inttoptr i64 " + vLo + " to ptr");
            fn.emit(cmpR + " = call i32 @memcmp(ptr " + fptr + ", ptr " + srcP + ", i64 " + fsz + ")");
            fn.emit(chCo + " = icmp ne i32 " + cmpR + ", 0");
            fn.emit("call ptr @memcpy(ptr " + fptr + ", ptr " + srcP + ", i64 " + fsz + ")");
            fn.emitTerminator("ret i1 " + chCo);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot add new field to static dummy", fn);

            fn.startBlock(castErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Incompatible value type for static dummy field", fn);
            module.addFunction(fn);
        }
    }

    private static void emitStaticFieldWriteInt(
            FunctionBuilder fn, String lbl, String fptr, String intTy,
            String vTag, String vLo, String vHi, String castErrLbl
    ) {
        fn.startBlock(lbl);
        String is1 = fn.nextTemp("is1"), is2 = fn.nextTemp("is2"), ok = fn.nextTemp("ok");
        String doLbl = fn.nextLabel("wi.do");
        fn.emit(is1 + " = icmp eq i32 " + vTag + ", 1");
        fn.emit(is2 + " = icmp eq i32 " + vTag + ", 2");
        fn.emit(ok + " = or i1 " + is1 + ", " + is2);
        fn.emitTerminator("br i1 " + ok + ", label %" + doLbl + ", label %" + castErrLbl);

        fn.startBlock(doLbl);
        String newVal;
        if ("i128".equals(intTy)) {
            newVal = combineLoHiTo128(fn, vLo, vHi, "wi");
        } else if ("i64".equals(intTy)) {
            newVal = vLo;
        } else {
            newVal = fn.nextTemp("witr");
            fn.emit(newVal + " = trunc i64 " + vLo + " to " + intTy);
        }
        String oldVal = fn.nextTemp("wiold"), ch = fn.nextTemp("wich");
        fn.emit(oldVal + " = load " + intTy + ", ptr " + fptr + ", align 1");
        fn.emit(ch + " = icmp ne " + intTy + " " + oldVal + ", " + newVal);
        fn.emit("store " + intTy + " " + newVal + ", ptr " + fptr + ", align 1");
        fn.emitTerminator("ret i1 " + ch);
    }

    private static void emitStaticFieldWriteFloat(
            FunctionBuilder fn, String lbl, String fptr, String flTy, String bitIntTy,
            String vTag, String vLo, String vHi, String castErrLbl
    ) {
        fn.startBlock(lbl);
        String l3 = fn.nextLabel("wf.t3"), l1 = fn.nextLabel("wf.t1"), l2 = fn.nextLabel("wf.t2"), lDone = fn.nextLabel("wf.dn");
        String dSlot = fn.emitEntryAlloca("double", "wfd");
        fn.emitTerminator("switch i32 " + vTag + ", label %" + castErrLbl
                + " [ i32 3, label %" + l3 + " i32 1, label %" + l1 + " i32 2, label %" + l2 + " ]");

        fn.startBlock(l3);
        String d3 = fn.nextTemp("d3");
        fn.emit(d3 + " = bitcast i64 " + vLo + " to double");
        fn.emit("store double " + d3 + ", ptr " + dSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(l1);
        String s128 = combineLoHiTo128(fn, vLo, vHi, "wfs");
        String db1 = fn.nextTemp("db1"), d1 = fn.nextTemp("d1");
        fn.emit(db1 + " = call i64 @" + I128_TO_IEEE_BITS_FN + "(i128 " + s128 + ", i1 true, i32 11, i32 52)");
        fn.emit(d1 + " = bitcast i64 " + db1 + " to double");
        fn.emit("store double " + d1 + ", ptr " + dSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(l2);
        String u128 = combineLoHiTo128(fn, vLo, vHi, "wfu");
        String db2 = fn.nextTemp("db2"), d2 = fn.nextTemp("d2");
        fn.emit(db2 + " = call i64 @" + I128_TO_IEEE_BITS_FN + "(i128 " + u128 + ", i1 false, i32 11, i32 52)");
        fn.emit(d2 + " = bitcast i64 " + db2 + " to double");
        fn.emit("store double " + d2 + ", ptr " + dSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(lDone);
        String d = fn.nextTemp("wd");
        fn.emit(d + " = load double, ptr " + dSlot);
        String targetF = d;
        if ("half".equals(flTy)) {
            int expB = 5;
            int fracB = 10;
            String q = fn.nextTemp("wtq"), b64 = fn.nextTemp("wtb64"), b16 = fn.nextTemp("wtb16");
            targetF = fn.nextTemp("wtf");
            fn.emit(q + " = call fp128 @" + F64_TO_F128_FN + "(double " + d + ")");
            fn.emit(b64 + " = call i64 @" + F128_TO_IEEE_BITS_FN + "(fp128 " + q + ", i32 " + expB + ", i32 " + fracB + ")");
            fn.emit(b16 + " = trunc i64 " + b64 + " to i16");
            fn.emit(targetF + " = bitcast i16 " + b16 + " to " + flTy);
        } else if (!"double".equals(flTy)) {
            targetF = fn.nextTemp("wtf");
            fn.emit(targetF + " = fptrunc double " + d + " to " + flTy);
        }
        String oldF = fn.nextTemp("wof"), oldBits = fn.nextTemp("wob"), newBits = fn.nextTemp("wnb"), ch = fn.nextTemp("wfch");
        fn.emit(oldF + " = load " + flTy + ", ptr " + fptr + ", align 1");
        fn.emit(oldBits + " = bitcast " + flTy + " " + oldF + " to " + bitIntTy);
        fn.emit(newBits + " = bitcast " + flTy + " " + targetF + " to " + bitIntTy);
        fn.emit(ch + " = icmp ne " + bitIntTy + " " + oldBits + ", " + newBits);
        fn.emit("store " + flTy + " " + targetF + ", ptr " + fptr + ", align 1");
        fn.emitTerminator("ret i1 " + ch);
    }

    private static void emitStaticFieldWriteFp128(
            FunctionBuilder fn, String lbl, String fptr,
            String vTag, String vLo, String vHi, String castErrLbl
    ) {
        fn.startBlock(lbl);
        String l4 = fn.nextLabel("wq.t4"), l3 = fn.nextLabel("wq.t3"), l1 = fn.nextLabel("wq.t1"), l2 = fn.nextLabel("wq.t2"), lDone = fn.nextLabel("wq.dn");
        String qSlot = fn.emitEntryAlloca("i128", "wqb");
        fn.emitTerminator("switch i32 " + vTag + ", label %" + castErrLbl
                + " [ i32 4, label %" + l4 + " i32 3, label %" + l3 + " i32 1, label %" + l1 + " i32 2, label %" + l2 + " ]");

        fn.startBlock(l4);
        String q4 = combineLoHiTo128(fn, vLo, vHi, "wq4");
        fn.emit("store i128 " + q4 + ", ptr " + qSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(l3);
        String d3 = fn.nextTemp("wqd3"), q3 = fn.nextTemp("wqq3"), qb3 = fn.nextTemp("wqb3");
        fn.emit(d3 + " = bitcast i64 " + vLo + " to double");
        fn.emit(q3 + " = call fp128 @" + F64_TO_F128_FN + "(double " + d3 + ")");
        fn.emit(qb3 + " = bitcast fp128 " + q3 + " to i128");
        fn.emit("store i128 " + qb3 + ", ptr " + qSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(l1);
        String s128 = combineLoHiTo128(fn, vLo, vHi, "wqs");
        String q1 = fn.nextTemp("wqq1"), qb1 = fn.nextTemp("wqb1");
        fn.emit(q1 + " = call fp128 @" + I128_TO_F128_FN + "(i128 " + s128 + ", i1 true)");
        fn.emit(qb1 + " = bitcast fp128 " + q1 + " to i128");
        fn.emit("store i128 " + qb1 + ", ptr " + qSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(l2);
        String u128 = combineLoHiTo128(fn, vLo, vHi, "wqu");
        String q2 = fn.nextTemp("wqq2"), qb2 = fn.nextTemp("wqb2");
        fn.emit(q2 + " = call fp128 @" + I128_TO_F128_FN + "(i128 " + u128 + ", i1 false)");
        fn.emit(qb2 + " = bitcast fp128 " + q2 + " to i128");
        fn.emit("store i128 " + qb2 + ", ptr " + qSlot);
        fn.emitTerminator("br label %" + lDone);

        fn.startBlock(lDone);
        String nb = fn.nextTemp("wqnb"), oldQ = fn.nextTemp("wqold"), ob = fn.nextTemp("wqob"), ch = fn.nextTemp("wqch"), newQ = fn.nextTemp("wqnew");
        fn.emit(nb + " = load i128, ptr " + qSlot);
        fn.emit(oldQ + " = load fp128, ptr " + fptr + ", align 1");
        fn.emit(ob + " = bitcast fp128 " + oldQ + " to i128");
        fn.emit(ch + " = icmp ne i128 " + ob + ", " + nb);
        fn.emit(newQ + " = bitcast i128 " + nb + " to fp128");
        fn.emit("store fp128 " + newQ + ", ptr " + fptr + ", align 1");
        fn.emitTerminator("ret i1 " + ch);
    }

    private static String combineLoHiTo128(FunctionBuilder fn, String lo, String hi, String hint) {
        String zLo = fn.nextTemp(hint + "l"), zHi = fn.nextTemp(hint + "h"), sh = fn.nextTemp(hint + "s"), r = fn.nextTemp(hint + "w");
        fn.emit(zLo + " = zext i64 " + lo + " to i128");
        fn.emit(zHi + " = zext i64 " + hi + " to i128");
        fn.emit(sh + " = shl i128 " + zHi + ", 64");
        fn.emit(r + " = or i128 " + sh + ", " + zLo);
        return r;
    }

    private static void split128ToSlots(FunctionBuilder fn, String i128Val, String loSlot, String hiSlot) {
        String lo = fn.nextTemp("sl"), hi128 = fn.nextTemp("sh128"), hi = fn.nextTemp("sh");
        fn.emit(lo + " = trunc i128 " + i128Val + " to i64");
        fn.emit(hi128 + " = lshr i128 " + i128Val + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit("store i64 " + lo + ", ptr " + loSlot);
        fn.emit("store i64 " + hi + ", ptr " + hiSlot);
    }

    private static String packDynVal(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi, String typeInfoPtr) {
        return packDynValDynTag(fn, Integer.toString(tag), typeNamePtr, lo, hi, typeInfoPtr);
    }

    private static String packDynValDynTag(FunctionBuilder fn, String tagOperand, String typeNamePtr, String lo, String hi, String typeInfoPtr) {
        String d0 = fn.nextTemp("dv0"), d1 = fn.nextTemp("dv1"), d2 = fn.nextTemp("dv2"), d3 = fn.nextTemp("dv3"), d4 = fn.nextTemp("dv");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " undef, i32 " + tagOperand + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d0 + ", ptr " + typeNamePtr + ", 1");
        fn.emit(d2 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d1 + ", i64 " + lo + ", 2");
        fn.emit(d3 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d2 + ", i64 " + hi + ", 3");
        fn.emit(d4 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d3 + ", ptr " + typeInfoPtr + ", 4");
        return d4;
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
        String lo = fn.nextTemp("lo"), hi128 = fn.nextTemp("hi128"), hi = fn.nextTemp("hi");
        fn.emit(lo + " = trunc i128 " + v128 + " to i64");
        fn.emit(hi128 + " = lshr i128 " + v128 + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, signed ? 1 : 2, tn, lo, hi, "null"));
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
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 3, tn, bits, "0", "null"));
    }

    private static void emitStaticFieldReadFp128(FunctionBuilder fn, String lbl, String fptr, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v"), b = fn.nextTemp("b"), lo = fn.nextTemp("lo"), hi128 = fn.nextTemp("hi128"), hi = fn.nextTemp("hi");
        fn.emit(v + " = load fp128, ptr " + fptr + ", align 1");
        fn.emit(b + " = bitcast fp128 " + v + " to i128");
        fn.emit(lo + " = trunc i128 " + b + " to i64");
        fn.emit(hi128 + " = lshr i128 " + b + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 4, tn, lo, hi, "null"));
    }

    void emitDynValToStrHelper() {
        StringGlobal nul = module.internString("null");
        StringGlobal tru = module.internString("true");
        StringGlobal fls = module.internString("false");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_TO_STR_FN
                        + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v)"
        );
        String tag = fn.nextTemp("tag"), lo = fn.nextTemp("lo"), hi = fn.nextTemp("hi");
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
        String s128 = combineLoHiTo128(fn, lo, hi, "s"), sRes = fn.nextTemp("sres");
        fn.emit(sRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + I128_TO_STR_FN + "(i128 " + s128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sRes);

        fn.startBlock(l2);
        String u128 = combineLoHiTo128(fn, lo, hi, "u"), uRes = fn.nextTemp("ures");
        fn.emit(uRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + U128_TO_STR_FN + "(i128 " + u128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + uRes);

        fn.startBlock(l3);
        String dv = fn.nextTemp("dv"), dRes = fn.nextTemp("dres");
        fn.emit(dv + " = bitcast i64 " + lo + " to double");
        fn.emit(dRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double " + dv + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dRes);

        fn.startBlock(l4);
        String q128 = combineLoHiTo128(fn, lo, hi, "q"), qv = fn.nextTemp("qv"), qRes = fn.nextTemp("qres");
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
        fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + sp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, sp, hi, "ss"));

        fn.startBlock(l8);
        String pp = fn.nextTemp("pp"), pRes = fn.nextTemp("pres");
        fn.emit(pp + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(pRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr " + pp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + pRes);
        module.addFunction(fn);
    }

    /**
     * Searches entries of a dynamic dummy for a unique field matching a 'has' / 'has set' query.
     * Returns the entry index (>= 0) or -1 if no unique match exists.
     */
    void emitDummyHasLookupHelper() {
        StringGlobal objTypeName = module.internString("object");
        StringGlobal dummyTypeName = module.internString("dummy");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + DUMMY_HAS_LOOKUP_FN
                        + "(ptr %d, ptr %queryName, i32 %queryKind, ptr %queryTarget, i32 %needFlags)"
        );
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String totalCntAddr = fn.emitEntryAlloca("i32", "tcnt");
        String totalIdxAddr = fn.emitEntryAlloca("i64", "tidx");
        String exactCntAddr = fn.emitEntryAlloca("i32", "xcnt");
        String exactIdxAddr = fn.emitEntryAlloca("i64", "xidx");

        String isNull = fn.nextTemp("isn");
        String retMiss = fn.nextLabel("dhl.miss");
        String startLbl = fn.nextLabel("dhl.start");
        fn.emit(isNull + " = icmp eq ptr %d, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + retMiss + ", label %" + startLbl);

        fn.startBlock(startLbl);
        String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
        fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
        fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
        fn.emit(entP + " = load ptr, ptr " + entPP);
        fn.emit(len + " = load i64, ptr " + lenP);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i32 0, ptr " + totalCntAddr);
        fn.emit("store i64 -1, ptr " + totalIdxAddr);
        fn.emit("store i32 0, ptr " + exactCntAddr);
        fn.emit("store i64 -1, ptr " + exactIdxAddr);

        String condLbl = fn.nextLabel("dhl.cond");
        String bodyLbl = fn.nextLabel("dhl.body");
        String chkExactLbl = fn.nextLabel("dhl.chkx");
        String chkCovLbl = fn.nextLabel("dhl.cov");
        String qObjLbl = fn.nextLabel("dhl.qobj");
        String qClsLbl = fn.nextLabel("dhl.qcls");
        String qIfLbl = fn.nextLabel("dhl.qif");
        String qDelLbl = fn.nextLabel("dhl.qdel");
        String onExactLbl = fn.nextLabel("dhl.exact");
        String onMatchLbl = fn.nextLabel("dhl.match");
        String stepLbl = fn.nextLabel("dhl.step");
        String finLbl = fn.nextLabel("dhl.fin");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i"), more = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(more + " = icmp ult i64 " + i + ", " + len);
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + finLbl);

        fn.startBlock(bodyLbl);
        String e = fn.nextTemp("e"), vp = fn.nextTemp("vp"), val = fn.nextTemp("val");
        String tag = fn.nextTemp("tag"), tn = fn.nextTemp("tn"), ti = fn.nextTemp("ti");
        String isT0 = fn.nextTemp("ist0");
        fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
        fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
        fn.emit(val + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 0");
        fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 1");
        fn.emit(ti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 4");
        fn.emit(isT0 + " = icmp eq i32 " + tag + ", 0");
        fn.emitTerminator("br i1 " + isT0 + ", label %" + stepLbl + ", label %" + chkExactLbl);

        fn.startBlock(chkExactLbl);
        String isEqName = fn.nextTemp("eqn");
        fn.emit(isEqName + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr %queryName)");
        fn.emitTerminator("br i1 " + isEqName + ", label %" + onExactLbl + ", label %" + chkCovLbl);

        fn.startBlock(chkCovLbl);
        fn.emitTerminator("switch i32 %queryKind, label %" + stepLbl
                + " [ i32 1, label %" + qObjLbl
                + " i32 2, label %" + qClsLbl
                + " i32 3, label %" + qIfLbl
                + " i32 4, label %" + qDelLbl + " ]");

        // queryKind 1: object
        fn.startBlock(qObjLbl);
        String isT8 = fn.nextTemp("t8"), isT9 = fn.nextTemp("t9"), isRefTag = fn.nextTemp("rt");
        String hasTi1 = fn.nextTemp("hti1"), okObj1 = fn.nextTemp("oko1");
        String isObjTn = fn.nextTemp("iotn"), isDumTn = fn.nextTemp("idtn"), okObj2 = fn.nextTemp("oko2"), okObj = fn.nextTemp("oko");
        fn.emit(isT8 + " = icmp eq i32 " + tag + ", 8");
        fn.emit(isT9 + " = icmp eq i32 " + tag + ", 9");
        fn.emit(isRefTag + " = or i1 " + isT8 + ", " + isT9);
        fn.emit(hasTi1 + " = icmp ne ptr " + ti + ", null");
        fn.emit(okObj1 + " = and i1 " + isRefTag + ", " + hasTi1);
        fn.emit(isObjTn + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + objTypeName.globalName() + ")");
        fn.emit(isDumTn + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr " + dummyTypeName.globalName() + ")");
        fn.emit(okObj2 + " = or i1 " + isObjTn + ", " + isDumTn);
        fn.emit(okObj + " = or i1 " + okObj1 + ", " + okObj2);
        fn.emitTerminator("br i1 " + okObj + ", label %" + onMatchLbl + ", label %" + stepLbl);

        // queryKind 2: Class or dummy or static dummy
        fn.startBlock(qClsLbl);
        String cIs8 = fn.nextTemp("c8"), cHasTi = fn.nextTemp("chti"), cPre = fn.nextTemp("cpre");
        String qClsSub = fn.nextLabel("dhl.qclssub");
        fn.emit(cIs8 + " = icmp eq i32 " + tag + ", 8");
        fn.emit(cHasTi + " = icmp ne ptr " + ti + ", null");
        fn.emit(cPre + " = and i1 " + cIs8 + ", " + cHasTi);
        fn.emitTerminator("br i1 " + cPre + ", label %" + qClsSub + ", label %" + stepLbl);

        fn.startBlock(qClsSub);
        String isSub = fn.nextTemp("sub");
        fn.emit(isSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + isSub + ", label %" + onMatchLbl + ", label %" + stepLbl);

        // queryKind 3: Interface
        fn.startBlock(qIfLbl);
        String iIs8 = fn.nextTemp("i8"), iIs9 = fn.nextTemp("i9"), iTagOk = fn.nextTemp("itok");
        String iHasTi = fn.nextTemp("ihti"), iPre = fn.nextTemp("ipre");
        String qIfFind = fn.nextLabel("dhl.qiffind");
        fn.emit(iIs8 + " = icmp eq i32 " + tag + ", 8");
        fn.emit(iIs9 + " = icmp eq i32 " + tag + ", 9");
        fn.emit(iTagOk + " = or i1 " + iIs8 + ", " + iIs9);
        fn.emit(iHasTi + " = icmp ne ptr " + ti + ", null");
        fn.emit(iPre + " = and i1 " + iTagOk + ", " + iHasTi);
        fn.emitTerminator("br i1 " + iPre + ", label %" + qIfFind + ", label %" + stepLbl);

        fn.startBlock(qIfFind);
        String fit = fn.nextTemp("fit"), ifOk = fn.nextTemp("ifok");
        fn.emit(fit + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ti + ", ptr %queryTarget)");
        fn.emit(ifOk + " = icmp ne ptr " + fit + ", null");
        fn.emitTerminator("br i1 " + ifOk + ", label %" + onMatchLbl + ", label %" + stepLbl);

        // queryKind 4: Delegate (raw fn ptr when !needWrite)
        fn.startBlock(qDelLbl);
        String dIs8 = fn.nextTemp("d8"), wrBit = fn.nextTemp("wrb"), noWr = fn.nextTemp("nowr"), dPre = fn.nextTemp("dpre");
        String qDelCmp = fn.nextLabel("dhl.qdelcmp");
        fn.emit(dIs8 + " = icmp eq i32 " + tag + ", 8");
        fn.emit(wrBit + " = and i32 %needFlags, 2");
        fn.emit(noWr + " = icmp eq i32 " + wrBit + ", 0");
        fn.emit(dPre + " = and i1 " + dIs8 + ", " + noWr);
        fn.emitTerminator("br i1 " + dPre + ", label %" + qDelCmp + ", label %" + stepLbl);

        fn.startBlock(qDelCmp);
        String delEq = fn.nextTemp("deq");
        fn.emit(delEq + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tn + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + delEq + ", label %" + onMatchLbl + ", label %" + stepLbl);

        // Exact match
        fn.startBlock(onExactLbl);
        String xc = fn.nextTemp("xc"), nxc = fn.nextTemp("nxc");
        fn.emit(xc + " = load i32, ptr " + exactCntAddr);
        fn.emit(nxc + " = add i32 " + xc + ", 1");
        fn.emit("store i32 " + nxc + ", ptr " + exactCntAddr);
        fn.emit("store i64 " + i + ", ptr " + exactIdxAddr);
        fn.emitTerminator("br label %" + onMatchLbl);

        // Total match
        fn.startBlock(onMatchLbl);
        String tc = fn.nextTemp("tc"), ntc = fn.nextTemp("ntc");
        fn.emit(tc + " = load i32, ptr " + totalCntAddr);
        fn.emit(ntc + " = add i32 " + tc + ", 1");
        fn.emit("store i32 " + ntc + ", ptr " + totalCntAddr);
        fn.emit("store i64 " + i + ", ptr " + totalIdxAddr);
        fn.emitTerminator("br label %" + stepLbl);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(finLbl);
        String ftc = fn.nextTemp("ftc"), tc1 = fn.nextTemp("tc1");
        String retTot = fn.nextLabel("dhl.rtot"), chkEx = fn.nextLabel("dhl.chex"), retEx = fn.nextLabel("dhl.rex");
        fn.emit(ftc + " = load i32, ptr " + totalCntAddr);
        fn.emit(tc1 + " = icmp eq i32 " + ftc + ", 1");
        fn.emitTerminator("br i1 " + tc1 + ", label %" + retTot + ", label %" + chkEx);

        fn.startBlock(retTot);
        String tidx = fn.nextTemp("tidx");
        fn.emit(tidx + " = load i64, ptr " + totalIdxAddr);
        fn.emitTerminator("ret i64 " + tidx);

        fn.startBlock(chkEx);
        String fxc = fn.nextTemp("fxc"), xc1 = fn.nextTemp("xc1");
        fn.emit(fxc + " = load i32, ptr " + exactCntAddr);
        fn.emit(xc1 + " = icmp eq i32 " + fxc + ", 1");
        fn.emitTerminator("br i1 " + xc1 + ", label %" + retEx + ", label %" + retMiss);

        fn.startBlock(retEx);
        String xidx = fn.nextTemp("xidx");
        fn.emit(xidx + " = load i64, ptr " + exactIdxAddr);
        fn.emitTerminator("ret i64 " + xidx);

        fn.startBlock(retMiss);
        fn.emitTerminator("ret i64 -1");
        module.addFunction(fn);
    }

    private static String emitMix64Helper(FunctionBuilder fn, String i64Val) {
        String s1 = fn.nextTemp("mx"), x1 = fn.nextTemp("mx"), m1 = fn.nextTemp("mx"), s2 = fn.nextTemp("mx"), x2 = fn.nextTemp("mx");
        fn.emit(s1 + " = lshr i64 " + i64Val + ", 30");
        fn.emit(x1 + " = xor i64 " + i64Val + ", " + s1);
        fn.emit(m1 + " = mul i64 " + x1 + ", " + 0xbf58476d1ce4e5b9L);
        fn.emit(s2 + " = lshr i64 " + m1 + ", 27");
        fn.emit(x2 + " = xor i64 " + m1 + ", " + s2);
        return x2;
    }

    /**
     * Cycle-safe structural equality for static and dynamic dummies:
     * - Static dummy == Static dummy: requires identical TypeInfo, then compares all fields recursively.
     * - Dynamic dummy == Dynamic dummy: requires same field count, then compares all (name, value) pairs regardless of order.
     * - Static dummy == Dynamic dummy: always false (different TypeInfo).
     */
    void emitDummyEqualsHelpers() {
        runtime.declareMemcmp();

        // 1. __mar_dyn_val_eq_rec(dyn_val %a, dyn_val %b, ptr %visA, ptr %visB, i64 %depth) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DYN_VAL_EQ_REC_FN
                            + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE
                            + " %b, ptr %visA, ptr %visB, i64 %depth)"
            );
            String tagA = fn.nextTemp("ta"), tnA = fn.nextTemp("tna"), loA = fn.nextTemp("loa"), hiA = fn.nextTemp("hia"), tiA = fn.nextTemp("tia");
            String tagB = fn.nextTemp("tb"), tnB = fn.nextTemp("tnb"), loB = fn.nextTemp("lob"), hiB = fn.nextTemp("hib"), tiB = fn.nextTemp("tib");
            fn.emit(tagA + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, 0");
            fn.emit(tnA + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, 1");
            fn.emit(loA + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, 2");
            fn.emit(hiA + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, 3");
            fn.emit(tiA + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %a, 4");
            fn.emit(tagB + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %b, 0");
            fn.emit(tnB + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %b, 1");
            fn.emit(loB + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %b, 2");
            fn.emit(hiB + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %b, 3");
            fn.emit(tiB + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %b, 4");

            String sameTag = fn.nextTemp("stag");
            String sameTagLbl = fn.nextLabel("dve.same");
            String diffTagLbl = fn.nextLabel("dve.diff");
            String retTrue = fn.nextLabel("dve.true");
            String retFalse = fn.nextLabel("dve.false");
            fn.emit(sameTag + " = icmp eq i32 " + tagA + ", " + tagB);
            fn.emitTerminator("br i1 " + sameTag + ", label %" + sameTagLbl + ", label %" + diffTagLbl);

            // Different tags: only signed(1) vs unsigned(2) int can be equal
            fn.startBlock(diffTagLbl);
            String a1 = fn.nextTemp("a1"), b2 = fn.nextTemp("b2"), ab12 = fn.nextTemp("ab12");
            String a2 = fn.nextTemp("a2"), b1 = fn.nextTemp("b1"), ab21 = fn.nextTemp("ab21");
            String mixIntLbl = fn.nextLabel("dve.mixi");
            String mixAny = fn.nextTemp("mixany");
            fn.emit(a1 + " = icmp eq i32 " + tagA + ", 1");
            fn.emit(b2 + " = icmp eq i32 " + tagB + ", 2");
            fn.emit(ab12 + " = and i1 " + a1 + ", " + b2);
            fn.emit(a2 + " = icmp eq i32 " + tagA + ", 2");
            fn.emit(b1 + " = icmp eq i32 " + tagB + ", 1");
            fn.emit(ab21 + " = and i1 " + a2 + ", " + b1);
            fn.emit(mixAny + " = or i1 " + ab12 + ", " + ab21);
            fn.emitTerminator("br i1 " + mixAny + ", label %" + mixIntLbl + ", label %" + retFalse);

            fn.startBlock(mixIntLbl);
            String signedHi = fn.nextTemp("shi"), isNeg = fn.nextTemp("isneg");
            String eqL = fn.nextTemp("meql"), eqH = fn.nextTemp("meqh"), eqLH = fn.nextTemp("meqlh"), okMix = fn.nextTemp("mok"), notNeg = fn.nextTemp("nneg");
            fn.emit(signedHi + " = select i1 " + ab12 + ", i64 " + hiA + ", i64 " + hiB);
            fn.emit(isNeg + " = icmp slt i64 " + signedHi + ", 0");
            fn.emit(notNeg + " = xor i1 " + isNeg + ", true");
            fn.emit(eqL + " = icmp eq i64 " + loA + ", " + loB);
            fn.emit(eqH + " = icmp eq i64 " + hiA + ", " + hiB);
            fn.emit(eqLH + " = and i1 " + eqL + ", " + eqH);
            fn.emit(okMix + " = and i1 " + notNeg + ", " + eqLH);
            fn.emitTerminator("ret i1 " + okMix);

            // Same tag switch
            fn.startBlock(sameTagLbl);
            String l12 = fn.nextLabel("dve.12"), l3 = fn.nextLabel("dve.3"), l4 = fn.nextLabel("dve.4");
            String l56 = fn.nextLabel("dve.56"), l7 = fn.nextLabel("dve.7"), l8 = fn.nextLabel("dve.8");
            String l9 = fn.nextLabel("dve.9"), l10 = fn.nextLabel("dve.10");
            fn.emitTerminator("switch i32 " + tagA + ", label %" + retFalse + " [ "
                    + "i32 0, label %" + retTrue + " i32 1, label %" + l12 + " i32 2, label %" + l12
                    + " i32 3, label %" + l3 + " i32 4, label %" + l4 + " i32 5, label %" + l56
                    + " i32 6, label %" + l56 + " i32 7, label %" + l7 + " i32 8, label %" + l8
                    + " i32 9, label %" + l9 + " i32 10, label %" + l10 + " i32 11, label %" + l9 + " ]");

            fn.startBlock(l12);
            String iEl = fn.nextTemp("iel"), iEh = fn.nextTemp("ieh"), iEq = fn.nextTemp("ieq");
            fn.emit(iEl + " = icmp eq i64 " + loA + ", " + loB);
            fn.emit(iEh + " = icmp eq i64 " + hiA + ", " + hiB);
            fn.emit(iEq + " = and i1 " + iEl + ", " + iEh);
            fn.emitTerminator("ret i1 " + iEq);

            fn.startBlock(l3);
            String da = fn.nextTemp("da"), db = fn.nextTemp("db"), dEq = fn.nextTemp("deq");
            fn.emit(da + " = bitcast i64 " + loA + " to double");
            fn.emit(db + " = bitcast i64 " + loB + " to double");
            fn.emit(dEq + " = fcmp oeq double " + da + ", " + db);
            fn.emitTerminator("ret i1 " + dEq);

            fn.startBlock(l4);
            String qa128 = combineLoHiTo128(fn, loA, hiA, "qa"), qb128 = combineLoHiTo128(fn, loB, hiB, "qb");
            String qa = fn.nextTemp("qva"), qb = fn.nextTemp("qvb"), qOrd = fn.nextTemp("qord"), qEq = fn.nextTemp("qeq");
            fn.emit(qa + " = bitcast i128 " + qa128 + " to fp128");
            fn.emit(qb + " = bitcast i128 " + qb128 + " to fp128");
            fn.emit(qOrd + " = call i32 @" + F128_CMP_FN + "(fp128 " + qa + ", fp128 " + qb + ")");
            fn.emit(qEq + " = icmp eq i32 " + qOrd + ", 0");
            fn.emitTerminator("ret i1 " + qEq);

            fn.startBlock(l56);
            String bcEq = fn.nextTemp("bceq");
            fn.emit(bcEq + " = icmp eq i64 " + loA + ", " + loB);
            fn.emitTerminator("ret i1 " + bcEq);

            fn.startBlock(l7);
            String spa = fn.nextTemp("spa"), spb = fn.nextTemp("spb"), sEq = fn.nextTemp("seq");
            fn.emit(spa + " = inttoptr i64 " + loA + " to ptr");
            fn.emit(spb + " = inttoptr i64 " + loB + " to ptr");
            String strA = packSlice(fn, spa, hiA, "sa"), strB = packSlice(fn, spb, hiB, "sb");
            fn.emit(sEq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strA
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strB + ")");
            fn.emitTerminator("ret i1 " + sEq);

            fn.startBlock(l8);
            String pSame = fn.nextTemp("psame"), pChkNonNull = fn.nextLabel("dve.pnn"), pChkDum = fn.nextLabel("dve.pdum"), pRecDum = fn.nextLabel("dve.prec");
            fn.emit(pSame + " = icmp eq i64 " + loA + ", " + loB);
            fn.emitTerminator("br i1 " + pSame + ", label %" + retTrue + ", label %" + pChkNonNull);

            fn.startBlock(pChkNonNull);
            String aNz = fn.nextTemp("anz"), bNz = fn.nextTemp("bnz"), tiANn = fn.nextTemp("tiann"), tiBNn = fn.nextTemp("tibnn");
            String pOk1 = fn.nextTemp("pok1"), pOk2 = fn.nextTemp("pok2"), pOk = fn.nextTemp("pok");
            fn.emit(aNz + " = icmp ne i64 " + loA + ", 0");
            fn.emit(bNz + " = icmp ne i64 " + loB + ", 0");
            fn.emit(tiANn + " = icmp ne ptr " + tiA + ", null");
            fn.emit(tiBNn + " = icmp ne ptr " + tiB + ", null");
            fn.emit(pOk1 + " = and i1 " + aNz + ", " + bNz);
            fn.emit(pOk2 + " = and i1 " + tiANn + ", " + tiBNn);
            fn.emit(pOk + " = and i1 " + pOk1 + ", " + pOk2);
            fn.emitTerminator("br i1 " + pOk + ", label %" + pChkDum + ", label %" + retFalse);

            fn.startBlock(pChkDum);
            String aDum = fn.nextTemp("adum"), bDum = fn.nextTemp("bdum"), bothDum = fn.nextTemp("bothd");
            fn.emit(aDum + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + tiA + ", ptr @" + DUMMY_TYPEINFO_GLOBAL + ")");
            fn.emit(bDum + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + tiB + ", ptr @" + DUMMY_TYPEINFO_GLOBAL + ")");
            fn.emit(bothDum + " = and i1 " + aDum + ", " + bDum);
            fn.emitTerminator("br i1 " + bothDum + ", label %" + pRecDum + ", label %" + retFalse);

            fn.startBlock(pRecDum);
            String pa = fn.nextTemp("pa"), pb = fn.nextTemp("pb"), rEq = fn.nextTemp("req");
            fn.emit(pa + " = inttoptr i64 " + loA + " to ptr");
            fn.emit(pb + " = inttoptr i64 " + loB + " to ptr");
            fn.emit(rEq + " = call i1 @" + DUMMY_EQUALS_REC_FN + "(ptr " + pa + ", ptr " + pb + ", ptr %visA, ptr %visB, i64 %depth)");
            fn.emitTerminator("ret i1 " + rEq);

            fn.startBlock(l9);
            String fEl = fn.nextTemp("fel"), fEh = fn.nextTemp("feh"), fEq = fn.nextTemp("feq");
            fn.emit(fEl + " = icmp eq i64 " + loA + ", " + loB);
            fn.emit(fEh + " = icmp eq i64 " + hiA + ", " + hiB);
            fn.emit(fEq + " = and i1 " + fEl + ", " + fEh);
            fn.emitTerminator("ret i1 " + fEq);

            fn.startBlock(l10);
            String cSzEq = fn.nextTemp("cszeq"), cTnEq = fn.nextTemp("ctneq"), cPre = fn.nextTemp("cpre");
            String cMemLbl = fn.nextLabel("dve.cmem");
            fn.emit(cSzEq + " = icmp eq i64 " + hiA + ", " + hiB);
            fn.emit(cTnEq + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tnA + ", ptr " + tnB + ")");
            fn.emit(cPre + " = and i1 " + cSzEq + ", " + cTnEq);
            fn.emitTerminator("br i1 " + cPre + ", label %" + cMemLbl + ", label %" + retFalse);

            fn.startBlock(cMemLbl);
            String cpa = fn.nextTemp("cpa"), cpb = fn.nextTemp("cpb"), mc = fn.nextTemp("mc"), mc0 = fn.nextTemp("mc0");
            fn.emit(cpa + " = inttoptr i64 " + loA + " to ptr");
            fn.emit(cpb + " = inttoptr i64 " + loB + " to ptr");
            fn.emit(mc + " = call i32 @memcmp(ptr " + cpa + ", ptr " + cpb + ", i64 " + hiA + ")");
            fn.emit(mc0 + " = icmp eq i32 " + mc + ", 0");
            fn.emitTerminator("ret i1 " + mc0);

            fn.startBlock(retTrue);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(retFalse);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 2. __mar_dummy_equals_rec(ptr %a, ptr %b, ptr %visA, ptr %visB, i64 %depth) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_EQUALS_REC_FN + "(ptr %a, ptr %b, ptr %visA, ptr %visB, i64 %depth)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String samePtr = fn.nextTemp("sp");
            String retTrue = fn.nextLabel("deq.true");
            String retFalse = fn.nextLabel("deq.false");
            String chkNull = fn.nextLabel("deq.null");
            String chkDepth = fn.nextLabel("deq.depth");
            String cycCond = fn.nextLabel("deq.cc");
            String cycBody = fn.nextLabel("deq.cb");
            String cycStep = fn.nextLabel("deq.cs");
            String chkTi = fn.nextLabel("deq.ti");
            String pushLbl = fn.nextLabel("deq.push");
            String stLbl = fn.nextLabel("deq.st");
            String stCond = fn.nextLabel("deq.stc");
            String stBody = fn.nextLabel("deq.stb");
            String stStep = fn.nextLabel("deq.sts");
            String dynLbl = fn.nextLabel("deq.dyn");
            String dynCond = fn.nextLabel("deq.dc");
            String dynBody = fn.nextLabel("deq.db");
            String dynCmp = fn.nextLabel("deq.dcmp");
            String dynStep = fn.nextLabel("deq.ds");

            fn.emit(samePtr + " = icmp eq ptr %a, %b");
            fn.emitTerminator("br i1 " + samePtr + ", label %" + retTrue + ", label %" + chkNull);

            fn.startBlock(chkNull);
            String an = fn.nextTemp("an"), bn = fn.nextTemp("bn"), anyN = fn.nextTemp("anyn");
            fn.emit(an + " = icmp eq ptr %a, null");
            fn.emit(bn + " = icmp eq ptr %b, null");
            fn.emit(anyN + " = or i1 " + an + ", " + bn);
            fn.emitTerminator("br i1 " + anyN + ", label %" + retFalse + ", label %" + chkDepth);

            fn.startBlock(chkDepth);
            String tooDeep = fn.nextTemp("deep");
            fn.emit(tooDeep + " = icmp uge i64 %depth, 64");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br i1 " + tooDeep + ", label %" + retTrue + ", label %" + cycCond);

            fn.startBlock(cycCond);
            String ci = fn.nextTemp("ci"), cMore = fn.nextTemp("cmore");
            fn.emit(ci + " = load i64, ptr " + idxAddr);
            fn.emit(cMore + " = icmp ult i64 " + ci + ", %depth");
            fn.emitTerminator("br i1 " + cMore + ", label %" + cycBody + ", label %" + chkTi);

            fn.startBlock(cycBody);
            String vap = fn.nextTemp("vap"), vbp = fn.nextTemp("vbp"), va = fn.nextTemp("va"), vb = fn.nextTemp("vb");
            String ea = fn.nextTemp("ea"), eb = fn.nextTemp("eb"), hit = fn.nextTemp("hit");
            fn.emit(vap + " = getelementptr ptr, ptr %visA, i64 " + ci);
            fn.emit(vbp + " = getelementptr ptr, ptr %visB, i64 " + ci);
            fn.emit(va + " = load ptr, ptr " + vap);
            fn.emit(vb + " = load ptr, ptr " + vbp);
            fn.emit(ea + " = icmp eq ptr " + va + ", %a");
            fn.emit(eb + " = icmp eq ptr " + vb + ", %b");
            fn.emit(hit + " = and i1 " + ea + ", " + eb);
            fn.emitTerminator("br i1 " + hit + ", label %" + retTrue + ", label %" + cycStep);

            fn.startBlock(cycStep);
            String cni = fn.nextTemp("cni");
            fn.emit(cni + " = add i64 " + ci + ", 1");
            fn.emit("store i64 " + cni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + cycCond);

            fn.startBlock(chkTi);
            String vta = fn.nextTemp("vta"), tia = fn.nextTemp("tia"), vtb = fn.nextTemp("vtb"), tib = fn.nextTemp("tib"), tiEq = fn.nextTemp("tieq");
            fn.emit(vta + " = load ptr, ptr %a");
            fn.emit(tia + " = load ptr, ptr " + vta);
            fn.emit(vtb + " = load ptr, ptr %b");
            fn.emit(tib + " = load ptr, ptr " + vtb);
            fn.emit(tiEq + " = icmp eq ptr " + tia + ", " + tib);
            fn.emitTerminator("br i1 " + tiEq + ", label %" + pushLbl + ", label %" + retFalse);

            fn.startBlock(pushLbl);
            String pva = fn.nextTemp("pva"), pvb = fn.nextTemp("pvb"), nextDepth = fn.nextTemp("ndepth");
            String descPtr = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(pva + " = getelementptr ptr, ptr %visA, i64 %depth");
            fn.emit(pvb + " = getelementptr ptr, ptr %visB, i64 %depth");
            fn.emit("store ptr %a, ptr " + pva);
            fn.emit("store ptr %b, ptr " + pvb);
            fn.emit(nextDepth + " = add i64 %depth, 1");
            fn.emit(descPtr + " = getelementptr ptr, ptr " + vta + ", i64 1");
            fn.emit(desc + " = load ptr, ptr " + descPtr);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + stLbl + ", label %" + dynLbl);

            // Both same static dummy type
            fn.startBlock(stLbl);
            String scp = fn.nextTemp("scp"), sap = fn.nextTemp("sap"), scnt = fn.nextTemp("scnt"), sarr = fn.nextTemp("sarr");
            fn.emit(scp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(sap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 1");
            fn.emit(scnt + " = load i64, ptr " + scp);
            fn.emit(sarr + " = load ptr, ptr " + sap);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            fn.startBlock(stCond);
            String si = fn.nextTemp("si"), smore = fn.nextTemp("smore");
            fn.emit(si + " = load i64, ptr " + idxAddr);
            fn.emit(smore + " = icmp ult i64 " + si + ", " + scnt);
            fn.emitTerminator("br i1 " + smore + ", label %" + stBody + ", label %" + retTrue);

            fn.startBlock(stBody);
            String sep = fn.nextTemp("sep"), snp = fn.nextTemp("snp"), snv = fn.nextTemp("snv");
            String sva = fn.nextTemp("sva"), svb = fn.nextTemp("svb"), sEq = fn.nextTemp("seq");
            fn.emit(sep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sarr + ", i64 " + si);
            fn.emit(snp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 0");
            fn.emit(snv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + snp);
            fn.emit(sva + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            fn.emit(svb + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr %b, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            fn.emit(sEq + " = call i1 @" + DYN_VAL_EQ_REC_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sva
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + svb + ", ptr %visA, ptr %visB, i64 " + nextDepth + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sva + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + svb + ")");
            fn.emitTerminator("br i1 " + sEq + ", label %" + stStep + ", label %" + retFalse);

            fn.startBlock(stStep);
            String sni = fn.nextTemp("sni");
            fn.emit(sni + " = add i64 " + si + ", 1");
            fn.emit("store i64 " + sni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            // Both dynamic dummies
            fn.startBlock(dynLbl);
            String aepP = fn.nextTemp("aepp"), alpP = fn.nextTemp("alpp"), blpP = fn.nextTemp("blpp");
            String aep = fn.nextTemp("aep"), alen = fn.nextTemp("alen"), blen = fn.nextTemp("blen"), lenEq = fn.nextTemp("leq");
            fn.emit(aepP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %a, i32 0, i32 1");
            fn.emit(alpP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %a, i32 0, i32 2");
            fn.emit(blpP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %b, i32 0, i32 2");
            fn.emit(aep + " = load ptr, ptr " + aepP);
            fn.emit(alen + " = load i64, ptr " + alpP);
            fn.emit(blen + " = load i64, ptr " + blpP);
            fn.emit(lenEq + " = icmp eq i64 " + alen + ", " + blen);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br i1 " + lenEq + ", label %" + dynCond + ", label %" + retFalse);

            fn.startBlock(dynCond);
            String di = fn.nextTemp("di"), dmore = fn.nextTemp("dmore");
            fn.emit(di + " = load i64, ptr " + idxAddr);
            fn.emit(dmore + " = icmp ult i64 " + di + ", " + alen);
            fn.emitTerminator("br i1 " + dmore + ", label %" + dynBody + ", label %" + retTrue);

            fn.startBlock(dynBody);
            String de = fn.nextTemp("de"), dkp = fn.nextTemp("dkp"), dvp = fn.nextTemp("dvp");
            String dkv = fn.nextTemp("dkv"), dva = fn.nextTemp("dva"), bHas = fn.nextTemp("bhas");
            fn.emit(de + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + aep + ", i64 " + di);
            fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 0");
            fn.emit(dvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 1");
            fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
            fn.emit(dva + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + dvp);
            fn.emit(bHas + " = call i1 @" + DUMMY_HAS_FN + "(ptr %b, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv + ")");
            fn.emitTerminator("br i1 " + bHas + ", label %" + dynCmp + ", label %" + retFalse);

            fn.startBlock(dynCmp);
            String dvb = fn.nextTemp("dvb"), dEq = fn.nextTemp("deq");
            fn.emit(dvb + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                    + "(ptr %b, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv + ")");
            fn.emit(dEq + " = call i1 @" + DYN_VAL_EQ_REC_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dva
                    + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvb + ", ptr %visA, ptr %visB, i64 " + nextDepth + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvb + ")");
            fn.emitTerminator("br i1 " + dEq + ", label %" + dynStep + ", label %" + retFalse);

            fn.startBlock(dynStep);
            String dni = fn.nextTemp("dni");
            fn.emit(dni + " = add i64 " + di + ", 1");
            fn.emit("store i64 " + dni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + dynCond);

            fn.startBlock(retTrue);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(retFalse);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 3. __mar_dummy_equals(ptr %a, ptr %b) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i1 @" + DUMMY_EQUALS_FN + "(ptr %a, ptr %b)");
            String visA = fn.emitEntryAlloca("[64 x ptr]", "visa");
            String visB = fn.emitEntryAlloca("[64 x ptr]", "visb");
            String res = fn.nextTemp("res");
            fn.emit(res + " = call i1 @" + DUMMY_EQUALS_REC_FN + "(ptr %a, ptr %b, ptr " + visA + ", ptr " + visB + ", i64 0)");
            fn.emitTerminator("ret i1 " + res);
            module.addFunction(fn);
        }
    }

    /**
     * Cycle-safe structural hashCode consistent with __mar_dummy_equals:
     * - Static dummy: seeded with TypeInfo hash and combined sequentially across fields.
     * - Dynamic dummy: order-independent sum of (strHash(key) ^ valHash(val)).
     */
    void emitDummyHashHelpers() {
        // 1. __mar_dyn_val_hash_rec(dyn_val %v, ptr %vis, i64 %depth) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i64 @" + DYN_VAL_HASH_REC_FN
                            + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, ptr %vis, i64 %depth)"
            );
            String tag = fn.nextTemp("tag"), lo = fn.nextTemp("lo"), hi = fn.nextTemp("hi"), ti = fn.nextTemp("ti");
            fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 0");
            fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 2");
            fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 3");
            fn.emit(ti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 4");

            String l0 = fn.nextLabel("dvh.0"), l12 = fn.nextLabel("dvh.12"), l3 = fn.nextLabel("dvh.3");
            String l4 = fn.nextLabel("dvh.4"), l5 = fn.nextLabel("dvh.5"), l6 = fn.nextLabel("dvh.6");
            String l7 = fn.nextLabel("dvh.7"), l8 = fn.nextLabel("dvh.8"), l9 = fn.nextLabel("dvh.9"), l10 = fn.nextLabel("dvh.10");
            fn.emitTerminator("switch i32 " + tag + ", label %" + l0 + " [ "
                    + "i32 1, label %" + l12 + " i32 2, label %" + l12 + " i32 3, label %" + l3
                    + " i32 4, label %" + l4 + " i32 5, label %" + l5 + " i32 6, label %" + l6
                    + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " i32 9, label %" + l9 + " i32 10, label %" + l10 + " i32 11, label %" + l9 + " ]");

            fn.startBlock(l0);
            fn.emitTerminator("ret i64 0");

            fn.startBlock(l12);
            String ix = fn.nextTemp("ix");
            fn.emit(ix + " = xor i64 " + lo + ", " + hi);
            fn.emitTerminator("ret i64 " + emitMix64Helper(fn, ix));

            fn.startBlock(l3);
            String dAbs = fn.nextTemp("dabs"), dIsZ = fn.nextTemp("disz"), dCan = fn.nextTemp("dcan");
            fn.emit(dAbs + " = and i64 " + lo + ", 9223372036854775807");
            fn.emit(dIsZ + " = icmp eq i64 " + dAbs + ", 0");
            fn.emit(dCan + " = select i1 " + dIsZ + ", i64 0, i64 " + lo);
            fn.emitTerminator("ret i64 " + emitMix64Helper(fn, dCan));

            fn.startBlock(l4);
            String qAbs = fn.nextTemp("qabs"), qH0 = fn.nextTemp("qh0"), qL0 = fn.nextTemp("ql0"), qIsZ = fn.nextTemp("qisz");
            String qx = fn.nextTemp("qx"), qCan = fn.nextTemp("qcan");
            fn.emit(qAbs + " = and i64 " + hi + ", 9223372036854775807");
            fn.emit(qH0 + " = icmp eq i64 " + qAbs + ", 0");
            fn.emit(qL0 + " = icmp eq i64 " + lo + ", 0");
            fn.emit(qIsZ + " = and i1 " + qH0 + ", " + qL0);
            fn.emit(qx + " = xor i64 " + lo + ", " + hi);
            fn.emit(qCan + " = select i1 " + qIsZ + ", i64 0, i64 " + qx);
            fn.emitTerminator("ret i64 " + emitMix64Helper(fn, qCan));

            fn.startBlock(l5);
            String bNz = fn.nextTemp("bnz"), bRes = fn.nextTemp("bres");
            fn.emit(bNz + " = icmp ne i64 " + lo + ", 0");
            fn.emit(bRes + " = select i1 " + bNz + ", i64 1231, i64 1237");
            fn.emitTerminator("ret i64 " + bRes);

            fn.startBlock(l6);
            fn.emitTerminator("ret i64 " + emitMix64Helper(fn, lo));

            fn.startBlock(l7);
            String sp = fn.nextTemp("sp"), sh = fn.nextTemp("sh");
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(sh + " = call i64 @" + STR_HASH_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, sp, hi, "ss") + ")");
            fn.emitTerminator("ret i64 " + sh);

            fn.startBlock(l8);
            String pIs0 = fn.nextTemp("p0"), pChkDum = fn.nextLabel("dvh.pd"), pRec = fn.nextLabel("dvh.pr"), pRaw = fn.nextLabel("dvh.praw");
            String tiNn = fn.nextTemp("tinn"), pPre = fn.nextTemp("ppre");
            fn.emit(pIs0 + " = icmp eq i64 " + lo + ", 0");
            fn.emitTerminator("br i1 " + pIs0 + ", label %" + l0 + ", label %" + pChkDum);

            fn.startBlock(pChkDum);
            fn.emit(tiNn + " = icmp ne ptr " + ti + ", null");
            String pSubLbl = fn.nextLabel("dvh.psub");
            fn.emitTerminator("br i1 " + tiNn + ", label %" + pSubLbl + ", label %" + pRaw);

            fn.startBlock(pSubLbl);
            fn.emit(pPre + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr @" + DUMMY_TYPEINFO_GLOBAL + ")");
            fn.emitTerminator("br i1 " + pPre + ", label %" + pRec + ", label %" + pRaw);

            fn.startBlock(pRec);
            String dp = fn.nextTemp("dp"), dh = fn.nextTemp("dh");
            fn.emit(dp + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(dh + " = call i64 @" + DUMMY_HASH_REC_FN + "(ptr " + dp + ", ptr %vis, i64 %depth)");
            fn.emitTerminator("ret i64 " + dh);

            fn.startBlock(pRaw);
            fn.emitTerminator("ret i64 " + emitMix64Helper(fn, lo));

            fn.startBlock(l9);
            String fx = fn.nextTemp("fx");
            fn.emit(fx + " = xor i64 " + emitMix64Helper(fn, lo) + ", " + emitMix64Helper(fn, hi));
            fn.emitTerminator("ret i64 " + fx);

            fn.startBlock(l10);
            String cp = fn.nextTemp("cp"), ch = fn.nextTemp("ch");
            fn.emit(cp + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(ch + " = call i64 @" + BYTES_HASH_FN + "(ptr " + cp + ", i64 " + hi + ")");
            fn.emitTerminator("ret i64 " + ch);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_hash_rec(ptr %d, ptr %vis, i64 %depth) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i64 @" + DUMMY_HASH_REC_FN + "(ptr %d, ptr %vis, i64 %depth)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String accAddr = fn.emitEntryAlloca("i64", "acc");
            String isNull = fn.nextTemp("isn");
            String retZero = fn.nextLabel("dh.z");
            String chkDepth = fn.nextLabel("dh.dp");
            String retCycle = fn.nextLabel("dh.cyc");
            String cycCond = fn.nextLabel("dh.cc");
            String cycBody = fn.nextLabel("dh.cb");
            String cycStep = fn.nextLabel("dh.cs");
            String pushLbl = fn.nextLabel("dh.push");
            String stLbl = fn.nextLabel("dh.st");
            String stCond = fn.nextLabel("dh.stc");
            String stBody = fn.nextLabel("dh.stb");
            String dynLbl = fn.nextLabel("dh.dyn");
            String dynCond = fn.nextLabel("dh.dc");
            String dynBody = fn.nextLabel("dh.db");
            String retAcc = fn.nextLabel("dh.ret");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retZero + ", label %" + chkDepth);

            fn.startBlock(chkDepth);
            String tooDeep = fn.nextTemp("deep");
            fn.emit(tooDeep + " = icmp uge i64 %depth, 64");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br i1 " + tooDeep + ", label %" + retCycle + ", label %" + cycCond);

            fn.startBlock(cycCond);
            String ci = fn.nextTemp("ci"), cMore = fn.nextTemp("cm");
            fn.emit(ci + " = load i64, ptr " + idxAddr);
            fn.emit(cMore + " = icmp ult i64 " + ci + ", %depth");
            fn.emitTerminator("br i1 " + cMore + ", label %" + cycBody + ", label %" + pushLbl);

            fn.startBlock(cycBody);
            String vp = fn.nextTemp("vp"), vv = fn.nextTemp("vv"), hit = fn.nextTemp("hit");
            fn.emit(vp + " = getelementptr ptr, ptr %vis, i64 " + ci);
            fn.emit(vv + " = load ptr, ptr " + vp);
            fn.emit(hit + " = icmp eq ptr " + vv + ", %d");
            fn.emitTerminator("br i1 " + hit + ", label %" + retCycle + ", label %" + cycStep);

            fn.startBlock(cycStep);
            String cni = fn.nextTemp("cni");
            fn.emit(cni + " = add i64 " + ci + ", 1");
            fn.emit("store i64 " + cni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + cycCond);

            fn.startBlock(pushLbl);
            String pslot = fn.nextTemp("pslot"), nextDepth = fn.nextTemp("nd");
            String vt = fn.nextTemp("vt"), ti = fn.nextTemp("ti"), dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(pslot + " = getelementptr ptr, ptr %vis, i64 %depth");
            fn.emit("store ptr %d, ptr " + pslot);
            fn.emit(nextDepth + " = add i64 %depth, 1");
            fn.emit(vt + " = load ptr, ptr %d");
            fn.emit(ti + " = load ptr, ptr " + vt);
            fn.emit(dp + " = getelementptr ptr, ptr " + vt + ", i64 1");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + stLbl + ", label %" + dynLbl);

            // Static dummy hash
            fn.startBlock(stLbl);
            String tiInt = fn.nextTemp("tii"), scp = fn.nextTemp("scp"), sap = fn.nextTemp("sap"), scnt = fn.nextTemp("scnt"), sarr = fn.nextTemp("sarr");
            fn.emit(tiInt + " = ptrtoint ptr " + ti + " to i64");
            fn.emit("store i64 " + emitMix64Helper(fn, tiInt) + ", ptr " + accAddr);
            fn.emit(scp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(sap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 1");
            fn.emit(scnt + " = load i64, ptr " + scp);
            fn.emit(sarr + " = load ptr, ptr " + sap);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            fn.startBlock(stCond);
            String si = fn.nextTemp("si"), smore = fn.nextTemp("sm");
            fn.emit(si + " = load i64, ptr " + idxAddr);
            fn.emit(smore + " = icmp ult i64 " + si + ", " + scnt);
            fn.emitTerminator("br i1 " + smore + ", label %" + stBody + ", label %" + retAcc);

            fn.startBlock(stBody);
            String sep = fn.nextTemp("sep"), snp = fn.nextTemp("snp"), snv = fn.nextTemp("snv"), sdv = fn.nextTemp("sdv");
            String svh = fn.nextTemp("svh"), sAcc = fn.nextTemp("sacc"), sMul = fn.nextTemp("smul"), sAdd = fn.nextTemp("sadd"), sni = fn.nextTemp("sni");
            fn.emit(sep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sarr + ", i64 " + si);
            fn.emit(snp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 0");
            fn.emit(snv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + snp);
            fn.emit(sdv + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            fn.emit(svh + " = call i64 @" + DYN_VAL_HASH_REC_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sdv + ", ptr %vis, i64 " + nextDepth + ")");
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sdv + ")");
            fn.emit(sAcc + " = load i64, ptr " + accAddr);
            fn.emit(sMul + " = mul i64 " + sAcc + ", 31");
            fn.emit(sAdd + " = add i64 " + sMul + ", " + svh);
            fn.emit("store i64 " + sAdd + ", ptr " + accAddr);
            fn.emit(sni + " = add i64 " + si + ", 1");
            fn.emit("store i64 " + sni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            // Dynamic dummy hash (order-independent sum of keyHash ^ valHash)
            fn.startBlock(dynLbl);
            String depp = fn.nextTemp("depp"), dlp = fn.nextTemp("dlp"), dep = fn.nextTemp("dep"), dlen = fn.nextTemp("dlen");
            fn.emit("store i64 0, ptr " + accAddr);
            fn.emit(depp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(dlp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(dep + " = load ptr, ptr " + depp);
            fn.emit(dlen + " = load i64, ptr " + dlp);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + dynCond);

            fn.startBlock(dynCond);
            String di = fn.nextTemp("di"), dmore = fn.nextTemp("dm");
            fn.emit(di + " = load i64, ptr " + idxAddr);
            fn.emit(dmore + " = icmp ult i64 " + di + ", " + dlen);
            fn.emitTerminator("br i1 " + dmore + ", label %" + dynBody + ", label %" + retAcc);

            fn.startBlock(dynBody);
            String de = fn.nextTemp("de"), dkp = fn.nextTemp("dkp"), dvp = fn.nextTemp("dvp"), dkv = fn.nextTemp("dkv"), dvv = fn.nextTemp("dvv");
            String dkh = fn.nextTemp("dkh"), dvh = fn.nextTemp("dvh"), dx = fn.nextTemp("dx"), dAcc = fn.nextTemp("dacc"), dSum = fn.nextTemp("dsum"), dni = fn.nextTemp("dni");
            fn.emit(de + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + dep + ", i64 " + di);
            fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 0");
            fn.emit(dvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 1");
            fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
            fn.emit(dvv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + dvp);
            fn.emit(dkh + " = call i64 @" + STR_HASH_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv + ")");
            fn.emit(dvh + " = call i64 @" + DYN_VAL_HASH_REC_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvv + ", ptr %vis, i64 " + nextDepth + ")");
            fn.emit(dx + " = xor i64 " + dkh + ", " + dvh);
            fn.emit(dAcc + " = load i64, ptr " + accAddr);
            fn.emit(dSum + " = add i64 " + dAcc + ", " + dx);
            fn.emit("store i64 " + dSum + ", ptr " + accAddr);
            fn.emit(dni + " = add i64 " + di + ", 1");
            fn.emit("store i64 " + dni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + dynCond);

            fn.startBlock(retAcc);
            String finalAcc = fn.nextTemp("facc");
            fn.emit(finalAcc + " = load i64, ptr " + accAddr);
            fn.emitTerminator("ret i64 " + finalAcc);

            fn.startBlock(retCycle);
            fn.emitTerminator("ret i64 " + 0x9e3779b97f4a7c15L);

            fn.startBlock(retZero);
            fn.emitTerminator("ret i64 0");
            module.addFunction(fn);
        }

        // 3. __mar_dummy_hash(ptr %d) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + DUMMY_HASH_FN + "(ptr %d)");
            String vis = fn.emitEntryAlloca("[64 x ptr]", "vis");
            String res = fn.nextTemp("res");
            fn.emit(res + " = call i64 @" + DUMMY_HASH_REC_FN + "(ptr %d, ptr " + vis + ", i64 0)");
            fn.emitTerminator("ret i64 " + res);
            module.addFunction(fn);
        }
    }

    /**
     * Cycle-safe debug-friendly toString for static and dynamic dummies:
     * - Static: TypeName{a=1, b="hi"} (cycle: TypeName{...})
     * - Dynamic: {a=1, b="hi"} (cycle: {...})
     */
    void emitDummyToStringHelpers() {
        runtime.declareStrlen();
        StringGlobal nulStr = module.internString("null");
        StringGlobal lbraceStr = module.internString("{");
        StringGlobal rbraceStr = module.internString("}");
        StringGlobal cycStr = module.internString("{...}");
        StringGlobal commaStr = module.internString(", ");
        StringGlobal eqStr = module.internString("=");
        StringGlobal quoteStr = module.internString("\"");

        // 1. __mar_dyn_val_format_rec(dyn_val %v, ptr %vis, i64 %depth) -> string (owned ARC or .rodata)
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_FORMAT_REC_FN
                            + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, ptr %vis, i64 %depth)"
            );
            String tag = fn.nextTemp("tag"), tn = fn.nextTemp("tn"), lo = fn.nextTemp("lo"), hi = fn.nextTemp("hi"), ti = fn.nextTemp("ti");
            fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 0");
            fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 1");
            fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 2");
            fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 3");
            fn.emit(ti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 4");

            String lStr = fn.nextLabel("dvf.str"), lPtr = fn.nextLabel("dvf.ptr"), lComp = fn.nextLabel("dvf.comp"), lDef = fn.nextLabel("dvf.def");
            fn.emitTerminator("switch i32 " + tag + ", label %" + lDef
                    + " [ i32 7, label %" + lStr + " i32 8, label %" + lPtr + " i32 9, label %" + lComp + " i32 10, label %" + lComp + " i32 11, label %" + lComp + " ]");

            // Tag 7: quote string as "..."
            fn.startBlock(lStr);
            String sp = fn.nextTemp("sp"), s1 = fn.nextTemp("s1"), s1p = fn.nextTemp("s1p"), s2 = fn.nextTemp("s2");
            LlvmValue qVal = buildConstantStringValue(quoteStr, fn);
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(s1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + qVal.typed() + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, sp, hi, "rs") + ")");
            fn.emit(s2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1 + ", " + qVal.typed() + ")");
            fn.emit(s1p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1 + ", 0");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + s1p + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s2);

            // Tag 8: null -> "null"; dummy -> recursive toString; other ptr -> default
            fn.startBlock(lPtr);
            String pIs0 = fn.nextTemp("p0"), pNull = fn.nextLabel("dvf.pn"), pChk = fn.nextLabel("dvf.pc"), pSub = fn.nextLabel("dvf.psub"), pRec = fn.nextLabel("dvf.prec");
            fn.emit(pIs0 + " = icmp eq i64 " + lo + ", 0");
            fn.emitTerminator("br i1 " + pIs0 + ", label %" + pNull + ", label %" + pChk);

            fn.startBlock(pNull);
            fn.emitTerminator("ret " + buildConstantStringValue(nulStr, fn).typed());

            fn.startBlock(pChk);
            String tiNn = fn.nextTemp("tinn");
            fn.emit(tiNn + " = icmp ne ptr " + ti + ", null");
            fn.emitTerminator("br i1 " + tiNn + ", label %" + pSub + ", label %" + lDef);

            fn.startBlock(pSub);
            String isDum = fn.nextTemp("isd");
            fn.emit(isDum + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr @" + DUMMY_TYPEINFO_GLOBAL + ")");
            fn.emitTerminator("br i1 " + isDum + ", label %" + pRec + ", label %" + lDef);

            fn.startBlock(pRec);
            String dp = fn.nextTemp("dp"), dRes = fn.nextTemp("dres");
            fn.emit(dp + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(dRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TO_STRING_REC_FN + "(ptr " + dp + ", ptr %vis, i64 %depth)");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dRes);

            // Tag 9 / 10: display type name
            fn.startBlock(lComp);
            String tnLen = fn.nextTemp("tnl");
            fn.emit(tnLen + " = call i64 @strlen(ptr " + tn + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, tn, tnLen, "tns"));

            // Default: __mar_dyn_val_to_string
            fn.startBlock(lDef);
            String defRes = fn.nextTemp("defres");
            fn.emit(defRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_TO_STR_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v)");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + defRes);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_to_string_rec(ptr %d, ptr %vis, i64 %depth) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TO_STRING_REC_FN
                            + "(ptr %d, ptr %vis, i64 %depth)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String accAddr = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "acc");
            String isNull = fn.nextTemp("isn");
            String retNull = fn.nextLabel("dts.null");
            String loadMeta = fn.nextLabel("dts.meta");
            String cycCond = fn.nextLabel("dts.cc");
            String cycBody = fn.nextLabel("dts.cb");
            String cycStep = fn.nextLabel("dts.cs");
            String onCycle = fn.nextLabel("dts.cyc");
            String cycStatic = fn.nextLabel("dts.cycst");
            String cycDyn = fn.nextLabel("dts.cycdyn");
            String pushLbl = fn.nextLabel("dts.push");
            String stLbl = fn.nextLabel("dts.st");
            String stCond = fn.nextLabel("dts.stc");
            String stBody = fn.nextLabel("dts.stb");
            String dynLbl = fn.nextLabel("dts.dyn");
            String dynCond = fn.nextLabel("dts.dc");
            String dynBody = fn.nextLabel("dts.db");
            String finishLbl = fn.nextLabel("dts.fin");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retNull + ", label %" + loadMeta);

            fn.startBlock(retNull);
            fn.emitTerminator("ret " + buildConstantStringValue(nulStr, fn).typed());

            fn.startBlock(loadMeta);
            String vt = fn.nextTemp("vt"), ti = fn.nextTemp("ti"), dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            String tooDeep = fn.nextTemp("deep");
            fn.emit(vt + " = load ptr, ptr %d");
            fn.emit(ti + " = load ptr, ptr " + vt);
            fn.emit(dp + " = getelementptr ptr, ptr " + vt + ", i64 1");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emit(tooDeep + " = icmp uge i64 %depth, 64");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br i1 " + tooDeep + ", label %" + onCycle + ", label %" + cycCond);

            fn.startBlock(cycCond);
            String ci = fn.nextTemp("ci"), cMore = fn.nextTemp("cm");
            fn.emit(ci + " = load i64, ptr " + idxAddr);
            fn.emit(cMore + " = icmp ult i64 " + ci + ", %depth");
            fn.emitTerminator("br i1 " + cMore + ", label %" + cycBody + ", label %" + pushLbl);

            fn.startBlock(cycBody);
            String vp = fn.nextTemp("vp"), vv = fn.nextTemp("vv"), hit = fn.nextTemp("hit");
            fn.emit(vp + " = getelementptr ptr, ptr %vis, i64 " + ci);
            fn.emit(vv + " = load ptr, ptr " + vp);
            fn.emit(hit + " = icmp eq ptr " + vv + ", %d");
            fn.emitTerminator("br i1 " + hit + ", label %" + onCycle + ", label %" + cycStep);

            fn.startBlock(cycStep);
            String cni = fn.nextTemp("cni");
            fn.emit(cni + " = add i64 " + ci + ", 1");
            fn.emit("store i64 " + cni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + cycCond);

            fn.startBlock(onCycle);
            fn.emitTerminator("br i1 " + isSt + ", label %" + cycStatic + ", label %" + cycDyn);

            fn.startBlock(cycStatic);
            String ctn = fn.nextTemp("ctn"), ctnLen = fn.nextTemp("ctnl"), cRes = fn.nextTemp("cres");
            fn.emit(ctn + " = load ptr, ptr " + ti);
            fn.emit(ctnLen + " = call i64 @strlen(ptr " + ctn + ")");
            fn.emit(cRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, ctn, ctnLen, "ctns")
                    + ", " + buildConstantStringValue(cycStr, fn).typed() + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cRes);

            fn.startBlock(cycDyn);
            fn.emitTerminator("ret " + buildConstantStringValue(cycStr, fn).typed());

            fn.startBlock(pushLbl);
            String pslot = fn.nextTemp("pslot"), nextDepth = fn.nextTemp("nd");
            fn.emit(pslot + " = getelementptr ptr, ptr %vis, i64 %depth");
            fn.emit("store ptr %d, ptr " + pslot);
            fn.emit(nextDepth + " = add i64 %depth, 1");
            fn.emitTerminator("br i1 " + isSt + ", label %" + stLbl + ", label %" + dynLbl);

            // Static dummy toString
            fn.startBlock(stLbl);
            String stn = fn.nextTemp("stn"), stnLen = fn.nextTemp("stnl"), stInit = fn.nextTemp("stinit");
            String scp = fn.nextTemp("scp"), sap = fn.nextTemp("sap"), scnt = fn.nextTemp("scnt"), sarr = fn.nextTemp("sarr");
            fn.emit(stn + " = load ptr, ptr " + ti);
            fn.emit(stnLen + " = call i64 @strlen(ptr " + stn + ")");
            fn.emit(stInit + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, stn, stnLen, "stns")
                    + ", " + buildConstantStringValue(lbraceStr, fn).typed() + ")");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + stInit + ", ptr " + accAddr);
            fn.emit(scp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(sap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 1");
            fn.emit(scnt + " = load i64, ptr " + scp);
            fn.emit(sarr + " = load ptr, ptr " + sap);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            fn.startBlock(stCond);
            String si = fn.nextTemp("si"), smore = fn.nextTemp("sm");
            fn.emit(si + " = load i64, ptr " + idxAddr);
            fn.emit(smore + " = icmp ult i64 " + si + ", " + scnt);
            fn.emitTerminator("br i1 " + smore + ", label %" + stBody + ", label %" + finishLbl);

            fn.startBlock(stBody);
            String sep = fn.nextTemp("sep"), snp = fn.nextTemp("snp"), snv = fn.nextTemp("snv"), sdv = fn.nextTemp("sdv");
            fn.emit(sep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sarr + ", i64 " + si);
            fn.emit(snp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 0");
            fn.emit(snv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + snp);
            fn.emit(sdv + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + snv + ")");
            emitAppendFormattedField(fn, accAddr, si, snv, sdv, "%vis", nextDepth, commaStr, eqStr);
            fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sdv + ")");
            String sni = fn.nextTemp("sni");
            fn.emit(sni + " = add i64 " + si + ", 1");
            fn.emit("store i64 " + sni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + stCond);

            // Dynamic dummy toString
            fn.startBlock(dynLbl);
            String depp = fn.nextTemp("depp"), dlp = fn.nextTemp("dlp"), dep = fn.nextTemp("dep"), dlen = fn.nextTemp("dlen");
            fn.emit("store " + buildConstantStringValue(lbraceStr, fn).typed() + ", ptr " + accAddr);
            fn.emit(depp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(dlp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(dep + " = load ptr, ptr " + depp);
            fn.emit(dlen + " = load i64, ptr " + dlp);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + dynCond);

            fn.startBlock(dynCond);
            String di = fn.nextTemp("di"), dmore = fn.nextTemp("dm");
            fn.emit(di + " = load i64, ptr " + idxAddr);
            fn.emit(dmore + " = icmp ult i64 " + di + ", " + dlen);
            fn.emitTerminator("br i1 " + dmore + ", label %" + dynBody + ", label %" + finishLbl);

            fn.startBlock(dynBody);
            String de = fn.nextTemp("de"), dkp = fn.nextTemp("dkp"), dvp = fn.nextTemp("dvp"), dkv = fn.nextTemp("dkv"), dvv = fn.nextTemp("dvv");
            fn.emit(de + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + dep + ", i64 " + di);
            fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 0");
            fn.emit(dvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 1");
            fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
            fn.emit(dvv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + dvp);
            emitAppendFormattedField(fn, accAddr, di, dkv, dvv, "%vis", nextDepth, commaStr, eqStr);
            String dni = fn.nextTemp("dni");
            fn.emit(dni + " = add i64 " + di + ", 1");
            fn.emit("store i64 " + dni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + dynCond);

            fn.startBlock(finishLbl);
            String fAcc = fn.nextTemp("facc"), fAccP = fn.nextTemp("faccp"), fRes = fn.nextTemp("fres");
            fn.emit(fAcc + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accAddr);
            fn.emit(fRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fAcc + ", " + buildConstantStringValue(rbraceStr, fn).typed() + ")");
            fn.emit(fAccP + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fAcc + ", 0");
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + fAccP + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fRes);
            module.addFunction(fn);
        }

        // 3. __mar_dummy_to_string(ptr %d) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TO_STRING_FN + "(ptr %d)"
            );
            String vis = fn.emitEntryAlloca("[64 x ptr]", "vis");
            String res = fn.nextTemp("res");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TO_STRING_REC_FN + "(ptr %d, ptr " + vis + ", i64 0)");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
            module.addFunction(fn);
        }
    }

    private static void emitAppendFormattedField(
            FunctionBuilder fn,
            String accAddr,
            String idxOperand,
            String keySlice,
            String dynVal,
            String visPtr,
            String nextDepth,
            StringGlobal commaStr,
            StringGlobal eqStr
    ) {
        String needComma = fn.nextTemp("nc");
        String commaLbl = fn.nextLabel("af.c");
        String mainLbl = fn.nextLabel("af.m");
        fn.emit(needComma + " = icmp ne i64 " + idxOperand + ", 0");
        fn.emitTerminator("br i1 " + needComma + ", label %" + commaLbl + ", label %" + mainLbl);

        fn.startBlock(commaLbl);
        String a0 = fn.nextTemp("a0"), a0p = fn.nextTemp("a0p"), a0n = fn.nextTemp("a0n");
        fn.emit(a0 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accAddr);
        fn.emit(a0n + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0 + ", " + buildConstantStringValue(commaStr, fn).typed() + ")");
        fn.emit(a0p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0 + ", 0");
        fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + a0p + ")");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0n + ", ptr " + accAddr);
        fn.emitTerminator("br label %" + mainLbl);

        fn.startBlock(mainLbl);
        String a1 = fn.nextTemp("a1"), a1p = fn.nextTemp("a1p"), a2 = fn.nextTemp("a2"), a2p = fn.nextTemp("a2p");
        String a3 = fn.nextTemp("a3"), a3p = fn.nextTemp("a3p"), fVal = fn.nextTemp("fval"), fValP = fn.nextTemp("fvalp"), a4 = fn.nextTemp("a4");
        fn.emit(a1 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accAddr);
        fn.emit(a2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a1 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + keySlice + ")");
        fn.emit(a1p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a1 + ", 0");
        fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + a1p + ")");
        fn.emit(a3 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a2 + ", " + buildConstantStringValue(eqStr, fn).typed() + ")");
        fn.emit(a2p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a2 + ", 0");
        fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + a2p + ")");
        fn.emit(fVal + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_FORMAT_REC_FN
                + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal + ", ptr " + visPtr + ", i64 " + nextDepth + ")");
        fn.emit(a4 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a3 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fVal + ")");
        fn.emit(a3p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a3 + ", 0");
        fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + a3p + ")");
        fn.emit(fValP + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fVal + ", 0");
        fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + fValP + ")");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a4 + ", ptr " + accAddr);
    }

    /**
     * Checks schema compatibility between %self and %template (independent of static vs dynamic):
     * - %exact = false (matchesSchema): %self has AT LEAST all fields of %template with exact or OO-subtype types.
     * - %exact = true (sameSchema): %self has the EXACT same field count, field names, and field types as %template.
     */
    void emitDummySchemaCheckHelper() {
        StringGlobal objTypeName = module.internString("object");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + DUMMY_MATCHES_SCHEMA_FN + "(ptr %self, ptr %tmpl, i1 %exact)"
        );
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String keySlot = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "key");
        String tmplTnSlot = fn.emitEntryAlloca("ptr", "ttn");
        String tmplTiSlot = fn.emitEntryAlloca("ptr", "tti");

        String sn = fn.nextTemp("sn"), tn = fn.nextTemp("tn"), anyN = fn.nextTemp("anyn");
        String retFalse = fn.nextLabel("dsc.f");
        String retTrue = fn.nextLabel("dsc.t");
        String chkExact = fn.nextLabel("dsc.ex");
        String doExact = fn.nextLabel("dsc.doex");
        String chkTmplKind = fn.nextLabel("dsc.tk");
        String stInit = fn.nextLabel("dsc.sti");
        String dynInit = fn.nextLabel("dsc.dyni");
        String condLbl = fn.nextLabel("dsc.c");
        String loadStLbl = fn.nextLabel("dsc.lst");
        String loadDynLbl = fn.nextLabel("dsc.ldyn");
        String checkFieldLbl = fn.nextLabel("dsc.chk");
        String checkTypeLbl = fn.nextLabel("dsc.ty");
        String checkSubLbl = fn.nextLabel("dsc.sub");
        String checkSubCall = fn.nextLabel("dsc.subc");
        String checkObjLbl = fn.nextLabel("dsc.obj");
        String stepLbl = fn.nextLabel("dsc.step");

        String countSlot = fn.emitEntryAlloca("i64", "cnt");
        String arrSlot = fn.emitEntryAlloca("ptr", "arr");
        String tmplIsStSlot = fn.emitEntryAlloca("i1", "tist");

        fn.emit(sn + " = icmp eq ptr %self, null");
        fn.emit(tn + " = icmp eq ptr %tmpl, null");
        fn.emit(anyN + " = or i1 " + sn + ", " + tn);
        fn.emitTerminator("br i1 " + anyN + ", label %" + retFalse + ", label %" + chkExact);

        fn.startBlock(chkExact);
        fn.emitTerminator("br i1 %exact, label %" + doExact + ", label %" + chkTmplKind);

        fn.startBlock(doExact);
        String cSelf = fn.nextTemp("cs"), cTmpl = fn.nextTemp("ct"), cEq = fn.nextTemp("ceq");
        fn.emit(cSelf + " = call i64 @" + DUMMY_FIELD_COUNT_FN + "(ptr %self)");
        fn.emit(cTmpl + " = call i64 @" + DUMMY_FIELD_COUNT_FN + "(ptr %tmpl)");
        fn.emit(cEq + " = icmp eq i64 " + cSelf + ", " + cTmpl);
        fn.emitTerminator("br i1 " + cEq + ", label %" + chkTmplKind + ", label %" + retFalse);

        fn.startBlock(chkTmplKind);
        String tDesc = emitLoadStaticDesc(fn, "%tmpl");
        String tIsSt = fn.nextTemp("tis");
        fn.emit(tIsSt + " = icmp ne ptr " + tDesc + ", null");
        fn.emit("store i1 " + tIsSt + ", ptr " + tmplIsStSlot);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br i1 " + tIsSt + ", label %" + stInit + ", label %" + dynInit);

        fn.startBlock(stInit);
        String scp = fn.nextTemp("scp"), sap = fn.nextTemp("sap"), scnt = fn.nextTemp("scnt"), sarr = fn.nextTemp("sarr");
        fn.emit(scp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + tDesc + ", i32 0, i32 0");
        fn.emit(sap + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + tDesc + ", i32 0, i32 1");
        fn.emit(scnt + " = load i64, ptr " + scp);
        fn.emit(sarr + " = load ptr, ptr " + sap);
        fn.emit("store i64 " + scnt + ", ptr " + countSlot);
        fn.emit("store ptr " + sarr + ", ptr " + arrSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(dynInit);
        String depp = fn.nextTemp("depp"), dlp = fn.nextTemp("dlp"), dep = fn.nextTemp("dep"), dlen = fn.nextTemp("dlen");
        fn.emit(depp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %tmpl, i32 0, i32 1");
        fn.emit(dlp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %tmpl, i32 0, i32 2");
        fn.emit(dep + " = load ptr, ptr " + depp);
        fn.emit(dlen + " = load i64, ptr " + dlp);
        fn.emit("store i64 " + dlen + ", ptr " + countSlot);
        fn.emit("store ptr " + dep + ", ptr " + arrSlot);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i"), cnt = fn.nextTemp("cnt"), more = fn.nextTemp("more");
        String curIsSt = fn.nextTemp("cis");
        String dispLbl = fn.nextLabel("dsc.disp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cnt + " = load i64, ptr " + countSlot);
        fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
        fn.emitTerminator("br i1 " + more + ", label %" + dispLbl + ", label %" + retTrue);

        fn.startBlock(dispLbl);
        fn.emit(curIsSt + " = load i1, ptr " + tmplIsStSlot);
        fn.emitTerminator("br i1 " + curIsSt + ", label %" + loadStLbl + ", label %" + loadDynLbl);

        fn.startBlock(loadStLbl);
        String arrS = fn.nextTemp("arrs"), sep = fn.nextTemp("sep"), skp = fn.nextTemp("skp"), stp = fn.nextTemp("stp"), stip = fn.nextTemp("stip");
        String skv = fn.nextTemp("skv"), stv = fn.nextTemp("stv"), stiv = fn.nextTemp("stiv");
        fn.emit(arrS + " = load ptr, ptr " + arrSlot);
        fn.emit(sep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arrS + ", i64 " + i);
        fn.emit(skp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 0");
        fn.emit(stp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 1");
        fn.emit(stip + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + sep + ", i32 0, i32 4");
        fn.emit(skv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + skp);
        fn.emit(stv + " = load ptr, ptr " + stp);
        fn.emit(stiv + " = load ptr, ptr " + stip);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + skv + ", ptr " + keySlot);
        fn.emit("store ptr " + stv + ", ptr " + tmplTnSlot);
        fn.emit("store ptr " + stiv + ", ptr " + tmplTiSlot);
        fn.emitTerminator("br label %" + checkFieldLbl);

        fn.startBlock(loadDynLbl);
        String arrD = fn.nextTemp("arrd"), de = fn.nextTemp("de"), dkp = fn.nextTemp("dkp"), dvp = fn.nextTemp("dvp");
        String dkv = fn.nextTemp("dkv"), dvv = fn.nextTemp("dvv"), dtn = fn.nextTemp("dtn"), dti = fn.nextTemp("dti");
        fn.emit(arrD + " = load ptr, ptr " + arrSlot);
        fn.emit(de + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + arrD + ", i64 " + i);
        fn.emit(dkp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 0");
        fn.emit(dvp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + de + ", i32 0, i32 1");
        fn.emit(dkv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + dkp);
        fn.emit(dvv + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + dvp);
        fn.emit(dtn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvv + ", 1");
        fn.emit(dti + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dvv + ", 4");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dkv + ", ptr " + keySlot);
        fn.emit("store ptr " + dtn + ", ptr " + tmplTnSlot);
        fn.emit("store ptr " + dti + ", ptr " + tmplTiSlot);
        fn.emitTerminator("br label %" + checkFieldLbl);

        fn.startBlock(checkFieldLbl);
        String keyV = fn.nextTemp("kv"), selfHas = fn.nextTemp("shas");
        fn.emit(keyV + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + keySlot);
        fn.emit(selfHas + " = call i1 @" + DUMMY_HAS_FN + "(ptr %self, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + keyV + ")");
        fn.emitTerminator("br i1 " + selfHas + ", label %" + checkTypeLbl + ", label %" + retFalse);

        fn.startBlock(checkTypeLbl);
        String sVal = fn.nextTemp("sv"), sTag = fn.nextTemp("stag"), sTn = fn.nextTemp("stn"), sTi = fn.nextTemp("sti");
        String tTn = fn.nextTemp("ttn"), tTi = fn.nextTemp("tti"), tnEq = fn.nextTemp("tneq");
        fn.emit(sVal + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                + "(ptr %self, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + keyV + ")");
        fn.emit(sTag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sVal + ", 0");
        fn.emit(sTn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sVal + ", 1");
        fn.emit(sTi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sVal + ", 4");
        fn.emit("call void @" + ARC_RELEASE_DYNVAL_FN + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sVal + ")");
        fn.emit(tTn + " = load ptr, ptr " + tmplTnSlot);
        fn.emit(tTi + " = load ptr, ptr " + tmplTiSlot);
        fn.emit(tnEq + " = call i1 @" + CSTR_EQ_FN + "(ptr " + sTn + ", ptr " + tTn + ")");
        fn.emitTerminator("br i1 " + tnEq + ", label %" + stepLbl + ", label %" + checkSubLbl);

        // If names differ: exact mode -> false; non-exact -> allow OO subtype or object ref
        fn.startBlock(checkSubLbl);
        String notExact = fn.nextTemp("nex"), sTiNn = fn.nextTemp("stinn"), tTiNn = fn.nextTemp("ttinn");
        String subPre1 = fn.nextTemp("sp1"), subPre = fn.nextTemp("sp");
        fn.emit(notExact + " = xor i1 %exact, true");
        fn.emit(sTiNn + " = icmp ne ptr " + sTi + ", null");
        fn.emit(tTiNn + " = icmp ne ptr " + tTi + ", null");
        fn.emit(subPre1 + " = and i1 " + notExact + ", " + sTiNn);
        fn.emit(subPre + " = and i1 " + subPre1 + ", " + tTiNn);
        fn.emitTerminator("br i1 " + subPre + ", label %" + checkSubCall + ", label %" + checkObjLbl);

        fn.startBlock(checkSubCall);
        String isSub = fn.nextTemp("issub");
        fn.emit(isSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + sTi + ", ptr " + tTi + ")");
        fn.emitTerminator("br i1 " + isSub + ", label %" + stepLbl + ", label %" + checkObjLbl);

        fn.startBlock(checkObjLbl);
        String tIsObj = fn.nextTemp("tio"), sIs8 = fn.nextTemp("s8"), sIs9 = fn.nextTemp("s9"), sRef = fn.nextTemp("sref");
        String objOk1 = fn.nextTemp("oo1"), objOk2 = fn.nextTemp("oo2"), objOk = fn.nextTemp("ook");
        fn.emit(tIsObj + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tTn + ", ptr " + objTypeName.globalName() + ")");
        fn.emit(sIs8 + " = icmp eq i32 " + sTag + ", 8");
        fn.emit(sIs9 + " = icmp eq i32 " + sTag + ", 9");
        fn.emit(sRef + " = or i1 " + sIs8 + ", " + sIs9);
        fn.emit(objOk1 + " = and i1 " + notExact + ", " + tIsObj);
        fn.emit(objOk2 + " = and i1 " + sRef + ", " + sTiNn);
        fn.emit(objOk + " = and i1 " + objOk1 + ", " + objOk2);
        fn.emitTerminator("br i1 " + objOk + ", label %" + stepLbl + ", label %" + retFalse);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");
        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }
}
