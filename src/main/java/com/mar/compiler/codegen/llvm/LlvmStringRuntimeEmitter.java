package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.type.TargetPlatform;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits LLVM IR runtime helpers for strings, keyed SipHash-1-3 byte hashing,
 * process-wide 3-level hash seed initialization, primitive formatting, and integer/boolean parsing.
 */
final class LlvmStringRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;
    private final LlvmCodeGenerator cg;

    LlvmStringRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime, LlvmCodeGenerator cg) {
        this.module = module;
        this.runtime = runtime;
        this.cg = cg;
    }

    void emitLenToNarrowIntHelper(String fnName, long maxAllowed) {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + fnName + "(i64 %len) inlinehint"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("len.ok");
        String trapLbl = fn.nextLabel("len.trap");
        fn.emit(ok + " = icmp ule i64 %len, " + maxAllowed);
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);

        fn.startBlock(trapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ARITHMETIC_EXCEPTION, "Length exceeds target integer range", fn);

        fn.startBlock(okLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = trunc i64 %len to i32");
        fn.emitTerminator("ret i32 " + res);
        module.addFunction(fn);
    }


    void emitStrCStringHelper() {
        StringGlobal empty = module.internString("");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + STR_C_STRING_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String isNull = fn.nextTemp("isnull");
        String res = fn.nextTemp("res");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emit(res + " = select i1 " + isNull + ", ptr " + empty.globalName() + ", ptr " + ptr);
        fn.emitTerminator("ret ptr " + res);
        module.addFunction(fn);
    }


    void emitStrIsNullTerminatedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + STR_IS_NULL_TERM_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isNull = fn.nextTemp("isnull");
        String nonNullLbl = fn.nextLabel("nonnull");
        String retFalseLbl = fn.nextLabel("retfalse");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + retFalseLbl + ", label %" + nonNullLbl);

        fn.startBlock(retFalseLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(nonNullLbl);
        String endPtr = fn.nextTemp("end");
        String ch = fn.nextTemp("ch");
        String isZero = fn.nextTemp("iszero");
        fn.emit(endPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + len);
        fn.emit(ch + " = load i8, ptr " + endPtr);
        fn.emit(isZero + " = icmp eq i8 " + ch + ", 0");
        fn.emitTerminator("ret i1 " + isZero);
        module.addFunction(fn);
    }


    void emitStrToCReadyHelper() {
        runtime.requireArcRuntime();
        runtime.declareMemcpy();
        StringGlobal empty = module.internString("");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_TO_C_READY_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("null");
        String checkLbl = fn.nextLabel("check");
        String okLbl = fn.nextLabel("ok");
        String copyLbl = fn.nextLabel("copy");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        String emptySlice = packSlice(fn, empty.globalName(), "0", "empty");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + emptySlice);

        fn.startBlock(checkLbl);
        String endPtr = fn.nextTemp("end");
        String ch = fn.nextTemp("ch");
        String isZero = fn.nextTemp("iszero");
        fn.emit(endPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + len);
        fn.emit(ch + " = load i8, ptr " + endPtr);
        fn.emit(isZero + " = icmp eq i8 " + ch + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + okLbl + ", label %" + copyLbl);

        fn.startBlock(okLbl);
        fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + ptr + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s");

        fn.startBlock(copyLbl);
        String allocSize = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(allocSize + " = add i64 " + len + ", 1");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 " + allocSize + ", ptr null)");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + ptr + ", i64 " + len + ")");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nulPtr);
        String copied = packSlice(fn, buf, len, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + copied);
        module.addFunction(fn);
    }


    void emitStrFromArcBufHelper() {
        runtime.requireArcRuntime();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_FROM_ARC_BUF_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %buf, i64 %len) inlinehint"
        );
        String ptr = fn.nextTemp("p");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %buf, 0");
        fn.emit("call void @" + ARC_RETAIN_FN + "(ptr " + ptr + ")");
        String packed = packSlice(fn, ptr, "%len", "str");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    void emitStrFromBytesHelper() {
        runtime.requireArcRuntime();
        runtime.declareMemcpy();
        runtime.requireExceptionRuntime();
        StringGlobal empty = module.internString("");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_FROM_BYTES_FN
                        + "(ptr %src, i64 %len)"
        );
        String isZero = fn.nextTemp("is0");
        String zeroLbl = fn.nextLabel("sfb.zero");
        String checkNullLbl = fn.nextLabel("sfb.chknull");
        String nullLbl = fn.nextLabel("sfb.null");
        String copyLbl = fn.nextLabel("sfb.copy");

        fn.emit(isZero + " = icmp eq i64 %len, 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + zeroLbl + ", label %" + checkNullLbl);

        fn.startBlock(zeroLbl);
        String emptySlice = packSlice(fn, empty.globalName(), "0", "empty");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + emptySlice);

        fn.startBlock(checkNullLbl);
        String isNull = fn.nextTemp("isn");
        fn.emit(isNull + " = icmp eq ptr %src, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + copyLbl);

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Source byte pointer cannot be null", fn);

        fn.startBlock(copyLbl);
        String allocSz = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(allocSz + " = add i64 %len, 1");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 " + allocSz + ", ptr null)");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr %src, i64 %len)");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 %len");
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, "%len", "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    void emitStrFromCStringHelper() {
        runtime.declareStrlen();
        StringGlobal empty = module.internString("");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_FROM_C_STRING_FN + "(ptr %cstr)"
        );
        String isNull = fn.nextTemp("isn");
        String nullLbl = fn.nextLabel("sfc.null");
        String okLbl = fn.nextLabel("sfc.ok");

        fn.emit(isNull + " = icmp eq ptr %cstr, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + okLbl);

        fn.startBlock(nullLbl);
        String emptySlice = packSlice(fn, empty.globalName(), "0", "empty");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + emptySlice);

        fn.startBlock(okLbl);
        String len = fn.nextTemp("len");
        String res = fn.nextTemp("res");
        fn.emit(len + " = call i64 @strlen(ptr %cstr)");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_FROM_BYTES_FN
                + "(ptr %cstr, i64 " + len + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
        module.addFunction(fn);
    }


    void emitStrToBytesHelper() {
        runtime.requireArcRuntime();
        runtime.declareMemcpy();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_TO_BYTES_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isZero = fn.nextTemp("is0");
        String isNull = fn.nextTemp("isn");
        String isEmpty = fn.nextTemp("isemp");
        String emptyLbl = fn.nextLabel("stb.empty");
        String copyLbl = fn.nextLabel("stb.copy");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isZero + " = icmp eq i64 " + len + ", 0");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emit(isEmpty + " = or i1 " + isZero + ", " + isNull);
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + emptyLbl + ", label %" + copyLbl);

        fn.startBlock(emptyLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(copyLbl);
        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_AUX_FN + "(i64 " + len + ", ptr null, i64 " + len + ")");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + ptr + ", i64 " + len + ")");
        String packed = packSlice(fn, buf, len, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    void emitStrConcatHelper() {
        runtime.requireArcRuntime();
        runtime.declareMemcpy();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b)"
        );
        String aPtr = fn.nextTemp("ap");
        String aLen = fn.nextTemp("alen");
        String bPtr = fn.nextTemp("bp");
        String bLen = fn.nextTemp("blen");
        String total = fn.nextTemp("total");
        String allocSz = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");

        fn.emit(aPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 0");
        fn.emit(aLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 1");
        fn.emit(bPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 0");
        fn.emit(bLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 1");
        fn.emit(total + " = add i64 " + aLen + ", " + bLen);
        fn.emit(allocSz + " = add i64 " + total + ", 1");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 " + allocSz + ", ptr null)");

        String copyALbl = fn.nextLabel("copyA");
        String checkBLbl = fn.nextLabel("checkB");
        String copyBLbl = fn.nextLabel("copyB");
        String finishLbl = fn.nextLabel("finish");

        String hasA = fn.nextTemp("hasA");
        fn.emit(hasA + " = icmp ne i64 " + aLen + ", 0");
        fn.emitTerminator("br i1 " + hasA + ", label %" + copyALbl + ", label %" + checkBLbl);

        fn.startBlock(copyALbl);
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + aPtr + ", i64 " + aLen + ")");
        fn.emitTerminator("br label %" + checkBLbl);

        fn.startBlock(checkBLbl);
        String hasB = fn.nextTemp("hasB");
        fn.emit(hasB + " = icmp ne i64 " + bLen + ", 0");
        fn.emitTerminator("br i1 " + hasB + ", label %" + copyBLbl + ", label %" + finishLbl);

        fn.startBlock(copyBLbl);
        String dstB = fn.nextTemp("dstB");
        fn.emit(dstB + " = getelementptr i8, ptr " + buf + ", i64 " + aLen);
        fn.emit("call ptr @memcpy(ptr " + dstB + ", ptr " + bPtr + ", i64 " + bLen + ")");
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(finishLbl);
        String nulPtr = fn.nextTemp("nul");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + total);
        fn.emit("store i8 0, ptr " + nulPtr);
        String res = packSlice(fn, buf, total, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
        module.addFunction(fn);
    }


    void emitStrEqHelper() {
        runtime.declareMemcmp();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + STR_EQ_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b)"
        );
        String aPtr = fn.nextTemp("ap");
        String aLen = fn.nextTemp("alen");
        String bPtr = fn.nextTemp("bp");
        String bLen = fn.nextTemp("blen");
        String sameLen = fn.nextTemp("samelen");
        String checkZeroLbl = fn.nextLabel("checkzero");
        String cmpLbl = fn.nextLabel("cmp");
        String falseLbl = fn.nextLabel("retfalse");
        String trueLbl = fn.nextLabel("rettrue");

        fn.emit(aPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 0");
        fn.emit(aLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 1");
        fn.emit(bPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 0");
        fn.emit(bLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 1");
        fn.emit(sameLen + " = icmp eq i64 " + aLen + ", " + bLen);
        fn.emitTerminator("br i1 " + sameLen + ", label %" + checkZeroLbl + ", label %" + falseLbl);

        fn.startBlock(checkZeroLbl);
        String isZero = fn.nextTemp("iszero");
        fn.emit(isZero + " = icmp eq i64 " + aLen + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + trueLbl + ", label %" + cmpLbl);

        fn.startBlock(cmpLbl);
        String cmpRes = fn.nextTemp("memcmp");
        String eq = fn.nextTemp("eq");
        fn.emit(cmpRes + " = call i32 @memcmp(ptr " + aPtr + ", ptr " + bPtr + ", i64 " + aLen + ")");
        fn.emit(eq + " = icmp eq i32 " + cmpRes + ", 0");
        fn.emitTerminator("ret i1 " + eq);

        fn.startBlock(falseLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(trueLbl);
        fn.emitTerminator("ret i1 true");
        module.addFunction(fn);
    }

    void emitStrCmpHelper() {
        runtime.declareMemcmp();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + STR_CMP_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b)"
        );
        String aPtr = fn.nextTemp("ap");
        String aLen = fn.nextTemp("alen");
        String bPtr = fn.nextTemp("bp");
        String bLen = fn.nextTemp("blen");
        String aShorter = fn.nextTemp("ashort");
        String minLen = fn.nextTemp("minlen");
        String hasBytes = fn.nextTemp("hasbytes");
        String cmpBytesLbl = fn.nextLabel("cmpbytes");
        String cmpLenLbl = fn.nextLabel("cmplen");
        String nonZeroLbl = fn.nextLabel("nonzero");

        fn.emit(aPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 0");
        fn.emit(aLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 1");
        fn.emit(bPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 0");
        fn.emit(bLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 1");
        fn.emit(aShorter + " = icmp ult i64 " + aLen + ", " + bLen);
        fn.emit(minLen + " = select i1 " + aShorter + ", i64 " + aLen + ", i64 " + bLen);
        fn.emit(hasBytes + " = icmp ugt i64 " + minLen + ", 0");
        fn.emitTerminator("br i1 " + hasBytes + ", label %" + cmpBytesLbl + ", label %" + cmpLenLbl);

        fn.startBlock(cmpBytesLbl);
        String mc = fn.nextTemp("mc");
        String isZero = fn.nextTemp("iszero");
        fn.emit(mc + " = call i32 @memcmp(ptr " + aPtr + ", ptr " + bPtr + ", i64 " + minLen + ")");
        fn.emit(isZero + " = icmp eq i32 " + mc + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + cmpLenLbl + ", label %" + nonZeroLbl);

        fn.startBlock(nonZeroLbl);
        String isNeg = fn.nextTemp("isneg");
        String norm = fn.nextTemp("norm");
        fn.emit(isNeg + " = icmp slt i32 " + mc + ", 0");
        fn.emit(norm + " = select i1 " + isNeg + ", i32 -1, i32 1");
        fn.emitTerminator("ret i32 " + norm);

        fn.startBlock(cmpLenLbl);
        String gt = fn.nextTemp("lgt");
        String lt = fn.nextTemp("llt");
        String gti = fn.nextTemp("lgti");
        String lti = fn.nextTemp("llti");
        String diff = fn.nextTemp("ldiff");
        fn.emit(gt + " = icmp ugt i64 " + aLen + ", " + bLen);
        fn.emit(lt + " = icmp ult i64 " + aLen + ", " + bLen);
        fn.emit(gti + " = zext i1 " + gt + " to i32");
        fn.emit(lti + " = zext i1 " + lt + " to i32");
        fn.emit(diff + " = sub i32 " + gti + ", " + lti);
        fn.emitTerminator("ret i32 " + diff);
        module.addFunction(fn);
    }


    void emitStrHashHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + STR_HASH_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String res = fn.nextTemp("res");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(res + " = call i64 @" + BYTES_HASH_FN + "(ptr " + ptr + ", i64 " + len + ")");
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }


    void emitBytesHashHelper() {
        FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + BYTES_HASH_FN + "(ptr %p, i64 %len)");
        fn.emit("call void @" + HASH_ENSURE_SEED_FN + "()");
        String k0 = fn.nextTemp("k0");
        String k1 = fn.nextTemp("k1");
        String res = fn.nextTemp("res");
        fn.emit(k0 + " = load i64, ptr @" + HASH_SEED_K0_GLOBAL);
        fn.emit(k1 + " = load i64, ptr @" + HASH_SEED_K1_GLOBAL);
        fn.emit(res + " = call i64 @" + SIPHASH13_FN + "(ptr %p, i64 %len, i64 " + k0 + ", i64 " + k1 + ")");
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    void emitHashSeedRuntime() {
        cg.addGlobalDef(HASH_SEED_STATE_GLOBAL, true, false, "global i32 0");
        cg.addGlobalDef(HASH_SEED_K0_GLOBAL, true, false, "global i64 0");
        cg.addGlobalDef(HASH_SEED_K1_GLOBAL, true, false, "global i64 0");

        emitHashSplitMix64Helper();
        emitHashTryOsEntropyHelper();
        emitHashEnsureSeedHelper();
        emitHashSetSeedHelper();
        emitHashSeedGetter(HASH_SEED_K0_FN, HASH_SEED_K0_GLOBAL);
        emitHashSeedGetter(HASH_SEED_K1_FN, HASH_SEED_K1_GLOBAL);
        emitSipHash13Helper();
    }

    private void emitHashSplitMix64Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", HASH_SPLITMIX64_FN, "i64 %x", false, true, true)
        );
        String a = fn.nextTemp("a");
        String b = fn.nextTemp("b");
        String c = fn.nextTemp("c");
        String d = fn.nextTemp("d");
        String e = fn.nextTemp("e");
        String f = fn.nextTemp("f");
        String g = fn.nextTemp("g");
        String h = fn.nextTemp("h");
        String r = fn.nextTemp("r");
        fn.emit(a + " = add i64 %x, -7046029254386353131");
        fn.emit(b + " = lshr i64 " + a + ", 30");
        fn.emit(c + " = xor i64 " + a + ", " + b);
        fn.emit(d + " = mul i64 " + c + ", -4658895280553007687");
        fn.emit(e + " = lshr i64 " + d + ", 27");
        fn.emit(f + " = xor i64 " + d + ", " + e);
        fn.emit(g + " = mul i64 " + f + ", -7723592293110705685");
        fn.emit(h + " = lshr i64 " + g + ", 31");
        fn.emit(r + " = xor i64 " + g + ", " + h);
        fn.emitTerminator("ret i64 " + r);
        module.addFunction(fn);
    }

    private void emitHashTryOsEntropyHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", HASH_TRY_OS_ENTROPY_FN, "ptr %buf", false, true, false)
        );
        TargetPlatform platform = cg.targetPlatform();
        if (platform.isWindows()) {
            module.declareExtern("LoadLibraryA", "declare ptr @LoadLibraryA(ptr)");
            module.declareExtern("GetProcAddress", "declare ptr @GetProcAddress(ptr, ptr)");
            StringGlobal bcryptDll = module.internString("bcrypt.dll");
            StringGlobal bcryptSym = module.internString("BCryptGenRandom");
            StringGlobal advDll = module.internString("advapi32.dll");
            StringGlobal rtlSym = module.internString("SystemFunction036");

            String mod1 = fn.nextTemp("bm");
            String hasMod1 = fn.nextTemp("hbm");
            String tryBcFn = fn.nextLabel("hs.bc.fn");
            String tryBcCall = fn.nextLabel("hs.bc.call");
            String tryRtl = fn.nextLabel("hs.rtl");
            String tryRtlFn = fn.nextLabel("hs.rtl.fn");
            String tryRtlCall = fn.nextLabel("hs.rtl.call");
            String okLbl = fn.nextLabel("hs.ok");
            String failLbl = fn.nextLabel("hs.fail");

            fn.emit(mod1 + " = call ptr @LoadLibraryA(ptr " + bcryptDll.globalName() + ")");
            fn.emit(hasMod1 + " = icmp ne ptr " + mod1 + ", null");
            fn.emitTerminator("br i1 " + hasMod1 + ", label %" + tryBcFn + ", label %" + tryRtl);

            fn.startBlock(tryBcFn);
            String bcFn = fn.nextTemp("bcfn");
            String hasBcFn = fn.nextTemp("hbcfn");
            fn.emit(bcFn + " = call ptr @GetProcAddress(ptr " + mod1 + ", ptr " + bcryptSym.globalName() + ")");
            fn.emit(hasBcFn + " = icmp ne ptr " + bcFn + ", null");
            fn.emitTerminator("br i1 " + hasBcFn + ", label %" + tryBcCall + ", label %" + tryRtl);

            fn.startBlock(tryBcCall);
            String bcSt = fn.nextTemp("bcst");
            String bcOk = fn.nextTemp("bcok");
            fn.emit(bcSt + " = call i32 " + bcFn + "(ptr null, ptr %buf, i32 16, i32 2)");
            fn.emit(bcOk + " = icmp sge i32 " + bcSt + ", 0");
            fn.emitTerminator("br i1 " + bcOk + ", label %" + okLbl + ", label %" + tryRtl);

            fn.startBlock(tryRtl);
            String mod2 = fn.nextTemp("am");
            String hasMod2 = fn.nextTemp("ham");
            fn.emit(mod2 + " = call ptr @LoadLibraryA(ptr " + advDll.globalName() + ")");
            fn.emit(hasMod2 + " = icmp ne ptr " + mod2 + ", null");
            fn.emitTerminator("br i1 " + hasMod2 + ", label %" + tryRtlFn + ", label %" + failLbl);

            fn.startBlock(tryRtlFn);
            String rtlFn = fn.nextTemp("rtlfn");
            String hasRtlFn = fn.nextTemp("hrtlfn");
            fn.emit(rtlFn + " = call ptr @GetProcAddress(ptr " + mod2 + ", ptr " + rtlSym.globalName() + ")");
            fn.emit(hasRtlFn + " = icmp ne ptr " + rtlFn + ", null");
            fn.emitTerminator("br i1 " + hasRtlFn + ", label %" + tryRtlCall + ", label %" + failLbl);

            fn.startBlock(tryRtlCall);
            String rtlRes = fn.nextTemp("rtlres");
            String rtlOk = fn.nextTemp("rtlok");
            fn.emit(rtlRes + " = call i8 " + rtlFn + "(ptr %buf, i32 16)");
            fn.emit(rtlOk + " = icmp ne i8 " + rtlRes + ", 0");
            fn.emitTerminator("br i1 " + rtlOk + ", label %" + okLbl + ", label %" + failLbl);

            fn.startBlock(okLbl);
            fn.emitTerminator("ret i1 true");

            fn.startBlock(failLbl);
            fn.emitTerminator("ret i1 false");
        } else if (platform.isLinux()) {
            module.declareExtern("getrandom", "declare i64 @getrandom(ptr, i64, i32)");
            module.declareExtern("__errno_location", "declare ptr @__errno_location()");
            String offAddr = fn.emitEntryAlloca("i64", "off");
            fn.emit("store i64 0, ptr " + offAddr);
            String loopLbl = fn.nextLabel("gr.loop");
            String bodyLbl = fn.nextLabel("gr.body");
            String errLbl = fn.nextLabel("gr.err");
            String okLbl = fn.nextLabel("gr.ok");
            String failLbl = fn.nextLabel("gr.fail");
            fn.emitTerminator("br label %" + loopLbl);

            fn.startBlock(loopLbl);
            String off = fn.nextTemp("off");
            String more = fn.nextTemp("more");
            fn.emit(off + " = load i64, ptr " + offAddr);
            fn.emit(more + " = icmp ult i64 " + off + ", 16");
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + okLbl);

            fn.startBlock(bodyLbl);
            String dst = fn.nextTemp("dst");
            String rem = fn.nextTemp("rem");
            String n = fn.nextTemp("n");
            String pos = fn.nextTemp("pos");
            String nextOff = fn.nextTemp("noff");
            String advLbl = fn.nextLabel("gr.adv");
            fn.emit(dst + " = getelementptr i8, ptr %buf, i64 " + off);
            fn.emit(rem + " = sub i64 16, " + off);
            fn.emit(n + " = call i64 @getrandom(ptr " + dst + ", i64 " + rem + ", i32 0)");
            fn.emit(pos + " = icmp sgt i64 " + n + ", 0");
            fn.emitTerminator("br i1 " + pos + ", label %" + advLbl + ", label %" + errLbl);

            fn.startBlock(errLbl);
            String isNeg = fn.nextTemp("isneg");
            String chkEintrLbl = fn.nextLabel("gr.eintr");
            fn.emit(isNeg + " = icmp slt i64 " + n + ", 0");
            fn.emitTerminator("br i1 " + isNeg + ", label %" + chkEintrLbl + ", label %" + failLbl);

            fn.startBlock(chkEintrLbl);
            String errnoPtr = fn.nextTemp("ep");
            String errnoVal = fn.nextTemp("ev");
            String isEintr = fn.nextTemp("eintr");
            fn.emit(errnoPtr + " = call ptr @__errno_location()");
            fn.emit(errnoVal + " = load i32, ptr " + errnoPtr);
            fn.emit(isEintr + " = icmp eq i32 " + errnoVal + ", 4");
            fn.emitTerminator("br i1 " + isEintr + ", label %" + loopLbl + ", label %" + failLbl);

            fn.startBlock(advLbl);
            fn.emit(nextOff + " = add i64 " + off + ", " + n);
            fn.emit("store i64 " + nextOff + ", ptr " + offAddr);
            fn.emitTerminator("br label %" + loopLbl);

            fn.startBlock(okLbl);
            fn.emitTerminator("ret i1 true");

            fn.startBlock(failLbl);
            fn.emitTerminator("ret i1 false");
        } else if (platform.isMacOs()) {
            module.declareExtern("arc4random_buf", "declare void @arc4random_buf(ptr, i64)");
            fn.emit("call void @arc4random_buf(ptr %buf, i64 16)");
            fn.emitTerminator("ret i1 true");
        } else {
            fn.emitTerminator("ret i1 false");
        }
        module.addFunction(fn);
    }

    private void emitHashEnsureSeedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("void", HASH_ENSURE_SEED_FN, "", false, true, false)
        );
        String st = fn.nextTemp("st");
        String ready = fn.nextTemp("ready");
        String doneLbl = fn.nextLabel("hs.done");
        String slowLbl = fn.nextLabel("hs.slow");
        String initLbl = fn.nextLabel("hs.init");
        String spinLbl = fn.nextLabel("hs.spin");
        String osOkLbl = fn.nextLabel("hs.osok");
        String fallbackLbl = fn.nextLabel("hs.fb");
        String storeLbl = fn.nextLabel("hs.store");

        fn.emit(st + " = load atomic i32, ptr @" + HASH_SEED_STATE_GLOBAL + " acquire, align 4");
        fn.emit(ready + " = icmp eq i32 " + st + ", 2");
        fn.emitTerminator("br i1 " + ready + ", label %" + doneLbl + ", label %" + slowLbl);

        fn.startBlock(slowLbl);
        String cas = fn.nextTemp("cas");
        String won = fn.nextTemp("won");
        fn.emit(cas + " = cmpxchg ptr @" + HASH_SEED_STATE_GLOBAL + ", i32 0, i32 1 acq_rel acquire");
        fn.emit(won + " = extractvalue { i32, i1 } " + cas + ", 1");
        fn.emitTerminator("br i1 " + won + ", label %" + initLbl + ", label %" + spinLbl);

        fn.startBlock(initLbl);
        String buf = fn.emitEntryAlloca("[16 x i8]", "seedbuf");
        String osOk = fn.nextTemp("osok");
        fn.emit(osOk + " = call i1 @" + HASH_TRY_OS_ENTROPY_FN + "(ptr " + buf + ")");
        fn.emitTerminator("br i1 " + osOk + ", label %" + osOkLbl + ", label %" + fallbackLbl);

        fn.startBlock(osOkLbl);
        String p1 = fn.nextTemp("p1");
        String ok0 = fn.nextTemp("ok0");
        String ok1 = fn.nextTemp("ok1");
        fn.emit(ok0 + " = load i64, ptr " + buf + ", align 1");
        fn.emit(p1 + " = getelementptr i8, ptr " + buf + ", i64 8");
        fn.emit(ok1 + " = load i64, ptr " + p1 + ", align 1");
        fn.emitTerminator("br label %" + storeLbl);

        // Level 3 OS-free fallback: ASLR (stack + static + code) + CPU cycle counter (x86_64) -> SplitMix64
        fn.startBlock(fallbackLbl);
        String sAddr = fn.nextTemp("sa");
        String gAddr = fn.nextTemp("ga");
        String fAddr = fn.nextTemp("fa");
        String cyc = fn.nextTemp("cyc");
        fn.emit(sAddr + " = ptrtoint ptr " + buf + " to i64");
        fn.emit(gAddr + " = ptrtoint ptr @" + HASH_SEED_STATE_GLOBAL + " to i64");
        fn.emit(fAddr + " = ptrtoint ptr @" + HASH_ENSURE_SEED_FN + " to i64");
        if (cg.targetPlatform().arch() == TargetPlatform.Arch.X86_64) {
            module.declareExtern("llvm.readcyclecounter", "declare i64 @llvm.readcyclecounter()");
            fn.emit(cyc + " = call i64 @llvm.readcyclecounter()");
        } else {
            fn.emit(cyc + " = add i64 " + sAddr + ", 2611923443488327891");
        }
        String m1 = fn.nextTemp("m1");
        String m2 = fn.nextTemp("m2");
        String fb0 = fn.nextTemp("fb0");
        String fb1 = fn.nextTemp("fb1");
        fn.emit(m1 + " = xor i64 " + sAddr + ", " + cyc);
        fn.emit(fb0 + " = call i64 @" + HASH_SPLITMIX64_FN + "(i64 " + m1 + ")");
        fn.emit(m2 + " = xor i64 " + gAddr + ", " + fAddr);
        String m3 = fn.nextTemp("m3");
        fn.emit(m3 + " = xor i64 " + m2 + ", " + fb0);
        fn.emit(fb1 + " = call i64 @" + HASH_SPLITMIX64_FN + "(i64 " + m3 + ")");
        fn.emitTerminator("br label %" + storeLbl);

        fn.startBlock(storeLbl);
        String raw0 = fn.nextTemp("rk0");
        String raw1 = fn.nextTemp("rk1");
        String both = fn.nextTemp("both");
        String isZero = fn.nextTemp("isz");
        String final0 = fn.nextTemp("fk0");
        fn.emit(raw0 + " = phi i64 [ " + ok0 + ", %" + osOkLbl + " ], [ " + fb0 + ", %" + fallbackLbl + " ]");
        fn.emit(raw1 + " = phi i64 [ " + ok1 + ", %" + osOkLbl + " ], [ " + fb1 + ", %" + fallbackLbl + " ]");
        fn.emit(both + " = or i64 " + raw0 + ", " + raw1);
        fn.emit(isZero + " = icmp eq i64 " + both + ", 0");
        fn.emit(final0 + " = select i1 " + isZero + ", i64 8317987319222330741, i64 " + raw0);
        fn.emit("store i64 " + final0 + ", ptr @" + HASH_SEED_K0_GLOBAL);
        fn.emit("store i64 " + raw1 + ", ptr @" + HASH_SEED_K1_GLOBAL);
        fn.emit("store atomic i32 2, ptr @" + HASH_SEED_STATE_GLOBAL + " release, align 4");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(spinLbl);
        String wst = fn.nextTemp("wst");
        String wready = fn.nextTemp("wready");
        fn.emit(wst + " = load atomic i32, ptr @" + HASH_SEED_STATE_GLOBAL + " acquire, align 4");
        fn.emit(wready + " = icmp eq i32 " + wst + ", 2");
        fn.emitTerminator("br i1 " + wready + ", label %" + doneLbl + ", label %" + spinLbl);

        fn.startBlock(doneLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitHashSetSeedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i1", HASH_SET_SEED_FN, "i64 %k0, i64 %k1", false, true, false)
        );
        String cas = fn.nextTemp("cas");
        String won = fn.nextTemp("won");
        String setLbl = fn.nextLabel("hset.ok");
        String failLbl = fn.nextLabel("hset.fail");
        fn.emit(cas + " = cmpxchg ptr @" + HASH_SEED_STATE_GLOBAL + ", i32 0, i32 1 acq_rel acquire");
        fn.emit(won + " = extractvalue { i32, i1 } " + cas + ", 1");
        fn.emitTerminator("br i1 " + won + ", label %" + setLbl + ", label %" + failLbl);

        fn.startBlock(setLbl);
        fn.emit("store i64 %k0, ptr @" + HASH_SEED_K0_GLOBAL);
        fn.emit("store i64 %k1, ptr @" + HASH_SEED_K1_GLOBAL);
        fn.emit("store atomic i32 2, ptr @" + HASH_SEED_STATE_GLOBAL + " release, align 4");
        fn.emitTerminator("ret i1 true");

        fn.startBlock(failLbl);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitHashSeedGetter(String fnName, String globalName) {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", fnName, "", false, true, true)
        );
        fn.emit("call void @" + HASH_ENSURE_SEED_FN + "()");
        String val = fn.nextTemp("k");
        fn.emit(val + " = load i64, ptr @" + globalName);
        fn.emitTerminator("ret i64 " + val);
        module.addFunction(fn);
    }

    private static String emitRotl64(FunctionBuilder fn, String val, int bits) {
        String l = fn.nextTemp("rl");
        String r = fn.nextTemp("rr");
        String res = fn.nextTemp("rot");
        fn.emit(l + " = shl i64 " + val + ", " + bits);
        fn.emit(r + " = lshr i64 " + val + ", " + (64 - bits));
        fn.emit(res + " = or i64 " + l + ", " + r);
        return res;
    }

    private static String[] emitSipRound(FunctionBuilder fn, String v0, String v1, String v2, String v3) {
        String a0 = fn.nextTemp("s0");
        fn.emit(a0 + " = add i64 " + v0 + ", " + v1);
        String r1 = emitRotl64(fn, v1, 13);
        String x1 = fn.nextTemp("s1");
        fn.emit(x1 + " = xor i64 " + r1 + ", " + a0);
        String r0 = emitRotl64(fn, a0, 32);

        String a2 = fn.nextTemp("s2");
        fn.emit(a2 + " = add i64 " + v2 + ", " + v3);
        String r3 = emitRotl64(fn, v3, 16);
        String x3 = fn.nextTemp("s3");
        fn.emit(x3 + " = xor i64 " + r3 + ", " + a2);

        String b0 = fn.nextTemp("s4");
        fn.emit(b0 + " = add i64 " + r0 + ", " + x3);
        String r3b = emitRotl64(fn, x3, 21);
        String x3b = fn.nextTemp("s5");
        fn.emit(x3b + " = xor i64 " + r3b + ", " + b0);

        String b2 = fn.nextTemp("s6");
        fn.emit(b2 + " = add i64 " + a2 + ", " + x1);
        String r1b = emitRotl64(fn, x1, 17);
        String x1b = fn.nextTemp("s7");
        fn.emit(x1b + " = xor i64 " + r1b + ", " + b2);
        String r2 = emitRotl64(fn, b2, 32);

        return new String[]{b0, x1b, r2, x3b};
    }

    private void emitSipHash13Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader("i64", SIPHASH13_FN, "ptr %p, i64 %len, i64 %k0, i64 %k1", false, true, false)
        );
        String v0a = fn.emitEntryAlloca("i64", "v0");
        String v1a = fn.emitEntryAlloca("i64", "v1");
        String v2a = fn.emitEntryAlloca("i64", "v2");
        String v3a = fn.emitEntryAlloca("i64", "v3");
        String offA = fn.emitEntryAlloca("i64", "off");
        String tailA = fn.emitEntryAlloca("i64", "tail");

        String i0 = fn.nextTemp("iv0");
        String i1 = fn.nextTemp("iv1");
        String i2 = fn.nextTemp("iv2");
        String i3 = fn.nextTemp("iv3");
        fn.emit(i0 + " = xor i64 %k0, 8317987319222330741");
        fn.emit(i1 + " = xor i64 %k1, 7237128888997146477");
        fn.emit(i2 + " = xor i64 %k0, 7816392313619706465");
        fn.emit(i3 + " = xor i64 %k1, 8387220255154660723");
        fn.emit("store i64 " + i0 + ", ptr " + v0a);
        fn.emit("store i64 " + i1 + ", ptr " + v1a);
        fn.emit("store i64 " + i2 + ", ptr " + v2a);
        fn.emit("store i64 " + i3 + ", ptr " + v3a);
        fn.emit("store i64 0, ptr " + offA);

        String fullEnd = fn.nextTemp("fend");
        fn.emit(fullEnd + " = and i64 %len, -8");

        String blkCond = fn.nextLabel("sh.bcond");
        String blkBody = fn.nextLabel("sh.bbody");
        String tailInit = fn.nextLabel("sh.tinit");
        String tailCond = fn.nextLabel("sh.tcond");
        String tailBody = fn.nextLabel("sh.tbody");
        String finLbl = fn.nextLabel("sh.fin");

        fn.emitTerminator("br label %" + blkCond);

        // Full 8-byte blocks
        fn.startBlock(blkCond);
        String off = fn.nextTemp("off");
        String hasBlk = fn.nextTemp("hb");
        fn.emit(off + " = load i64, ptr " + offA);
        fn.emit(hasBlk + " = icmp ult i64 " + off + ", " + fullEnd);
        fn.emitTerminator("br i1 " + hasBlk + ", label %" + blkBody + ", label %" + tailInit);

        fn.startBlock(blkBody);
        String mPtr = fn.nextTemp("mp");
        String m = fn.nextTemp("m");
        String lv0 = fn.nextTemp("lv0");
        String lv1 = fn.nextTemp("lv1");
        String lv2 = fn.nextTemp("lv2");
        String lv3 = fn.nextTemp("lv3");
        String lv3m = fn.nextTemp("lv3m");
        fn.emit(mPtr + " = getelementptr i8, ptr %p, i64 " + off);
        fn.emit(m + " = load i64, ptr " + mPtr + ", align 1");
        fn.emit(lv0 + " = load i64, ptr " + v0a);
        fn.emit(lv1 + " = load i64, ptr " + v1a);
        fn.emit(lv2 + " = load i64, ptr " + v2a);
        fn.emit(lv3 + " = load i64, ptr " + v3a);
        fn.emit(lv3m + " = xor i64 " + lv3 + ", " + m);
        String[] r = emitSipRound(fn, lv0, lv1, lv2, lv3m);
        String nv0 = fn.nextTemp("nv0");
        fn.emit(nv0 + " = xor i64 " + r[0] + ", " + m);
        fn.emit("store i64 " + nv0 + ", ptr " + v0a);
        fn.emit("store i64 " + r[1] + ", ptr " + v1a);
        fn.emit("store i64 " + r[2] + ", ptr " + v2a);
        fn.emit("store i64 " + r[3] + ", ptr " + v3a);
        String noff = fn.nextTemp("noff");
        fn.emit(noff + " = add i64 " + off + ", 8");
        fn.emit("store i64 " + noff + ", ptr " + offA);
        fn.emitTerminator("br label %" + blkCond);

        // Tail 0..7 bytes + length byte in top 8 bits
        fn.startBlock(tailInit);
        String lenLo = fn.nextTemp("llo");
        String bInit = fn.nextTemp("bi");
        String jAddr = fn.emitEntryAlloca("i64", "j");
        String remLen = fn.nextTemp("rlen");
        fn.emit(lenLo + " = and i64 %len, 255");
        fn.emit(bInit + " = shl i64 " + lenLo + ", 56");
        fn.emit("store i64 " + bInit + ", ptr " + tailA);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emit(remLen + " = and i64 %len, 7");
        fn.emitTerminator("br label %" + tailCond);

        fn.startBlock(tailCond);
        String j = fn.nextTemp("j");
        String hasTail = fn.nextTemp("ht");
        fn.emit(j + " = load i64, ptr " + jAddr);
        fn.emit(hasTail + " = icmp ult i64 " + j + ", " + remLen);
        fn.emitTerminator("br i1 " + hasTail + ", label %" + tailBody + ", label %" + finLbl);

        fn.startBlock(tailBody);
        String idx = fn.nextTemp("ti");
        String bp = fn.nextTemp("tbp");
        String bv = fn.nextTemp("tbv");
        String b64 = fn.nextTemp("tb64");
        String sh = fn.nextTemp("tsh");
        String sv = fn.nextTemp("tsv");
        String curB = fn.nextTemp("cb");
        String nxtB = fn.nextTemp("nb");
        String nxtJ = fn.nextTemp("nj");
        fn.emit(idx + " = add i64 " + fullEnd + ", " + j);
        fn.emit(bp + " = getelementptr i8, ptr %p, i64 " + idx);
        fn.emit(bv + " = load i8, ptr " + bp);
        fn.emit(b64 + " = zext i8 " + bv + " to i64");
        fn.emit(sh + " = shl i64 " + j + ", 3");
        fn.emit(sv + " = shl i64 " + b64 + ", " + sh);
        fn.emit(curB + " = load i64, ptr " + tailA);
        fn.emit(nxtB + " = or i64 " + curB + ", " + sv);
        fn.emit("store i64 " + nxtB + ", ptr " + tailA);
        fn.emit(nxtJ + " = add i64 " + j + ", 1");
        fn.emit("store i64 " + nxtJ + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + tailCond);

        // Final compression + 3 finalization rounds
        fn.startBlock(finLbl);
        String bFin = fn.nextTemp("bfin");
        String fv0 = fn.nextTemp("fv0");
        String fv1 = fn.nextTemp("fv1");
        String fv2 = fn.nextTemp("fv2");
        String fv3 = fn.nextTemp("fv3");
        String fv3b = fn.nextTemp("fv3b");
        fn.emit(bFin + " = load i64, ptr " + tailA);
        fn.emit(fv0 + " = load i64, ptr " + v0a);
        fn.emit(fv1 + " = load i64, ptr " + v1a);
        fn.emit(fv2 + " = load i64, ptr " + v2a);
        fn.emit(fv3 + " = load i64, ptr " + v3a);
        fn.emit(fv3b + " = xor i64 " + fv3 + ", " + bFin);
        String[] s = emitSipRound(fn, fv0, fv1, fv2, fv3b);
        String sv0 = fn.nextTemp("sv0");
        String sv2 = fn.nextTemp("sv2");
        fn.emit(sv0 + " = xor i64 " + s[0] + ", " + bFin);
        fn.emit(sv2 + " = xor i64 " + s[2] + ", 255");
        s = emitSipRound(fn, sv0, s[1], sv2, s[3]);
        s = emitSipRound(fn, s[0], s[1], s[2], s[3]);
        s = emitSipRound(fn, s[0], s[1], s[2], s[3]);
        String x01 = fn.nextTemp("x01");
        String x23 = fn.nextTemp("x23");
        String outHash = fn.nextTemp("hout");
        fn.emit(x01 + " = xor i64 " + s[0] + ", " + s[1]);
        fn.emit(x23 + " = xor i64 " + s[2] + ", " + s[3]);
        fn.emit(outHash + " = xor i64 " + x01 + ", " + x23);
        fn.emitTerminator("ret i64 " + outHash);
        module.addFunction(fn);
    }


    void emitIntToStringHelper(String fnName, String intType, int bufSize, boolean signed) {
        runtime.requireArcRuntime();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + fnName + "(" + intType + " %val)"
        );
        String tmp = fn.emitEntryAlloca("[" + bufSize + " x i8]", "tmp");
        String curAddr = fn.emitEntryAlloca(intType, "cur");
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        String isNeg = null;
        if (signed) {
            isNeg = fn.nextTemp("isneg");
            String neg = fn.nextTemp("neg");
            String mag = fn.nextTemp("mag");
            fn.emit(isNeg + " = icmp slt " + intType + " %val, 0");
            fn.emit(neg + " = sub " + intType + " 0, %val");
            fn.emit(mag + " = select i1 " + isNeg + ", " + intType + " " + neg + ", " + intType + " %val");
            fn.emit("store " + intType + " " + mag + ", ptr " + curAddr);
        } else {
            fn.emit("store " + intType + " %val, ptr " + curAddr);
        }
        fn.emit("store i64 0, ptr " + lenAddr);

        String loopLbl = fn.nextLabel("digits");
        String signLbl = fn.nextLabel("sign");
        String revInitLbl = fn.nextLabel("rev.init");

        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String q = fn.nextTemp("q");
        String r = fn.nextTemp("r");
        String r8 = fn.nextTemp("r8");
        String digit = fn.nextTemp("dig");
        String len = fn.nextTemp("l");
        String dstTmp = fn.nextTemp("tp");
        String nextLen = fn.nextTemp("nl");
        String cont = fn.nextTemp("cont");
        fn.emit(cur + " = load " + intType + ", ptr " + curAddr);
        fn.emit(q + " = udiv " + intType + " " + cur + ", 10");
        fn.emit(r + " = urem " + intType + " " + cur + ", 10");
        fn.emit(r8 + " = trunc " + intType + " " + r + " to i8");
        fn.emit(digit + " = add i8 " + r8 + ", 48");
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(dstTmp + " = getelementptr i8, ptr " + tmp + ", i64 " + len);
        fn.emit("store i8 " + digit + ", ptr " + dstTmp);
        fn.emit(nextLen + " = add i64 " + len + ", 1");
        fn.emit("store i64 " + nextLen + ", ptr " + lenAddr);
        fn.emit("store " + intType + " " + q + ", ptr " + curAddr);
        fn.emit(cont + " = icmp ne " + intType + " " + q + ", 0");
        fn.emitTerminator("br i1 " + cont + ", label %" + loopLbl + ", label %" + (signed ? signLbl : revInitLbl));

        if (signed) {
            fn.startBlock(signLbl);
            String addSignLbl = fn.nextLabel("addsign");
            fn.emitTerminator("br i1 " + isNeg + ", label %" + addSignLbl + ", label %" + revInitLbl);

            fn.startBlock(addSignLbl);
            String sl = fn.nextTemp("sl");
            String sp = fn.nextTemp("sp");
            String sl2 = fn.nextTemp("sl2");
            fn.emit(sl + " = load i64, ptr " + lenAddr);
            fn.emit(sp + " = getelementptr i8, ptr " + tmp + ", i64 " + sl);
            fn.emit("store i8 45, ptr " + sp);
            fn.emit(sl2 + " = add i64 " + sl + ", 1");
            fn.emit("store i64 " + sl2 + ", ptr " + lenAddr);
            fn.emitTerminator("br label %" + revInitLbl);
        }

        fn.startBlock(revInitLbl);
        String finalLen = fn.nextTemp("flen");
        fn.emit(finalLen + " = load i64, ptr " + lenAddr);
        emitReverseCopyAndReturnSlice(fn, tmp, finalLen, bufSize, idxAddr);
        module.addFunction(fn);
    }


    void emitPtrToStringHelper() {
        runtime.requireArcRuntime();
        StringGlobal nul = module.internString("null");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr %p)"
        );
        String tmp = fn.emitEntryAlloca("[24 x i8]", "tmp");
        String curAddr = fn.emitEntryAlloca("i64", "cur");
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("p.null");
        String hexInitLbl = fn.nextLabel("p.hexinit");
        String hexLoopLbl = fn.nextLabel("p.hexloop");
        String revInitLbl = fn.nextLabel("p.revinit");

        fn.emit(isNull + " = icmp eq ptr %p, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + hexInitLbl);

        fn.startBlock(nullLbl);
        LlvmValue nulStr = buildConstantStringValue(nul, fn);
        fn.emitTerminator("ret " + nulStr.typed());

        fn.startBlock(hexInitLbl);
        String pi = fn.nextTemp("pi");
        fn.emit(pi + " = ptrtoint ptr %p to i64");
        fn.emit("store i64 " + pi + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + lenAddr);
        fn.emitTerminator("br label %" + hexLoopLbl);

        fn.startBlock(hexLoopLbl);
        String cur = fn.nextTemp("c");
        String nib = fn.nextTemp("nib");
        String nib8 = fn.nextTemp("nib8");
        String lt10 = fn.nextTemp("lt10");
        String dDec = fn.nextTemp("ddec");
        String dHex = fn.nextTemp("dhex");
        String ch = fn.nextTemp("ch");
        String len = fn.nextTemp("l");
        String tp = fn.nextTemp("tp");
        String nextLen = fn.nextTemp("nl");
        String nextCur = fn.nextTemp("nc");
        String cont = fn.nextTemp("cont");
        fn.emit(cur + " = load i64, ptr " + curAddr);
        fn.emit(nib + " = and i64 " + cur + ", 15");
        fn.emit(nib8 + " = trunc i64 " + nib + " to i8");
        fn.emit(lt10 + " = icmp ult i8 " + nib8 + ", 10");
        fn.emit(dDec + " = add i8 " + nib8 + ", 48");
        fn.emit(dHex + " = add i8 " + nib8 + ", 87");
        fn.emit(ch + " = select i1 " + lt10 + ", i8 " + dDec + ", i8 " + dHex);
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(tp + " = getelementptr i8, ptr " + tmp + ", i64 " + len);
        fn.emit("store i8 " + ch + ", ptr " + tp);
        fn.emit(nextLen + " = add i64 " + len + ", 1");
        fn.emit("store i64 " + nextLen + ", ptr " + lenAddr);
        fn.emit(nextCur + " = lshr i64 " + cur + ", 4");
        fn.emit("store i64 " + nextCur + ", ptr " + curAddr);
        fn.emit(cont + " = icmp ne i64 " + nextCur + ", 0");
        fn.emitTerminator("br i1 " + cont + ", label %" + hexLoopLbl + ", label %" + revInitLbl);

        fn.startBlock(revInitLbl);
        String l0 = fn.nextTemp("l0");
        String px = fn.nextTemp("px");
        String l1 = fn.nextTemp("l1");
        String p0 = fn.nextTemp("p0");
        String finalLen = fn.nextTemp("flen");
        fn.emit(l0 + " = load i64, ptr " + lenAddr);
        fn.emit(px + " = getelementptr i8, ptr " + tmp + ", i64 " + l0);
        fn.emit("store i8 120, ptr " + px);
        fn.emit(l1 + " = add i64 " + l0 + ", 1");
        fn.emit(p0 + " = getelementptr i8, ptr " + tmp + ", i64 " + l1);
        fn.emit("store i8 48, ptr " + p0);
        fn.emit(finalLen + " = add i64 " + l0 + ", 2");
        emitReverseCopyAndReturnSlice(fn, tmp, finalLen, 24, idxAddr);
        module.addFunction(fn);
    }


    private void emitReverseCopyAndReturnSlice(
            FunctionBuilder fn,
            String tmpBuf,
            String finalLen,
            int allocBytes,
            String idxAddr
    ) {
        String revCondLbl = fn.nextLabel("rev.cond");
        String revBodyLbl = fn.nextLabel("rev.body");
        String doneLbl = fn.nextLabel("done");

        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 " + allocBytes + ", ptr null)");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(revCondLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + finalLen);
        fn.emitTerminator("br i1 " + cmp + ", label %" + revBodyLbl + ", label %" + doneLbl);

        fn.startBlock(revBodyLbl);
        String lastIdx = fn.nextTemp("li");
        String srcIdx = fn.nextTemp("si");
        String srcPtr = fn.nextTemp("srcp");
        String ch = fn.nextTemp("ch");
        String dstPtr = fn.nextTemp("dstp");
        String nextI = fn.nextTemp("ni");
        fn.emit(lastIdx + " = sub i64 " + finalLen + ", 1");
        fn.emit(srcIdx + " = sub i64 " + lastIdx + ", " + i);
        fn.emit(srcPtr + " = getelementptr i8, ptr " + tmpBuf + ", i64 " + srcIdx);
        fn.emit(ch + " = load i8, ptr " + srcPtr);
        fn.emit(dstPtr + " = getelementptr i8, ptr " + buf + ", i64 " + i);
        fn.emit("store i8 " + ch + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(doneLbl);
        String nulPtr = fn.nextTemp("nul");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, finalLen, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
    }


    void emitCharToStringHelper() {
        runtime.requireArcRuntime();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 %cp)"
        );
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 5, ptr null)");

        String c1Lbl = fn.nextLabel("utf1");
        String chk2Lbl = fn.nextLabel("chk2");
        String c2Lbl = fn.nextLabel("utf2");
        String chk3Lbl = fn.nextLabel("chk3");
        String c3Lbl = fn.nextLabel("utf3");
        String c4Lbl = fn.nextLabel("utf4");
        String doneLbl = fn.nextLabel("done");

        String le7f = fn.nextTemp("le7f");
        fn.emit(le7f + " = icmp ule i32 %cp, 127");
        fn.emitTerminator("br i1 " + le7f + ", label %" + c1Lbl + ", label %" + chk2Lbl);

        fn.startBlock(c1Lbl);
        String b10 = fn.nextTemp("b");
        fn.emit(b10 + " = trunc i32 %cp to i8");
        fn.emit("store i8 " + b10 + ", ptr " + buf);
        fn.emit("store i64 1, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(chk2Lbl);
        String le7ff = fn.nextTemp("le7ff");
        fn.emit(le7ff + " = icmp ule i32 %cp, 2047");
        fn.emitTerminator("br i1 " + le7ff + ", label %" + c2Lbl + ", label %" + chk3Lbl);

        fn.startBlock(c2Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 6, 0x1F, 0xC0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 2, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(chk3Lbl);
        String leffff = fn.nextTemp("leffff");
        fn.emit(leffff + " = icmp ule i32 %cp, 65535");
        fn.emitTerminator("br i1 " + leffff + ", label %" + c3Lbl + ", label %" + c4Lbl);

        fn.startBlock(c3Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 12, 0x0F, 0xE0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 6, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 2, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 3, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(c4Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 18, 0x07, 0xF0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 12, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 2, "%cp", 6, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 3, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 4, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String len = fn.nextTemp("len");
        String nul = fn.nextTemp("nul");
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(nul + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nul);
        String packed = packSlice(fn, buf, len, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    private void emitUtf8StoreByte(FunctionBuilder fn, String buf, int offset, String cp, int shift, int mask, int prefix) {
        String shifted = cp;
        if (shift > 0) {
            shifted = fn.nextTemp("sh");
            fn.emit(shifted + " = lshr i32 " + cp + ", " + shift);
        }
        String masked = fn.nextTemp("mk");
        String combined = fn.nextTemp("cb");
        String b = fn.nextTemp("b");
        String p = fn.nextTemp("p");
        fn.emit(masked + " = and i32 " + shifted + ", " + mask);
        fn.emit(combined + " = or i32 " + masked + ", " + prefix);
        fn.emit(b + " = trunc i32 " + combined + " to i8");
        fn.emit(p + " = getelementptr i8, ptr " + buf + ", i64 " + offset);
        fn.emit("store i8 " + b + ", ptr " + p);
    }


    void emitF64ToStringHelper() {
        runtime.requireArcRuntime();
        module.declareExtern("snprintf", "declare i32 @snprintf(ptr, i64, ptr, ...)");
        StringGlobal fmt = module.internString("%g");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double %val)"
        );
        String buf = fn.nextTemp("buf");
        String n = fn.nextTemp("n");
        String neg = fn.nextTemp("neg");
        String clamped = fn.nextTemp("cl");
        String len = fn.nextTemp("len");
        fn.emit(buf + " = call ptr @" + ARC_ALLOC_UNINIT_FN + "(i64 64, ptr null)");
        fn.emit(n + " = call i32 (ptr, i64, ptr, ...) @snprintf(ptr " + buf + ", i64 64, ptr " + fmt.globalName() + ", double %val)");
        fn.emit(neg + " = icmp slt i32 " + n + ", 0");
        fn.emit(clamped + " = select i1 " + neg + ", i32 0, i32 " + n);
        fn.emit(len + " = zext i32 " + clamped + " to i64");
        String packed = packSlice(fn, buf, len, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    void emitParseIntHelper(String fnName, boolean signed) {
        String sig = signed
                ? "define internal i128 @" + fnName + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i128 %minVal, i128 %maxVal)"
                : "define internal i128 @" + fnName + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i128 %maxVal)";
        FunctionBuilder fn = new FunctionBuilder(sig);

        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String accAddr = fn.emitEntryAlloca("i128", "acc");
        String negAddr = fn.emitEntryAlloca("i1", "isneg");
        String limAddr = fn.emitEntryAlloca("i128", "lim");

        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isEmpty = fn.nextTemp("empty");
        String failLbl = fn.nextLabel("pi.fail");
        String startLbl = fn.nextLabel("pi.start");
        String chkSignLbl = fn.nextLabel("pi.chksign");
        String setNegLbl = fn.nextLabel("pi.setneg");
        String chkPlusLbl = fn.nextLabel("pi.chkplus");
        String setPlusLbl = fn.nextLabel("pi.setplus");
        String chkDigitsLbl = fn.nextLabel("pi.chkdig");
        String loopLbl = fn.nextLabel("pi.loop");
        String digOkLbl = fn.nextLabel("pi.digok");
        String ovfOkLbl = fn.nextLabel("pi.ovfok");
        String doneLbl = fn.nextLabel("pi.done");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isEmpty + " = icmp eq i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + failLbl + ", label %" + startLbl);

        fn.startBlock(startLbl);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i128 0, ptr " + accAddr);
        fn.emit("store i1 false, ptr " + negAddr);
        fn.emit("store i128 %maxVal, ptr " + limAddr);
        fn.emitTerminator("br label %" + chkSignLbl);

        fn.startBlock(chkSignLbl);
        String c0 = fn.nextTemp("c0");
        fn.emit(c0 + " = load i8, ptr " + ptr);
        if (signed) {
            String isMinus = fn.nextTemp("ismin");
            fn.emit(isMinus + " = icmp eq i8 " + c0 + ", 45");
            fn.emitTerminator("br i1 " + isMinus + ", label %" + setNegLbl + ", label %" + chkPlusLbl);

            fn.startBlock(setNegLbl);
            String negLim = fn.nextTemp("neglim");
            fn.emit(negLim + " = sub i128 0, %minVal");
            fn.emit("store i1 true, ptr " + negAddr);
            fn.emit("store i128 " + negLim + ", ptr " + limAddr);
            fn.emit("store i64 1, ptr " + idxAddr);
            fn.emitTerminator("br label %" + chkDigitsLbl);
        } else {
            fn.emitTerminator("br label %" + chkPlusLbl);
        }

        fn.startBlock(chkPlusLbl);
        String isPlus = fn.nextTemp("isplus");
        fn.emit(isPlus + " = icmp eq i8 " + c0 + ", 43");
        fn.emitTerminator("br i1 " + isPlus + ", label %" + setPlusLbl + ", label %" + chkDigitsLbl);

        fn.startBlock(setPlusLbl);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + chkDigitsLbl);

        fn.startBlock(chkDigitsLbl);
        String startIdx = fn.nextTemp("sidx");
        String hasDig = fn.nextTemp("hasdig");
        fn.emit(startIdx + " = load i64, ptr " + idxAddr);
        fn.emit(hasDig + " = icmp ult i64 " + startIdx + ", " + len);
        fn.emitTerminator("br i1 " + hasDig + ", label %" + loopLbl + ", label %" + failLbl);

        fn.startBlock(loopLbl);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("more");
        String bodyLbl = fn.nextLabel("pi.body");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(more + " = icmp ult i64 " + i + ", " + len);
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String cp = fn.nextTemp("cp");
        String ch = fn.nextTemp("ch");
        String ge0 = fn.nextTemp("ge0");
        String le9 = fn.nextTemp("le9");
        String isDig = fn.nextTemp("isdig");
        fn.emit(cp + " = getelementptr i8, ptr " + ptr + ", i64 " + i);
        fn.emit(ch + " = load i8, ptr " + cp);
        fn.emit(ge0 + " = icmp uge i8 " + ch + ", 48");
        fn.emit(le9 + " = icmp ule i8 " + ch + ", 57");
        fn.emit(isDig + " = and i1 " + ge0 + ", " + le9);
        fn.emitTerminator("br i1 " + isDig + ", label %" + digOkLbl + ", label %" + failLbl);

        fn.startBlock(digOkLbl);
        String d8 = fn.nextTemp("d8");
        String d128 = fn.nextTemp("d128");
        String lim = fn.nextTemp("lv");
        String dGtLim = fn.nextTemp("dgtl");
        String limMd = fn.nextTemp("lmd");
        String limDiv10 = fn.nextTemp("ld10");
        String acc = fn.nextTemp("acc");
        String accGt = fn.nextTemp("agt");
        String ovf = fn.nextTemp("ovf");
        fn.emit(d8 + " = sub i8 " + ch + ", 48");
        fn.emit(d128 + " = zext i8 " + d8 + " to i128");
        fn.emit(lim + " = load i128, ptr " + limAddr);
        fn.emit(dGtLim + " = icmp ugt i128 " + d128 + ", " + lim);
        fn.emit(limMd + " = sub i128 " + lim + ", " + d128);
        fn.emit(limDiv10 + " = udiv i128 " + limMd + ", 10");
        fn.emit(acc + " = load i128, ptr " + accAddr);
        fn.emit(accGt + " = icmp ugt i128 " + acc + ", " + limDiv10);
        fn.emit(ovf + " = or i1 " + dGtLim + ", " + accGt);
        fn.emitTerminator("br i1 " + ovf + ", label %" + failLbl + ", label %" + ovfOkLbl);

        fn.startBlock(ovfOkLbl);
        String acc10 = fn.nextTemp("a10");
        String nacc = fn.nextTemp("nacc");
        String ni = fn.nextTemp("ni");
        fn.emit(acc10 + " = mul i128 " + acc + ", 10");
        fn.emit(nacc + " = add i128 " + acc10 + ", " + d128);
        fn.emit("store i128 " + nacc + ", ptr " + accAddr);
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(doneLbl);
        String finAcc = fn.nextTemp("facc");
        fn.emit(finAcc + " = load i128, ptr " + accAddr);
        if (signed) {
            String isN = fn.nextTemp("isn");
            String negAcc = fn.nextTemp("negacc");
            String res = fn.nextTemp("res");
            fn.emit(isN + " = load i1, ptr " + negAddr);
            fn.emit(negAcc + " = sub i128 0, " + finAcc);
            fn.emit(res + " = select i1 " + isN + ", i128 " + negAcc + ", i128 " + finAcc);
            fn.emitTerminator("ret i128 " + res);
        } else {
            fn.emitTerminator("ret i128 " + finAcc);
        }

        fn.startBlock(failLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Invalid integer format or overflow", fn);
        module.addFunction(fn);
    }


    void emitParseBoolHelper() {
        StringGlobal trueStr = module.internString("true");
        StringGlobal falseStr = module.internString("false");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + PARSE_BOOL_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        LlvmValue tv = buildConstantStringValue(trueStr, fn);
        LlvmValue fv = buildConstantStringValue(falseStr, fn);
        String isT = fn.nextTemp("ist");
        String retTLbl = fn.nextLabel("pb.t");
        String chkFLbl = fn.nextLabel("pb.chkf");
        String retFLbl = fn.nextLabel("pb.f");
        String failLbl = fn.nextLabel("pb.fail");

        fn.emit(isT + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, " + tv.typed() + ")");
        fn.emitTerminator("br i1 " + isT + ", label %" + retTLbl + ", label %" + chkFLbl);

        fn.startBlock(retTLbl);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(chkFLbl);
        String isF = fn.nextTemp("isf");
        fn.emit(isF + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, " + fv.typed() + ")");
        fn.emitTerminator("br i1 " + isF + ", label %" + retFLbl + ", label %" + failLbl);

        fn.startBlock(retFLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(failLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Invalid boolean format", fn);
        module.addFunction(fn);
    }


    void emitSliceToStringHelper() {
        StringGlobal prefix = module.internString("slice[length: ");
        StringGlobal suffix = module.internString("]");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + SLICE_TO_STR_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String len = fn.nextTemp("len");
        String lenStr = fn.nextTemp("lstr");
        String part1 = fn.nextTemp("p1");
        String full = fn.nextTemp("full");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(lenStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + U64_TO_STR_FN + "(i64 " + len + ")");
        LlvmValue preVal = buildConstantStringValue(prefix, fn);
        LlvmValue sufVal = buildConstantStringValue(suffix, fn);
        fn.emit(part1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + preVal.typed() + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + lenStr + ")");
        fn.emit(full + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + part1 + ", " + sufVal.typed() + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + full);
        module.addFunction(fn);
    }

    /**
     * Zero-copy UTF-8 scalar decoder for {@code for (var c : str)} loops.
     * Precondition: {@code %pos < %len}.
     * Returns {@code { i32 codepoint, i64 nextBytePos }} (always advances by at least 1 byte;
     * invalid/overlong/surrogate sequences yield {@code U+FFFD} and advance by 1 byte).
     */
    void emitStrUtf8NextHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal { i32, i64 } @" + STR_UTF8_NEXT_FN + "(ptr %buf, i64 %len, i64 %pos)"
        );
        String p0 = fn.nextTemp("p0");
        String b0Raw = fn.nextTemp("b0r");
        String b0 = fn.nextTemp("b0");
        String next1 = fn.nextTemp("n1");
        String isAscii = fn.nextTemp("isasc");

        String asciiLbl = fn.nextLabel("u8.asc");
        String chk2Lbl = fn.nextLabel("u8.chk2");
        String len2Lbl = fn.nextLabel("u8.len2");
        String chk3Lbl = fn.nextLabel("u8.chk3");
        String len3Lbl = fn.nextLabel("u8.len3");
        String chk4Lbl = fn.nextLabel("u8.chk4");
        String len4Lbl = fn.nextLabel("u8.len4");
        String badLbl = fn.nextLabel("u8.bad");

        fn.emit(p0 + " = getelementptr i8, ptr %buf, i64 %pos");
        fn.emit(b0Raw + " = load i8, ptr " + p0);
        fn.emit(b0 + " = zext i8 " + b0Raw + " to i32");
        fn.emit(next1 + " = add i64 %pos, 1");
        fn.emit(isAscii + " = icmp ult i32 " + b0 + ", 128");
        fn.emitTerminator("br i1 " + isAscii + ", label %" + asciiLbl + ", label %" + chk2Lbl);

        // 1-byte ASCII fast path
        fn.startBlock(asciiLbl);
        String rAsc0 = fn.nextTemp("ra0");
        String rAsc1 = fn.nextTemp("ra1");
        fn.emit(rAsc0 + " = insertvalue { i32, i64 } undef, i32 " + b0 + ", 0");
        fn.emit(rAsc1 + " = insertvalue { i32, i64 } " + rAsc0 + ", i64 " + next1 + ", 1");
        fn.emitTerminator("ret { i32, i64 } " + rAsc1);

        // 2-byte sequence: 110xxxxx 10xxxxxx (b0 in 0xC2..0xDF)
        fn.startBlock(chk2Lbl);
        String m2 = fn.nextTemp("m2");
        String is2 = fn.nextTemp("is2");
        fn.emit(m2 + " = and i32 " + b0 + ", 224");
        fn.emit(is2 + " = icmp eq i32 " + m2 + ", 192");
        fn.emitTerminator("br i1 " + is2 + ", label %" + len2Lbl + ", label %" + chk3Lbl);

        fn.startBlock(len2Lbl);
        String geC2 = fn.nextTemp("gec2");
        String has2 = fn.nextTemp("has2");
        String ok2a = fn.nextTemp("ok2a");
        String dec2Lbl = fn.nextLabel("u8.dec2");
        fn.emit(geC2 + " = icmp uge i32 " + b0 + ", 194");
        fn.emit(has2 + " = icmp ult i64 " + next1 + ", %len");
        fn.emit(ok2a + " = and i1 " + geC2 + ", " + has2);
        fn.emitTerminator("br i1 " + ok2a + ", label %" + dec2Lbl + ", label %" + badLbl);

        fn.startBlock(dec2Lbl);
        String p21 = fn.nextTemp("p21");
        String b21r = fn.nextTemp("b21r");
        String b21 = fn.nextTemp("b21");
        String c21 = fn.nextTemp("c21");
        String ok2b = fn.nextTemp("ok2b");
        String ret2Lbl = fn.nextLabel("u8.ret2");
        fn.emit(p21 + " = getelementptr i8, ptr %buf, i64 " + next1);
        fn.emit(b21r + " = load i8, ptr " + p21);
        fn.emit(b21 + " = zext i8 " + b21r + " to i32");
        fn.emit(c21 + " = and i32 " + b21 + ", 192");
        fn.emit(ok2b + " = icmp eq i32 " + c21 + ", 128");
        fn.emitTerminator("br i1 " + ok2b + ", label %" + ret2Lbl + ", label %" + badLbl);

        fn.startBlock(ret2Lbl);
        String h2 = fn.nextTemp("h2");
        String h2s = fn.nextTemp("h2s");
        String l2 = fn.nextTemp("l2");
        String cp2 = fn.nextTemp("cp2");
        String n2 = fn.nextTemp("n2");
        String r20 = fn.nextTemp("r20");
        String r21 = fn.nextTemp("r21");
        fn.emit(h2 + " = and i32 " + b0 + ", 31");
        fn.emit(h2s + " = shl i32 " + h2 + ", 6");
        fn.emit(l2 + " = and i32 " + b21 + ", 63");
        fn.emit(cp2 + " = or i32 " + h2s + ", " + l2);
        fn.emit(n2 + " = add i64 %pos, 2");
        fn.emit(r20 + " = insertvalue { i32, i64 } undef, i32 " + cp2 + ", 0");
        fn.emit(r21 + " = insertvalue { i32, i64 } " + r20 + ", i64 " + n2 + ", 1");
        fn.emitTerminator("ret { i32, i64 } " + r21);

        // 3-byte sequence: 1110xxxx 10xxxxxx 10xxxxxx
        fn.startBlock(chk3Lbl);
        String m3 = fn.nextTemp("m3");
        String is3 = fn.nextTemp("is3");
        fn.emit(m3 + " = and i32 " + b0 + ", 240");
        fn.emit(is3 + " = icmp eq i32 " + m3 + ", 224");
        fn.emitTerminator("br i1 " + is3 + ", label %" + len3Lbl + ", label %" + chk4Lbl);

        fn.startBlock(len3Lbl);
        String pos2 = fn.nextTemp("pos2");
        String has3 = fn.nextTemp("has3");
        String dec3Lbl = fn.nextLabel("u8.dec3");
        fn.emit(pos2 + " = add i64 %pos, 2");
        fn.emit(has3 + " = icmp ult i64 " + pos2 + ", %len");
        fn.emitTerminator("br i1 " + has3 + ", label %" + dec3Lbl + ", label %" + badLbl);

        fn.startBlock(dec3Lbl);
        String p31 = fn.nextTemp("p31");
        String p32 = fn.nextTemp("p32");
        String b31 = fn.nextTemp("b31");
        String b32 = fn.nextTemp("b32");
        String b31r = fn.nextTemp("b31r");
        String b32r = fn.nextTemp("b32r");
        String c31 = fn.nextTemp("c31");
        String c32 = fn.nextTemp("c32");
        String ok31 = fn.nextTemp("ok31");
        String ok32 = fn.nextTemp("ok32");
        String ok3c = fn.nextTemp("ok3c");
        String val3Lbl = fn.nextLabel("u8.val3");
        fn.emit(p31 + " = getelementptr i8, ptr %buf, i64 " + next1);
        fn.emit(p32 + " = getelementptr i8, ptr %buf, i64 " + pos2);
        fn.emit(b31r + " = load i8, ptr " + p31);
        fn.emit(b32r + " = load i8, ptr " + p32);
        fn.emit(b31 + " = zext i8 " + b31r + " to i32");
        fn.emit(b32 + " = zext i8 " + b32r + " to i32");
        fn.emit(c31 + " = and i32 " + b31 + ", 192");
        fn.emit(c32 + " = and i32 " + b32 + ", 192");
        fn.emit(ok31 + " = icmp eq i32 " + c31 + ", 128");
        fn.emit(ok32 + " = icmp eq i32 " + c32 + ", 128");
        fn.emit(ok3c + " = and i1 " + ok31 + ", " + ok32);
        fn.emitTerminator("br i1 " + ok3c + ", label %" + val3Lbl + ", label %" + badLbl);

        fn.startBlock(val3Lbl);
        String h3 = fn.nextTemp("h3");
        String h3s = fn.nextTemp("h3s");
        String m3b = fn.nextTemp("m3b");
        String m3s = fn.nextTemp("m3s");
        String l3 = fn.nextTemp("l3");
        String t3 = fn.nextTemp("t3");
        String cp3 = fn.nextTemp("cp3");
        String ge800 = fn.nextTemp("ge800");
        String ltD800 = fn.nextTemp("ltd8");
        String gtDFFF = fn.nextTemp("gtdf");
        String notSurr = fn.nextTemp("nsur");
        String ok3r = fn.nextTemp("ok3r");
        String ret3Lbl = fn.nextLabel("u8.ret3");
        fn.emit(h3 + " = and i32 " + b0 + ", 15");
        fn.emit(h3s + " = shl i32 " + h3 + ", 12");
        fn.emit(m3b + " = and i32 " + b31 + ", 63");
        fn.emit(m3s + " = shl i32 " + m3b + ", 6");
        fn.emit(l3 + " = and i32 " + b32 + ", 63");
        fn.emit(t3 + " = or i32 " + h3s + ", " + m3s);
        fn.emit(cp3 + " = or i32 " + t3 + ", " + l3);
        fn.emit(ge800 + " = icmp uge i32 " + cp3 + ", 2048");
        fn.emit(ltD800 + " = icmp ult i32 " + cp3 + ", 55296");
        fn.emit(gtDFFF + " = icmp ugt i32 " + cp3 + ", 57343");
        fn.emit(notSurr + " = or i1 " + ltD800 + ", " + gtDFFF);
        fn.emit(ok3r + " = and i1 " + ge800 + ", " + notSurr);
        fn.emitTerminator("br i1 " + ok3r + ", label %" + ret3Lbl + ", label %" + badLbl);

        fn.startBlock(ret3Lbl);
        String n3 = fn.nextTemp("n3");
        String r30 = fn.nextTemp("r30");
        String r31 = fn.nextTemp("r31");
        fn.emit(n3 + " = add i64 %pos, 3");
        fn.emit(r30 + " = insertvalue { i32, i64 } undef, i32 " + cp3 + ", 0");
        fn.emit(r31 + " = insertvalue { i32, i64 } " + r30 + ", i64 " + n3 + ", 1");
        fn.emitTerminator("ret { i32, i64 } " + r31);

        // 4-byte sequence: 11110xxx 10xxxxxx 10xxxxxx 10xxxxxx (b0 <= 0xF4)
        fn.startBlock(chk4Lbl);
        String m4 = fn.nextTemp("m4");
        String is4 = fn.nextTemp("is4");
        fn.emit(m4 + " = and i32 " + b0 + ", 248");
        fn.emit(is4 + " = icmp eq i32 " + m4 + ", 240");
        fn.emitTerminator("br i1 " + is4 + ", label %" + len4Lbl + ", label %" + badLbl);

        fn.startBlock(len4Lbl);
        String leF4 = fn.nextTemp("lef4");
        String pos3 = fn.nextTemp("pos3");
        String has4 = fn.nextTemp("has4");
        String ok4a = fn.nextTemp("ok4a");
        String dec4Lbl = fn.nextLabel("u8.dec4");
        fn.emit(leF4 + " = icmp ule i32 " + b0 + ", 244");
        fn.emit(pos3 + " = add i64 %pos, 3");
        fn.emit(has4 + " = icmp ult i64 " + pos3 + ", %len");
        fn.emit(ok4a + " = and i1 " + leF4 + ", " + has4);
        fn.emitTerminator("br i1 " + ok4a + ", label %" + dec4Lbl + ", label %" + badLbl);

        fn.startBlock(dec4Lbl);
        String p41 = fn.nextTemp("p41");
        String p42 = fn.nextTemp("p42");
        String p43 = fn.nextTemp("p43");
        String b41r = fn.nextTemp("b41r");
        String b42r = fn.nextTemp("b42r");
        String b43r = fn.nextTemp("b43r");
        String b41 = fn.nextTemp("b41");
        String b42 = fn.nextTemp("b42");
        String b43 = fn.nextTemp("b43");
        String c41 = fn.nextTemp("c41");
        String c42 = fn.nextTemp("c42");
        String c43 = fn.nextTemp("c43");
        String ok41 = fn.nextTemp("ok41");
        String ok42 = fn.nextTemp("ok42");
        String ok43 = fn.nextTemp("ok43");
        String ok412 = fn.nextTemp("ok412");
        String ok4c = fn.nextTemp("ok4c");
        String val4Lbl = fn.nextLabel("u8.val4");
        String pos42 = fn.nextTemp("pos42");
        fn.emit(pos42 + " = add i64 %pos, 2");
        fn.emit(p41 + " = getelementptr i8, ptr %buf, i64 " + next1);
        fn.emit(p42 + " = getelementptr i8, ptr %buf, i64 " + pos42);
        fn.emit(p43 + " = getelementptr i8, ptr %buf, i64 " + pos3);
        fn.emit(b41r + " = load i8, ptr " + p41);
        fn.emit(b42r + " = load i8, ptr " + p42);
        fn.emit(b43r + " = load i8, ptr " + p43);
        fn.emit(b41 + " = zext i8 " + b41r + " to i32");
        fn.emit(b42 + " = zext i8 " + b42r + " to i32");
        fn.emit(b43 + " = zext i8 " + b43r + " to i32");
        fn.emit(c41 + " = and i32 " + b41 + ", 192");
        fn.emit(c42 + " = and i32 " + b42 + ", 192");
        fn.emit(c43 + " = and i32 " + b43 + ", 192");
        fn.emit(ok41 + " = icmp eq i32 " + c41 + ", 128");
        fn.emit(ok42 + " = icmp eq i32 " + c42 + ", 128");
        fn.emit(ok43 + " = icmp eq i32 " + c43 + ", 128");
        fn.emit(ok412 + " = and i1 " + ok41 + ", " + ok42);
        fn.emit(ok4c + " = and i1 " + ok412 + ", " + ok43);
        fn.emitTerminator("br i1 " + ok4c + ", label %" + val4Lbl + ", label %" + badLbl);

        fn.startBlock(val4Lbl);
        String h4 = fn.nextTemp("h4");
        String h4s = fn.nextTemp("h4s");
        String m41 = fn.nextTemp("m41");
        String m41s = fn.nextTemp("m41s");
        String m42 = fn.nextTemp("m42");
        String m42s = fn.nextTemp("m42s");
        String l4 = fn.nextTemp("l4");
        String t4a = fn.nextTemp("t4a");
        String t4b = fn.nextTemp("t4b");
        String cp4 = fn.nextTemp("cp4");
        String ge10000 = fn.nextTemp("ge10k");
        String le10FFFF = fn.nextTemp("lemax");
        String ok4r = fn.nextTemp("ok4r");
        String ret4Lbl = fn.nextLabel("u8.ret4");
        fn.emit(h4 + " = and i32 " + b0 + ", 7");
        fn.emit(h4s + " = shl i32 " + h4 + ", 18");
        fn.emit(m41 + " = and i32 " + b41 + ", 63");
        fn.emit(m41s + " = shl i32 " + m41 + ", 12");
        fn.emit(m42 + " = and i32 " + b42 + ", 63");
        fn.emit(m42s + " = shl i32 " + m42 + ", 6");
        fn.emit(l4 + " = and i32 " + b43 + ", 63");
        fn.emit(t4a + " = or i32 " + h4s + ", " + m41s);
        fn.emit(t4b + " = or i32 " + t4a + ", " + m42s);
        fn.emit(cp4 + " = or i32 " + t4b + ", " + l4);
        fn.emit(ge10000 + " = icmp uge i32 " + cp4 + ", 65536");
        fn.emit(le10FFFF + " = icmp ule i32 " + cp4 + ", 1114111");
        fn.emit(ok4r + " = and i1 " + ge10000 + ", " + le10FFFF);
        fn.emitTerminator("br i1 " + ok4r + ", label %" + ret4Lbl + ", label %" + badLbl);

        fn.startBlock(ret4Lbl);
        String n4 = fn.nextTemp("n4");
        String r40 = fn.nextTemp("r40");
        String r41 = fn.nextTemp("r41");
        fn.emit(n4 + " = add i64 %pos, 4");
        fn.emit(r40 + " = insertvalue { i32, i64 } undef, i32 " + cp4 + ", 0");
        fn.emit(r41 + " = insertvalue { i32, i64 } " + r40 + ", i64 " + n4 + ", 1");
        fn.emitTerminator("ret { i32, i64 } " + r41);

        // Invalid UTF-8 byte sequence -> U+FFFD (65533), advance by 1 byte
        fn.startBlock(badLbl);
        String rb0 = fn.nextTemp("rb0");
        String rb1 = fn.nextTemp("rb1");
        fn.emit(rb0 + " = insertvalue { i32, i64 } undef, i32 65533, 0");
        fn.emit(rb1 + " = insertvalue { i32, i64 } " + rb0 + ", i64 " + next1 + ", 1");
        fn.emitTerminator("ret { i32, i64 } " + rb1);

        module.addFunction(fn);
    }
}
