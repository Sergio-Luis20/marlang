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

    private static final int DYN_DUMMY_SIZE_BYTES = 32; // { ptr, i64, i64, ptr }
    private static final int DYN_ENTRY_SIZE_BYTES = 56; // { { ptr, i64 }, { i32, ptr, i64, i64, ptr } }

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmDummyRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
    }

    void emitDynamicDummyHelpers() {
        runtime.requireArcDynVal();
        runtime.declareCalloc();
        runtime.declareFree();
        runtime.declareMemcpy();
        runtime.declareMemcmp();
        runtime.declareStrlen();
        StringGlobal nullTypeName = module.internString("null");
        StringGlobal objectTypeName = module.internString("object");
        StringGlobal voidPtrTypeName = module.internString("void*");

        // 0. __mar_dummy_drop(ptr %d) -> void (ARC destructor for dynamic dummy & static-view wrapper)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal void @" + DUMMY_DROP_FN + "(ptr %d)");
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String p0 = fn.nextTemp("p0"), p3 = fn.nextTemp("p3");
            String entOrObj = fn.nextTemp("eo"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            String staticLbl = fn.nextLabel("dd.st"), dynLbl = fn.nextLabel("dd.dyn");
            String condLbl = fn.nextLabel("dd.c"), bodyLbl = fn.nextLabel("dd.b");
            String freeChkLbl = fn.nextLabel("dd.fc"), freeBufLbl = fn.nextLabel("dd.fb"), doneLbl = fn.nextLabel("dd.d");

            fn.emit(p0 + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(p3 + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(entOrObj + " = load ptr, ptr " + p0);
            fn.emit(desc + " = load ptr, ptr " + p3);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + dynLbl);

            fn.startBlock(staticLbl);
            fn.emit("call void @" + ARC_RELEASE_FN + "(ptr " + entOrObj + ")");
            fn.emitTerminator("ret void");

            fn.startBlock(dynLbl);
            String lenP = fn.nextTemp("lp"), len = fn.nextTemp("len");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            fn.emit("call void @free(ptr " + entOrObj + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 1. __mar_dummy_new() -> ptr (32 bytes ARC-managed: { entries=null, len=0, cap=0, staticDesc=null })
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_NEW_FN + "()");
            String d = fn.nextTemp("d");
            fn.emit(d + " = call ptr @" + ARC_ALLOC_FN + "(i64 " + DYN_DUMMY_SIZE_BYTES + ", ptr @" + DUMMY_DROP_FN + ")");
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_wrap_static(ptr %obj, ptr %desc) -> ptr (zero-copy ARC-managed view: { obj, 0, 0, desc })
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_WRAP_STATIC_FN + "(ptr %obj, ptr %desc)");
            String isNull = fn.nextTemp("isnull");
            String retNull = fn.nextLabel("dw.null");
            String wrapLbl = fn.nextLabel("dw.wrap");
            fn.emit(isNull + " = icmp eq ptr %obj, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retNull + ", label %" + wrapLbl);
            fn.startBlock(retNull);
            fn.emitTerminator("ret ptr null");
            fn.startBlock(wrapLbl);
            String d = fn.nextTemp("d");
            String p0 = fn.nextTemp("p0");
            String p3 = fn.nextTemp("p3");
            fn.emit(d + " = call ptr @" + ARC_ALLOC_FN + "(i64 " + DYN_DUMMY_SIZE_BYTES + ", ptr @" + DUMMY_DROP_FN + ")");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr %obj)");
            fn.emit(p0 + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr " + d + ", i32 0, i32 0");
            fn.emit("store ptr %obj, ptr " + p0);
            fn.emit(p3 + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr " + d + ", i32 0, i32 3");
            fn.emit("store ptr %desc, ptr " + p3);
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 3. __mar_dummy_is_dynamic(ptr %d) -> i1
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
            String dp = fn.nextTemp("dp");
            String desc = fn.nextTemp("desc");
            String res = fn.nextTemp("isdyn");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + bodyInit);

            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call forceSet on static dummy", fn);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + bodyInit);

            fn.startBlock(staticDispLbl);
            String objPP = fn.nextTemp("opp"), objP = fn.nextTemp("op"), sres = fn.nextTemp("sres");
            fn.emit(objPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(objP + " = load ptr, ptr " + objPP);
            fn.emit(sres + " = call i1 @" + STATIC_DUMMY_SET_FN + "(ptr " + desc + ", ptr " + objP
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emitTerminator("ret i1 " + sres);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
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
            String hPtr = fn.nextLabel("dh.tptr"), hFat = fn.nextLabel("dh.tfat"), hComp = fn.nextLabel("dh.tcomp");
            fn.emitTerminator("switch i32 " + oldTag + ", label %" + castErrLbl + " [ "
                    + "i32 0, label %" + h0 + " i32 1, label %" + hInt + " i32 2, label %" + hInt
                    + " i32 3, label %" + hF64 + " i32 4, label %" + hF128 + " i32 5, label %" + hBool
                    + " i32 6, label %" + hChar + " i32 7, label %" + hStr + " i32 8, label %" + hPtr
                    + " i32 9, label %" + hFat + " i32 10, label %" + hComp + " ]");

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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + initLbl);

            fn.startBlock(staticDispLbl);
            String sh = fn.nextTemp("sh");
            fn.emit(sh + " = call i1 @" + STATIC_DUMMY_HAS_FN + "(ptr " + desc + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("ret i1 " + sh);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticDispLbl + ", label %" + initLbl);

            fn.startBlock(staticDispLbl);
            String objPP = fn.nextTemp("opp"), objP = fn.nextTemp("op"), sg = fn.nextTemp("sg");
            fn.emit(objPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(objP + " = load ptr, ptr " + objPP);
            fn.emit(sg + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                    + "(ptr " + desc + ", ptr " + objP + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + sg);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + initLbl);

            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call remove on static dummy", fn);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp"), lenP = fn.nextTemp("lp"), entP = fn.nextTemp("ep"), len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticErrLbl + ", label %" + clearLbl);
            fn.startBlock(staticErrLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Cannot call clear on static dummy", fn);
            fn.startBlock(clearLbl);
            String cIdxAddr = fn.emitEntryAlloca("i64", "cidx");
            String cEntPP = fn.nextTemp("cepp"), cLp = fn.nextTemp("clp"), cEntP = fn.nextTemp("cep"), cLen = fn.nextTemp("clen");
            String cCond = fn.nextLabel("dcl.c"), cBody = fn.nextLabel("dcl.b"), cDone = fn.nextLabel("dcl.d");
            fn.emit(cEntPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(cLp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + staticLbl + ", label %" + okLbl);
            fn.startBlock(staticLbl);
            String cp = fn.nextTemp("cp"), cnt = fn.nextTemp("cnt");
            fn.emit(cp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr " + desc + ", i32 0, i32 0");
            fn.emit(cnt + " = load i64, ptr " + cp);
            fn.emitTerminator("ret i64 " + cnt);
            fn.startBlock(okLbl);
            String lp = fn.nextTemp("lp"), len = fn.nextTemp("len");
            fn.emit(lp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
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
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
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
            String i = fn.nextTemp("i"), more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e"), kp = fn.nextTemp("kp"), kv = fn.nextTemp("kv"), dst = fn.nextTemp("dst"), ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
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

        // 15. __mar_dummy_to_dynamic(ptr %d) -> ptr (self if dynamic, fresh dynamic copy if static view)
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_TO_DYNAMIC_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String retSelf = fn.nextLabel("dtd.self");
            String chkStatic = fn.nextLabel("dtd.chks");
            String convStatic = fn.nextLabel("dtd.st");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retSelf + ", label %" + chkStatic);
            fn.startBlock(chkStatic);
            String dp = fn.nextTemp("dp"), desc = fn.nextTemp("desc"), isSt = fn.nextTemp("isst");
            fn.emit(dp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 3");
            fn.emit(desc + " = load ptr, ptr " + dp);
            fn.emit(isSt + " = icmp ne ptr " + desc + ", null");
            fn.emitTerminator("br i1 " + isSt + ", label %" + convStatic + ", label %" + retSelf);
            fn.startBlock(convStatic);
            String objPP = fn.nextTemp("opp"), objP = fn.nextTemp("op"), res = fn.nextTemp("res");
            fn.emit(objPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(objP + " = load ptr, ptr " + objPP);
            fn.emit(res + " = call ptr @" + STATIC_DUMMY_TO_DYNAMIC_FN + "(ptr " + desc + ", ptr " + objP + ")");
            fn.emitTerminator("ret ptr " + res);
            fn.startBlock(retSelf);
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr %d)");
            fn.emitTerminator("ret ptr %d");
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
        fn.emit(newBuf + " = call ptr @calloc(i64 " + newCap + ", i64 " + DYN_ENTRY_SIZE_BYTES + ")");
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
        fn.emit("call void @free(ptr " + entP + ")");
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
        runtime.declareMalloc();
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
            String l301 = fn.nextLabel("t301"), l302 = fn.nextLabel("t302"), l303 = fn.nextLabel("t303"), l304 = fn.nextLabel("t304"), l305 = fn.nextLabel("t305");
            String l5 = fn.nextLabel("t5"), l6 = fn.nextLabel("t6"), l7 = fn.nextLabel("t7"), l8 = fn.nextLabel("t8"), l9 = fn.nextLabel("t9"), l10 = fn.nextLabel("t10");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + missLbl + " [ "
                    + "i32 101, label %" + l101 + " i32 102, label %" + l102 + " i32 103, label %" + l103 + " i32 104, label %" + l104 + " i32 105, label %" + l105
                    + " i32 201, label %" + l201 + " i32 202, label %" + l202 + " i32 203, label %" + l203 + " i32 204, label %" + l204 + " i32 205, label %" + l205
                    + " i32 301, label %" + l301 + " i32 302, label %" + l302 + " i32 303, label %" + l303 + " i32 304, label %" + l304 + " i32 305, label %" + l305
                    + " i32 5, label %" + l5 + " i32 6, label %" + l6 + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " i32 9, label %" + l9 + " i32 10, label %" + l10 + " ]");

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
            emitStaticFieldReadFloat(fn, l302, fptr, "bfloat", tn);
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
            fn.emit(pv + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + pv + ")");
            fn.emit(pvi + " = ptrtoint ptr " + pv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, tn, pvi, "0", fti));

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

            fn.startBlock(l10);
            String cbuf = fn.nextTemp("cbuf"), cbi = fn.nextTemp("cbi");
            fn.emit(cbuf + " = call ptr @" + ARC_ALLOC_FN + "(i64 " + fsz + ", ptr null)");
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
            String w301 = fn.nextLabel("w301"), w302 = fn.nextLabel("w302"), w303 = fn.nextLabel("w303"), w304 = fn.nextLabel("w304"), w305 = fn.nextLabel("w305");
            String w5 = fn.nextLabel("w5"), w6 = fn.nextLabel("w6"), w7 = fn.nextLabel("w7"), w8 = fn.nextLabel("w8"), w9 = fn.nextLabel("w9"), w10 = fn.nextLabel("w10");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + castErrLbl + " [ "
                    + "i32 101, label %" + w101 + " i32 201, label %" + w101
                    + " i32 102, label %" + w102 + " i32 202, label %" + w102
                    + " i32 103, label %" + w103 + " i32 203, label %" + w103
                    + " i32 104, label %" + w104 + " i32 204, label %" + w104
                    + " i32 105, label %" + w105 + " i32 205, label %" + w105
                    + " i32 301, label %" + w301 + " i32 302, label %" + w302 + " i32 303, label %" + w303
                    + " i32 304, label %" + w304 + " i32 305, label %" + w305
                    + " i32 5, label %" + w5 + " i32 6, label %" + w6 + " i32 7, label %" + w7
                    + " i32 8, label %" + w8 + " i32 9, label %" + w9 + " i32 10, label %" + w10 + " ]");

            emitStaticFieldWriteInt(fn, w101, fptr, "i8", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w102, fptr, "i16", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w103, fptr, "i32", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w104, fptr, "i64", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteInt(fn, w105, fptr, "i128", vTag, vLo, vHi, castErrLbl);

            emitStaticFieldWriteFloat(fn, w301, fptr, "half", "i16", vTag, vLo, vHi, castErrLbl);
            emitStaticFieldWriteFloat(fn, w302, fptr, "bfloat", "i16", vTag, vLo, vHi, castErrLbl);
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
        if ("half".equals(flTy) || "bfloat".equals(flTy)) {
            int expB = "half".equals(flTy) ? 5 : 8;
            int fracB = "half".equals(flTy) ? 10 : 7;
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
}
