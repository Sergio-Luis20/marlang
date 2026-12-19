package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;

public final class LlvmCodeGenerator implements ASTVisitor<LlvmValue, LlvmCodeGenerator.CodegenContext> {

    private static final String GLOBAL_INIT_FN = "__mar_init_globals";
    private static final String STR_C_STRING_FN = "__mar_str_c_string";
    private static final String STR_IS_NULL_TERM_FN = "__mar_str_is_null_terminated";
    private static final String STR_TO_C_READY_FN = "__mar_str_to_c_ready";
    private static final String STR_CONCAT_FN = "__mar_str_concat";
    private static final String STR_EQ_FN = "__mar_str_eq";
    private static final String STR_HASH_FN = "__mar_str_hash";
    private static final String I64_TO_STR_FN = "__mar_i64_to_string";
    private static final String U64_TO_STR_FN = "__mar_u64_to_string";
    private static final String I128_TO_STR_FN = "__mar_i128_to_string";
    private static final String U128_TO_STR_FN = "__mar_u128_to_string";
    private static final String CHAR_TO_STR_FN = "__mar_char_to_string";
    private static final String F64_TO_STR_FN = "__mar_f64_to_string";
    private static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    private static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    private static final String BYTES_HASH_FN = "__mar_bytes_hash";

    public static final class CodegenContext {
        private final FunctionBuilder fn;
        private final Map<VariableSymbol, String> localAddresses;
        private final Deque<JumpTarget> breakTargets = new ArrayDeque<>();
        private final Deque<JumpTarget> continueTargets = new ArrayDeque<>();
        private final Map<String, JumpTarget> labeledBreakTargets = new HashMap<>();
        private final Map<String, JumpTarget> labeledContinueTargets = new HashMap<>();
        private final Deque<YieldTarget> yieldTargets = new ArrayDeque<>();
        private final SemanticType returnType;
        private final String thisPtr;
        private final CompositeSemanticType currentType;
        private String pendingLabel;

        public record JumpTarget(String label) {
        }

        public record YieldTarget(String slotPtr, SemanticType targetType, String mergeLabel) {
        }

        public CodegenContext(FunctionBuilder fn, Map<VariableSymbol, String> localAddresses, SemanticType returnType) {
            this(fn, localAddresses, returnType, null, null);
        }

        public CodegenContext(
                FunctionBuilder fn,
                Map<VariableSymbol, String> localAddresses,
                SemanticType returnType,
                String thisPtr,
                CompositeSemanticType currentType
        ) {
            this.fn = fn;
            this.localAddresses = localAddresses;
            this.returnType = returnType;
            this.thisPtr = thisPtr;
            this.currentType = currentType;
        }

        public FunctionBuilder fn() {
            return fn;
        }

        public String consumePendingLabel() {
            String label = pendingLabel;
            pendingLabel = null;
            return label;
        }

        public void setPendingLabel(String label) {
            this.pendingLabel = label;
        }
    }

    private final SemanticModel model;
    private final IrModuleBuilder module = new IrModuleBuilder();
    private final Map<VariableSymbol, String> globalAddresses = new IdentityHashMap<>();
    private final Map<FieldSymbol, String> staticFieldAddresses = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, String> fieldInitFunctions = new IdentityHashMap<>();

    private boolean hasGlobalInitializer = false;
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

    public LlvmCodeGenerator(SemanticModel model) {
        this.model = Objects.requireNonNull(model, "model cannot be null");
    }

