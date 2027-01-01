package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.List;
import java.util.Optional;

/**
 * Registry and signature validator for compiler-recognized {@code @Intrinsic("...")}
 * functions (LLVM bitwise intrinsics and portable SIMD vector intrinsics).
 */
public final class IntrinsicRegistry {

    public record VectorShape(CompositeSemanticType structType, PrimitiveType elementType, int lanes) {
        public String llvmVectorType() {
            return "<" + lanes + " x " + llvmScalarType(elementType) + ">";
        }

        public String llvmIntrinsicTypeSuffix() {
            return "v" + lanes + llvmIntrinsicScalarSuffix(elementType);
        }

        public int elementBits() {
            return switch (elementType) {
                case BYTE, UBYTE -> 8;
                case SHORT, USHORT -> 16;
                case INT, UINT, FLOAT -> 32;
                case LONG, ULONG, DOUBLE -> 64;
                default -> throw new IllegalStateException("Unsupported SIMD element type: " + elementType);
            };
        }
    }

    private IntrinsicRegistry() {
    }

    public static String llvmScalarType(PrimitiveType pt) {
        return switch (pt) {
            case BYTE, UBYTE -> "i8";
            case SHORT, USHORT -> "i16";
            case INT, UINT -> "i32";
            case LONG, ULONG -> "i64";
            case CENT, UCENT -> "i128";
            case FLOAT -> "float";
            case DOUBLE -> "double";
            default -> throw new IllegalStateException("Unsupported intrinsic scalar type: " + pt);
        };
    }

    public static String llvmIntrinsicScalarSuffix(PrimitiveType pt) {
        return switch (pt) {
            case BYTE, UBYTE -> "i8";
            case SHORT, USHORT -> "i16";
            case INT, UINT -> "i32";
            case LONG, ULONG -> "i64";
            case CENT, UCENT -> "i128";
            case FLOAT -> "f32";
            case DOUBLE -> "f64";
            default -> throw new IllegalStateException("Unsupported intrinsic scalar type: " + pt);
        };
    }

    /**
     * Extracts SIMD vector geometry from a Mar value struct whose single instance field
     * is a fixed-size primitive array {@code T[N]} with power-of-2 lane count {@code 2..32}.
     */
    public static Optional<VectorShape> extractVectorShape(SemanticType type) {
        SemanticType u = QualifiedSemanticType.unwrap(type);
        if (!(u instanceof CompositeSemanticType comp) || !comp.isStruct()) {
            return Optional.empty();
        }
        List<FieldSymbol> fields = comp.instanceFields();
        if (fields.size() != 1) {
            return Optional.empty();
        }
        SemanticType fType = QualifiedSemanticType.unwrap(fields.getFirst().type());
        if (!(fType instanceof FixedArraySemanticType(SemanticType elem, long len))) {
            return Optional.empty();
        }
        SemanticType elemU = QualifiedSemanticType.unwrap(elem);
        if (!(elemU instanceof PrimitiveType pt)) {
            return Optional.empty();
        }
        boolean supportedElem = switch (pt) {
            case BYTE, UBYTE, SHORT, USHORT, INT, UINT, LONG, ULONG, FLOAT, DOUBLE -> true;
            default -> false;
        };
        if (!supportedElem) {
            return Optional.empty();
        }
        if (len < 2 || len > 32 || (len & (len - 1)) != 0) {
            return Optional.empty();
        }
        return Optional.of(new VectorShape(comp, pt, (int) len));
    }

