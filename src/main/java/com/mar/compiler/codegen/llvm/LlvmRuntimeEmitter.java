package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.type.StringSemanticType;

/**
 * Emits on-demand LLVM IR runtime helpers, OO dispatch/cast helpers, and external libc declarations.
 * Package-private collaborator of {@link LlvmCodeGenerator}.
 */
final class LlvmRuntimeEmitter {

    static final String STR_C_STRING_FN = "__mar_str_c_string";
    static final String STR_IS_NULL_TERM_FN = "__mar_str_is_null_terminated";
    static final String STR_TO_C_READY_FN = "__mar_str_to_c_ready";
    static final String STR_CONCAT_FN = "__mar_str_concat";
    static final String STR_EQ_FN = "__mar_str_eq";
    static final String STR_HASH_FN = "__mar_str_hash";
    static final String I64_TO_STR_FN = "__mar_i64_to_string";
    static final String U64_TO_STR_FN = "__mar_u64_to_string";
    static final String I128_TO_STR_FN = "__mar_i128_to_string";
    static final String U128_TO_STR_FN = "__mar_u128_to_string";
    static final String CHAR_TO_STR_FN = "__mar_char_to_string";
    static final String F64_TO_STR_FN = "__mar_f64_to_string";
    static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    static final String BYTES_HASH_FN = "__mar_bytes_hash";
    static final String LEN_TO_INT_FN = "__mar_len_to_i32";
    static final String LEN_TO_UINT_FN = "__mar_len_to_u32";

    static final String OO_IS_SUBTYPE_FN = "__mar_is_subtype";
    static final String OO_CHECK_TYPEINFO_FN = "__mar_check_typeinfo";
    static final String OO_CHECK_CLASS_CAST_FN = "__mar_check_class_cast";
    static final String OO_LOOKUP_ITABLE_FN = "__mar_lookup_itable";
    static final String OO_DYN_TO_IFACE_FN = "__mar_dyn_to_iface";
    static final String OO_IFACE_CAST_FN = "__mar_iface_cast";

    private final IrModuleBuilder module;

    private boolean emittedOoTypes = false;
    private boolean needStrCString = false;
    private boolean needStrIsNullTerm = false;
    private boolean needStrToCReady = false;
    private boolean needStrConcat = false;
    private boolean needStrEq = false;
    private boolean needStrHash = false;
    private boolean needI64ToStr = false;
    private boolean needU64ToStr = false;
    private boolean needI128ToStr = false;
    private boolean needU128ToStr = false;
    private boolean needCharToStr = false;
    private boolean needF64ToStr = false;
    private boolean needPtrToStr = false;
    private boolean needSliceToStr = false;
    private boolean needBytesHash = false;
    private boolean needLenToInt = false;
    private boolean needLenToUint = false;

    private boolean needOoIsSubtype = false;
    private boolean needOoCheckTypeInfo = false;
    private boolean needOoCheckClassCast = false;
    private boolean needOoLookupItable = false;
    private boolean needOoDynToIface = false;
    private boolean needOoIfaceCast = false;

    LlvmRuntimeEmitter(IrModuleBuilder module) {
        this.module = module;
    }

    // ==================== Shared Slice, Interface & String IR Helpers ====================

