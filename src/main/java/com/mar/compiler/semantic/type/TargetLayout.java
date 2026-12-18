package com.mar.compiler.semantic.type;

import java.util.OptionalLong;

public final class TargetLayout {

    public static final TargetLayout DEFAULT_64BIT = new TargetLayout(8, 8, 16, 8);

    private final long pointerSizeBytes;
    private final long pointerAlignBytes;
    private final long stringSizeBytes;
    private final long stringAlignBytes;

    public TargetLayout(
            long pointerSizeBytes,
            long pointerAlignBytes,
            long stringSizeBytes,
            long stringAlignBytes
    ) {
        this.pointerSizeBytes = pointerSizeBytes;
        this.pointerAlignBytes = pointerAlignBytes;
        this.stringSizeBytes = stringSizeBytes;
        this.stringAlignBytes = stringAlignBytes;
    }

    public long pointerSizeBytes() {
        return pointerSizeBytes;
    }

    public boolean isSized(SemanticType type) {
        return sizeOf(type).isPresent();
    }

    public OptionalLong sizeOf(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> p.isVoid() ? OptionalLong.empty() : OptionalLong.of(p.sizeBytes());
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _ ->
                    OptionalLong.of(pointerSizeBytes);
            case SliceSemanticType _ ->
                // { T* ptr, ulong length }
                    OptionalLong.of(pointerSizeBytes + 8L);
            case StringSemanticType _ ->
                    OptionalLong.of(stringSizeBytes);
            case ObjectSemanticType _, NullType _, ErrorType _ ->
                    OptionalLong.empty();
        };
    }

    public OptionalLong alignOf(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> p.isVoid() ? OptionalLong.empty() : OptionalLong.of(p.alignBytes());
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _ ->
                    OptionalLong.of(pointerAlignBytes);
            case SliceSemanticType _ ->
                    OptionalLong.of(Math.max(pointerAlignBytes, 8L));
            case StringSemanticType _ ->
                    OptionalLong.of(stringAlignBytes);
            case ObjectSemanticType _, NullType _, ErrorType _ ->
                    OptionalLong.empty();
        };
    }
}