    /**
     * Validates an intrinsic name and its Mar function signature.
     *
     * @return {@link Optional#empty()} if valid, or a diagnostic error message if invalid.
     */
    public static Optional<String> validate(String name, FunctionSemanticType sig) {
        if (name == null || name.isBlank()) {
            return Optional.of("Intrinsic name must be a non-empty string literal.");
        }
        if (sig.variadic()) {
            return Optional.of("Intrinsic '" + name + "' cannot be variadic.");
        }
        List<SemanticType> params = sig.parameterTypes();
        SemanticType ret = QualifiedSemanticType.unwrap(sig.returnType());

        return switch (name) {
            case "mar.is_unsafe" -> {
                if (!params.isEmpty() || !ret.isBoolean()) {
                    yield Optional.of("Intrinsic 'mar.is_unsafe' requires signature '() -> boolean'.");
                }
                yield Optional.empty();
            }
            case "mar.embed_bytes" -> {
                if (params.size() != 1 || QualifiedSemanticType.unwrap(params.getFirst()) != StringSemanticType.INSTANCE) {
                    yield Optional.of("Intrinsic 'mar.embed_bytes' requires signature '(string) -> Slice<const ubyte>'.");
                }
                if (!(ret instanceof SliceViewSemanticType(SemanticType elem))
                        || !QualifiedSemanticType.isConst(elem)
                        || QualifiedSemanticType.unwrap(elem) != PrimitiveType.UBYTE) {
                    yield Optional.of("Intrinsic 'mar.embed_bytes' requires return type 'Slice<const ubyte>'.");
                }
                yield Optional.empty();
            }
            case "mar.embed_string" -> {
                if (params.size() != 1
                        || QualifiedSemanticType.unwrap(params.getFirst()) != StringSemanticType.INSTANCE
                        || ret != StringSemanticType.INSTANCE) {
                    yield Optional.of("Intrinsic 'mar.embed_string' requires signature '(string) -> string'.");
                }
                yield Optional.empty();
            }
            case "mar.embed_dir" -> {
                if (params.size() != 1 || QualifiedSemanticType.unwrap(params.getFirst()) != StringSemanticType.INSTANCE) {
                    yield Optional.of("Intrinsic 'mar.embed_dir' requires signature '(string) -> Slice<const EmbeddedEntry>'.");
                }
                if (!(ret instanceof SliceViewSemanticType(SemanticType elem))
                        || !QualifiedSemanticType.isConst(elem)
                        || !(QualifiedSemanticType.unwrap(elem) instanceof CompositeSemanticType comp)
                        || !comp.isStruct()
                        || !"EmbeddedEntry".equals(comp.name())) {
                    yield Optional.of("Intrinsic 'mar.embed_dir' requires return type 'Slice<const EmbeddedEntry>'.");
                }
                yield Optional.empty();
            }
            case "mar.embed_fs" -> {
                if (params.size() != 1 || QualifiedSemanticType.unwrap(params.getFirst()) != StringSemanticType.INSTANCE) {
                    yield Optional.of("Intrinsic 'mar.embed_fs' requires signature '(string) -> EmbeddedFileSystem'.");
                }
                if (!(ret instanceof CompositeSemanticType cls) || !cls.isClass()) {
                    yield Optional.of("Intrinsic 'mar.embed_fs' must return a class type (such as 'EmbeddedFileSystem').");
                }
                yield Optional.empty();
            }
            case "llvm.bswap" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'llvm.bswap' expects 1 parameter.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!(p0 instanceof PrimitiveType pt) || !isBswapInt(pt) || !ret.equals(pt)) {
                    yield Optional.of("Intrinsic 'llvm.bswap' requires signature '(T) -> T' for 16/32/64/128-bit integer T.");
                }
                yield Optional.empty();
            }
            case "llvm.ctpop", "llvm.ctlz", "llvm.cttz" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic '" + name + "' expects 1 parameter.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!(p0 instanceof PrimitiveType pt) || !pt.isInteger()) {
                    yield Optional.of("Intrinsic '" + name + "' requires an integer parameter.");
                }
                if (!(ret instanceof PrimitiveType rpt) || !(rpt.equals(pt) || rpt == PrimitiveType.UINT || rpt == PrimitiveType.INT)) {
                    yield Optional.of("Intrinsic '" + name + "' requires return type 'uint', 'int', or the parameter type.");
                }
                yield Optional.empty();
            }
            case "llvm.bitreverse" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'llvm.bitreverse' expects 1 parameter.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!(p0 instanceof PrimitiveType pt) || !pt.isInteger() || !ret.equals(pt)) {
                    yield Optional.of("Intrinsic 'llvm.bitreverse' requires signature '(T) -> T' for integer T.");
                }
                yield Optional.empty();
            }
            case "llvm.fshl", "llvm.fshr" -> {
                if (params.size() != 3) {
                    yield Optional.of("Intrinsic '" + name + "' expects 3 parameters.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.get(0));
                SemanticType p1 = QualifiedSemanticType.unwrap(params.get(1));
                SemanticType p2 = QualifiedSemanticType.unwrap(params.get(2));
                if (!(p0 instanceof PrimitiveType pt) || !pt.isInteger() || !p1.equals(pt) || !p2.equals(pt) || !ret.equals(pt)) {
                    yield Optional.of("Intrinsic '" + name + "' requires signature '(T, T, T) -> T' for integer T.");
                }
                yield Optional.empty();
            }
            case "simd.load" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.load' expects 1 pointer parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty()) {
                    yield Optional.of("Intrinsic 'simd.load' must return a SIMD vector struct.");
                }
                VectorShape shape = shapeOpt.get();
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!(p0 instanceof PointerSemanticType(SemanticType pointee))
                        || !QualifiedSemanticType.unwrap(pointee).equals(shape.elementType())) {
                    yield Optional.of("Intrinsic 'simd.load' parameter must be a pointer to '" + shape.elementType().displayName() + "'.");
                }
                yield Optional.empty();
            }
            case "simd.store" -> {
                if (params.size() != 2 || !ret.isVoid()) {
                    yield Optional.of("Intrinsic 'simd.store' expects signature '(T*, V) -> void'.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(params.get(1));
                if (shapeOpt.isEmpty()) {
                    yield Optional.of("Intrinsic 'simd.store' second parameter must be a SIMD vector struct.");
                }
                VectorShape shape = shapeOpt.get();
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!(p0 instanceof PointerSemanticType(SemanticType pointee))
                        || QualifiedSemanticType.isConst(pointee)
                        || !QualifiedSemanticType.unwrap(pointee).equals(shape.elementType())) {
                    yield Optional.of("Intrinsic 'simd.store' first parameter must be a mutable pointer to '" + shape.elementType().displayName() + "'.");
                }
                yield Optional.empty();
            }
            case "simd.splat" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.splat' expects 1 scalar parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty()) {
                    yield Optional.of("Intrinsic 'simd.splat' must return a SIMD vector struct.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.getFirst());
                if (!p0.equals(shapeOpt.get().elementType())) {
                    yield Optional.of("Intrinsic 'simd.splat' parameter must match vector lane type '" + shapeOpt.get().elementType().displayName() + "'.");
                }
                yield Optional.empty();
            }
            case "simd.add", "simd.sub", "simd.mul", "simd.div", "simd.min", "simd.max" ->
                    validateBinaryVectorOp(name, params, ret, false, false);
            case "simd.add_sat", "simd.sub_sat", "simd.and", "simd.or", "simd.xor" ->
                    validateBinaryVectorOp(name, params, ret, true, false);
            case "simd.neg" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.neg' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !QualifiedSemanticType.unwrap(params.getFirst()).equals(ret)) {
                    yield Optional.of("Intrinsic 'simd.neg' requires signature '(V) -> V'.");
                }
                PrimitiveType et = shapeOpt.get().elementType();
                if (!et.isSignedInteger() && !et.isFloating()) {
                    yield Optional.of("Intrinsic 'simd.neg' requires signed integer or floating-point SIMD lanes.");
                }
                yield Optional.empty();
            }
            case "simd.abs" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.abs' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !QualifiedSemanticType.unwrap(params.getFirst()).equals(ret)) {
                    yield Optional.of("Intrinsic 'simd.abs' requires signature '(V) -> V'.");
                }
                PrimitiveType et = shapeOpt.get().elementType();
                if (!et.isSignedInteger() && !et.isFloating()) {
                    yield Optional.of("Intrinsic 'simd.abs' requires signed integer or floating-point SIMD lanes.");
                }
                yield Optional.empty();
            }
            case "simd.not" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.not' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !QualifiedSemanticType.unwrap(params.getFirst()).equals(ret)
                        || !shapeOpt.get().elementType().isInteger()) {
                    yield Optional.of("Intrinsic 'simd.not' requires signature '(V) -> V' for integer SIMD vector V.");
                }
                yield Optional.empty();
            }
            case "simd.sqrt" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.sqrt' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !QualifiedSemanticType.unwrap(params.getFirst()).equals(ret)
                        || !shapeOpt.get().elementType().isFloating()) {
                    yield Optional.of("Intrinsic 'simd.sqrt' requires signature '(V) -> V' for floating-point SIMD vector V.");
                }
                yield Optional.empty();
            }
            case "simd.fma" -> {
                if (params.size() != 3) {
                    yield Optional.of("Intrinsic 'simd.fma' expects 3 vector parameters.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !shapeOpt.get().elementType().isFloating()
                        || !QualifiedSemanticType.unwrap(params.get(0)).equals(ret)
                        || !QualifiedSemanticType.unwrap(params.get(1)).equals(ret)
                        || !QualifiedSemanticType.unwrap(params.get(2)).equals(ret)) {
                    yield Optional.of("Intrinsic 'simd.fma' requires signature '(V, V, V) -> V' for floating-point SIMD vector V.");
                }
                yield Optional.empty();
            }
            case "simd.shl", "simd.shr", "simd.shl_unchecked", "simd.shr_unchecked" -> {
                if (params.size() != 2) {
                    yield Optional.of("Intrinsic '" + name + "' expects signature '(V, uint) -> V'.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty() || !shapeOpt.get().elementType().isInteger()
                        || !QualifiedSemanticType.unwrap(params.get(0)).equals(ret)
                        || !QualifiedSemanticType.unwrap(params.get(1)).equals(PrimitiveType.UINT)) {
                    yield Optional.of("Intrinsic '" + name + "' requires signature '(V, uint) -> V' for integer SIMD vector V.");
                }
                yield Optional.empty();
            }
            case "simd.cmpeq_mask", "simd.cmpne_mask", "simd.cmplt_mask",
                 "simd.cmple_mask", "simd.cmpgt_mask", "simd.cmpge_mask" -> {
                if (params.size() != 2 || !ret.equals(PrimitiveType.UINT)) {
                    yield Optional.of("Intrinsic '" + name + "' expects signature '(V, V) -> uint'.");
                }
                SemanticType p0 = QualifiedSemanticType.unwrap(params.get(0));
                SemanticType p1 = QualifiedSemanticType.unwrap(params.get(1));
                if (extractVectorShape(p0).isEmpty() || !p0.equals(p1)) {
                    yield Optional.of("Intrinsic '" + name + "' parameters must be matching SIMD vector structs.");
                }
                yield Optional.empty();
            }
            case "simd.select_mask" -> {
                if (params.size() != 3) {
                    yield Optional.of("Intrinsic 'simd.select_mask' expects signature '(uint, V, V) -> V'.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(ret);
                if (shapeOpt.isEmpty()
                        || !QualifiedSemanticType.unwrap(params.get(0)).equals(PrimitiveType.UINT)
                        || !QualifiedSemanticType.unwrap(params.get(1)).equals(ret)
                        || !QualifiedSemanticType.unwrap(params.get(2)).equals(ret)) {
                    yield Optional.of("Intrinsic 'simd.select_mask' requires signature '(uint, V, V) -> V'.");
                }
                yield Optional.empty();
            }
            case "simd.reduce_add", "simd.reduce_min", "simd.reduce_max" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic '" + name + "' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(params.getFirst());
                if (shapeOpt.isEmpty() || !ret.equals(shapeOpt.get().elementType())) {
                    yield Optional.of("Intrinsic '" + name + "' requires signature '(V) -> T' where T is the lane type of V.");
                }
                yield Optional.empty();
            }
            case "simd.reduce_and", "simd.reduce_or", "simd.reduce_xor" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic '" + name + "' expects 1 vector parameter.");
                }
                Optional<VectorShape> shapeOpt = extractVectorShape(params.getFirst());
                if (shapeOpt.isEmpty() || !shapeOpt.get().elementType().isInteger()
                        || !ret.equals(shapeOpt.get().elementType())) {
                    yield Optional.of("Intrinsic '" + name + "' requires signature '(V) -> T' for integer SIMD vector V.");
                }
                yield Optional.empty();
            }
            case "simd.reverse" -> {
                if (params.size() != 1) {
                    yield Optional.of("Intrinsic 'simd.reverse' expects 1 vector parameter.");
                }
                if (extractVectorShape(ret).isEmpty() || !QualifiedSemanticType.unwrap(params.getFirst()).equals(ret)) {
                    yield Optional.of("Intrinsic 'simd.reverse' requires signature '(V) -> V'.");
                }
                yield Optional.empty();
            }
            default -> Optional.of("Unknown compiler intrinsic '@Intrinsic(\"" + name + "\")'.");
        };
    }

    private static Optional<String> validateBinaryVectorOp(
            String name,
            List<SemanticType> params,
            SemanticType ret,
            boolean intOnly,
            boolean floatOnly
    ) {
        if (params.size() != 2) {
            return Optional.of("Intrinsic '" + name + "' expects 2 vector parameters.");
        }
        Optional<VectorShape> shapeOpt = extractVectorShape(ret);
        if (shapeOpt.isEmpty()
                || !QualifiedSemanticType.unwrap(params.get(0)).equals(ret)
                || !QualifiedSemanticType.unwrap(params.get(1)).equals(ret)) {
            return Optional.of("Intrinsic '" + name + "' requires signature '(V, V) -> V' for a SIMD vector struct V.");
        }
        PrimitiveType et = shapeOpt.get().elementType();
        if (intOnly && !et.isInteger()) {
            return Optional.of("Intrinsic '" + name + "' requires an integer SIMD vector type.");
        }
        if (floatOnly && !et.isFloating()) {
            return Optional.of("Intrinsic '" + name + "' requires a floating-point SIMD vector type.");
        }
        return Optional.empty();
    }

    private static boolean isBswapInt(PrimitiveType pt) {
        return switch (pt) {
            case SHORT, USHORT, INT, UINT, LONG, ULONG, CENT, UCENT -> true;
            default -> false;
        };
    }
}
