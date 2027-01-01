package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.MangleCodec;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.List;
import java.util.Optional;

public final class NameMangler {

    public static final String USER_MAIN_SYMBOL = "__mar_user_main";

    private NameMangler() {
    }

    public static String mangleFunction(FunctionSymbol fn, SemanticModel model) {
        Optional<CompositeSemanticType> owner = model.getMemberOwner(fn);
        if (owner.isPresent()) {
            return mangleMemberFunction(owner.get(), fn, model.isConstructor(fn), model.isStaticMethod(fn));
        }
        boolean isEntryMain = model.isEntryModule()
                && model.getMainFunction().map(m -> m == fn).orElse(false);
        return mangleFunction(fn, model.getOwnerModule(fn), isEntryMain);
    }

    public static String mangleFunction(FunctionSymbol fn) {
        return mangleFunction(fn, ModuleId.ANONYMOUS, true);
    }

    public static String mangleFunction(FunctionSymbol fn, ModuleId moduleId) {
        return mangleFunction(fn, moduleId, true);
    }

    public static String mangleFunction(FunctionSymbol fn, ModuleId moduleId, boolean isEntryPoint) {
        if (fn.isExtern()) {
            return fn.name();
        }
        if (isEntryPoint && "main".equals(fn.name())) {
            FunctionSemanticType sig = fn.signature();
            if (sig.returnType() == PrimitiveType.INT && sig.parameterTypes().isEmpty()) {
                return "main";
            }
            return USER_MAIN_SYMBOL;
        }

        StringBuilder sb = new StringBuilder("mar_f_");
        sb.append(moduleId.manglePrefix());
        sb.append(MangleCodec.encodeIdent(fn.name()));
        appendParamSignature(sb, fn.signature());
        if (fn.isUnsafeCall()) {
            sb.append("__unsafe");
        }
        return sb.toString();
    }

    public static String mangleMemberFunction(
            CompositeSemanticType owner,
            FunctionSymbol fn,
            boolean isConstructor,
            boolean isStatic
    ) {
        StringBuilder sb = new StringBuilder();
        if (isConstructor) {
            sb.append("mar_c_");
            sb.append(owner.ownerModule().manglePrefix());
            sb.append(MangleCodec.encodeIdent(owner.name()));
        } else {
            sb.append(isStatic ? "mar_s_" : "mar_m_");
            sb.append(owner.ownerModule().manglePrefix());
            sb.append(MangleCodec.encodeIdent(owner.name())).append('_');
            sb.append(MangleCodec.encodeIdent(fn.name()));
        }
        appendParamSignature(sb, fn.signature());
        if (fn.isUnsafeCall()) {
            sb.append("__unsafe");
        }
        return sb.toString();
    }

    public static String mangleFieldInitializer(CompositeSemanticType owner) {
        return "__mar_field_init_" + owner.ownerModule().manglePrefix() + MangleCodec.encodeIdent(owner.name());
    }

    public static String mangleStaticField(CompositeSemanticType owner, FieldSymbol field) {
        return "mar_sf_" + owner.ownerModule().manglePrefix()
                + MangleCodec.encodeIdent(owner.name()) + "_" + MangleCodec.encodeIdent(field.name());
    }

    public static String mangleGlobalVariable(VariableSymbol var, SemanticModel model) {
        if (var.isExtern()) {
            return var.name();
        }
        return "mar_g_" + model.getOwnerModule(var).manglePrefix() + MangleCodec.encodeIdent(var.name());
    }

    public static String mangleGlobalVariable(VariableSymbol var) {
        if (var.isExtern()) {
            return var.name();
        }
        return "mar_g_" + MangleCodec.encodeIdent(var.name());
    }

    public static String mangleModuleInit(ModuleId moduleId) {
        return "__mar_init_" + moduleId.manglePrefix() + "globals";
    }

    // ==================== OO Metadata & Dispatch Symbols ====================

    public static String mangleVtable(CompositeSemanticType cls) {
        return "__mar_vtable_" + cls.ownerModule().manglePrefix() + MangleCodec.encodeIdent(cls.name());
    }

    public static String mangleRuntimeTypeInfo(SemanticType type) {
        return "__mar_ti_r_" + encodeType(type);
    }

    public static String mangleTypeInfo(CompositeSemanticType type) {
        return "__mar_typeinfo_" + type.ownerModule().manglePrefix() + MangleCodec.encodeIdent(type.name());
    }

    public static String mangleIfaceEntries(CompositeSemanticType type) {
        return "__mar_iface_entries_" + type.ownerModule().manglePrefix() + MangleCodec.encodeIdent(type.name());
    }

