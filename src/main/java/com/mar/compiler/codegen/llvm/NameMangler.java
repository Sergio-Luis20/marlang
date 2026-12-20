package com.mar.compiler.codegen.llvm;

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
        return mangleFunction(fn, model.getOwnerModule(fn));
    }

    public static String mangleFunction(FunctionSymbol fn) {
        return mangleFunction(fn, ModuleId.ANONYMOUS);
    }

    public static String mangleFunction(FunctionSymbol fn, ModuleId moduleId) {
        if (fn.isExtern()) {
            return fn.name();
        }
        if ("main".equals(fn.name())) {
            FunctionSemanticType sig = fn.signature();
            if (sig.returnType() == PrimitiveType.INT && sig.parameterTypes().isEmpty()) {
                return "main";
            }
            return USER_MAIN_SYMBOL;
        }

        StringBuilder sb = new StringBuilder("mar_");
        sb.append(moduleId.manglePrefix());
        sb.append(sanitize(fn.name()));
        appendParamSignature(sb, fn.signature());
        return sb.toString();
    }

    public static String mangleMemberFunction(
            CompositeSemanticType owner,
            FunctionSymbol fn,
            boolean isConstructor,
            boolean isStatic
    ) {
        StringBuilder sb = new StringBuilder("mar_");
        sb.append(owner.ownerModule().manglePrefix());
        sb.append(sanitize(owner.name())).append("__");
        if (isConstructor) {
            sb.append("ctor");
        } else if (isStatic) {
            sb.append("s_").append(sanitize(fn.name()));
        } else {
            sb.append("m_").append(sanitize(fn.name()));
        }
        appendParamSignature(sb, fn.signature());
        return sb.toString();
    }

    public static String mangleFieldInitializer(CompositeSemanticType owner) {
        return "__mar_field_init_" + owner.ownerModule().manglePrefix() + sanitize(owner.name());
    }

    public static String mangleStaticField(CompositeSemanticType owner, FieldSymbol field) {
        return "mar_sf_" + owner.ownerModule().manglePrefix() + sanitize(owner.name()) + "_" + sanitize(field.name());
    }

    public static String mangleGlobalVariable(VariableSymbol var, SemanticModel model) {
        if (var.isExtern()) {
            return var.name();
        }
        return "mar_g_" + model.getOwnerModule(var).manglePrefix() + sanitize(var.name());
    }

    public static String mangleGlobalVariable(VariableSymbol var) {
        if (var.isExtern()) {
            return var.name();
        }
        return "mar_g_" + sanitize(var.name());
    }

    public static String mangleModuleInit(ModuleId moduleId) {
        return "__mar_init_" + moduleId.manglePrefix() + "globals";
    }

    // ==================== OO Metadata & Dispatch Symbols ====================

    public static String mangleVtable(CompositeSemanticType cls) {
        return "__mar_vtable_" + cls.ownerModule().manglePrefix() + sanitize(cls.name());
    }

    public static String mangleTypeInfo(CompositeSemanticType type) {
        return "__mar_typeinfo_" + type.ownerModule().manglePrefix() + sanitize(type.name());
    }

    public static String mangleIfaceEntries(CompositeSemanticType type) {
        return "__mar_iface_entries_" + type.ownerModule().manglePrefix() + sanitize(type.name());
    }

    public static String mangleIfaceId(CompositeSemanticType iface) {
        return "__mar_iface_id_" + iface.ownerModule().manglePrefix() + sanitize(iface.name());
    }

    public static String mangleItable(CompositeSemanticType concrete, CompositeSemanticType iface) {
        return "__mar_itable_"
                + concrete.ownerModule().manglePrefix() + sanitize(concrete.name())
                + "__"
                + iface.ownerModule().manglePrefix() + sanitize(iface.name());
    }

    public static String mangleDefaultMethodBridge(
            CompositeSemanticType concrete,
            CompositeSemanticType iface,
            FunctionSymbol method
    ) {
        StringBuilder sb = new StringBuilder("__mar_bridge_");
        sb.append(concrete.ownerModule().manglePrefix()).append(sanitize(concrete.name()));
        sb.append("__").append(iface.ownerModule().manglePrefix()).append(sanitize(iface.name()));
        sb.append("__").append(sanitize(method.name()));
        appendParamSignature(sb, method.signature());
        return sb.toString();
    }

    public static String mangleCovariantThunk(
            CompositeSemanticType concrete,
            FunctionSymbol implMethod,
            SemanticType expectedReturnType
    ) {
        StringBuilder sb = new StringBuilder("__mar_thunk_");
        sb.append(concrete.ownerModule().manglePrefix()).append(sanitize(concrete.name()));
        sb.append("__").append(sanitize(implMethod.name()));
        appendParamSignature(sb, implMethod.signature());
        sb.append("__R").append(encodeType(expectedReturnType));
        return sb.toString();
    }

    private static void appendParamSignature(StringBuilder sb, FunctionSemanticType sig) {
        List<SemanticType> params = sig.parameterTypes();
        if (params.isEmpty()) {
            sb.append("__v");
        } else {
            sb.append("__");
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) {
                    sb.append('_');
                }
                sb.append(encodeType(params.get(i)));
                if (sig.variadic() && i == params.size() - 1) {
                    sb.append("var");
                }
            }
        }
    }

    private static String encodeType(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> p.displayName();
            case StringSemanticType _ -> "str";
            case ObjectSemanticType _ -> "obj";
            case CompositeSemanticType c -> "T" + c.ownerModule().manglePrefix() + sanitize(c.name());
            case PointerSemanticType ptr -> "P" + encodeType(ptr.pointee());
            case ManagedRefSemanticType ref -> "R" + encodeType(ref.target());
            case SliceSemanticType slice -> "S" + encodeType(slice.elementType());
            case FunctionSemanticType fn -> {
                StringBuilder sb = new StringBuilder("F").append(encodeType(fn.returnType()));
                for (SemanticType p : fn.parameterTypes()) {
                    sb.append('_').append(encodeType(p));
                }
                sb.append('E');
                yield sb.toString();
            }
            case NullType _ -> "null";
            case ErrorType _ -> "err";
        };
    }

    private static String sanitize(String identifier) {
        StringBuilder sb = new StringBuilder(identifier.length());
        for (int i = 0; i < identifier.length(); i++) {
            char ch = identifier.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_') {
                sb.append(ch);
            } else {
                sb.append(String.format("u%04x", (int) ch));
            }
        }
        return sb.toString();
    }
}