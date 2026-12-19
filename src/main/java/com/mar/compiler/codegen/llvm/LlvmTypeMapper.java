package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.type.*;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class LlvmTypeMapper {

    public static final String SLICE_LLVM_TYPE = "{ ptr, i64 }";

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
                case BHALF -> "bfloat";
                case FLOAT -> "float";
                case DOUBLE -> "double";
                case DECIMAL -> "fp128";
                case BOOLEAN -> "i1";
                case VOID -> "void";
            };
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _, NullType _ -> "ptr";
            case SliceSemanticType _, StringSemanticType _ -> SLICE_LLVM_TYPE;
            case ObjectSemanticType _, ErrorType _ ->
                    throw new IllegalStateException("Cannot lower non-concrete type to LLVM IR: " + type.displayName());
        };
    }

    public static String zeroValue(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BOOLEAN -> "false";
                case HALF, BHALF, FLOAT, DOUBLE -> "0.0";
                case DECIMAL -> "0xL00000000000000000000000000000000";
                case VOID -> throw new IllegalStateException("void has no zero value");
                default -> "0";
            };
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _, NullType _ -> "null";
            case SliceSemanticType _, StringSemanticType _ -> "zeroinitializer";
            case ObjectSemanticType _, ErrorType _ ->
                    throw new IllegalStateException("No zero value for " + type.displayName());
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
            case HALF, BHALF -> 1;
            case FLOAT -> 2;
            case DOUBLE -> 3;
            case DECIMAL -> 4;
            default -> throw new IllegalArgumentException("Not a floating type: " + type);
        };
    }

    public static String formatFloatConstant(double value, PrimitiveType targetType) {
        return switch (targetType) {
            case DOUBLE -> String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(value));
            case FLOAT -> {
                double widened = (float) value;
                yield String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(widened));
            }
            case HALF, BHALF -> String.format(Locale.ROOT, "0x%016X", Double.doubleToRawLongBits(value));
            case DECIMAL -> "0xL00000000000000000000000000000000";
            default -> throw new IllegalArgumentException("Not a float type: " + targetType);
        };
    }

    public record EncodedBytes(String llvmLiteral, int arrayLength, int utf8ByteLength) {
    }

    public static EncodedBytes encodeUtf8NullTerminated(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 12);
        sb.append("c\"");
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if (unsigned >= 0x20 && unsigned <= 0x7E && unsigned != '"' && unsigned != '\\') {
                sb.append((char) unsigned);
            } else {
                sb.append(String.format(Locale.ROOT, "\\%02X", unsigned));
            }
        }
        sb.append("\\00\"");
        return new EncodedBytes(sb.toString(), bytes.length + 1, bytes.length);
    }
}