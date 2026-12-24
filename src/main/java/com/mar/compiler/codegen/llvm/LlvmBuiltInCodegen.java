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
        PrimitiveType p = psm.owner();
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
            case MIN_NORMAL, NAN, POSITIVE_INFINITY, NEGATIVE_INFINITY ->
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
                case POSITIVE_INFINITY -> "0xH7C00";
                case NEGATIVE_INFINITY -> "0xHFC00";
                default -> throw new IllegalStateException();
            };
            case BHALF -> switch (kind) {
                case MAX_VALUE -> "0xR7F7F";
                case MIN_VALUE -> "0xR0001";
                case MIN_NORMAL -> "0xR0080";
                case NAN -> "0xR7FC0";
                case POSITIVE_INFINITY -> "0xR7F80";
                case NEGATIVE_INFINITY -> "0xRFF80";
                default -> throw new IllegalStateException();
            };
            case FLOAT -> switch (kind) {
                case MAX_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MAX_VALUE, PrimitiveType.FLOAT);
                case MIN_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MIN_VALUE, PrimitiveType.FLOAT);
                case MIN_NORMAL -> LlvmTypeMapper.formatFloatConstant(Float.MIN_NORMAL, PrimitiveType.FLOAT);
                case NAN -> "0x7FF8000000000000";
                case POSITIVE_INFINITY -> "0x7FF0000000000000";
                case NEGATIVE_INFINITY -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DOUBLE -> switch (kind) {
                case MAX_VALUE -> "0x7FEFFFFFFFFFFFFF";
                case MIN_VALUE -> "0x0000000000000001";
                case MIN_NORMAL -> "0x0010000000000000";
                case NAN -> "0x7FF8000000000000";
                case POSITIVE_INFINITY -> "0x7FF0000000000000";
                case NEGATIVE_INFINITY -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DECIMAL -> switch (kind) {
                case MAX_VALUE -> "0xLFFFFFFFFFFFFFFFF7FFEFFFFFFFFFFFF";
                case MIN_VALUE -> "0xL00000000000000010000000000000000";
                case MIN_NORMAL -> "0xL00000000000000000001000000000000";
                case NAN -> "0xL00000000000000007FFF800000000000";
                case POSITIVE_INFINITY -> "0xL00000000000000007FFF000000000000";
                case NEGATIVE_INFINITY -> "0xL0000000000000000FFFF000000000000";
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
        PrimitiveType p = psm.owner();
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
                String posInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.POSITIVE_INFINITY);
                String negInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.NEGATIVE_INFINITY);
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
                        case BHALF, FLOAT -> 8;
                        case DOUBLE -> 11;
                        case DECIMAL -> 15;
                        default -> throw new IllegalStateException();
                    };
                    int fracBits = switch (p) {
                        case HALF -> 10;
                        case BHALF -> 7;
                        case FLOAT -> 23;
                        case DOUBLE -> 52;
                        case DECIMAL -> 112;
                        default -> throw new IllegalStateException();
                    };
                    String bits128 = fn.nextTemp("pfbits");
                    fn.emit(bits128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_IEEE_BITS_FN
                            + "(" + arg.typed() + ", i32 " + expBits + ", i32 " + fracBits + ")");
                    yield switch (p) {
                        case HALF, BHALF -> {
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

    LlvmValue emitBuiltInMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        SemanticType unwrappedObj = rawObjType;
        if (member.autoDereferenced()) {
            unwrappedObj = switch (rawObjType) {
                case PointerSemanticType p -> p.pointee();
                case ManagedRefSemanticType r -> r.target();
                default -> rawObjType;
            };
        }

        // In-place static dummy methods (set / get / toDynamic / isDynamic) operate on the real address, not a copied value!
        if (unwrappedObj instanceof CompositeSemanticType staticDummy && staticDummy.isDummy()
                && (member.kind() == MemberKind.DUMMY_SET
                || member.kind() == MemberKind.DUMMY_GET
                || member.kind() == MemberKind.DUMMY_TO_DYNAMIC
                || member.kind() == MemberKind.DUMMY_IS_DYNAMIC)) {
            return emitStaticDummyAddressMethod(call, mem, member, staticDummy, arguments, ctx);
        }

        LlvmValue obj = cg.eval(mem.object(), ctx);

        if (mem.safe()) {
            SemanticType retType = ((FunctionSemanticType) member.type()).returnType();
            return cg.emitSafeNullGuard(obj, retType, "safe.call", fn, () -> {
                LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
                return invokeBuiltInMethod(call, recv, member.kind(), arguments, ctx);
            });
        }
        return invokeBuiltInMethod(call, autoDerefIfNeeded(obj, member, fn), member.kind(), arguments, ctx);
    }

    private LlvmValue emitStaticDummyAddressMethod(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            CompositeSemanticType sd,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        if (member.kind() == MemberKind.DUMMY_IS_DYNAMIC) {
            cg.eval(mem.object(), ctx);
            return new LlvmValue("i1", "false", PrimitiveType.BOOLEAN);
        }
        if (mem.safe()) {
            LlvmValue ptrObj = cg.eval(mem.object(), ctx);
            SemanticType retType = ((FunctionSemanticType) member.type()).returnType();
            return cg.emitSafeNullGuard(ptrObj, retType, "safe.sdcall", fn,
                    () -> invokeStaticDummyAddressMethod(call, sd, ptrObj.operand(), member.kind(), arguments, ctx));
        }
        String objPtr = cg.emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
        return invokeStaticDummyAddressMethod(call, sd, objPtr, member.kind(), arguments, ctx);
    }

    private LlvmValue invokeStaticDummyAddressMethod(
            CallExpression call,
            CompositeSemanticType sd,
            String objPtr,
            MemberKind kind,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        cg.dummyGen.ensureStaticDummyDescriptorDeclared(sd);
        String descGlobal = "@" + NameMangler.mangleDummyDesc(sd);
        return switch (kind) {
            case DUMMY_TO_DYNAMIC -> {
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("sd2dyn");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.STATIC_DUMMY_TO_DYNAMIC_FN
                        + "(ptr " + descGlobal + ", ptr " + objPtr + ")");
                yield new LlvmValue("ptr", res, DummySemanticType.INSTANCE);
            }
            case DUMMY_GET -> {
                runtime.requireStaticDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("sdget");
                fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STATIC_DUMMY_GET_FN
                        + "(ptr " + descGlobal + ", ptr " + objPtr + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
            }
            case DUMMY_SET -> {
                runtime.requireStaticDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = cg.eval(arguments.get(1), ctx);
                SemanticType boxType = model.getDummySetValueType(call).orElse(valArg.semanticType());
                LlvmValue boxed = cg.dummyGen.emitBoxDynamicValue(valArg, boxType, fn);
                String res = fn.nextTemp("sdset");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.STATIC_DUMMY_SET_FN
                        + "(ptr " + descGlobal + ", ptr " + objPtr + ", " + nameArg.typed() + ", " + boxed.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            default -> throw new IllegalStateException("Unexpected static dummy address method: " + kind);
        };
    }

    private LlvmValue invokeBuiltInMethod(
            CallExpression call,
            LlvmValue recv,
            MemberKind kind,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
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
            case BUILTIN_EQUALS -> {
                SemanticType eqTarget = recv.semanticType() instanceof DummySemanticType
                        ? DummySemanticType.SEALED_CONST
                        : recv.semanticType();
                LlvmValue arg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), eqTarget, fn);
                yield cg.opGen.emitEqualityComparison(recv, arg, false, fn);
            }
            case BUILTIN_HASH_CODE -> emitHashCode(recv, fn);
            case BUILTIN_TO_STRING -> emitToString(recv, fn);
            case LENGTH_INT -> {
                runtime.requireLenToInt();
                String len = fn.nextTemp("len");
                String res = fn.nextTemp("ilen");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_INT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.INT);
            }
            case DUMMY_HAS -> {
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    cg.dummyGen.ensureStaticDummyDescriptorDeclared(sd);
                    String res = fn.nextTemp("sdhas");
                    fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.STATIC_DUMMY_HAS_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", " + nameArg.typed() + ")");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dhas");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_HAS_FN + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_TYPE_OF -> {
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    cg.dummyGen.ensureStaticDummyDescriptorDeclared(sd);
                    String res = fn.nextTemp("sdtof");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STATIC_DUMMY_TYPE_OF_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", " + nameArg.typed() + ")");
                    yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dtof");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_TYPE_OF_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case DUMMY_GET -> {
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    cg.dummyGen.ensureStaticDummyDescriptorDeclared(sd);
                    String slot = cg.spillToTempSlot(recv, fn);
                    String res = fn.nextTemp("sdget");
                    fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STATIC_DUMMY_GET_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", ptr " + slot + ", " + nameArg.typed() + ")");
                    yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dget");
                fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
            }
            case DUMMY_IS_DYNAMIC -> {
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
            case DUMMY_SET -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = cg.opGen.convertValue(cg.eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = cg.eval(arguments.get(1), ctx);
                SemanticType boxType = model.getDummySetValueType(call).orElse(valArg.semanticType());
                LlvmValue boxed = cg.dummyGen.emitBoxDynamicValue(valArg, boxType, fn);
                boolean allowCreate = !(recv.semanticType() instanceof DummySemanticType dt && dt.isSealed());
                String res = fn.nextTemp("dset");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ", i1 " + allowCreate + ")");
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
            case LENGTH_UINT -> {
                runtime.requireLenToUint();
                String len = fn.nextTemp("len");
                String res = fn.nextTemp("ulen");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_UINT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.UINT);
            }
            default -> throw new IllegalStateException("Unexpected built-in method: " + kind);
        };
    }

    LlvmValue emitHashCode(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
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
                        fn.emit(b128 + " = bitcast fp128 " + canon + " to i128");
                        yield fold128To64(b128, fn);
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
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireDynValToStr();
            String res = fn.nextTemp("dvstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DYN_VAL_TO_STR_FN + "(" + val.typed() + ")");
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
        if (type instanceof SliceSemanticType) {
            runtime.requireSliceToStr();
            String res = fn.nextTemp("slstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.SLICE_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (TypeCompatibility.isDelegateType(type)) {
            runtime.requirePtrToStr();
            String f = fn.nextTemp("df");
            fn.emit(f + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
            String res = fn.nextTemp("dstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + f + ")");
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