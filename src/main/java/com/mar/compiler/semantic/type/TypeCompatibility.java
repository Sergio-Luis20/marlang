package com.mar.compiler.semantic.type;

import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.DecodedLiteral;

import java.math.BigInteger;
import java.util.Optional;

public final class TypeCompatibility {

    public static final PointerSemanticType C_STRING_TYPE = new PointerSemanticType(PrimitiveType.BYTE);
    public static final PointerSemanticType VOID_POINTER_TYPE = new PointerSemanticType(PrimitiveType.VOID);
    public static final SliceSemanticType STRING_SLICE_TYPE = new SliceSemanticType(StringSemanticType.INSTANCE);

    private TypeCompatibility() {
    }

    public static boolean isAssignable(
            SemanticType target,
            SemanticType source,
            BigInteger intLiteralValue,
            boolean allowNullZeroInit
    ) {
        return isAssignable(target, source, IntLiteralRange.ofNullable(intLiteralValue), null, allowNullZeroInit);
    }

    public static boolean isAssignable(
            SemanticType target,
            SemanticType source,
            IntLiteralRange intLiteralRange,
            FloatLiteralGroup floatLiteral,
            boolean allowNullZeroInit
    ) {
        if (target.isError() || source.isError()) {
            return true;
        }
        if (target.isVoid()) {
            return false;
        }
        if (source == NullType.INSTANCE) {
            if (target instanceof CompositeSemanticType comp && comp.isEnum()) {
                return false;
            }
            return target.isNullable() || allowNullZeroInit;
        }
        if (target.equals(source)) {
            return true;
        }
        if (target instanceof QualifiedSemanticType qt) {
            return isAssignable(qt.innerType(), source, intLiteralRange, floatLiteral, allowNullZeroInit);
        }
        if (source instanceof QualifiedSemanticType qs) {
            return isAssignable(target, qs.innerType(), intLiteralRange, floatLiteral, allowNullZeroInit);
        }
        if (target instanceof OptionalSemanticType(SemanticType tgtInner)) {
            if (source instanceof OptionalSemanticType(SemanticType srcInner)) {
                return tgtInner.equals(srcInner);
            }
            return isAssignable(tgtInner, source, intLiteralRange, floatLiteral, false);
        }
        if (target instanceof PointerSemanticType(SemanticType tgtP)
                && source instanceof PointerSemanticType(SemanticType srcP)) {
            boolean tgtConst = QualifiedSemanticType.isConst(tgtP);
            boolean srcConst = QualifiedSemanticType.isConst(srcP);
            if (srcConst && !tgtConst) {
                return false;
            }
            SemanticType uTgt = QualifiedSemanticType.unwrap(tgtP);
            SemanticType uSrc = QualifiedSemanticType.unwrap(srcP);
            if (uTgt.isVoid()) {
                return true;
            }
            return uTgt.equals(uSrc);
        }
        if (target instanceof RectangularArraySemanticType(SemanticType tgtElem, int tgtRank)) {
            boolean tgtConst = QualifiedSemanticType.isConst(tgtElem);
            boolean tgtWeak = QualifiedSemanticType.isWeak(tgtElem);
            SemanticType uTgt = QualifiedSemanticType.unwrap(tgtElem);
            if (source instanceof RectangularArraySemanticType(SemanticType srcElem, int srcRank) && tgtRank == srcRank) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
            return false;
        }
        if (target instanceof SliceSemanticType(SemanticType tgtElem)) {
            boolean tgtConst = QualifiedSemanticType.isConst(tgtElem);
            boolean tgtWeak = QualifiedSemanticType.isWeak(tgtElem);
            SemanticType uTgt = QualifiedSemanticType.unwrap(tgtElem);
            if (source instanceof SliceSemanticType(SemanticType srcElem)) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
            if (source instanceof FixedArraySemanticType(SemanticType srcElem, long _)) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
        }
        if (target instanceof SliceViewSemanticType(SemanticType tgtElem)) {
            boolean tgtConst = QualifiedSemanticType.isConst(tgtElem);
            boolean tgtWeak = QualifiedSemanticType.isWeak(tgtElem);
            SemanticType uTgt = QualifiedSemanticType.unwrap(tgtElem);
            if (source instanceof SliceViewSemanticType(SemanticType srcElem)) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
            if (source instanceof SliceSemanticType(SemanticType srcElem)) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
            if (source instanceof FixedArraySemanticType(SemanticType srcElem, long _)) {
                boolean srcConst = QualifiedSemanticType.isConst(srcElem);
                boolean srcWeak = QualifiedSemanticType.isWeak(srcElem);
                return tgtWeak == srcWeak && (!srcConst || tgtConst) && uTgt.equals(QualifiedSemanticType.unwrap(srcElem));
            }
        }
        if (target instanceof ManagedRefSemanticType(SemanticType tgtR)
                && source instanceof ManagedRefSemanticType(SemanticType srcR)) {
            boolean tgtConst = QualifiedSemanticType.isConst(tgtR);
            boolean srcConst = QualifiedSemanticType.isConst(srcR);
            if (!srcConst || tgtConst) {
                return QualifiedSemanticType.unwrap(tgtR).equals(QualifiedSemanticType.unwrap(srcR));
            }
            return false;
        }
        switch (target) {
            case PrimitiveType tp when intLiteralRange != null && tp.isInteger() && source instanceof PrimitiveType sp && (sp.isInteger() || sp.isChar()) -> {
                return intLiteralRange.fitsIn(tp);
            }
            case PrimitiveType tp when intLiteralRange != null && tp.isFloating() && source instanceof PrimitiveType sp && sp.isInteger() -> {
                return intLiteralRange.fitsExactIntegerInFloat(tp);
            }
            case PrimitiveType tp when floatLiteral != null && tp.isFloating() && source instanceof PrimitiveType sp && sp.isFloating() -> {
                return floatLiteral.fitsFloat(tp);
            }
            case PrimitiveType tp when source instanceof PrimitiveType sp -> {
                return isImplicitPrimitiveWidening(tp, sp);
            }
            case CompositeSemanticType tc when source instanceof CompositeSemanticType sc -> {
                if (!sc.isAnnotation() && tc.isReferenceType() && sc.isSubtypeOf(tc)) {
                    return true;
                }
            }
            default -> {
            }
        }
        if (target == ObjectSemanticType.INSTANCE
                && (source instanceof DummySemanticType
                || (source instanceof CompositeSemanticType sc && sc.isReferenceType()))) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && source instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
            return true;
        }
        // Built-in arrays/slices/views (T[], Slice<T>, T[N]) implement Indexable/WritableIndexable/Sliceable/WritableSliceable
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.satisfiesBuiltInArrayProtocol(source, tc)) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && (BuiltinTypes.satisfiesBuiltInComparableProtocol(source, tc)
                || BuiltinTypes.satisfiesCompanionInterface(source, tc))) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.satisfiesBuiltInComparableProtocol(source, tc)) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.isSamConvertible(tc, source)) {
            return true;
        }
        // SAM conversion: raw function pointer Ret(P...) or managed delegate Ret(P...)^ -> SAM interface
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.isSamConvertible(tc, source)) {
            return true;
        }

        // Raw function pointer Ret(P...) implicitly promotes to managed delegate Ret(P...)^
        if (target instanceof ManagedRefSemanticType(SemanticType tgtTarget)
                && tgtTarget instanceof FunctionSemanticType
                && source instanceof FunctionSemanticType
                && tgtTarget.equals(source)) {
            return true;
        }

        if (source == DynamicValueType.INSTANCE) {
            return !target.isVoid();
        }
        if (target == DynamicValueType.INSTANCE) {
            return !source.isVoid();
        }
        if (target instanceof DummySemanticType) {
            return source instanceof DummySemanticType
                    || (source instanceof CompositeSemanticType sc && sc.isDummy());
        }
        if (target instanceof StructuralDummyType sd) {
            return satisfiesStructuralDummy(sd, source);
        }

        // Fixed array T[N] <-> Slice T[] / Slice<T> implicit conversions (Slice<T> -> T[] is intentionally NOT implicit).
        if (target instanceof SliceSemanticType(SemanticType tgtElem)
                && source instanceof FixedArraySemanticType(SemanticType srcElem, long _)
                && tgtElem.equals(srcElem)) {
            return true;
        }
        if (target instanceof SliceViewSemanticType(SemanticType tgtElem)) {
            if (source instanceof SliceSemanticType(SemanticType srcElem) && tgtElem.equals(srcElem)) {
                return true;
            }
            if (source instanceof FixedArraySemanticType(SemanticType srcElem, long _) && tgtElem.equals(srcElem)) {
                return true;
            }
        }
        if (target instanceof FixedArraySemanticType(SemanticType tgtElem, long _)) {
            if (source instanceof SliceSemanticType(SemanticType srcElem) && tgtElem.equals(srcElem)) {
                return true;
            }
            if (source instanceof SliceViewSemanticType(SemanticType srcElem) && tgtElem.equals(srcElem)) {
                return true;
            }
        }

        return target.equals(VOID_POINTER_TYPE)
                && source instanceof PointerSemanticType(SemanticType sp)
                && !QualifiedSemanticType.isConst(sp);
    }

    public static boolean satisfiesStructuralDummy(StructuralDummyType target, SemanticType source) {
        if (source.isError() || source instanceof DummySemanticType) {
            return true;
        }
        if (source instanceof StructuralDummyType srcSd) {
            for (StructuralDummyType.FieldSpec req : target.fields()) {
                boolean found = false;
                for (StructuralDummyType.FieldSpec avail : srcSd.fields()) {
                    if (avail.name().equals(req.name())
                            && isAssignable(req.type(), avail.type(), null, null, false)) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    return false;
                }
            }
            return true;
        }
        if (source instanceof CompositeSemanticType comp && (comp.isDummy() || comp.isStruct())) {
            for (StructuralDummyType.FieldSpec req : target.fields()) {
                var fieldOpt = comp.resolveFieldInHierarchy(req.name());
                if (fieldOpt.isEmpty() || fieldOpt.get().isStatic()) {
                    return false;
                }
                if (!isAssignable(req.type(), fieldOpt.get().type(), null, null, false)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public static boolean isDelegateType(SemanticType type) {
        return type instanceof ManagedRefSemanticType(SemanticType target) && target instanceof FunctionSemanticType;
    }

    public static boolean isImplicitPrimitiveWidening(PrimitiveType target, PrimitiveType source) {
        if (source.isSignedInteger() && target.isSignedInteger()) {
            return target.rank() > source.rank();
        }
        if (source.isUnsignedInteger() && target.isUnsignedInteger()) {
            return target.rank() > source.rank();
        }
        if (source.isFloating() && target.isFloating()) {
            return target.rank() > source.rank();
        }
        if (source.isInteger() && target.isFloating()) {
            return isLosslessIntToFloat(source, target);
        }
        return false;
    }

    private static boolean isLosslessIntToFloat(PrimitiveType source, PrimitiveType target) {
        return switch (target) {
            case FLOAT -> source == PrimitiveType.BYTE || source == PrimitiveType.UBYTE
                    || source == PrimitiveType.SHORT || source == PrimitiveType.USHORT;
            case DOUBLE -> source == PrimitiveType.BYTE || source == PrimitiveType.UBYTE
                    || source == PrimitiveType.SHORT || source == PrimitiveType.USHORT
                    || source == PrimitiveType.INT || source == PrimitiveType.UINT;
            case DECIMAL -> source != PrimitiveType.CENT && source != PrimitiveType.UCENT;
            default -> false;
        };
    }

    public static Optional<PrimitiveType> commonNumericType(SemanticType left, SemanticType right) {
        if (!(left instanceof PrimitiveType lp) || !(right instanceof PrimitiveType rp)) {
            return Optional.empty();
        }
        if (!lp.isNumeric() || !rp.isNumeric()) {
            return Optional.empty();
        }
        if (lp == rp) {
            return Optional.of(lp);
        }
        if (lp.isFloating() && rp.isFloating()) {
            if (lp.rank() > rp.rank()) {
                return Optional.of(lp);
            }
            if (rp.rank() > lp.rank()) {
                return Optional.of(rp);
            }
            return Optional.of(lp);
        }
        if (lp.isInteger() && rp.isInteger()) {
            if (lp.isSignedInteger() == rp.isSignedInteger()) {
                return Optional.of(lp.rank() >= rp.rank() ? lp : rp);
            }
            return Optional.empty();
        }
        PrimitiveType intType = lp.isInteger() ? lp : rp;
        PrimitiveType floatType = lp.isFloating() ? lp : rp;
        if (isLosslessIntToFloat(intType, floatType)) {
            return Optional.of(floatType);
        }
        if (isLosslessIntToFloat(intType, PrimitiveType.DOUBLE)) {
            return Optional.of(PrimitiveType.DOUBLE);
        }
        return Optional.of(PrimitiveType.DECIMAL);
    }

    public static Optional<CastKind> classifyCast(SemanticType target, SemanticType source) {
        if (target.isError() || source.isError()) {
            return Optional.of(CastKind.IDENTITY);
        }
        if (target.isVoid() || source.isVoid()) {
            return Optional.empty();
        }
        if (target.equals(source)) {
            return Optional.of(CastKind.IDENTITY);
        }
        if (target instanceof QualifiedSemanticType qt) {
            return classifyCast(qt.innerType(), source);
        }
        if (source instanceof QualifiedSemanticType qs) {
            return classifyCast(target, qs.innerType());
        }
        if (target instanceof OptionalSemanticType(SemanticType tgtInner)) {
            if (source == NullType.INSTANCE) return Optional.of(CastKind.IDENTITY);
            if (source instanceof OptionalSemanticType(SemanticType srcInner)) {
                return classifyCast(tgtInner, srcInner).map(_ -> CastKind.MANAGED_REF_CAST);
            }
            return classifyCast(tgtInner, source).map(_ -> CastKind.MANAGED_REF_CAST);
        }
        if (source instanceof OptionalSemanticType(SemanticType srcInner)) {
            return classifyCast(target, srcInner).map(_ -> CastKind.MANAGED_REF_CAST);
        }
        if (source == NullType.INSTANCE) {
            return target.isNullable() ? Optional.of(CastKind.IDENTITY) : Optional.empty();
        }
        if (source == DynamicValueType.INSTANCE) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        if (target instanceof DummySemanticType) {
            if (source instanceof DummySemanticType) {
                return Optional.of(CastKind.IDENTITY);
            }
            if (source == ObjectSemanticType.INSTANCE
                    || (source instanceof CompositeSemanticType sc && sc.isDummy())) {
                return Optional.of(CastKind.MANAGED_REF_CAST);
            }
        }
        if (source instanceof DummySemanticType) {
            if (target == ObjectSemanticType.INSTANCE
                    || (target instanceof CompositeSemanticType tc && tc.isDummy())) {
                return Optional.of(CastKind.MANAGED_REF_CAST);
            }
        }
        if (target instanceof PrimitiveType tp && source instanceof PrimitiveType sp) {
            if (tp.isInteger() && sp.isInteger()) {
                if (tp.isSignedInteger() == sp.isSignedInteger()) {
                    return Optional.of(tp.rank() > sp.rank() ? CastKind.WIDEN_INT : CastKind.NARROW_INT);
                }
                return Optional.of(CastKind.INT_SIGN_REINTERPRET);
            }
            if (sp.isInteger() && tp.isFloating()) {
                return Optional.of(CastKind.INT_TO_FLOAT);
            }
            if (sp.isFloating() && tp.isInteger()) {
                return Optional.of(CastKind.FLOAT_TO_INT);
            }
            if (sp.isFloating() && tp.isFloating()) {
                return Optional.of(tp.rank() > sp.rank() ? CastKind.WIDEN_FLOAT : CastKind.NARROW_FLOAT);
            }
            if (sp.isChar() && tp.isInteger()) {
                return Optional.of(CastKind.CHAR_TO_INT);
            }
            if (sp.isInteger() && tp.isChar()) {
                return Optional.of(CastKind.INT_TO_CHAR);
            }
            return Optional.empty();
        }
        if (target instanceof PointerSemanticType && source instanceof PointerSemanticType) {
            return Optional.of(CastKind.POINTER_TO_POINTER);
        }
        if (isFunctionOrRawPointer(target) && isFunctionOrRawPointer(source)) {
            return Optional.of(CastKind.FUNCTION_POINTER_CAST);
        }
        if (isFunctionOrRawPointer(source) && target instanceof PrimitiveType tp && tp.isInteger()) {
            return Optional.of(CastKind.POINTER_TO_INT);
        }
        if (isFunctionOrRawPointer(target) && source instanceof PrimitiveType sp && sp.isInteger()) {
            return Optional.of(CastKind.INT_TO_POINTER);
        }
        if (isDelegateType(target) && source instanceof FunctionSemanticType
                && ((ManagedRefSemanticType) target).target().equals(source)) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        if (target instanceof ManagedRefSemanticType && source instanceof ManagedRefSemanticType
                && isDelegateType(target) == isDelegateType(source)) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        if (target instanceof SliceSemanticType && source instanceof SliceSemanticType) {
            return Optional.of(CastKind.SLICE_REINTERPRET);
        }
        if (target instanceof SliceViewSemanticType && source instanceof SliceViewSemanticType) {
            return Optional.of(CastKind.SLICE_REINTERPRET);
        }
        if ((target instanceof FixedArraySemanticType || target instanceof SliceViewSemanticType || target instanceof SliceSemanticType)
                && isAssignable(target, source, null, null, false)) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        // OO polymorphic casts (upcast / downcast between class, interface, object, and implementing value types)
        if (isValidPolymorphicCast(target, source)) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        return Optional.empty();
    }

    private static boolean isValidPolymorphicCast(SemanticType target, SemanticType source) {
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && BuiltinTypes.satisfiesBuiltInArrayProtocol(source, tc)) {
            return true;
        }
        if (target == ObjectSemanticType.INSTANCE && source instanceof CompositeSemanticType sc && sc.isReferenceType()) {
            return true;
        }
        if (source == ObjectSemanticType.INSTANCE && target instanceof CompositeSemanticType tc && tc.isReferenceType()) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && source instanceof CompositeSemanticType sc) {
            if (tc.isAnnotation() || sc.isAnnotation()) {
                return false;
            }
            if (tc.isClass() && sc.isClass()) {
                return tc.isSubtypeOf(sc) || sc.isSubtypeOf(tc);
            }
            if (tc.isDummy() && sc.isDummy()) {
                return tc.isSubtypeOf(sc) || sc.isSubtypeOf(tc);
            }
            if (tc.isInterface() && sc.isInterface()) {
                return true;
            }
            if ((tc.isClass() && sc.isInterface()) || (tc.isInterface() && sc.isClass())) {
                return true;
            }
            if (tc.isInterface() && sc.isValueType()) {
                return sc.isSubtypeOf(tc);
            }
            if (sc.isInterface() && tc.isValueType()) {
                return tc.isSubtypeOf(sc);
            }
        }
        return false;
    }

    public static boolean isCovariantReturnCompatible(SemanticType overridingReturn, SemanticType baseReturn) {
        if (overridingReturn.isError() || baseReturn.isError()) {
            return true;
        }
        if (overridingReturn.equals(baseReturn)) {
            return true;
        }
        if (overridingReturn instanceof DummySemanticType) {
            return baseReturn == ObjectSemanticType.INSTANCE || baseReturn instanceof DummySemanticType;
        }
        if (overridingReturn instanceof CompositeSemanticType oc && oc.isReferenceType()) {
            if (baseReturn == ObjectSemanticType.INSTANCE) {
                return true;
            }
            if (oc.isDummy() && baseReturn instanceof DummySemanticType) {
                return true;
            }
            if (baseReturn instanceof CompositeSemanticType bc && bc.isReferenceType()) {
                return oc.isSubtypeOf(bc);
            }
        }
        return false;
    }

    private static boolean isFunctionOrRawPointer(SemanticType type) {
        return type instanceof PointerSemanticType || type instanceof FunctionSemanticType;
    }

    public static boolean isCApiCompatible(SemanticType type, boolean allowVoid, boolean allowObjectVararg) {
        return switch (type) {
            case ErrorType _ -> true;
            case PrimitiveType p -> !p.isVoid() || allowVoid;
            case PointerSemanticType _, FunctionSemanticType _ -> true;
            case ObjectSemanticType _ -> allowObjectVararg;
            case SliceSemanticType _, SliceViewSemanticType _, FixedArraySemanticType _, RectangularArraySemanticType _,
                 ManagedRefSemanticType _, StringSemanticType _, NullType _ -> false;
            case CompositeSemanticType composite -> composite.isCApiCompatible();
            case QualifiedSemanticType q -> isCApiCompatible(q.innerType(), allowVoid, allowObjectVararg);
            case OptionalSemanticType _, DummySemanticType _, DynamicValueType _, StructuralDummyType _, TypeSemanticType _ -> false;
        };
    }

    /**
     * Promoções padrão de argumentos variádicos na ABI do C.
     */
    public static SemanticType promoteCVariadicArgument(SemanticType type) {
        if (type == NullType.INSTANCE) {
            return VOID_POINTER_TYPE;
        }
        if (type instanceof PrimitiveType p) {
            return switch (p) {
                case BYTE, UBYTE, SHORT, USHORT, BOOLEAN -> PrimitiveType.INT;
                case HALF, FLOAT -> PrimitiveType.DOUBLE;
                case CHAR -> PrimitiveType.UINT;
                default -> p;
            };
        }
        return type;
    }

    /**
     * Aceita as 4 variações válidas de main:
     * int main(), void main(), int main(string[] args), void main(string[] args).
     */
    public static boolean isValidMainSignature(FunctionSemanticType sig) {
        if (sig.variadic()) {
            return false;
        }
        SemanticType ret = sig.returnType();
        if (ret != PrimitiveType.INT && ret != PrimitiveType.VOID) {
            return false;
        }
        int paramCount = sig.parameterTypes().size();
        if (paramCount == 0) {
            return true;
        }
        return paramCount == 1 && sig.parameterTypes().getFirst().equals(STRING_SLICE_TYPE);
    }
}