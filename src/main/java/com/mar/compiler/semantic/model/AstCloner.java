package com.mar.compiler.semantic.model;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;

/**
 * Produces deep structural copies of AST record trees so each monomorphized generic
 * specialization has distinct AST node identities for {@link SemanticModel}'s
 * {@code IdentityHashMap}-backed tables.
 */
public final class AstCloner {

    private AstCloner() {
    }

    @SuppressWarnings("unchecked")
    public static <T> T deepClone(T obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof List<?> list) {
            if (list.isEmpty()) {
                return (T) List.of();
            }
            List<Object> copy = new ArrayList<>(list.size());
            for (Object elem : list) {
                copy.add(deepClone(elem));
            }
            return (T) List.copyOf(copy);
        }
        Class<?> cls = obj.getClass();
        if (cls.isRecord() && cls.getName().startsWith("com.mar.compiler.ast.")) {
            try {
                RecordComponent[] components = cls.getRecordComponents();
                Class<?>[] paramTypes = new Class<?>[components.length];
                Object[] args = new Object[components.length];
                for (int i = 0; i < components.length; i++) {
                    paramTypes[i] = components[i].getType();
                    Object val = components[i].getAccessor().invoke(obj);
                    args[i] = deepClone(val);
                }
                Constructor<?> ctor = cls.getDeclaredConstructor(paramTypes);
                return (T) ctor.newInstance(args);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to clone AST node " + cls.getName(), e);
            }
        }
        return obj;
    }

    public static Statement cloneAsConcreteType(Statement typeDecl) {
        Statement cloned = deepClone(typeDecl);
        return switch (cloned) {
            case StructDeclarationStatement s -> new StructDeclarationStatement(
                    s.annotations(), s.modifiers(), s.keyword(), s.name(),
                    List.of(), s.implementedInterfaces(), s.members()
            );
            case UnionDeclarationStatement u -> new UnionDeclarationStatement(
                    u.annotations(), u.modifiers(), u.keyword(), u.name(),
                    List.of(), u.implementedInterfaces(), u.members()
            );
            case ClassDeclarationStatement c -> new ClassDeclarationStatement(
                    c.annotations(), c.modifiers(), c.keyword(), c.name(),
                    List.of(), c.superClass(), c.implementedInterfaces(), c.permittedSubtypes(), c.members()
            );
            case InterfaceDeclarationStatement i -> new InterfaceDeclarationStatement(
                    i.annotations(), i.modifiers(), i.keyword(), i.name(),
                    List.of(), i.extendedInterfaces(), i.permittedSubtypes(), i.members()
            );
            default -> throw new IllegalArgumentException(
                    "Not a generic composite declaration: " + typeDecl.getClass().getSimpleName()
            );
        };
    }

    public static FunctionDeclarationStatement cloneAsConcreteFunction(FunctionDeclarationStatement fn) {
        FunctionDeclarationStatement cloned = deepClone(fn);
        return new FunctionDeclarationStatement(
                cloned.annotations(),
                cloned.modifiers(),
                List.of(),
                cloned.returnType(),
                cloned.name(),
                cloned.parameters(),
                cloned.thrownTypes(),
                cloned.body()
        );
    }

    public static FunctionDeclarationStatement withRewrittenParameters(
            FunctionDeclarationStatement fn,
            List<Parameter> rewrittenParameters
    ) {
        return new FunctionDeclarationStatement(
                fn.annotations(),
                fn.modifiers(),
                fn.typeParameters(),
                fn.returnType(),
                fn.name(),
                rewrittenParameters,
                fn.thrownTypes(),
                fn.body()
        );
    }
}