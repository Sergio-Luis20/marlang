package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.type.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

public final class LlvmTypeMapper {

    public static final String SLICE_LLVM_TYPE = "{ ptr, i64 }";
    public static final String SLICE_VIEW_LLVM_TYPE = "{ ptr, i64, ptr }";
    public static final String IFACE_LLVM_TYPE = "{ ptr, ptr }";
    public static final String DELEGATE_LLVM_TYPE = "{ ptr, ptr }";
    public static final String TYPEINFO_LLVM_TYPE = "%__mar_typeinfo";
    public static final String IFACE_ENTRY_LLVM_TYPE = "%__mar_iface_entry";
    public static final String ATTR_ENTRY_LLVM_TYPE = "%__mar_attr_entry";
    public static final String DYN_VAL_LLVM_TYPE = "%__mar_dyn_val";
    public static final String DYN_ENTRY_LLVM_TYPE = "%__mar_dyn_entry";
    public static final String DYN_DUMMY_LLVM_TYPE = "%__mar_dyn_dummy";
    public static final String DYN_SLICE_DESC_LLVM_TYPE = "%__mar_dyn_slice_desc";
    public static final String STATIC_DUMMY_FIELD_LLVM_TYPE = "%__mar_static_dummy_field";
    public static final String STATIC_DUMMY_DESC_LLVM_TYPE = "%__mar_static_dummy_desc";

    private LlvmTypeMapper() {
    }