    public static String mangleIfaceId(CompositeSemanticType iface) {
        return "__mar_iface_id_" + iface.ownerModule().manglePrefix() + MangleCodec.encodeIdent(iface.name());
    }

    public static String mangleItable(CompositeSemanticType concrete, CompositeSemanticType iface) {
        return "__mar_itable_"
                + concrete.ownerModule().manglePrefix() + MangleCodec.encodeIdent(concrete.name())
                + "__"
                + iface.ownerModule().manglePrefix() + MangleCodec.encodeIdent(iface.name());
    }

    public static String mangleDefaultMethodBridge(
            CompositeSemanticType concrete,
            CompositeSemanticType iface,
            FunctionSymbol method
    ) {
        return mangleDefaultMethodBridge(concrete, iface, method, method.signature().returnType());
    }

    public static String mangleDefaultMethodBridge(
            CompositeSemanticType concrete,
            CompositeSemanticType iface,
            FunctionSymbol method,
            SemanticType slotReturnType
    ) {
        StringBuilder sb = new StringBuilder("__mar_bridge_");
        sb.append(concrete.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(concrete.name()));
        sb.append("__").append(iface.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(iface.name()));
        sb.append("__").append(MangleCodec.encodeIdent(method.name()));
        appendParamSignature(sb, method.signature());
        if (method.isUnsafeCall()) {
            sb.append("__unsafe");
        }
        sb.append("__R").append(encodeType(slotReturnType));
        return sb.toString();
    }

    public static String mangleCovariantThunk(
            CompositeSemanticType concrete,
            FunctionSymbol implMethod,
            SemanticType expectedReturnType
    ) {
        StringBuilder sb = new StringBuilder("__mar_thunk_");
        sb.append(concrete.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(concrete.name()));
        sb.append("__").append(MangleCodec.encodeIdent(implMethod.name()));
        appendParamSignature(sb, implMethod.signature());
        if (implMethod.isUnsafeCall()) {
            sb.append("__unsafe");
        }
        sb.append("__R").append(encodeType(expectedReturnType));
        return sb.toString();
    }


    // ==================== Enum Metadata & Dispatch Symbols ====================

    public static String mangleEnumData(CompositeSemanticType enumType) {
        return "__mar_enum_data_" + enumType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(enumType.name());
    }

    public static String mangleEnumValues(CompositeSemanticType enumType) {
        return "__mar_enum_values_" + enumType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(enumType.name());
    }

    public static String mangleEnumNames(CompositeSemanticType enumType) {
        return "__mar_enum_names_" + enumType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(enumType.name());
    }

    public static String mangleEnumOrdHelper(CompositeSemanticType enumType) {
        return "__mar_enum_ord_" + enumType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(enumType.name());
    }

    public static String mangleEnumVariantField(
            CompositeSemanticType enumType,
            CompositeSemanticType.EnumVariantInfo variant,
            FieldSymbol field
    ) {
        return "mar_evf_" + enumType.ownerModule().manglePrefix()
                + MangleCodec.encodeIdent(enumType.name()) + "_"
                + MangleCodec.encodeIdent(variant.name()) + "_"
                + MangleCodec.encodeIdent(field.name());
    }

    public static String mangleEnumVariantMethod(
            CompositeSemanticType enumType,
            CompositeSemanticType.EnumVariantInfo variant,
            FunctionSymbol method
    ) {
        StringBuilder sb = new StringBuilder("__mar_ev_");
        sb.append(enumType.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(enumType.name()));
        sb.append('_').append(MangleCodec.encodeIdent(variant.name()));
        sb.append('_').append(MangleCodec.encodeIdent(method.name()));
        appendParamSignature(sb, method.signature());
        return sb.toString();
    }

    public static String mangleEnumDefaultMethod(
            CompositeSemanticType enumType,
            FunctionSymbol method
    ) {
        StringBuilder sb = new StringBuilder("__mar_edef_");
        sb.append(enumType.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(enumType.name()));
        sb.append('_').append(MangleCodec.encodeIdent(method.name()));
        appendParamSignature(sb, method.signature());
        return sb.toString();
    }

    private static void appendParamSignature(StringBuilder sb, FunctionSemanticType sig) {
        List<SemanticType> params = sig.parameterTypes();
        sb.append("__").append(params.size()).append(sig.variadic() ? "V_" : "F_");
        for (SemanticType p : params) {
            sb.append(encodeType(p));
        }
    }

    // ==================== Static Dummy Metadata Symbols ====================

    public static String mangleDummyDesc(CompositeSemanticType dummyType) {
        return "__mar_dummy_desc_" + dummyType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(dummyType.name());
    }

