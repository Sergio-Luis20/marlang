package com.mar.compiler.semantic.type;

import com.mar.compiler.semantic.symbol.FieldSymbol;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

public final class TargetLayout {

    public static final TargetLayout DEFAULT_64BIT = new TargetLayout(8, 8, 16, 8);

    private final long pointerSizeBytes;
    private final long pointerAlignBytes;
    private final long stringSizeBytes;
    private final long stringAlignBytes;
    private final TargetPlatform platform;

    public TargetLayout(
            long pointerSizeBytes,
            long pointerAlignBytes,
            long stringSizeBytes,
            long stringAlignBytes
    ) {
        this(pointerSizeBytes, pointerAlignBytes, stringSizeBytes, stringAlignBytes, TargetPlatform.hostDefault());
    }

    public TargetLayout(
            long pointerSizeBytes,
            long pointerAlignBytes,
            long stringSizeBytes,
            long stringAlignBytes,
            TargetPlatform platform
    ) {
        this.pointerSizeBytes = pointerSizeBytes;
        this.pointerAlignBytes = pointerAlignBytes;
        this.stringSizeBytes = stringSizeBytes;
        this.stringAlignBytes = stringAlignBytes;
        this.platform = Objects.requireNonNull(platform, "platform cannot be null");
    }

    public static TargetLayout forPlatform(TargetPlatform platform) {
        return new TargetLayout(8, 8, 16, 8, platform);
    }

    public TargetLayout withPlatform(TargetPlatform platform) {
        return new TargetLayout(pointerSizeBytes, pointerAlignBytes, stringSizeBytes, stringAlignBytes, platform);
    }

