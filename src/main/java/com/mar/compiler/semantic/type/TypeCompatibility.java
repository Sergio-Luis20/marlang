package com.mar.compiler.semantic.type;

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
        return isAssignable(target, source, intLiteralValue, null, allowNullZeroInit);
    }

    public static boolean isAssignable(
            SemanticType target,
            SemanticType source,
            BigInteger intLiteralValue,
            DecodedLiteral.FloatLiteral floatLiteral,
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
        switch (target) {
            case PrimitiveType tp when intLiteralValue != null && tp.isInteger() && source instanceof PrimitiveType sp && sp.isInteger() -> {
                return tp.fitsIn(intLiteralValue);
            }
            case PrimitiveType tp when floatLiteral != null && tp.isFloating() && source instanceof PrimitiveType sp && sp.isFloating() -> {
                return tp.fitsFloat(floatLiteral);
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
        if (target == ObjectSemanticType.INSTANCE && source instanceof CompositeSemanticType sc && sc.isReferenceType()) {
            return true;
        }
        if (target instanceof CompositeSemanticType tc && tc.isInterface()
                && source instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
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
        if (target instanceof DummySemanticType dt) {
            if (source instanceof DummySemanticType st) {
                return (!st.isSealed() || dt.isSealed())
                        && (!st.isConstFields() || dt.isConstFields());
            }
            // Static dummy references/pointers (User^, User*) implicitly convert zero-copy ONLY to 'sealed dummy' (not unsealed 'dummy').
            if (dt.isSealed()) {
                if (source instanceof ManagedRefSemanticType(SemanticType inner)
                        && inner instanceof CompositeSemanticType sc && sc.isDummy()) {
                    return true;
                }
                if (source instanceof PointerSemanticType(SemanticType pointee)
                        && pointee instanceof CompositeSemanticType sc && sc.isDummy()) {
                    return true;
                }
            }
            return false;
        }
        if (target instanceof StructuralDummyType sd) {
            return satisfiesStructuralDummy(sd, source);
        }

        return target.equals(VOID_POINTER_TYPE) && source instanceof PointerSemanticType;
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
                var fieldOpt = comp.resolveField(req.name());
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
            // HALF e BHALF promovem para FLOAT para preservar faixa e precisão.
            return Optional.of(PrimitiveType.FLOAT);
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
        if (source == NullType.INSTANCE) {
            return target.isNullable() ? Optional.of(CastKind.IDENTITY) : Optional.empty();
        }
        if (source == DynamicValueType.INSTANCE) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        if (target instanceof DummySemanticType dt) {
            if (source instanceof DummySemanticType st) {
                if ((!st.isSealed() || dt.isSealed()) && (!st.isConstFields() || dt.isConstFields())) {
                    return Optional.of(CastKind.IDENTITY);
                }
                return Optional.empty();
            }
            if (dt.isSealed()) {
                if (source instanceof ManagedRefSemanticType(SemanticType inner)
                        && inner instanceof CompositeSemanticType sc && sc.isDummy()) {
                    return Optional.of(CastKind.MANAGED_REF_CAST);
                }
                if (source instanceof PointerSemanticType(SemanticType pointee)
                        && pointee instanceof CompositeSemanticType sc && sc.isDummy()) {
                    return Optional.of(CastKind.MANAGED_REF_CAST);
                }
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
        // OO polymorphic casts (upcast / downcast between class, interface, object, and implementing value types)
        if (isValidPolymorphicCast(target, source)) {
            return Optional.of(CastKind.MANAGED_REF_CAST);
        }
        return Optional.empty();
    }

    private static boolean isValidPolymorphicCast(SemanticType target, SemanticType source) {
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
        if (overridingReturn instanceof CompositeSemanticType oc && oc.isReferenceType()) {
            if (baseReturn == ObjectSemanticType.INSTANCE) {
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
            case SliceSemanticType _, ManagedRefSemanticType _, StringSemanticType _, NullType _ -> false;
            case CompositeSemanticType composite -> composite.isCApiCompatible();
            case DummySemanticType _, DynamicValueType _, StructuralDummyType _ -> false;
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
                case HALF, BHALF, FLOAT -> PrimitiveType.DOUBLE;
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