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
    static final String F128_TO_STR_FN = "__mar_f128_to_string";
    static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    static final String BYTES_HASH_FN = "__mar_bytes_hash";
    static final String LEN_TO_INT_FN = "__mar_len_to_i32";
    static final String LEN_TO_UINT_FN = "__mar_len_to_u32";
    static final String PARSE_I128_FN = "__mar_parse_i128";
    static final String PARSE_U128_FN = "__mar_parse_u128";
    static final String PARSE_F64_FN = "__mar_parse_f64";
    static final String PARSE_BOOL_FN = "__mar_parse_bool";

    static final String OO_IS_SUBTYPE_FN = "__mar_is_subtype";
    static final String OO_CHECK_TYPEINFO_FN = "__mar_check_typeinfo";
    static final String OO_CHECK_CLASS_CAST_FN = "__mar_check_class_cast";
    static final String OO_LOOKUP_ITABLE_FN = "__mar_lookup_itable";
    static final String OO_DYN_TO_IFACE_FN = "__mar_dyn_to_iface";
    static final String OO_IFACE_CAST_FN = "__mar_iface_cast";
    static final String OO_FIND_ITABLE_FN = "__mar_find_itable";
    static final String OO_IS_CLASS_FN = "__mar_is_class";
    static final String OO_IS_IFACE_INSTANCE_FN = "__mar_is_iface_instance";
    static final String OO_TRY_OBJ_TO_IFACE_FN = "__mar_try_obj_to_iface";
    static final String OO_TRY_IFACE_TO_IFACE_FN = "__mar_try_iface_to_iface";
    static final String CSTR_EQ_FN = "__mar_cstr_eq";
    static final String DIR_VISIBLE_FN = "__mar_dir_visible";
    static final String HAS_ENTRY_VISIBLE_FN = "__mar_has_entry_visible";
    static final String HAS_LOOKUP_FN = "__mar_has_lookup";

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
    private boolean needF128ToStr = false;
    private boolean needPtrToStr = false;
    private boolean needSliceToStr = false;
    private boolean needBytesHash = false;
    private boolean needLenToInt = false;
    private boolean needLenToUint = false;
    private boolean needParseI128 = false;
    private boolean needParseU128 = false;
    private boolean needParseF64 = false;
    private boolean needParseBool = false;

    private boolean needOoIsSubtype = false;
    private boolean needOoCheckTypeInfo = false;
    private boolean needOoCheckClassCast = false;
    private boolean needOoLookupItable = false;
    private boolean needOoDynToIface = false;
    private boolean needOoIfaceCast = false;
    private boolean needOoFindItable = false;
    private boolean needOoIsClass = false;
    private boolean needOoIsIfaceInstance = false;
    private boolean needOoTryObjToIface = false;
    private boolean needOoTryIfaceToIface = false;
    private boolean needCstrEq = false;
    private boolean needDirVisible = false;
    private boolean needHasEntryVisible = false;
    private boolean needHasLookup = false;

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

    static String packDelegate(FunctionBuilder fn, String fnPtr, String envPtr, String hint) {
        String d0 = fn.nextTemp(hint + ".0");
        String d1 = fn.nextTemp(hint + ".1");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " undef, ptr " + fnPtr + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + d0 + ", ptr " + envPtr + ", 1");
        return d1;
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
        module.addTypeDefinition(LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + " = type { ptr, ptr, ptr, i32, i32, ptr, ptr, ptr, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.TYPEINFO_LLVM_TYPE + " = type { ptr, ptr, i64, ptr, i64, ptr }");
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
    void requireF128ToStr() { needF128ToStr = true; }
    void requirePtrToStr() { needPtrToStr = true; }
    void requireSliceToStr() { needSliceToStr = true; }
    void requireBytesHash() { needBytesHash = true; }
    void requireLenToInt() { needLenToInt = true; }
    void requireLenToUint() { needLenToUint = true; }
    void requireParseI128() { needParseI128 = true; }
    void requireParseU128() { needParseU128 = true; }
    void requireParseF64() { needStrToCReady = true; needParseF64 = true; }
    void requireParseBool() { needStrEq = true; needParseBool = true; }

    void requireOoIsSubtype() {
        declareOoTypes();
        needOoIsSubtype = true;
    }

    void requireOoCheckTypeInfo() {
        requireOoIsSubtype();
        needOoCheckTypeInfo = true;
    }

    void requireOoCheckClassCast() {
        requireOoCheckTypeInfo();
        needOoCheckClassCast = true;
    }

    void requireOoFindItable() {
        declareOoTypes();
        needOoFindItable = true;
    }

    void requireOoLookupItable() {
        requireOoFindItable();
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

    void requireOoIsClass() {
        declareOoTypes();
        needOoIsSubtype = true;
        needOoIsClass = true;
    }

    void requireOoIsIfaceInstance() {
        declareOoTypes();
        needOoIsSubtype = true;
        needOoIsIfaceInstance = true;
    }

    void requireOoTryObjToIface() {
        requireOoFindItable();
        needOoTryObjToIface = true;
    }

    void requireOoTryIfaceToIface() {
        requireOoFindItable();
        needOoTryIfaceToIface = true;
    }

    void requireCstrEq() {
        needCstrEq = true;
    }

    void requireDirVisible() {
        needDirVisible = true;
    }

    void requireHasEntryVisible() {
        requireOoIsSubtype();
        requireDirVisible();
        needHasEntryVisible = true;
    }

    void requireHasLookup() {
        declareOoTypes();
        requireCstrEq();
        requireOoIsSubtype();
        requireOoFindItable();
        requireHasEntryVisible();
        needHasLookup = true;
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
        if (needF128ToStr) emitF128ToStringHelper();
        if (needPtrToStr) emitPtrToStringHelper();
        if (needBytesHash) emitBytesHashHelper();
        if (needParseI128) emitParseIntHelper(PARSE_I128_FN, true);
        if (needParseU128) emitParseIntHelper(PARSE_U128_FN, false);
        if (needParseF64) emitParseF64Helper();
        if (needParseBool) emitParseBoolHelper();

        if (needOoIsSubtype) emitOoIsSubtypeHelper();
        if (needOoCheckTypeInfo) emitOoCheckTypeInfoHelper();
        if (needOoCheckClassCast) emitOoCheckClassCastHelper();
        if (needOoFindItable) emitOoFindItableHelper();
        if (needOoLookupItable) emitOoLookupItableHelper();
        if (needOoDynToIface) emitOoDynToIfaceHelper();
        if (needOoIfaceCast) emitOoIfaceCastHelper();
        if (needOoIsClass) emitOoIsClassHelper();
        if (needOoIsIfaceInstance) emitOoIsIfaceInstanceHelper();
        if (needOoTryObjToIface) emitOoTryObjToIfaceHelper();
        if (needOoTryIfaceToIface) emitOoTryIfaceToIfaceHelper();
        if (needCstrEq) emitCstrEqHelper();
        if (needDirVisible) emitDirVisibleHelper();
        if (needHasEntryVisible) emitHasEntryVisibleHelper();
        if (needHasLookup) emitHasLookupHelper();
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

    private void emitOoFindItableHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_FIND_ITABLE_FN + "(ptr %ti, ptr %ifaceId)"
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
        String missLbl = fn.nextLabel("it.miss");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + count);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + missLbl);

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

        fn.startBlock(missLbl);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitOoLookupItableHelper() {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr %ti, ptr %ifaceId)"
        );
        String found = fn.nextTemp("found");
        String isNull = fn.nextTemp("isnull");
        String failLbl = fn.nextLabel("it.fail");
        String okLbl = fn.nextLabel("it.ok");
        fn.emit(found + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr %ti, ptr %ifaceId)");
        fn.emit(isNull + " = icmp eq ptr " + found + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + failLbl + ", label %" + okLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        fn.emitTerminator("ret ptr " + found);
        module.addFunction(fn);
    }

    private void emitOoIsClassHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_CLASS_FN + "(ptr %obj, ptr %targetTi)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ic.null");
        String checkLbl = fn.nextLabel("ic.chk");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(checkLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String res = fn.nextTemp("res");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(res + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr %targetTi)");
        fn.emitTerminator("ret i1 " + res);
        module.addFunction(fn);
    }

    private void emitOoIsIfaceInstanceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_IFACE_INSTANCE_FN + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %targetTi)"
        );
        String obj = fn.nextTemp("obj");
        String it = fn.nextTemp("it");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ii.null");
        String checkLbl = fn.nextLabel("ii.chk");
        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(checkLbl);
        String ti = fn.nextTemp("ti");
        String res = fn.nextTemp("res");
        fn.emit(ti + " = load ptr, ptr " + it);
        fn.emit(res + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr %targetTi)");
        fn.emitTerminator("ret i1 " + res);
        module.addFunction(fn);
    }

    private void emitOoTryObjToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_TRY_OBJ_TO_IFACE_FN + "(ptr %obj, ptr %ifaceId)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("toi.null");
        String checkLbl = fn.nextLabel("toi.chk");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String it = fn.nextTemp("it");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(it + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        fn.emitTerminator("ret ptr " + it);
        module.addFunction(fn);
    }

    private void emitOoTryIfaceToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_TRY_IFACE_TO_IFACE_FN + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %ifaceId)"
        );
        String obj = fn.nextTemp("obj");
        String oldIt = fn.nextTemp("oldit");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("tii.null");
        String checkLbl = fn.nextLabel("tii.chk");
        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(oldIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String ti = fn.nextTemp("ti");
        String it = fn.nextTemp("it");
        fn.emit(ti + " = load ptr, ptr " + oldIt);
        fn.emit(it + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        fn.emitTerminator("ret ptr " + it);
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


    // ==================== Dynamic 'has' Runtime Helpers ====================

    private void emitCstrEqHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + CSTR_EQ_FN + "(ptr %a, ptr %b)"
        );
        String same = fn.nextTemp("same");
        String retTrue = fn.nextLabel("eq.true");
        String chkNull = fn.nextLabel("eq.chknull");
        String retFalse = fn.nextLabel("eq.false");
        String loopInit = fn.nextLabel("eq.init");
        String loop = fn.nextLabel("eq.loop");
        String next = fn.nextLabel("eq.next");

        fn.emit(same + " = icmp eq ptr %a, %b");
        fn.emitTerminator("br i1 " + same + ", label %" + retTrue + ", label %" + chkNull);

        fn.startBlock(chkNull);
        String aNull = fn.nextTemp("anull");
        String bNull = fn.nextTemp("bnull");
        String anyNull = fn.nextTemp("anynull");
        fn.emit(aNull + " = icmp eq ptr %a, null");
        fn.emit(bNull + " = icmp eq ptr %b, null");
        fn.emit(anyNull + " = or i1 " + aNull + ", " + bNull);
        fn.emitTerminator("br i1 " + anyNull + ", label %" + retFalse + ", label %" + loopInit);

        fn.startBlock(loopInit);
        String idxAddr = fn.emitEntryAlloca("i64", "i");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(loop);
        String i = fn.nextTemp("iv");
        String pa = fn.nextTemp("pa");
        String pb = fn.nextTemp("pb");
        String ca = fn.nextTemp("ca");
        String cb = fn.nextTemp("cb");
        String eq = fn.nextTemp("ceq");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(pa + " = getelementptr i8, ptr %a, i64 " + i);
        fn.emit(pb + " = getelementptr i8, ptr %b, i64 " + i);
        fn.emit(ca + " = load i8, ptr " + pa);
        fn.emit(cb + " = load i8, ptr " + pb);
        fn.emit(eq + " = icmp eq i8 " + ca + ", " + cb);
        fn.emitTerminator("br i1 " + eq + ", label %" + next + ", label %" + retFalse);

        fn.startBlock(next);
        String isZero = fn.nextTemp("z");
        String stepLbl = fn.nextLabel("eq.step");
        fn.emit(isZero + " = icmp eq i8 " + ca + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + retTrue + ", label %" + stepLbl);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitDirVisibleHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)"
        );
        String o0 = fn.nextTemp("o0");
        String isRoot = fn.nextTemp("isroot");
        String retTrue = fn.nextLabel("dv.true");
        String retFalse = fn.nextLabel("dv.false");
        String loopInit = fn.nextLabel("dv.init");
        String loop = fn.nextLabel("dv.loop");
        String endCheck = fn.nextLabel("dv.endchk");
        String cmpChar = fn.nextLabel("dv.cmp");
        String stepLbl = fn.nextLabel("dv.step");

        fn.emit(o0 + " = load i8, ptr %ownerDir");
        fn.emit(isRoot + " = icmp eq i8 " + o0 + ", 0");
        fn.emitTerminator("br i1 " + isRoot + ", label %" + retTrue + ", label %" + loopInit);

        fn.startBlock(loopInit);
        String idxAddr = fn.emitEntryAlloca("i64", "i");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(loop);
        String i = fn.nextTemp("iv");
        String po = fn.nextTemp("po");
        String pc = fn.nextTemp("pc");
        String co = fn.nextTemp("co");
        String cc = fn.nextTemp("cc");
        String oEnd = fn.nextTemp("oend");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(po + " = getelementptr i8, ptr %ownerDir, i64 " + i);
        fn.emit(pc + " = getelementptr i8, ptr %callerDir, i64 " + i);
        fn.emit(co + " = load i8, ptr " + po);
        fn.emit(cc + " = load i8, ptr " + pc);
        fn.emit(oEnd + " = icmp eq i8 " + co + ", 0");
        fn.emitTerminator("br i1 " + oEnd + ", label %" + endCheck + ", label %" + cmpChar);

        fn.startBlock(endCheck);
        String cEnd = fn.nextTemp("cend");
        String cDot = fn.nextTemp("cdot");
        String ok = fn.nextTemp("ok");
        fn.emit(cEnd + " = icmp eq i8 " + cc + ", 0");
        fn.emit(cDot + " = icmp eq i8 " + cc + ", 46");
        fn.emit(ok + " = or i1 " + cEnd + ", " + cDot);
        fn.emitTerminator("ret i1 " + ok);

        fn.startBlock(cmpChar);
        String sameC = fn.nextTemp("samec");
        fn.emit(sameC + " = icmp eq i8 " + co + ", " + cc);
        fn.emitTerminator("br i1 " + sameC + ", label %" + stepLbl + ", label %" + retFalse);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    /**
     * Checks whether a single access level (0=public, 1=private, 2=internal, 3=protected, 4=family)
     * declared on %ownerTi in %ownerDir is accessible on an instance of %actualTi from (%callerTi, %callerDir).
     */
    private void emitHasEntryVisibleHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + HAS_ENTRY_VISIBLE_FN
                        + "(i32 %accessKind, ptr %ownerTi, ptr %ownerDir, ptr %actualTi, ptr %callerTi, ptr %callerDir)"
        );
        String retTrue = fn.nextLabel("vis.true");
        String retFalse = fn.nextLabel("vis.false");
        String chkOwn = fn.nextLabel("vis.own");
        String chkSwitch = fn.nextLabel("vis.sw");
        String internalLbl = fn.nextLabel("vis.internal");
        String protLbl = fn.nextLabel("vis.prot");
        String famLbl = fn.nextLabel("vis.fam");
        String protSubLbl = fn.nextLabel("vis.protsub");

        String isPub = fn.nextTemp("ispub");
        fn.emit(isPub + " = icmp eq i32 %accessKind, 0");
        fn.emitTerminator("br i1 " + isPub + ", label %" + retTrue + ", label %" + chkOwn);

        fn.startBlock(chkOwn);
        String hasCaller = fn.nextTemp("hasc");
        String sameOwn = fn.nextTemp("sameown");
        String ownOk = fn.nextTemp("ownok");
        fn.emit(hasCaller + " = icmp ne ptr %callerTi, null");
        fn.emit(sameOwn + " = icmp eq ptr %callerTi, %ownerTi");
        fn.emit(ownOk + " = and i1 " + hasCaller + ", " + sameOwn);
        fn.emitTerminator("br i1 " + ownOk + ", label %" + retTrue + ", label %" + chkSwitch);

        fn.startBlock(chkSwitch);
        fn.emitTerminator("switch i32 %accessKind, label %" + retFalse + " [ i32 2, label %" + internalLbl
                + " i32 3, label %" + protLbl + " i32 4, label %" + famLbl + " ]");

        fn.startBlock(internalLbl);
        String dirOk = fn.nextTemp("dirok");
        fn.emit(dirOk + " = call i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)");
        fn.emitTerminator("ret i1 " + dirOk);

        fn.startBlock(famLbl);
        String famDirOk = fn.nextTemp("fdirok");
        fn.emit(famDirOk + " = call i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)");
        fn.emitTerminator("br i1 " + famDirOk + ", label %" + retTrue + ", label %" + protLbl);

        fn.startBlock(protLbl);
        fn.emitTerminator("br i1 " + hasCaller + ", label %" + protSubLbl + ", label %" + retFalse);

        fn.startBlock(protSubLbl);
        String isSub = fn.nextTemp("issub");
        String recvSub = fn.nextTemp("rsub");
        String both = fn.nextTemp("pboth");
        fn.emit(isSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %callerTi, ptr %ownerTi)");
        fn.emit(recvSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actualTi, ptr %callerTi)");
        fn.emit(both + " = and i1 " + isSub + ", " + recvSub);
        fn.emitTerminator("ret i1 " + both);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    /**
     * Looks up a unique matching %__mar_attr_entry on %actualTi for 'has' / 'has set'.
     * queryKind: 0=exact-only, 1=object, 2=Class (queryTarget=TypeInfo*), 3=Interface (queryTarget=IfaceId*), 4=Delegate (queryTarget=rawFnTagStr)
     * needFlags: bit 0 = needRead, bit 1 = needWrite
     * Returns ptr to %__mar_attr_entry, or null if not found / inaccessible / ambiguous.
     */
    private void emitHasLookupHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + HAS_LOOKUP_FN
                        + "(ptr %actualTi, ptr %queryTag, i32 %queryKind, ptr %queryTarget, i32 %needFlags, ptr %callerTi, ptr %callerDir)"
        );

        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String exposedCountAddr = fn.emitEntryAlloca("i32", "ecnt");
        String exposedMatchAddr = fn.emitEntryAlloca("ptr", "ematch");
        String totalCountAddr = fn.emitEntryAlloca("i32", "tcnt");
        String totalMatchAddr = fn.emitEntryAlloca("ptr", "tmatch");
        String exactCountAddr = fn.emitEntryAlloca("i32", "xcnt");
        String exactMatchAddr = fn.emitEntryAlloca("ptr", "xmatch");

        String tiNull = fn.nextTemp("tinull");
        String retNull = fn.nextLabel("hl.null");
        String startLbl = fn.nextLabel("hl.start");
        fn.emit(tiNull + " = icmp eq ptr %actualTi, null");
        fn.emitTerminator("br i1 " + tiNull + ", label %" + retNull + ", label %" + startLbl);

        fn.startBlock(startLbl);
        String countPtr = fn.nextTemp("acnt.p");
        String count = fn.nextTemp("acnt");
        String arrPtr = fn.nextTemp("aarr.p");
        String arr = fn.nextTemp("aarr");
        fn.emit(countPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %actualTi, i32 0, i32 4");
        fn.emit(count + " = load i64, ptr " + countPtr);
        fn.emit(arrPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %actualTi, i32 0, i32 5");
        fn.emit(arr + " = load ptr, ptr " + arrPtr);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i32 0, ptr " + exposedCountAddr);
        fn.emit("store ptr null, ptr " + exposedMatchAddr);
        fn.emit("store i32 0, ptr " + totalCountAddr);
        fn.emit("store ptr null, ptr " + totalMatchAddr);
        fn.emit("store i32 0, ptr " + exactCountAddr);
        fn.emit("store ptr null, ptr " + exactMatchAddr);

        String condLbl = fn.nextLabel("hl.cond");
        String bodyLbl = fn.nextLabel("hl.body");
        String chkReadVis = fn.nextLabel("hl.rvis");
        String chkWriteVis = fn.nextLabel("hl.wvis");
        String chkType = fn.nextLabel("hl.type");
        String chkCov = fn.nextLabel("hl.cov");
        String qObjLbl = fn.nextLabel("hl.qobj");
        String qClsLbl = fn.nextLabel("hl.qcls");
        String qIfLbl = fn.nextLabel("hl.qif");
        String qDelLbl = fn.nextLabel("hl.qdel");
        String onExact = fn.nextLabel("hl.exact");
        String onMatch = fn.nextLabel("hl.match");
        String onExposed = fn.nextLabel("hl.exp");
        String stepLbl = fn.nextLabel("hl.step");
        String finishLbl = fn.nextLabel("hl.finish");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String hasMore = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(hasMore + " = icmp ult i64 " + i + ", " + count);
        fn.emitTerminator("br i1 " + hasMore + ", label %" + bodyLbl + ", label %" + finishLbl);

        fn.startBlock(bodyLbl);
        String entry = fn.nextTemp("ent");
        String flagsPtr = fn.nextTemp("fl.p");
        String flags = fn.nextTemp("fl");
        String rwMask = fn.nextTemp("rw");
        String rwOk = fn.nextTemp("rwok");
        fn.emit(entry + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
        fn.emit(flagsPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 3");
        fn.emit(flags + " = load i32, ptr " + flagsPtr);
        fn.emit(rwMask + " = and i32 " + flags + ", %needFlags");
        fn.emit(rwOk + " = icmp eq i32 " + rwMask + ", %needFlags");
        fn.emitTerminator("br i1 " + rwOk + ", label %" + chkReadVis + ", label %" + stepLbl);

        // Visibility check for read & write
        fn.startBlock(chkReadVis);
        String accPtr = fn.nextTemp("acc.p");
        String accPacked = fn.nextTemp("acc");
        String ownTiPtr = fn.nextTemp("oti.p");
        String ownTi = fn.nextTemp("oti");
        String ownDirPtr = fn.nextTemp("odir.p");
        String ownDir = fn.nextTemp("odir");
        fn.emit(accPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 4");
        fn.emit(accPacked + " = load i32, ptr " + accPtr);
        fn.emit(ownTiPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 5");
        fn.emit(ownTi + " = load ptr, ptr " + ownTiPtr);
        fn.emit(ownDirPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 6");
        fn.emit(ownDir + " = load ptr, ptr " + ownDirPtr);

        String needR = fn.nextTemp("needr");
        String isNeedR = fn.nextTemp("isneedr");
        String doRVis = fn.nextLabel("hl.dorvis");
        fn.emit(needR + " = and i32 %needFlags, 1");
        fn.emit(isNeedR + " = icmp ne i32 " + needR + ", 0");
        fn.emitTerminator("br i1 " + isNeedR + ", label %" + doRVis + ", label %" + chkWriteVis);

        fn.startBlock(doRVis);
        String getAcc = fn.nextTemp("gacc");
        String rVisOk = fn.nextTemp("rvis");
        fn.emit(getAcc + " = and i32 " + accPacked + ", 65535");
        fn.emit(rVisOk + " = call i1 @" + HAS_ENTRY_VISIBLE_FN
                + "(i32 " + getAcc + ", ptr " + ownTi + ", ptr " + ownDir
                + ", ptr %actualTi, ptr %callerTi, ptr %callerDir)");
        fn.emitTerminator("br i1 " + rVisOk + ", label %" + chkWriteVis + ", label %" + stepLbl);

        fn.startBlock(chkWriteVis);
        String needW = fn.nextTemp("needw");
        String isNeedW = fn.nextTemp("isneedw");
        String doWVis = fn.nextLabel("hl.dowvis");
        fn.emit(needW + " = and i32 %needFlags, 2");
        fn.emit(isNeedW + " = icmp ne i32 " + needW + ", 0");
        fn.emitTerminator("br i1 " + isNeedW + ", label %" + doWVis + ", label %" + chkType);

        fn.startBlock(doWVis);
        String setAcc = fn.nextTemp("sacc");
        String wVisOk = fn.nextTemp("wvis");
        fn.emit(setAcc + " = lshr i32 " + accPacked + ", 16");
        fn.emit(wVisOk + " = call i1 @" + HAS_ENTRY_VISIBLE_FN
                + "(i32 " + setAcc + ", ptr " + ownTi + ", ptr " + ownDir
                + ", ptr %actualTi, ptr %callerTi, ptr %callerDir)");
        fn.emitTerminator("br i1 " + wVisOk + ", label %" + chkType + ", label %" + stepLbl);

        // Type match check: exact first, then covariant
        fn.startBlock(chkType);
        String tagPtr = fn.nextTemp("tag.p");
        String tag = fn.nextTemp("tag");
        String isExact = fn.nextTemp("isexact");
        fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 0");
        fn.emit(tag + " = load ptr, ptr " + tagPtr);
        fn.emit(isExact + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tag + ", ptr %queryTag)");
        fn.emitTerminator("br i1 " + isExact + ", label %" + onExact + ", label %" + chkCov);

        fn.startBlock(chkCov);
        fn.emitTerminator("switch i32 %queryKind, label %" + stepLbl
                + " [ i32 1, label %" + qObjLbl
                + " i32 2, label %" + qClsLbl
                + " i32 3, label %" + qIfLbl
                + " i32 4, label %" + qDelLbl + " ]");

        // queryKind 1: object -> matches if FLAG_IS_REF (bit 3 = 8)
        fn.startBlock(qObjLbl);
        String refBit = fn.nextTemp("refbit");
        String isRef = fn.nextTemp("isref");
        fn.emit(refBit + " = and i32 " + flags + ", 8");
        fn.emit(isRef + " = icmp ne i32 " + refBit + ", 0");
        fn.emitTerminator("br i1 " + isRef + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 2: Class -> entry.attrTypeInfo != null && is_subtype(entry.attrTypeInfo, queryTarget)
        fn.startBlock(qClsLbl);
        String atiPtr1 = fn.nextTemp("ati1.p");
        String ati1 = fn.nextTemp("ati1");
        String ati1Ok = fn.nextTemp("ati1ok");
        String qClsSub = fn.nextLabel("hl.qclssub");
        fn.emit(atiPtr1 + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 1");
        fn.emit(ati1 + " = load ptr, ptr " + atiPtr1);
        fn.emit(ati1Ok + " = icmp ne ptr " + ati1 + ", null");
        fn.emitTerminator("br i1 " + ati1Ok + ", label %" + qClsSub + ", label %" + stepLbl);

        fn.startBlock(qClsSub);
        String clsSub = fn.nextTemp("clssub");
        fn.emit(clsSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ati1 + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + clsSub + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 3: Interface -> entry.attrTypeInfo != null && find_itable(entry.attrTypeInfo, queryTarget) != null
        fn.startBlock(qIfLbl);
        String atiPtr2 = fn.nextTemp("ati2.p");
        String ati2 = fn.nextTemp("ati2");
        String ati2Ok = fn.nextTemp("ati2ok");
        String qIfFind = fn.nextLabel("hl.qiffind");
        fn.emit(atiPtr2 + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 1");
        fn.emit(ati2 + " = load ptr, ptr " + atiPtr2);
        fn.emit(ati2Ok + " = icmp ne ptr " + ati2 + ", null");
        fn.emitTerminator("br i1 " + ati2Ok + ", label %" + qIfFind + ", label %" + stepLbl);

        fn.startBlock(qIfFind);
        String foundIt = fn.nextTemp("fit");
        String ifOk = fn.nextTemp("ifok");
        fn.emit(foundIt + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ati2 + ", ptr %queryTarget)");
        fn.emit(ifOk + " = icmp ne ptr " + foundIt + ", null");
        fn.emitTerminator("br i1 " + ifOk + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 4: Delegate -> !needWrite && (flags & 16) != 0 (FLAG_IS_RAW_FN) && cstr_eq(tag, queryTarget)
        fn.startBlock(qDelLbl);
        String rawBit = fn.nextTemp("rawbit");
        String isRaw = fn.nextTemp("israw");
        String noWrite = fn.nextTemp("nowr");
        String isNoWrite = fn.nextTemp("isnowr");
        String rawOk = fn.nextTemp("rawok");
        String qDelCmp = fn.nextLabel("hl.qdelcmp");
        fn.emit(rawBit + " = and i32 " + flags + ", 16");
        fn.emit(isRaw + " = icmp ne i32 " + rawBit + ", 0");
        fn.emit(noWrite + " = and i32 %needFlags, 2");
        fn.emit(isNoWrite + " = icmp eq i32 " + noWrite + ", 0");
        fn.emit(rawOk + " = and i1 " + isRaw + ", " + isNoWrite);
        fn.emitTerminator("br i1 " + rawOk + ", label %" + qDelCmp + ", label %" + stepLbl);

        fn.startBlock(qDelCmp);
        String delEq = fn.nextTemp("deleq");
        fn.emit(delEq + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tag + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + delEq + ", label %" + onMatch + ", label %" + stepLbl);

        // Record exact match
        fn.startBlock(onExact);
        String xc = fn.nextTemp("xc");
        String nxc = fn.nextTemp("nxc");
        fn.emit(xc + " = load i32, ptr " + exactCountAddr);
        fn.emit(nxc + " = add i32 " + xc + ", 1");
        fn.emit("store i32 " + nxc + ", ptr " + exactCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + exactMatchAddr);
        fn.emitTerminator("br label %" + onMatch);

        // Record total match & check @Expose (bit 2 = 4)
        fn.startBlock(onMatch);
        String tc = fn.nextTemp("tc");
        String ntc = fn.nextTemp("ntc");
        String expBit = fn.nextTemp("expbit");
        String isExp = fn.nextTemp("isexp");
        fn.emit(tc + " = load i32, ptr " + totalCountAddr);
        fn.emit(ntc + " = add i32 " + tc + ", 1");
        fn.emit("store i32 " + ntc + ", ptr " + totalCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + totalMatchAddr);
        fn.emit(expBit + " = and i32 " + flags + ", 4");
        fn.emit(isExp + " = icmp ne i32 " + expBit + ", 0");
        fn.emitTerminator("br i1 " + isExp + ", label %" + onExposed + ", label %" + stepLbl);

        fn.startBlock(onExposed);
        String ec = fn.nextTemp("ec");
        String nec = fn.nextTemp("nec");
        fn.emit(ec + " = load i32, ptr " + exposedCountAddr);
        fn.emit(nec + " = add i32 " + ec + ", 1");
        fn.emit("store i32 " + nec + ", ptr " + exposedCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + exposedMatchAddr);
        fn.emitTerminator("br label %" + stepLbl);

        // Loop increment
        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        // Final disambiguation: exposedCount == 1 -> exposedMatch; >1 -> null; totalCount == 1 -> totalMatch; exactCount == 1 -> exactMatch; else null
        fn.startBlock(finishLbl);
        String fec = fn.nextTemp("fec");
        String ecOne = fn.nextTemp("ec1");
        String retExpLbl = fn.nextLabel("hl.retexp");
        String chkExpAmb = fn.nextLabel("hl.expamb");
        String chkTot = fn.nextLabel("hl.chktot");
        String retTotLbl = fn.nextLabel("hl.rettot");
        String chkExact = fn.nextLabel("hl.chkexact");
        String retExactLbl = fn.nextLabel("hl.retexact");

        fn.emit(fec + " = load i32, ptr " + exposedCountAddr);
        fn.emit(ecOne + " = icmp eq i32 " + fec + ", 1");
        fn.emitTerminator("br i1 " + ecOne + ", label %" + retExpLbl + ", label %" + chkExpAmb);

        fn.startBlock(retExpLbl);
        String em = fn.nextTemp("em");
        fn.emit(em + " = load ptr, ptr " + exposedMatchAddr);
        fn.emitTerminator("ret ptr " + em);

        fn.startBlock(chkExpAmb);
        String ecGt1 = fn.nextTemp("ecgt1");
        fn.emit(ecGt1 + " = icmp ugt i32 " + fec + ", 1");
        fn.emitTerminator("br i1 " + ecGt1 + ", label %" + retNull + ", label %" + chkTot);

        fn.startBlock(chkTot);
        String ftc = fn.nextTemp("ftc");
        String tcOne = fn.nextTemp("tc1");
        fn.emit(ftc + " = load i32, ptr " + totalCountAddr);
        fn.emit(tcOne + " = icmp eq i32 " + ftc + ", 1");
        fn.emitTerminator("br i1 " + tcOne + ", label %" + retTotLbl + ", label %" + chkExact);

        fn.startBlock(retTotLbl);
        String tm = fn.nextTemp("tm");
        fn.emit(tm + " = load ptr, ptr " + totalMatchAddr);
        fn.emitTerminator("ret ptr " + tm);

        fn.startBlock(chkExact);
        String fxc = fn.nextTemp("fxc");
        String xcOne = fn.nextTemp("xc1");
        fn.emit(fxc + " = load i32, ptr " + exactCountAddr);
        fn.emit(xcOne + " = icmp eq i32 " + fxc + ", 1");
        fn.emitTerminator("br i1 " + xcOne + ", label %" + retExactLbl + ", label %" + retNull);

        fn.startBlock(retExactLbl);
        String xm = fn.nextTemp("xm");
        fn.emit(xm + " = load ptr, ptr " + exactMatchAddr);
        fn.emitTerminator("ret ptr " + xm);

        fn.startBlock(retNull);
        fn.emitTerminator("ret ptr null");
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

    /**
     * Portable, pure-LLVM-IR IEEE 754 binary128 ({@code fp128}) formatter preserving up to 34
     * significant decimal digits across the entire quad-precision exponent range
     * ({@code 1e-4951 .. 1.1897e+4932}) without relying on platform {@code long double} ABI or libquadmath.
     */
    private void emitF128ToStringHelper() {
        declareMalloc();
        StringGlobal nanStr = module.internString("NaN");
        StringGlobal infStr = module.internString("Infinity");
        StringGlobal negInfStr = module.internString("-Infinity");
        StringGlobal zeroStr = module.internString("0");
        StringGlobal negZeroStr = module.internString("-0");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F128_TO_STR_FN + "(fp128 %val)"
        );

        // Stack slots (all in entry block)
        String bArr = fn.emitEntryAlloca("[4 x i64]", "b");
        String chunksArr = fn.emitEntryAlloca("[4 x i64]", "chunks");
        String limbsArr = fn.emitEntryAlloca("[9 x i64]", "limbs");
        String digsArr = fn.emitEntryAlloca("[64 x i8]", "digs");
        String t0Arr = fn.emitEntryAlloca("[12 x i8]", "t0");
        String ebufArr = fn.emitEntryAlloca("[8 x i8]", "ebuf");
        String mAddr = fn.emitEntryAlloca("i128", "m");
        String e2Addr = fn.emitEntryAlloca("i32", "e2");
        String scaleAddr = fn.emitEntryAlloca("i32", "scale");
        String lAddr = fn.emitEntryAlloca("i64", "lcnt");
        String ciAddr = fn.emitEntryAlloca("i64", "ci");
        String jAddr = fn.emitEntryAlloca("i64", "j");
        String kAddr = fn.emitEntryAlloca("i64", "k");
        String carryAddr = fn.emitEntryAlloca("i64", "carry");
        String curAddr = fn.emitEntryAlloca("i64", "cur");
        String d0LenAddr = fn.emitEntryAlloca("i64", "d0len");
        String digPosAddr = fn.emitEntryAlloca("i64", "dpos");
        String exp10Addr = fn.emitEntryAlloca("i32", "exp10");
        String sigLenAddr = fn.emitEntryAlloca("i64", "siglen");
        String outPosAddr = fn.emitEntryAlloca("i64", "opos");
        String eLenAddr = fn.emitEntryAlloca("i64", "elen");

        // Unpack fp128 bits
        String bits = fn.nextTemp("bits");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        String lo = fn.nextTemp("lo");
        String sign = fn.nextTemp("sign");
        String expSh = fn.nextTemp("expsh");
        String exp64 = fn.nextTemp("exp64");
        String exp = fn.nextTemp("exp");
        String fracHi = fn.nextTemp("frachi");
        String fhZero = fn.nextTemp("fhz");
        String loZero = fn.nextTemp("loz");
        String fracZero = fn.nextTemp("fracz");

        fn.emit(bits + " = bitcast fp128 %val to i128");
        fn.emit(hi128 + " = lshr i128 " + bits + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(lo + " = trunc i128 " + bits + " to i64");
        fn.emit(sign + " = icmp slt i64 " + hi + ", 0");
        fn.emit(expSh + " = lshr i64 " + hi + ", 48");
        fn.emit(exp64 + " = and i64 " + expSh + ", 32767");
        fn.emit(exp + " = trunc i64 " + exp64 + " to i32");
        fn.emit(fracHi + " = and i64 " + hi + ", 281474976710655");
        fn.emit(fhZero + " = icmp eq i64 " + fracHi + ", 0");
        fn.emit(loZero + " = icmp eq i64 " + lo + ", 0");
        fn.emit(fracZero + " = and i1 " + fhZero + ", " + loZero);

        String specLbl = fn.nextLabel("q.spec");
        String finiteLbl = fn.nextLabel("q.finite");
        String nanLbl = fn.nextLabel("q.nan");
        String infLbl = fn.nextLabel("q.inf");
        String zeroLbl = fn.nextLabel("q.zero");
        String nzLbl = fn.nextLabel("q.nz");
        String subLbl = fn.nextLabel("q.sub");
        String normLbl = fn.nextLabel("q.norm");
        String unpackLbl = fn.nextLabel("q.unpack");

        String isMaxExp = fn.nextTemp("ismaxe");
        fn.emit(isMaxExp + " = icmp eq i32 " + exp + ", 32767");
        fn.emitTerminator("br i1 " + isMaxExp + ", label %" + specLbl + ", label %" + finiteLbl);

        fn.startBlock(specLbl);
        fn.emitTerminator("br i1 " + fracZero + ", label %" + infLbl + ", label %" + nanLbl);

        fn.startBlock(nanLbl);
        LlvmValue nanVal = buildConstantStringValue(nanStr, fn);
        fn.emitTerminator("ret " + nanVal.typed());

        fn.startBlock(infLbl);
        LlvmValue infVal = buildConstantStringValue(infStr, fn);
        LlvmValue negInfVal = buildConstantStringValue(negInfStr, fn);
        String infRes = fn.nextTemp("infres");
        fn.emit(infRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + negInfVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infRes);

        fn.startBlock(finiteLbl);
        String isExpZero = fn.nextTemp("ise0");
        String isZeroVal = fn.nextTemp("isz");
        fn.emit(isExpZero + " = icmp eq i32 " + exp + ", 0");
        fn.emit(isZeroVal + " = and i1 " + isExpZero + ", " + fracZero);
        fn.emitTerminator("br i1 " + isZeroVal + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        LlvmValue zVal = buildConstantStringValue(zeroStr, fn);
        LlvmValue nzVal = buildConstantStringValue(negZeroStr, fn);
        String zRes = fn.nextTemp("zres");
        fn.emit(zRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nzVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zRes);

        fn.startBlock(nzLbl);
        fn.emitTerminator("br i1 " + isExpZero + ", label %" + subLbl + ", label %" + normLbl);

        fn.startBlock(subLbl);
        String sfh128 = fn.nextTemp("sfh128");
        String sfhSh = fn.nextTemp("sfhsh");
        String slo128 = fn.nextTemp("slo128");
        String sm = fn.nextTemp("sm");
        fn.emit(sfh128 + " = zext i64 " + fracHi + " to i128");
        fn.emit(sfhSh + " = shl i128 " + sfh128 + ", 64");
        fn.emit(slo128 + " = zext i64 " + lo + " to i128");
        fn.emit(sm + " = or i128 " + sfhSh + ", " + slo128);
        fn.emit("store i128 " + sm + ", ptr " + mAddr);
        fn.emit("store i32 -16494, ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        fn.startBlock(normLbl);
        String nfh = fn.nextTemp("nfh");
        String nfh128 = fn.nextTemp("nfh128");
        String nfhSh = fn.nextTemp("nfhsh");
        String nlo128 = fn.nextTemp("nlo128");
        String nm = fn.nextTemp("nm");
        String ne2 = fn.nextTemp("ne2");
        fn.emit(nfh + " = or i64 " + fracHi + ", 281474976710656");
        fn.emit(nfh128 + " = zext i64 " + nfh + " to i128");
        fn.emit(nfhSh + " = shl i128 " + nfh128 + ", 64");
        fn.emit(nlo128 + " = zext i64 " + lo + " to i128");
        fn.emit(nm + " = or i128 " + nfhSh + ", " + nlo128);
        fn.emit(ne2 + " = sub i32 " + exp + ", 16495");
        fn.emit("store i128 " + nm + ", ptr " + mAddr);
        fn.emit("store i32 " + ne2 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        // Unpack 113-bit m into 4 chunks of 29 bits and convert to base-10^9 limbs
        fn.startBlock(unpackLbl);
        String mv = fn.nextTemp("mv");
        fn.emit(mv + " = load i128, ptr " + mAddr);
        String m87 = fn.nextTemp("m87");
        String c3 = fn.nextTemp("c3");
        String m58 = fn.nextTemp("m58");
        String c2r = fn.nextTemp("c2r");
        String c2 = fn.nextTemp("c2");
        String m29 = fn.nextTemp("m29");
        String c1r = fn.nextTemp("c1r");
        String c1 = fn.nextTemp("c1");
        String c0r = fn.nextTemp("c0r");
        String c0 = fn.nextTemp("c0");
        fn.emit(m87 + " = lshr i128 " + mv + ", 87");
        fn.emit(c3 + " = trunc i128 " + m87 + " to i64");
        fn.emit(m58 + " = lshr i128 " + mv + ", 58");
        fn.emit(c2r + " = trunc i128 " + m58 + " to i64");
        fn.emit(c2 + " = and i64 " + c2r + ", 536870911");
        fn.emit(m29 + " = lshr i128 " + mv + ", 29");
        fn.emit(c1r + " = trunc i128 " + m29 + " to i64");
        fn.emit(c1 + " = and i64 " + c1r + ", 536870911");
        fn.emit(c0r + " = trunc i128 " + mv + " to i64");
        fn.emit(c0 + " = and i64 " + c0r + ", 536870911");

        String[] chunkVals = {c3, c2, c1, c0};
        for (int idx = 0; idx < 4; idx++) {
            String cp = fn.nextTemp("chp");
            String bp = fn.nextTemp("bp");
            fn.emit(cp + " = getelementptr i64, ptr " + chunksArr + ", i64 " + idx);
            fn.emit("store i64 " + chunkVals[idx] + ", ptr " + cp);
            fn.emit(bp + " = getelementptr i64, ptr " + bArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + bp);
        }
        for (int idx = 0; idx < 9; idx++) {
            String lp = fn.nextTemp("lp");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + lp);
        }
        fn.emit("store i64 0, ptr " + ciAddr);

        String chCond = fn.nextLabel("q.ch.cond");
        String chBody = fn.nextLabel("q.ch.body");
        String bCond = fn.nextLabel("q.b.cond");
        String bBody = fn.nextLabel("q.b.body");
        String chStep = fn.nextLabel("q.ch.step");
        String chDone = fn.nextLabel("q.ch.done");
        fn.emitTerminator("br label %" + chCond);

        fn.startBlock(chCond);
        String civ = fn.nextTemp("ci");
        String ciLt = fn.nextTemp("cilt");
        fn.emit(civ + " = load i64, ptr " + ciAddr);
        fn.emit(ciLt + " = icmp ult i64 " + civ + ", 4");
        fn.emitTerminator("br i1 " + ciLt + ", label %" + chBody + ", label %" + chDone);

        fn.startBlock(chBody);
        String chPtr = fn.nextTemp("chp");
        String chVal = fn.nextTemp("chv");
        fn.emit(chPtr + " = getelementptr i64, ptr " + chunksArr + ", i64 " + civ);
        fn.emit(chVal + " = load i64, ptr " + chPtr);
        fn.emit("store i64 " + chVal + ", ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(bCond);
        String bjv = fn.nextTemp("bj");
        String bjLt = fn.nextTemp("bjlt");
        fn.emit(bjv + " = load i64, ptr " + jAddr);
        fn.emit(bjLt + " = icmp ult i64 " + bjv + ", 4");
        fn.emitTerminator("br i1 " + bjLt + ", label %" + bBody + ", label %" + chStep);

        fn.startBlock(bBody);
        String bPtr = fn.nextTemp("bp");
        String bCur = fn.nextTemp("bcur");
        String bSh = fn.nextTemp("bsh");
        String cCur = fn.nextTemp("ccur");
        String bSum = fn.nextTemp("bsum");
        String bRem = fn.nextTemp("brem");
        String bDiv = fn.nextTemp("bdiv");
        String bNextJ = fn.nextTemp("bnj");
        fn.emit(bPtr + " = getelementptr i64, ptr " + bArr + ", i64 " + bjv);
        fn.emit(bCur + " = load i64, ptr " + bPtr);
        fn.emit(bSh + " = shl i64 " + bCur + ", 29");
        fn.emit(cCur + " = load i64, ptr " + carryAddr);
        fn.emit(bSum + " = add i64 " + bSh + ", " + cCur);
        fn.emit(bRem + " = urem i64 " + bSum + ", 1000000000");
        fn.emit(bDiv + " = udiv i64 " + bSum + ", 1000000000");
        fn.emit("store i64 " + bRem + ", ptr " + bPtr);
        fn.emit("store i64 " + bDiv + ", ptr " + carryAddr);
        fn.emit(bNextJ + " = add i64 " + bjv + ", 1");
        fn.emit("store i64 " + bNextJ + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(chStep);
        String nci = fn.nextTemp("nci");
        fn.emit(nci + " = add i64 " + civ + ", 1");
        fn.emit("store i64 " + nci + ", ptr " + ciAddr);
        fn.emitTerminator("br label %" + chCond);

        // Find highest non-zero limb L in b[0..3] and copy reversed into limbs[0..L-1]
        fn.startBlock(chDone);
        fn.emit("store i64 4, ptr " + lAddr);
        String trimCond = fn.nextLabel("q.trim.cond");
        String trimChk = fn.nextLabel("q.trim.chk");
        String trimDec = fn.nextLabel("q.trim.dec");
        String copyInit = fn.nextLabel("q.cp.init");
        String copyCond = fn.nextLabel("q.cp.cond");
        String copyBody = fn.nextLabel("q.cp.body");
        String scaleBranch = fn.nextLabel("q.sc.br");
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(trimCond);
        String lv = fn.nextTemp("lv");
        String lGt1 = fn.nextTemp("lgt1");
        fn.emit(lv + " = load i64, ptr " + lAddr);
        fn.emit(lGt1 + " = icmp ugt i64 " + lv + ", 1");
        fn.emitTerminator("br i1 " + lGt1 + ", label %" + trimChk + ", label %" + copyInit);

        fn.startBlock(trimChk);
        String lm1 = fn.nextTemp("lm1");
        String blp = fn.nextTemp("blp");
        String blv = fn.nextTemp("blv");
        String blz = fn.nextTemp("blz");
        fn.emit(lm1 + " = sub i64 " + lv + ", 1");
        fn.emit(blp + " = getelementptr i64, ptr " + bArr + ", i64 " + lm1);
        fn.emit(blv + " = load i64, ptr " + blp);
        fn.emit(blz + " = icmp eq i64 " + blv + ", 0");
        fn.emitTerminator("br i1 " + blz + ", label %" + trimDec + ", label %" + copyInit);

        fn.startBlock(trimDec);
        fn.emit("store i64 " + lm1 + ", ptr " + lAddr);
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(copyInit);
        String lFinal = fn.nextTemp("lfin");
        String l32 = fn.nextTemp("l32");
        String initSc = fn.nextTemp("initsc");
        fn.emit(lFinal + " = load i64, ptr " + lAddr);
        fn.emit(l32 + " = trunc i64 " + lFinal + " to i32");
        fn.emit(initSc + " = sub i32 " + l32 + ", 9");
        fn.emit("store i32 " + initSc + ", ptr " + scaleAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        fn.startBlock(copyCond);
        String cjv = fn.nextTemp("cj");
        String cjLt = fn.nextTemp("cjlt");
        fn.emit(cjv + " = load i64, ptr " + jAddr);
        fn.emit(cjLt + " = icmp ult i64 " + cjv + ", " + lFinal);
        fn.emitTerminator("br i1 " + cjLt + ", label %" + copyBody + ", label %" + scaleBranch);

        fn.startBlock(copyBody);
        String revIdx0 = fn.nextTemp("ri0");
        String revIdx = fn.nextTemp("ri");
        String srcBp = fn.nextTemp("sbp");
        String srcBv = fn.nextTemp("sbv");
        String dstLp = fn.nextTemp("dlp");
        String ncj = fn.nextTemp("ncj");
        fn.emit(revIdx0 + " = sub i64 " + lFinal + ", 1");
        fn.emit(revIdx + " = sub i64 " + revIdx0 + ", " + cjv);
        fn.emit(srcBp + " = getelementptr i64, ptr " + bArr + ", i64 " + revIdx);
        fn.emit(srcBv + " = load i64, ptr " + srcBp);
        fn.emit(dstLp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + cjv);
        fn.emit("store i64 " + srcBv + ", ptr " + dstLp);
        fn.emit(ncj + " = add i64 " + cjv + ", 1");
        fn.emit("store i64 " + ncj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        // Apply binary exponent e2 (> 0 multiply by 2^s; < 0 divide by 2^s)
        fn.startBlock(scaleBranch);
        String e2v = fn.nextTemp("e2v");
        String e2Pos = fn.nextTemp("e2pos");
        String posCond = fn.nextLabel("q.pos.cond");
        String chkNeg = fn.nextLabel("q.chkneg");
        String negInit = fn.nextLabel("q.neg.init");
        String extractDigs = fn.nextLabel("q.digs");
        fn.emit(e2v + " = load i32, ptr " + e2Addr);
        fn.emit(e2Pos + " = icmp sgt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Pos + ", label %" + posCond + ", label %" + chkNeg);

        // Positive e2 loop
        String posBody = fn.nextLabel("q.pos.body");
        String posInCond = fn.nextLabel("q.pos.icond");
        String posInBody = fn.nextLabel("q.pos.ibody");
        String posCarryChk = fn.nextLabel("q.pos.cchk");
        String posShift = fn.nextLabel("q.pos.sh");
        String posStep = fn.nextLabel("q.pos.step");

        fn.startBlock(posCond);
        String pe = fn.nextTemp("pe");
        String peGt0 = fn.nextTemp("pegt0");
        fn.emit(pe + " = load i32, ptr " + e2Addr);
        fn.emit(peGt0 + " = icmp sgt i32 " + pe + ", 0");
        fn.emitTerminator("br i1 " + peGt0 + ", label %" + posBody + ", label %" + extractDigs);

        fn.startBlock(posBody);
        String peGt29 = fn.nextTemp("pgt29");
        String ps32 = fn.nextTemp("ps32");
        String ps64 = fn.nextTemp("ps64");
        fn.emit(peGt29 + " = icmp sgt i32 " + pe + ", 29");
        fn.emit(ps32 + " = select i1 " + peGt29 + ", i32 29, i32 " + pe);
        fn.emit(ps64 + " = zext i32 " + ps32 + " to i64");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 8, ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posInCond);
        String pjv = fn.nextTemp("pj");
        String pjGe0 = fn.nextTemp("pjge0");
        fn.emit(pjv + " = load i64, ptr " + jAddr);
        fn.emit(pjGe0 + " = icmp sge i64 " + pjv + ", 0");
        fn.emitTerminator("br i1 " + pjGe0 + ", label %" + posInBody + ", label %" + posCarryChk);

        fn.startBlock(posInBody);
        String plp = fn.nextTemp("plp");
        String plv = fn.nextTemp("plv");
        String psh = fn.nextTemp("psh");
        String pcr = fn.nextTemp("pcr");
        String psum = fn.nextTemp("psum");
        String prem = fn.nextTemp("prem");
        String pdiv = fn.nextTemp("pdiv");
        String npj = fn.nextTemp("npj");
        fn.emit(plp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + pjv);
        fn.emit(plv + " = load i64, ptr " + plp);
        fn.emit(psh + " = shl i64 " + plv + ", " + ps64);
        fn.emit(pcr + " = load i64, ptr " + carryAddr);
        fn.emit(psum + " = add i64 " + psh + ", " + pcr);
        fn.emit(prem + " = urem i64 " + psum + ", 1000000000");
        fn.emit(pdiv + " = udiv i64 " + psum + ", 1000000000");
        fn.emit("store i64 " + prem + ", ptr " + plp);
        fn.emit("store i64 " + pdiv + ", ptr " + carryAddr);
        fn.emit(npj + " = sub i64 " + pjv + ", 1");
        fn.emit("store i64 " + npj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posCarryChk);
        String finCr = fn.nextTemp("fcr");
        String hasCr = fn.nextTemp("hascr");
        fn.emit(finCr + " = load i64, ptr " + carryAddr);
        fn.emit(hasCr + " = icmp ne i64 " + finCr + ", 0");
        fn.emitTerminator("br i1 " + hasCr + ", label %" + posShift + ", label %" + posStep);

        fn.startBlock(posShift);
        for (int idx = 8; idx >= 1; idx--) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        fn.emit("store i64 " + finCr + ", ptr " + limbsArr);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = add i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
        fn.emitTerminator("br label %" + posStep);

        fn.startBlock(posStep);
        String npe = fn.nextTemp("npe");
        fn.emit(npe + " = sub i32 " + pe + ", " + ps32);
        fn.emit("store i32 " + npe + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + posCond);

        // Negative e2 loop
        fn.startBlock(chkNeg);
        String e2Neg = fn.nextTemp("e2neg");
        fn.emit(e2Neg + " = icmp slt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Neg + ", label %" + negInit + ", label %" + extractDigs);

        fn.startBlock(negInit);
        String remE0 = fn.nextTemp("reme0");
        fn.emit(remE0 + " = sub i32 0, " + e2v);
        fn.emit("store i32 " + remE0 + ", ptr " + e2Addr);
        String negCond = fn.nextLabel("q.neg.cond");
        String negChkLead = fn.nextLabel("q.neg.lead");
        String negLeadShift = fn.nextLabel("q.neg.lsh");
        String negDivInit = fn.nextLabel("q.neg.dinit");
        String negInCond = fn.nextLabel("q.neg.icond");
        String negInBody = fn.nextLabel("q.neg.ibody");
        String negPostChk = fn.nextLabel("q.neg.pchk");
        String negPostShift = fn.nextLabel("q.neg.psh");
        String negStep = fn.nextLabel("q.neg.step");
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negCond);
        String ne = fn.nextTemp("ne");
        String neGt0 = fn.nextTemp("negt0");
        fn.emit(ne + " = load i32, ptr " + e2Addr);
        fn.emit(neGt0 + " = icmp sgt i32 " + ne + ", 0");
        fn.emitTerminator("br i1 " + neGt0 + ", label %" + negChkLead + ", label %" + extractDigs);

        fn.startBlock(negChkLead);
        String l0v = fn.nextTemp("l0v");
        String l0z = fn.nextTemp("l0z");
        fn.emit(l0v + " = load i64, ptr " + limbsArr);
        fn.emit(l0z + " = icmp eq i64 " + l0v + ", 0");
        fn.emitTerminator("br i1 " + l0z + ", label %" + negLeadShift + ", label %" + negDivInit);

        fn.startBlock(negLeadShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negDivInit);
        String neGt29 = fn.nextTemp("ngt29");
        String ns32 = fn.nextTemp("ns32");
        String ns64 = fn.nextTemp("ns64");
        String oneSh = fn.nextTemp("onesh");
        String nmask = fn.nextTemp("nmask");
        fn.emit(neGt29 + " = icmp sgt i32 " + ne + ", 29");
        fn.emit(ns32 + " = select i1 " + neGt29 + ", i32 29, i32 " + ne);
        fn.emit(ns64 + " = zext i32 " + ns32 + " to i64");
        fn.emit(oneSh + " = shl i64 1, " + ns64);
        fn.emit(nmask + " = sub i64 " + oneSh + ", 1");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negInCond);
        String njv = fn.nextTemp("nj");
        String njLt9 = fn.nextTemp("njlt9");
        fn.emit(njv + " = load i64, ptr " + jAddr);
        fn.emit(njLt9 + " = icmp ult i64 " + njv + ", 9");
        fn.emitTerminator("br i1 " + njLt9 + ", label %" + negInBody + ", label %" + negPostChk);

        fn.startBlock(negInBody);
        String nlp = fn.nextTemp("nlp");
        String nlv = fn.nextTemp("nlv");
        String nrm = fn.nextTemp("nrm");
        String nmul = fn.nextTemp("nmul");
        String nsum = fn.nextTemp("nsum");
        String nq = fn.nextTemp("nq");
        String nrem = fn.nextTemp("nrem");
        String nnj = fn.nextTemp("nnj");
        fn.emit(nlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + njv);
        fn.emit(nlv + " = load i64, ptr " + nlp);
        fn.emit(nrm + " = load i64, ptr " + carryAddr);
        fn.emit(nmul + " = mul i64 " + nrm + ", 1000000000");
        fn.emit(nsum + " = add i64 " + nmul + ", " + nlv);
        fn.emit(nq + " = lshr i64 " + nsum + ", " + ns64);
        fn.emit(nrem + " = and i64 " + nsum + ", " + nmask);
        fn.emit("store i64 " + nq + ", ptr " + nlp);
        fn.emit("store i64 " + nrem + ", ptr " + carryAddr);
        fn.emit(nnj + " = add i64 " + njv + ", 1");
        fn.emit("store i64 " + nnj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negPostChk);
        String pl0v = fn.nextTemp("pl0v");
        String pl0z = fn.nextTemp("pl0z");
        fn.emit(pl0v + " = load i64, ptr " + limbsArr);
        fn.emit(pl0z + " = icmp eq i64 " + pl0v + ", 0");
        fn.emitTerminator("br i1 " + pl0z + ", label %" + negPostShift + ", label %" + negStep);

        fn.startBlock(negPostShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negStep);

        fn.startBlock(negStep);
        String nne = fn.nextTemp("nne");
        fn.emit(nne + " = sub i32 " + ne + ", " + ns32);
        fn.emit("store i32 " + nne + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + negCond);

        // Extract digits from limbs[0..5] into digs[0..54]
        fn.startBlock(extractDigs);
        String firstLimb = fn.nextTemp("flimb");
        fn.emit(firstLimb + " = load i64, ptr " + limbsArr);
        fn.emit("store i64 " + firstLimb + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + d0LenAddr);

        String d0Loop = fn.nextLabel("q.d0.loop");
        String d0RevInit = fn.nextLabel("q.d0.rinit");
        String d0RevCond = fn.nextLabel("q.d0.rcond");
        String d0RevBody = fn.nextLabel("q.d0.rbody");
        String restInit = fn.nextLabel("q.rest.init");
        String restCond = fn.nextLabel("q.rest.cond");
        String restBody = fn.nextLabel("q.rest.body");
        String restInCond = fn.nextLabel("q.rest.icond");
        String restInBody = fn.nextLabel("q.rest.ibody");
        String restStep = fn.nextLabel("q.rest.step");
        String roundLbl = fn.nextLabel("q.round");
        fn.emitTerminator("br label %" + d0Loop);

        fn.startBlock(d0Loop);
        String d0c = fn.nextTemp("d0c");
        String d0q = fn.nextTemp("d0q");
        String d0r = fn.nextTemp("d0r");
        String d0r8 = fn.nextTemp("d0r8");
        String d0l = fn.nextTemp("d0l");
        String t0p = fn.nextTemp("t0p");
        String d0nl = fn.nextTemp("d0nl");
        String d0more = fn.nextTemp("d0more");
        fn.emit(d0c + " = load i64, ptr " + curAddr);
        fn.emit(d0q + " = udiv i64 " + d0c + ", 10");
        fn.emit(d0r + " = urem i64 " + d0c + ", 10");
        fn.emit(d0r8 + " = trunc i64 " + d0r + " to i8");
        fn.emit(d0l + " = load i64, ptr " + d0LenAddr);
        fn.emit(t0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + d0l);
        fn.emit("store i8 " + d0r8 + ", ptr " + t0p);
        fn.emit(d0nl + " = add i64 " + d0l + ", 1");
        fn.emit("store i64 " + d0nl + ", ptr " + d0LenAddr);
        fn.emit("store i64 " + d0q + ", ptr " + curAddr);
        fn.emit(d0more + " = icmp ne i64 " + d0q + ", 0");
        fn.emitTerminator("br i1 " + d0more + ", label %" + d0Loop + ", label %" + d0RevInit);

        fn.startBlock(d0RevInit);
        String d0Final = fn.nextTemp("d0fin");
        String scFin = fn.nextTemp("scfin");
        String scP8 = fn.nextTemp("scp8");
        String scM9 = fn.nextTemp("scm9");
        String d0f32 = fn.nextTemp("d0f32");
        String e10a = fn.nextTemp("e10a");
        String e10 = fn.nextTemp("e10");
        fn.emit(d0Final + " = load i64, ptr " + d0LenAddr);
        fn.emit(scFin + " = load i32, ptr " + scaleAddr);
        fn.emit(scP8 + " = add i32 " + scFin + ", 8");
        fn.emit(scM9 + " = mul i32 " + scP8 + ", 9");
        fn.emit(d0f32 + " = trunc i64 " + d0Final + " to i32");
        fn.emit(e10a + " = add i32 " + scM9 + ", " + d0f32);
        fn.emit(e10 + " = sub i32 " + e10a + ", 1");
        fn.emit("store i32 " + e10 + ", ptr " + exp10Addr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        fn.startBlock(d0RevCond);
        String dj = fn.nextTemp("dj");
        String djLt = fn.nextTemp("djlt");
        fn.emit(dj + " = load i64, ptr " + jAddr);
        fn.emit(djLt + " = icmp ult i64 " + dj + ", " + d0Final);
        fn.emitTerminator("br i1 " + djLt + ", label %" + d0RevBody + ", label %" + restInit);

        fn.startBlock(d0RevBody);
        String d0m1 = fn.nextTemp("d0m1");
        String srcI = fn.nextTemp("srci");
        String st0p = fn.nextTemp("st0p");
        String st0v = fn.nextTemp("st0v");
        String dgp = fn.nextTemp("dgp");
        String ndj = fn.nextTemp("ndj");
        fn.emit(d0m1 + " = sub i64 " + d0Final + ", 1");
        fn.emit(srcI + " = sub i64 " + d0m1 + ", " + dj);
        fn.emit(st0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + srcI);
        fn.emit(st0v + " = load i8, ptr " + st0p);
        fn.emit(dgp + " = getelementptr i8, ptr " + digsArr + ", i64 " + dj);
        fn.emit("store i8 " + st0v + ", ptr " + dgp);
        fn.emit(ndj + " = add i64 " + dj + ", 1");
        fn.emit("store i64 " + ndj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        // Limbs 1..5 -> 9 digits each
        fn.startBlock(restInit);
        fn.emit("store i64 " + d0Final + ", ptr " + digPosAddr);
        fn.emit("store i64 1, ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        fn.startBlock(restCond);
        String rj = fn.nextTemp("rj");
        String rjLt = fn.nextTemp("rjlt");
        fn.emit(rj + " = load i64, ptr " + jAddr);
        fn.emit(rjLt + " = icmp ult i64 " + rj + ", 6");
        fn.emitTerminator("br i1 " + rjLt + ", label %" + restBody + ", label %" + roundLbl);

        fn.startBlock(restBody);
        String rlp = fn.nextTemp("rlp");
        String rlv = fn.nextTemp("rlv");
        fn.emit(rlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + rj);
        fn.emit(rlv + " = load i64, ptr " + rlp);
        fn.emit("store i64 " + rlv + ", ptr " + curAddr);
        fn.emit("store i64 8, ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restInCond);
        String rk = fn.nextTemp("rk");
        String rkGe0 = fn.nextTemp("rkge0");
        fn.emit(rk + " = load i64, ptr " + kAddr);
        fn.emit(rkGe0 + " = icmp sge i64 " + rk + ", 0");
        fn.emitTerminator("br i1 " + rkGe0 + ", label %" + restInBody + ", label %" + restStep);

        fn.startBlock(restInBody);
        String rc = fn.nextTemp("rc");
        String rq = fn.nextTemp("rq");
        String rr = fn.nextTemp("rr");
        String rr8 = fn.nextTemp("rr8");
        String rdp = fn.nextTemp("rdp");
        String rIdx = fn.nextTemp("ridx");
        String rDst = fn.nextTemp("rdst");
        String nrk = fn.nextTemp("nrk");
        fn.emit(rc + " = load i64, ptr " + curAddr);
        fn.emit(rq + " = udiv i64 " + rc + ", 10");
        fn.emit(rr + " = urem i64 " + rc + ", 10");
        fn.emit(rr8 + " = trunc i64 " + rr + " to i8");
        fn.emit(rdp + " = load i64, ptr " + digPosAddr);
        fn.emit(rIdx + " = add i64 " + rdp + ", " + rk);
        fn.emit(rDst + " = getelementptr i8, ptr " + digsArr + ", i64 " + rIdx);
        fn.emit("store i8 " + rr8 + ", ptr " + rDst);
        fn.emit("store i64 " + rq + ", ptr " + curAddr);
        fn.emit(nrk + " = sub i64 " + rk + ", 1");
        fn.emit("store i64 " + nrk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restStep);
        String cdp = fn.nextTemp("cdp");
        String ndp = fn.nextTemp("ndp");
        String nrj = fn.nextTemp("nrj");
        fn.emit(cdp + " = load i64, ptr " + digPosAddr);
        fn.emit(ndp + " = add i64 " + cdp + ", 9");
        fn.emit("store i64 " + ndp + ", ptr " + digPosAddr);
        fn.emit(nrj + " = add i64 " + rj + ", 1");
        fn.emit("store i64 " + nrj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        // Round digs[0..33] using digs[34] >= 5
        fn.startBlock(roundLbl);
        String d34p = fn.nextTemp("d34p");
        String d34 = fn.nextTemp("d34");
        String needRnd = fn.nextTemp("nrnd");
        String rndInit = fn.nextLabel("q.rnd.init");
        String rndCond = fn.nextLabel("q.rnd.cond");
        String rndBody = fn.nextLabel("q.rnd.body");
        String rndWrap = fn.nextLabel("q.rnd.wrap");
        String rndStop = fn.nextLabel("q.rnd.stop");
        String rndCarryOut = fn.nextLabel("q.rnd.cout");
        String rndOverflow = fn.nextLabel("q.rnd.ovf");
        String stripInit = fn.nextLabel("q.strip.init");

        fn.emit(d34p + " = getelementptr i8, ptr " + digsArr + ", i64 34");
        fn.emit(d34 + " = load i8, ptr " + d34p);
        fn.emit(needRnd + " = icmp uge i8 " + d34 + ", 5");
        fn.emitTerminator("br i1 " + needRnd + ", label %" + rndInit + ", label %" + stripInit);

        fn.startBlock(rndInit);
        fn.emit("store i64 33, ptr " + kAddr);
        fn.emit("store i64 1, ptr " + carryAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndCond);
        String rdk = fn.nextTemp("rdk");
        String rdkGe0 = fn.nextTemp("rdkge0");
        fn.emit(rdk + " = load i64, ptr " + kAddr);
        fn.emit(rdkGe0 + " = icmp sge i64 " + rdk + ", 0");
        fn.emitTerminator("br i1 " + rdkGe0 + ", label %" + rndBody + ", label %" + rndCarryOut);

        fn.startBlock(rndBody);
        String rkp = fn.nextTemp("rkp");
        String rkv = fn.nextTemp("rkv");
        String rkInc = fn.nextTemp("rkinc");
        String isTen = fn.nextTemp("isten");
        fn.emit(rkp + " = getelementptr i8, ptr " + digsArr + ", i64 " + rdk);
        fn.emit(rkv + " = load i8, ptr " + rkp);
        fn.emit(rkInc + " = add i8 " + rkv + ", 1");
        fn.emit(isTen + " = icmp eq i8 " + rkInc + ", 10");
        fn.emitTerminator("br i1 " + isTen + ", label %" + rndWrap + ", label %" + rndStop);

        fn.startBlock(rndWrap);
        String nrdk = fn.nextTemp("nrdk");
        fn.emit("store i8 0, ptr " + rkp);
        fn.emit(nrdk + " = sub i64 " + rdk + ", 1");
        fn.emit("store i64 " + nrdk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndStop);
        fn.emit("store i8 " + rkInc + ", ptr " + rkp);
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emitTerminator("br label %" + stripInit);

        fn.startBlock(rndCarryOut);
        String rcOut = fn.nextTemp("rcout");
        String hasCO = fn.nextTemp("hasco");
        fn.emit(rcOut + " = load i64, ptr " + carryAddr);
        fn.emit(hasCO + " = icmp ne i64 " + rcOut + ", 0");
        fn.emitTerminator("br i1 " + hasCO + ", label %" + rndOverflow + ", label %" + stripInit);

        fn.startBlock(rndOverflow);
        // All 34 digits wrapped to 0 -> set digs[0] = 1 and exp10 += 1
        fn.emit("store i8 1, ptr " + digsArr);
        String oe10 = fn.nextTemp("oe10");
        String ne10 = fn.nextTemp("ne10");
        fn.emit(oe10 + " = load i32, ptr " + exp10Addr);
        fn.emit(ne10 + " = add i32 " + oe10 + ", 1");
        fn.emit("store i32 " + ne10 + ", ptr " + exp10Addr);
        fn.emitTerminator("br label %" + stripInit);

        // Strip trailing zeros from digs[0..33]
        fn.startBlock(stripInit);
        fn.emit("store i64 34, ptr " + sigLenAddr);
        String stripCond = fn.nextLabel("q.strip.cond");
        String stripChk = fn.nextLabel("q.strip.chk");
        String stripDec = fn.nextLabel("q.strip.dec");
        String fmtInit = fn.nextLabel("q.fmt.init");
        fn.emitTerminator("br label %" + stripCond);

        fn.startBlock(stripCond);
        String slv = fn.nextTemp("slv");
        String slGt1 = fn.nextTemp("slgt1");
        fn.emit(slv + " = load i64, ptr " + sigLenAddr);
        fn.emit(slGt1 + " = icmp ugt i64 " + slv + ", 1");
        fn.emitTerminator("br i1 " + slGt1 + ", label %" + stripChk + ", label %" + fmtInit);

        fn.startBlock(stripChk);
        String slm1 = fn.nextTemp("slm1");
        String slp = fn.nextTemp("slp");
        String sld = fn.nextTemp("sld");
        String sldz = fn.nextTemp("sldz");
        fn.emit(slm1 + " = sub i64 " + slv + ", 1");
        fn.emit(slp + " = getelementptr i8, ptr " + digsArr + ", i64 " + slm1);
        fn.emit(sld + " = load i8, ptr " + slp);
        fn.emit(sldz + " = icmp eq i8 " + sld + ", 0");
        fn.emitTerminator("br i1 " + sldz + ", label %" + stripDec + ", label %" + fmtInit);

        fn.startBlock(stripDec);
        fn.emit("store i64 " + slm1 + ", ptr " + sigLenAddr);
        fn.emitTerminator("br label %" + stripCond);

        // Format into heap buffer (96 bytes)
        fn.startBlock(fmtInit);
        String buf = fn.nextTemp("buf");
        String sigLen = fn.nextTemp("siglen");
        String e10Fin = fn.nextTemp("e10f");
        fn.emit(buf + " = call ptr @malloc(i64 96)");
        fn.emit("store i64 0, ptr " + outPosAddr);
        fn.emit(sigLen + " = load i64, ptr " + sigLenAddr);
        fn.emit(e10Fin + " = load i32, ptr " + exp10Addr);

        String signWriteLbl = fn.nextLabel("q.fmt.sign");
        String modeDecideLbl = fn.nextLabel("q.fmt.mode");
        fn.emitTerminator("br i1 " + sign + ", label %" + signWriteLbl + ", label %" + modeDecideLbl);

        fn.startBlock(signWriteLbl);
        emitAppendByte(fn, buf, outPosAddr, "45");
        fn.emitTerminator("br label %" + modeDecideLbl);

        fn.startBlock(modeDecideLbl);
        String geM4 = fn.nextTemp("gem4");
        String lt34 = fn.nextTemp("lt34");
        String useFixed = fn.nextTemp("usefix");
        String fixedLbl = fn.nextLabel("q.fmt.fix");
        String sciLbl = fn.nextLabel("q.fmt.sci");
        String doneLbl = fn.nextLabel("q.fmt.done");
        fn.emit(geM4 + " = icmp sge i32 " + e10Fin + ", -4");
        fn.emit(lt34 + " = icmp slt i32 " + e10Fin + ", 34");
        fn.emit(useFixed + " = and i1 " + geM4 + ", " + lt34);
        fn.emitTerminator("br i1 " + useFixed + ", label %" + fixedLbl + ", label %" + sciLbl);

        // Fixed notation
        fn.startBlock(fixedLbl);
        String e10Lt0 = fn.nextTemp("e10lt0");
        String fixSmallLbl = fn.nextLabel("q.fix.small");
        String fixGe0Lbl = fn.nextLabel("q.fix.ge0");
        String fixIntLbl = fn.nextLabel("q.fix.int");
        String fixFracLbl = fn.nextLabel("q.fix.frac");
        fn.emit(e10Lt0 + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Lt0 + ", label %" + fixSmallLbl + ", label %" + fixGe0Lbl);

        // 0.000...<digs>
        fn.startBlock(fixSmallLbl);
        emitAppendByte(fn, buf, outPosAddr, "48"); // '0'
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        String negE10 = fn.nextTemp("ne10");
        String leadZ32 = fn.nextTemp("lz32");
        String leadZ64 = fn.nextTemp("lz64");
        fn.emit(negE10 + " = sub i32 0, " + e10Fin);
        fn.emit(leadZ32 + " = sub i32 " + negE10 + ", 1");
        fn.emit(leadZ64 + " = zext i32 " + leadZ32 + " to i64");
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", leadZ64, jAddr);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(fixGe0Lbl);
        String e10Ext = fn.nextTemp("e10ext");
        String sigM1 = fn.nextTemp("sigm1");
        String isIntFmt = fn.nextTemp("isint");
        fn.emit(e10Ext + " = sext i32 " + e10Fin + " to i64");
        fn.emit(sigM1 + " = sub i64 " + sigLen + ", 1");
        fn.emit(isIntFmt + " = icmp sge i64 " + e10Ext + ", " + sigM1);
        fn.emitTerminator("br i1 " + isIntFmt + ", label %" + fixIntLbl + ", label %" + fixFracLbl);

        // <digs>000...
        fn.startBlock(fixIntLbl);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        String trailZ = fn.nextTemp("tz");
        fn.emit(trailZ + " = sub i64 " + e10Ext + ", " + sigM1);
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", trailZ, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // <digs[0..dotPos)>.<digs[dotPos..sigLen)>
        fn.startBlock(fixFracLbl);
        String dotPos = fn.nextTemp("dotpos");
        fn.emit(dotPos + " = add i64 " + e10Ext + ", 1");
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", dotPos, jAddr);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, dotPos, sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // Scientific notation: d[.ddd...]e[+/-]ee...
        fn.startBlock(sciLbl);
        String d0b = fn.nextTemp("d0b");
        String d0ch = fn.nextTemp("d0ch");
        String hasMoreDigs = fn.nextTemp("hmd");
        String sciFracLbl = fn.nextLabel("q.sci.frac");
        String sciExpLbl = fn.nextLabel("q.sci.exp");
        fn.emit(d0b + " = load i8, ptr " + digsArr);
        fn.emit(d0ch + " = add i8 " + d0b + ", 48");
        emitAppendByte(fn, buf, outPosAddr, d0ch);
        fn.emit(hasMoreDigs + " = icmp ugt i64 " + sigLen + ", 1");
        fn.emitTerminator("br i1 " + hasMoreDigs + ", label %" + sciFracLbl + ", label %" + sciExpLbl);

        fn.startBlock(sciFracLbl);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "1", sigLen, jAddr);
        fn.emitTerminator("br label %" + sciExpLbl);

        fn.startBlock(sciExpLbl);
        emitAppendByte(fn, buf, outPosAddr, "101"); // 'e'
        String eNeg = fn.nextTemp("eneg");
        String eSignCh = fn.nextTemp("esch");
        String eNegVal = fn.nextTemp("env");
        String eAbs32 = fn.nextTemp("ea32");
        String eAbs64 = fn.nextTemp("ea64");
        fn.emit(eNeg + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emit(eSignCh + " = select i1 " + eNeg + ", i8 45, i8 43"); // '-' : '+'
        emitAppendByte(fn, buf, outPosAddr, eSignCh);
        fn.emit(eNegVal + " = sub i32 0, " + e10Fin);
        fn.emit(eAbs32 + " = select i1 " + eNeg + ", i32 " + eNegVal + ", i32 " + e10Fin);
        fn.emit(eAbs64 + " = zext i32 " + eAbs32 + " to i64");
        fn.emit("store i64 " + eAbs64 + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + eLenAddr);

        String eLoop = fn.nextLabel("q.exp.loop");
        String ePadChk = fn.nextLabel("q.exp.pchk");
        String ePadZero = fn.nextLabel("q.exp.p0");
        String eEmitInit = fn.nextLabel("q.exp.einit");
        String eEmitCond = fn.nextLabel("q.exp.econd");
        String eEmitBody = fn.nextLabel("q.exp.ebody");
        fn.emitTerminator("br label %" + eLoop);

        fn.startBlock(eLoop);
        String ec = fn.nextTemp("ec");
        String eq = fn.nextTemp("eq");
        String er = fn.nextTemp("er");
        String er8 = fn.nextTemp("er8");
        String erch = fn.nextTemp("erch");
        String el = fn.nextTemp("el");
        String ep = fn.nextTemp("ep");
        String enl = fn.nextTemp("enl");
        String emore = fn.nextTemp("emore");
        fn.emit(ec + " = load i64, ptr " + curAddr);
        fn.emit(eq + " = udiv i64 " + ec + ", 10");
        fn.emit(er + " = urem i64 " + ec + ", 10");
        fn.emit(er8 + " = trunc i64 " + er + " to i8");
        fn.emit(erch + " = add i8 " + er8 + ", 48");
        fn.emit(el + " = load i64, ptr " + eLenAddr);
        fn.emit(ep + " = getelementptr i8, ptr " + ebufArr + ", i64 " + el);
        fn.emit("store i8 " + erch + ", ptr " + ep);
        fn.emit(enl + " = add i64 " + el + ", 1");
        fn.emit("store i64 " + enl + ", ptr " + eLenAddr);
        fn.emit("store i64 " + eq + ", ptr " + curAddr);
        fn.emit(emore + " = icmp ne i64 " + eq + ", 0");
        fn.emitTerminator("br i1 " + emore + ", label %" + eLoop + ", label %" + ePadChk);

        fn.startBlock(ePadChk);
        String elFin = fn.nextTemp("elfin");
        String needPad = fn.nextTemp("npad");
        fn.emit(elFin + " = load i64, ptr " + eLenAddr);
        fn.emit(needPad + " = icmp ult i64 " + elFin + ", 2");
        fn.emitTerminator("br i1 " + needPad + ", label %" + ePadZero + ", label %" + eEmitInit);

        fn.startBlock(ePadZero);
        emitAppendByte(fn, buf, outPosAddr, "48");
        fn.emitTerminator("br label %" + eEmitInit);

        fn.startBlock(eEmitInit);
        String elM1 = fn.nextTemp("elm1");
        fn.emit(elM1 + " = sub i64 " + elFin + ", 1");
        fn.emit("store i64 " + elM1 + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        fn.startBlock(eEmitCond);
        String ej = fn.nextTemp("ej");
        String ejGe0 = fn.nextTemp("ejge0");
        fn.emit(ej + " = load i64, ptr " + jAddr);
        fn.emit(ejGe0 + " = icmp sge i64 " + ej + ", 0");
        fn.emitTerminator("br i1 " + ejGe0 + ", label %" + eEmitBody + ", label %" + doneLbl);

        fn.startBlock(eEmitBody);
        String ebp = fn.nextTemp("ebp");
        String ebch = fn.nextTemp("ebch");
        String nej = fn.nextTemp("nej");
        fn.emit(ebp + " = getelementptr i8, ptr " + ebufArr + ", i64 " + ej);
        fn.emit(ebch + " = load i8, ptr " + ebp);
        emitAppendByte(fn, buf, outPosAddr, ebch);
        fn.emit(nej + " = sub i64 " + ej + ", 1");
        fn.emit("store i64 " + nej + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        // Null-terminate and return { ptr, i64 }
        fn.startBlock(doneLbl);
        String finalLen = fn.nextTemp("flen");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(finalLen + " = load i64, ptr " + outPosAddr);
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, finalLen, "qs");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitShiftLimbsLeft(FunctionBuilder fn, String limbsArr, String scaleAddr) {
        for (int idx = 0; idx < 8; idx++) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx + 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        String lastP = fn.nextTemp("lp8");
        fn.emit(lastP + " = getelementptr i64, ptr " + limbsArr + ", i64 8");
        fn.emit("store i64 0, ptr " + lastP);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = sub i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
    }

    private void emitAppendByte(FunctionBuilder fn, String buf, String outPosAddr, String byteOperand) {
        String p = fn.nextTemp("op");
        String dst = fn.nextTemp("od");
        String np = fn.nextTemp("nop");
        fn.emit(p + " = load i64, ptr " + outPosAddr);
        fn.emit(dst + " = getelementptr i8, ptr " + buf + ", i64 " + p);
        fn.emit("store i8 " + byteOperand + ", ptr " + dst);
        fn.emit(np + " = add i64 " + p + ", 1");
        fn.emit("store i64 " + np + ", ptr " + outPosAddr);
    }

    private void emitAppendRepeatedByte(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String byteOperand,
            String countOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.rep.cond");
        String bodyLbl = fn.nextLabel("q.rep.body");
        String endLbl = fn.nextLabel("q.rep.end");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("ri");
        String cmp = fn.nextTemp("rcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + countOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        emitAppendByte(fn, buf, outPosAddr, byteOperand);
        String ni = fn.nextTemp("rni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }

    private void emitAppendDigitsRange(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String digsArr,
            String startOperand,
            String endOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.dr.cond");
        String bodyLbl = fn.nextLabel("q.dr.body");
        String endLbl = fn.nextLabel("q.dr.end");
        fn.emit("store i64 " + startOperand + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("di");
        String cmp = fn.nextTemp("dcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + endOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        String dp = fn.nextTemp("ddp");
        String dv = fn.nextTemp("ddv");
        String ch = fn.nextTemp("dch");
        String ni = fn.nextTemp("dni");
        fn.emit(dp + " = getelementptr i8, ptr " + digsArr + ", i64 " + i);
        fn.emit(dv + " = load i8, ptr " + dp);
        fn.emit(ch + " = add i8 " + dv + ", 48");
        emitAppendByte(fn, buf, outPosAddr, ch);
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }


    private void emitParseIntHelper(String fnName, boolean signed) {
        declareAbort();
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
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitParseF64Helper() {
        declareAbort();
        module.declareExtern("strtod", "declare double @strtod(ptr, ptr)");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal double @" + PARSE_F64_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String endAddr = fn.emitEntryAlloca("ptr", "end");
        String cReady = fn.nextTemp("cr");
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isEmpty = fn.nextTemp("empty");
        String failLbl = fn.nextLabel("pf.fail");
        String parseLbl = fn.nextLabel("pf.parse");
        String okLbl = fn.nextLabel("pf.ok");

        fn.emit(cReady + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_TO_C_READY_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cReady + ", 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cReady + ", 1");
        fn.emit(isEmpty + " = icmp eq i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + failLbl + ", label %" + parseLbl);

        fn.startBlock(parseLbl);
        String val = fn.nextTemp("val");
        String endPtr = fn.nextTemp("endp");
        String expectedEnd = fn.nextTemp("exp");
        String fullMatch = fn.nextTemp("ok");
        fn.emit(val + " = call double @strtod(ptr " + ptr + ", ptr " + endAddr + ")");
        fn.emit(endPtr + " = load ptr, ptr " + endAddr);
        fn.emit(expectedEnd + " = getelementptr i8, ptr " + ptr + ", i64 " + len);
        fn.emit(fullMatch + " = icmp eq ptr " + endPtr + ", " + expectedEnd);
        fn.emitTerminator("br i1 " + fullMatch + ", label %" + okLbl + ", label %" + failLbl);

        fn.startBlock(okLbl);
        fn.emitTerminator("ret double " + val);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitParseBoolHelper() {
        declareAbort();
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
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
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