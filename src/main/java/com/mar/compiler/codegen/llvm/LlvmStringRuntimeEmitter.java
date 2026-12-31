package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.BuiltinTypes;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits LLVM IR runtime helpers for strings, byte hashing, primitive formatting, and integer/boolean parsing.
 */
final class LlvmStringRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmStringRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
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
        String hashAddr = fn.emitEntryAlloca("i64", "hash");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit("store i64 " + 0xcbf29ce484222325L + ", ptr " + hashAddr);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLbl = fn.nextLabel("bh.cond");
        String bodyLbl = fn.nextLabel("bh.body");
        String doneLbl = fn.nextLabel("bh.done");
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", %len");
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String bPtr = fn.nextTemp("bp");
        String b = fn.nextTemp("b");
        String b64 = fn.nextTemp("b64");
        String h = fn.nextTemp("h");
        String hx = fn.nextTemp("hx");
        String hm = fn.nextTemp("hm");
        String nextI = fn.nextTemp("ni");
        fn.emit(bPtr + " = getelementptr i8, ptr %p, i64 " + i);
        fn.emit(b + " = load i8, ptr " + bPtr);
        fn.emit(b64 + " = zext i8 " + b + " to i64");
        fn.emit(h + " = load i64, ptr " + hashAddr);
        fn.emit(hx + " = xor i64 " + h + ", " + b64);
        fn.emit(hm + " = mul i64 " + hx + ", " + 0x100000001b3L);
        fn.emit("store i64 " + hm + ", ptr " + hashAddr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(doneLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = load i64, ptr " + hashAddr);
        fn.emitTerminator("ret i64 " + res);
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

}