    public TargetPlatform platform() {
        return platform;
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
            case PointerSemanticType _, FunctionSemanticType _ ->
                    OptionalLong.of(pointerSizeBytes);
            case ManagedRefSemanticType ref ->
                    OptionalLong.of(ref.target() instanceof FunctionSemanticType ? pointerSizeBytes * 2L : pointerSizeBytes);
            case SliceSemanticType _ ->
                    OptionalLong.of(pointerSizeBytes + 8L);
            case RectangularArraySemanticType rect ->
                    OptionalLong.of(pointerSizeBytes + 8L * rect.rank());
            case SliceViewSemanticType _ ->
                    OptionalLong.of(pointerSizeBytes * 2L + 8L);
            case FixedArraySemanticType fa -> {
                OptionalLong elemSize = sizeOf(fa.elementType());
                if (elemSize.isEmpty()) {
                    yield OptionalLong.empty();
                }
                try {
                    yield OptionalLong.of(Math.multiplyExact(elemSize.getAsLong(), fa.length()));
                } catch (ArithmeticException ex) {
                    yield OptionalLong.empty();
                }
            }
            case StringSemanticType _ ->
                    OptionalLong.of(stringSizeBytes);
            case CompositeSemanticType c -> switch (c.kind()) {
                case CLASS, DUMMY -> OptionalLong.of(pointerSizeBytes);
                case INTERFACE -> OptionalLong.of(pointerSizeBytes * 2L);
                case ANNOTATION -> OptionalLong.empty();
                case ENUM -> OptionalLong.of(c.enumBackingType().sizeBytes());
                case STRUCT, UNION -> c.isLayoutComputed() && !c.isLayoutInvalid()
                        ? OptionalLong.of(c.sizeBytes())
                        : OptionalLong.empty();
            };
            case QualifiedSemanticType q -> sizeOf(q.innerType());
            case OptionalSemanticType opt -> {
                OptionalLong innerSz = sizeOf(opt.innerType());
                OptionalLong innerAl = alignOf(opt.innerType());
                if (innerSz.isEmpty() || innerAl.isEmpty()) yield OptionalLong.empty();
                long al = Math.max(1L, innerAl.getAsLong());
                long valOffset = alignUp(1L, al);
                yield OptionalLong.of(alignUp(valOffset + innerSz.getAsLong(), al));
            }
            case ObjectSemanticType _, DummySemanticType _, TypeSemanticType _ -> OptionalLong.of(pointerSizeBytes);
            case DynamicValueType _ -> OptionalLong.of(32L);
            case StructuralDummyType sd -> structuralSizeOf(sd);
            case NullType _, ErrorType _ -> OptionalLong.empty();
        };
    }

    public OptionalLong alignOf(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> p.isVoid() ? OptionalLong.empty() : OptionalLong.of(p.alignBytes());
            case PointerSemanticType _, ManagedRefSemanticType _, FunctionSemanticType _ ->
                    OptionalLong.of(pointerAlignBytes);
            case SliceSemanticType _, SliceViewSemanticType _, RectangularArraySemanticType _ ->
                    OptionalLong.of(Math.max(pointerAlignBytes, 8L));
            case FixedArraySemanticType fa -> alignOf(fa.elementType());
            case StringSemanticType _ ->
                    OptionalLong.of(stringAlignBytes);
            case CompositeSemanticType c -> switch (c.kind()) {
                case CLASS, INTERFACE, DUMMY -> OptionalLong.of(pointerAlignBytes);
                case ANNOTATION -> OptionalLong.empty();
                case ENUM -> OptionalLong.of(c.enumBackingType().alignBytes());
                case STRUCT, UNION -> c.isLayoutComputed() && !c.isLayoutInvalid()
                        ? OptionalLong.of(c.alignBytes())
                        : OptionalLong.empty();
            };
            case QualifiedSemanticType q -> alignOf(q.innerType());
            case OptionalSemanticType opt -> alignOf(opt.innerType());
            case ObjectSemanticType _, DummySemanticType _, TypeSemanticType _ -> OptionalLong.of(pointerAlignBytes);
            case DynamicValueType _ -> OptionalLong.of(pointerAlignBytes);
            case StructuralDummyType sd -> structuralAlignOf(sd);
            case NullType _, ErrorType _ -> OptionalLong.empty();
        };
    }

    public void computeCompositeLayout(CompositeSemanticType composite) {
        if (composite.isLayoutInvalid()) {
            return;
        }
        if (composite.isInterface() || composite.isAnnotation()) {
            composite.setLayout(0L, 1L);
            return;
        }

        if (composite.isClass() || composite.isDummy()) {
            computeClassHeapLayout(composite);
            return;
        }

        if (composite.isEnum()) {
            computeEnumLayout(composite);
            return;
        }

        var fields = composite.instanceFields();
        if (fields.isEmpty()) {
            composite.setLayout(1L, 1L);
            return;
        }

        boolean packed = composite.isPacked();
        if (composite.isStruct()) {
            long offset = 0L;
            long maxAlign = 1L;
            int idx = 0;
            for (FieldSymbol field : fields) {
                OptionalLong fSize = sizeOf(field.type());
                OptionalLong fAlign = alignOf(field.type());
                if (fSize.isEmpty() || fAlign.isEmpty()) {
                    composite.markLayoutInvalid();
                    return;
                }
                long align = packed ? 1L : fAlign.getAsLong();
                offset = alignUp(offset, align);
                field.setLayout(idx++, offset);
                offset += fSize.getAsLong();
                maxAlign = Math.max(maxAlign, align);
            }
            composite.setLayout(packed ? offset : alignUp(offset, maxAlign), packed ? 1L : maxAlign);
        } else {
            long maxSize = 1L;
            long maxAlign = 1L;
            int idx = 0;
            for (FieldSymbol field : fields) {
                OptionalLong fSize = sizeOf(field.type());
                OptionalLong fAlign = alignOf(field.type());
                if (fSize.isEmpty() || fAlign.isEmpty()) {
                    composite.markLayoutInvalid();
                    return;
                }
                field.setLayout(idx++, 0L);
                maxSize = Math.max(maxSize, fSize.getAsLong());
                maxAlign = Math.max(maxAlign, packed ? 1L : fAlign.getAsLong());
            }
            composite.setLayout(packed ? maxSize : alignUp(maxSize, maxAlign), packed ? 1L : maxAlign);
        }
    }

    /**
     * Class heap layout:
     *   index 0: vtable / TypeInfo pointer (pointerSizeBytes, pointerAlignBytes)
     *   index 1..k: ancestor fields (prefix-identical to superclass)
     *   index k+1..n: own instance fields
     */
    private void computeClassHeapLayout(CompositeSemanticType cls) {
        boolean packed = cls.isPacked();
        long offset = pointerSizeBytes;
        long maxAlign = packed ? 1L : pointerAlignBytes;
        int idx = 1;

        List<FieldSymbol> allFields = cls.allInstanceFields();
        int ownStart = allFields.size() - cls.instanceFields().size();

        for (int i = 0; i < allFields.size(); i++) {
            FieldSymbol field = allFields.get(i);
            OptionalLong fSize = sizeOf(field.type());
            OptionalLong fAlign = alignOf(field.type());
            if (fSize.isEmpty() || fAlign.isEmpty()) {
                cls.markLayoutInvalid();
                return;
            }
            long align = packed ? 1L : fAlign.getAsLong();
            offset = alignUp(offset, align);
            if (i >= ownStart) {
                field.setLayout(idx, offset);
            }
            idx++;
            offset += fSize.getAsLong();
            maxAlign = Math.max(maxAlign, align);
        }
        cls.setLayout(packed ? offset : alignUp(offset, maxAlign), packed ? 1L : maxAlign);
    }


    /**
     * Enum value layout equals its backing integer type.
     * Enum per-variant data table entries (%enum_data.<Name>) reserve index 0 for the backing value,
     * followed by instance fields at indices 1..k.
     */
    private void computeEnumLayout(CompositeSemanticType enumType) {
        PrimitiveType backing = enumType.enumBackingType();
        enumType.setLayout(backing.sizeBytes(), backing.alignBytes());

        long offset = backing.sizeBytes();
        int idx = 1;
        for (FieldSymbol field : enumType.instanceFields()) {
            OptionalLong fSize = sizeOf(field.type());
            OptionalLong fAlign = alignOf(field.type());
            if (fSize.isEmpty() || fAlign.isEmpty()) {
                enumType.markLayoutInvalid();
                return;
            }
            long align = fAlign.getAsLong();
            offset = alignUp(offset, align);
            field.setLayout(idx++, offset);
            offset += fSize.getAsLong();
        }
    }

    private OptionalLong structuralSizeOf(StructuralDummyType sd) {
        if (sd.fields().isEmpty()) {
            return OptionalLong.of(1L);
        }
        long offset = 0L;
        long maxAlign = 1L;
        for (StructuralDummyType.FieldSpec f : sd.fields()) {
            OptionalLong fSize = sizeOf(f.type());
            OptionalLong fAlign = alignOf(f.type());
            if (fSize.isEmpty() || fAlign.isEmpty()) {
                return OptionalLong.empty();
            }
            long align = fAlign.getAsLong();
            offset = alignUp(offset, align);
            offset += fSize.getAsLong();
            maxAlign = Math.max(maxAlign, align);
        }
        return OptionalLong.of(alignUp(offset, maxAlign));
    }

    private OptionalLong structuralAlignOf(StructuralDummyType sd) {
        long maxAlign = 1L;
        for (StructuralDummyType.FieldSpec f : sd.fields()) {
            OptionalLong fAlign = alignOf(f.type());
            if (fAlign.isEmpty()) {
                return OptionalLong.empty();
            }
            maxAlign = Math.max(maxAlign, fAlign.getAsLong());
        }
        return OptionalLong.of(maxAlign);
    }

    public static long alignUp(long value, long alignment) {
        if (alignment <= 1L) {
            return value;
        }
        long rem = value % alignment;
        return rem == 0L ? value : value + (alignment - rem);
    }
}