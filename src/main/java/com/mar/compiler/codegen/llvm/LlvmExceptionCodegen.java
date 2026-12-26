package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;

/**
 * Emits LLVM IR for built-in exception &amp; {@code Closeable} types, bodyless {@code default}
 * interface methods, {@code throw}, {@code try}/{@code catch}/multi-catch/{@code finally},
 * {@code try-with-resources}, and cleanup unwinding on abrupt jumps.
 */
final class LlvmExceptionCodegen {

    record ResourceSlot(
            VariableSymbol symbol,
            String valueSlotPtr,
            String initFlagPtr
    ) {
    }

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmExceptionCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    // ==================== Built-in Types Emission (On-Demand linkonce_odr) ====================

    boolean emitNeededBuiltinTypes(Set<String> emittedTypeNames) {
        boolean emittedAny = false;
        while (true) {
            List<CompositeSemanticType> pending = cg.drainPendingBuiltins();
            if (pending.isEmpty()) {
                break;
            }
            emittedAny = true;
            for (CompositeSemanticType type : pending) {
                emitSingleBuiltinType(type, emittedTypeNames);
            }
        }
        return emittedAny;
    }

    private void emitSingleBuiltinType(CompositeSemanticType type, Set<String> emittedTypeNames) {
        if (type == BuiltinTypes.CLOSEABLE || type.isInterface()) {
            cg.ooMeta.emitOoMetadataForType(type);
            return;
        }

        if (emittedTypeNames.add(type.llvmTypeName())) {
            module.addTypeDefinition(LlvmTypeMapper.defineCompositeType(type));
        }

        if (type == BuiltinTypes.STACK_TRACE_ELEMENT) {
            emitStackTraceElementMembers();
        } else if (type == BuiltinTypes.THROWABLE) {
            emitThrowableMembers();
        } else {
            emitExceptionSubclassConstructors(type);
        }

        cg.ooMeta.emitOoMetadataForType(type);
    }

    private void emitStackTraceElementMembers() {
        runtime.requireStrConcat();
        runtime.requireI64ToStr();
        CompositeSemanticType ste = BuiltinTypes.STACK_TRACE_ELEMENT;
        String steLlvm = ste.llvmTypeName();
        String mangled = NameMangler.mangleMemberFunction(ste, BuiltinTypes.STE_TO_STRING, false, false);
        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
        );
        String fnP = fn.nextTemp("fnp"), modP = fn.nextTemp("modp"), lnP = fn.nextTemp("lnp");
        String fnS = fn.nextTemp("fns"), modS = fn.nextTemp("mods"), ln32 = fn.nextTemp("ln32"), ln64 = fn.nextTemp("ln64");
        String modLen = fn.nextTemp("modlen"), hasMod = fn.nextTemp("hasmod");
        fn.emit(fnP + " = getelementptr " + steLlvm + ", ptr %this, i32 0, i32 " + BuiltinTypes.STE_FUNCTION_FIELD.fieldIndex());
        fn.emit(modP + " = getelementptr " + steLlvm + ", ptr %this, i32 0, i32 " + BuiltinTypes.STE_MODULE_FIELD.fieldIndex());
        fn.emit(lnP + " = getelementptr " + steLlvm + ", ptr %this, i32 0, i32 " + BuiltinTypes.STE_LINE_FIELD.fieldIndex());
        fn.emit(fnS + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + fnP);
        fn.emit(modS + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + modP);
        fn.emit(ln32 + " = load i32, ptr " + lnP);
        fn.emit(ln64 + " = sext i32 " + ln32 + " to i64");
        fn.emit(modLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + modS + ", 1");
        fn.emit(hasMod + " = icmp ugt i64 " + modLen + ", 0");