    static String packSlice(FunctionBuilder fn, String ptrOperand, String lenOperand, String hint) {
        String s0 = fn.nextTemp(hint + ".0");
        String s1 = fn.nextTemp(hint);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + ptrOperand + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + lenOperand + ", 1");
        return s1;
    }

    static String packInterface(FunctionBuilder fn, String objPtr, String itablePtr, String hint) {
        String i0 = fn.nextTemp(hint + ".0");
        String i1 = fn.nextTemp(hint);
        fn.emit(i0 + " = insertvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " undef, ptr " + objPtr + ", 0");
        fn.emit(i1 + " = insertvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + i0 + ", ptr " + itablePtr + ", 1");
        return i1;
    }

    static LlvmValue buildConstantStringValue(StringGlobal global, FunctionBuilder fn) {
        String packed = packSlice(fn, global.globalName(), Long.toString(global.utf8ByteLength()), "str");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, StringSemanticType.INSTANCE);
    }

    void declareOoTypes() {
        if (emittedOoTypes) {
            return;
        }
        emittedOoTypes = true;
        module.addTypeDefinition(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " = type { ptr, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.TYPEINFO_LLVM_TYPE + " = type { ptr, ptr, i64, ptr }");
    }

    // ==================== On-Demand Request Flags ====================

    void requireStrCString() { needStrCString = true; }
    void requireStrIsNullTerm() { needStrIsNullTerm = true; }
    void requireStrToCReady() { needStrToCReady = true; }
    void requireStrConcat() { needStrConcat = true; }
    void requireStrEq() { needStrEq = true; }
    void requireStrHash() { needStrHash = true; }
    void requireI64ToStr() { needI64ToStr = true; }
    void requireU64ToStr() { needU64ToStr = true; }
    void requireI128ToStr() { needI128ToStr = true; }
    void requireU128ToStr() { needU128ToStr = true; }
    void requireCharToStr() { needCharToStr = true; }
    void requireF64ToStr() { needF64ToStr = true; }
    void requirePtrToStr() { needPtrToStr = true; }
    void requireSliceToStr() { needSliceToStr = true; }
    void requireBytesHash() { needBytesHash = true; }
    void requireLenToInt() { needLenToInt = true; }
    void requireLenToUint() { needLenToUint = true; }

    void requireOoCheckTypeInfo() {
        declareOoTypes();
        needOoCheckTypeInfo = true;
        needOoIsSubtype = true;
    }

    void requireOoCheckClassCast() {
        requireOoCheckTypeInfo();
        needOoCheckClassCast = true;
    }

    void requireOoLookupItable() {
        declareOoTypes();
        needOoLookupItable = true;
    }

    void requireOoDynToIface() {
        requireOoLookupItable();
        needOoDynToIface = true;
    }

    void requireOoIfaceCast() {
        requireOoLookupItable();
        needOoIfaceCast = true;
    }

    // ==================== Libc Extern Declarations ====================

    void declareMalloc() { module.declareExtern("malloc", "declare ptr @malloc(i64)"); }
    void declareCalloc() { module.declareExtern("calloc", "declare ptr @calloc(i64, i64)"); }
    void declareMemcpy() { module.declareExtern("memcpy", "declare ptr @memcpy(ptr, ptr, i64)"); }
    void declareMemcmp() { module.declareExtern("memcmp", "declare i32 @memcmp(ptr, ptr, i64)"); }
    void declareStrlen() { module.declareExtern("strlen", "declare i64 @strlen(ptr)"); }
    void declareAbort() { module.declareExtern("abort", "declare void @abort()"); }

    // ==================== Helper Emission Entry Point ====================

    void emitRequestedHelpers() {
        if (needSliceToStr) {
            needU64ToStr = true;
            needStrConcat = true;
            emitSliceToStringHelper();
        }
        if (needStrHash) {
            needBytesHash = true;
            emitStrHashHelper();
        }
        if (needStrCString) emitStrCStringHelper();
        if (needStrIsNullTerm) emitStrIsNullTerminatedHelper();
        if (needStrToCReady) emitStrToCReadyHelper();
        if (needStrConcat) emitStrConcatHelper();
        if (needStrEq) emitStrEqHelper();
        if (needI64ToStr) emitIntToStringHelper(I64_TO_STR_FN, "i64", 24, true);
        if (needU64ToStr) emitIntToStringHelper(U64_TO_STR_FN, "i64", 24, false);
        if (needI128ToStr) emitIntToStringHelper(I128_TO_STR_FN, "i128", 48, true);
        if (needU128ToStr) emitIntToStringHelper(U128_TO_STR_FN, "i128", 48, false);
        if (needLenToInt) emitLenToNarrowIntHelper(LEN_TO_INT_FN, 0x7FFF_FFFFL);
        if (needLenToUint) emitLenToNarrowIntHelper(LEN_TO_UINT_FN, 0xFFFF_FFFFL);
        if (needCharToStr) emitCharToStringHelper();
        if (needF64ToStr) emitF64ToStringHelper();
        if (needPtrToStr) emitPtrToStringHelper();
        if (needBytesHash) emitBytesHashHelper();

        if (needOoIsSubtype) emitOoIsSubtypeHelper();
        if (needOoCheckTypeInfo) emitOoCheckTypeInfoHelper();
        if (needOoCheckClassCast) emitOoCheckClassCastHelper();
        if (needOoLookupItable) emitOoLookupItableHelper();
        if (needOoDynToIface) emitOoDynToIfaceHelper();
        if (needOoIfaceCast) emitOoIfaceCastHelper();
    }

    // ==================== OO Runtime Helpers ====================

    private void emitOoIsSubtypeHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actual, ptr %target)"
        );
        String curAddr = fn.emitEntryAlloca("ptr", "cur");
        fn.emit("store ptr %actual, ptr " + curAddr);

        String loopLbl = fn.nextLabel("sub.loop");
        String chkLbl = fn.nextLabel("sub.chk");
        String nextLbl = fn.nextLabel("sub.next");
        String yesLbl = fn.nextLabel("sub.yes");
        String noLbl = fn.nextLabel("sub.no");

        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isNull = fn.nextTemp("isnull");
        fn.emit(cur + " = load ptr, ptr " + curAddr);
        fn.emit(isNull + " = icmp eq ptr " + cur + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + noLbl + ", label %" + chkLbl);

        fn.startBlock(chkLbl);
        String eq = fn.nextTemp("eq");
        fn.emit(eq + " = icmp eq ptr " + cur + ", %target");
        fn.emitTerminator("br i1 " + eq + ", label %" + yesLbl + ", label %" + nextLbl);

        fn.startBlock(nextLbl);
        String superPtr = fn.nextTemp("sup.p");
        String sup = fn.nextTemp("sup");
        fn.emit(superPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr " + cur + ", i32 0, i32 1");
        fn.emit(sup + " = load ptr, ptr " + superPtr);
        fn.emit("store ptr " + sup + ", ptr " + curAddr);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(yesLbl);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(noLbl);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitOoCheckTypeInfoHelper() {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + OO_CHECK_TYPEINFO_FN + "(ptr %actual, ptr %target)"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("cast.ok");
        String failLbl = fn.nextLabel("cast.fail");
        fn.emit(ok + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actual, ptr %target)");
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + failLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitOoCheckClassCastHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_CHECK_CLASS_CAST_FN + "(ptr %obj, ptr %target)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("cc.null");
        String checkLbl = fn.nextLabel("cc.check");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String vtable = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        fn.emit(vtable + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vtable);
        fn.emit("call void @" + OO_CHECK_TYPEINFO_FN + "(ptr " + ti + ", ptr %target)");
        fn.emitTerminator("ret ptr %obj");
        module.addFunction(fn);
    }

    private void emitOoLookupItableHelper() {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr %ti, ptr %ifaceId)"
        );
        String countPtr = fn.nextTemp("cnt.p");
        String count = fn.nextTemp("cnt");
        String arrPtr = fn.nextTemp("arr.p");
        String arr = fn.nextTemp("arr");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        fn.emit(countPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 2");
        fn.emit(count + " = load i64, ptr " + countPtr);
        fn.emit(arrPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 3");
        fn.emit(arr + " = load ptr, ptr " + arrPtr);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLbl = fn.nextLabel("it.cond");
        String bodyLbl = fn.nextLabel("it.body");
        String hitLbl = fn.nextLabel("it.hit");
        String stepLbl = fn.nextLabel("it.step");
        String failLbl = fn.nextLabel("it.fail");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + count);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + failLbl);

        fn.startBlock(bodyLbl);
        String entryPtr = fn.nextTemp("ep");
        String idPtr = fn.nextTemp("idp");
        String idVal = fn.nextTemp("idv");
        String match = fn.nextTemp("match");
        fn.emit(entryPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
        fn.emit(idPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
        fn.emit(idVal + " = load ptr, ptr " + idPtr);
        fn.emit(match + " = icmp eq ptr " + idVal + ", %ifaceId");
        fn.emitTerminator("br i1 " + match + ", label %" + hitLbl + ", label %" + stepLbl);

        fn.startBlock(hitLbl);
        String itPtr = fn.nextTemp("itp");
        String itVal = fn.nextTemp("itv");
        fn.emit(itPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 1");
        fn.emit(itVal + " = load ptr, ptr " + itPtr);
        fn.emitTerminator("ret ptr " + itVal);

        fn.startBlock(stepLbl);
        String nextI = fn.nextTemp("ni");
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitOoDynToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + OO_DYN_TO_IFACE_FN
                        + "(ptr %obj, ptr %ifaceId)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("d2i.null");
        String lookupLbl = fn.nextLabel("d2i.lookup");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + lookupLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(lookupLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String itable = fn.nextTemp("it");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(itable + " = call ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        String packed = packInterface(fn, "%obj", itable, "iface");
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitOoIfaceCastHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + OO_IFACE_CAST_FN
                        + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %ifaceId)"
        );
        String obj = fn.nextTemp("obj");
        String oldIt = fn.nextTemp("oldit");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ic.null");
        String lookupLbl = fn.nextLabel("ic.lookup");

        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(oldIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + lookupLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(lookupLbl);
        String ti = fn.nextTemp("ti");
        String newIt = fn.nextTemp("newit");
        fn.emit(ti + " = load ptr, ptr " + oldIt);
        fn.emit(newIt + " = call ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        String packed = packInterface(fn, obj, newIt, "iface");
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    // ==================== Individual Runtime Helpers ====================

    private void emitLenToNarrowIntHelper(String fnName, long maxAllowed) {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + fnName + "(i64 %len) inlinehint"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("len.ok");
        String trapLbl = fn.nextLabel("len.trap");
        fn.emit(ok + " = icmp ule i64 %len, " + maxAllowed);
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = trunc i64 %len to i32");
        fn.emitTerminator("ret i32 " + res);
        module.addFunction(fn);
    }

    private void emitStrCStringHelper() {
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

    private void emitStrIsNullTerminatedHelper() {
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

    private void emitStrToCReadyHelper() {
        declareMalloc();
        declareMemcpy();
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
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s");

        fn.startBlock(copyLbl);
        String allocSize = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(allocSize + " = add i64 " + len + ", 1");
        fn.emit(buf + " = call ptr @malloc(i64 " + allocSize + ")");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + ptr + ", i64 " + len + ")");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nulPtr);
        String copied = packSlice(fn, buf, len, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + copied);
        module.addFunction(fn);
    }

    private void emitStrConcatHelper() {
        declareMalloc();
        declareMemcpy();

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
        fn.emit(buf + " = call ptr @malloc(i64 " + allocSz + ")");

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

    private void emitStrEqHelper() {
        declareMemcmp();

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

    private void emitStrHashHelper() {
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

    private void emitBytesHashHelper() {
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

    private void emitIntToStringHelper(String fnName, String intType, int bufSize, boolean signed) {
        declareMalloc();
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

    private void emitPtrToStringHelper() {
        declareMalloc();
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
        fn.emit(buf + " = call ptr @malloc(i64 " + allocBytes + ")");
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

    private void emitCharToStringHelper() {
        declareMalloc();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 %cp)"
        );
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @malloc(i64 5)");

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

    private void emitF64ToStringHelper() {
        declareMalloc();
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
        fn.emit(buf + " = call ptr @malloc(i64 64)");
        fn.emit(n + " = call i32 (ptr, i64, ptr, ...) @snprintf(ptr " + buf + ", i64 64, ptr " + fmt.globalName() + ", double %val)");
        fn.emit(neg + " = icmp slt i32 " + n + ", 0");
        fn.emit(clamped + " = select i1 " + neg + ", i32 0, i32 " + n);
        fn.emit(len + " = zext i32 " + clamped + " to i64");
        String packed = packSlice(fn, buf, len, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitSliceToStringHelper() {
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