    public static String mangleDummyMetaArray(CompositeSemanticType dummyType) {
        return "__mar_dummy_meta_" + dummyType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(dummyType.name());
    }

    public static String mangleDummyNamesArray(CompositeSemanticType dummyType) {
        return "__mar_dummy_names_" + dummyType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(dummyType.name());
    }

    public static String mangleDummyCloneFunction(CompositeSemanticType dummyType) {
        return "__mar_clone_" + dummyType.ownerModule().manglePrefix() + MangleCodec.encodeIdent(dummyType.name());
    }

    public static String mangleDynSliceDesc(SemanticType elemType) {
        return "__mar_dsd_" + encodeType(elemType);
    }

    public static String mangleDynSliceGet(SemanticType elemType) {
        return "__mar_dsg_" + encodeType(elemType);
    }

    public static String mangleDynSliceSet(SemanticType elemType) {
        return "__mar_dss_" + encodeType(elemType);
    }

    // ==================== ARC Drop Function Symbols ====================

    public static String mangleDropFunction(CompositeSemanticType owner) {
        return "__mar_drop_" + owner.ownerModule().manglePrefix() + MangleCodec.encodeIdent(owner.name());
    }

    public static String mangleArrayDropFunction(SemanticType elemType) {
        return "__mar_drop_arr_" + encodeType(elemType);
    }

    public static String mangleArrayBufferDropFunction(SemanticType elemType) {
        return "__mar_drop_arrbuf_" + encodeType(elemType);
    }

    public static String mangleStackArrayDropFunction(SemanticType elemType) {
        return "__mar_drop_sarr_" + encodeType(elemType);
    }

    public static String mangleOptionalDropFunction(OptionalSemanticType opt) {
        return "__mar_drop_opt_" + encodeType(opt.innerType());
    }

    public static String mangleFixedArrayDropFunction(FixedArraySemanticType fa) {
        return "__mar_drop_farr_" + encodeType(fa);
    }

    public static String mangleSliceCloneFunction(SemanticType elemType) {
        return "__mar_clone_slice_" + encodeType(elemType);
    }

    public static String mangleStructuralDropFunction(StructuralDummyType sd) {
        return "__mar_drop_sd_" + encodeType(sd);
    }

    public static String mangleBuiltInArrayTypeInfo(SemanticType arrayType) {
        return "__mar_ti_arr_" + encodeType(arrayType);
    }

    public static String mangleBuiltInArrayIfaceEntries(SemanticType arrayType) {
        return "__mar_ifentries_arr_" + encodeType(arrayType);
    }

    public static String mangleBuiltInArrayItable(SemanticType arrayType, CompositeSemanticType iface) {
        return "__mar_itable_arr_" + encodeType(arrayType) + "_" + encodeType(iface);
    }

    public static String mangleBuiltInArrayProtocolThunk(
            SemanticType arrayType,
            String opName,
            CompositeSemanticType retIface
    ) {
        return "__mar_arrp_" + opName + "_" + encodeType(arrayType)
                + (retIface != null ? "_" + encodeType(retIface) : "");
    }

    public static String mangleBuiltInComparableTypeInfo(SemanticType valueType) {
        return "__mar_ti_cmp_" + encodeType(valueType);
    }

    public static String mangleBuiltInComparableIfaceEntries(SemanticType valueType) {
        return "__mar_ifentries_cmp_" + encodeType(valueType);
    }

    public static String mangleBuiltInComparableItable(SemanticType valueType, CompositeSemanticType iface) {
        return "__mar_itable_cmp_" + encodeType(valueType) + "_" + encodeType(iface);
    }

    public static String mangleBuiltInComparableThunk(SemanticType valueType) {
        return "__mar_cmpp_compareTo_" + encodeType(valueType);
    }

    public static String mangleSamTypeInfo(SemanticType callableType, CompositeSemanticType targetIface) {
        return "__mar_ti_sam_" + encodeType(callableType) + "__" + encodeType(targetIface);
    }

    public static String mangleSamIfaceEntries(SemanticType callableType, CompositeSemanticType targetIface) {
        return "__mar_ifentries_sam_" + encodeType(callableType) + "__" + encodeType(targetIface);
    }

    public static String mangleSamItable(
            SemanticType callableType,
            CompositeSemanticType targetIface,
            CompositeSemanticType slotIface
    ) {
        return "__mar_itable_sam_" + encodeType(callableType)
                + "__" + encodeType(targetIface)
                + "__" + encodeType(slotIface);
    }

    public static String mangleSamThunk(SemanticType callableType, CompositeSemanticType targetIface) {
        return "__mar_sam_call_" + encodeType(callableType) + "__" + encodeType(targetIface);
    }