    public static String map(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BYTE, UBYTE -> "i8";
                case SHORT, USHORT -> "i16";
                case INT, UINT, CHAR -> "i32";
                case LONG, ULONG -> "i64";
                case CENT, UCENT -> "i128";
                case HALF -> "half";
                case FLOAT -> "float";
                case DOUBLE -> "double";
                case DECIMAL -> "fp128";
                case BOOLEAN -> "i1";
                case VOID -> "void";
            };
            case ManagedRefSemanticType ref ->
                    ref.target() instanceof FunctionSemanticType ? DELEGATE_LLVM_TYPE : "ptr";
            case PointerSemanticType _, FunctionSemanticType _,
                 ObjectSemanticType _, NullType _ -> "ptr";
            case SliceSemanticType _, StringSemanticType _ -> SLICE_LLVM_TYPE;
            case RectangularArraySemanticType rect -> "{ ptr, [" + rect.rank() + " x i64] }";
            case SliceViewSemanticType _ -> SLICE_VIEW_LLVM_TYPE;
            case FixedArraySemanticType fa -> "[" + fa.length() + " x " + map(fa.elementType()) + "]";
            case CompositeSemanticType c -> switch (c.kind()) {
                case CLASS, DUMMY -> "ptr";
                case INTERFACE -> IFACE_LLVM_TYPE;
                case STRUCT, UNION -> c.llvmTypeName();
                case ENUM -> map(c.enumBackingType());
                case ANNOTATION -> throw new IllegalStateException(
                        "Annotation type cannot be lowered to LLVM IR: " + c.displayName()
                );
            };
            case QualifiedSemanticType q -> map(q.innerType());
            case OptionalSemanticType opt -> "{ i1, " + map(opt.innerType()) + " }";
            case DummySemanticType _, TypeSemanticType _ -> "ptr";
            case DynamicValueType _ -> DYN_VAL_LLVM_TYPE;
            case StructuralDummyType sd -> {
                if (sd.fields().isEmpty()) {
                    yield "{ i8 }";
                }
                StringBuilder sb = new StringBuilder("{ ");
                for (int i = 0; i < sd.fields().size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(map(sd.fields().get(i).type()));
                }
                sb.append(" }");
                yield sb.toString();
            }
            case ErrorType _ ->
                    throw new IllegalStateException("Cannot lower error type to LLVM IR.");
        };
    }

    public static String zeroValue(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BOOLEAN -> "false";
                case HALF, FLOAT, DOUBLE -> "0.0";
                case DECIMAL -> "0xL00000000000000000000000000000000";
                case VOID -> throw new IllegalStateException("void has no zero value");
                default -> "0";
            };
            case ManagedRefSemanticType ref ->
                    ref.target() instanceof FunctionSemanticType ? "zeroinitializer" : "null";
            case PointerSemanticType _, FunctionSemanticType _,
                 ObjectSemanticType _, NullType _ -> "null";
            case SliceSemanticType _, StringSemanticType _,
                 SliceViewSemanticType _, FixedArraySemanticType _, RectangularArraySemanticType _ -> "zeroinitializer";
            case CompositeSemanticType c -> (c.isClass() || c.isDummy()) ? "null" : (c.isEnum() ? "0" : "zeroinitializer");
            case QualifiedSemanticType q -> zeroValue(q.innerType());
            case OptionalSemanticType _ -> "zeroinitializer";
            case DummySemanticType _, TypeSemanticType _ -> "null";
            case DynamicValueType _, StructuralDummyType _ -> "zeroinitializer";
            case ErrorType _ ->
                    throw new IllegalStateException("No zero value for error type");
        };
    }

    public static int intBitWidth(PrimitiveType type) {
        return switch (type) {
            case BOOLEAN -> 1;
            case BYTE, UBYTE -> 8;
            case SHORT, USHORT -> 16;
            case INT, UINT, CHAR -> 32;
            case LONG, ULONG -> 64;
            case CENT, UCENT -> 128;
            default -> throw new IllegalArgumentException("Not an integer/char/boolean type: " + type);
        };
    }

    public static int floatRank(PrimitiveType type) {
        return switch (type) {
            case HALF -> 1;
            case FLOAT -> 2;
            case DOUBLE -> 3;
            case DECIMAL -> 4;
            default -> throw new IllegalArgumentException("Not a floating type: " + type);
        };
    }

    public static String formatFloatConstant(
            DecodedLiteral.FloatLiteral literal,
            PrimitiveType targetType,
            boolean negated
    ) {
        return IeeeFloatCodec.encode(literal.rawText(), literal.isHexFloat(), targetType, negated).toLlvmHex();
    }

    public static String formatFloatConstant(double value, PrimitiveType targetType) {
        return switch (targetType) {
            case DOUBLE -> String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(value));
            case FLOAT -> {
                double widened = (float) value;
                yield String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(widened));
            }
            case HALF -> String.format(Locale.ROOT, "0xH%04X", Float.floatToFloat16((float) value) & 0xFFFF);
            case DECIMAL -> doubleToFp128Hex(value);
            default -> throw new IllegalArgumentException("Not a float type: " + targetType);
        };
    }

    private static String doubleToFp128Hex(double value) {
        long bits = Double.doubleToRawLongBits(value);
        long sign = (bits >>> 63) & 1L;
        int exp64 = (int) ((bits >>> 52) & 0x7FFL);
        long frac64 = bits & 0x000F_FFFF_FFFF_FFFFL;

        long hi;
        long lo;
        if (exp64 == 0) {
            if (frac64 == 0) {
                hi = sign << 63;
                lo = 0L;
            } else {
                int shift = Long.numberOfLeadingZeros(frac64) - 11;
                long normFrac = (frac64 << shift) & 0x000F_FFFF_FFFF_FFFFL;
                int exp128 = 15361 - shift;
                hi = (sign << 63) | ((long) exp128 << 48) | (normFrac >>> 4);
                lo = (normFrac & 0xFL) << 60;
            }
        } else if (exp64 == 0x7FF) {
            hi = (sign << 63) | (0x7FFFL << 48) | (frac64 >>> 4);
            lo = (frac64 & 0xFL) << 60;
        } else {
            int exp128 = exp64 + 15360;
            hi = (sign << 63) | ((long) exp128 << 48) | (frac64 >>> 4);
            lo = (frac64 & 0xFL) << 60;
        }
        return String.format(Locale.ROOT, "0xL%016X%016X", lo, hi);
    }

    public static String defineEnumDataType(CompositeSemanticType enumType) {
        StringBuilder sb = new StringBuilder(enumType.enumDataLlvmTypeName())
                .append(" = type { ")
                .append(map(enumType.enumBackingType()));
        for (FieldSymbol field : enumType.instanceFields()) {
            sb.append(", ").append(map(field.type()));
        }
        sb.append(" }");
        return sb.toString();
    }

    public static String defineCompositeType(CompositeSemanticType composite) {
        String open = composite.isPacked() ? " = type <{ " : " = type { ";
        String close = composite.isPacked() ? " }>" : " }";

        if (composite.isClass() || composite.isDummy()) {
            List<FieldSymbol> allFields = composite.allInstanceFields();
            StringBuilder sb = new StringBuilder(composite.llvmTypeName()).append(open).append("ptr");
            for (FieldSymbol field : allFields) {
                sb.append(", ").append(map(field.type()));
            }
            sb.append(close);
            return sb.toString();
        }

        if (composite.isStruct()) {
            var fields = composite.instanceFields();
            if (fields.isEmpty()) {
                return composite.llvmTypeName() + open + "i8" + close;
            }
            StringBuilder sb = new StringBuilder(composite.llvmTypeName()).append(open);
            for (int i = 0; i < fields.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(map(fields.get(i).type()));
            }
            sb.append(close);
            return sb.toString();
        }

        // Union: usa array da unidade de maior alinhamento para preservar tamanho e alinhamento exatos no LLVM.
        long align = composite.alignBytes();
        long size = composite.sizeBytes();
        String unitType = switch ((int) align) {
            case 16 -> "<2 x i64>";
            case 8 -> "i64";
            case 4 -> "i32";
            case 2 -> "i16";
            default -> "i8";
        };
        long unitBytes = (align == 16 || align == 8 || align == 4 || align == 2) ? align : 1L;
        long count = Math.max(1L, size / unitBytes);
        return composite.llvmTypeName() + " = type { [" + count + " x " + unitType + "] }";
    }

    public record EncodedBytes(String llvmLiteral, int arrayLength, int utf8ByteLength) {
    }

    public static EncodedBytes encodeUtf8NullTerminated(String text) {
        return encodeBytesNullTerminated(text.getBytes(StandardCharsets.UTF_8));
    }

    public static EncodedBytes encodeBytesNullTerminated(byte[] bytes) {
        return encodeBytesInternal(bytes, true);
    }

    public static EncodedBytes encodeRawBytes(byte[] bytes) {
        return encodeBytesInternal(bytes, false);
    }

    private static EncodedBytes encodeBytesInternal(byte[] bytes, boolean nullTerminated) {
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        sb.append("c\"");
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if (unsigned >= 0x20 && unsigned <= 0x7E && unsigned != '"' && unsigned != '\\') {
                sb.append((char) unsigned);
            } else {
                sb.append(String.format(Locale.ROOT, "\\%02X", unsigned));
            }
        }
        if (nullTerminated) {
            sb.append("\\00");
        }
        sb.append('"');
        int arrayLen = nullTerminated ? bytes.length + 1 : bytes.length;
        return new EncodedBytes(sb.toString(), arrayLen, bytes.length);
    }
}