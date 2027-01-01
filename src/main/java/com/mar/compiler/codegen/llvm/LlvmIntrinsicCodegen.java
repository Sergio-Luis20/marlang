package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.concrete.expression.CallExpression;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.IntrinsicRegistry;
import com.mar.compiler.semantic.model.IntrinsicRegistry.VectorShape;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.ArrayList;
import java.util.List;

/**
 * Lowers compiler-recognized {@code @Intrinsic("...")} calls directly into
 * native LLVM IR instructions and LLVM vector/bitwise intrinsics.
 */
final class LlvmIntrinsicCodegen {

    private final LlvmCodeGenerator cg;

    LlvmIntrinsicCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
    }

    LlvmValue emitIntrinsicCall(FunctionSymbol target, List<LlvmValue> rawArgs, CallExpression callNode, FunctionBuilder fn) {
        String name = target.intrinsicName();
        FunctionSemanticType sig = target.signature();
        List<SemanticType> paramTypes = sig.parameterTypes();
        List<LlvmValue> args = new ArrayList<>(rawArgs.size());
        for (int i = 0; i < rawArgs.size(); i++) {
            args.add(cg.opGen.convertValue(rawArgs.get(i), paramTypes.get(i), fn));
        }
        SemanticType retType = QualifiedSemanticType.unwrap(sig.returnType());

        return switch (name) {
            case "mar.is_unsafe" -> {
                boolean unsafeCtx = callNode != null
                        ? cg.model.getIsUnsafeCall(callNode).orElse(cg.isCurrentlyUnsafe())
                        : cg.isCurrentlyUnsafe();
                yield new LlvmValue("i1", unsafeCtx ? "true" : "false", PrimitiveType.BOOLEAN);
            }
            case "mar.embed_bytes" -> emitEmbedBytes(callNode, retType, fn);
            case "mar.embed_string" -> emitEmbedString(callNode, fn);
            case "mar.embed_dir" -> emitEmbedDir(callNode, retType, fn);
            case "mar.embed_fs" -> emitEmbedFs(callNode, retType, fn);
            case "llvm.bswap" -> emitUnaryBitIntrinsic("llvm.bswap", args.getFirst(), (PrimitiveType) retType, false, fn);
            case "llvm.bitreverse" -> emitUnaryBitIntrinsic("llvm.bitreverse", args.getFirst(), (PrimitiveType) retType, false, fn);
            case "llvm.ctpop" -> emitUnaryBitIntrinsic("llvm.ctpop", args.getFirst(), (PrimitiveType) retType, false, fn);
            case "llvm.ctlz" -> emitUnaryBitIntrinsic("llvm.ctlz", args.getFirst(), (PrimitiveType) retType, true, fn);
            case "llvm.cttz" -> emitUnaryBitIntrinsic("llvm.cttz", args.getFirst(), (PrimitiveType) retType, true, fn);
            case "llvm.fshl", "llvm.fshr" -> emitFunnelShift(name, args.get(0), args.get(1), args.get(2), (PrimitiveType) retType, fn);

            case "simd.load" -> emitSimdLoad(args.getFirst(), requireShape(retType, name), fn);
            case "simd.store" -> emitSimdStore(args.get(0), args.get(1), requireShape(paramTypes.get(1), name), fn);
            case "simd.splat" -> emitSimdSplat(args.getFirst(), requireShape(retType, name), fn);
            case "simd.add", "simd.sub", "simd.mul", "simd.div",
                 "simd.and", "simd.or", "simd.xor" ->
                    emitSimdBinaryInst(name, args.get(0), args.get(1), requireShape(retType, name), fn);
            case "simd.min", "simd.max", "simd.add_sat", "simd.sub_sat" ->
                    emitSimdBinaryIntrinsic(name, args.get(0), args.get(1), requireShape(retType, name), fn);
            case "simd.neg" -> emitSimdNeg(args.getFirst(), requireShape(retType, name), fn);
            case "simd.abs" -> emitSimdAbs(args.getFirst(), requireShape(retType, name), fn);
            case "simd.not" -> emitSimdNot(args.getFirst(), requireShape(retType, name), fn);
            case "simd.sqrt" -> emitSimdSqrt(args.getFirst(), requireShape(retType, name), fn);
            case "simd.fma" -> emitSimdFma(args.get(0), args.get(1), args.get(2), requireShape(retType, name), fn);
            case "simd.shl", "simd.shr" -> emitSimdShift(name, args.get(0), args.get(1), requireShape(retType, name), true, fn);
            case "simd.shl_unchecked", "simd.shr_unchecked" -> emitSimdShift(name, args.get(0), args.get(1), requireShape(retType, name), false, fn);
            case "simd.cmpeq_mask", "simd.cmpne_mask", "simd.cmplt_mask",
                 "simd.cmple_mask", "simd.cmpgt_mask", "simd.cmpge_mask" ->
                    emitSimdCompareMask(name, args.get(0), args.get(1), requireShape(paramTypes.getFirst(), name), fn);
            case "simd.select_mask" ->
                    emitSimdSelectMask(args.get(0), args.get(1), args.get(2), requireShape(retType, name), fn);
            case "simd.reduce_add", "simd.reduce_min", "simd.reduce_max",
                 "simd.reduce_and", "simd.reduce_or", "simd.reduce_xor" ->
                    emitSimdReduce(name, args.getFirst(), requireShape(paramTypes.getFirst(), name), fn);
            case "simd.reverse" -> emitSimdReverse(args.getFirst(), requireShape(retType, name), fn);
            default -> throw new IllegalStateException("Unhandled intrinsic: " + name);
        };
    }

    // ==================== Bitwise LLVM Intrinsics ====================

    private LlvmValue emitUnaryBitIntrinsic(
            String baseName,
            LlvmValue arg,
            PrimitiveType retType,
            boolean withZeroPoisonFalse,
            FunctionBuilder fn
    ) {
        PrimitiveType argPt = (PrimitiveType) QualifiedSemanticType.unwrap(arg.semanticType());
        String ty = LlvmTypeMapper.map(argPt);
        String intrSym = baseName + "." + ty;
        if (withZeroPoisonFalse) {
            cg.module.declareExtern(intrSym, "declare " + ty + " @" + intrSym + "(" + ty + ", i1 immarg)");
        } else {
            cg.module.declareExtern(intrSym, "declare " + ty + " @" + intrSym + "(" + ty + ")");
        }
        String raw = fn.nextTemp("intr");
        if (withZeroPoisonFalse) {
            fn.emit(raw + " = call " + ty + " @" + intrSym + "(" + ty + " " + arg.operand() + ", i1 false)");
        } else {
            fn.emit(raw + " = call " + ty + " @" + intrSym + "(" + ty + " " + arg.operand() + ")");
        }
        return adaptIntResult(raw, argPt, retType, fn);
    }

    private LlvmValue emitFunnelShift(
            String baseName,
            LlvmValue a,
            LlvmValue b,
            LlvmValue shift,
            PrimitiveType retType,
            FunctionBuilder fn
    ) {
        String ty = LlvmTypeMapper.map(retType);
        String intrSym = baseName + "." + ty;
        cg.module.declareExtern(intrSym, "declare " + ty + " @" + intrSym + "(" + ty + ", " + ty + ", " + ty + ")");
        String res = fn.nextTemp("fsh");
        fn.emit(res + " = call " + ty + " @" + intrSym + "("
                + ty + " " + a.operand() + ", "
                + ty + " " + b.operand() + ", "
                + ty + " " + shift.operand() + ")");
        return new LlvmValue(ty, res, retType);
    }

    private LlvmValue adaptIntResult(String rawOperand, PrimitiveType srcPt, PrimitiveType retPt, FunctionBuilder fn) {
        String srcTy = LlvmTypeMapper.map(srcPt);
        String dstTy = LlvmTypeMapper.map(retPt);
        int srcBits = LlvmTypeMapper.intBitWidth(srcPt);
        int dstBits = LlvmTypeMapper.intBitWidth(retPt);
        if (srcBits == dstBits) {
            return new LlvmValue(dstTy, rawOperand, retPt);
        }
        String conv = fn.nextTemp("intr.conv");
        if (srcBits < dstBits) {
            fn.emit(conv + " = zext " + srcTy + " " + rawOperand + " to " + dstTy);
        } else {
            fn.emit(conv + " = trunc " + srcTy + " " + rawOperand + " to " + dstTy);
        }
        return new LlvmValue(dstTy, conv, retPt);
    }

    // ==================== SIMD Vector Bridge Helpers ====================

    private VectorShape requireShape(SemanticType type, String intrinsicName) {
        return IntrinsicRegistry.extractVectorShape(type).orElseThrow(
                () -> new IllegalStateException("Expected SIMD vector struct for '" + intrinsicName + "', got " + type)
        );
    }

    private String structToVec(LlvmValue structVal, VectorShape shape, FunctionBuilder fn) {
        String vecTy = shape.llvmVectorType();
        String slot = fn.emitEntryAlloca(vecTy, "simd.in");
        fn.emit("store " + structVal.typed() + ", ptr " + slot + ", align 1");
        String vec = fn.nextTemp("simd.v");
        fn.emit(vec + " = load " + vecTy + ", ptr " + slot);
        return vec;
    }

    private LlvmValue vecToStruct(String vecOperand, VectorShape shape, FunctionBuilder fn) {
        cg.ensureTypeDefinitionsFor(shape.structType());
        String vecTy = shape.llvmVectorType();
        String structTy = LlvmTypeMapper.map(shape.structType());
        String slot = fn.emitEntryAlloca(vecTy, "simd.out");
        fn.emit("store " + vecTy + " " + vecOperand + ", ptr " + slot);
        String res = fn.nextTemp("simd.s");
        fn.emit(res + " = load " + structTy + ", ptr " + slot + ", align 1");
        return new LlvmValue(structTy, res, shape.structType());
    }

    private String splatScalarToVec(String scalarTy, String scalarOperand, VectorShape shape, FunctionBuilder fn) {
        String vecTy = shape.llvmVectorType();
        String ins = fn.nextTemp("simd.ins");
        String vec = fn.nextTemp("simd.splat");
        fn.emit(ins + " = insertelement " + vecTy + " poison, " + scalarTy + " " + scalarOperand + ", i32 0");
        fn.emit(vec + " = shufflevector " + vecTy + " " + ins + ", " + vecTy + " poison, <" + shape.lanes() + " x i32> zeroinitializer");
        return vec;
    }

    private static String allOnesVectorConst(VectorShape shape) {
        String scalarTy = IntrinsicRegistry.llvmScalarType(shape.elementType());
        StringBuilder sb = new StringBuilder("<");
        for (int i = 0; i < shape.lanes(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(scalarTy).append(" -1");
        }
        sb.append(">");
        return sb.toString();
    }

    // ==================== SIMD Operations ====================

    private LlvmValue emitSimdLoad(LlvmValue ptrArg, VectorShape shape, FunctionBuilder fn) {
        String vecTy = shape.llvmVectorType();
        String vec = fn.nextTemp("simd.ld");
        fn.emit(vec + " = load " + vecTy + ", ptr " + ptrArg.operand() + ", align 1");
        return vecToStruct(vec, shape, fn);
    }

    private LlvmValue emitSimdStore(LlvmValue ptrArg, LlvmValue vecStructArg, VectorShape shape, FunctionBuilder fn) {
        String vecTy = shape.llvmVectorType();
        String vec = structToVec(vecStructArg, shape, fn);
        fn.emit("store " + vecTy + " " + vec + ", ptr " + ptrArg.operand() + ", align 1");
        return LlvmValue.VOID;
    }

    private LlvmValue emitSimdSplat(LlvmValue scalarArg, VectorShape shape, FunctionBuilder fn) {
        String vec = splatScalarToVec(scalarArg.llvmType(), scalarArg.operand(), shape, fn);
        return vecToStruct(vec, shape, fn);
    }

    private LlvmValue emitSimdBinaryInst(String name, LlvmValue a, LlvmValue b, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vb = structToVec(b, shape, fn);
        String vecTy = shape.llvmVectorType();
        boolean isFloat = shape.elementType().isFloating();
        boolean isSigned = shape.elementType().isSignedInteger();
        String inst = switch (name) {
            case "simd.add" -> isFloat ? "fadd" : "add";
            case "simd.sub" -> isFloat ? "fsub" : "sub";
            case "simd.mul" -> isFloat ? "fmul" : "mul";
            case "simd.div" -> isFloat ? "fdiv" : (isSigned ? "sdiv" : "udiv");
            case "simd.and" -> "and";
            case "simd.or" -> "or";
            case "simd.xor" -> "xor";
            default -> throw new IllegalStateException(name);
        };
        String res = fn.nextTemp("simd.bin");
        fn.emit(res + " = " + inst + " " + vecTy + " " + va + ", " + vb);
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdBinaryIntrinsic(String name, LlvmValue a, LlvmValue b, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vb = structToVec(b, shape, fn);
        String vecTy = shape.llvmVectorType();
        boolean isFloat = shape.elementType().isFloating();
        boolean isSigned = shape.elementType().isSignedInteger();
        String llvmBase = switch (name) {
            case "simd.min" -> isFloat ? "llvm.minnum" : (isSigned ? "llvm.smin" : "llvm.umin");
            case "simd.max" -> isFloat ? "llvm.maxnum" : (isSigned ? "llvm.smax" : "llvm.umax");
            case "simd.add_sat" -> isSigned ? "llvm.sadd.sat" : "llvm.uadd.sat";
            case "simd.sub_sat" -> isSigned ? "llvm.ssub.sat" : "llvm.usub.sat";
            default -> throw new IllegalStateException(name);
        };
        String intrSym = llvmBase + "." + shape.llvmIntrinsicTypeSuffix();
        cg.module.declareExtern(intrSym, "declare " + vecTy + " @" + intrSym + "(" + vecTy + ", " + vecTy + ")");
        String res = fn.nextTemp("simd.bi");
        fn.emit(res + " = call " + vecTy + " @" + intrSym + "(" + vecTy + " " + va + ", " + vecTy + " " + vb + ")");
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdNeg(LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        String res = fn.nextTemp("simd.neg");
        if (shape.elementType().isFloating()) {
            fn.emit(res + " = fneg " + vecTy + " " + va);
        } else {
            fn.emit(res + " = sub " + vecTy + " zeroinitializer, " + va);
        }
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdAbs(LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        String res = fn.nextTemp("simd.abs");
        if (shape.elementType().isFloating()) {
            String intrSym = "llvm.fabs." + shape.llvmIntrinsicTypeSuffix();
            cg.module.declareExtern(intrSym, "declare " + vecTy + " @" + intrSym + "(" + vecTy + ")");
            fn.emit(res + " = call " + vecTy + " @" + intrSym + "(" + vecTy + " " + va + ")");
        } else {
            String intrSym = "llvm.abs." + shape.llvmIntrinsicTypeSuffix();
            cg.module.declareExtern(intrSym, "declare " + vecTy + " @" + intrSym + "(" + vecTy + ", i1 immarg)");
            fn.emit(res + " = call " + vecTy + " @" + intrSym + "(" + vecTy + " " + va + ", i1 false)");
        }
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdNot(LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        String res = fn.nextTemp("simd.not");
        fn.emit(res + " = xor " + vecTy + " " + va + ", " + allOnesVectorConst(shape));
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdSqrt(LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        String intrSym = "llvm.sqrt." + shape.llvmIntrinsicTypeSuffix();
        cg.module.declareExtern(intrSym, "declare " + vecTy + " @" + intrSym + "(" + vecTy + ")");
        String res = fn.nextTemp("simd.sqrt");
        fn.emit(res + " = call " + vecTy + " @" + intrSym + "(" + vecTy + " " + va + ")");
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdFma(LlvmValue a, LlvmValue b, LlvmValue c, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vb = structToVec(b, shape, fn);
        String vc = structToVec(c, shape, fn);
        String vecTy = shape.llvmVectorType();
        String intrSym = "llvm.fma." + shape.llvmIntrinsicTypeSuffix();
        cg.module.declareExtern(intrSym, "declare " + vecTy + " @" + intrSym + "(" + vecTy + ", " + vecTy + ", " + vecTy + ")");
        String res = fn.nextTemp("simd.fma");
        fn.emit(res + " = call " + vecTy + " @" + intrSym + "("
                + vecTy + " " + va + ", " + vecTy + " " + vb + ", " + vecTy + " " + vc + ")");
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdShift(
            String name,
            LlvmValue a,
            LlvmValue shiftArg,
            VectorShape shape,
            boolean maskShift,
            FunctionBuilder fn
    ) {
        String va = structToVec(a, shape, fn);
        int elemBits = shape.elementBits();
        String elemTy = IntrinsicRegistry.llvmScalarType(shape.elementType());
        String shiftVal;
        if (maskShift) {
            shiftVal = fn.nextTemp("simd.shmask");
            fn.emit(shiftVal + " = and i32 " + shiftArg.operand() + ", " + (elemBits - 1));
        } else {
            shiftVal = shiftArg.operand();
        }
        String shElem;
        if (elemBits < 32) {
            shElem = fn.nextTemp("simd.shtrunc");
            fn.emit(shElem + " = trunc i32 " + shiftVal + " to " + elemTy);
        } else if (elemBits > 32) {
            shElem = fn.nextTemp("simd.shzext");
            fn.emit(shElem + " = zext i32 " + shiftVal + " to " + elemTy);
        } else {
            shElem = shiftVal;
        }
        String shVec = splatScalarToVec(elemTy, shElem, shape, fn);
        boolean isLeft = "simd.shl".equals(name) || "simd.shl_unchecked".equals(name);
        String inst = isLeft ? "shl" : (shape.elementType().isSignedInteger() ? "ashr" : "lshr");
        String res = fn.nextTemp("simd.sh");
        fn.emit(res + " = " + inst + " " + shape.llvmVectorType() + " " + va + ", " + shVec);
        return vecToStruct(res, shape, fn);
    }

    private LlvmValue emitSimdCompareMask(String name, LlvmValue a, LlvmValue b, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vb = structToVec(b, shape, fn);
        String vecTy = shape.llvmVectorType();
        boolean isFloat = shape.elementType().isFloating();
        boolean isSigned = shape.elementType().isSignedInteger();
        String cmpOp = isFloat ? "fcmp" : "icmp";
        String pred = switch (name) {
            case "simd.cmpeq_mask" -> isFloat ? "oeq" : "eq";
            case "simd.cmpne_mask" -> isFloat ? "une" : "ne";
            case "simd.cmplt_mask" -> isFloat ? "olt" : (isSigned ? "slt" : "ult");
            case "simd.cmple_mask" -> isFloat ? "ole" : (isSigned ? "sle" : "ule");
            case "simd.cmpgt_mask" -> isFloat ? "ogt" : (isSigned ? "sgt" : "ugt");
            case "simd.cmpge_mask" -> isFloat ? "oge" : (isSigned ? "sge" : "uge");
            default -> throw new IllegalStateException(name);
        };
        int lanes = shape.lanes();
        String cmp = fn.nextTemp("simd.cmp");
        fn.emit(cmp + " = " + cmpOp + " " + pred + " " + vecTy + " " + va + ", " + vb);
        String bits = fn.nextTemp("simd.bits");
        fn.emit(bits + " = bitcast <" + lanes + " x i1> " + cmp + " to i" + lanes);
        if (lanes < 32) {
            String ext = fn.nextTemp("simd.mask");
            fn.emit(ext + " = zext i" + lanes + " " + bits + " to i32");
            return new LlvmValue("i32", ext, PrimitiveType.UINT);
        }
        return new LlvmValue("i32", bits, PrimitiveType.UINT);
    }

    private LlvmValue emitSimdSelectMask(LlvmValue maskArg, LlvmValue whenTrue, LlvmValue whenFalse, VectorShape shape, FunctionBuilder fn) {
        int lanes = shape.lanes();
        String mBits = maskArg.operand();
        if (lanes < 32) {
            mBits = fn.nextTemp("simd.mtrunc");
            fn.emit(mBits + " = trunc i32 " + maskArg.operand() + " to i" + lanes);
        }
        String mVec = fn.nextTemp("simd.mvec");
        fn.emit(mVec + " = bitcast i" + lanes + " " + mBits + " to <" + lanes + " x i1>");
        String vt = structToVec(whenTrue, shape, fn);
        String vf = structToVec(whenFalse, shape, fn);
        String vecTy = shape.llvmVectorType();
        String sel = fn.nextTemp("simd.sel");
        fn.emit(sel + " = select <" + lanes + " x i1> " + mVec + ", " + vecTy + " " + vt + ", " + vecTy + " " + vf);
        return vecToStruct(sel, shape, fn);
    }

    private LlvmValue emitSimdReduce(String name, LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        PrimitiveType et = shape.elementType();
        String elemTy = IntrinsicRegistry.llvmScalarType(et);
        boolean isFloat = et.isFloating();
        boolean isSigned = et.isSignedInteger();

        if ("simd.reduce_add".equals(name) && isFloat) {
            String intrSym = "llvm.vector.reduce.fadd." + shape.llvmIntrinsicTypeSuffix();
            cg.module.declareExtern(intrSym, "declare " + elemTy + " @" + intrSym + "(" + elemTy + ", " + vecTy + ")");
            String res = fn.nextTemp("simd.red");
            fn.emit(res + " = call " + elemTy + " @" + intrSym + "(" + elemTy + " -0.0, " + vecTy + " " + va + ")");
            return new LlvmValue(elemTy, res, et);
        }

        String llvmBase = switch (name) {
            case "simd.reduce_add" -> "llvm.vector.reduce.add";
            case "simd.reduce_min" -> isFloat ? "llvm.vector.reduce.fmin" : (isSigned ? "llvm.vector.reduce.smin" : "llvm.vector.reduce.umin");
            case "simd.reduce_max" -> isFloat ? "llvm.vector.reduce.fmax" : (isSigned ? "llvm.vector.reduce.smax" : "llvm.vector.reduce.umax");
            case "simd.reduce_and" -> "llvm.vector.reduce.and";
            case "simd.reduce_or" -> "llvm.vector.reduce.or";
            case "simd.reduce_xor" -> "llvm.vector.reduce.xor";
            default -> throw new IllegalStateException(name);
        };
        String intrSym = llvmBase + "." + shape.llvmIntrinsicTypeSuffix();
        cg.module.declareExtern(intrSym, "declare " + elemTy + " @" + intrSym + "(" + vecTy + ")");
        String res = fn.nextTemp("simd.red");
        fn.emit(res + " = call " + elemTy + " @" + intrSym + "(" + vecTy + " " + va + ")");
        return new LlvmValue(elemTy, res, et);
    }

    private LlvmValue emitSimdReverse(LlvmValue a, VectorShape shape, FunctionBuilder fn) {
        String va = structToVec(a, shape, fn);
        String vecTy = shape.llvmVectorType();
        int lanes = shape.lanes();
        StringBuilder mask = new StringBuilder("<");
        for (int i = 0; i < lanes; i++) {
            if (i > 0) mask.append(", ");
            mask.append("i32 ").append(lanes - 1 - i);
        }
        mask.append(">");
        String res = fn.nextTemp("simd.rev");
        fn.emit(res + " = shufflevector " + vecTy + " " + va + ", " + vecTy + " poison, <" + lanes + " x i32> " + mask);
        return vecToStruct(res, shape, fn);
    }

    // ==================== Compile-Time Resource Embedding Intrinsics ====================

    private SemanticModel.EmbeddedAsset requireEmbeddedAsset(CallExpression callNode, String name) {
        if (callNode == null) {
            throw new IllegalStateException("Missing CallExpression for intrinsic '" + name + "'.");
        }
        return cg.model.getEmbeddedAsset(callNode).orElseThrow(
                () -> new IllegalStateException("Embedded asset was not resolved during semantic analysis for '" + name + "'.")
        );
    }

    /** Formats a constant LLVM initializer for {@code embed_bytes}, {@code embed_string}, or {@code embed_dir}. */
    String tryFormatStaticConstEmbed(CallExpression callNode, FunctionSymbol target, SemanticType expectedType) {
        if (callNode == null || target == null || !target.isIntrinsic()) {
            return null;
        }
        String intr = target.intrinsicName();
        SemanticType uTarget = QualifiedSemanticType.unwrap(expectedType);
        return switch (intr) {
            case "mar.embed_bytes" -> {
                if (!(uTarget instanceof SliceViewSemanticType)) yield null;
                SemanticModel.EmbeddedAsset asset = cg.model.getEmbeddedAsset(callNode).orElse(null);
                if (asset == null || asset.files().isEmpty()) yield null;
                IrModuleBuilder.BytesGlobal bg = cg.module.internRawBytes(asset.files().getFirst().bytes());
                yield "{ ptr " + bg.globalName() + ", i64 " + bg.byteLength() + ", ptr null }";
            }
            case "mar.embed_string" -> {
                if (uTarget != StringSemanticType.INSTANCE) yield null;
                SemanticModel.EmbeddedAsset asset = cg.model.getEmbeddedAsset(callNode).orElse(null);
                if (asset == null || asset.files().isEmpty()) yield null;
                IrModuleBuilder.StringGlobal sg = cg.module.internBytesNullTerminated(asset.files().getFirst().bytes());
                yield "{ ptr " + sg.globalName() + ", i64 " + sg.utf8ByteLength() + " }";
            }
            case "mar.embed_dir" -> {
                if (!(uTarget instanceof SliceViewSemanticType)) yield null;
                SemanticModel.EmbeddedAsset asset = cg.model.getEmbeddedAsset(callNode).orElse(null);
                if (asset == null) yield null;
                String arrPtr = emitEmbeddedDirConstantArray(asset);
                yield "{ ptr " + arrPtr + ", i64 " + asset.files().size() + ", ptr null }";
            }
            default -> null;
        };
    }

    private String emitEmbeddedDirConstantArray(SemanticModel.EmbeddedAsset asset) {
        cg.ensureTypeDefinitionsFor(BuiltinTypes.EMBEDDED_ENTRY);
        String entryTy = BuiltinTypes.EMBEDDED_ENTRY.llvmTypeName();
        List<String> elems = new ArrayList<>(asset.files().size());
        for (SemanticModel.EmbeddedFileData f : asset.files()) {
            IrModuleBuilder.StringGlobal pathGlob = cg.module.internString(f.logicalPath());
            IrModuleBuilder.BytesGlobal dataGlob = cg.module.internRawBytes(f.bytes());
            String entryConst = "{ { ptr, i64 } { ptr " + pathGlob.globalName()
                    + ", i64 " + pathGlob.utf8ByteLength()
                    + " }, { ptr, i64, ptr } { ptr " + dataGlob.globalName()
                    + ", i64 " + dataGlob.byteLength()
                    + ", ptr null } }";
            elems.add(entryConst);
        }
        return cg.module.internEmbeddedEntryArray(entryTy, elems);
    }

    private LlvmValue emitEmbedBytes(CallExpression callNode, SemanticType retType, FunctionBuilder fn) {
        SemanticModel.EmbeddedAsset asset = requireEmbeddedAsset(callNode, "mar.embed_bytes");
        IrModuleBuilder.BytesGlobal bg = cg.module.internRawBytes(asset.files().getFirst().bytes());
        String packed = LlvmRuntimeEmitter.packSliceView(fn, bg.globalName(), Long.toString(bg.byteLength()), "null", "emb.b");
        return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, retType);
    }

    private LlvmValue emitEmbedString(CallExpression callNode, FunctionBuilder fn) {
        SemanticModel.EmbeddedAsset asset = requireEmbeddedAsset(callNode, "mar.embed_string");
        IrModuleBuilder.StringGlobal sg = cg.module.internBytesNullTerminated(asset.files().getFirst().bytes());
        return LlvmRuntimeEmitter.buildConstantStringValue(sg, fn);
    }

    private LlvmValue emitEmbedDir(CallExpression callNode, SemanticType retType, FunctionBuilder fn) {
        SemanticModel.EmbeddedAsset asset = requireEmbeddedAsset(callNode, "mar.embed_dir");
        String arrPtr = emitEmbeddedDirConstantArray(asset);
        String packed = LlvmRuntimeEmitter.packSliceView(fn, arrPtr, Long.toString(asset.files().size()), "null", "emb.d");
        return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, retType);
    }

    private LlvmValue emitEmbedFs(CallExpression callNode, SemanticType retType, FunctionBuilder fn) {
        SemanticModel.EmbeddedAsset asset = requireEmbeddedAsset(callNode, "mar.embed_fs");
        CompositeSemanticType cls = (CompositeSemanticType) retType;
        cg.ensureTypeDefinitionsFor(cls);
        cg.runtime.requireArcRuntime();

        SemanticType entriesSliceType = new SliceViewSemanticType(
                QualifiedSemanticType.withConst(BuiltinTypes.EMBEDDED_ENTRY)
        );
        String arrPtr = emitEmbeddedDirConstantArray(asset);
        String packedEntries = LlvmRuntimeEmitter.packSliceView(fn, arrPtr, Long.toString(asset.files().size()), "null", "emb.fs");
        LlvmValue entriesVal = new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packedEntries, entriesSliceType);

        FunctionSymbol ctor = cls.constructors().stream()
                .filter(c -> c.signature().parameterTypes().size() == 1
                        && QualifiedSemanticType.unwrap(c.signature().parameterTypes().getFirst()) instanceof SliceViewSemanticType)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Class '" + cls.name() + "' returned by mar.embed_fs must define constructor (Slice<const EmbeddedEntry>)."
                ));

        String dropOp = cg.arcGen.getDropFnOperand(cls);
        String ptr = fn.nextTemp("emb.fsobj");
        fn.emit(ptr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                + "(i64 " + cls.sizeBytes() + ", ptr " + dropOp + ")");
        cg.ooMeta.ensureVtableDeclared(cls);
        fn.emit("store ptr @" + NameMangler.mangleVtable(cls) + ", ptr " + ptr);
        LlvmValue objVal = cg.arcGen.trackOwnedTemp(new LlvmValue("ptr", ptr, cls), fn);
        cg.emitInstanceMethodCall(cls, ctor, ptr, List.of(entriesVal), null, fn);
        return objVal;
    }
}