        LlvmValue atPrefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("at "), fn);
        LlvmValue dot = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("."), fn);
        LlvmValue colon = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(":"), fn);

        String withModLbl = fn.nextLabel("ste.wmod");
        String noModLbl = fn.nextLabel("ste.nmod");
        String suffixLbl = fn.nextLabel("ste.suf");
        fn.emitTerminator("br i1 " + hasMod + ", label %" + withModLbl + ", label %" + noModLbl);

        fn.startBlock(withModLbl);
        String wm1 = fn.nextTemp("wm1"), wm2 = fn.nextTemp("wm2"), wm3 = fn.nextTemp("wm3");
        fn.emit(wm1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + atPrefix.typed() + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + modS + ")");
        fn.emit(wm2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + wm1 + ", " + dot.typed() + ")");
        cg.arcGen.emitReleaseValue(wm1, StringSemanticType.INSTANCE, false, fn);
        fn.emit(wm3 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + wm2 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fnS + ")");
        cg.arcGen.emitReleaseValue(wm2, StringSemanticType.INSTANCE, false, fn);
        fn.emitTerminator("br label %" + suffixLbl);

        fn.startBlock(noModLbl);
        String nm1 = fn.nextTemp("nm1");
        fn.emit(nm1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + atPrefix.typed() + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + fnS + ")");
        fn.emitTerminator("br label %" + suffixLbl);

        fn.startBlock(suffixLbl);
        String head = fn.nextTemp("head"), lnStr = fn.nextTemp("lnstr"), p1 = fn.nextTemp("p1"), p2 = fn.nextTemp("p2");
        fn.emit(head + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE
                + " [ " + wm3 + ", %" + withModLbl + " ], [ " + nm1 + ", %" + noModLbl + " ]");
        fn.emit(lnStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.I64_TO_STR_FN + "(i64 " + ln64 + ")");
        fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + head + ", " + colon.typed() + ")");
        cg.arcGen.emitReleaseValue(head, StringSemanticType.INSTANCE, false, fn);
        fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + lnStr + ")");
        cg.arcGen.emitReleaseValue(p1, StringSemanticType.INSTANCE, false, fn);
        cg.arcGen.emitReleaseValue(lnStr, StringSemanticType.INSTANCE, false, fn);
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p2);
        module.addFunction(fn);
    }

    private void emitThrowableMembers() {
        runtime.requireExceptionRuntime();
        CompositeSemanticType t = BuiltinTypes.THROWABLE;
        String tLlvm = t.llvmTypeName();
        int msgIdx = BuiltinTypes.THROWABLE_MESSAGE_FIELD.fieldIndex();
        int causeIdx = BuiltinTypes.THROWABLE_CAUSE_FIELD.fieldIndex();
        int supIdx = BuiltinTypes.THROWABLE_SUPPRESSED_FIELD.fieldIndex();
        int stIdx = BuiltinTypes.THROWABLE_STACK_TRACE_FIELD.fieldIndex();

        // 1. Throwable()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_CTOR_0, true, false);
            FunctionBuilder fn = new FunctionBuilder(cg.buildFunctionHeader("void", mangled, "ptr %this", false, true, false));
            LlvmValue emptyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
            String mp = fn.nextTemp("mp"), cp = fn.nextTemp("cp"), sp = fn.nextTemp("sp"), tp = fn.nextTemp("tp");
            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit("store " + emptyStr.typed() + ", ptr " + mp);
            fn.emit(cp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + causeIdx);
            fn.emit("store ptr null, ptr " + cp);
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + sp);
            fn.emit(tp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + stIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + tp);
            fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %this)");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 2. Throwable(string message)
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_CTOR_MSG, true, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled, "ptr %this, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %msg", false, true, false)
            );
            String mp = fn.nextTemp("mp"), cp = fn.nextTemp("cp"), sp = fn.nextTemp("sp"), tp = fn.nextTemp("tp");
            cg.arcGen.emitRetainValue("%msg", StringSemanticType.INSTANCE, false, fn);
            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %msg, ptr " + mp);
            fn.emit(cp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + causeIdx);
            fn.emit("store ptr null, ptr " + cp);
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + sp);
            fn.emit(tp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + stIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + tp);
            fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %this)");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 2b. Throwable(Throwable cause)
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_CTOR_CAUSE, true, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled, "ptr %this, ptr %cause", false, true, false)
            );
            String isNull = fn.nextTemp("cn");
            String nullLbl = fn.nextLabel("tc.null");
            String nonNullLbl = fn.nextLabel("tc.nonnull");
            String mergeLbl = fn.nextLabel("tc.merge");
            String msgSlot = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "msg.slot");

            fn.emit(isNull + " = icmp eq ptr %cause, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

            fn.startBlock(nullLbl);
            LlvmValue emptyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
            fn.emit("store " + emptyStr.typed() + ", ptr " + msgSlot);
            fn.emitTerminator("br label %" + mergeLbl);

            fn.startBlock(nonNullLbl);
            String cmp = fn.nextTemp("cmp"), cmv = fn.nextTemp("cmv");
            fn.emit(cmp + " = getelementptr " + tLlvm + ", ptr %cause, i32 0, i32 " + msgIdx);
            fn.emit(cmv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + cmp);
            cg.arcGen.emitRetainValue(cmv, StringSemanticType.INSTANCE, false, fn);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cmv + ", ptr " + msgSlot);
            fn.emitTerminator("br label %" + mergeLbl);

            fn.startBlock(mergeLbl);
            String finalMsg = fn.nextTemp("fmsg");
            fn.emit(finalMsg + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + msgSlot);
            cg.arcGen.emitRetainValue("%cause", BuiltinTypes.THROWABLE, false, fn);
            String mp = fn.nextTemp("mp"), cp = fn.nextTemp("cp"), sp = fn.nextTemp("sp"), tp = fn.nextTemp("tp");
            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + finalMsg + ", ptr " + mp);
            fn.emit(cp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + causeIdx);
            fn.emit("store ptr %cause, ptr " + cp);
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + sp);
            fn.emit(tp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + stIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + tp);
            fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %this)");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 3. Throwable(string message, Throwable cause)
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_CTOR_MSG_CAUSE, true, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled,
                            "ptr %this, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %msg, ptr %cause", false, true, false)
            );
            String mp = fn.nextTemp("mp"), cp = fn.nextTemp("cp"), sp = fn.nextTemp("sp"), tp = fn.nextTemp("tp");
            cg.arcGen.emitRetainValue("%msg", StringSemanticType.INSTANCE, false, fn);
            cg.arcGen.emitRetainValue("%cause", BuiltinTypes.THROWABLE, false, fn);
            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %msg, ptr " + mp);
            fn.emit(cp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + causeIdx);
            fn.emit("store ptr %cause, ptr " + cp);
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + sp);
            fn.emit(tp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + stIdx);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer, ptr " + tp);
            fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %this)");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 4. string getMessage()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_GET_MESSAGE, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
            );
            String mp = fn.nextTemp("mp");
            String mv = fn.nextTemp("mv");
            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit(mv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + mp);
            cg.arcGen.emitRetainValue(mv, StringSemanticType.INSTANCE, false, fn);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + mv);
            module.addFunction(fn);
        }

        // 5. Throwable getCause()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_GET_CAUSE, false, false);
            FunctionBuilder fn = new FunctionBuilder(cg.buildFunctionHeader("ptr", mangled, "ptr %this", false, true, false));
            String cp = fn.nextTemp("cp");
            String cv = fn.nextTemp("cv");
            fn.emit(cp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + causeIdx);
            fn.emit(cv + " = load ptr, ptr " + cp);
            cg.arcGen.emitRetainValue(cv, BuiltinTypes.THROWABLE, false, fn);
            fn.emitTerminator("ret ptr " + cv);
            module.addFunction(fn);
        }

        // 6. void addSuppressed(Throwable ex)
        {
            runtime.requireArcRuntime();
            runtime.declareMalloc();
            runtime.declareFree();
            runtime.declareMemcpy();
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_ADD_SUPPRESSED, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled, "ptr %this, ptr %sup", false, true, false)
            );
            String isNull = fn.nextTemp("sn");
            String isSelf = fn.nextTemp("ss");
            String skip = fn.nextTemp("skip");
            String doneLbl = fn.nextLabel("sup.done");
            String addLbl = fn.nextLabel("sup.add");
            String copyLbl = fn.nextLabel("sup.copy");
            String storeLbl = fn.nextLabel("sup.store");

            fn.emit(isNull + " = icmp eq ptr %sup, null");
            fn.emit(isSelf + " = icmp eq ptr %sup, %this");
            fn.emit(skip + " = or i1 " + isNull + ", " + isSelf);
            fn.emitTerminator("br i1 " + skip + ", label %" + doneLbl + ", label %" + addLbl);

            fn.startBlock(addLbl);
            String sp = fn.nextTemp("sp");
            String cur = fn.nextTemp("cur");
            String oldBuf = fn.nextTemp("obuf");
            String oldLen = fn.nextTemp("olen");
            String newLen = fn.nextTemp("nlen");
            String newBytes = fn.nextTemp("nbytes");
            String newBuf = fn.nextTemp("nbuf");
            String hasOld = fn.nextTemp("hasold");
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit(cur + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + sp);
            fn.emit(oldBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cur + ", 0");
            fn.emit(oldLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cur + ", 1");
            fn.emit(newLen + " = add i64 " + oldLen + ", 1");
            fn.emit(newBytes + " = shl i64 " + newLen + ", 3");
            fn.emit(newBuf + " = call ptr @malloc(i64 " + newBytes + ")");
            fn.emit(hasOld + " = icmp ugt i64 " + oldLen + ", 0");
            fn.emitTerminator("br i1 " + hasOld + ", label %" + copyLbl + ", label %" + storeLbl);

            fn.startBlock(copyLbl);
            String oldBytes = fn.nextTemp("obytes");
            fn.emit(oldBytes + " = shl i64 " + oldLen + ", 3");
            fn.emit("call ptr @memcpy(ptr " + newBuf + ", ptr " + oldBuf + ", i64 " + oldBytes + ")");
            fn.emit("call void @free(ptr " + oldBuf + ")");
            fn.emitTerminator("br label %" + storeLbl);

            fn.startBlock(storeLbl);
            String dstElem = fn.nextTemp("delem");
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr %sup)");
            fn.emit(dstElem + " = getelementptr ptr, ptr " + newBuf + ", i64 " + oldLen);
            fn.emit("store ptr %sup, ptr " + dstElem);
            String packed = LlvmRuntimeEmitter.packSlice(fn, newBuf, newLen, "nsup");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + sp);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 7. Throwable[] getSuppressed()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_GET_SUPPRESSED, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
            );
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            fn.emit(sp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + supIdx);
            fn.emit(sv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + sp);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv);
            module.addFunction(fn);
        }

        // 7b. StackTraceElement[] getStackTrace()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_GET_STACK_TRACE, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
            );
            String tp = fn.nextTemp("tp"), tv = fn.nextTemp("tv");
            fn.emit(tp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + stIdx);
            fn.emit(tv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + tp);
            cg.arcGen.emitRetainValue(tv, BuiltinTypes.THROWABLE_STACK_TRACE_FIELD.type(), false, fn);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + tv);
            module.addFunction(fn);
        }

        // 7c. Throwable fillInStackTrace()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_FILL_IN_STACK_TRACE, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("ptr", mangled, "ptr %this", false, true, false)
            );
            fn.emit("call void @" + LlvmRuntimeEmitter.CAPTURE_STACK_TRACE_FN + "(ptr %this)");
            cg.arcGen.emitRetainValue("%this", BuiltinTypes.THROWABLE, false, fn);
            fn.emitTerminator("ret ptr %this");
            module.addFunction(fn);
        }

        // 7d. string formatStackTrace()
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_FORMAT_STACK_TRACE, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
            );
            LlvmValue emptyPrefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
            String res = fn.nextTemp("fst");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN
                    + "(ptr %this, i32 0, " + emptyPrefix.typed() + ")");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
            module.addFunction(fn);
        }

        // 7e. void printStackTrace() -> writes formatted stack trace to stderr
        {
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_PRINT_STACK_TRACE, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled, "ptr %this", false, true, false)
            );
            LlvmValue emptyPrefix = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
            String formatted = fn.nextTemp("pst");
            String buf = fn.nextTemp("pbuf"), len = fn.nextTemp("plen");
            fn.emit(formatted + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.FORMAT_STACK_TRACE_REC_FN
                    + "(ptr %this, i32 0, " + emptyPrefix.typed() + ")");
            fn.emit(buf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + formatted + ", 1");
            fn.emit("call void @" + LlvmRuntimeEmitter.WRITE_STDERR_FN + "(ptr " + buf + ", i64 " + len + ")");
            cg.arcGen.emitReleaseValue(formatted, StringSemanticType.INSTANCE, false, fn);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 8. string toString() -> "<ClassName>" or "<ClassName>: <message>"
        {
            runtime.declareOoTypes();
            runtime.declareStrlen();
            runtime.requireStrConcat();
            String mangled = NameMangler.mangleMemberFunction(t, BuiltinTypes.THROWABLE_TO_STRING, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", false, true, false)
            );
            String vt = fn.nextTemp("vt");
            String ti = fn.nextTemp("ti");
            String namePtr = fn.nextTemp("cname.p");
            String nameLen = fn.nextTemp("cname.l");
            fn.emit(vt + " = load ptr, ptr %this");
            fn.emit(ti + " = load ptr, ptr " + vt);
            fn.emit(namePtr + " = load ptr, ptr " + ti);
            fn.emit(nameLen + " = call i64 @strlen(ptr " + namePtr + ")");
            String clsStr = LlvmRuntimeEmitter.packSlice(fn, namePtr, nameLen, "cls");

            String mp = fn.nextTemp("mp");
            String msg = fn.nextTemp("msg");
            String msgLen = fn.nextTemp("mlen");
            String hasMsg = fn.nextTemp("hasmsg");
            String emptyLbl = fn.nextLabel("ts.empty");
            String withMsgLbl = fn.nextLabel("ts.msg");

            fn.emit(mp + " = getelementptr " + tLlvm + ", ptr %this, i32 0, i32 " + msgIdx);
            fn.emit(msg + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + mp);
            fn.emit(msgLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + msg + ", 1");
            fn.emit(hasMsg + " = icmp ugt i64 " + msgLen + ", 0");
            fn.emitTerminator("br i1 " + hasMsg + ", label %" + withMsgLbl + ", label %" + emptyLbl);

            fn.startBlock(emptyLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + clsStr);

            fn.startBlock(withMsgLbl);
            LlvmValue sep = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(": "), fn);
            String p1 = fn.nextTemp("ts.p1");
            String p2 = fn.nextTemp("ts.p2");
            fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + clsStr + ", " + sep.typed() + ")");
            fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + msg + ")");
            cg.arcGen.emitReleaseValue(p1, StringSemanticType.INSTANCE, false, fn);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p2);
            module.addFunction(fn);
        }
    }

    private void emitExceptionSubclassConstructors(CompositeSemanticType cls) {
        CompositeSemanticType superCls = cls.superClass().orElseThrow();
        List<FunctionSymbol> ownCtors = cls.constructors();
        List<FunctionSymbol> superCtors = superCls.constructors();

        for (int i = 0; i < ownCtors.size(); i++) {
            FunctionSymbol ctor = ownCtors.get(i);
            FunctionSymbol superCtor = superCtors.get(i);
            String mangled = NameMangler.mangleMemberFunction(cls, ctor, true, false);
            String superMangled = NameMangler.mangleMemberFunction(superCls, superCtor, true, false);

            List<String> paramLlvmTypes = cg.ooMeta.llvmParamTypes(ctor.signature());
            StringBuilder headerParams = new StringBuilder("ptr %this");
            StringBuilder callArgs = new StringBuilder("ptr %this");
            for (int p = 0; p < paramLlvmTypes.size(); p++) {
                String pt = paramLlvmTypes.get(p);
                headerParams.append(", ").append(pt).append(" %p").append(p);
                callArgs.append(", ").append(pt).append(" %p").append(p);
            }

            FunctionBuilder fn = new FunctionBuilder(
                    cg.buildFunctionHeader("void", mangled, headerParams.toString(), false, true, false)
            );
            fn.emit("call void @" + superMangled + "(" + callArgs + ")");
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }
    }

    // ==================== Bodyless 'default' Interface Methods ====================

    void emitBodylessDefaultMethod(CompositeSemanticType owner, FunctionSymbol sym, boolean internalLinkage) {
        String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
        boolean linkonce = cg.isLinkonceType(owner) && !internalLinkage;
        FunctionSemanticType sig = sym.signature();
        SemanticType retType = sig.returnType();
        String retLlvm = LlvmTypeMapper.map(retType);

        StringBuilder paramHeader = new StringBuilder(LlvmTypeMapper.IFACE_LLVM_TYPE + " %this");
        List<String> paramTypes = cg.ooMeta.llvmParamTypes(sig);
        for (int i = 0; i < paramTypes.size(); i++) {
            paramHeader.append(", ").append(paramTypes.get(i)).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                cg.buildFunctionHeader(retLlvm, mangled, paramHeader.toString(), internalLinkage, linkonce, false)
        );
        if (retType.isVoid()) {
            fn.emitTerminator("ret void");
        } else if (retType == StringSemanticType.INSTANCE) {
            LlvmValue emptyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
            fn.emitTerminator("ret " + emptyStr.typed());
        } else {
            fn.emitTerminator("ret " + retLlvm + " " + LlvmTypeMapper.zeroValue(retType));
        }
        module.addFunction(fn);
    }

    // ==================== throw & try / catch / finally / try-with-resources ====================

    LlvmValue emitThrowStatement(ThrowStatement stmt, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireExceptionRuntime();
        cg.emitTraceLineUpdate(stmt.pos(), ctx);
        cg.arcGen.runInTempScope(ctx, () -> {
            LlvmValue exVal = cg.eval(stmt.expression(), ctx);
            if (!fn.isTerminated()) {
                cg.emitTraceLineUpdate(stmt.pos(), ctx);
                fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + exVal.operand() + ")");
                fn.emitTerminator("unreachable");
            }
        });
        return LlvmValue.VOID;
    }

    LlvmValue emitTryStatement(TryStatement stmt, CodegenContext ctx) {
        boolean hasOuterHandlers = !stmt.catchClauses().isEmpty() || stmt.hasFinally();
        if (!hasOuterHandlers && stmt.hasResources()) {
            emitTryWithResourcesBody(stmt.resources(), stmt.tryBlock(), ctx);
            return LlvmValue.VOID;
        }

        FunctionBuilder fn = ctx.fn();
        runtime.requireExceptionRuntime();

        String tryFrame = fn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "try.frame");
        String pendingExSlot = fn.emitEntryAlloca("ptr", "try.ex");
        fn.emit("store ptr null, ptr " + pendingExSlot);

        String tryBodyLbl = fn.nextLabel("try.body");
        String catchDispatchLbl = fn.nextLabel("try.catch");
        String finallyNormLbl = stmt.hasFinally() ? fn.nextLabel("try.fin.norm") : null;
        String finallyExLbl = stmt.hasFinally() ? fn.nextLabel("try.fin.ex") : null;
        String afterTryLbl = fn.nextLabel("try.after");
        boolean afterReachable = false;

        fn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + tryFrame + ")");
        String sj = fn.nextTemp("sj");
        runtime.emitSetjmpCall(sj, tryFrame, fn);
        String isEx = fn.nextTemp("sj.ex");
        fn.emit(isEx + " = icmp ne i32 " + sj + ", 0");
        fn.emitTerminator("br i1 " + isEx + ", label %" + catchDispatchLbl + ", label %" + tryBodyLbl);

        // 1. Try body (normal path)
        fn.startBlock(tryBodyLbl);
        if (stmt.hasFinally()) {
            ctx.pushCleanup(new CodegenContext.FinallyCleanup(stmt.finallyBlock()));
        }
        ctx.pushCleanup(new CodegenContext.ExFramePop(tryFrame));
        try {
            if (stmt.hasResources()) {
                emitTryWithResourcesBody(stmt.resources(), stmt.tryBlock(), ctx);
            } else {
                cg.arcGen.runInBlockScope(ctx, () -> cg.emitStatementList(stmt.tryBlock().statements(), ctx));
            }
        } finally {
            ctx.popCleanup(); // ExFramePop
            if (stmt.hasFinally()) {
                ctx.popCleanup(); // FinallyCleanup
            }
        }
        boolean finNormReachable = false;
        if (!fn.isTerminated()) {
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + tryFrame + ")");
            if (stmt.hasFinally()) {
                fn.emitTerminator("br label %" + finallyNormLbl);
                finNormReachable = true;
            } else {
                fn.emitTerminator("br label %" + afterTryLbl);
                afterReachable = true;
            }
        }

        // 2. Catch dispatch (exception path; @__mar_throw already popped tryFrame and transferred +1 in EX_CURRENT_GLOBAL)
        fn.startBlock(catchDispatchLbl);
        String catchOuterMark = cg.arcGen.emitArcMark(fn);
        String caughtEx = fn.nextTemp("caught.ex");
        fn.emit(caughtEx + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        fn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        fn.emit("store ptr " + caughtEx + ", ptr " + pendingExSlot);
        cg.arcGen.registerSlotCleanup(pendingExSlot, BuiltinTypes.THROWABLE, false, fn);

        boolean finExReachable = false;
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(catchOuterMark));
        try {
            for (int i = 0; i < stmt.catchClauses().size(); i++) {
                TryStatement.CatchClause clause = stmt.catchClauses().get(i);
                SemanticModel.CatchPlan plan = model.getCatchPlan(clause).orElseThrow(
                        () -> new IllegalStateException("Missing CatchPlan at " + clause.pos())
                );
                String matchedLbl = fn.nextLabel("catch.body." + i);
                String nextCheckLbl = fn.nextLabel("catch.next." + i);

                runtime.requireOoIsClass();
                String matchAcc = null;
                for (CompositeSemanticType exType : plan.exceptionTypes()) {
                    cg.ooMeta.ensureTypeInfoDeclared(exType);
                    String isMatch = fn.nextTemp("cm");
                    fn.emit(isMatch + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_CLASS_FN
                            + "(ptr " + caughtEx + ", ptr @" + NameMangler.mangleTypeInfo(exType) + ")");
                    if (matchAcc == null) {
                        matchAcc = isMatch;
                    } else {
                        String combined = fn.nextTemp("cm.or");
                        fn.emit(combined + " = or i1 " + matchAcc + ", " + isMatch);
                        matchAcc = combined;
                    }
                }
                if (matchAcc == null) {
                    matchAcc = "false";
                }
                fn.emitTerminator("br i1 " + matchAcc + ", label %" + matchedLbl + ", label %" + nextCheckLbl);

                fn.startBlock(matchedLbl);
                VariableSymbol catchVar = plan.variableSymbol();
                String varSlot = fn.emitEntryAlloca("ptr", cg.sanitizeHint(catchVar.name()));
                ctx.localAddresses.put(catchVar, varSlot);

                if (stmt.hasFinally()) {
                    String catchFrame = fn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "catch.frame");
                    String cBodyLbl = fn.nextLabel("catch.run." + i);
                    String cThrowLbl = fn.nextLabel("catch.rethrow." + i);

                    fn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + catchFrame + ")");
                    String csj = fn.nextTemp("csj");
                    runtime.emitSetjmpCall(csj, catchFrame, fn);
                    String cisEx = fn.nextTemp("csj.ex");
                    fn.emit(cisEx + " = icmp ne i32 " + csj + ", 0");
                    fn.emitTerminator("br i1 " + cisEx + ", label %" + cThrowLbl + ", label %" + cBodyLbl);

                    fn.startBlock(cBodyLbl);
                    String catchBodyMark = cg.arcGen.emitArcMark(fn);
                    // Transfer ownership of caughtEx from pendingExSlot into varSlot inside catchFrame
                    fn.emit("store ptr " + caughtEx + ", ptr " + varSlot);
                    fn.emit("store ptr null, ptr " + pendingExSlot);
                    cg.arcGen.registerSlotCleanup(varSlot, BuiltinTypes.THROWABLE, false, fn);
                    ctx.pushCleanup(new CodegenContext.FinallyCleanup(stmt.finallyBlock()));
                    ctx.pushCleanup(new CodegenContext.ExFramePop(catchFrame));
                    ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(catchBodyMark));
                    try {
                        cg.emitStatementList(clause.body().statements(), ctx);
                    } finally {
                        ctx.popCleanup(); // ArcScopeCleanup(catchBodyMark)
                        ctx.popCleanup(); // ExFramePop(catchFrame)
                        ctx.popCleanup(); // FinallyCleanup
                    }
                    if (!fn.isTerminated()) {
                        cg.arcGen.emitArcUnwindTo(catchBodyMark, fn);
                        fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + catchFrame + ")");
                        cg.arcGen.emitArcUnwindTo(catchOuterMark, fn);
                        fn.emitTerminator("br label %" + finallyNormLbl);
                        finNormReachable = true;
                    }

                    fn.startBlock(cThrowLbl);
                    String newEx = fn.nextTemp("catch.newex");
                    fn.emit(newEx + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
                    fn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
                    fn.emit("store ptr " + newEx + ", ptr " + pendingExSlot);
                    fn.emitTerminator("br label %" + finallyExLbl);
                    finExReachable = true;
                } else {
                    String catchBodyMark = cg.arcGen.emitArcMark(fn);
                    fn.emit("store ptr " + caughtEx + ", ptr " + varSlot);
                    fn.emit("store ptr null, ptr " + pendingExSlot);
                    cg.arcGen.registerSlotCleanup(varSlot, BuiltinTypes.THROWABLE, false, fn);
                    ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(catchBodyMark));
                    try {
                        cg.emitStatementList(clause.body().statements(), ctx);
                    } finally {
                        ctx.popCleanup();
                    }
                    if (!fn.isTerminated()) {
                        cg.arcGen.emitArcUnwindTo(catchOuterMark, fn);
                        fn.emitTerminator("br label %" + afterTryLbl);
                        afterReachable = true;
                    }
                }

                fn.startBlock(nextCheckLbl);
            }

            // No catch clause matched -> rethrow (running finally first if present)
            if (stmt.hasFinally()) {
                fn.emitTerminator("br label %" + finallyExLbl);
                finExReachable = true;
            } else {
                fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + caughtEx + ")");
                fn.emitTerminator("unreachable");
            }

            // 3. Finally block on exception path (pendingExSlot stays protected by catchOuterMark)
            if (stmt.hasFinally() && finExReachable) {
                fn.startBlock(finallyExLbl);
                cg.arcGen.runInBlockScope(ctx, () -> cg.emitStatementList(stmt.finallyBlock().statements(), ctx));
                if (!fn.isTerminated()) {
                    String reEx = fn.nextTemp("fin.rethrow");
                    fn.emit(reEx + " = load ptr, ptr " + pendingExSlot);
                    fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + reEx + ")");
                    fn.emitTerminator("unreachable");
                }
            }
        } finally {
            ctx.popCleanup(); // ArcScopeCleanup(catchOuterMark)
        }

        // 3b. Finally block on normal path
        if (stmt.hasFinally() && finNormReachable) {
            fn.startBlock(finallyNormLbl);
            cg.arcGen.runInBlockScope(ctx, () -> cg.emitStatementList(stmt.finallyBlock().statements(), ctx));
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + afterTryLbl);
                afterReachable = true;
            }
        }

        if (afterReachable) {
            fn.startBlock(afterTryLbl);
        }
        return LlvmValue.VOID;
    }

    private void emitTryWithResourcesBody(
            List<VariableDeclarationStatement> resources,
            BlockStatement tryBlock,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireExceptionRuntime();

        String twrArcMark = cg.arcGen.emitArcMark(fn);

        // Pre-allocate resource slots & init flags and register their ARC slots BEFORE pushing resFrame
        // so resources stay alive while close() runs on an exception!
        List<ResourceSlot> resSlots = new ArrayList<>(resources.size());
        for (VariableDeclarationStatement resDecl : resources) {
            VariableSymbol sym = model.getTryResource(resDecl).orElseThrow(
                    () -> new IllegalStateException("Missing try-resource symbol at " + resDecl.pos())
            );
            String llvmTy = LlvmTypeMapper.map(sym.type());
            String valSlot = fn.emitEntryAlloca(llvmTy, cg.sanitizeHint(sym.name()));
            fn.emit("store " + llvmTy + " " + LlvmTypeMapper.zeroValue(sym.type()) + ", ptr " + valSlot);
            cg.arcGen.registerSlotCleanup(valSlot, sym.type(), sym.modifiers().contains(TokenType.KW_WEAK), fn);
            String initFlag = fn.emitEntryAlloca("i1", "res.init." + cg.sanitizeHint(sym.name()));
            fn.emit("store i1 false, ptr " + initFlag);
            ctx.localAddresses.put(sym, valSlot);
            resSlots.add(new ResourceSlot(sym, valSlot, initFlag));
        }

        String resFrame = fn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "twr.frame");
        String primaryExSlot = fn.emitEntryAlloca("ptr", "twr.ex");
        fn.emit("store ptr null, ptr " + primaryExSlot);
        cg.arcGen.registerSlotCleanup(primaryExSlot, BuiltinTypes.THROWABLE, false, fn);

        String runLbl = fn.nextLabel("twr.run");
        String exLbl = fn.nextLabel("twr.ex");
        String afterLbl = fn.nextLabel("twr.after");
        boolean afterReachable = false;

        fn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + resFrame + ")");
        String sj = fn.nextTemp("twr.sj");
        runtime.emitSetjmpCall(sj, resFrame, fn);
        String isEx = fn.nextTemp("twr.isex");
        fn.emit(isEx + " = icmp ne i32 " + sj + ", 0");
        fn.emitTerminator("br i1 " + isEx + ", label %" + exLbl + ", label %" + runLbl);

        // Normal path: initialize resources sequentially, run tryBlock, then close in reverse order and release ARC
        fn.startBlock(runLbl);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(twrArcMark));
        ctx.pushCleanup(new CodegenContext.ResourceCleanup(resSlots));
        ctx.pushCleanup(new CodegenContext.ExFramePop(resFrame));
        try {
            for (int i = 0; i < resources.size(); i++) {
                VariableDeclarationStatement resDecl = resources.get(i);
                ResourceSlot slot = resSlots.get(i);
                VariableDeclarator declarator = resDecl.declarators().getFirst();
                cg.storeInitializedSlot(declarator.initializer(), slot.symbol().type(), slot.valueSlotPtr(), ctx);
                fn.emit("store i1 true, ptr " + slot.initFlagPtr());
            }
            cg.arcGen.runInBlockScope(ctx, () -> cg.emitStatementList(tryBlock.statements(), ctx));
        } finally {
            ctx.popCleanup(); // ExFramePop
            ctx.popCleanup(); // ResourceCleanup
            ctx.popCleanup(); // ArcScopeCleanup(twrArcMark)
        }
        if (!fn.isTerminated()) {
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + resFrame + ")");
            emitCloseResourcesReverse(resSlots, null, ctx);
            if (!fn.isTerminated()) {
                cg.arcGen.emitArcUnwindTo(twrArcMark, fn);
                fn.emitTerminator("br label %" + afterLbl);
                afterReachable = true;
            }
        }

        // Exception path: close initialized resources in reverse order, attaching close failures as suppressed
        fn.startBlock(exLbl);
        String pEx = fn.nextTemp("twr.pex");
        fn.emit(pEx + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        fn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        fn.emit("store ptr " + pEx + ", ptr " + primaryExSlot);
        emitCloseResourcesReverse(resSlots, primaryExSlot, ctx);
        String rethrowEx = fn.nextTemp("twr.re");
        fn.emit(rethrowEx + " = load ptr, ptr " + primaryExSlot);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + rethrowEx + ")");
        fn.emitTerminator("unreachable");

        if (afterReachable) {
            fn.startBlock(afterLbl);
        }
    }

    void emitCloseResourcesReverse(List<ResourceSlot> slots, String primaryExSlot, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireExceptionRuntime();
        cg.requireBuiltinType(BuiltinTypes.THROWABLE);

        String closeExSlot = primaryExSlot != null ? primaryExSlot : fn.emitEntryAlloca("ptr", "twr.close.ex");
        if (primaryExSlot == null) {
            fn.emit("store ptr null, ptr " + closeExSlot);
            cg.arcGen.registerSlotCleanup(closeExSlot, BuiltinTypes.THROWABLE, false, fn);
        }

        for (int i = slots.size() - 1; i >= 0; i--) {
            ResourceSlot slot = slots.get(i);
            String wasInit = fn.nextTemp("rinit");
            String closeTryLbl = fn.nextLabel("rclose.try." + i);
            String nextResLbl = fn.nextLabel("rclose.next." + i);

            fn.emit(wasInit + " = load i1, ptr " + slot.initFlagPtr());
            fn.emitTerminator("br i1 " + wasInit + ", label %" + closeTryLbl + ", label %" + nextResLbl);

            fn.startBlock(closeTryLbl);
            String cFrame = fn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "rclose.frame");
            String doCloseLbl = fn.nextLabel("rclose.call." + i);
            String caughtCloseLbl = fn.nextLabel("rclose.err." + i);

            fn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + cFrame + ")");
            String csj = fn.nextTemp("rcsj");
            runtime.emitSetjmpCall(csj, cFrame, fn);
            String cisEx = fn.nextTemp("rcsj.ex");
            fn.emit(cisEx + " = icmp ne i32 " + csj + ", 0");
            fn.emitTerminator("br i1 " + cisEx + ", label %" + caughtCloseLbl + ", label %" + doCloseLbl);

            fn.startBlock(doCloseLbl);
            emitInvokeCloseOnResource(slot, fn);
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + cFrame + ")");
            fn.emitTerminator("br label %" + nextResLbl);

            fn.startBlock(caughtCloseLbl);
            String newCloseEx = fn.nextTemp("rclose.ex");
            fn.emit(newCloseEx + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
            fn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
            String prevEx = fn.nextTemp("rclose.prev");
            fn.emit(prevEx + " = load ptr, ptr " + closeExSlot);
            String prevNull = fn.nextTemp("rclose.pnull");
            String storeFirstLbl = fn.nextLabel("rclose.first." + i);
            String addSupLbl = fn.nextLabel("rclose.sup." + i);
            fn.emit(prevNull + " = icmp eq ptr " + prevEx + ", null");
            fn.emitTerminator("br i1 " + prevNull + ", label %" + storeFirstLbl + ", label %" + addSupLbl);

            fn.startBlock(storeFirstLbl);
            fn.emit("store ptr " + newCloseEx + ", ptr " + closeExSlot);
            fn.emitTerminator("br label %" + nextResLbl);

            fn.startBlock(addSupLbl);
            cg.emitClassMethodCall(
                    BuiltinTypes.THROWABLE,
                    BuiltinTypes.THROWABLE_ADD_SUPPRESSED,
                    prevEx,
                    List.of(new LlvmValue("ptr", newCloseEx, BuiltinTypes.THROWABLE)),
                    null,
                    fn
            );
            cg.arcGen.emitReleaseValue(newCloseEx, BuiltinTypes.THROWABLE, false, fn);
            fn.emitTerminator("br label %" + nextResLbl);

            fn.startBlock(nextResLbl);
        }

        // On normal/abrupt-exit close path, if any close() threw, throw the first close exception now
        if (primaryExSlot == null) {
            String finalCloseEx = fn.nextTemp("rclose.fin");
            String hasCloseEx = fn.nextTemp("rclose.hasex");
            String throwCloseLbl = fn.nextLabel("rclose.throw");
            String okCloseLbl = fn.nextLabel("rclose.ok");
            fn.emit(finalCloseEx + " = load ptr, ptr " + closeExSlot);
            fn.emit(hasCloseEx + " = icmp ne ptr " + finalCloseEx + ", null");
            fn.emitTerminator("br i1 " + hasCloseEx + ", label %" + throwCloseLbl + ", label %" + okCloseLbl);

            fn.startBlock(throwCloseLbl);
            fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + finalCloseEx + ")");
            fn.emitTerminator("unreachable");

            fn.startBlock(okCloseLbl);
        }
    }

    private void emitInvokeCloseOnResource(ResourceSlot slot, FunctionBuilder fn) {
        SemanticType resType = slot.symbol().type();

        if (resType instanceof CompositeSemanticType comp) {
            FunctionSymbol closeSym = comp.findExactInstanceMethod("close", List.of())
                    .orElse(BuiltinTypes.CLOSEABLE_CLOSE);
            if (comp.isClass()) {
                LlvmValue obj = cg.loadSlot(slot.valueSlotPtr(), comp, "res", fn);
                String isNull = fn.nextTemp("r.null");
                String callLbl = fn.nextLabel("r.call");
                String doneLbl = fn.nextLabel("r.done");
                fn.emit(isNull + " = icmp eq ptr " + obj.operand() + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);
                fn.startBlock(callLbl);
                cg.emitClassMethodCall(comp, closeSym, obj.operand(), List.of(), null, fn);
                fn.emitTerminator("br label %" + doneLbl);
                fn.startBlock(doneLbl);
                return;
            }
            if (comp.isInterface()) {
                LlvmValue ifaceVal = cg.loadSlot(slot.valueSlotPtr(), comp, "res", fn);
                String isNull = cg.emitIsNull(ifaceVal, fn);
                String callLbl = fn.nextLabel("r.call");
                String doneLbl = fn.nextLabel("r.done");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);
                fn.startBlock(callLbl);
                cg.emitInterfaceMethodCall(comp, closeSym, ifaceVal, List.of(), null, fn);
                fn.emitTerminator("br label %" + doneLbl);
                fn.startBlock(doneLbl);
                return;
            }
            // Value type (struct/union/enum) on stack
            cg.emitValueMethodCall(comp, closeSym, slot.valueSlotPtr(), List.of(), null, fn);
            return;
        }

        // Pointer T* or managed ref T^ to Closeable composite
        SemanticType innerType = switch (resType) {
            case PointerSemanticType(SemanticType p) -> p;
            case ManagedRefSemanticType(SemanticType t) -> t;
            default -> throw new IllegalStateException("Unexpected Closeable resource type: " + resType.displayName());
        };
        CompositeSemanticType comp = (CompositeSemanticType) innerType;
        FunctionSymbol closeSym = comp.findExactInstanceMethod("close", List.of())
                .orElse(BuiltinTypes.CLOSEABLE_CLOSE);

        String ptrVal = cg.loadPtr(slot.valueSlotPtr(), fn);
        String isNull = fn.nextTemp("rp.null");
        String callLbl = fn.nextLabel("rp.call");
        String doneLbl = fn.nextLabel("rp.done");
        fn.emit(isNull + " = icmp eq ptr " + ptrVal + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);

        fn.startBlock(callLbl);
        if (comp.isClass()) {
            String innerObj = cg.loadPtr(ptrVal, fn);
            String innerNull = fn.nextTemp("ri.null");
            String innerCallLbl = fn.nextLabel("ri.call");
            fn.emit(innerNull + " = icmp eq ptr " + innerObj + ", null");
            fn.emitTerminator("br i1 " + innerNull + ", label %" + doneLbl + ", label %" + innerCallLbl);
            fn.startBlock(innerCallLbl);
            cg.emitClassMethodCall(comp, closeSym, innerObj, List.of(), null, fn);
            fn.emitTerminator("br label %" + doneLbl);
        } else if (comp.isInterface()) {
            LlvmValue ifaceVal = cg.loadSlot(ptrVal, comp, "ri", fn);
            String innerNull = cg.emitIsNull(ifaceVal, fn);
            String innerCallLbl = fn.nextLabel("ri.call");
            fn.emitTerminator("br i1 " + innerNull + ", label %" + doneLbl + ", label %" + innerCallLbl);
            fn.startBlock(innerCallLbl);
            cg.emitInterfaceMethodCall(comp, closeSym, ifaceVal, List.of(), null, fn);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            cg.emitValueMethodCall(comp, closeSym, ptrVal, List.of(), null, fn);
            fn.emitTerminator("br label %" + doneLbl);
        }

        fn.startBlock(doneLbl);
    }

    // ==================== Cleanup Unwinding for return / break / continue / yield ====================

    void unwindCleanupsTo(int targetDepth, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        List<CodegenContext.CleanupScope> popped = new ArrayList<>();
        try {
            while (ctx.cleanupDepth() > targetDepth && !fn.isTerminated()) {
                CodegenContext.CleanupScope scope = ctx.popCleanup();
                popped.add(scope);
                switch (scope) {
                    case CodegenContext.ExFramePop(String framePtr) -> {
                        runtime.requireExceptionRuntime();
                        fn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + framePtr + ")");
                    }
                    case CodegenContext.ResourceCleanup(List<ResourceSlot> slots) ->
                            emitCloseResourcesReverse(slots, null, ctx);
                    case CodegenContext.FinallyCleanup(BlockStatement finallyBlock) ->
                            cg.arcGen.runInBlockScope(ctx, () -> cg.emitStatementList(finallyBlock.statements(), ctx));
                    case CodegenContext.ArcScopeCleanup(String savedArcTop) ->
                            cg.arcGen.emitArcUnwindTo(savedArcTop, fn);
                }
            }
        } finally {
            for (int i = popped.size() - 1; i >= 0; i--) {
                ctx.pushCleanup(popped.get(i));
            }
        }
    }

    // ==================== AST Try-Statement Scanner (for optnone safety under -O2) ====================

    static boolean containsTryStatement(Statement stmt) {
        if (stmt == null) {
            return false;
        }
        return switch (stmt) {
            case TryStatement _ -> true;
            case BlockStatement b -> b.statements().stream().anyMatch(LlvmExceptionCodegen::containsTryStatement);
            case SafetyBlockStatement sb -> containsTryStatement(sb.body());
            case SynchronizedStatement ss -> containsTryExpression(ss.lockExpression()) || containsTryStatement(ss.body());
            case DeferStatement _ -> false;
            case IfStatement i -> containsTryExpression(i.condition())
                    || containsTryStatement(i.thenBranch())
                    || containsTryStatement(i.elseBranch());
            case WhileStatement w -> containsTryExpression(w.condition())
                    || containsTryStatement(w.body())
                    || containsTryStatement(w.elseBody());
            case DoWhileStatement d -> containsTryStatement(d.body())
                    || containsTryExpression(d.condition());
            case ForStatement f -> containsTryStatement(f.initializer())
                    || containsTryExpression(f.condition())
                    || f.updates().stream().anyMatch(LlvmExceptionCodegen::containsTryExpression)
                    || containsTryStatement(f.body());
            case SwitchStatement s -> containsTryExpression(s.condition())
                    || s.cases().stream().anyMatch(c ->
                    c.expressions().stream().anyMatch(LlvmExceptionCodegen::containsTryExpression)
                            || c.statements().stream().anyMatch(LlvmExceptionCodegen::containsTryStatement));
            case LabeledStatement l -> containsTryStatement(l.statement());
            case ExpressionStatement e -> containsTryExpression(e.expression());
            case ReturnStatement r -> containsTryExpression(r.value());
            case ThrowStatement t -> containsTryExpression(t.expression());
            case YieldStatement y -> containsTryExpression(y.expression());
            case VariableDeclarationStatement v -> v.declarators().stream()
                    .anyMatch(d -> containsTryExpression(d.initializer()));
            default -> false;
        };
    }

    static boolean containsTryExpression(Expression expr) {
        if (expr == null) {
            return false;
        }
        return switch (expr) {
            case BlockExpression b -> b.statements().stream().anyMatch(LlvmExceptionCodegen::containsTryStatement);
            case SafetyBlockExpression sb -> sb.statements().stream().anyMatch(LlvmExceptionCodegen::containsTryStatement);
            case SwapExpression sw -> containsTryExpression(sw.executor());
            case AsmExpression asm -> asm.bindings().stream().anyMatch(b -> containsTryExpression(b.expression()));
            case TypeOfExpression to -> containsTryExpression(to.targetExpression());
            case UnaryExpression u -> containsTryExpression(u.operand());
            case BinaryExpression b -> containsTryExpression(b.left()) || containsTryExpression(b.right());
            case AssignmentExpression a -> containsTryExpression(a.target()) || containsTryExpression(a.value());
            case TernaryExpression t -> containsTryExpression(t.condition())
                    || containsTryExpression(t.thenBranch()) || containsTryExpression(t.elseBranch());
            case MemberAccessExpression m -> containsTryExpression(m.object());
            case CallExpression c -> containsTryExpression(c.callee())
                    || c.arguments().stream().anyMatch(LlvmExceptionCodegen::containsTryExpression);
            case IndexExpression i -> containsTryExpression(i.target()) || containsTryExpression(i.index());
            case SliceExpression s -> containsTryExpression(s.target())
                    || containsTryExpression(s.start()) || containsTryExpression(s.end());
            case NullAssertionExpression n -> containsTryExpression(n.expression());
            case PipelineExpression p -> containsTryExpression(p.left()) || containsTryExpression(p.right());
            case CastExpression c -> containsTryExpression(c.expression());
            case TypeCheckExpression tc -> containsTryExpression(tc.expression());
            case AsBindingExpression ab -> containsTryExpression(ab.expression());
            case HasCheckExpression hc -> containsTryExpression(hc.expression());
            case NewObjectExpression no -> no.arguments().stream().anyMatch(LlvmExceptionCodegen::containsTryExpression);
            case NewBraceExpression nb -> containsTryExpression(nb.initializer());
            case NewValueExpression nv -> containsTryExpression(nv.value());
            case NewArrayExpression na -> containsTryExpression(na.size());
            case StackArrayAllocationExpression sa -> containsTryExpression(sa.size());
            case StringInterpolationExpression si -> si.expressions().stream().anyMatch(LlvmExceptionCodegen::containsTryExpression);
            case InitializerExpression init -> init.fields().stream().anyMatch(f -> containsTryExpression(f.value()));
            case DummyLiteralExpression dl -> dl.fields().stream().anyMatch(f -> containsTryExpression(f.value()));
            default -> false;
        };
    }
}