    public static String mangleSamDefaultBridge(
            SemanticType callableType,
            CompositeSemanticType targetIface,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol defaultMethod,
            SemanticType slotRet
    ) {
        StringBuilder sb = new StringBuilder("__mar_sam_bridge_");
        sb.append(encodeType(callableType)).append("__").append(encodeType(targetIface));
        sb.append("__").append(encodeType(ifaceOwner)).append("__").append(MangleCodec.encodeIdent(defaultMethod.name()));
        appendParamSignature(sb, defaultMethod.signature());
        if (defaultMethod.isUnsafeCall()) {
            sb.append("__unsafe");
        }
        sb.append("__R").append(encodeType(slotRet));
        return sb.toString();
    }

    // ==================== Dynamic 'has' & Delegate Symbols ====================

    public static String mangleAttrEntries(CompositeSemanticType type) {
        return "__mar_attr_entries_" + type.ownerModule().manglePrefix() + MangleCodec.encodeIdent(type.name());
    }

    public static String mangleAttrGetterThunk(CompositeSemanticType owner, int attrIndex) {
        return "__mar_has_get_" + owner.ownerModule().manglePrefix()
                + MangleCodec.encodeIdent(owner.name()) + "_" + attrIndex;
    }

    public static String mangleAttrSetterThunk(CompositeSemanticType owner, int attrIndex) {
        return "__mar_has_set_" + owner.ownerModule().manglePrefix()
                + MangleCodec.encodeIdent(owner.name()) + "_" + attrIndex;
    }

    public static String mangleRawFnDelegateTrampoline(FunctionSemanticType sig) {
        return "__mar_del_raw_" + encodeType(sig);
    }

    public static String mangleMethodDelegateTrampoline(CompositeSemanticType owner, FunctionSymbol method) {
        StringBuilder sb = new StringBuilder("__mar_del_m_");
        sb.append(owner.ownerModule().manglePrefix()).append(MangleCodec.encodeIdent(owner.name()));
        sb.append('_').append(MangleCodec.encodeIdent(method.name()));
        appendParamSignature(sb, method.signature());
        return sb.toString();
    }

    public static String encodeType(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BYTE -> "pb";
                case UBYTE -> "pB";
                case SHORT -> "ps";
                case USHORT -> "pS";
                case INT -> "pi";
                case UINT -> "pI";
                case LONG -> "pl";
                case ULONG -> "pL";
                case CENT -> "pc";
                case UCENT -> "pC";
                case HALF -> "ph";
                case FLOAT -> "pf";
                case DOUBLE -> "pd";
                case DECIMAL -> "pD";
                case CHAR -> "pu";
                case BOOLEAN -> "pz";
                case VOID -> "pv";
            };
            case StringSemanticType _ -> "S";
            case ObjectSemanticType _ -> "O";
            case CompositeSemanticType c -> "T" + c.ownerModule().manglePrefix() + MangleCodec.encodeIdent(c.name());
            case PointerSemanticType ptr -> "P" + encodeType(ptr.pointee());
            case ManagedRefSemanticType ref -> "R" + encodeType(ref.target());
            case SliceSemanticType slice -> "A" + encodeType(slice.elementType());
            case RectangularArraySemanticType rect -> "N" + rect.rank() + "_" + encodeType(rect.elementType());
            case SliceViewSemanticType view -> "V" + encodeType(view.elementType());
            case FixedArraySemanticType fa -> "X" + fa.length() + "_" + encodeType(fa.elementType());
            case FunctionSemanticType fn -> {
                StringBuilder sb = new StringBuilder("F")
                        .append(fn.parameterTypes().size())
                        .append(fn.variadic() ? "V_" : "F_")
                        .append(encodeType(fn.returnType()));
                for (SemanticType p : fn.parameterTypes()) {
                    sb.append(encodeType(p));
                }
                yield sb.toString();
            }
            case DummySemanticType _ -> "D";
            case TypeSemanticType _ -> "M";
            case QualifiedSemanticType q -> "Q" + (q.isConst() ? "c" : "") + (q.isWeak() ? "w" : "") + "_" + encodeType(q.innerType());
            case OptionalSemanticType opt -> "Z" + encodeType(opt.innerType());
            case DynamicValueType _ -> "Y";
            case StructuralDummyType sd -> {
                StringBuilder sb = new StringBuilder("K").append(sd.fields().size()).append('_');
                for (StructuralDummyType.FieldSpec f : sd.fields()) {
                    sb.append(MangleCodec.encodeIdent(f.name())).append('_').append(encodeType(f.type()));
                }
                yield sb.toString();
            }
            case NullType _ -> "N";
            case ErrorType _ -> "E";
        };
    }
}