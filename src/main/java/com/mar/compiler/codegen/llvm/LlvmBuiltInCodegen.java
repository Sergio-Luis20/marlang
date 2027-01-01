package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;

/**
 * Emits LLVM IR for primitive static constants/methods, built-in slice/string/dummy members, {@code hashCode}, and {@code toString}.
 */
final class LlvmBuiltInCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmBuiltInCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    LlvmValue emitPrimitiveStaticConstant(PrimitiveStaticMember psm, FunctionBuilder fn) {
        PrimitiveType p = (PrimitiveType) psm.owner();
        String llvmType = LlvmTypeMapper.map(psm.type());
        return switch (psm.kind()) {
            case BITS -> new LlvmValue("i32", Long.toString(p.sizeBytes() * 8L), PrimitiveType.INT);
            case BYTES -> new LlvmValue("i64", Long.toString(p.sizeBytes()), PrimitiveType.ULONG);
            case MIN_VALUE -> {
                if (p.isInteger() || p.isChar()) {
                    yield new LlvmValue(llvmType, p.minValue().toString(), p);
                }
                yield new LlvmValue(llvmType, floatSpecialHex(p, PrimitiveStaticMember.Kind.MIN_VALUE), p);
            }
            case MAX_VALUE -> {
                if (p.isInteger() || p.isChar()) {
                    yield new LlvmValue(llvmType, p.maxValue().toString(), p);
                }
                yield new LlvmValue(llvmType, floatSpecialHex(p, PrimitiveStaticMember.Kind.MAX_VALUE), p);
            }
            case MIN_NORMAL, NAN, POS_INF, NEG_INF ->
                    new LlvmValue(llvmType, floatSpecialHex(p, psm.kind()), p);
            default -> throw new IllegalStateException("Unexpected primitive static constant: " + psm.kind());
        };
    }

    private static String floatSpecialHex(PrimitiveType p, PrimitiveStaticMember.Kind kind) {
        return switch (p) {
            case HALF -> switch (kind) {
                case MAX_VALUE -> "0xH7BFF";
                case MIN_VALUE -> "0xH0001";
                case MIN_NORMAL -> "0xH0400";
                case NAN -> "0xH7E00";
                case POS_INF -> "0xH7C00";
                case NEG_INF -> "0xHFC00";
                default -> throw new IllegalStateException();
            };
            case FLOAT -> switch (kind) {
                case MAX_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MAX_VALUE, PrimitiveType.FLOAT);
                case MIN_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MIN_VALUE, PrimitiveType.FLOAT);
                case MIN_NORMAL -> LlvmTypeMapper.formatFloatConstant(Float.MIN_NORMAL, PrimitiveType.FLOAT);
                case NAN -> "0x7FF8000000000000";
                case POS_INF -> "0x7FF0000000000000";
                case NEG_INF -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DOUBLE -> switch (kind) {
                case MAX_VALUE -> "0x7FEFFFFFFFFFFFFF";
                case MIN_VALUE -> "0x0000000000000001";
                case MIN_NORMAL -> "0x0010000000000000";
                case NAN -> "0x7FF8000000000000";
                case POS_INF -> "0x7FF0000000000000";
                case NEG_INF -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DECIMAL -> switch (kind) {
                case MAX_VALUE -> "0xLFFFFFFFFFFFFFFFF7FFEFFFFFFFFFFFF";
                case MIN_VALUE -> "0xL00000000000000010000000000000000";
                case MIN_NORMAL -> "0xL00000000000000000001000000000000";
                case NAN -> "0xL00000000000000007FFF800000000000";
                case POS_INF -> "0xL00000000000000007FFF000000000000";
                case NEG_INF -> "0xL0000000000000000FFFF000000000000";
                default -> throw new IllegalStateException();
            };
            default -> throw new IllegalArgumentException("Not a float type: " + p);
        };
    }

    LlvmValue emitPrimitiveStaticMethodCall(
            PrimitiveStaticMember psm,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        if (psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_BYTES) {
            runtime.requireStrFromBytes();
            String srcPtr;
            String lenOp;
            if (args.size() == 1) {
                LlvmValue sliceArg = args.getFirst();
                String srcLlvm = (sliceArg.semanticType() instanceof SliceViewSemanticType)
                        ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                        : LlvmTypeMapper.SLICE_LLVM_TYPE;
                srcPtr = fn.nextTemp("sfb.ptr");
                lenOp = fn.nextTemp("sfb.len");
                fn.emit(srcPtr + " = extractvalue " + srcLlvm + " " + sliceArg.operand() + ", 0");
                fn.emit(lenOp + " = extractvalue " + srcLlvm + " " + sliceArg.operand() + ", 1");
            } else {
                LlvmValue ptrArg = args.get(0);
                LlvmValue lenArg = cg.opGen.convertValue(args.get(1), PrimitiveType.ULONG, fn);
                srcPtr = (ptrArg.semanticType() == NullType.INSTANCE) ? "null" : ptrArg.operand();
                lenOp = lenArg.operand();
            }
            String res = fn.nextTemp("str.fb");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_FROM_BYTES_FN
                    + "(ptr " + srcPtr + ", i64 " + lenOp + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_C_STRING) {
            runtime.requireStrFromCString();
            LlvmValue ptrArg = args.getFirst();
            String cPtr = (ptrArg.semanticType() == NullType.INSTANCE) ? "null" : ptrArg.operand();
            String res = fn.nextTemp("str.fc");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_FROM_C_STRING_FN
                    + "(ptr " + cPtr + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        PrimitiveType p = (PrimitiveType) psm.owner();
        LlvmValue arg = args.getFirst();
        return switch (psm.kind()) {
            case IS_NAN -> {
                LlvmValue v = cg.opGen.convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isnan");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp ugt i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String res = fn.nextTemp("isnan");
                fn.emit(res + " = fcmp uno " + v.llvmType() + " " + v.operand() + ", " + v.operand());
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case IS_INFINITE -> {
                LlvmValue v = cg.opGen.convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isinf");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp eq i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String posInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.POS_INF);
                String negInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.NEG_INF);
                String eqP = fn.nextTemp("eqpinf");
                String eqN = fn.nextTemp("eqninf");
                String res = fn.nextTemp("isinf");
                fn.emit(eqP + " = fcmp oeq " + v.llvmType() + " " + v.operand() + ", " + posInf);
                fn.emit(eqN + " = fcmp oeq " + v.llvmType() + " " + v.operand() + ", " + negInf);
                fn.emit(res + " = or i1 " + eqP + ", " + eqN);
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case IS_FINITE -> {
                LlvmValue v = cg.opGen.convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isfin");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp ult i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String diff = fn.nextTemp("fdiff");
                String res = fn.nextTemp("isfin");
                fn.emit(diff + " = fsub " + v.llvmType() + " " + v.operand() + ", " + v.operand());
                fn.emit(res + " = fcmp oeq " + v.llvmType() + " " + diff + ", " + LlvmTypeMapper.zeroValue(p));
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case PARSE -> {
                if (p.isInteger()) {
                    String raw128 = fn.nextTemp("p128");
                    if (p.isSignedInteger()) {
                        runtime.requireParseI128();
                        fn.emit(raw128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_I128_FN
                                + "(" + arg.typed() + ", i128 " + p.minValue() + ", i128 " + p.maxValue() + ")");
                        yield cg.opGen.convertValue(new LlvmValue("i128", raw128, PrimitiveType.CENT), p, fn);
                    } else {
                        runtime.requireParseU128();
                        fn.emit(raw128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_U128_FN
                                + "(" + arg.typed() + ", i128 " + p.maxValue() + ")");
                        yield cg.opGen.convertValue(new LlvmValue("i128", raw128, PrimitiveType.UCENT), p, fn);
                    }
                }
                if (p.isFloating()) {
                    runtime.requireParseIeeeBits();
                    int expBits = switch (p) {
                        case HALF -> 5;
                        case FLOAT -> 8;
                        case DOUBLE -> 11;
                        case DECIMAL -> 15;
                        default -> throw new IllegalStateException();
                    };
                    int fracBits = switch (p) {
                        case HALF -> 10;
                        case FLOAT -> 23;
                        case DOUBLE -> 52;
                        case DECIMAL -> 112;
                        default -> throw new IllegalStateException();
                    };
                    String bits128 = fn.nextTemp("pfbits");
                    fn.emit(bits128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_IEEE_BITS_FN
                            + "(" + arg.typed() + ", i32 " + expBits + ", i32 " + fracBits + ")");
                    yield switch (p) {
                        case HALF -> {
                            String b16 = fn.nextTemp("pf16");
                            String fv = fn.nextTemp("pfv");
                            String flTy = LlvmTypeMapper.map(p);
                            fn.emit(b16 + " = trunc i128 " + bits128 + " to i16");
                            fn.emit(fv + " = bitcast i16 " + b16 + " to " + flTy);
                            yield new LlvmValue(flTy, fv, p);
                        }
                        case FLOAT -> {
                            String b32 = fn.nextTemp("pf32");
                            String fv = fn.nextTemp("pfv");
                            fn.emit(b32 + " = trunc i128 " + bits128 + " to i32");
                            fn.emit(fv + " = bitcast i32 " + b32 + " to float");
                            yield new LlvmValue("float", fv, p);
                        }
                        case DOUBLE -> {
                            String b64 = fn.nextTemp("pf64");
                            String fv = fn.nextTemp("pfv");
                            fn.emit(b64 + " = trunc i128 " + bits128 + " to i64");
                            fn.emit(fv + " = bitcast i64 " + b64 + " to double");
                            yield new LlvmValue("double", fv, p);
                        }
                        case DECIMAL -> {
                            String fv = fn.nextTemp("pf128");
                            fn.emit(fv + " = bitcast i128 " + bits128 + " to fp128");
                            yield new LlvmValue("fp128", fv, p);
                        }
                        default -> throw new IllegalStateException();
                    };
                }
                if (p.isBoolean()) {
                    runtime.requireParseBool();
                    String res = fn.nextTemp("pbool");
                    fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.PARSE_BOOL_FN + "(" + arg.typed() + ")");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                throw new IllegalStateException("Unsupported parse target: " + p);
            }
            default -> throw new IllegalStateException("Unexpected primitive static method: " + psm.kind());
        };
    }

    LlvmValue autoDerefIfNeeded(LlvmValue obj, ResolvedMember member, FunctionBuilder fn) {
        if (!member.autoDereferenced()) {
            return obj;
        }
        SemanticType innerType = switch (obj.semanticType()) {
            case PointerSemanticType p -> p.pointee();
            case ManagedRefSemanticType r -> r.target();
            default -> obj.semanticType();
        };
        return cg.loadSlot(obj.operand(), innerType, "autoderef", fn);
    }

    LlvmValue extractBuiltInField(LlvmValue base, ResolvedMember member, FunctionBuilder fn) {
        return switch (member.kind()) {
            case SLICE_BUFFER -> {
                String p = fn.nextTemp("slice.buf");
                String srcLlvm = (base.semanticType() instanceof RectangularArraySemanticType)
                        ? LlvmTypeMapper.map(base.semanticType())
                        : ((base.semanticType() instanceof SliceViewSemanticType)
                           ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                           : LlvmTypeMapper.SLICE_LLVM_TYPE);
                fn.emit(p + " = extractvalue " + srcLlvm + " " + base.operand() + ", 0");
                yield new LlvmValue("ptr", p, member.type());
            }
            case RECT_RANK -> {
                RectangularArraySemanticType rect = (RectangularArraySemanticType) base.semanticType();
                yield new LlvmValue("i64", Integer.toString(rect.rank()), PrimitiveType.ULONG);
            }
            case STRING_BUFFER -> {
                runtime.requireStrCString();
                String p = fn.nextTemp("str.buf");
                fn.emit(p + " = call ptr @" + LlvmRuntimeEmitter.STR_C_STRING_FN + "(" + base.typed() + ")");
                yield new LlvmValue("ptr", p, member.type());
            }
            case SLICE_LENGTH, STRING_LENGTH -> {
                yield new LlvmValue("i64", extractLengthOperand(base, fn), PrimitiveType.ULONG);
            }
            default -> throw new IllegalStateException("Unexpected field MemberKind: " + member.kind());
        };
    }

    LlvmValue emitBuiltInMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        // FixedArray.set(i, v) and FixedArray.slice(s, e) need the lvalue address when addressable
        if (!mem.safe() && (member.kind() == MemberKind.SLICE_SET || member.kind() == MemberKind.SLICE_SLICE)) {
            SemanticType rawObjType = cg.exprType(mem.object());
            SemanticType baseObjType = member.autoDereferenced()
                    ? (rawObjType instanceof PointerSemanticType(SemanticType pointee) ? pointee
                       : (rawObjType instanceof ManagedRefSemanticType(SemanticType target) ? target : rawObjType))
                    : rawObjType;
            if (baseObjType instanceof FixedArraySemanticType(SemanticType elementType, long length)) {
                String basePtr = member.autoDereferenced()
                        ? cg.eval(mem.object(), ctx).operand()
                        : (cg.isAddressableForCodegen(mem.object())
                           ? cg.emitLValueAddress(mem.object(), ctx)
                           : cg.spillToTempSlot(cg.eval(mem.object(), ctx), fn));
                boolean unchecked = ctx.inUnsafe || model.isUnchecked(call);
                if (member.kind() == MemberKind.SLICE_SET) {
                    emitArraySetOnPtr(basePtr, Long.toString(length), elementType, arguments, unchecked, ctx);
                    return LlvmValue.VOID;
                }
                return emitArraySliceOnPtr(basePtr, Long.toString(length), "null", elementType, arguments, unchecked, ctx);
            }
        }

        LlvmValue obj = cg.eval(mem.object(), ctx);

        if (mem.safe()) {
            SemanticType retType = cg.exprType(call);
            return cg.emitSafeNullGuard(obj, retType, "safe.call", fn, () -> {
                LlvmValue unwrapped = cg.unwrapOptionalIfPresent(obj, fn);
                LlvmValue recv = autoDerefIfNeeded(unwrapped, member, fn);
                return invokeBuiltInMethod(call, recv, member.kind(), arguments, ctx);
            });
        }
        return invokeBuiltInMethod(call, autoDerefIfNeeded(obj, member, fn), member.kind(), arguments, ctx);
    }

    private LlvmValue invokeBuiltInMethod(
            CallExpression call,
            LlvmValue recv,
            MemberKind kind,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        if (recv.semanticType() == DynamicValueType.INSTANCE && kind.name().startsWith("DUMMY_")) {
            recv = cg.dummyGen.emitUnboxDynValToNonNullDummy(recv, fn);
        }
        return switch (kind) {
            case STRING_C_STRING -> {
                runtime.requireStrCString();
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.STR_C_STRING_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("ptr", res, TypeCompatibility.C_STRING_TYPE);
            }
            case STRING_IS_NULL_TERMINATED -> {
                runtime.requireStrIsNullTerm();
                String res = fn.nextTemp("isnul");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.STR_IS_NULL_TERM_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case STRING_TO_C_READY -> {
                runtime.requireStrToCReady();
                String res = fn.nextTemp("cready");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_TO_C_READY_FN + "(" + recv.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case STRING_TO_BYTES -> {
                runtime.requireStrToBytes();
                String res = fn.nextTemp("str.bytes");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_TO_BYTES_FN + "(" + recv.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, new SliceSemanticType(PrimitiveType.UBYTE));
            }
            case BUILTIN_EQUALS -> {
                SemanticType eqTarget = (recv.semanticType() instanceof DummySemanticType
                        || (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()))
                        ? DummySemanticType.INSTANCE
                        : recv.semanticType();
                LlvmValue arg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), eqTarget, fn);
                yield cg.opGen.emitEqualityComparison(recv, arg, false, fn);
            }
            case BUILTIN_HASH_CODE -> emitHashCode(recv, fn);
            case BUILTIN_TO_STRING -> emitToString(recv, fn);
            case BUILTIN_COMPARE_TO -> {
                LlvmValue arg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), recv.semanticType(), fn);
                yield emitCompareTo(recv, arg, fn);
            }
            case SLICE_SIZE -> new LlvmValue("i64", extractLengthOperand(recv, fn), PrimitiveType.ULONG);
            case RECT_DIM -> emitRectDimMethod(recv, arguments, ctx.inUnsafe || model.isUnchecked(call), ctx);
            case SLICE_CLONE -> emitSliceClone(recv, fn);
            case SLICE_TO_ARRAY -> emitSliceToArray(recv, fn);
            case SLICE_GET -> emitArrayGetMethod(recv, arguments, ctx.inUnsafe || model.isUnchecked(call), ctx);
            case SLICE_SET -> {
                emitArraySetMethod(recv, arguments, ctx.inUnsafe || model.isUnchecked(call), ctx);
                yield LlvmValue.VOID;
            }
            case SLICE_SLICE -> emitArraySliceMethod(recv, arguments, ctx.inUnsafe || model.isUnchecked(call), ctx);
            case LENGTH_INT -> {
                runtime.requireLenToInt();
                String len = extractLengthOperand(recv, fn);
                String res = fn.nextTemp("ilen");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_INT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.INT);
            }
            case DUMMY_HAS -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("dhas");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_HAS_FN + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_TYPE_OF -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("dtof");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_TYPE_OF_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case DUMMY_GET -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("dget");
                fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
            }
            case DUMMY_IS_DYNAMIC -> {
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    yield new LlvmValue("i1", "false", PrimitiveType.BOOLEAN);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("disdyn");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_IS_DYNAMIC_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_TO_DYNAMIC -> {
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("d2dyn");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_TO_DYNAMIC_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue("ptr", res, DummySemanticType.INSTANCE);
            }
            case DUMMY_DYNAMIC_COPY -> {
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("ddcpy");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_DYNAMIC_COPY_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue("ptr", res, DummySemanticType.INSTANCE);
            }
            case DUMMY_CLONE -> {
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dcln");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_CLONE_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue("ptr", res, recv.semanticType());
            }
            case DUMMY_SET -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = cg.eval(arguments.get(1), ctx);
                SemanticType boxType = model.getDummySetValueType(call).orElse(valArg.semanticType());
                LlvmValue boxed = cg.dummyGen.emitBoxDynamicValue(valArg, boxType, fn);
                String res = fn.nextTemp("dset");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ", i1 true)");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_ADD_ALL, DUMMY_ADD_ALL_IF_ABSENT -> {
                runtime.requireDummyRuntime();
                LlvmValue otherArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), DummySemanticType.INSTANCE, fn);
                boolean overwrite = (kind == MemberKind.DUMMY_ADD_ALL);
                fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_ADD_ALL_FN
                        + "(ptr " + recv.operand() + ", ptr " + otherArg.operand() + ", i1 " + overwrite + ")");
                yield LlvmValue.VOID;
            }
            case DUMMY_MATCHES_SCHEMA, DUMMY_SAME_SCHEMA -> {
                runtime.requireDummySchemaCheck();
                LlvmValue otherArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), DummySemanticType.INSTANCE, fn);
                boolean exact = (kind == MemberKind.DUMMY_SAME_SCHEMA);
                String res = fn.nextTemp("dsch");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_MATCHES_SCHEMA_FN
                        + "(ptr " + recv.operand() + ", ptr " + otherArg.operand() + ", i1 " + exact + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_FORCE_SET -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = cg.eval(arguments.get(1), ctx);
                SemanticType boxType = model.getDummySetValueType(call).orElse(valArg.semanticType());
                LlvmValue boxed = cg.dummyGen.emitBoxDynamicValue(valArg, boxType, fn);
                fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_FORCE_SET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ")");
                yield LlvmValue.VOID;
            }
            case DUMMY_SET_IF_ABSENT -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = cg.eval(arguments.get(1), ctx);
                SemanticType boxType = model.getDummySetValueType(call).orElse(valArg.semanticType());
                LlvmValue boxed = cg.dummyGen.emitBoxDynamicValue(valArg, boxType, fn);
                String res = fn.nextTemp("dsia");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_IF_ABSENT_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_REMOVE -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("drem");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_REMOVE_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_CLEAR -> {
                runtime.requireDummyRuntime();
                fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_CLEAR_FN + "(ptr " + recv.operand() + ")");
                yield LlvmValue.VOID;
            }
            case TYPE_NAME -> {
                runtime.requireTypeRuntime();
                String res = fn.nextTemp("tname");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.TYPE_NAME_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case TYPE_SUPER_TYPE -> {
                runtime.requireTypeRuntime();
                String res = fn.nextTemp("tsup");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.TYPE_SUPER_FN + "(ptr " + recv.operand() + ")");
                yield new LlvmValue("ptr", res, TypeSemanticType.INSTANCE);
            }
            case TYPE_IS_SUBTYPE_OF -> {
                runtime.requireTypeRuntime();
                LlvmValue other = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), TypeSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("tisub");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.TYPE_IS_SUBTYPE_FN + "(ptr " + recv.operand() + ", ptr " + other.operand() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case LENGTH_UINT -> {
                runtime.requireLenToUint();
                String len = extractLengthOperand(recv, fn);
                String res = fn.nextTemp("ulen");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_UINT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.UINT);
            }
            default -> throw new IllegalStateException("Unexpected built-in method: " + kind);
        };
    }

    String extractLengthOperand(LlvmValue recv, FunctionBuilder fn) {
        if (recv.semanticType() instanceof FixedArraySemanticType fa) {
            return Long.toString(fa.length());
        }
        if (recv.semanticType() instanceof RectangularArraySemanticType rect) {
            String rLlvm = LlvmTypeMapper.map(rect);
            String acc = fn.nextTemp("rlen0");
            fn.emit(acc + " = extractvalue " + rLlvm + " " + recv.operand() + ", 1, 0");
            for (int d = 1; d < rect.rank(); d++) {
                String dk = fn.nextTemp("rlen" + d);
                String prod = fn.nextTemp("rprod" + d);
                fn.emit(dk + " = extractvalue " + rLlvm + " " + recv.operand() + ", 1, " + d);
                fn.emit(prod + " = mul i64 " + acc + ", " + dk);
                acc = prod;
            }
            return acc;
        }
        String srcLlvm = (recv.semanticType() instanceof SliceViewSemanticType)
                ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                : LlvmTypeMapper.SLICE_LLVM_TYPE;
        String len = fn.nextTemp("len");
        fn.emit(len + " = extractvalue " + srcLlvm + " " + recv.operand() + ", 1");
        return len;
    }

    private LlvmValue emitRectDimMethod(LlvmValue recv, List<Expression> arguments, boolean unchecked, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        RectangularArraySemanticType rect = (RectangularArraySemanticType) recv.semanticType();
        String rLlvm = LlvmTypeMapper.map(rect);
        LlvmValue axis = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), PrimitiveType.ULONG, fn);
        if (!unchecked) {
            String oob = fn.nextTemp("rdim.oob");
            String oobLbl = fn.nextLabel("rdim.trap");
            String okLbl = fn.nextLabel("rdim.ok");
            fn.emit(oob + " = icmp uge i64 " + axis.operand() + ", " + rect.rank());
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);
            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Rectangular array axis index out of bounds", fn);
            fn.startBlock(okLbl);
        }
        String dimsVal = fn.nextTemp("rdim.arr");
        String dimsArrTy = "[" + rect.rank() + " x i64]";
        String dimsSlot = fn.emitEntryAlloca(dimsArrTy, "rdim.slot");
        fn.emit(dimsVal + " = extractvalue " + rLlvm + " " + recv.operand() + ", 1");
        fn.emit("store " + dimsArrTy + " " + dimsVal + ", ptr " + dimsSlot);
        String ep = fn.nextTemp("rdim.ep");
        String res = fn.nextTemp("rdim.val");
        fn.emit(ep + " = getelementptr i64, ptr " + dimsSlot + ", i64 " + axis.operand());
        fn.emit(res + " = load i64, ptr " + ep);
        return new LlvmValue("i64", res, PrimitiveType.ULONG);
    }

    private LlvmValue emitSliceToArray(LlvmValue recv, FunctionBuilder fn) {
        SemanticType elemType;
        String srcBuf;
        String len;
        if (recv.semanticType() instanceof FixedArraySemanticType(SemanticType elementType, long length)) {
            elemType = elementType;
            srcBuf = cg.spillToTempSlot(recv, fn);
            len = Long.toString(length);
        } else if (recv.semanticType() instanceof RectangularArraySemanticType rect) {
            elemType = rect.elementType();
            srcBuf = fn.nextTemp("ta.rbuf");
            fn.emit(srcBuf + " = extractvalue " + LlvmTypeMapper.map(rect) + " " + recv.operand() + ", 0");
            len = extractLengthOperand(recv, fn);
        } else if (recv.semanticType() instanceof SliceViewSemanticType(SemanticType elementType)) {
            elemType = elementType;
            srcBuf = fn.nextTemp("ta.buf");
            len = fn.nextTemp("ta.len");
            fn.emit(srcBuf + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + recv.operand() + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + recv.operand() + ", 1");
        } else {
            SliceSemanticType sl = (SliceSemanticType) recv.semanticType();
            elemType = sl.elementType();
            srcBuf = fn.nextTemp("ta.buf");
            len = fn.nextTemp("ta.len");
            fn.emit(srcBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
        }
        String cloneFn = cg.arcGen.getSliceCloneFnOperand(elemType);
        String res = fn.nextTemp("toarr");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cloneFn + "(ptr " + srcBuf + ", i64 " + len + ")");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, new SliceSemanticType(elemType));
    }

    private LlvmValue emitSliceClone(LlvmValue recv, FunctionBuilder fn) {
        if (recv.semanticType() instanceof FixedArraySemanticType fa) {
            // Fixed-size array value copy preserving exact type T[N]
            if (cg.arcGen.needsArc(fa.elementType())) {
                cg.arcGen.emitRetainValue(recv, fn);
            }
            return recv;
        }
        if (recv.semanticType() instanceof RectangularArraySemanticType rect) {
            String rLlvm = LlvmTypeMapper.map(rect);
            LlvmValue flatCopy = emitSliceToArray(recv, fn);
            String newBuf = fn.nextTemp("rc.buf");
            String origDims = fn.nextTemp("rc.dims");
            String r0 = fn.nextTemp("rc.v0");
            String r1 = fn.nextTemp("rc.v1");
            fn.emit(newBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + flatCopy.operand() + ", 0");
            fn.emit(origDims + " = extractvalue " + rLlvm + " " + recv.operand() + ", 1");
            fn.emit(r0 + " = insertvalue " + rLlvm + " undef, ptr " + newBuf + ", 0");
            fn.emit(r1 + " = insertvalue " + rLlvm + " " + r0 + ", [" + rect.rank() + " x i64] " + origDims + ", 1");
            return new LlvmValue(rLlvm, r1, rect);
        }
        if (recv.semanticType() instanceof SliceViewSemanticType sv) {
            // Slice<T>.clone() returns a fresh independent Slice<T> owning its own new ARC buffer
            LlvmValue freshArr = emitSliceToArray(recv, fn);
            String newBuf = fn.nextTemp("svc.buf");
            String newLen = fn.nextTemp("svc.len");
            fn.emit(newBuf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + freshArr.operand() + ", 0");
            fn.emit(newLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + freshArr.operand() + ", 1");
            String packed = LlvmRuntimeEmitter.packSliceView(fn, newBuf, newLen, newBuf, "svcln");
            return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, sv);
        }
        // T[].clone() returns a fresh independent T[] on ARC heap
        return emitSliceToArray(recv, fn);
    }

    private LlvmValue emitArrayGetMethod(LlvmValue recv, List<Expression> arguments, boolean unchecked, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType elemType = BuiltinTypes.builtInArrayElementType(recv.semanticType()).orElseThrow();
        String elemLlvm = LlvmTypeMapper.map(elemType);
        String basePtr;
        String lenOp;
        if (recv.semanticType() instanceof FixedArraySemanticType fa) {
            basePtr = cg.spillToTempSlot(recv, fn);
            lenOp = Long.toString(fa.length());
        } else {
            String srcLlvm = (recv.semanticType() instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE : LlvmTypeMapper.SLICE_LLVM_TYPE;
            basePtr = fn.nextTemp("ag.buf");
            lenOp = fn.nextTemp("ag.len");
            fn.emit(basePtr + " = extractvalue " + srcLlvm + " " + recv.operand() + ", 0");
            fn.emit(lenOp + " = extractvalue " + srcLlvm + " " + recv.operand() + ", 1");
        }
        LlvmValue idx = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), PrimitiveType.ULONG, fn);
        if (!unchecked) {
            String oob = fn.nextTemp("ag.is_oob");
            String oobLbl = fn.nextLabel("ag.oob");
            String okLbl = fn.nextLabel("ag.ok");
            fn.emit(oob + " = icmp uge i64 " + idx.operand() + ", " + lenOp);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Array index out of bounds", fn);

            fn.startBlock(okLbl);
        }
        String ep = fn.nextTemp("ag.ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + idx.operand());
        LlvmValue val = cg.loadSlot(ep, elemType, "ag.v", fn);
        cg.arcGen.emitRetainValue(val, fn);
        return val;
    }

    private void emitArraySetMethod(LlvmValue recv, List<Expression> arguments, boolean unchecked, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType elemType = BuiltinTypes.builtInArrayElementType(recv.semanticType()).orElseThrow();
        String basePtr;
        String lenOp;
        if (recv.semanticType() instanceof FixedArraySemanticType fa) {
            basePtr = cg.spillToTempSlot(recv, fn);
            lenOp = Long.toString(fa.length());
        } else {
            String srcLlvm = (recv.semanticType() instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE : LlvmTypeMapper.SLICE_LLVM_TYPE;
            basePtr = fn.nextTemp("as.buf");
            lenOp = fn.nextTemp("as.len");
            fn.emit(basePtr + " = extractvalue " + srcLlvm + " " + recv.operand() + ", 0");
            fn.emit(lenOp + " = extractvalue " + srcLlvm + " " + recv.operand() + ", 1");
        }
        emitArraySetOnPtr(basePtr, lenOp, elemType, arguments, unchecked, ctx);
    }

    private void emitArraySetOnPtr(
            String basePtr,
            String lenOp,
            SemanticType elemType,
            List<Expression> arguments,
            boolean unchecked,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        String elemLlvm = LlvmTypeMapper.map(elemType);
        LlvmValue idx = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), PrimitiveType.ULONG, fn);
        LlvmValue val = cg.evalConverted(arguments.get(1), elemType, ctx);
        if (!unchecked) {
            String oob = fn.nextTemp("as.is_oob");
            String oobLbl = fn.nextLabel("as.oob");
            String okLbl = fn.nextLabel("as.ok");
            fn.emit(oob + " = icmp uge i64 " + idx.operand() + ", " + lenOp);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Array index out of bounds", fn);

            fn.startBlock(okLbl);
        }
        String ep = fn.nextTemp("as.ep");
        fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + idx.operand());
        cg.arcGen.emitStoreManagedSlot(ep, elemType, val, false, false, true, fn);
    }

    private LlvmValue emitArraySliceMethod(LlvmValue recv, List<Expression> arguments, boolean unchecked, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType elemType = BuiltinTypes.builtInArrayElementType(recv.semanticType()).orElseThrow();
        String basePtr;
        String lenOp;
        String ownerPtr;
        if (recv.semanticType() instanceof FixedArraySemanticType fa) {
            basePtr = cg.spillToTempSlot(recv, fn);
            lenOp = Long.toString(fa.length());
            ownerPtr = "null";
        } else if (recv.semanticType() instanceof SliceViewSemanticType) {
            basePtr = fn.nextTemp("asl.buf");
            lenOp = fn.nextTemp("asl.len");
            ownerPtr = fn.nextTemp("asl.own");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + recv.operand() + ", 0");
            fn.emit(lenOp + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + recv.operand() + ", 1");
            fn.emit(ownerPtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + recv.operand() + ", 2");
        } else {
            basePtr = fn.nextTemp("asl.buf");
            lenOp = fn.nextTemp("asl.len");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 0");
            fn.emit(lenOp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
            ownerPtr = basePtr;
        }
        return emitArraySliceOnPtr(basePtr, lenOp, ownerPtr, elemType, arguments, unchecked, ctx);
    }

    private LlvmValue emitArraySliceOnPtr(
            String basePtr,
            String lenOp,
            String ownerPtr,
            SemanticType elemType,
            List<Expression> arguments,
            boolean unchecked,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        String elemLlvm = LlvmTypeMapper.map(elemType);
        LlvmValue start = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), PrimitiveType.ULONG, fn);
        LlvmValue end = cg.opGen.convertValue(cg.eval(arguments.get(1), ctx), PrimitiveType.ULONG, fn);
        if (!unchecked) {
            String bs = fn.nextTemp("asl.bs"), be = fn.nextTemp("asl.be"), oob = fn.nextTemp("asl.is_oob");
            String oobLbl = fn.nextLabel("asl.oob");
            String okLbl = fn.nextLabel("asl.ok");
            fn.emit(bs + " = icmp ugt i64 " + start.operand() + ", " + end.operand());
            fn.emit(be + " = icmp ugt i64 " + end.operand() + ", " + lenOp);
            fn.emit(oob + " = or i1 " + bs + ", " + be);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Slice bounds out of range", fn);

            fn.startBlock(okLbl);
        }
        String subPtr = fn.nextTemp("asl.sp");
        String subLen = fn.nextTemp("asl.sl");
        fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + start.operand());
        fn.emit(subLen + " = sub i64 " + end.operand() + ", " + start.operand());
        if (!"null".equals(ownerPtr)) {
            runtime.requireArcRuntime();
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + ownerPtr + ")");
        }
        String packed = LlvmRuntimeEmitter.packSliceView(fn, subPtr, subLen, ownerPtr, "asl.v");
        return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, new SliceViewSemanticType(elemType));
    }

    LlvmValue emitCompareTo(LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        SemanticType type = QualifiedSemanticType.unwrap(left.semanticType());
        if (type == StringSemanticType.INSTANCE) {
            runtime.requireStrCmp();
            String res = fn.nextTemp("strcmp");
            fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.STR_CMP_FN + "(" + left.typed() + ", " + right.typed() + ")");
            return new LlvmValue("i32", res, PrimitiveType.INT);
        }
        if (type instanceof PrimitiveType p) {
            if (p == PrimitiveType.DECIMAL) {
                runtime.requireF128Cmp();
                String ord = fn.nextTemp("qcmp");
                String isUno = fn.nextTemp("quno");
                String unoLbl = fn.nextLabel("qcmp.uno");
                String doneLbl = fn.nextLabel("qcmp.done");
                String startBlock = fn.currentBlock();
                fn.emit(ord + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + left.operand() + ", fp128 " + right.operand() + ")");
                fn.emit(isUno + " = icmp eq i32 " + ord + ", 2");
                fn.emitTerminator("br i1 " + isUno + ", label %" + unoLbl + ", label %" + doneLbl);

                fn.startBlock(unoLbl);
                String ac = fn.nextTemp("qac");
                String bc = fn.nextTemp("qbc");
                String an = fn.nextTemp("qan");
                String bn = fn.nextTemp("qbn");
                String ani = fn.nextTemp("qani");
                String bni = fn.nextTemp("qbni");
                String ures = fn.nextTemp("qures");
                fn.emit(ac + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + left.operand() + ", fp128 " + left.operand() + ")");
                fn.emit(bc + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + right.operand() + ", fp128 " + right.operand() + ")");
                fn.emit(an + " = icmp eq i32 " + ac + ", 2");
                fn.emit(bn + " = icmp eq i32 " + bc + ", 2");
                fn.emit(ani + " = zext i1 " + an + " to i32");
                fn.emit(bni + " = zext i1 " + bn + " to i32");
                fn.emit(ures + " = sub i32 " + ani + ", " + bni);
                String unoEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("qcmp.res");
                fn.emit(phi + " = phi i32 [ " + ord + ", %" + startBlock + " ], [ " + ures + ", %" + unoEnd + " ]");
                return new LlvmValue("i32", phi, PrimitiveType.INT);
            }
            if (p.isFloating()) {
                // Total order consistent with equals/hashCode: -0.0 == +0.0, NaN > +Inf, NaN == NaN
                String ft = left.llvmType();
                String olt = fn.nextTemp("folt");
                String ogt = fn.nextTemp("fogt");
                String an = fn.nextTemp("fan");
                String bn = fn.nextTemp("fbn");
                String notAn = fn.nextTemp("fnan");
                String notBn = fn.nextTemp("fnbn");
                String nanLt = fn.nextTemp("fnlt");
                String nanGt = fn.nextTemp("fngt");
                String isLt = fn.nextTemp("flt");
                String isGt = fn.nextTemp("fgt");
                String gti = fn.nextTemp("fgti");
                String lti = fn.nextTemp("flti");
                String res = fn.nextTemp("fcmp");
                fn.emit(olt + " = fcmp olt " + ft + " " + left.operand() + ", " + right.operand());
                fn.emit(ogt + " = fcmp ogt " + ft + " " + left.operand() + ", " + right.operand());
                fn.emit(an + " = fcmp uno " + ft + " " + left.operand() + ", " + left.operand());
                fn.emit(bn + " = fcmp uno " + ft + " " + right.operand() + ", " + right.operand());
                fn.emit(notAn + " = xor i1 " + an + ", true");
                fn.emit(notBn + " = xor i1 " + bn + ", true");
                fn.emit(nanLt + " = and i1 " + notAn + ", " + bn);
                fn.emit(nanGt + " = and i1 " + an + ", " + notBn);
                fn.emit(isLt + " = or i1 " + olt + ", " + nanLt);
                fn.emit(isGt + " = or i1 " + ogt + ", " + nanGt);
                fn.emit(gti + " = zext i1 " + isGt + " to i32");
                fn.emit(lti + " = zext i1 " + isLt + " to i32");
                fn.emit(res + " = sub i32 " + gti + ", " + lti);
                return new LlvmValue("i32", res, PrimitiveType.INT);
            }
            // Signed integers, unsigned integers, char, and boolean (overflow-free)
            String it = left.llvmType();
            String gtPred = p.isSignedInteger() ? "sgt" : "ugt";
            String ltPred = p.isSignedInteger() ? "slt" : "ult";
            String gt = fn.nextTemp("cgt");
            String lt = fn.nextTemp("clt");
            String gti = fn.nextTemp("cgti");
            String lti = fn.nextTemp("clti");
            String res = fn.nextTemp("icmp");
            fn.emit(gt + " = icmp " + gtPred + " " + it + " " + left.operand() + ", " + right.operand());
            fn.emit(lt + " = icmp " + ltPred + " " + it + " " + left.operand() + ", " + right.operand());
            fn.emit(gti + " = zext i1 " + gt + " to i32");
            fn.emit(lti + " = zext i1 " + lt + " to i32");
            fn.emit(res + " = sub i32 " + gti + ", " + lti);
            return new LlvmValue("i32", res, PrimitiveType.INT);
        }
        throw new IllegalStateException("Unsupported built-in compareTo receiver type: " + type.displayName());
    }

    LlvmValue emitHashCode(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type instanceof DummySemanticType || (type instanceof CompositeSemanticType dc && dc.isDummy())) {
            runtime.requireDummyHash();
            String res = fn.nextTemp("dhash");
            fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.DUMMY_HASH_FN + "(ptr " + val.operand() + ")");
            return new LlvmValue("i64", res, PrimitiveType.LONG);
        }
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
            if (comp.isInterface()) {
                Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                        .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
                if (customHash.isPresent()) {
                    String isNull = cg.emitIsNull(val, fn);
                    String nonNullLbl = fn.nextLabel("ih.nonnull");
                    String doneLbl = fn.nextLabel("ih.done");
                    String startBlock = fn.currentBlock();
                    fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = cg.emitInterfaceMethodCall(comp, customHash.get(), val, List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("ihash");
                    fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue("i64", phi, PrimitiveType.LONG);
                }
            }
            if (comp.isClass()) {
                Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                        .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
                if (customHash.isPresent()) {
                    String isNull = fn.nextTemp("ch.isnull");
                    String nonNullLbl = fn.nextLabel("ch.nonnull");
                    String doneLbl = fn.nextLabel("ch.done");
                    String startBlock = fn.currentBlock();
                    fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = cg.emitClassMethodCall(comp, customHash.get(), val.operand(), List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("chash");
                    fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue("i64", phi, PrimitiveType.LONG);
                }
            }
            String objPtr = cg.extractNullablePtr(val, fn);
            String pi = fn.nextTemp("opi");
            fn.emit(pi + " = ptrtoint ptr " + objPtr + " to i64");
            return new LlvmValue("i64", emitMix64(pi, fn), PrimitiveType.LONG);
        }
        if (type instanceof CompositeSemanticType comp) {
            if (comp.isEnum()) {
                return emitHashCode(new LlvmValue(val.llvmType(), val.operand(), comp.enumBackingType()), fn);
            }
            Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                    .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
            if (customHash.isPresent()) {
                String slot = cg.spillToTempSlot(val, fn);
                FunctionSymbol target = customHash.get();
                CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(comp);
                if (declOwner.isInterface()) {
                    return cg.emitInterfaceDefaultDirectCall(comp, declOwner, target, slot, List.of(), null, fn);
                }
                cg.ensureFunctionDeclared(target);
                String res = fn.nextTemp("chash");
                fn.emit(res + " = call i64 @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ")");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            if (comp.isUnion()) {
                runtime.requireBytesHash();
                String slot = cg.spillToTempSlot(val, fn);
                String res = fn.nextTemp("uhash");
                fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.BYTES_HASH_FN + "(ptr " + slot + ", i64 " + comp.sizeBytes() + ")");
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
            runtime.requireStrHash();
            String res = fn.nextTemp("strhash");
            fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.STR_HASH_FN + "(" + val.typed() + ")");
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
                    raw64 = fold128To64(val.operand(), fn);
                }
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
            if (p.isFloating()) {
                if (p == PrimitiveType.DECIMAL) {
                    String b128 = fn.nextTemp("fb128");
                    String abs128 = fn.nextTemp("fabs128");
                    String isZ = fn.nextTemp("fzero");
                    String canon128 = fn.nextTemp("fcan128");
                    fn.emit(b128 + " = bitcast fp128 " + val.operand() + " to i128");
                    fn.emit(abs128 + " = and i128 " + b128 + ", 170141183460469231731687303715884105727");
                    fn.emit(isZ + " = icmp eq i128 " + abs128 + ", 0");
                    fn.emit(canon128 + " = select i1 " + isZ + ", i128 0, i128 " + b128);
                    return new LlvmValue("i64", emitMix64(fold128To64(canon128, fn), fn), PrimitiveType.LONG);
                }
                String zero = LlvmTypeMapper.zeroValue(p);
                String isZero = fn.nextTemp("fzero");
                String canon = fn.nextTemp("fcanon");
                fn.emit(isZero + " = fcmp oeq " + val.typed() + ", " + zero);
                fn.emit(canon + " = select i1 " + isZero + ", " + val.llvmType() + " " + zero + ", " + val.typed());

                String raw64 = switch (p) {
                    case HALF -> {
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
                    default -> throw new IllegalStateException();
                };
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
        }
        if (type instanceof RectangularArraySemanticType rect) {
            String rLlvm = LlvmTypeMapper.map(rect);
            String p = fn.nextTemp("rp");
            String pi = fn.nextTemp("rpi");
            fn.emit(p + " = extractvalue " + rLlvm + " " + val.operand() + ", 0");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            String acc = emitMix64(pi, fn);
            for (int d = 0; d < rect.rank(); d++) {
                String dk = fn.nextTemp("rd" + d);
                String next = fn.nextTemp("rhm" + d);
                fn.emit(dk + " = extractvalue " + rLlvm + " " + val.operand() + ", 1, " + d);
                fn.emit(next + " = xor i64 " + acc + ", " + emitMix64(dk, fn));
                acc = next;
            }
            return new LlvmValue("i64", acc, PrimitiveType.LONG);
        }
        if (type instanceof SliceSemanticType || type instanceof SliceViewSemanticType) {
            String srcLlvm = (type instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                    : LlvmTypeMapper.SLICE_LLVM_TYPE;
            String p = fn.nextTemp("sp");
            String len = fn.nextTemp("slen");
            String pi = fn.nextTemp("spi");
            String mixed = fn.nextTemp("shash");
            fn.emit(p + " = extractvalue " + srcLlvm + " " + val.operand() + ", 0");
            fn.emit(len + " = extractvalue " + srcLlvm + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            fn.emit(mixed + " = xor i64 " + emitMix64(pi, fn) + ", " + emitMix64(len, fn));
            return new LlvmValue("i64", mixed, PrimitiveType.LONG);
        }
        if (type instanceof FixedArraySemanticType fa) {
            if (fa.length() == 0) {
                return new LlvmValue("i64", "1", PrimitiveType.LONG);
            }
            String arrLlvm = LlvmTypeMapper.map(fa);
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            String slot = fn.emitEntryAlloca(arrLlvm, "fah.s");
            String idxSlot = fn.emitEntryAlloca("i64", "fah.i");
            String accSlot = fn.emitEntryAlloca("i64", "fah.a");
            fn.emit("store " + arrLlvm + " " + val.operand() + ", ptr " + slot);
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emit("store i64 17, ptr " + accSlot);

            String condLbl = fn.nextLabel("fah.c");
            String bodyLbl = fn.nextLabel("fah.b");
            String doneLbl = fn.nextLabel("fah.d");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + slot + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(ep, fa.elementType(), "ev", fn);
            LlvmValue eh = emitHashCode(ev, fn);
            String cur = fn.nextTemp("cur"), mul = fn.nextTemp("hm"), add = fn.nextTemp("ha"), ni = fn.nextTemp("ni");
            fn.emit(cur + " = load i64, ptr " + accSlot);
            fn.emit(mul + " = mul i64 " + cur + ", 31");
            fn.emit(add + " = add i64 " + mul + ", " + eh.operand());
            fn.emit("store i64 " + add + ", ptr " + accSlot);
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            String fin = fn.nextTemp("fah");
            fn.emit(fin + " = load i64, ptr " + accSlot);
            return new LlvmValue("i64", fin, PrimitiveType.LONG);
        }
        if (TypeCompatibility.isDelegateType(type)) {
            String f = fn.nextTemp("df");
            String e = fn.nextTemp("de");
            String fi = fn.nextTemp("dfi");
            String ei = fn.nextTemp("dei");
            String mixed = fn.nextTemp("dhash");
            fn.emit(f + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(e + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(fi + " = ptrtoint ptr " + f + " to i64");
            fn.emit(ei + " = ptrtoint ptr " + e + " to i64");
            fn.emit(mixed + " = xor i64 " + emitMix64(fi, fn) + ", " + emitMix64(ei, fn));
            return new LlvmValue("i64", mixed, PrimitiveType.LONG);
        }
        if (type instanceof OptionalSemanticType(SemanticType inner)) {
            String hv = fn.nextTemp("oh.hv");
            String someLbl = fn.nextLabel("oh.some");
            String doneLbl = fn.nextLabel("oh.done");
            String startBlock = fn.currentBlock();
            fn.emit(hv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 0");
            fn.emitTerminator("br i1 " + hv + ", label %" + someLbl + ", label %" + doneLbl);

            fn.startBlock(someLbl);
            String iv = fn.nextTemp("oh.v");
            fn.emit(iv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
            LlvmValue innerHash = emitHashCode(new LlvmValue(LlvmTypeMapper.map(inner), iv, inner), fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("oh");
            fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + innerHash.operand() + ", %" + endBlock + " ]");
            return new LlvmValue("i64", phi, PrimitiveType.LONG);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)) {
            String isNull = fn.nextTemp("rh.isnull");
            String nonNullLbl = fn.nextLabel("rh.nonnull");
            String doneLbl = fn.nextLabel("rh.done");
            String startBlock = fn.currentBlock();
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

            fn.startBlock(nonNullLbl);
            LlvmValue loaded = cg.loadSlot(val.operand(), target, "rh.val", fn);
            LlvmValue innerHash = emitHashCode(loaded, fn);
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

    private String fold128To64(String i128Operand, FunctionBuilder fn) {
        String lo = fn.nextTemp("lo64");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi64");
        String folded = fn.nextTemp("f64");
        fn.emit(lo + " = trunc i128 " + i128Operand + " to i64");
        fn.emit(hi128 + " = lshr i128 " + i128Operand + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(folded + " = xor i64 " + lo + ", " + hi);
        return folded;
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

    LlvmValue emitToString(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type == NullType.INSTANCE) {
            return LlvmRuntimeEmitter.buildConstantStringValue(module.internString("null"), fn);
        }
        if (type == TypeSemanticType.INSTANCE) {
            runtime.requireTypeRuntime();
            String res = fn.nextTemp("tstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.TYPE_NAME_FN + "(ptr " + val.operand() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireDynValToStr();
            String res = fn.nextTemp("dvstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DYN_VAL_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof DummySemanticType || (type instanceof CompositeSemanticType dc && dc.isDummy())) {
            runtime.requireDummyToString();
            String res = fn.nextTemp("dstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_TO_STRING_FN + "(ptr " + val.operand() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
            if (comp.isInterface()) {
                Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                        .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
                if (customStr.isPresent()) {
                    StringGlobal nul = module.internString("null");
                    String isNull = cg.emitIsNull(val, fn);
                    String nullLbl = fn.nextLabel("is.null");
                    String nonNullLbl = fn.nextLabel("is.nonnull");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nullLbl);
                    LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = cg.emitInterfaceMethodCall(comp, customStr.get(), val, List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("istr");
                    fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                            + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
                }
            }
            if (comp.isClass()) {
                Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                        .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
                if (customStr.isPresent()) {
                    StringGlobal nul = module.internString("null");
                    String isNull = fn.nextTemp("cs.isnull");
                    String nullLbl = fn.nextLabel("cs.null");
                    String nonNullLbl = fn.nextLabel("cs.nonnull");
                    String doneLbl = fn.nextLabel("cs.done");
                    fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nullLbl);
                    LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = cg.emitClassMethodCall(comp, customStr.get(), val.operand(), List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("cstr");
                    fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                            + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
                }
            }
            runtime.requirePtrToStr();
            String objPtr = cg.extractNullablePtr(val, fn);
            String res = fn.nextTemp("opstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + objPtr + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp) {
            if (comp.isEnum()) {
                FunctionSymbol toStrTarget = comp.findExactInstanceMethod("toString", List.of())
                        .orElseGet(() -> comp.synthesizedToString().orElseThrow());
                cg.ensureMemberFunctionDeclared(comp, toStrTarget, false, false);
                String slot = cg.spillToTempSlot(val, fn);
                String res = fn.nextTemp("estr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @"
                        + NameMangler.mangleMemberFunction(comp, toStrTarget, false, false) + "(ptr " + slot + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                    .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
            if (customStr.isPresent()) {
                String slot = cg.spillToTempSlot(val, fn);
                FunctionSymbol target = customStr.get();
                CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(comp);
                if (declOwner.isInterface()) {
                    return cg.emitInterfaceDefaultDirectCall(comp, declOwner, target, slot, List.of(), null, fn);
                }
                cg.ensureFunctionDeclared(target);
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (comp.isUnion()) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString("union length: " + comp.sizeBytes()), fn);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString(comp.name() + "{}"), fn);
            }
            runtime.requireStrConcat();
            LlvmValue acc = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(comp.name() + "{"), fn);
            for (int i = 0; i < fields.size(); i++) {
                FieldSymbol field = fields.get(i);
                String dispName = field.name().startsWith("$field$") ? field.name().substring(7) : field.name();
                LlvmValue lbl = LlvmRuntimeEmitter.buildConstantStringValue(
                        module.internString((i == 0 ? "" : ", ") + dispName + "="), fn
                );
                String p1 = fn.nextTemp("st.p");
                fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                        + "(" + acc.typed() + ", " + lbl.typed() + ")");
                String fLlvm = LlvmTypeMapper.map(field.type());
                String fv = fn.nextTemp("st.fv");
                fn.emit(fv + " = extractvalue " + comp.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
                LlvmValue fStr = emitToString(new LlvmValue(fLlvm, fv, field.type()), fn);
                String p2 = fn.nextTemp("st.v");
                fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + fStr.typed() + ")");
                acc = new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, p2, StringSemanticType.INSTANCE);
            }
            LlvmValue close = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("}"), fn);
            String done = fn.nextTemp("st.end");
            fn.emit(done + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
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
                fn.emit(ptr + " = select i1 " + val.operand() + ", ptr " + t.globalName() + ", ptr " + f.globalName());
                fn.emit(len + " = select i1 " + val.operand() + ", i64 4, i64 5");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, LlvmRuntimeEmitter.packSlice(fn, ptr, len, "bstr"), StringSemanticType.INSTANCE);
            }
            if (p.isChar()) {
                runtime.requireCharToStr();
                String res = fn.nextTemp("chstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.CHAR_TO_STR_FN + "(i32 " + val.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (p.isInteger()) {
                int bits = LlvmTypeMapper.intBitWidth(p);
                boolean signed = p.isSignedInteger();
                if (bits <= 64) {
                    LlvmValue w = cg.opGen.convertValue(val, signed ? PrimitiveType.LONG : PrimitiveType.ULONG, fn);
                    String helper = signed ? LlvmRuntimeEmitter.I64_TO_STR_FN : LlvmRuntimeEmitter.U64_TO_STR_FN;
                    if (signed) runtime.requireI64ToStr();
                    else runtime.requireU64ToStr();
                    String res = fn.nextTemp("istr");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i64 " + w.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                } else {
                    String helper = signed ? LlvmRuntimeEmitter.I128_TO_STR_FN : LlvmRuntimeEmitter.U128_TO_STR_FN;
                    if (signed) runtime.requireI128ToStr();
                    else runtime.requireU128ToStr();
                    String res = fn.nextTemp("i128str");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i128 " + val.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
            }
            if (p.isFloating()) {
                if (p == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToStr();
                    String res = fn.nextTemp("qstr");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.F128_TO_STR_FN + "(fp128 " + val.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
                runtime.requireF64ToStr();
                LlvmValue d = cg.opGen.convertValue(val, PrimitiveType.DOUBLE, fn);
                String res = fn.nextTemp("fstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.F64_TO_STR_FN + "(double " + d.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
        }
        if (type instanceof RectangularArraySemanticType rect) {
            runtime.requireSliceToStr();
            String rLlvm = LlvmTypeMapper.map(rect);
            String bp = fn.nextTemp("rt.p");
            fn.emit(bp + " = extractvalue " + rLlvm + " " + val.operand() + ", 0");
            String bl = extractLengthOperand(val, fn);
            String sl = LlvmRuntimeEmitter.packSlice(fn, bp, bl, "rt.sl");
            String res = fn.nextTemp("rtstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.SLICE_TO_STR_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sl + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof SliceSemanticType) {
            runtime.requireSliceToStr();
            String res = fn.nextTemp("slstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.SLICE_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof SliceViewSemanticType) {
            runtime.requireSliceToStr();
            String bp = fn.nextTemp("sv.p"), bl = fn.nextTemp("sv.l");
            fn.emit(bp + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(bl + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + val.operand() + ", 1");
            String sl = LlvmRuntimeEmitter.packSlice(fn, bp, bl, "sv.sl");
            String res = fn.nextTemp("svstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.SLICE_TO_STR_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sl + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof FixedArraySemanticType fa) {
            if (fa.length() == 0) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString("[]"), fn);
            }
            runtime.requireStrConcat();
            String arrLlvm = LlvmTypeMapper.map(fa);
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            String slot = fn.emitEntryAlloca(arrLlvm, "fas.s");
            String idxSlot = fn.emitEntryAlloca("i64", "fas.i");
            String accSlot = fn.emitEntryAlloca(LlvmTypeMapper.SLICE_LLVM_TYPE, "fas.a");
            fn.emit("store " + arrLlvm + " " + val.operand() + ", ptr " + slot);
            fn.emit("store i64 0, ptr " + idxSlot);
            LlvmValue openB = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("["), fn);
            LlvmValue comma = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(", "), fn);
            LlvmValue closeB = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("]"), fn);
            fn.emit("store " + openB.typed() + ", ptr " + accSlot);

            String condLbl = fn.nextLabel("fas.c");
            String bodyLbl = fn.nextLabel("fas.b");
            String sepLbl = fn.nextLabel("fas.sep");
            String elemLbl = fn.nextLabel("fas.el");
            String doneLbl = fn.nextLabel("fas.d");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i"), more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String needSep = fn.nextTemp("nsep");
            fn.emit(needSep + " = icmp ne i64 " + i + ", 0");
            fn.emitTerminator("br i1 " + needSep + ", label %" + sepLbl + ", label %" + elemLbl);

            fn.startBlock(sepLbl);
            String a0 = fn.nextTemp("a0"), a0n = fn.nextTemp("a0n");
            fn.emit(a0 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
            fn.emit(a0n + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0 + ", " + comma.typed() + ")");
            cg.arcGen.emitReleaseValue(a0, StringSemanticType.INSTANCE, false, fn);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a0n + ", ptr " + accSlot);
            fn.emitTerminator("br label %" + elemLbl);

            fn.startBlock(elemLbl);
            String ep = fn.nextTemp("ep");
            fn.emit(ep + " = getelementptr " + elemLlvm + ", ptr " + slot + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(ep, fa.elementType(), "ev", fn);
            LlvmValue eStr = emitToString(ev, fn);
            String a1 = fn.nextTemp("a1"), a2 = fn.nextTemp("a2"), ni = fn.nextTemp("ni");
            fn.emit(a1 + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
            fn.emit(a2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a1 + ", " + eStr.typed() + ")");
            cg.arcGen.emitReleaseValue(a1, StringSemanticType.INSTANCE, false, fn);
            if (cg.isRuntimeToStringType(fa.elementType())) {
                cg.arcGen.emitReleaseValue(eStr, fn);
            }
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + a2 + ", ptr " + accSlot);
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            String af = fn.nextTemp("af"), fin = fn.nextTemp("fin");
            fn.emit(af + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + accSlot);
            fn.emit(fin + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + af + ", " + closeB.typed() + ")");
            cg.arcGen.emitReleaseValue(af, StringSemanticType.INSTANCE, false, fn);
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, fin, StringSemanticType.INSTANCE);
        }
        if (TypeCompatibility.isDelegateType(type)) {
            runtime.requirePtrToStr();
            String f = fn.nextTemp("df");
            fn.emit(f + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
            String res = fn.nextTemp("dstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + f + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof OptionalSemanticType(SemanticType inner)) {
            StringGlobal nul = module.internString("null");
            String hv = fn.nextTemp("os.hv");
            String nullLbl = fn.nextLabel("os.null");
            String someLbl = fn.nextLabel("os.some");
            String doneLbl = fn.nextLabel("os.done");
            fn.emit(hv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 0");
            fn.emitTerminator("br i1 " + hv + ", label %" + someLbl + ", label %" + nullLbl);

            fn.startBlock(nullLbl);
            LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(someLbl);
            String iv = fn.nextTemp("os.v");
            fn.emit(iv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
            LlvmValue innerStr = emitToString(new LlvmValue(LlvmTypeMapper.map(inner), iv, inner), fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("ostr");
            fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                    + " ], [ " + innerStr.operand() + ", %" + endBlock + " ]");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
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
            LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(nonNullLbl);
            LlvmValue loaded = cg.loadSlot(val.operand(), target, "rs.val", fn);
            LlvmValue innerStr = emitToString(loaded, fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("rstr");
            fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                    + " ], [ " + innerStr.operand() + ", %" + endBlock + " ]");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
        }
        runtime.requirePtrToStr();
        String res = fn.nextTemp("pstr");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + val.operand() + ")");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
    }
}