    public String generate(List<Statement> topLevelDeclarations) {
        if (model.hasErrors()) {
            throw new IllegalStateException("Cannot generate LLVM IR when semantic analysis reported errors.");
        }

        module.addComment("Generated by the Mar compiler (LLVM IR, opaque pointers)");

        for (CompositeSemanticType composite : model.declaredTypes()) {
            module.addTypeDefinition(LlvmTypeMapper.defineCompositeType(composite));
        }

        List<Statement> typeDecls = new ArrayList<>();
        List<VariableDeclarationStatement> globalDecls = new ArrayList<>();
        List<FunctionDeclarationStatement> functionDecls = new ArrayList<>();

        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof StructDeclarationStatement || stmt instanceof UnionDeclarationStatement) {
                typeDecls.add(stmt);
                emitStaticFieldDeclarations(stmt);
            } else if (stmt instanceof VariableDeclarationStatement varDecl) {
                globalDecls.add(varDecl);
                emitGlobalDeclaration(varDecl);
            } else if (stmt instanceof FunctionDeclarationStatement fnDecl) {
                functionDecls.add(fnDecl);
                emitExternFunctionIfNeeded(fnDecl);
            }
        }

        emitGlobalInitializerFunction(globalDecls, typeDecls);

        for (Statement typeDecl : typeDecls) {
            emitCompositeMembers(typeDecl);
        }

        for (FunctionDeclarationStatement fnDecl : functionDecls) {
            if (fnDecl.body() != null) {
                emitFunctionDefinition(fnDecl);
            }
        }

        model.getMainFunction().ifPresent(this::emitMainWrapperIfNeeded);
        emitRequestedRuntimeHelpers();

        return module.build();
    }

    // ==================== Top-Level Declarations & Main Wrapper ====================

    private void emitGlobalDeclaration(VariableDeclarationStatement decl) {
        for (VariableDeclarator declarator : decl.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for global '" + declarator.name().lexeme() + "'")
            );
            String llvmName = "@" + NameMangler.mangleGlobalVariable(sym);
            String llvmType = LlvmTypeMapper.map(sym.type());
            globalAddresses.put(sym, llvmName);

            if (sym.isExtern()) {
                module.declareExtern(sym.name(), llvmName + " = external global " + llvmType);
            } else {
                String linkage = sym.isModulePrivate() ? "internal " : "";
                module.addGlobalDefinition(
                        llvmName + " = " + linkage + "global " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type())
                );
            }
        }
    }

    private void emitExternFunctionIfNeeded(FunctionDeclarationStatement decl) {
        if (decl.body() != null) {
            return;
        }
        FunctionSymbol sym = getFunctionSymbol(decl);
        FunctionSemanticType sig = sym.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());
        StringBuilder params = new StringBuilder();
        int fixedCount = sig.minArity();

        for (int i = 0; i < fixedCount; i++) {
            if (i > 0) {
                params.append(", ");
            }
            params.append(LlvmTypeMapper.map(sig.parameterTypes().get(i)));
        }
        if (sig.variadic()) {
            if (fixedCount > 0) {
                params.append(", ");
            }
            params.append("...");
        }

        String mangled = NameMangler.mangleFunction(sym, model);
        module.declareExtern(mangled, "declare " + retType + " @" + mangled + "(" + params + ")");
    }

    private void emitFunctionDefinition(FunctionDeclarationStatement decl) {
        FunctionSymbol sym = getFunctionSymbol(decl);
        FunctionSemanticType sig = sym.signature();
        String mangled = NameMangler.mangleFunction(sym, model);
        String retType = LlvmTypeMapper.map(sig.returnType());
        boolean isUserMainWrapperTarget = NameMangler.USER_MAIN_SYMBOL.equals(mangled);
        boolean isDirectMain = "main".equals(mangled);

        String linkage = (sym.isModulePrivate() || isUserMainWrapperTarget) ? "internal " : "";
        String inlineAttr = sym.isInline() ? " inlinehint" : "";

        List<Parameter> rawParams = decl.parameters();
        StringBuilder paramHeader = new StringBuilder();
        List<VariableSymbol> paramSymbols = new ArrayList<>(rawParams.size());
        List<String> paramArgNames = new ArrayList<>(rawParams.size());

        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            VariableSymbol paramSym = model.getParameterDeclaration(param).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for parameter '" + param.name().lexeme() + "'")
            );
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String argName = "%arg." + sanitizeHint(paramSym.name()) + "." + i;

            if (i > 0) {
                paramHeader.append(", ");
            }
            paramHeader.append(paramLlvmType).append(' ').append(argName);
            paramSymbols.add(paramSym);
            paramArgNames.add(argName);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define " + linkage + retType + " @" + mangled + "(" + paramHeader + ")" + inlineAttr
        );

        Map<VariableSymbol, String> locals = new IdentityHashMap<>();
        CodegenContext ctx = new CodegenContext(fn, locals, sig.returnType());

        if (isDirectMain && hasGlobalInitializer) {
            fn.emit("call void @" + GLOBAL_INIT_FN + "()");
        }

        for (int i = 0; i < paramSymbols.size(); i++) {
            VariableSymbol paramSym = paramSymbols.get(i);
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String slot = fn.emitEntryAlloca(paramLlvmType, sanitizeHint(paramSym.name()));
            fn.emit("store " + paramLlvmType + " " + paramArgNames.get(i) + ", ptr " + slot);
            locals.put(paramSym, slot);
        }

        for (Statement stmt : decl.body().statements()) {
            stmt.accept(this, ctx);
        }

        if (!fn.isTerminated()) {
            if (sig.returnType().isVoid()) {
                fn.emitTerminator("ret void");
            } else {
                fn.emitTerminator("unreachable");
            }
        }

        module.addFunction(fn);
    }

    private void emitMainWrapperIfNeeded(FunctionSymbol mainSym) {
        String mangled = NameMangler.mangleFunction(mainSym, model);
        if ("main".equals(mangled)) {
            return;
        }

        FunctionSemanticType sig = mainSym.signature();
        boolean returnsInt = sig.returnType() == PrimitiveType.INT;
        boolean takesArgs = !sig.parameterTypes().isEmpty();

        FunctionBuilder fn = new FunctionBuilder("define i32 @main(i32 %argc, ptr %argv)");
        if (hasGlobalInitializer) {
            fn.emit("call void @" + GLOBAL_INIT_FN + "()");
        }

        if (!takesArgs) {
            if (returnsInt) {
                String res = fn.nextTemp("ret");
                fn.emit(res + " = call i32 @" + mangled + "()");
                fn.emitTerminator("ret i32 " + res);
            } else {
                fn.emit("call void @" + mangled + "()");
                fn.emitTerminator("ret i32 0");
            }
            module.addFunction(fn);
            return;
        }

        declareStrlen();

        String argc64 = fn.nextTemp("argc64");
        String buf = fn.nextTemp("args.buf");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit(argc64 + " = sext i32 %argc to i64");
        fn.emit(buf + " = alloca " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", i64 " + argc64);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLabel = fn.nextLabel("args.cond");
        String bodyLabel = fn.nextLabel("args.body");
        String doneLabel = fn.nextLabel("args.done");

        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        String iVal = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(iVal + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp slt i64 " + iVal + ", " + argc64);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLabel + ", label %" + doneLabel);

        fn.startBlock(bodyLabel);
        String argvElemPtr = fn.nextTemp("argv.elem.ptr");
        String cstr = fn.nextTemp("cstr");
        String len = fn.nextTemp("len");
        String s0 = fn.nextTemp("str.0");
        String s1 = fn.nextTemp("str.1");
        String dstPtr = fn.nextTemp("args.dst");
        String nextI = fn.nextTemp("i.next");
        fn.emit(argvElemPtr + " = getelementptr ptr, ptr %argv, i64 " + iVal);
        fn.emit(cstr + " = load ptr, ptr " + argvElemPtr);
        fn.emit(len + " = call i64 @strlen(ptr " + cstr + ")");
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + cstr + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + len + ", 1");
        fn.emit(dstPtr + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + buf + ", i64 " + iVal);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1 + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + iVal + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(doneLabel);
        String slice0 = fn.nextTemp("args.slice.0");
        String slice1 = fn.nextTemp("args.slice");
        fn.emit(slice0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(slice1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + slice0 + ", i64 " + argc64 + ", 1");

        if (returnsInt) {
            String res = fn.nextTemp("ret");
            fn.emit(res + " = call i32 @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + slice1 + ")");
            fn.emitTerminator("ret i32 " + res);
        } else {
            fn.emit("call void @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + slice1 + ")");
            fn.emitTerminator("ret i32 0");
        }
        module.addFunction(fn);
    }

    // ==================== Runtime Helpers (emitted on demand) ====================

    private void emitRequestedRuntimeHelpers() {
        if (needSliceToStr) {
            needU64ToStr = true;
            needStrConcat = true;
            emitSliceToStringHelper();
        }
        if (needStrCString) emitStrCStringHelper();
        if (needStrIsNullTerm) emitStrIsNullTerminatedHelper();
        if (needStrToCReady) emitStrToCReadyHelper();
        if (needStrConcat) emitStrConcatHelper();
        if (needStrEq) emitStrEqHelper();
        if (needStrHash) emitStrHashHelper();
        if (needI64ToStr) emitIntToStringHelper(I64_TO_STR_FN, "i64", 24, true);
        if (needU64ToStr) emitIntToStringHelper(U64_TO_STR_FN, "i64", 24, false);
        if (needI128ToStr) emitIntToStringHelper(I128_TO_STR_FN, "i128", 48, true);
        if (needU128ToStr) emitIntToStringHelper(U128_TO_STR_FN, "i128", 48, false);
        if (needCharToStr) emitCharToStringHelper();
        if (needF64ToStr) emitF64ToStringHelper();
        if (needPtrToStr) emitPtrToStringHelper();
        if (needBytesHash) emitBytesHashHelper();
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
        String e0 = fn.nextTemp("empty.0");
        String e1 = fn.nextTemp("empty.1");
        fn.emit(e0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + empty.globalName() + ", 0");
        fn.emit(e1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + e0 + ", i64 0, 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + e1);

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
        String r0 = fn.nextTemp("res.0");
        String r1 = fn.nextTemp("res.1");
        fn.emit(allocSize + " = add i64 " + len + ", 1");
        fn.emit(buf + " = call ptr @malloc(i64 " + allocSize + ")");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + ptr + ", i64 " + len + ")");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nulPtr);
        fn.emit(r0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(r1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + r0 + ", i64 " + len + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + r1);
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
        String r0 = fn.nextTemp("res.0");
        String r1 = fn.nextTemp("res.1");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + total);
        fn.emit("store i8 0, ptr " + nulPtr);
        fn.emit(r0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(r1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + r0 + ", i64 " + total + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + r1);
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
        String hashAddr = fn.emitEntryAlloca("i64", "hash");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit("store i64 " + 0xcbf29ce484222325L + ", ptr " + hashAddr);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLbl = fn.nextLabel("h.cond");
        String bodyLbl = fn.nextLabel("h.body");
        String doneLbl = fn.nextLabel("h.done");
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + len);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String bPtr = fn.nextTemp("bp");
        String b = fn.nextTemp("b");
        String b64 = fn.nextTemp("b64");
        String h = fn.nextTemp("h");
        String hx = fn.nextTemp("hx");
        String hm = fn.nextTemp("hm");
        String nextI = fn.nextTemp("ni");
        fn.emit(bPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + i);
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
        String revCondLbl = fn.nextLabel("rev.cond");
        String revBodyLbl = fn.nextLabel("rev.body");
        String doneLbl = fn.nextLabel("done");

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
        String buf = fn.nextTemp("buf");
        fn.emit(finalLen + " = load i64, ptr " + lenAddr);
        fn.emit(buf + " = call ptr @malloc(i64 " + bufSize + ")");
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
        fn.emit(srcPtr + " = getelementptr i8, ptr " + tmp + ", i64 " + srcIdx);
        fn.emit(ch + " = load i8, ptr " + srcPtr);
        fn.emit(dstPtr + " = getelementptr i8, ptr " + buf + ", i64 " + i);
        fn.emit("store i8 " + ch + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(doneLbl);
        String nulPtr = fn.nextTemp("nul");
        String s0 = fn.nextTemp("s0");
        String s1 = fn.nextTemp("s1");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + finalLen + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1);
        module.addFunction(fn);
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
        String s0 = fn.nextTemp("s0");
        String s1 = fn.nextTemp("s1");
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(nul + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nul);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + len + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1);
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
        String s0 = fn.nextTemp("s0");
        String s1 = fn.nextTemp("s1");
        fn.emit(buf + " = call ptr @malloc(i64 64)");
        fn.emit(n + " = call i32 (ptr, i64, ptr, ...) @snprintf(ptr " + buf + ", i64 64, ptr " + fmt.globalName() + ", double %val)");
        fn.emit(neg + " = icmp slt i32 " + n + ", 0");
        fn.emit(clamped + " = select i1 " + neg + ", i32 0, i32 " + n);
        fn.emit(len + " = zext i32 " + clamped + " to i64");
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + len + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1);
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
        String revCondLbl = fn.nextLabel("p.revcond");
        String revBodyLbl = fn.nextLabel("p.revbody");
        String doneLbl = fn.nextLabel("p.done");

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
        String buf = fn.nextTemp("buf");
        fn.emit(l0 + " = load i64, ptr " + lenAddr);
        fn.emit(px + " = getelementptr i8, ptr " + tmp + ", i64 " + l0);
        fn.emit("store i8 120, ptr " + px);
        fn.emit(l1 + " = add i64 " + l0 + ", 1");
        fn.emit(p0 + " = getelementptr i8, ptr " + tmp + ", i64 " + l1);
        fn.emit("store i8 48, ptr " + p0);
        fn.emit(finalLen + " = add i64 " + l0 + ", 2");
        fn.emit(buf + " = call ptr @malloc(i64 24)");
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
        String c = fn.nextTemp("c");
        String dstPtr = fn.nextTemp("dstp");
        String nextI = fn.nextTemp("ni");
        fn.emit(lastIdx + " = sub i64 " + finalLen + ", 1");
        fn.emit(srcIdx + " = sub i64 " + lastIdx + ", " + i);
        fn.emit(srcPtr + " = getelementptr i8, ptr " + tmp + ", i64 " + srcIdx);
        fn.emit(c + " = load i8, ptr " + srcPtr);
        fn.emit(dstPtr + " = getelementptr i8, ptr " + buf + ", i64 " + i);
        fn.emit("store i8 " + c + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(doneLbl);
        String nulPtr = fn.nextTemp("nul");
        String s0 = fn.nextTemp("s0");
        String s1 = fn.nextTemp("s1");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + finalLen + ", 1");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1);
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

    private void declareMalloc() {
        module.declareExtern("malloc", "declare ptr @malloc(i64)");
    }

    private void declareCalloc() {
        module.declareExtern("calloc", "declare ptr @calloc(i64, i64)");
    }

    private void declareMemcpy() {
        module.declareExtern("memcpy", "declare ptr @memcpy(ptr, ptr, i64)");
    }

    private void declareMemcmp() {
        module.declareExtern("memcmp", "declare i32 @memcmp(ptr, ptr, i64)");
    }

    private void declareStrlen() {
        module.declareExtern("strlen", "declare i64 @strlen(ptr)");
    }

    private void declareAbort() {
        module.declareExtern("abort", "declare void @abort()");
    }

    // ==================== Statements ====================

    @Override
    public LlvmValue visitBlockStatement(BlockStatement blockStatement, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        if (label == null) {
            for (Statement stmt : blockStatement.statements()) {
                if (ctx.fn().isTerminated()) {
                    break;
                }
                stmt.accept(this, ctx);
            }
            return LlvmValue.VOID;
        }

        String afterLabel = ctx.fn().nextLabel("block.after");
        ctx.labeledBreakTargets.put(label, new CodegenContext.JumpTarget(afterLabel));
        try {
            for (Statement stmt : blockStatement.statements()) {
                if (ctx.fn().isTerminated()) {
                    break;
                }
                stmt.accept(this, ctx);
            }
            if (!ctx.fn().isTerminated()) {
                ctx.fn().emitTerminator("br label %" + afterLabel);
            }
        } finally {
            ctx.labeledBreakTargets.remove(label);
        }
        ctx.fn().startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitExpressionStatement(ExpressionStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        eval(stmt.expression(), ctx);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitVariableDeclarationStatement(VariableDeclarationStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        for (VariableDeclarator declarator : stmt.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for local '" + declarator.name().lexeme() + "'")
            );
            String llvmType = LlvmTypeMapper.map(sym.type());
            String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(sym.name()));
            ctx.localAddresses.put(sym, slot);

            Expression init = declarator.initializer();
            if (init != null) {
                if (model.isZeroInitialized(init)) {
                    fn.emit("store " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type()) + ", ptr " + slot);
                } else {
                    LlvmValue val = eval(init, ctx);
                    LlvmValue converted = convertValue(val, sym.type(), fn);
                    fn.emit("store " + llvmType + " " + converted.operand() + ", ptr " + slot);
                }
            }
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitIfStatement(IfStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();
        LlvmValue cond = eval(stmt.condition(), ctx);

        String thenLabel = fn.nextLabel("if.then");
        String mergeLabel = fn.nextLabel("if.end");
        String elseLabel = stmt.elseBranch() != null ? fn.nextLabel("if.else") : mergeLabel;

        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + thenLabel + ", label %" + elseLabel);

        fn.startBlock(thenLabel);
        stmt.thenBranch().accept(this, ctx);
        boolean thenFallsThrough = !fn.isTerminated();
        if (thenFallsThrough) {
            fn.emitTerminator("br label %" + mergeLabel);
        }

        boolean elseFallsThrough = stmt.elseBranch() == null;
        if (stmt.elseBranch() != null) {
            fn.startBlock(elseLabel);
            stmt.elseBranch().accept(this, ctx);
            elseFallsThrough = !fn.isTerminated();
            if (elseFallsThrough) {
                fn.emitTerminator("br label %" + mergeLabel);
            }
        }

        if (thenFallsThrough || elseFallsThrough) {
            fn.startBlock(mergeLabel);
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitWhileStatement(WhileStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        String condLabel = fn.nextLabel("while.cond");
        String bodyLabel = fn.nextLabel("while.body");
        String afterLabel = fn.nextLabel("while.after");
        String falseLabel = stmt.elseBody() != null ? fn.nextLabel("while.else") : afterLabel;

        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        LlvmValue cond = eval(stmt.condition(), ctx);
        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + falseLabel);

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel);
        CodegenContext.JumpTarget contTarget = new CodegenContext.JumpTarget(condLabel);
        ctx.breakTargets.push(breakTarget);
        ctx.continueTargets.push(contTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
            ctx.labeledContinueTargets.put(label, contTarget);
        }

        try {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        } finally {
            ctx.breakTargets.pop();
            ctx.continueTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
                ctx.labeledContinueTargets.remove(label);
            }
        }

        if (stmt.elseBody() != null) {
            fn.startBlock(falseLabel);
            stmt.elseBody().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + afterLabel);
            }
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitDoWhileStatement(DoWhileStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        String bodyLabel = fn.nextLabel("do.body");
        String condLabel = fn.nextLabel("do.cond");
        String afterLabel = fn.nextLabel("do.after");

        fn.emitTerminator("br label %" + bodyLabel);

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel);
        CodegenContext.JumpTarget contTarget = new CodegenContext.JumpTarget(condLabel);
        ctx.breakTargets.push(breakTarget);
        ctx.continueTargets.push(contTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
            ctx.labeledContinueTargets.put(label, contTarget);
        }

        try {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        } finally {
            ctx.breakTargets.pop();
            ctx.continueTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
                ctx.labeledContinueTargets.remove(label);
            }
        }

        fn.startBlock(condLabel);
        LlvmValue cond = eval(stmt.condition(), ctx);
        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitForStatement(ForStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        if (stmt.initializer() != null) {
            stmt.initializer().accept(this, ctx);
        }

        String condLabel = fn.nextLabel("for.cond");
        String bodyLabel = fn.nextLabel("for.body");
        String updateLabel = fn.nextLabel("for.update");
        String afterLabel = fn.nextLabel("for.after");

        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        if (stmt.condition() != null) {
            LlvmValue cond = eval(stmt.condition(), ctx);
            fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);
        } else {
            fn.emitTerminator("br label %" + bodyLabel);
        }

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel);
        CodegenContext.JumpTarget contTarget = new CodegenContext.JumpTarget(updateLabel);
        ctx.breakTargets.push(breakTarget);
        ctx.continueTargets.push(contTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
            ctx.labeledContinueTargets.put(label, contTarget);
        }

        try {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + updateLabel);
            }
        } finally {
            ctx.breakTargets.pop();
            ctx.continueTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
                ctx.labeledContinueTargets.remove(label);
            }
        }

        fn.startBlock(updateLabel);
        for (Expression update : stmt.updates()) {
            eval(update, ctx);
        }
        if (!fn.isTerminated()) {
            fn.emitTerminator("br label %" + condLabel);
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitSwitchStatement(SwitchStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        LlvmValue condVal = eval(stmt.condition(), ctx);
        List<SwitchCase> cases = stmt.cases();
        String afterLabel = fn.nextLabel("switch.after");

        List<String> caseLabels = new ArrayList<>(cases.size());
        String defaultLabel = afterLabel;
        for (SwitchCase aCase : cases) {
            String caseLbl = fn.nextLabel(aCase.isDefault() ? "switch.default" : "switch.case");
            caseLabels.add(caseLbl);
            if (aCase.isDefault()) {
                defaultLabel = caseLbl;
            }
        }

        for (int i = 0; i < cases.size(); i++) {
            SwitchCase switchCase = cases.get(i);
            if (switchCase.isDefault()) {
                continue;
            }
            for (Expression caseExpr : switchCase.expressions()) {
                LlvmValue caseVal = eval(caseExpr, ctx);
                LlvmValue eq = emitEqualityComparison(condVal, caseVal, false, fn);
                String nextCheck = fn.nextLabel("switch.next");
                fn.emitTerminator("br i1 " + eq.operand() + ", label %" + caseLabels.get(i) + ", label %" + nextCheck);
                fn.startBlock(nextCheck);
            }
        }
        fn.emitTerminator("br label %" + defaultLabel);

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel);
        ctx.breakTargets.push(breakTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
        }

        try {
            for (int i = 0; i < cases.size(); i++) {
                SwitchCase switchCase = cases.get(i);
                fn.startBlock(caseLabels.get(i));
                for (Statement bodyStmt : switchCase.statements()) {
                    if (fn.isTerminated()) {
                        break;
                    }
                    bodyStmt.accept(this, ctx);
                }
                if (!fn.isTerminated()) {
                    if (switchCase.isArrow()) {
                        fn.emitTerminator("br label %" + afterLabel);
                    } else {
                        String fallthrough = (i + 1 < cases.size()) ? caseLabels.get(i + 1) : afterLabel;
                        fn.emitTerminator("br label %" + fallthrough);
                    }
                }
            }
        } finally {
            ctx.breakTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
            }
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitLabeledStatement(LabeledStatement stmt, CodegenContext ctx) {
        ctx.setPendingLabel(stmt.label().lexeme());
        stmt.statement().accept(this, ctx);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitBreakStatement(BreakStatement stmt, CodegenContext ctx) {
        CodegenContext.JumpTarget target = stmt.label() != null
                ? ctx.labeledBreakTargets.get(stmt.label().lexeme())
                : ctx.breakTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active break target.");
        }
        ctx.fn().emitTerminator("br label %" + target.label());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitContinueStatement(ContinueStatement stmt, CodegenContext ctx) {
        CodegenContext.JumpTarget target = stmt.label() != null
                ? ctx.labeledContinueTargets.get(stmt.label().lexeme())
                : ctx.continueTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active continue target.");
        }
        ctx.fn().emitTerminator("br label %" + target.label());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitYieldStatement(YieldStatement stmt, CodegenContext ctx) {
        CodegenContext.YieldTarget target = ctx.yieldTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active yield target.");
        }
        LlvmValue val = eval(stmt.expression(), ctx);
        LlvmValue converted = convertValue(val, target.targetType(), ctx.fn());
        String llvmType = LlvmTypeMapper.map(target.targetType());
        ctx.fn().emit("store " + llvmType + " " + converted.operand() + ", ptr " + target.slotPtr());
        ctx.fn().emitTerminator("br label %" + target.mergeLabel());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitReturnStatement(ReturnStatement stmt, CodegenContext ctx) {
        if (stmt.value() == null) {
            ctx.fn().emitTerminator("ret void");
            return LlvmValue.VOID;
        }
        LlvmValue val = eval(stmt.value(), ctx);
        SemanticType expectedRet = currentReturnType(ctx);
        LlvmValue converted = expectedRet != null ? convertValue(val, expectedRet, ctx.fn()) : val;
        ctx.fn().emitTerminator("ret " + converted.typed());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    // ==================== Expressions ====================

    @Override
    public LlvmValue visitLiteralExpression(LiteralExpression expr, CodegenContext ctx) {
        DecodedLiteral decoded = model.getDecodedLiteral(expr).orElseThrow(
                () -> new IllegalStateException("Literal was not decoded: " + expr.token().lexeme())
        );
        SemanticType type = exprType(expr);
        return switch (decoded) {
            case DecodedLiteral.IntLiteral intLit ->
                    new LlvmValue(LlvmTypeMapper.map(type), intLit.value().toString(), type);
            case DecodedLiteral.FloatLiteral floatLit -> {
                PrimitiveType p = (PrimitiveType) type;
                yield new LlvmValue(LlvmTypeMapper.map(p), LlvmTypeMapper.formatFloatConstant(floatLit.approxDouble(), p), p);
            }
            case DecodedLiteral.CharLiteral charLit ->
                    new LlvmValue("i32", Integer.toString(charLit.codePoint()), PrimitiveType.CHAR);
            case DecodedLiteral.BoolLiteral boolLit ->
                    new LlvmValue("i1", boolLit.value() ? "true" : "false", PrimitiveType.BOOLEAN);
            case DecodedLiteral.NullLiteral _ ->
                    new LlvmValue("ptr", "null", NullType.INSTANCE);
            case DecodedLiteral.StringLiteral strLit -> {
                StringGlobal global = module.internString(strLit.value());
                if (strLit.prefix() == DecodedLiteral.StringPrefix.C) {
                    yield new LlvmValue("ptr", global.globalName(), TypeCompatibility.C_STRING_TYPE);
                }
                yield buildConstantStringValue(global, ctx.fn());
            }
        };
    }

    @Override
    public LlvmValue visitIdentifierExpression(IdentifierExpression expr, CodegenContext ctx) {
        Symbol sym = model.getSymbol(expr).orElseThrow(
                () -> new IllegalStateException("Unresolved identifier: " + expr.token().lexeme())
        );
        return switch (sym) {
            case VariableSymbol varSym -> {
                String addr = resolveVariableAddress(varSym, ctx);
                String llvmType = LlvmTypeMapper.map(varSym.type());
                String temp = ctx.fn().nextTemp(sanitizeHint(varSym.name()));
                ctx.fn().emit(temp + " = load " + llvmType + ", ptr " + addr);
                yield new LlvmValue(llvmType, temp, varSym.type());
            }
            case FieldSymbol field -> {
                String addr = field.isStatic()
                        ? staticFieldAddresses.get(field)
                        : emitFieldPtr(ctx.thisPtr, field.owner(), field, ctx.fn());
                String llvmType = LlvmTypeMapper.map(field.type());
                String temp = ctx.fn().nextTemp(sanitizeHint(field.name()));
                ctx.fn().emit(temp + " = load " + llvmType + ", ptr " + addr);
                yield new LlvmValue(llvmType, temp, field.type());
            }
            case FunctionSymbol fnSym ->
                    new LlvmValue("ptr", "@" + NameMangler.mangleFunction(fnSym, model), fnSym.signature());
            case TypeSymbol _ -> LlvmValue.VOID;
        };
    }

    @Override
    public LlvmValue visitUnaryExpression(UnaryExpression expr, CodegenContext ctx) {
        TokenType op = expr.operator().type();
        SemanticType resultType = exprType(expr);
        FunctionBuilder fn = ctx.fn();

        if (op == TokenType.DASH && expr.operand() instanceof LiteralExpression lit
                && model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.IntLiteral(BigInteger value)) {
            BigInteger negated = value.negate();
            return new LlvmValue(LlvmTypeMapper.map(resultType), negated.toString(), resultType);
        }

        return switch (op) {
            case PLUS -> eval(expr.operand(), ctx);
            case DASH -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("neg");
                if (resultType.isFloating()) {
                    fn.emit(temp + " = fneg " + val.typed());
                } else {
                    fn.emit(temp + " = sub " + val.llvmType() + " 0, " + val.operand());
                }
                yield new LlvmValue(val.llvmType(), temp, resultType);
            }
            case BANG -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("not");
                fn.emit(temp + " = xor i1 " + val.operand() + ", true");
                yield new LlvmValue("i1", temp, PrimitiveType.BOOLEAN);
            }
            case BIT_NOT -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("bnot");
                fn.emit(temp + " = xor " + val.typed() + ", -1");
                yield new LlvmValue(val.llvmType(), temp, resultType);
            }
            case AMPERSAND -> {
                String addr = emitLValueAddress(expr.operand(), ctx);
                yield new LlvmValue("ptr", addr, resultType);
            }
            case STAR -> {
                LlvmValue ptr = eval(expr.operand(), ctx);
                String llvmType = LlvmTypeMapper.map(resultType);
                String temp = fn.nextTemp("deref");
                fn.emit(temp + " = load " + llvmType + ", ptr " + ptr.operand());
                yield new LlvmValue(llvmType, temp, resultType);
            }
            case INC, DEC -> {
                boolean postfix = isPostfix(expr);
                boolean isInc = (op == TokenType.INC);
                String addr = emitLValueAddress(expr.operand(), ctx);
                String llvmType = LlvmTypeMapper.map(resultType);
                String oldVal = fn.nextTemp("old");
                fn.emit(oldVal + " = load " + llvmType + ", ptr " + addr);

                String newVal = fn.nextTemp("upd");
                if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                    String pointeeLlvm = LlvmTypeMapper.map(pointee);
                    fn.emit(newVal + " = getelementptr " + pointeeLlvm + ", ptr " + oldVal + ", i64 " + (isInc ? "1" : "-1"));
                } else if (resultType.isFloating()) {
                    String one = LlvmTypeMapper.formatFloatConstant(1.0, (PrimitiveType) resultType);
                    fn.emit(newVal + " = " + (isInc ? "fadd " : "fsub ") + llvmType + " " + oldVal + ", " + one);
                } else {
                    fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal + ", 1");
                }
                fn.emit("store " + llvmType + " " + newVal + ", ptr " + addr);
                yield new LlvmValue(llvmType, postfix ? oldVal : newVal, resultType);
            }
            default -> throw new UnsupportedOperationException("Unsupported unary operator in codegen: " + op);
        };
    }

    @Override
    public LlvmValue visitBinaryExpression(BinaryExpression expr, CodegenContext ctx) {
        TokenType op = expr.operator().type();
        FunctionBuilder fn = ctx.fn();

        if (op == TokenType.PLUS) {
            Optional<String> folded = model.getFoldedString(expr);
            if (folded.isPresent()) {
                return buildConstantStringValue(module.internString(folded.get()), fn);
            }
        }

        if (op == TokenType.AND || op == TokenType.OR) {
            return emitShortCircuitLogical(expr, op == TokenType.AND, ctx);
        }

        if (op == TokenType.DOUBLE_QUESTION) {
            return emitNullCoalescing(expr, ctx);
        }

        LlvmValue left = eval(expr.left(), ctx);
        LlvmValue right = eval(expr.right(), ctx);
        SemanticType resultType = exprType(expr);

        return emitBinaryOp(op, left, right, resultType, fn);
    }

    @Override
    public LlvmValue visitAssignmentExpression(AssignmentExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = exprType(expr.target());
        String targetLlvm = LlvmTypeMapper.map(targetType);
        String addr = emitLValueAddress(expr.target(), ctx);

        if (op == TokenType.ASSIGN) {
            if (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value())) {
                String zero = LlvmTypeMapper.zeroValue(targetType);
                fn.emit("store " + targetLlvm + " " + zero + ", ptr " + addr);
                return new LlvmValue(targetLlvm, zero, targetType);
            }
            LlvmValue val = convertValue(eval(expr.value(), ctx), targetType, fn);
            fn.emit("store " + targetLlvm + " " + val.operand() + ", ptr " + addr);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            String cur = fn.nextTemp("cur");
            fn.emit(cur + " = load ptr, ptr " + addr);
            String isNull = fn.nextTemp("isnull");
            fn.emit(isNull + " = icmp eq ptr " + cur + ", null");

            String assignLbl = fn.nextLabel("coalesce.assign");
            String doneLbl = fn.nextLabel("coalesce.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = convertValue(eval(expr.value(), ctx), targetType, fn);
            fn.emit("store ptr " + rhs.operand() + ", ptr " + addr);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("coalesce");
            fn.emit(phi + " = phi ptr [ " + cur + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue("ptr", phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            String cur = fn.nextTemp("cur");
            fn.emit(cur + " = load i1, ptr " + addr);
            String rhsLbl = fn.nextLabel("logassign.rhs");
            String doneLbl = fn.nextLabel("logassign.done");
            String startBlock = fn.currentBlock();

            if (isAnd) {
                fn.emitTerminator("br i1 " + cur + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = eval(expr.value(), ctx);
            fn.emit("store i1 " + rhs.operand() + ", ptr " + addr);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("logassign");
            fn.emit(phi + " = phi i1 [ " + cur + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        String cur = fn.nextTemp("cur");
        fn.emit(cur + " = load " + targetLlvm + ", ptr " + addr);
        LlvmValue leftVal = new LlvmValue(targetLlvm, cur, targetType);
        LlvmValue rightVal = eval(expr.value(), ctx);

        TokenType binOp = switch (op) {
            case PLUS_EQ -> TokenType.PLUS;
            case DASH_EQ -> TokenType.DASH;
            case STAR_EQ -> TokenType.STAR;
            case SLASH_EQ -> TokenType.SLASH;
            case PERCENT_EQ -> TokenType.PERCENT;
            case AMPERSAND_EQ -> TokenType.AMPERSAND;
            case BAR_EQ -> TokenType.BAR;
            case XOR_EQ -> TokenType.XOR;
            case BIT_LSHIFT_EQ -> TokenType.BIT_LSHIFT;
            case BIT_RSHIFT_EQ -> TokenType.BIT_RSHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + op);
        };

        LlvmValue computed = emitBinaryOp(binOp, leftVal, rightVal, targetType, fn);
        LlvmValue converted = convertValue(computed, targetType, fn);
        fn.emit("store " + targetLlvm + " " + converted.operand() + ", ptr " + addr);
        return converted;
    }

    @Override
    public LlvmValue visitMemberAccessExpression(MemberAccessExpression expr, CodegenContext ctx) {
        ResolvedMember member = model.getResolvedMember(expr).orElseThrow(
                () -> new IllegalStateException("Unresolved member: " + expr.identifier().lexeme())
        );
        FunctionBuilder fn = ctx.fn();

        if (member.kind() == MemberKind.STATIC_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            if (!(expr.object() instanceof IdentifierExpression id
                    && model.getSymbol(id).orElse(null) instanceof TypeSymbol)) {
                eval(expr.object(), ctx);
            }
            String llvmType = LlvmTypeMapper.map(field.type());
            String val = fn.nextTemp(sanitizeHint(field.name()));
            fn.emit(val + " = load " + llvmType + ", ptr " + staticFieldAddresses.get(field));
            return new LlvmValue(llvmType, val, field.type());
        }

        if (member.kind() == MemberKind.STRUCT_FIELD || member.kind() == MemberKind.UNION_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            String fieldLlvm = LlvmTypeMapper.map(field.type());

            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                String isNull = fn.nextTemp("safe.isnull");
                String nonNullLbl = fn.nextLabel("safe.nonnull");
                String doneLbl = fn.nextLabel("safe.done");
                String startBlock = fn.currentBlock();
                fn.emit(isNull + " = icmp eq ptr " + obj.operand() + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                fn.startBlock(nonNullLbl);
                String fPtr = emitFieldPtr(obj.operand(), field.owner(), field, fn);
                String loaded = fn.nextTemp(sanitizeHint(field.name()));
                fn.emit(loaded + " = load " + fieldLlvm + ", ptr " + fPtr);
                String nonNullEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("safe.val");
                fn.emit(phi + " = phi ptr [ null, %" + startBlock + " ], [ " + loaded + ", %" + nonNullEnd + " ]");
                return new LlvmValue("ptr", phi, field.type());
            }

            String basePtr = emitCompositeAddress(expr.object(), member.autoDereferenced(), ctx);
            String fPtr = emitFieldPtr(basePtr, field.owner(), field, fn);
            String loaded = fn.nextTemp(sanitizeHint(field.name()));
            fn.emit(loaded + " = load " + fieldLlvm + ", ptr " + fPtr);
            return new LlvmValue(fieldLlvm, loaded, field.type());
        }

        LlvmValue obj = eval(expr.object(), ctx);
        if (expr.safe()) {
            String isNull = fn.nextTemp("safe.isnull");
            String nonNullLbl = fn.nextLabel("safe.nonnull");
            String doneLbl = fn.nextLabel("safe.done");
            String startBlock = fn.currentBlock();

            fn.emit(isNull + " = icmp eq ptr " + obj.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

            fn.startBlock(nonNullLbl);
            LlvmValue base = autoDerefIfNeeded(obj, member, fn);
            LlvmValue accessed = extractBuiltInField(base, member, fn);
            String nonNullEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("safe.val");
            fn.emit(phi + " = phi ptr [ null, %" + startBlock + " ], [ " + accessed.operand() + ", %" + nonNullEnd + " ]");
            return new LlvmValue("ptr", phi, member.type());
        }

        LlvmValue base = autoDerefIfNeeded(obj, member, fn);
        return extractBuiltInField(base, member, fn);
    }

    @Override
    public LlvmValue visitCallExpression(CallExpression call, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();

        // 1. Construtor na stack: Point(1, 2) ou Point()
        Optional<FunctionSymbol> resolvedCtor = model.getResolvedConstructor(call);
        Optional<CompositeSemanticType> implicitCtor = model.getImplicitDefaultConstructor(call);
        if (resolvedCtor.isPresent() || implicitCtor.isPresent()) {
            CompositeSemanticType owner = resolvedCtor
                    .map(c -> model.getMemberOwner(c).orElseThrow())
                    .orElseGet(implicitCtor::orElseThrow);
            String llvmType = owner.llvmTypeName();
            String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(owner.name()));
            fn.emit("store " + llvmType + " zeroinitializer, ptr " + slot);
            emitObjectConstruction(call, owner, call.arguments(), slot, ctx);
            String val = fn.nextTemp(sanitizeHint(owner.name()));
            fn.emit(val + " = load " + llvmType + ", ptr " + slot);
            return new LlvmValue(llvmType, val, owner);
        }

        // 2. Chamada de método (usuário, estático ou built-in)
        if (call.callee() instanceof MemberAccessExpression mem) {
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent() && maybeMember.get().isMethod()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.STATIC_METHOD) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                    return emitDirectFunctionCall(target, args, call, fn);
                }
                if (member.kind() == MemberKind.USER_METHOD) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    if (mem.safe()) {
                        LlvmValue obj = eval(mem.object(), ctx);
                        String isNull = fn.nextTemp("safe.isnull");
                        String callLbl = fn.nextLabel("safe.call");
                        String doneLbl = fn.nextLabel("safe.done");
                        String startBlock = fn.currentBlock();
                        fn.emit(isNull + " = icmp eq ptr " + obj.operand() + ", null");
                        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);

                        fn.startBlock(callLbl);
                        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                        LlvmValue res = emitInstanceMethodCall(target, obj.operand(), args, call, fn);
                        String callEnd = fn.currentBlock();
                        fn.emitTerminator("br label %" + doneLbl);

                        fn.startBlock(doneLbl);
                        String phi = fn.nextTemp("safe.res");
                        fn.emit(phi + " = phi ptr [ null, %" + startBlock + " ], [ " + res.operand() + ", %" + callEnd + " ]");
                        return new LlvmValue("ptr", phi, res.semanticType());
                    }
                    String recvPtr = emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
                    List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                    return emitInstanceMethodCall(target, recvPtr, args, call, fn);
                }
                return emitBuiltInMethodCall(mem, member, call.arguments(), ctx);
            }
        }

        // 3. Chamada direta (função livre, método implícito via 'this' ou estático dentro do tipo)
        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
        Optional<Symbol> directSym = model.getSymbol(call);
        if (directSym.isPresent() && directSym.get() instanceof FunctionSymbol target) {
            if (model.getMemberOwner(target).isPresent() && !model.isStaticMethod(target)) {
                return emitInstanceMethodCall(target, ctx.thisPtr, args, call, fn);
            }
            return emitDirectFunctionCall(target, args, call, fn);
        }

        // 4. Chamada indireta via ponteiro de função
        LlvmValue calleeVal = eval(call.callee(), ctx);
        return emitIndirectFunctionCall(calleeVal, args, fn);
    }

    @Override
    public LlvmValue visitPipelineExpression(PipelineExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue pipedVal = eval(expr.left(), ctx);

        if (expr.right() instanceof IdentifierExpression idExpr) {
            Optional<Symbol> sym = model.getSymbol(expr);
            if (sym.isPresent() && sym.get() instanceof FunctionSymbol target) {
                return emitDirectFunctionCall(target, List.of(pipedVal), null, fn);
            }
            LlvmValue fnPtr = eval(idExpr, ctx);
            return emitIndirectFunctionCall(fnPtr, List.of(pipedVal), fn);
        }

        if (expr.right() instanceof CallExpression rightCall) {
            List<LlvmValue> allArgs = new ArrayList<>(1 + rightCall.arguments().size());
            allArgs.add(pipedVal);
            for (Expression arg : rightCall.arguments()) {
                allArgs.add(eval(arg, ctx));
            }
            Optional<Symbol> sym = model.getSymbol(expr);
            if (sym.isPresent() && sym.get() instanceof FunctionSymbol target) {
                return emitDirectFunctionCall(target, allArgs, rightCall, fn);
            }
            LlvmValue fnPtr = eval(rightCall.callee(), ctx);
            return emitIndirectFunctionCall(fnPtr, allArgs, fn);
        }

        throw new IllegalStateException("Unexpected pipeline RHS: " + expr.right().getClass().getSimpleName());
    }

    @Override
    public LlvmValue visitTernaryExpression(TernaryExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = exprType(expr);
        LlvmValue cond = eval(expr.condition(), ctx);

        String thenLbl = fn.nextLabel("tern.then");
        String elseLbl = fn.nextLabel("tern.else");
        String mergeLbl = fn.nextLabel("tern.end");

        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + thenLbl + ", label %" + elseLbl);

        fn.startBlock(thenLbl);
        LlvmValue thenVal = resultType.isVoid() ? eval(expr.thenBranch(), ctx)
                : convertValue(eval(expr.thenBranch(), ctx), resultType, fn);
        String thenEnd = fn.currentBlock();
        boolean thenLive = !fn.isTerminated();
        if (thenLive) {
            fn.emitTerminator("br label %" + mergeLbl);
        }

        fn.startBlock(elseLbl);
        LlvmValue elseVal = resultType.isVoid() ? eval(expr.elseBranch(), ctx)
                : convertValue(eval(expr.elseBranch(), ctx), resultType, fn);
        String elseEnd = fn.currentBlock();
        boolean elseLive = !fn.isTerminated();
        if (elseLive) {
            fn.emitTerminator("br label %" + mergeLbl);
        }

        fn.startBlock(mergeLbl);
        if (resultType.isVoid()) {
            return LlvmValue.VOID;
        }
        String resLlvm = LlvmTypeMapper.map(resultType);
        if (thenLive && elseLive) {
            String phi = fn.nextTemp("tern");
            fn.emit(phi + " = phi " + resLlvm + " [ " + thenVal.operand() + ", %" + thenEnd + " ], [ " + elseVal.operand() + ", %" + elseEnd + " ]");
            return new LlvmValue(resLlvm, phi, resultType);
        }
        if (thenLive) {
            return thenVal;
        }
        if (elseLive) {
            return elseVal;
        }
        return new LlvmValue(resLlvm, LlvmTypeMapper.zeroValue(resultType), resultType);
    }

    @Override
    public LlvmValue visitIndexExpression(IndexExpression expr, CodegenContext ctx) {
        Optional<CompositeSemanticType> stackElem = model.getStackArrayAllocation(expr);
        if (stackElem.isPresent()) {
            FunctionBuilder fn = ctx.fn();
            SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
            String elemLlvm = LlvmTypeMapper.map(stackElem.get());
            LlvmValue size = convertValue(eval(expr.index(), ctx), PrimitiveType.ULONG, fn);

            String buf = fn.nextTemp("stack.arr");
            String s0 = fn.nextTemp("slice.0");
            String s1 = fn.nextTemp("slice");
            fn.emit(buf + " = alloca " + elemLlvm + ", i64 " + size.operand());
            fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
            fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + size.operand() + ", 1");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, sliceType);
        }

        String elemAddr = emitLValueAddress(expr, ctx);
        SemanticType elemType = exprType(expr);
        String elemLlvm = LlvmTypeMapper.map(elemType);
        String val = ctx.fn().nextTemp("elem");
        ctx.fn().emit(val + " = load " + elemLlvm + ", ptr " + elemAddr);
        return new LlvmValue(elemLlvm, val, elemType);
    }

    @Override
    public LlvmValue visitSliceExpression(SliceExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue target = eval(expr.target(), ctx);
        LlvmValue start = convertValue(eval(expr.start(), ctx), PrimitiveType.ULONG, fn);
        LlvmValue end = convertValue(eval(expr.end(), ctx), PrimitiveType.ULONG, fn);

        SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
        String elemLlvm = LlvmTypeMapper.map(sliceType.elementType());

        String basePtr;
        if (target.semanticType() instanceof SliceSemanticType) {
            basePtr = fn.nextTemp("slice.base");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
        } else {
            basePtr = target.operand();
        }

        String subPtr = fn.nextTemp("slice.ptr");
        String subLen = fn.nextTemp("slice.len");
        String s0 = fn.nextTemp("slice.0");
        String s1 = fn.nextTemp("slice");
        fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + start.operand());
        fn.emit(subLen + " = sub i64 " + end.operand() + ", " + start.operand());
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + subPtr + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + subLen + ", 1");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, sliceType);
    }

    @Override
    public LlvmValue visitNullAssertionExpression(NullAssertionExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        declareAbort();

        LlvmValue val = eval(expr.expression(), ctx);
        String isNull = fn.nextTemp("assert.isnull");
        String trapLbl = fn.nextLabel("assert.trap");
        String okLbl = fn.nextLabel("assert.ok");

        fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        return val;
    }

    @Override
    public LlvmValue visitBlockExpression(BlockExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = exprType(expr);

        if (resultType.isVoid()) {
            for (Statement stmt : expr.statements()) {
                if (fn.isTerminated()) {
                    break;
                }
                stmt.accept(this, ctx);
            }
            return LlvmValue.VOID;
        }

        String resLlvm = LlvmTypeMapper.map(resultType);
        String slot = fn.emitEntryAlloca(resLlvm, "yield");
        String mergeLbl = fn.nextLabel("blockexpr.end");

        ctx.yieldTargets.push(new CodegenContext.YieldTarget(slot, resultType, mergeLbl));
        try {
            for (Statement stmt : expr.statements()) {
                if (fn.isTerminated()) {
                    break;
                }
                stmt.accept(this, ctx);
            }
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + mergeLbl);
            }
        } finally {
            ctx.yieldTargets.pop();
        }

        fn.startBlock(mergeLbl);
        String loaded = fn.nextTemp("yield.val");
        fn.emit(loaded + " = load " + resLlvm + ", ptr " + slot);
        return new LlvmValue(resLlvm, loaded, resultType);
    }

    @Override
    public LlvmValue visitStackArrayAllocationExpression(StackArrayAllocationExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
        String elemLlvm = LlvmTypeMapper.map(sliceType.elementType());
        LlvmValue size = convertValue(eval(expr.size(), ctx), PrimitiveType.ULONG, fn);

        String buf = fn.nextTemp("stack.arr");
        String s0 = fn.nextTemp("slice.0");
        String s1 = fn.nextTemp("slice");
        fn.emit(buf + " = alloca " + elemLlvm + ", i64 " + size.operand());
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + buf + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + size.operand() + ", 1");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, sliceType);
    }

    @Override
    public LlvmValue visitNewArrayExpression(NewArrayExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        declareMalloc();
        declareCalloc();

        ManagedRefSemanticType refType = (ManagedRefSemanticType) exprType(expr);
        SliceSemanticType sliceType = (SliceSemanticType) refType.target();
        long elemSize = model.layout().sizeOf(sliceType.elementType()).orElseThrow();
        LlvmValue size = convertValue(eval(expr.size(), ctx), PrimitiveType.ULONG, fn);

        String dataPtr = fn.nextTemp("heap.data");
        String sliceBox = fn.nextTemp("heap.slicebox");
        String s0 = fn.nextTemp("slice.0");
        String s1 = fn.nextTemp("slice");
        fn.emit(dataPtr + " = call ptr @calloc(i64 " + size.operand() + ", i64 " + elemSize + ")");
        fn.emit(sliceBox + " = call ptr @malloc(i64 16)");
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + dataPtr + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + size.operand() + ", 1");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s1 + ", ptr " + sliceBox);
        return new LlvmValue("ptr", sliceBox, refType);
    }

    @Override
    public LlvmValue visitCastExpression(CastExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType targetType = exprType(expr);
        LlvmValue src = eval(expr.expression(), ctx);
        CastKind kind = model.getCastKind(expr).orElseThrow(
                () -> new IllegalStateException("Missing CastKind on CastExpression.")
        );

        return switch (kind) {
            case IDENTITY, POINTER_TO_POINTER, FUNCTION_POINTER_CAST, MANAGED_REF_CAST -> {
                if (src.semanticType() == NullType.INSTANCE) {
                    yield new LlvmValue("ptr", "null", targetType);
                }
                yield new LlvmValue(LlvmTypeMapper.map(targetType), src.operand(), targetType);
            }
            case WIDEN_INT, NARROW_INT, INT_SIGN_REINTERPRET, INT_TO_FLOAT, FLOAT_TO_INT,
                 WIDEN_FLOAT, NARROW_FLOAT, CHAR_TO_INT, INT_TO_CHAR ->
                    convertValue(src, targetType, fn);
            case POINTER_TO_INT -> {
                String dstLlvm = LlvmTypeMapper.map(targetType);
                String temp = fn.nextTemp("p2i");
                fn.emit(temp + " = ptrtoint ptr " + src.operand() + " to " + dstLlvm);
                yield new LlvmValue(dstLlvm, temp, targetType);
            }
            case INT_TO_POINTER -> {
                String temp = fn.nextTemp("i2p");
                fn.emit(temp + " = inttoptr " + src.typed() + " to ptr");
                yield new LlvmValue("ptr", temp, targetType);
            }
            case SLICE_REINTERPRET -> {
                SliceSemanticType srcSlice = (SliceSemanticType) src.semanticType();
                SliceSemanticType dstSlice = (SliceSemanticType) targetType;
                long srcElemSize = model.layout().sizeOf(srcSlice.elementType()).orElseThrow();
                long dstElemSize = model.layout().sizeOf(dstSlice.elementType()).orElseThrow();

                String basePtr = fn.nextTemp("reint.ptr");
                String oldLen = fn.nextTemp("reint.oldlen");
                String byteLen = fn.nextTemp("reint.bytes");
                String newLen = fn.nextTemp("reint.newlen");
                String s0 = fn.nextTemp("reint.0");
                String s1 = fn.nextTemp("reint");

                fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + src.operand() + ", 0");
                fn.emit(oldLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + src.operand() + ", 1");
                fn.emit(byteLen + " = mul i64 " + oldLen + ", " + srcElemSize);
                fn.emit(newLen + " = udiv i64 " + byteLen + ", " + dstElemSize);
                fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + basePtr + ", 0");
                fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + newLen + ", 1");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, targetType);
            }
        };
    }

    @Override
    public LlvmValue visitSizeofExpression(SizeofExpression expr, CodegenContext ctx) {
        SemanticType target = model.getResolvedType(expr.targetType()).orElseThrow();
        long sizeBytes = model.layout().sizeOf(target).orElseThrow();
        return new LlvmValue("i64", Long.toString(sizeBytes), PrimitiveType.ULONG);
    }

    @Override
    public LlvmValue visitNewObjectExpression(NewObjectExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        declareCalloc();

        ManagedRefSemanticType refType = (ManagedRefSemanticType) exprType(expr);
        CompositeSemanticType composite = (CompositeSemanticType) refType.target();
        String ptr = fn.nextTemp("new.obj");
        fn.emit(ptr + " = call ptr @calloc(i64 1, i64 " + composite.sizeBytes() + ")");
        emitObjectConstruction(expr, composite, expr.arguments(), ptr, ctx);
        return new LlvmValue("ptr", ptr, refType);
    }

    @Override
    public LlvmValue visitAsmExpression(AsmExpression expr, CodegenContext ctx) {
        throw new UnsupportedOperationException("Inline asm codegen is not implemented yet.");
    }

    @Override
    public LlvmValue visitSwapExpression(SwapExpression expr, CodegenContext ctx) {
        throw new UnsupportedOperationException("swap expression codegen is not implemented yet.");
    }

    @Override
    public LlvmValue visitDummyExpression(DummyExpression expr, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    // ==================== Unused Type Visitor Methods ====================

    @Override public LlvmValue visitSimpleType(SimpleType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitParameterizedType(ParameterizedType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitPointerType(PointerType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitArrayType(ArrayType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitFunctionType(FunctionType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitManagedReferenceType(ManagedReferenceType t, CodegenContext ctx) { return LlvmValue.VOID; }

    @Override
    public LlvmValue visitStructDeclarationStatement(StructDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitUnionDeclarationStatement(UnionDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitConstructorDeclarationStatement(ConstructorDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitThisExpression(ThisExpression expr, CodegenContext ctx) {
        return new LlvmValue("ptr", ctx.thisPtr, new PointerSemanticType(ctx.currentType));
    }

    @Override
    public LlvmValue visitSuperExpression(SuperExpression expr, CodegenContext ctx) {
        throw new UnsupportedOperationException("'super' codegen is not implemented yet.");
    }

    // ==================== Codegen Helpers ====================

    private LlvmValue eval(Expression expr, CodegenContext ctx) {
        return expr.accept(this, ctx);
    }

    private SemanticType exprType(Expression expr) {
        return model.getExpressionType(expr).orElseThrow(
                () -> new IllegalStateException("Missing semantic type for expression at " + expr.pos())
        );
    }

    private FunctionSymbol getFunctionSymbol(FunctionDeclarationStatement decl) {
        return (FunctionSymbol) model.getSymbol(decl).orElseThrow(
                () -> new IllegalStateException("Missing FunctionSymbol for '" + decl.name().lexeme() + "'")
        );
    }

    private SemanticType currentReturnType(CodegenContext ctx) {
        return ctx.returnType;
    }

    private String resolveVariableAddress(VariableSymbol varSym, CodegenContext ctx) {
        String local = ctx.localAddresses.get(varSym);
        if (local != null) {
            return local;
        }
        String global = globalAddresses.get(varSym);
        if (global != null) {
            return global;
        }
        throw new IllegalStateException("No address registered for variable '" + varSym.name() + "'.");
    }

    private LlvmValue buildConstantStringValue(StringGlobal global, FunctionBuilder fn) {
        String s0 = fn.nextTemp("str.0");
        String s1 = fn.nextTemp("str");
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + global.globalName() + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + global.utf8ByteLength() + ", 1");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, StringSemanticType.INSTANCE);
    }

    private LlvmValue autoDerefIfNeeded(LlvmValue obj, ResolvedMember member, FunctionBuilder fn) {
        if (!member.autoDereferenced()) {
            return obj;
        }
        SemanticType innerType = switch (obj.semanticType()) {
            case PointerSemanticType p -> p.pointee();
            case ManagedRefSemanticType r -> r.target();
            default -> obj.semanticType();
        };
        String innerLlvm = LlvmTypeMapper.map(innerType);
        String loaded = fn.nextTemp("autoderef");
        fn.emit(loaded + " = load " + innerLlvm + ", ptr " + obj.operand());
        return new LlvmValue(innerLlvm, loaded, innerType);
    }

    private LlvmValue extractBuiltInField(LlvmValue base, ResolvedMember member, FunctionBuilder fn) {
        return switch (member.kind()) {
            case SLICE_PTR -> {
                String p = fn.nextTemp("slice.ptr");
                fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + base.operand() + ", 0");
                yield new LlvmValue("ptr", p, member.type());
            }
            case SLICE_LENGTH, STRING_LENGTH -> {
                String len = fn.nextTemp("len");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + base.operand() + ", 1");
                yield new LlvmValue("i64", len, PrimitiveType.ULONG);
            }
            default -> throw new IllegalStateException("Unexpected field MemberKind: " + member.kind());
        };
    }

    private LlvmValue emitBuiltInMethodCall(
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue obj = eval(mem.object(), ctx);

        if (mem.safe()) {
            String isNull = fn.nextTemp("safe.isnull");
            String callLbl = fn.nextLabel("safe.call");
            String doneLbl = fn.nextLabel("safe.done");
            String startBlock = fn.currentBlock();

            fn.emit(isNull + " = icmp eq ptr " + obj.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);

            fn.startBlock(callLbl);
            LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
            LlvmValue res = invokeBuiltInMethod(recv, member.kind(), arguments, ctx);
            String callEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("safe.res");
            fn.emit(phi + " = phi ptr [ null, %" + startBlock + " ], [ " + res.operand() + ", %" + callEnd + " ]");
            return new LlvmValue("ptr", phi, res.semanticType());
        }

        LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
        return invokeBuiltInMethod(recv, member.kind(), arguments, ctx);
    }

    private LlvmValue invokeBuiltInMethod(
            LlvmValue recv,
            MemberKind kind,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        return switch (kind) {
            case STRING_C_STRING -> {
                needStrCString = true;
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call ptr @" + STR_C_STRING_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("ptr", res, TypeCompatibility.C_STRING_TYPE);
            }
            case STRING_IS_NULL_TERMINATED -> {
                needStrIsNullTerm = true;
                String res = fn.nextTemp("isnul");
                fn.emit(res + " = call i1 @" + STR_IS_NULL_TERM_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case STRING_TO_C_READY -> {
                needStrToCReady = true;
                String res = fn.nextTemp("cready");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_TO_C_READY_FN + "(" + recv.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case BUILTIN_EQUALS -> {
                LlvmValue arg = convertValue(eval(arguments.getFirst(), ctx), recv.semanticType(), fn);
                yield emitEqualityComparison(recv, arg, false, fn);
            }
            case BUILTIN_HASH_CODE -> emitHashCode(recv, fn);
            case BUILTIN_TO_STRING -> emitToString(recv, fn);
            default -> throw new IllegalStateException("Unexpected built-in method: " + kind);
        };
    }

    private LlvmValue emitHashCode(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type instanceof CompositeSemanticType comp) {
            Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                    .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
            if (customHash.isPresent()) {
                String slot = spillToTempSlot(val, fn);
                String mangled = NameMangler.mangleFunction(customHash.get(), model);
                String res = fn.nextTemp("chash");
                fn.emit(res + " = call i64 @" + mangled + "(ptr " + slot + ")");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            if (comp.isUnion()) {
                needBytesHash = true;
                String slot = spillToTempSlot(val, fn);
                String res = fn.nextTemp("uhash");
                fn.emit(res + " = call i64 @" + BYTES_HASH_FN + "(ptr " + slot + ", i64 " + comp.sizeBytes() + ")");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return new LlvmValue("i64", "0", PrimitiveType.LONG);
            }
            String acc = "17";
            for (FieldSymbol field : fields) {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String fv = fn.nextTemp("fv");
                fn.emit(fv + " = extractvalue " + comp.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
                LlvmValue fh = emitHashCode(new LlvmValue(fLlvm, fv, field.type()), fn);
                String mul = fn.nextTemp("hm");
                String add = fn.nextTemp("ha");
                fn.emit(mul + " = mul i64 " + acc + ", 31");
                fn.emit(add + " = add i64 " + mul + ", " + fh.operand());
                acc = add;
            }
            return new LlvmValue("i64", acc, PrimitiveType.LONG);
        }
        if (type == StringSemanticType.INSTANCE) {
            needStrHash = true;
            String res = fn.nextTemp("strhash");
            fn.emit(res + " = call i64 @" + STR_HASH_FN + "(" + val.typed() + ")");
            return new LlvmValue("i64", res, PrimitiveType.LONG);
        }
        if (type instanceof PrimitiveType p) {
            if (p.isBoolean()) {
                String res = fn.nextTemp("bhash");
                fn.emit(res + " = select i1 " + val.operand() + ", i64 1231, i64 1237");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            if (p.isInteger() || p.isChar()) {
                int bits = LlvmTypeMapper.intBitWidth(p);
                String raw64;
                if (bits < 64) {
                    raw64 = fn.nextTemp("h64");
                    String ext = p.isSignedInteger() ? "sext" : "zext";
                    fn.emit(raw64 + " = " + ext + " " + val.typed() + " to i64");
                } else if (bits == 64) {
                    raw64 = val.operand();
                } else {
                    String lo = fn.nextTemp("hlo");
                    String hi128 = fn.nextTemp("hhi128");
                    String hi = fn.nextTemp("hhi");
                    raw64 = fn.nextTemp("h128");
                    fn.emit(lo + " = trunc i128 " + val.operand() + " to i64");
                    fn.emit(hi128 + " = lshr i128 " + val.operand() + ", 64");
                    fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                    fn.emit(raw64 + " = xor i64 " + lo + ", " + hi);
                }
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
            if (p.isFloating()) {
                String zero = LlvmTypeMapper.zeroValue(p);
                String isZero = fn.nextTemp("fzero");
                String canon = fn.nextTemp("fcanon");
                fn.emit(isZero + " = fcmp oeq " + val.typed() + ", " + zero);
                fn.emit(canon + " = select i1 " + isZero + ", " + val.llvmType() + " " + zero + ", " + val.typed());

                String raw64 = switch (p) {
                    case HALF, BHALF -> {
                        String b16 = fn.nextTemp("fb16");
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b16 + " = bitcast " + val.llvmType() + " " + canon + " to i16");
                        fn.emit(b64 + " = zext i16 " + b16 + " to i64");
                        yield b64;
                    }
                    case FLOAT -> {
                        String b32 = fn.nextTemp("fb32");
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b32 + " = bitcast float " + canon + " to i32");
                        fn.emit(b64 + " = zext i32 " + b32 + " to i64");
                        yield b64;
                    }
                    case DOUBLE -> {
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b64 + " = bitcast double " + canon + " to i64");
                        yield b64;
                    }
                    case DECIMAL -> {
                        String b128 = fn.nextTemp("fb128");
                        String lo = fn.nextTemp("flo");
                        String hi128 = fn.nextTemp("fhi128");
                        String hi = fn.nextTemp("fhi");
                        String x = fn.nextTemp("f128");
                        fn.emit(b128 + " = bitcast fp128 " + canon + " to i128");
                        fn.emit(lo + " = trunc i128 " + b128 + " to i64");
                        fn.emit(hi128 + " = lshr i128 " + b128 + ", 64");
                        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                        fn.emit(x + " = xor i64 " + lo + ", " + hi);
                        yield x;
                    }
                    default -> throw new IllegalStateException();
                };
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
        }
        if (type instanceof SliceSemanticType) {
            String p = fn.nextTemp("sp");
            String len = fn.nextTemp("slen");
            String pi = fn.nextTemp("spi");
            String mixed = fn.nextTemp("shash");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            fn.emit(mixed + " = xor i64 " + emitMix64(pi, fn) + ", " + emitMix64(len, fn));
            return new LlvmValue("i64", mixed, PrimitiveType.LONG);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)) {
            String isNull = fn.nextTemp("rh.isnull");
            String nonNullLbl = fn.nextLabel("rh.nonnull");
            String doneLbl = fn.nextLabel("rh.done");
            String startBlock = fn.currentBlock();
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

            fn.startBlock(nonNullLbl);
            String innerLlvm = LlvmTypeMapper.map(target);
            String loaded = fn.nextTemp("rh.val");
            fn.emit(loaded + " = load " + innerLlvm + ", ptr " + val.operand());
            LlvmValue innerHash = emitHashCode(new LlvmValue(innerLlvm, loaded, target), fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("rh");
            fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + innerHash.operand() + ", %" + endBlock + " ]");
            return new LlvmValue("i64", phi, PrimitiveType.LONG);
        }
        String pi = fn.nextTemp("pi");
        fn.emit(pi + " = ptrtoint ptr " + val.operand() + " to i64");
        return new LlvmValue("i64", emitMix64(pi, fn), PrimitiveType.LONG);
    }

    private String emitMix64(String i64Val, FunctionBuilder fn) {
        String s1 = fn.nextTemp("mx");
        String x1 = fn.nextTemp("mx");
        String m1 = fn.nextTemp("mx");
        String s2 = fn.nextTemp("mx");
        String x2 = fn.nextTemp("mx");
        fn.emit(s1 + " = lshr i64 " + i64Val + ", 30");
        fn.emit(x1 + " = xor i64 " + i64Val + ", " + s1);
        fn.emit(m1 + " = mul i64 " + x1 + ", " + 0xbf58476d1ce4e5b9L);
        fn.emit(s2 + " = lshr i64 " + m1 + ", 27");
        fn.emit(x2 + " = xor i64 " + m1 + ", " + s2);
        return x2;
    }

    private LlvmValue emitToString(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type instanceof CompositeSemanticType comp) {
            Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                    .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
            if (customStr.isPresent()) {
                String slot = spillToTempSlot(val, fn);
                String mangled = NameMangler.mangleFunction(customStr.get(), model);
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + mangled + "(ptr " + slot + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (comp.isUnion()) {
                StringGlobal g = module.internString("union length: " + comp.sizeBytes());
                return buildConstantStringValue(g, fn);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return buildConstantStringValue(module.internString(comp.name() + "{}"), fn);
            }
            needStrConcat = true;
            LlvmValue acc = buildConstantStringValue(module.internString(comp.name() + "{"), fn);
            for (int i = 0; i < fields.size(); i++) {
                FieldSymbol field = fields.get(i);
                String labelText = (i == 0 ? "" : ", ") + field.name() + "=";
                LlvmValue lbl = buildConstantStringValue(module.internString(labelText), fn);
                String p1 = fn.nextTemp("st.p");
                fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                        + "(" + acc.typed() + ", " + lbl.typed() + ")");
                String fLlvm = LlvmTypeMapper.map(field.type());
                String fv = fn.nextTemp("st.fv");
                fn.emit(fv + " = extractvalue " + comp.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
                LlvmValue fStr = emitToString(new LlvmValue(fLlvm, fv, field.type()), fn);
                String p2 = fn.nextTemp("st.v");
                fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + fStr.typed() + ")");
                acc = new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, p2, StringSemanticType.INSTANCE);
            }
            LlvmValue close = buildConstantStringValue(module.internString("}"), fn);
            String done = fn.nextTemp("st.end");
            fn.emit(done + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + acc.typed() + ", " + close.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, done, StringSemanticType.INSTANCE);
        }
        if (type == StringSemanticType.INSTANCE) {
            return val;
        }
        if (type instanceof PrimitiveType p) {
            if (p.isBoolean()) {
                StringGlobal t = module.internString("true");
                StringGlobal f = module.internString("false");
                String ptr = fn.nextTemp("bstr.p");
                String len = fn.nextTemp("bstr.l");
                String s0 = fn.nextTemp("bstr.0");
                String s1 = fn.nextTemp("bstr");
                fn.emit(ptr + " = select i1 " + val.operand() + ", ptr " + t.globalName() + ", ptr " + f.globalName());
                fn.emit(len + " = select i1 " + val.operand() + ", i64 4, i64 5");
                fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + ptr + ", 0");
                fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + len + ", 1");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, StringSemanticType.INSTANCE);
            }
            if (p.isChar()) {
                needCharToStr = true;
                String res = fn.nextTemp("chstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 " + val.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (p.isInteger()) {
                int bits = LlvmTypeMapper.intBitWidth(p);
                boolean signed = p.isSignedInteger();
                if (bits <= 64) {
                    LlvmValue w = convertValue(val, signed ? PrimitiveType.LONG : PrimitiveType.ULONG, fn);
                    String helper = signed ? I64_TO_STR_FN : U64_TO_STR_FN;
                    if (signed) needI64ToStr = true;
                    else needU64ToStr = true;
                    String res = fn.nextTemp("istr");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i64 " + w.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                } else {
                    String helper = signed ? I128_TO_STR_FN : U128_TO_STR_FN;
                    if (signed) needI128ToStr = true;
                    else needU128ToStr = true;
                    String res = fn.nextTemp("i128str");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i128 " + val.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
            }
            if (p.isFloating()) {
                needF64ToStr = true;
                LlvmValue d = convertValue(val, PrimitiveType.DOUBLE, fn);
                String res = fn.nextTemp("fstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double " + d.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
        }
        if (type instanceof SliceSemanticType) {
            needSliceToStr = true;
            String res = fn.nextTemp("slstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + SLICE_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)) {
            StringGlobal nul = module.internString("null");
            String isNull = fn.nextTemp("rs.isnull");
            String nullLbl = fn.nextLabel("rs.null");
            String nonNullLbl = fn.nextLabel("rs.nonnull");
            String doneLbl = fn.nextLabel("rs.done");

            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

            fn.startBlock(nullLbl);
            LlvmValue nulStr = buildConstantStringValue(nul, fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(nonNullLbl);
            String innerLlvm = LlvmTypeMapper.map(target);
            String loaded = fn.nextTemp("rs.val");
            fn.emit(loaded + " = load " + innerLlvm + ", ptr " + val.operand());
            LlvmValue innerStr = emitToString(new LlvmValue(innerLlvm, loaded, target), fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("rstr");
            fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                    + " ], [ " + innerStr.operand() + ", %" + endBlock + " ]");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
        }
        needPtrToStr = true;
        String res = fn.nextTemp("pstr");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr " + val.operand() + ")");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
    }

    private LlvmValue emitDirectFunctionCall(
            FunctionSymbol target,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        FunctionSemanticType sig = target.signature();
        String mangled = NameMangler.mangleFunction(target, model);
        String retLlvm = LlvmTypeMapper.map(sig.returnType());

        Optional<CVariadicCallInfo> cVarOpt = callNode != null ? model.getCVariadicCall(callNode) : Optional.empty();
        if (cVarOpt.isPresent()) {
            CVariadicCallInfo info = cVarOpt.get();
            StringBuilder sigTypes = new StringBuilder();
            int fixedCount = sig.minArity();
            for (int i = 0; i < fixedCount; i++) {
                if (i > 0) {
                    sigTypes.append(", ");
                }
                sigTypes.append(LlvmTypeMapper.map(sig.parameterTypes().get(i)));
            }
            if (fixedCount > 0) {
                sigTypes.append(", ");
            }
            sigTypes.append("...");

            StringBuilder formattedArgs = new StringBuilder();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    formattedArgs.append(", ");
                }
                LlvmValue conv = convertValue(args.get(i), info.promotedArgumentTypes().get(i), fn);
                formattedArgs.append(conv.typed());
            }

            if (sig.returnType().isVoid()) {
                fn.emit("call void (" + sigTypes + ") @" + mangled + "(" + formattedArgs + ")");
                return LlvmValue.VOID;
            }
            String res = fn.nextTemp("call");
            fn.emit(res + " = call " + retLlvm + " (" + sigTypes + ") @" + mangled + "(" + formattedArgs + ")");
            return new LlvmValue(retLlvm, res, sig.returnType());
        }

        List<LlvmValue> finalArgs = new ArrayList<>();
        Optional<MarVariadicCallInfo> marVarOpt = callNode != null ? model.getMarVariadicCall(callNode) : Optional.empty();

        if (marVarOpt.isPresent()) {
            MarVariadicCallInfo info = marVarOpt.get();
            for (int i = 0; i < info.variadicStartIndex(); i++) {
                finalArgs.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            SliceSemanticType sliceType = new SliceSemanticType(info.elementType());
            if (info.passSliceDirectly()) {
                finalArgs.add(convertValue(args.getLast(), sliceType, fn));
            } else {
                int count = args.size() - info.variadicStartIndex();
                if (count == 0) {
                    finalArgs.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, "zeroinitializer", sliceType));
                } else {
                    String elemLlvm = LlvmTypeMapper.map(info.elementType());
                    String arrPtr = fn.emitEntryAlloca("[" + count + " x " + elemLlvm + "]", "varargs");
                    for (int i = 0; i < count; i++) {
                        LlvmValue elemVal = convertValue(args.get(info.variadicStartIndex() + i), info.elementType(), fn);
                        String elemPtr = fn.nextTemp("va.elem");
                        fn.emit(elemPtr + " = getelementptr " + elemLlvm + ", ptr " + arrPtr + ", i64 " + i);
                        fn.emit("store " + elemLlvm + " " + elemVal.operand() + ", ptr " + elemPtr);
                    }
                    String s0 = fn.nextTemp("va.0");
                    String s1 = fn.nextTemp("va");
                    fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + arrPtr + ", 0");
                    fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + count + ", 1");
                    finalArgs.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, sliceType));
                }
            }
        } else {
            for (int i = 0; i < args.size(); i++) {
                finalArgs.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
        }

        String formattedArgs = formatTypedArgs(finalArgs);
        if (sig.returnType().isVoid()) {
            fn.emit("call void @" + mangled + "(" + formattedArgs + ")");
            return LlvmValue.VOID;
        }
        String res = fn.nextTemp("call");
        fn.emit(res + " = call " + retLlvm + " @" + mangled + "(" + formattedArgs + ")");
        return new LlvmValue(retLlvm, res, sig.returnType());
    }

    private LlvmValue emitIndirectFunctionCall(LlvmValue calleeVal, List<LlvmValue> args, FunctionBuilder fn) {
        FunctionSemanticType sig = (FunctionSemanticType) calleeVal.semanticType();
        List<LlvmValue> converted = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            converted.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
        }

        String formattedArgs = formatTypedArgs(converted);
        String retLlvm = LlvmTypeMapper.map(sig.returnType());
        if (sig.returnType().isVoid()) {
            fn.emit("call void " + calleeVal.operand() + "(" + formattedArgs + ")");
            return LlvmValue.VOID;
        }
        String res = fn.nextTemp("icall");
        fn.emit(res + " = call " + retLlvm + " " + calleeVal.operand() + "(" + formattedArgs + ")");
        return new LlvmValue(retLlvm, res, sig.returnType());
    }

    private LlvmValue emitShortCircuitLogical(BinaryExpression expr, boolean isAnd, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue lhs = eval(expr.left(), ctx);
        String startBlock = fn.currentBlock();
        String rhsLbl = fn.nextLabel(isAnd ? "and.rhs" : "or.rhs");
        String mergeLbl = fn.nextLabel(isAnd ? "and.end" : "or.end");

        if (isAnd) {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + rhsLbl + ", label %" + mergeLbl);
        } else {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + mergeLbl + ", label %" + rhsLbl);
        }

        fn.startBlock(rhsLbl);
        LlvmValue rhs = eval(expr.right(), ctx);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp(isAnd ? "and" : "or");
        String shortVal = isAnd ? "false" : "true";
        fn.emit(phi + " = phi i1 [ " + shortVal + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitNullCoalescing(BinaryExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = exprType(expr);
        LlvmValue lhs = convertValue(eval(expr.left(), ctx), resultType, fn);
        String startBlock = fn.currentBlock();
        String isNull = fn.nextTemp("isnull");
        String rhsLbl = fn.nextLabel("coalesce.rhs");
        String mergeLbl = fn.nextLabel("coalesce.end");

        fn.emit(isNull + " = icmp eq ptr " + lhs.operand() + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + rhsLbl + ", label %" + mergeLbl);

        fn.startBlock(rhsLbl);
        LlvmValue rhs = convertValue(eval(expr.right(), ctx), resultType, fn);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp("coalesce");
        fn.emit(phi + " = phi ptr [ " + lhs.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue("ptr", phi, resultType);
    }

    private LlvmValue emitBinaryOp(
            TokenType op,
            LlvmValue left,
            LlvmValue right,
            SemanticType resultType,
            FunctionBuilder fn
    ) {
        if (op == TokenType.PLUS && resultType == StringSemanticType.INSTANCE) {
            needStrConcat = true;
            String res = fn.nextTemp("strcat");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                    + "(" + left.typed() + ", " + right.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }

        if (op == TokenType.PLUS && left.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.PLUS && right.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(left, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + right.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType ptr && right.semanticType().isInteger()) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String neg = fn.nextTemp("negidx");
            String res = fn.nextTemp("psub");
            fn.emit(neg + " = sub i64 0, " + idx.operand());
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + neg);
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType(SemanticType pointee) && right.semanticType() instanceof PointerSemanticType) {
            long elemSize = model.layout().sizeOf(pointee).orElseThrow();
            String li = fn.nextTemp("p1");
            String ri = fn.nextTemp("p2");
            String diff = fn.nextTemp("pdiff");
            String scaled = fn.nextTemp("pscaled");
            fn.emit(li + " = ptrtoint ptr " + left.operand() + " to i64");
            fn.emit(ri + " = ptrtoint ptr " + right.operand() + " to i64");
            fn.emit(diff + " = sub i64 " + li + ", " + ri);
            fn.emit(scaled + " = sdiv exact i64 " + diff + ", " + elemSize);
            return new LlvmValue("i64", scaled, PrimitiveType.LONG);
        }

        if (op == TokenType.STRICT_EQ || op == TokenType.STRICT_DIFF) {
            String pred = (op == TokenType.STRICT_DIFF) ? "ne" : "eq";
            String res = fn.nextTemp("ideq");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }
        if (op == TokenType.EQ || op == TokenType.DIFF) {
            return emitEqualityComparison(left, right, op == TokenType.DIFF, fn);
        }
        if (op == TokenType.LT || op == TokenType.LE || op == TokenType.GT || op == TokenType.GE) {
            return emitRelationalComparison(op, left, right, fn);
        }
        if (op == TokenType.BIT_LSHIFT || op == TokenType.BIT_RSHIFT) {
            LlvmValue rConv = convertValue(right, left.semanticType(), fn);
            String inst = op == TokenType.BIT_LSHIFT ? "shl"
                    : (left.semanticType().isSignedInteger() ? "ashr" : "lshr");
            String res = fn.nextTemp("sh");
            fn.emit(res + " = " + inst + " " + left.llvmType() + " " + left.operand() + ", " + rConv.operand());
            return new LlvmValue(left.llvmType(), res, left.semanticType());
        }

        LlvmValue lConv = convertValue(left, resultType, fn);
        LlvmValue rConv = convertValue(right, resultType, fn);
        boolean isFloat = resultType.isFloating();
        boolean isSigned = resultType.isSignedInteger();

        String inst = switch (op) {
            case PLUS -> isFloat ? "fadd" : "add";
            case DASH -> isFloat ? "fsub" : "sub";
            case STAR -> isFloat ? "fmul" : "mul";
            case SLASH -> isFloat ? "fdiv" : (isSigned ? "sdiv" : "udiv");
            case PERCENT -> isFloat ? "frem" : (isSigned ? "srem" : "urem");
            case AMPERSAND -> "and";
            case BAR -> "or";
            case XOR -> "xor";
            default -> throw new UnsupportedOperationException("Unsupported binary operator: " + op);
        };

        String res = fn.nextTemp("bin");
        fn.emit(res + " = " + inst + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        return new LlvmValue(lConv.llvmType(), res, resultType);
    }

    private LlvmValue emitEqualityComparison(LlvmValue left, LlvmValue right, boolean negate, FunctionBuilder fn) {
        if (left.semanticType() instanceof CompositeSemanticType comp
                && right.semanticType().equals(comp)) {
            Optional<FunctionSymbol> customEq = comp.findExactInstanceMethod("equals", List.of(comp))
                    .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
            if (customEq.isPresent()) {
                String slot = spillToTempSlot(left, fn);
                String mangled = NameMangler.mangleFunction(customEq.get(), model);
                String eq = fn.nextTemp("ceq");
                fn.emit(eq + " = call i1 @" + mangled + "(ptr " + slot + ", " + right.typed() + ")");
                if (!negate) {
                    return new LlvmValue("i1", eq, PrimitiveType.BOOLEAN);
                }
                String ne = fn.nextTemp("cne");
                fn.emit(ne + " = xor i1 " + eq + ", true");
                return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
            }
            if (comp.isUnion()) {
                declareMemcmp();
                String lSlot = spillToTempSlot(left, fn);
                String rSlot = spillToTempSlot(right, fn);
                String cmp = fn.nextTemp("ucmp");
                String res = fn.nextTemp("ueq");
                fn.emit(cmp + " = call i32 @memcmp(ptr " + lSlot + ", ptr " + rSlot + ", i64 " + comp.sizeBytes() + ")");
                fn.emit(res + " = icmp " + (negate ? "ne" : "eq") + " i32 " + cmp + ", 0");
                return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return new LlvmValue("i1", negate ? "false" : "true", PrimitiveType.BOOLEAN);
            }
            String acc = null;
            for (FieldSymbol field : fields) {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String lf = fn.nextTemp("lf");
                String rf = fn.nextTemp("rf");
                fn.emit(lf + " = extractvalue " + comp.llvmTypeName() + " " + left.operand() + ", " + field.fieldIndex());
                fn.emit(rf + " = extractvalue " + comp.llvmTypeName() + " " + right.operand() + ", " + field.fieldIndex());
                LlvmValue feq = emitEqualityComparison(
                        new LlvmValue(fLlvm, lf, field.type()),
                        new LlvmValue(fLlvm, rf, field.type()),
                        false,
                        fn
                );
                if (acc == null) {
                    acc = feq.operand();
                } else {
                    String combined = fn.nextTemp("seq");
                    fn.emit(combined + " = and i1 " + acc + ", " + feq.operand());
                    acc = combined;
                }
            }
            if (!negate) {
                return new LlvmValue("i1", acc, PrimitiveType.BOOLEAN);
            }
            String ne = fn.nextTemp("sne");
            fn.emit(ne + " = xor i1 " + acc + ", true");
            return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
        }
        if (left.semanticType() == StringSemanticType.INSTANCE && right.semanticType() == StringSemanticType.INSTANCE) {
            needStrEq = true;
            String eq = fn.nextTemp("streq");
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + left.typed() + ", " + right.typed() + ")");
            if (!negate) {
                return new LlvmValue("i1", eq, PrimitiveType.BOOLEAN);
            }
            String ne = fn.nextTemp("strne");
            fn.emit(ne + " = xor i1 " + eq + ", true");
            return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
        }

        if (left.semanticType() instanceof SliceSemanticType && right.semanticType() instanceof SliceSemanticType) {
            String lp = fn.nextTemp("lp"), ll = fn.nextTemp("ll");
            String rp = fn.nextTemp("rp"), rl = fn.nextTemp("rl");
            String peq = fn.nextTemp("peq"), leq = fn.nextTemp("leq"), both = fn.nextTemp("seq");
            fn.emit(lp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(ll + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(rl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(peq + " = icmp eq ptr " + lp + ", " + rp);
            fn.emit(leq + " = icmp eq i64 " + ll + ", " + rl);
            fn.emit(both + " = and i1 " + peq + ", " + leq);
            if (!negate) {
                return new LlvmValue("i1", both, PrimitiveType.BOOLEAN);
            }
            String ne = fn.nextTemp("sne");
            fn.emit(ne + " = xor i1 " + both + ", true");
            return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
        }

        if (left.semanticType() instanceof ManagedRefSemanticType(SemanticType target)
                && right.semanticType() instanceof ManagedRefSemanticType(SemanticType target1)) {
            String aNullLbl = fn.nextLabel("refeq.anull");
            String aNonNullLbl = fn.nextLabel("refeq.anonnull");
            String derefLbl = fn.nextLabel("refeq.deref");
            String doneLbl = fn.nextLabel("refeq.done");

            String aIsNull = fn.nextTemp("a.isnull");
            fn.emit(aIsNull + " = icmp eq ptr " + left.operand() + ", null");
            fn.emitTerminator("br i1 " + aIsNull + ", label %" + aNullLbl + ", label %" + aNonNullLbl);

            fn.startBlock(aNullLbl);
            String bIsNull1 = fn.nextTemp("b.isnull1");
            fn.emit(bIsNull1 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(aNonNullLbl);
            String bIsNull2 = fn.nextTemp("b.isnull2");
            fn.emit(bIsNull2 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br i1 " + bIsNull2 + ", label %" + doneLbl + ", label %" + derefLbl);

            fn.startBlock(derefLbl);
            String innerL = LlvmTypeMapper.map(target);
            String innerR = LlvmTypeMapper.map(target1);
            String av = fn.nextTemp("a.val");
            String bv = fn.nextTemp("b.val");
            fn.emit(av + " = load " + innerL + ", ptr " + left.operand());
            fn.emit(bv + " = load " + innerR + ", ptr " + right.operand());
            LlvmValue eqVal = emitEqualityComparison(
                    new LlvmValue(innerL, av, target),
                    new LlvmValue(innerR, bv, target1),
                    false,
                    fn
            );
            String derefEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("refeq");
            fn.emit(phi + " = phi i1 [ " + bIsNull1 + ", %" + aNullLbl + " ], [ false, %"
                    + aNonNullLbl + " ], [ " + eqVal.operand() + ", %" + derefEnd + " ]");
            if (!negate) {
                return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
            }
            String ne = fn.nextTemp("refne");
            fn.emit(ne + " = xor i1 " + phi + ", true");
            return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
        }

        if (left.semanticType().isNullable() || right.semanticType().isNullable()) {
            String pred = negate ? "ne" : "eq";
            String res = fn.nextTemp("peq");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        SemanticType common = resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");
        if (common.isFloating()) {
            fn.emit(res + " = fcmp " + (negate ? "one " : "oeq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            fn.emit(res + " = icmp " + (negate ? "ne " : "eq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitRelationalComparison(TokenType op, LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        if (left.semanticType() instanceof PointerSemanticType) {
            String pred = switch (op) {
                case LT -> "ult";
                case LE -> "ule";
                case GT -> "ugt";
                case GE -> "uge";
                default -> throw new IllegalStateException();
            };
            String res = fn.nextTemp("pcmp");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        SemanticType common = resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");

        if (common.isFloating()) {
            String pred = switch (op) {
                case LT -> "olt";
                case LE -> "ole";
                case GT -> "ogt";
                case GE -> "oge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = fcmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            boolean signed = common.isSignedInteger();
            String pred = switch (op) {
                case LT -> signed ? "slt" : "ult";
                case LE -> signed ? "sle" : "ule";
                case GT -> signed ? "sgt" : "ugt";
                case GE -> signed ? "sge" : "uge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = icmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private void emitStaticFieldDeclarations(Statement typeDecl) {
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        for (FieldSymbol field : owner.staticFields()) {
            String llvmName = "@" + NameMangler.mangleStaticField(owner, field);
            String llvmType = LlvmTypeMapper.map(field.type());
            staticFieldAddresses.put(field, llvmName);
            module.addGlobalDefinition(
                    llvmName + " = internal global " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type())
            );
        }
    }

    private void emitGlobalInitializerFunction(
            List<VariableDeclarationStatement> globalDecls,
            List<Statement> typeDecls
    ) {
        boolean anyGlobalInit = globalDecls.stream()
                .flatMap(d -> d.declarators().stream())
                .anyMatch(d -> d.initializer() != null);
        boolean anyStaticFieldInit = typeDecls.stream()
                .flatMap(d -> getCompositeMembers(d).stream())
                .filter(VariableDeclarationStatement.class::isInstance)
                .map(VariableDeclarationStatement.class::cast)
                .flatMap(v -> v.declarators().stream())
                .anyMatch(dec -> dec.initializer() != null
                        && model.getFieldDeclaration(dec).map(FieldSymbol::isStatic).orElse(false));

        if (!anyGlobalInit && !anyStaticFieldInit) {
            return;
        }

        hasGlobalInitializer = true;
        FunctionBuilder fn = new FunctionBuilder("define internal void @" + GLOBAL_INIT_FN + "()");
        CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID);

        for (Statement typeDecl : typeDecls) {
            CompositeSemanticType owner = getCompositeOwner(typeDecl);
            CodegenContext typeCtx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, null, owner);
            for (Statement member : getCompositeMembers(typeDecl)) {
                if (member instanceof VariableDeclarationStatement fieldDecl) {
                    for (VariableDeclarator declarator : fieldDecl.declarators()) {
                        Expression init = declarator.initializer();
                        if (init == null) {
                            continue;
                        }
                        FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                        if (!field.isStatic()) {
                            continue;
                        }
                        String ptr = staticFieldAddresses.get(field);
                        String llvmType = LlvmTypeMapper.map(field.type());
                        if (model.isZeroInitialized(init)) {
                            fn.emit("store " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type()) + ", ptr " + ptr);
                        } else {
                            LlvmValue val = convertValue(eval(init, typeCtx), field.type(), fn);
                            fn.emit("store " + llvmType + " " + val.operand() + ", ptr " + ptr);
                        }
                    }
                }
            }
        }

        for (VariableDeclarationStatement decl : globalDecls) {
            for (VariableDeclarator declarator : decl.declarators()) {
                Expression init = declarator.initializer();
                if (init == null) {
                    continue;
                }
                VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow();
                String globalPtr = globalAddresses.get(sym);
                String llvmType = LlvmTypeMapper.map(sym.type());

                if (model.isZeroInitialized(init)) {
                    fn.emit("store " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type()) + ", ptr " + globalPtr);
                } else {
                    LlvmValue val = convertValue(eval(init, ctx), sym.type(), fn);
                    fn.emit("store " + llvmType + " " + val.operand() + ", ptr " + globalPtr);
                }
            }
        }

        if (!fn.isTerminated()) {
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    private String emitLValueAddress(Expression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        return switch (expr) {
            case IdentifierExpression id -> switch (model.getSymbol(id).orElseThrow()) {
                case VariableSymbol sym -> resolveVariableAddress(sym, ctx);
                case FieldSymbol field -> field.isStatic()
                        ? staticFieldAddresses.get(field)
                        : emitFieldPtr(ctx.thisPtr, field.owner(), field, fn);
                default -> throw new IllegalStateException("Identifier is not an addressable lvalue: " + id.token().lexeme());
            };
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    eval(unary.operand(), ctx).operand();
            case IndexExpression idx -> {
                LlvmValue target = eval(idx.target(), ctx);
                LlvmValue index = convertValue(eval(idx.index(), ctx), PrimitiveType.LONG, fn);
                String basePtr;
                SemanticType elemType;
                if (target.semanticType() instanceof SliceSemanticType(SemanticType elementType)) {
                    basePtr = fn.nextTemp("idx.base");
                    fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
                    elemType = elementType;
                } else {
                    basePtr = target.operand();
                    elemType = ((PointerSemanticType) target.semanticType()).pointee();
                }
                String elemAddr = fn.nextTemp("idx.ptr");
                fn.emit(elemAddr + " = getelementptr " + LlvmTypeMapper.map(elemType) + ", ptr " + basePtr + ", i64 " + index.operand());
                yield elemAddr;
            }
            case MemberAccessExpression mem -> {
                FieldSymbol field = model.getResolvedField(mem).orElseThrow();
                if (field.isStatic()) {
                    yield staticFieldAddresses.get(field);
                }
                ResolvedMember member = model.getResolvedMember(mem).orElseThrow();
                String basePtr = member.autoDereferenced()
                        ? eval(mem.object(), ctx).operand()
                        : emitLValueAddress(mem.object(), ctx);
                yield emitFieldPtr(basePtr, field.owner(), field, fn);
            }
            default -> throw new IllegalStateException("Expression is not an addressable lvalue: " + expr.getClass().getSimpleName());
        };
    }

    private CompositeSemanticType getCompositeOwner(Statement typeDecl) {
        return ((TypeSymbol) model.getSymbol(typeDecl).orElseThrow()).type();
    }

    private List<Statement> getCompositeMembers(Statement typeDecl) {
        return switch (typeDecl) {
            case StructDeclarationStatement s -> s.members();
            case UnionDeclarationStatement u -> u.members();
            default -> List.of();
        };
    }

    private void emitCompositeMembers(Statement typeDecl) {
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        List<Statement> members = getCompositeMembers(typeDecl);

        emitCompositeFieldInitializer(owner, members);

        for (Statement member : members) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                emitConstructorDefinition(owner, ctor);
            } else if (member instanceof FunctionDeclarationStatement method && method.body() != null) {
                emitMethodDefinition(owner, method);
            }
        }
    }

    private void emitCompositeFieldInitializer(CompositeSemanticType owner, List<Statement> members) {
        boolean hasInstanceInit = members.stream()
                .filter(VariableDeclarationStatement.class::isInstance)
                .map(VariableDeclarationStatement.class::cast)
                .flatMap(v -> v.declarators().stream())
                .anyMatch(dec -> dec.initializer() != null
                        && model.getFieldDeclaration(dec).map(f -> !f.isStatic()).orElse(false));
        if (!hasInstanceInit) {
            return;
        }

        String fnName = NameMangler.mangleFieldInitializer(owner);
        fieldInitFunctions.put(owner, fnName);

        FunctionBuilder fn = new FunctionBuilder("define internal void @" + fnName + "(ptr %this)");
        CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, "%this", owner);

        for (Statement member : members) {
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                for (VariableDeclarator declarator : fieldDecl.declarators()) {
                    Expression init = declarator.initializer();
                    if (init == null) {
                        continue;
                    }
                    FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                    if (field.isStatic()) {
                        continue;
                    }
                    String fPtr = emitFieldPtr("%this", owner, field, fn);
                    String llvmType = LlvmTypeMapper.map(field.type());
                    if (model.isZeroInitialized(init)) {
                        fn.emit("store " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type()) + ", ptr " + fPtr);
                    } else {
                        LlvmValue val = convertValue(eval(init, ctx), field.type(), fn);
                        fn.emit("store " + llvmType + " " + val.operand() + ", ptr " + fPtr);
                    }
                }
            }
        }

        if (!fn.isTerminated()) {
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    private void emitConstructorDefinition(CompositeSemanticType owner, ConstructorDeclarationStatement ctor) {
        FunctionSymbol sym = (FunctionSymbol) model.getSymbol(ctor).orElseThrow();
        String mangled = NameMangler.mangleFunction(sym, model);
        emitMemberCallable(owner, sym, mangled, ctor.parameters(), ctor.body(), true);
    }

    private void emitMethodDefinition(CompositeSemanticType owner, FunctionDeclarationStatement method) {
        FunctionSymbol sym = getFunctionSymbol(method);
        String mangled = NameMangler.mangleFunction(sym, model);
        emitMemberCallable(owner, sym, mangled, method.parameters(), method.body(), !model.isStaticMethod(sym));
    }

    private List<LlvmValue> evalArgs(List<Expression> exprs, CodegenContext ctx) {
        List<LlvmValue> args = new ArrayList<>(exprs.size());
        for (Expression arg : exprs) {
            args.add(eval(arg, ctx));
        }
        return args;
    }

    private String emitFieldPtr(String basePtr, CompositeSemanticType owner, FieldSymbol field, FunctionBuilder fn) {
        if (owner.isUnion()) {
            return basePtr;
        }
        String ptr = fn.nextTemp("f." + sanitizeHint(field.name()));
        fn.emit(ptr + " = getelementptr " + owner.llvmTypeName() + ", ptr " + basePtr + ", i32 0, i32 " + field.fieldIndex());
        return ptr;
    }

    private String spillToTempSlot(LlvmValue val, FunctionBuilder fn) {
        String slot = fn.emitEntryAlloca(val.llvmType(), "tmp.comp");
        fn.emit("store " + val.typed() + ", ptr " + slot);
        return slot;
    }

    private boolean isAddressableForCodegen(Expression expr) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(s -> s instanceof VariableSymbol || s instanceof FieldSymbol)
                    .orElse(false);
            case UnaryExpression u -> u.operator().type() == TokenType.STAR;
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty();
            case MemberAccessExpression mem -> model.getResolvedField(mem).isPresent()
                    && (model.getResolvedField(mem).get().isStatic()
                    || model.getResolvedMember(mem).map(ResolvedMember::autoDereferenced).orElse(false)
                    || isAddressableForCodegen(mem.object()));
            default -> false;
        };
    }

    private String emitCompositeAddress(Expression expr, boolean autoDeref, CodegenContext ctx) {
        if (autoDeref) {
            return eval(expr, ctx).operand();
        }
        if (isAddressableForCodegen(expr)) {
            return emitLValueAddress(expr, ctx);
        }
        return spillToTempSlot(eval(expr, ctx), ctx.fn());
    }

    private void emitObjectConstruction(
            com.mar.compiler.ast.ASTNode node,
            CompositeSemanticType owner,
            List<Expression> rawArgs,
            String targetPtr,
            CodegenContext ctx
    ) {
        String initFn = fieldInitFunctions.get(owner);
        if (initFn != null) {
            ctx.fn().emit("call void @" + initFn + "(ptr " + targetPtr + ")");
        }
        Optional<FunctionSymbol> ctorOpt = model.getResolvedConstructor(node);
        if (ctorOpt.isPresent()) {
            List<LlvmValue> args = evalArgs(rawArgs, ctx);
            CallExpression callNode = (node instanceof CallExpression c) ? c : null;
            emitInstanceMethodCall(ctorOpt.get(), targetPtr, args, callNode, ctx.fn());
        }
    }

    private LlvmValue emitInstanceMethodCall(
            FunctionSymbol target,
            String thisPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        FunctionSemanticType sig = target.signature();
        String mangled = NameMangler.mangleFunction(target, model);
        String retLlvm = LlvmTypeMapper.map(sig.returnType());

        List<LlvmValue> finalArgs = new ArrayList<>();
        finalArgs.add(new LlvmValue("ptr", thisPtr, TypeCompatibility.VOID_POINTER_TYPE));

        Optional<MarVariadicCallInfo> marVarOpt = callNode != null ? model.getMarVariadicCall(callNode) : Optional.empty();
        if (marVarOpt.isPresent()) {
            MarVariadicCallInfo info = marVarOpt.get();
            for (int i = 0; i < info.variadicStartIndex(); i++) {
                finalArgs.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            SliceSemanticType sliceType = new SliceSemanticType(info.elementType());
            if (info.passSliceDirectly()) {
                finalArgs.add(convertValue(args.getLast(), sliceType, fn));
            } else {
                int count = args.size() - info.variadicStartIndex();
                if (count == 0) {
                    finalArgs.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, "zeroinitializer", sliceType));
                } else {
                    String elemLlvm = LlvmTypeMapper.map(info.elementType());
                    String arrPtr = fn.emitEntryAlloca("[" + count + " x " + elemLlvm + "]", "varargs");
                    for (int i = 0; i < count; i++) {
                        LlvmValue elemVal = convertValue(args.get(info.variadicStartIndex() + i), info.elementType(), fn);
                        String elemPtr = fn.nextTemp("va.elem");
                        fn.emit(elemPtr + " = getelementptr " + elemLlvm + ", ptr " + arrPtr + ", i64 " + i);
                        fn.emit("store " + elemLlvm + " " + elemVal.operand() + ", ptr " + elemPtr);
                    }
                    String s0 = fn.nextTemp("va.0");
                    String s1 = fn.nextTemp("va");
                    fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + arrPtr + ", 0");
                    fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + count + ", 1");
                    finalArgs.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, s1, sliceType));
                }
            }
        } else {
            for (int i = 0; i < args.size(); i++) {
                finalArgs.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
        }

        String formattedArgs = formatTypedArgs(finalArgs);
        if (sig.returnType().isVoid()) {
            fn.emit("call void @" + mangled + "(" + formattedArgs + ")");
            return LlvmValue.VOID;
        }
        String res = fn.nextTemp("mcall");
        fn.emit(res + " = call " + retLlvm + " @" + mangled + "(" + formattedArgs + ")");
        return new LlvmValue(retLlvm, res, sig.returnType());
    }

    private void emitMemberCallable(
            CompositeSemanticType owner,
            FunctionSymbol sym,
            String mangled,
            List<Parameter> rawParams,
            BlockStatement body,
            boolean hasThis
    ) {
        FunctionSemanticType sig = sym.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());
        String inlineAttr = sym.isInline() ? " inlinehint" : "";

        StringBuilder paramHeader = new StringBuilder();
        if (hasThis) {
            paramHeader.append("ptr %this");
        }

        List<VariableSymbol> paramSymbols = new ArrayList<>(rawParams.size());
        List<String> paramArgNames = new ArrayList<>(rawParams.size());
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            VariableSymbol paramSym = model.getParameterDeclaration(param).orElseThrow();
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String argName = "%arg." + sanitizeHint(paramSym.name()) + "." + i;

            if (!paramHeader.isEmpty()) {
                paramHeader.append(", ");
            }
            paramHeader.append(paramLlvmType).append(' ').append(argName);
            paramSymbols.add(paramSym);
            paramArgNames.add(argName);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + retType + " @" + mangled + "(" + paramHeader + ")" + inlineAttr
        );

        Map<VariableSymbol, String> locals = new IdentityHashMap<>();
        CodegenContext ctx = new CodegenContext(fn, locals, sig.returnType(), hasThis ? "%this" : null, owner);

        for (int i = 0; i < paramSymbols.size(); i++) {
            VariableSymbol paramSym = paramSymbols.get(i);
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String slot = fn.emitEntryAlloca(paramLlvmType, sanitizeHint(paramSym.name()));
            fn.emit("store " + paramLlvmType + " " + paramArgNames.get(i) + ", ptr " + slot);
            locals.put(paramSym, slot);
        }

        for (Statement stmt : body.statements()) {
            stmt.accept(this, ctx);
        }

        if (!fn.isTerminated()) {
            if (sig.returnType().isVoid()) {
                fn.emitTerminator("ret void");
            } else {
                fn.emitTerminator("unreachable");
            }
        }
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

    private SemanticType resolveCommonComparisonType(SemanticType left, SemanticType right) {
        if (left.equals(right)) {
            return left;
        }
        Optional<PrimitiveType> common = TypeCompatibility.commonNumericType(left, right);
        if (common.isPresent()) {
            return common.get();
        }
        // Quando um dos lados era literal inteiro adaptado (ex.: ulong == 0), prefere o tipo de maior largura/unsigned.
        if (left instanceof PrimitiveType lp && right instanceof PrimitiveType rp) {
            if (lp.isUnsignedInteger() && rp.isSignedInteger()) {
                return lp.rank() >= rp.rank() ? lp : rp;
            }
            if (rp.isUnsignedInteger() && lp.isSignedInteger()) {
                return rp.rank() >= lp.rank() ? rp : lp;
            }
        }
        return left;
    }

    private LlvmValue convertValue(LlvmValue val, SemanticType targetType, FunctionBuilder fn) {
        SemanticType srcType = val.semanticType();
        if (srcType.equals(targetType)) {
            return val;
        }
        String dstLlvm = LlvmTypeMapper.map(targetType);
        if (srcType == NullType.INSTANCE) {
            return new LlvmValue(dstLlvm, LlvmTypeMapper.zeroValue(targetType), targetType);
        }
        if ("ptr".equals(val.llvmType()) && "ptr".equals(dstLlvm)) {
            return new LlvmValue("ptr", val.operand(), targetType);
        }

        if (srcType instanceof PrimitiveType sp && targetType instanceof PrimitiveType tp) {
            boolean srcIntLike = sp.isInteger() || sp.isChar() || sp.isBoolean();
            boolean dstIntLike = tp.isInteger() || tp.isChar() || tp.isBoolean();

            if (srcIntLike && dstIntLike) {
                int srcBits = LlvmTypeMapper.intBitWidth(sp);
                int dstBits = LlvmTypeMapper.intBitWidth(tp);
                if (srcBits == dstBits) {
                    return new LlvmValue(dstLlvm, val.operand(), tp);
                }
                String temp = fn.nextTemp("conv");
                if (srcBits < dstBits) {
                    String op = sp.isSignedInteger() ? "sext" : "zext";
                    fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                } else {
                    fn.emit(temp + " = trunc " + val.typed() + " to " + dstLlvm);
                }
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (srcIntLike && tp.isFloating()) {
                String temp = fn.nextTemp("i2f");
                String op = sp.isSignedInteger() ? "sitofp" : "uitofp";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && dstIntLike) {
                String temp = fn.nextTemp("f2i");
                String op = tp.isSignedInteger() ? "fptosi" : "fptoui";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && tp.isFloating()) {
                int srcRank = LlvmTypeMapper.floatRank(sp);
                int dstRank = LlvmTypeMapper.floatRank(tp);
                if (srcRank == dstRank) {
                    // half <-> bfloat passa por float intermediário.
                    String mid = fn.nextTemp("fmid");
                    String out = fn.nextTemp("fconv");
                    fn.emit(mid + " = fpext " + val.typed() + " to float");
                    fn.emit(out + " = fptrunc float " + mid + " to " + dstLlvm);
                    return new LlvmValue(dstLlvm, out, tp);
                }
                String temp = fn.nextTemp("fconv");
                String op = srcRank < dstRank ? "fpext" : "fptrunc";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }
        }

        return new LlvmValue(dstLlvm, val.operand(), targetType);
    }

    private boolean isPostfix(UnaryExpression expr) {
        Position opPos = expr.operator().pos();
        Position operandPos = expr.operand().pos();
        return opPos.row() > operandPos.row()
                || (opPos.row() == operandPos.row() && opPos.col() > operandPos.col());
    }

    private String formatTypedArgs(List<LlvmValue> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(args.get(i).typed());
        }
        return sb.toString();
    }

    private String sanitizeHint(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? "v" : sb.toString();
    }
}