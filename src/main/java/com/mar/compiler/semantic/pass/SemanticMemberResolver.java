package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.util.*;

/**
 * Resolves member accesses on values, {@code super}, static types, modules, primitives, built-in types, and static/dynamic {@code dummy} values.
 */
final class SemanticMemberResolver {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    SemanticMemberResolver(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    SemanticType analyzeMemberAccess(MemberAccessExpression expr, AnalysisContext context) {
        // Caso 0: acesso via 'super.campo' ou 'super.metodo(...)'.
        if (expr.object() instanceof SuperExpression superExpr) {
            return resolveSuperMemberAccess(expr, superExpr, context);
        }

        // Caso 0.5: acesso via binding ativo de 'has set' (ex.: obj.vec = ... ou this.h = ...), ignorado quando '.this.'.
        if (!expr.directThis()) {
            Object recvKey = null;
            VariableSymbol recvVar = null;
            if (expr.object() instanceof IdentifierExpression idExpr) {
                Optional<VariableSymbol> recvVarOpt = sa.patPass.resolveVariableForHasSet(idExpr.token().lexeme(), context);
                if (recvVarOpt.isPresent()) {
                    recvVar = recvVarOpt.get();
                    recvKey = recvVar;
                }
            } else if (expr.object() instanceof ThisExpression && context.isThisAllowed()) {
                recvKey = SemanticAnalyzer.THIS_RECEIVER_KEY;
            }
            if (recvKey != null) {
                Optional<HasSetBinding> hsOpt = sa.patPass.resolveHasSetBinding(context.scope(), recvKey, expr.identifier().lexeme());
                if (hsOpt.isPresent()) {
                    HasSetBinding hs = hsOpt.get();
                    if (recvVar != null) {
                        model.recordSymbol(expr.object(), recvVar);
                        model.recordExpressionType(expr.object(), recvVar.type());
                    } else {
                        CompositeSemanticType curOwner = context.currentType();
                        SemanticType thisType = (curOwner.isReferenceType() || curOwner.isEnum())
                                ? curOwner
                                : new PointerSemanticType(curOwner);
                        model.recordExpressionType(expr.object(), thisType);
                    }
                    if (expr.safe()) {
                        model.diagnostics().error("E3065", expr.identifier().pos(), "Safe member access '?.' cannot be used on 'has set' binding.");
                        return ErrorType.INSTANCE;
                    }
                    ResolvedMember member = new ResolvedMember(
                            MemberKind.HAS_SET_BINDING, hs.bindingName(), hs.attributeType(), false, false, false
                    );
                    model.recordMember(expr, member);
                    model.recordHasSetTarget(expr, hs);
                    return hs.attributeType();
                }
            }
        }

        // Caso 0.75: acesso estático em tipo genérico parametrizado (ex.: Box<int>.COUNT, mod.Box<int>.create(...)).
        if (expr.hasObjectTypeArguments()) {
            Optional<GenericTypeTemplate> tplOpt = sa.callPass.resolveGenericTypeTemplateFromExpr(expr.object(), context);
            if (tplOpt.isEmpty()) {
                return ErrorType.INSTANCE;
            }
            List<SemanticType> resolvedTypeArgs = new ArrayList<>(expr.objectTypeArguments().size());
            for (MarType argAst : expr.objectTypeArguments()) {
                resolvedTypeArgs.add(sa.resolver(context).resolve(argAst));
            }
            SemanticType specialized = model.genericInstantiator().instantiateType(tplOpt.get(), resolvedTypeArgs, expr.pos());
            if (!(specialized instanceof CompositeSemanticType concrete)) {
                return ErrorType.INSTANCE;
            }
            TypeSymbol specSym = new TypeSymbol(concrete);
            model.recordSymbol(expr.object(), specSym);
            model.recordExpressionType(expr.object(), concrete);
            return resolveStaticTypeMemberAccess(expr, null, specSym, context);
        }

        // Caso 0.8: membros estáticos em tipos primitivos (ex.: int.MAX_VALUE, int.parse("42"), double.isNaN(x)).
        if (expr.object() instanceof IdentifierExpression idExpr && idExpr.token().type().isTypeKeyword()) {
            return resolvePrimitiveStaticMemberAccess(expr, idExpr, context);
        }

        // Caso 0a: qualificador de módulo ou parâmetro de tipo genérico vinculado (ex.: vec.PI, T.POS_INF, T.isNaN(x)).
        if (expr.object() instanceof IdentifierExpression idExpr
                && !sa.isValueIdentifierInScope(idExpr.token().lexeme(), context)) {
            SemanticType boundType = context.typeBindings().get(idExpr.token().lexeme());
            if (boundType != null) {
                SemanticType unwrappedBound = QualifiedSemanticType.unwrap(boundType);
                if (unwrappedBound instanceof PrimitiveType boundPrim && !boundPrim.isVoid()) {
                    return resolvePrimitiveStaticMemberAccessForPrimitive(expr, idExpr, boundPrim, context);
                }
                if (unwrappedBound == StringSemanticType.INSTANCE) {
                    return resolveStringStaticMemberAccess(expr, idExpr, context);
                }
                if (unwrappedBound instanceof CompositeSemanticType boundComp) {
                    return resolveStaticTypeMemberAccess(expr, idExpr, new TypeSymbol(boundComp), context);
                }
            }
            Optional<SemanticModel> aliasOpt = model.getImportedModuleAlias(idExpr.token().lexeme());
            if (aliasOpt.isPresent()) {
                return resolveModuleMemberAccess(expr, idExpr, aliasOpt.get(), context);
            }
            Optional<TypeSymbol> typeOpt = resolveTypeSymbol(idExpr.token().lexeme(), idExpr.pos(), context);
            if (typeOpt.isPresent()) {
                return resolveStaticTypeMemberAccess(expr, idExpr, typeOpt.get(), context);
            }
        }

        // Caso 0b: acesso encadeado sobre qualificador de módulo ou tipo aninhado (ex.: v.Point.origin(), Outer.Inner.x, Box<int>.Node.create()).
        SemanticType rawObjectType = sa.visitExpression(expr.object(), context.withoutCalleeAndExpectedType());
        if (expr.object() instanceof MemberAccessExpression objMem
                && model.getResolvedMember(objMem).map(m -> m.kind() == MemberKind.MODULE_TYPE).orElse(false)
                && model.getSymbol(objMem).orElse(null) instanceof TypeSymbol typeSym) {
            return resolveStaticTypeMemberAccess(expr, null, typeSym, context);
        }
        return finishMemberAccessOnValue(expr, rawObjectType, context);
    }

    private SemanticType resolveSuperMemberAccess(
            MemberAccessExpression expr,
            SuperExpression superExpr,
            AnalysisContext context
    ) {
        if (!context.isThisAllowed() || context.currentType() == null || !context.currentType().isClass()) {
            String msg = sa.isInConstructorPrologue()
                    ? "Cannot reference 'super' before 'super(...)' or 'this(...)' has been called."
                    : "'super' can only be used inside an instance method or constructor of a class.";
            model.diagnostics().error("E3082", superExpr.pos(), msg);
            return ErrorType.INSTANCE;
        }
        CompositeSemanticType currentClass = context.currentType();
        if (currentClass.superClass().isEmpty()) {
            model.diagnostics().error(
                    "E3082",
                    superExpr.pos(),
                    "Class '" + currentClass.name() + "' has no superclass."
            );
            return ErrorType.INSTANCE;
        }
        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on 'super'."
            );
            return ErrorType.INSTANCE;
        }

        CompositeSemanticType superCls = currentClass.superClass().get();
        model.recordExpressionType(superExpr, superCls);
        String memberName = expr.identifier().lexeme();

        List<FunctionSymbol> superMethods = superCls.resolveInstanceMethodsInHierarchy(memberName);
        if (context.isExpectingCallee() && !superMethods.isEmpty()) {
            ResolvedMember member = new ResolvedMember(
                    MemberKind.USER_METHOD, memberName, superMethods.getFirst().signature(), true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        Optional<FieldSymbol> fieldOpt = superCls.resolveFieldInHierarchy(memberName);
        if (fieldOpt.isPresent()) {
            FieldSymbol field = fieldOpt.get();
            if (!sa.isMemberAccessible(field.modifiers(), field.owner(), currentClass, !field.isStatic(), context)) {
                sa.reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                return ErrorType.INSTANCE;
            }
            MemberKind kind = field.isStatic() ? MemberKind.STATIC_FIELD : MemberKind.CLASS_FIELD;
            ResolvedMember member = new ResolvedMember(kind, memberName, field.type(), false, field.isConst(), false);
            sa.checkDeprecated(field, "Field", field.owner().name() + "." + memberName, expr.identifier().pos());
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        Optional<CompositeSemanticType.PropertyInfo> superPropOpt = superCls.resolvePropertyInHierarchy(memberName);
        if (superPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = superPropOpt.get();
            if (!sa.validatePropertyAccess(prop, currentClass, !prop.isStatic(), expr.identifier().pos(), context, expr, false)) {
                return ErrorType.INSTANCE;
            }
            if (context.isWriteOnlyTarget() && prop.setter().isPresent()
                    && prop.setter().get().modifiers().contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error("E3088", expr.identifier().pos(), "Cannot directly invoke abstract property setter '" + memberName + "' via 'super'.");
                return ErrorType.INSTANCE;
            }
            if (!context.isWriteOnlyTarget() && prop.getter().isPresent()
                    && prop.getter().get().modifiers().contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error("E3088", expr.identifier().pos(), "Cannot directly invoke abstract property getter '" + memberName + "' via 'super'.");
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter(), false);
            sa.checkDeprecated(prop, "Property", prop.owner().name() + "." + memberName, expr.identifier().pos());
            model.recordMember(expr, member);
            model.recordResolvedProperty(expr, prop);
            return prop.type();
        }

        if (!superMethods.isEmpty()) {
            if (!context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.USER_METHOD, memberName, superMethods.getFirst().signature(), true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        ResolvedMember builtIn = resolveBuiltInMember(superCls, memberName, false);
        if (builtIn != null) {
            if (builtIn.isMethod() && !context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Built-in method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            model.recordMember(expr, builtIn);
            return builtIn.type();
        }

        model.diagnostics().error(
                "E3066",
                expr.identifier().pos(),
                "Superclass '" + superCls.name() + "' has no member named '" + memberName + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType finishMemberAccessOnValue(
            MemberAccessExpression expr,
            SemanticType rawObjectType,
            AnalysisContext context
    ) {
        if (rawObjectType.isError()) {
            return ErrorType.INSTANCE;
        }

        if (expr.safe() && !rawObjectType.isNullable()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' requires a nullable type (got '" + rawObjectType.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }

        boolean autoDeref = false;
        boolean viaConstRef = QualifiedSemanticType.isConst(rawObjectType);
        SemanticType baseType = QualifiedSemanticType.unwrap(rawObjectType);
        if (baseType instanceof OptionalSemanticType(SemanticType inner)) {
            if (!expr.safe()) {
                String mName = expr.identifier().lexeme();
                if ("toString".equals(mName) || "hashCode".equals(mName) || "equals".equals(mName)) {
                    ResolvedMember optBi = resolveBuiltInMember(baseType, mName, false);
                    if (optBi != null) {
                        if (!context.isExpectingCallee()) {
                            model.diagnostics().error("E3067", expr.identifier().pos(),
                                    "Built-in method '" + mName + "' must be called with '()'.");
                            return ErrorType.INSTANCE;
                        }
                        model.recordMember(expr, optBi);
                        return optBi.type();
                    }
                }
                model.diagnostics().error("E3065", expr.identifier().pos(),
                        "Cannot directly access member '" + mName + "' on optional type '" + baseType.displayName()
                                + "'; use '?.' or unwrap with '!' / '??'.");
                return ErrorType.INSTANCE;
            }
            baseType = inner;
        }
        if (baseType instanceof PointerSemanticType(SemanticType pointee)) {
            viaConstRef = viaConstRef || QualifiedSemanticType.isConst(pointee);
            baseType = QualifiedSemanticType.unwrap(pointee);
            autoDeref = true;
        } else if (baseType instanceof ManagedRefSemanticType(SemanticType target)) {
            viaConstRef = viaConstRef || QualifiedSemanticType.isConst(target);
            baseType = QualifiedSemanticType.unwrap(target);
            autoDeref = true;
        }

        String memberName = expr.identifier().lexeme();

        // Caso 1.5: dummy dinâmico / sealed dummy / dummy const (campos dinâmicos + reflexão).
        if (baseType instanceof DummySemanticType dummyType) {
            return resolveDynamicDummyMemberAccess(expr, dummyType, memberName, autoDeref, context);
        }

        // Caso 1.6: encadeamento dinâmico direto em DynamicValue (ex.: d.nested.field, d.nested?.field, d.items.length, d.nested.has("k")).
        if (baseType == DynamicValueType.INSTANCE) {
            return resolveDynamicValueMemberAccess(expr, memberName, autoDeref, context);
        }

        // Caso 1.75: binding nomeado de constraint genérica 'has' / 'has set' (ex.: <T has Vec2 vec> -> t.vec), ignorado quando '.this.'.
        if (!expr.directThis() && baseType instanceof CompositeSemanticType compBase) {
            Optional<SemanticModel.GenericHasBinding> ghbOpt = sa.resolveGenericHasBinding(compBase, memberName);
            if (ghbOpt.isPresent()) {
                return resolveGenericHasMemberAccess(expr, ghbOpt.get(), autoDeref, context);
            }
        }

        // Caso 1.9: chamadas de métodos embutidos em dummy estático têm precedência sobre campos de mesmo nome (ex.: int get vs .get("x")).
        if (baseType instanceof CompositeSemanticType staticDummy && staticDummy.isDummy() && context.isExpectingCallee()) {
            if ("forceSet".equals(memberName) || "setIfAbsent".equals(memberName)
                    || "remove".equals(memberName) || "clear".equals(memberName)
                    || "addAll".equals(memberName) || "addAllIfAbsent".equals(memberName)) {
                model.diagnostics().error(
                        "E3030",
                        expr.identifier().pos(),
                        "Layout-mutating method '" + memberName + "' cannot be called on static dummy '" + staticDummy.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember staticDummyMethod = resolveStaticDummyReflectionMember(staticDummy, memberName, autoDeref);
            if (staticDummyMethod != null && staticDummyMethod.isMethod()) {
                model.recordMember(expr, staticDummyMethod);
                return staticDummyMethod.type();
            }
            if ("toString".equals(memberName) || "hashCode".equals(memberName) || "equals".equals(memberName)) {
                ResolvedMember builtInMethod = resolveBuiltInMember(staticDummy, memberName, autoDeref);
                if (builtInMethod != null) {
                    model.recordMember(expr, builtInMethod);
                    return builtInMethod.type();
                }
            }
        }

        // Caso 2: campo ou método definido pelo usuário em struct/union/class/interface/dummy estático.
        if (baseType instanceof CompositeSemanticType composite) {
            List<FunctionSymbol> userMethods = composite.resolveInstanceMethodsInHierarchy(memberName);
            List<GenericFunctionTemplate> genericMethods = composite.resolveGenericInstanceMethodsInHierarchy(memberName);
            if (context.isExpectingCallee() && (!userMethods.isEmpty() || !genericMethods.isEmpty())) {
                SemanticType placeholderSig = !userMethods.isEmpty()
                        ? userMethods.getFirst().signature()
                        : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
                ResolvedMember member = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, placeholderSig, true, true, autoDeref
                );
                model.recordMember(expr, member);
                return member.type();
            }

            Optional<FieldSymbol> fieldOpt = (composite.isEnum()
                    && expr.object() instanceof ThisExpression
                    && context.currentEnumVariant() != null)
                    ? context.currentEnumVariant().resolveField(memberName)
                    .or(() -> composite.resolveFieldInHierarchy(memberName))
                    : composite.resolveFieldInHierarchy(memberName);
            if (fieldOpt.isPresent()) {
                FieldSymbol field = fieldOpt.get();
                if (!sa.isMemberAccessible(field.modifiers(), field.owner(), composite, !field.isStatic(), context)) {
                    sa.reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                    return ErrorType.INSTANCE;
                }
                MemberKind kind = field.isStatic()
                        ? MemberKind.STATIC_FIELD
                        : switch (composite.kind()) {
                    case CLASS, DUMMY -> MemberKind.CLASS_FIELD;
                    case STRUCT -> MemberKind.STRUCT_FIELD;
                    case ENUM -> MemberKind.ENUM_FIELD;
                    default -> MemberKind.UNION_FIELD;
                };
                boolean readOnlyField = field.isConst() || (viaConstRef && !field.isStatic());
                SemanticType resultType = expr.safe() ? safeWrapType(field.type()) : field.type();
                ResolvedMember member = new ResolvedMember(kind, memberName, field.type(), false, readOnlyField, autoDeref);
                model.recordMember(expr, member);
                model.recordResolvedField(expr, field);
                return resultType;
            }

            Optional<CompositeSemanticType.PropertyInfo> propOpt = composite.resolvePropertyInHierarchy(memberName);
            if (propOpt.isPresent()) {
                CompositeSemanticType.PropertyInfo prop = propOpt.get();
                boolean onThis = expr.object() instanceof ThisExpression;
                if (!sa.validatePropertyAccess(prop, composite, !prop.isStatic(), expr.identifier().pos(), context, expr, onThis)) {
                    return ErrorType.INSTANCE;
                }
                SemanticType resultType = expr.safe() ? safeWrapType(prop.type()) : prop.type();
                ResolvedMember member = new ResolvedMember(
                        MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter() || viaConstRef, autoDeref
                );
                model.recordMember(expr, member);
                model.recordResolvedProperty(expr, prop);
                return resultType;
            }

            if (!userMethods.isEmpty() || !genericMethods.isEmpty()) {
                if (!context.isExpectingCallee()) {
                    model.diagnostics().error(
                            "E3067",
                            expr.identifier().pos(),
                            "Method '" + memberName + "' must be called with '()'."
                    );
                    return ErrorType.INSTANCE;
                }
                SemanticType placeholderSig = !userMethods.isEmpty()
                        ? userMethods.getFirst().signature()
                        : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
                ResolvedMember member = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, placeholderSig, true, true, autoDeref
                );
                model.recordMember(expr, member);
                return member.type();
            }
        }

        // Caso 2.5: reflexão em dummy estático (.fieldCount, .fields, .hasField, .get, .typeOf, .isDynamic, .toDynamic, .set, .clone).
        if (baseType instanceof CompositeSemanticType staticDummy && staticDummy.isDummy()) {
            if ("forceSet".equals(memberName) || "setIfAbsent".equals(memberName)
                    || "remove".equals(memberName) || "clear".equals(memberName)
                    || "addAll".equals(memberName) || "addAllIfAbsent".equals(memberName)) {
                model.diagnostics().error(
                        "E3030",
                        expr.identifier().pos(),
                        "Layout-mutating method '" + memberName + "' cannot be called on static dummy '" + staticDummy.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            ResolvedMember staticDummyMem = resolveStaticDummyReflectionMember(staticDummy, memberName, autoDeref);
            if (staticDummyMem != null) {
                if (staticDummyMem.isMethod() && !context.isExpectingCallee()) {
                    model.diagnostics().error("E3067", expr.identifier().pos(), "Dummy method '" + memberName + "' must be called with '()'.");
                    return ErrorType.INSTANCE;
                }
                SemanticType resultType = (expr.safe() && !staticDummyMem.isMethod())
                        ? safeWrapType(staticDummyMem.type()) : staticDummyMem.type();
                model.recordMember(expr, staticDummyMem);
                return resultType;
            }
        }

        // Caso 2.5: membros/métodos de instância declarados no companion Mar do tipo primitivo ou 'string' em 'core'.
        CompositeSemanticType companion = BuiltinTypes.primitiveCompanionOf(baseType);
        if (companion != null) {
            List<FunctionSymbol> compMethods = companion.resolveInstanceMethodsInHierarchy(memberName).stream()
                    .filter(m -> sa.isMemberAccessible(m.modifiers(), companion, companion, true, context))
                    .toList();
            List<GenericFunctionTemplate> compGenMethods = companion.resolveGenericInstanceMethodsInHierarchy(memberName).stream()
                    .filter(m -> sa.isMemberAccessible(m.modifiers(), companion, companion, true, context))
                    .toList();
            if (!compMethods.isEmpty() || !compGenMethods.isEmpty()) {
                if (!context.isExpectingCallee()) {
                    model.diagnostics().error(
                            "E3067",
                            expr.identifier().pos(),
                            "Built-in method '" + memberName + "' must be called with '()'."
                    );
                    return ErrorType.INSTANCE;
                }
                SemanticType placeholderSig = !compMethods.isEmpty()
                        ? compMethods.getFirst().signature()
                        : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
                ResolvedMember compMember = new ResolvedMember(
                        MemberKind.USER_METHOD, memberName, placeholderSig, true, true, autoDeref
                );
                model.recordMember(expr, compMember);
                return compMember.type();
            }
            Optional<CompositeSemanticType.PropertyInfo> compPropOpt = companion.resolvePropertyInHierarchy(memberName);
            if (compPropOpt.isPresent()) {
                CompositeSemanticType.PropertyInfo compProp = compPropOpt.get();
                if (!compProp.isStatic() && sa.isMemberAccessible(compProp.modifiers(), compProp.owner(), companion, true, context)) {
                    if (sa.validatePropertyAccess(compProp, companion, true, expr.identifier().pos(), context, expr, viaConstRef)) {
                        ResolvedMember propMem = new ResolvedMember(
                                MemberKind.PROPERTY, memberName, compProp.type(), false, !compProp.hasSetter(), autoDeref
                        );
                        model.recordMember(expr, propMem);
                        model.recordResolvedProperty(expr, compProp);
                        return expr.safe() ? safeWrapType(compProp.type()) : compProp.type();
                    }
                    return ErrorType.INSTANCE;
                }
            }
        }

        // Caso 3: membros e métodos embutidos (string, slices, equals/hashCode/toString).
        ResolvedMember member = resolveBuiltInMember(baseType, memberName, autoDeref);
        if (member != null
                && member.kind() == MemberKind.SLICE_BUFFER
                && baseType instanceof FixedArraySemanticType(SemanticType faElem, long _)
                && viaConstRef
                && !QualifiedSemanticType.isConst(faElem)) {
            member = new ResolvedMember(
                    MemberKind.SLICE_BUFFER,
                    "buffer",
                    new PointerSemanticType(new QualifiedSemanticType(faElem, true, false)),
                    false,
                    true,
                    autoDeref
            );
        }
        if (member == null) {
            if (autoDeref && (baseType instanceof PointerSemanticType || baseType instanceof ManagedRefSemanticType)) {
                model.diagnostics().error(
                        "E3066",
                        expr.identifier().pos(),
                        "Type '" + rawObjectType.displayName()
                                + "' requires explicit dereference ('*') for multi-level pointers; auto-deref applies to at most 1 level."
                );
            } else {
                model.diagnostics().error(
                        "E3066",
                        expr.identifier().pos(),
                        "Type '" + baseType.displayName() + "' has no member named '" + memberName + "'."
                );
            }
            return ErrorType.INSTANCE;
        }

        if (member.isMethod() && !context.isExpectingCallee()) {
            model.diagnostics().error(
                    "E3067",
                    expr.identifier().pos(),
                    "Built-in method '" + memberName + "' must be called with '()'."
            );
            return ErrorType.INSTANCE;
        }

        SemanticType resultType = (expr.safe() && !member.isMethod()) ? safeWrapType(member.type()) : member.type();
        model.recordMember(expr, member);
        return resultType;
    }

    private SemanticType resolveGenericHasMemberAccess(
            MemberAccessExpression expr,
            SemanticModel.GenericHasBinding ghb,
            boolean autoDeref,
            AnalysisContext context
    ) {
        SemanticType resultType = expr.safe() ? safeWrapType(ghb.attributeType()) : ghb.attributeType();
        HasResolution res = ghb.resolution();
        boolean readOnly = !ghb.writable();
        if (readOnly && context.isWriteOnlyTarget()) {
            model.diagnostics().error(
                    "E3030",
                    expr.identifier().pos(),
                    "Generic 'has' binding '" + ghb.bindingName() + "' is read-only; declare 'has set "
                            + ghb.attributeType().displayName() + " " + ghb.bindingName() + "' to allow writes."
            );
            return ErrorType.INSTANCE;
        }

        // Exact-type field: direct zero-cost field access (supports t.vec.x++ on struct fields when 'has set')!
        if (res.kind() == HasResolution.Kind.STATIC_FIELD && res.field().type().equals(ghb.attributeType())) {
            FieldSymbol field = res.field();
            CompositeSemanticType owner = res.resolvedOwner();
            MemberKind kind = switch (owner.kind()) {
                case CLASS, DUMMY -> MemberKind.CLASS_FIELD;
                case STRUCT -> MemberKind.STRUCT_FIELD;
                case ENUM -> MemberKind.ENUM_FIELD;
                default -> MemberKind.UNION_FIELD;
            };
            ResolvedMember member = new ResolvedMember(kind, field.name(), field.type(), false, readOnly, autoDeref);
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        // Exact-type property: direct property dispatch!
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY && res.property().type().equals(ghb.attributeType())) {
            CompositeSemanticType.PropertyInfo prop = res.property();
            ResolvedMember member = new ResolvedMember(MemberKind.PROPERTY, prop.name(), prop.type(), false, readOnly, autoDeref);
            model.recordMember(expr, member);
            model.recordResolvedProperty(expr, prop);
            return prop.type();
        }

        // Covariant field/property, record accessor, or method delegate
        ResolvedMember member = new ResolvedMember(
                MemberKind.GENERIC_HAS_BINDING, ghb.bindingName(), ghb.attributeType(), false, readOnly, autoDeref
        );
        model.recordMember(expr, member);
        model.recordGenericHasTarget(expr, ghb);
        return resultType;
    }

    private ResolvedMember resolveStaticDummyReflectionMember(CompositeSemanticType owner, String memberName, boolean autoDeref) {
        return switch (memberName) {
            case "fieldCount" -> new ResolvedMember(
                    MemberKind.DUMMY_FIELD_COUNT, "fieldCount", PrimitiveType.ULONG, false, true, autoDeref
            );
            case "fields" -> new ResolvedMember(
                    MemberKind.DUMMY_FIELDS, "fields", TypeCompatibility.STRING_SLICE_TYPE, false, true, autoDeref
            );
            case "hasField" -> new ResolvedMember(
                    MemberKind.DUMMY_HAS, "hasField",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "get" -> new ResolvedMember(
                    MemberKind.DUMMY_GET, "get",
                    new FunctionSemanticType(DynamicValueType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "typeOf" -> new ResolvedMember(
                    MemberKind.DUMMY_TYPE_OF, "typeOf",
                    new FunctionSemanticType(StringSemanticType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "isDynamic" -> new ResolvedMember(
                    MemberKind.DUMMY_IS_DYNAMIC, "isDynamic",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of()),
                    true, true, autoDeref
            );
            case "toDynamic" -> new ResolvedMember(
                    MemberKind.DUMMY_TO_DYNAMIC, "toDynamic",
                    new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                    true, true, autoDeref
            );
            case "dynamicCopy" -> new ResolvedMember(
                    MemberKind.DUMMY_DYNAMIC_COPY, "dynamicCopy",
                    new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                    true, true, autoDeref
            );
            case "clone" -> new ResolvedMember(
                    MemberKind.DUMMY_CLONE, "clone",
                    new FunctionSemanticType(owner, List.of()),
                    true, true, autoDeref
            );
            case "set" -> new ResolvedMember(
                    MemberKind.DUMMY_SET, "set",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                    true, true, autoDeref
            );
            case "matchesSchema" -> new ResolvedMember(
                    MemberKind.DUMMY_MATCHES_SCHEMA, "matchesSchema",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "sameSchema" -> new ResolvedMember(
                    MemberKind.DUMMY_SAME_SCHEMA, "sameSchema",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            case "equals" -> new ResolvedMember(
                    MemberKind.BUILTIN_EQUALS, "equals",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                    true, true, autoDeref
            );
            default -> null;
        };
    }

    private SemanticType resolveDynamicDummyMemberAccess(
            MemberAccessExpression expr,
            DummySemanticType dummyType,
            String memberName,
            boolean autoDeref,
            AnalysisContext context
    ) {
        if (context.isWriteOnlyTarget() && DeclarationCollector.DUMMY_BUILTIN_PROPERTIES.contains(memberName)) {
            model.diagnostics().error(
                    "E3030",
                    expr.identifier().pos(),
                    "Built-in dummy property '" + memberName + "' is read-only."
            );
            return ErrorType.INSTANCE;
        }
        if (!context.isWriteOnlyTarget()) {
            ResolvedMember refl = switch (memberName) {
                case "fieldCount" -> new ResolvedMember(
                        MemberKind.DUMMY_FIELD_COUNT, "fieldCount", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "fields" -> new ResolvedMember(
                        MemberKind.DUMMY_FIELDS, "fields", TypeCompatibility.STRING_SLICE_TYPE, false, true, autoDeref
                );
                case "hasField" -> new ResolvedMember(
                        MemberKind.DUMMY_HAS, "hasField",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.DUMMY_GET, "get",
                        new FunctionSemanticType(DynamicValueType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "typeOf" -> new ResolvedMember(
                        MemberKind.DUMMY_TYPE_OF, "typeOf",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "isDynamic" -> new ResolvedMember(
                        MemberKind.DUMMY_IS_DYNAMIC, "isDynamic",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of()),
                        true, true, autoDeref
                );
                case "toDynamic" -> new ResolvedMember(
                        MemberKind.DUMMY_TO_DYNAMIC, "toDynamic",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "dynamicCopy" -> new ResolvedMember(
                        MemberKind.DUMMY_DYNAMIC_COPY, "dynamicCopy",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.DUMMY_SET, "set",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "forceSet" -> new ResolvedMember(
                        MemberKind.DUMMY_FORCE_SET, "forceSet",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "setIfAbsent" -> new ResolvedMember(
                        MemberKind.DUMMY_SET_IF_ABSENT, "setIfAbsent",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "remove" -> new ResolvedMember(
                        MemberKind.DUMMY_REMOVE, "remove",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "clear" -> new ResolvedMember(
                        MemberKind.DUMMY_CLEAR, "clear",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                        true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.DUMMY_CLONE, "clone",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "addAll" -> new ResolvedMember(
                        MemberKind.DUMMY_ADD_ALL, "addAll",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "addAllIfAbsent" -> new ResolvedMember(
                        MemberKind.DUMMY_ADD_ALL_IF_ABSENT, "addAllIfAbsent",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "matchesSchema" -> new ResolvedMember(
                        MemberKind.DUMMY_MATCHES_SCHEMA, "matchesSchema",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "sameSchema" -> new ResolvedMember(
                        MemberKind.DUMMY_SAME_SCHEMA, "sameSchema",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "toString" -> new ResolvedMember(
                        MemberKind.BUILTIN_TO_STRING, "toString",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "hashCode" -> new ResolvedMember(
                        MemberKind.BUILTIN_HASH_CODE, "hashCode",
                        new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                        true, true, autoDeref
                );
                case "equals" -> new ResolvedMember(
                        MemberKind.BUILTIN_EQUALS, "equals",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DummySemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                default -> null;
            };
            if (refl != null) {
                if (refl.isMethod()) {
                    if (context.isExpectingCallee()) {
                        boolean isLayoutMutator = refl.kind() == MemberKind.DUMMY_FORCE_SET
                                || refl.kind() == MemberKind.DUMMY_SET_IF_ABSENT
                                || refl.kind() == MemberKind.DUMMY_REMOVE
                                || refl.kind() == MemberKind.DUMMY_CLEAR
                                || refl.kind() == MemberKind.DUMMY_ADD_ALL
                                || refl.kind() == MemberKind.DUMMY_ADD_ALL_IF_ABSENT;
                        CompositeSemanticType knownStatic = sa.dummyPass.knownStaticDummyTypeOf(expr.object());
                        if (isLayoutMutator && knownStatic != null) {
                            model.diagnostics().error(
                                    "E3030",
                                    expr.identifier().pos(),
                                    "Layout-mutating method '" + memberName + "' cannot be called on static dummy '"
                                            + knownStatic.name() + "'."
                            );
                            return ErrorType.INSTANCE;
                        }
                        model.recordMember(expr, refl);
                        return refl.type();
                    }
                    // If NOT called with '()', allow dynamic field of the same name (e.g. d.get = 5)
                } else {
                    SemanticType resultType = expr.safe() ? safeWrapType(refl.type()) : refl.type();
                    model.recordMember(expr, refl);
                    return resultType;
                }
            }
        }

        // Aggressive static typing when the dummy expression is statically inferred to hold an exact static dummy!
        CompositeSemanticType exactStatic = sa.dummyPass.exactStaticDummyTypeOf(expr.object());
        if (exactStatic != null && exactStatic.resolveFieldInHierarchy(memberName).isEmpty()) {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Static dummy '" + exactStatic.name() + "' has no field named '" + memberName + "'."
            );
            return ErrorType.INSTANCE;
        }

        ResolvedMember dynField = new ResolvedMember(
                MemberKind.DUMMY_DYNAMIC_FIELD, memberName, DynamicValueType.INSTANCE, false, false, autoDeref
        );
        model.recordMember(expr, dynField);
        if (!context.isWriteOnlyTarget()) {
            sa.dummyPass.onDynamicFieldRead(expr, expr.object(), memberName);
        }
        return DynamicValueType.INSTANCE;
    }


    private SemanticType resolveDynamicValueMemberAccess(
            MemberAccessExpression expr,
            String memberName,
            boolean autoDeref,
            AnalysisContext context
    ) {
        if (!context.isWriteOnlyTarget()) {
            ResolvedMember refl = switch (memberName) {
                case "fieldCount" -> new ResolvedMember(MemberKind.DUMMY_FIELD_COUNT, "fieldCount", PrimitiveType.ULONG, false, true, autoDeref);
                case "fields" -> new ResolvedMember(MemberKind.DUMMY_FIELDS, "fields", TypeCompatibility.STRING_SLICE_TYPE, false, true, autoDeref);
                case "hasField" -> new ResolvedMember(
                        MemberKind.DUMMY_HAS, "hasField",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.DUMMY_GET, "get",
                        new FunctionSemanticType(DynamicValueType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "typeOf" -> new ResolvedMember(
                        MemberKind.DUMMY_TYPE_OF, "typeOf",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "isDynamic" -> new ResolvedMember(
                        MemberKind.DUMMY_IS_DYNAMIC, "isDynamic",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of()),
                        true, true, autoDeref
                );
                case "toDynamic" -> new ResolvedMember(
                        MemberKind.DUMMY_TO_DYNAMIC, "toDynamic",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "dynamicCopy" -> new ResolvedMember(
                        MemberKind.DUMMY_DYNAMIC_COPY, "dynamicCopy",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.DUMMY_SET, "set",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "forceSet" -> new ResolvedMember(
                        MemberKind.DUMMY_FORCE_SET, "forceSet",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "setIfAbsent" -> new ResolvedMember(
                        MemberKind.DUMMY_SET_IF_ABSENT, "setIfAbsent",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE, DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                case "remove" -> new ResolvedMember(
                        MemberKind.DUMMY_REMOVE, "remove",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE)),
                        true, true, autoDeref
                );
                case "clear" -> new ResolvedMember(
                        MemberKind.DUMMY_CLEAR, "clear",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                        true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.DUMMY_CLONE, "clone",
                        new FunctionSemanticType(DummySemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "toString" -> new ResolvedMember(
                        MemberKind.BUILTIN_TO_STRING, "toString",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true, true, autoDeref
                );
                case "hashCode" -> new ResolvedMember(
                        MemberKind.BUILTIN_HASH_CODE, "hashCode",
                        new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                        true, true, autoDeref
                );
                case "equals" -> new ResolvedMember(
                        MemberKind.BUILTIN_EQUALS, "equals",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(DynamicValueType.INSTANCE)),
                        true, true, autoDeref
                );
                default -> null;
            };
            if (refl != null) {
                if (refl.isMethod()) {
                    if (context.isExpectingCallee()) {
                        model.recordMember(expr, refl);
                        return refl.type();
                    }
                } else {
                    SemanticType resultType = expr.safe() ? safeWrapType(refl.type()) : refl.type();
                    model.recordMember(expr, refl);
                    return resultType;
                }
            }
        }
        ResolvedMember dynField = new ResolvedMember(
                MemberKind.DUMMY_DYNAMIC_FIELD, memberName, DynamicValueType.INSTANCE, false, false, autoDeref
        );
        model.recordMember(expr, dynField);
        return DynamicValueType.INSTANCE;
    }

    private SemanticType resolvePrimitiveStaticMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            AnalysisContext context
    ) {
        if (typeId.token().type() == TokenType.KW_STRING) {
            return resolveStringStaticMemberAccess(expr, typeId, context);
        }
        Optional<PrimitiveType> primOpt = PrimitiveType.fromTokenType(typeId.token().type());
        if (primOpt.isEmpty() || primOpt.get().isVoid()) {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Type '" + typeId.token().lexeme() + "' has no static members."
            );
            return ErrorType.INSTANCE;
        }
        return resolvePrimitiveStaticMemberAccessForPrimitive(expr, typeId, primOpt.get(), context);
    }

    private SemanticType resolveStringStaticMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            AnalysisContext context
    ) {
        if (expr.safe()) {
            model.recordExpressionType(typeId, StringSemanticType.INSTANCE);
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on type 'string'."
            );
            return ErrorType.INSTANCE;
        }
        CompositeSemanticType companion = BuiltinTypes.primitiveCompanionOf(StringSemanticType.INSTANCE);
        if (companion != null) {
            return resolveStaticTypeMemberAccess(expr, typeId, new TypeSymbol(companion), context);
        }
        model.recordExpressionType(typeId, StringSemanticType.INSTANCE);
        model.diagnostics().error("E3066", expr.identifier().pos(), "Type 'string' has no static member named '" + expr.identifier().lexeme() + "'.");
        return ErrorType.INSTANCE;
    }

    private SemanticType resolvePrimitiveStaticMemberAccessForPrimitive(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            PrimitiveType prim,
            AnalysisContext context
    ) {
        if (expr.safe()) {
            model.recordExpressionType(typeId, prim);
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on primitive type '" + prim.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }
        CompositeSemanticType companion = BuiltinTypes.primitiveCompanionOf(prim);
        if (companion != null) {
            return resolveStaticTypeMemberAccess(expr, typeId, new TypeSymbol(companion), context);
        }
        model.recordExpressionType(typeId, prim);
        model.diagnostics().error("E3066", expr.identifier().pos(), "Primitive type '" + prim.displayName() + "' has no static member named '" + expr.identifier().lexeme() + "'.");
        return ErrorType.INSTANCE;
    }

    private PrimitiveStaticMember resolvePrimitiveStaticMember(PrimitiveType prim, String name) {
        if ("BITS".equals(name)) {
            return new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.BITS, name, PrimitiveType.INT);
        }
        if ("BYTES".equals(name)) {
            return new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.BYTES, name, PrimitiveType.ULONG);
        }
        if (prim.isInteger()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                case "parse" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(prim, List.of(StringSemanticType.INSTANCE))
                );
                default -> null;
            };
        }
        if (prim.isFloating()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                case "MIN_NORMAL" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_NORMAL, name, prim);
                case "NAN" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.NAN, name, prim);
                case "POS_INF" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.POS_INF, name, prim);
                case "NEG_INF" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.NEG_INF, name, prim);
                case "isNaN" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_NAN, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "isInfinite" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_INFINITE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "isFinite" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.IS_FINITE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(prim))
                );
                case "parse" -> new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(prim, List.of(StringSemanticType.INSTANCE))
                );
                default -> null;
            };
        }
        if (prim.isChar()) {
            return switch (name) {
                case "MIN_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MIN_VALUE, name, prim);
                case "MAX_VALUE" -> new PrimitiveStaticMember(prim, PrimitiveStaticMember.Kind.MAX_VALUE, name, prim);
                default -> null;
            };
        }
        if (prim.isBoolean()) {
            if ("parse".equals(name)) {
                return new PrimitiveStaticMember(
                        prim, PrimitiveStaticMember.Kind.PARSE, name,
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(StringSemanticType.INSTANCE))
                );
            }
        }
        return null;
    }

    SemanticType resolvePrimitiveStaticMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            PrimitiveStaticMember psm,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        if (psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_BYTES) {
            return resolveStringFromBytesCall(call, rawArgs, context);
        }
        if (psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_C_STRING) {
            return resolveStringFromCStringCall(call, rawArgs, context);
        }
        FunctionSemanticType sig = (FunctionSemanticType) psm.type();
        List<SemanticType> expectedParams = sig.parameterTypes();
        if (rawArgs.size() != expectedParams.size()) {
            model.diagnostics().error(
                    "E3075",
                    call.pos(),
                    "Static method '" + psm.owner().displayName() + "." + psm.name() + "' expects "
                            + expectedParams.size() + " argument(s), got " + rawArgs.size() + "."
            );
            sa.callPass.visitArguments(rawArgs, context);
            return sig.returnType();
        }
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression argExpr = rawArgs.get(i);
            SemanticType expected = expectedParams.get(i);
            SemanticType argType = sa.visitExpression(argExpr, context.withoutCalleeAndExpectedType().withExpectedType(expected));
            if (!argType.isError()) {
                IntLiteralRange intLit = sa.extractIntLiteralRange(argExpr);
                FloatLiteralGroup floatLit = sa.extractFloatLiteral(argExpr);
                if (!TypeCompatibility.isAssignable(expected, argType, intLit, floatLit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName() + "' to parameter of type '" + expected.displayName() + "'."
                    );
                } else {
                    sa.adaptFloatLiteralIfUntyped(argExpr, expected);
                }
            }
        }
        return sig.returnType();
    }

    private SemanticType resolveStringFromBytesCall(
            CallExpression call,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        if (rawArgs.size() == 1) {
            Expression argExpr = rawArgs.getFirst();
            SemanticType argType = sa.visitExpression(argExpr, context.withoutCalleeAndExpectedType());
            if (!argType.isError()) {
                SemanticType unwrapped = QualifiedSemanticType.unwrap(argType);
                boolean ok = false;
                if (unwrapped instanceof SliceSemanticType(SemanticType elem)) {
                    SemanticType uElem = QualifiedSemanticType.unwrap(elem);
                    ok = (uElem == PrimitiveType.UBYTE || uElem == PrimitiveType.BYTE);
                } else if (unwrapped instanceof SliceViewSemanticType(SemanticType elem)) {
                    SemanticType uElem = QualifiedSemanticType.unwrap(elem);
                    ok = (uElem == PrimitiveType.UBYTE || uElem == PrimitiveType.BYTE);
                }
                if (!ok) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName()
                                    + "' to 'string.fromBytes(...)'; expected 'ubyte[]', 'Slice<ubyte>', 'byte[]', or 'Slice<byte>'."
                    );
                }
            }
            return StringSemanticType.INSTANCE;
        }
        if (rawArgs.size() == 2) {
            Expression ptrExpr = rawArgs.get(0);
            Expression lenExpr = rawArgs.get(1);
            SemanticType ptrType = sa.visitExpression(ptrExpr, context.withoutCalleeAndExpectedType());
            SemanticType lenType = sa.visitExpression(
                    lenExpr, context.withoutCalleeAndExpectedType().withExpectedType(PrimitiveType.ULONG)
            );
            if (!ptrType.isError()) {
                SemanticType uPtr = QualifiedSemanticType.unwrap(ptrType);
                boolean okPtr = (uPtr == NullType.INSTANCE);
                if (uPtr instanceof PointerSemanticType(SemanticType pointee)) {
                    SemanticType uPointee = QualifiedSemanticType.unwrap(pointee);
                    okPtr = (uPointee == PrimitiveType.BYTE || uPointee == PrimitiveType.UBYTE);
                }
                if (!okPtr) {
                    model.diagnostics().error(
                            "E3076",
                            ptrExpr.pos(),
                            "Cannot pass '" + ptrType.displayName()
                                    + "' to 'string.fromBytes(ptr, length)'; expected 'const byte*' or 'const ubyte*'."
                    );
                }
            }
            if (!lenType.isError()) {
                IntLiteralRange intLit = sa.extractIntLiteralRange(lenExpr);
                FloatLiteralGroup floatLit = sa.extractFloatLiteral(lenExpr);
                if (!TypeCompatibility.isAssignable(PrimitiveType.ULONG, lenType, intLit, floatLit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            lenExpr.pos(),
                            "Cannot pass '" + lenType.displayName() + "' to parameter of type 'ulong'."
                    );
                }
            }
            return StringSemanticType.INSTANCE;
        }
        model.diagnostics().error(
                "E3075",
                call.pos(),
                "Static method 'string.fromBytes' expects 1 or 2 argument(s), got " + rawArgs.size() + "."
        );
        sa.callPass.visitArguments(rawArgs, context);
        return StringSemanticType.INSTANCE;
    }

    private SemanticType resolveStringFromCStringCall(
            CallExpression call,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        if (rawArgs.size() != 1) {
            model.diagnostics().error(
                    "E3075",
                    call.pos(),
                    "Static method 'string.fromCString' expects 1 argument(s), got " + rawArgs.size() + "."
            );
            sa.callPass.visitArguments(rawArgs, context);
            return StringSemanticType.INSTANCE;
        }
        Expression argExpr = rawArgs.getFirst();
        SemanticType argType = sa.visitExpression(argExpr, context.withoutCalleeAndExpectedType());
        if (!argType.isError()) {
            SemanticType uArg = QualifiedSemanticType.unwrap(argType);
            boolean ok = (uArg == NullType.INSTANCE);
            if (uArg instanceof PointerSemanticType(SemanticType pointee)) {
                SemanticType uPointee = QualifiedSemanticType.unwrap(pointee);
                ok = (uPointee == PrimitiveType.BYTE || uPointee == PrimitiveType.UBYTE);
            }
            if (!ok) {
                model.diagnostics().error(
                        "E3076",
                        argExpr.pos(),
                        "Cannot pass '" + argType.displayName()
                                + "' to 'string.fromCString(cstr)'; expected 'const byte*' or 'const ubyte*'."
                );
            }
        }
        return StringSemanticType.INSTANCE;
    }

    private SemanticType resolveStaticTypeMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression typeId,
            TypeSymbol typeSym,
            AnalysisContext context
    ) {
        CompositeSemanticType owner = typeSym.type();
        if (typeId != null) {
            model.recordSymbol(typeId, typeSym);
            model.recordExpressionType(typeId, owner);
        }

        if (owner.isAnnotation()) {
            model.diagnostics().error(
                    "E1009",
                    expr.identifier().pos(),
                    "Annotation type '" + owner.name() + "' cannot be accessed as a value."
            );
            return ErrorType.INSTANCE;
        }

        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on type '" + owner.name() + "'."
            );
            return ErrorType.INSTANCE;
        }

        String memberName = expr.identifier().lexeme();
        if (owner.isEnum()) {
            Optional<CompositeSemanticType.EnumVariantInfo> variantOpt = owner.resolveEnumVariant(memberName);
            if (variantOpt.isPresent()) {
                sa.checkDeprecated(variantOpt.get(), "Enum variant", owner.name() + "." + memberName, expr.identifier().pos());
                ResolvedMember member = new ResolvedMember(
                        MemberKind.ENUM_VARIANT, memberName, owner, false, true, false
                );
                model.recordMember(expr, member);
                model.recordResolvedEnumVariant(expr, variantOpt.get());
                return owner;
            }
        }
        Optional<TypeSymbol> nestedTypeOpt = model.resolveNestedTypeInHierarchy(owner, memberName);
        if (nestedTypeOpt.isPresent()) {
            TypeSymbol nestedSym = nestedTypeOpt.get();
            CompositeSemanticType nested = nestedSym.type();
            CompositeSemanticType declOwner = model.getEnclosingType(nested).orElse(owner);
            if (!sa.isMemberAccessible(nested.modifiers(), declOwner, owner, false, context)) {
                sa.reportInaccessibleMember(expr.identifier().pos(), "Nested type", memberName, declOwner);
                return ErrorType.INSTANCE;
            }
            sa.checkDeprecated(nested, "Type", nested.displayName(), expr.identifier().pos());
            model.recordSymbol(expr, nestedSym);
            model.recordMember(expr, new ResolvedMember(
                    MemberKind.MODULE_TYPE, memberName, nested, false, true, false
            ));
            return nested;
        }
        Optional<GenericTypeTemplate> nestedGenOpt = model.resolveNestedGenericTypeInHierarchy(owner, memberName);
        if (nestedGenOpt.isPresent()) {
            model.recordMember(expr, new ResolvedMember(
                    MemberKind.MODULE_TYPE, memberName, ErrorType.INSTANCE, false, true, false
            ));
            return ErrorType.INSTANCE;
        }
        Optional<FieldSymbol> fieldOpt = owner.resolveFieldInHierarchy(memberName);
        if (fieldOpt.isPresent()) {
            FieldSymbol field = fieldOpt.get();
            if (!field.isStatic()) {
                model.diagnostics().error(
                        "E3083",
                        expr.identifier().pos(),
                        "Cannot access instance field '" + memberName + "' on type '" + owner.name() + "'."
                );
                return ErrorType.INSTANCE;
            }
            if (!sa.isMemberAccessible(field.modifiers(), field.owner(), owner, false, context)) {
                sa.reportInaccessibleMember(expr.identifier().pos(), "Field", memberName, field.owner());
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_FIELD, memberName, field.type(), false, field.isConst(), false
            );
            model.recordMember(expr, member);
            model.recordResolvedField(expr, field);
            return field.type();
        }

        Optional<CompositeSemanticType.PropertyInfo> staticPropOpt = owner.resolvePropertyInHierarchy(memberName);
        if (staticPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = staticPropOpt.get();
            if (!prop.isStatic()) {
                boolean hasStaticMethodOverload = context.isExpectingCallee()
                        && (!owner.resolveStaticMethodsInHierarchy(memberName).isEmpty()
                        || !owner.resolveGenericStaticMethodsInHierarchy(memberName).isEmpty());
                if (!hasStaticMethodOverload) {
                    model.diagnostics().error(
                            "E3083",
                            expr.identifier().pos(),
                            "Cannot access instance property '" + memberName + "' on type '" + owner.name() + "'."
                    );
                    return ErrorType.INSTANCE;
                }
                staticPropOpt = Optional.empty();
            }
        }
        if (staticPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = staticPropOpt.get();
            if (!sa.validatePropertyAccess(prop, owner, false, expr.identifier().pos(), context, expr, false)) {
                return ErrorType.INSTANCE;
            }
            ResolvedMember member = new ResolvedMember(
                    MemberKind.PROPERTY, memberName, prop.type(), false, !prop.hasSetter(), false
            );
            model.recordMember(expr, member);
            model.recordResolvedProperty(expr, prop);
            return prop.type();
        }

        List<FunctionSymbol> staticMethods = owner.resolveStaticMethodsInHierarchy(memberName);
        List<GenericFunctionTemplate> genericStaticMethods = owner.resolveGenericStaticMethodsInHierarchy(memberName);
        if (!staticMethods.isEmpty() || !genericStaticMethods.isEmpty()) {
            if (!context.isExpectingCallee()) {
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Static method '" + memberName + "' must be called with '()'."
                );
                return ErrorType.INSTANCE;
            }
            SemanticType placeholderSig = !staticMethods.isEmpty()
                    ? staticMethods.getFirst().signature()
                    : new FunctionSemanticType(ErrorType.INSTANCE, List.of());
            ResolvedMember member = new ResolvedMember(
                    MemberKind.STATIC_METHOD, memberName, placeholderSig, true, true, false
            );
            model.recordMember(expr, member);
            return member.type();
        }

        if (!owner.resolveInstanceMethodsInHierarchy(memberName).isEmpty()
                || !owner.resolveGenericInstanceMethodsInHierarchy(memberName).isEmpty()) {
            model.diagnostics().error(
                    "E3083",
                    expr.identifier().pos(),
                    "Cannot call instance method '" + memberName + "' on type '" + owner.name() + "'."
            );
            return ErrorType.INSTANCE;
        }

        model.diagnostics().error(
                "E3066",
                expr.identifier().pos(),
                "Type '" + owner.name() + "' has no static member named '" + memberName + "'."
        );
        return ErrorType.INSTANCE;
    }

    static SemanticType safeWrapType(SemanticType type) {
        if (type == null || type.isError() || type.isVoid() || type.isNullable()) {
            return type;
        }
        return new OptionalSemanticType(QualifiedSemanticType.unwrap(type));
    }

    ResolvedMember resolveBuiltInMember(SemanticType baseType, String memberName, boolean autoDeref) {
        ResolvedMember specific = null;

        if (baseType instanceof RectangularArraySemanticType(SemanticType elementType, int _)) {
            specific = switch (memberName) {
                case "buffer" -> new ResolvedMember(
                        MemberKind.SLICE_BUFFER, "buffer", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "rank" -> new ResolvedMember(
                        MemberKind.RECT_RANK, "rank", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "size" -> new ResolvedMember(
                        MemberKind.SLICE_SIZE, "size",
                        new FunctionSemanticType(PrimitiveType.ULONG, List.of()), true, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT, "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()), true, true, autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT, "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()), true, true, autoDeref
                );
                case "dim" -> new ResolvedMember(
                        MemberKind.RECT_DIM, "dim",
                        new FunctionSemanticType(PrimitiveType.ULONG, List.of(PrimitiveType.ULONG)), true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.SLICE_CLONE, "clone",
                        new FunctionSemanticType(baseType, List.of()), true, true, autoDeref
                );
                case "toArray" -> new ResolvedMember(
                        MemberKind.SLICE_TO_ARRAY, "toArray",
                        new FunctionSemanticType(new SliceSemanticType(elementType), List.of()), true, true, autoDeref
                );
                default -> null;
            };
        } else if (baseType instanceof SliceSemanticType(SemanticType elementType)) {
            specific = switch (memberName) {
                case "buffer" -> new ResolvedMember(
                        MemberKind.SLICE_BUFFER, "buffer", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "size" -> new ResolvedMember(
                        MemberKind.SLICE_SIZE, "size",
                        new FunctionSemanticType(PrimitiveType.ULONG, List.of()), true, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT, "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()), true, true, autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT, "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()), true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.SLICE_CLONE, "clone",
                        new FunctionSemanticType(baseType, List.of()), true, true, autoDeref
                );
                case "toArray" -> new ResolvedMember(
                        MemberKind.SLICE_TO_ARRAY, "toArray",
                        new FunctionSemanticType(new SliceSemanticType(elementType), List.of()), true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.SLICE_GET, "get",
                        new FunctionSemanticType(elementType, List.of(PrimitiveType.ULONG)), true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.SLICE_SET, "set",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(PrimitiveType.ULONG, elementType)), true, true, autoDeref
                );
                case "slice" -> new ResolvedMember(
                        MemberKind.SLICE_SLICE, "slice",
                        new FunctionSemanticType(new SliceViewSemanticType(elementType), List.of(PrimitiveType.ULONG, PrimitiveType.ULONG)),
                        true, true, autoDeref
                );
                default -> null;
            };
        } else if (baseType instanceof SliceViewSemanticType(SemanticType elementType)) {
            specific = switch (memberName) {
                case "buffer" -> new ResolvedMember(
                        MemberKind.SLICE_BUFFER, "buffer", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "size" -> new ResolvedMember(
                        MemberKind.SLICE_SIZE, "size",
                        new FunctionSemanticType(PrimitiveType.ULONG, List.of()), true, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT, "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()), true, true, autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT, "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()), true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.SLICE_CLONE, "clone",
                        new FunctionSemanticType(baseType, List.of()), true, true, autoDeref
                );
                case "toArray" -> new ResolvedMember(
                        MemberKind.SLICE_TO_ARRAY, "toArray",
                        new FunctionSemanticType(new SliceSemanticType(elementType), List.of()), true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.SLICE_GET, "get",
                        new FunctionSemanticType(elementType, List.of(PrimitiveType.ULONG)), true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.SLICE_SET, "set",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(PrimitiveType.ULONG, elementType)), true, true, autoDeref
                );
                case "slice" -> new ResolvedMember(
                        MemberKind.SLICE_SLICE, "slice",
                        new FunctionSemanticType(baseType, List.of(PrimitiveType.ULONG, PrimitiveType.ULONG)),
                        true, true, autoDeref
                );
                default -> null;
            };
        } else if (baseType instanceof FixedArraySemanticType(SemanticType elementType, long _)) {
            specific = switch (memberName) {
                case "buffer" -> new ResolvedMember(
                        MemberKind.SLICE_BUFFER, "buffer", new PointerSemanticType(elementType), false, true, autoDeref
                );
                case "length" -> new ResolvedMember(
                        MemberKind.SLICE_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "size" -> new ResolvedMember(
                        MemberKind.SLICE_SIZE, "size",
                        new FunctionSemanticType(PrimitiveType.ULONG, List.of()), true, true, autoDeref
                );
                case "intLength" -> new ResolvedMember(
                        MemberKind.LENGTH_INT, "intLength",
                        new FunctionSemanticType(PrimitiveType.INT, List.of()), true, true, autoDeref
                );
                case "uintLength" -> new ResolvedMember(
                        MemberKind.LENGTH_UINT, "uintLength",
                        new FunctionSemanticType(PrimitiveType.UINT, List.of()), true, true, autoDeref
                );
                case "clone" -> new ResolvedMember(
                        MemberKind.SLICE_CLONE, "clone",
                        new FunctionSemanticType(baseType, List.of()), true, true, autoDeref
                );
                case "toArray" -> new ResolvedMember(
                        MemberKind.SLICE_TO_ARRAY, "toArray",
                        new FunctionSemanticType(new SliceSemanticType(elementType), List.of()), true, true, autoDeref
                );
                case "get" -> new ResolvedMember(
                        MemberKind.SLICE_GET, "get",
                        new FunctionSemanticType(elementType, List.of(PrimitiveType.ULONG)), true, true, autoDeref
                );
                case "set" -> new ResolvedMember(
                        MemberKind.SLICE_SET, "set",
                        new FunctionSemanticType(PrimitiveType.VOID, List.of(PrimitiveType.ULONG, elementType)), true, true, autoDeref
                );
                case "slice" -> new ResolvedMember(
                        MemberKind.SLICE_SLICE, "slice",
                        new FunctionSemanticType(new SliceViewSemanticType(elementType), List.of(PrimitiveType.ULONG, PrimitiveType.ULONG)),
                        true, true, autoDeref
                );
                default -> null;
            };
        } else if (baseType == StringSemanticType.INSTANCE) {
            specific = switch (memberName) {
                case "length" -> new ResolvedMember(
                        MemberKind.STRING_LENGTH, "length", PrimitiveType.ULONG, false, true, autoDeref
                );
                case "buffer" -> new ResolvedMember(
                        MemberKind.STRING_BUFFER,
                        "buffer",
                        new PointerSemanticType(new QualifiedSemanticType(PrimitiveType.UBYTE, true, false)),
                        false,
                        true,
                        autoDeref
                );
                default -> null;
            };
        }

        if (specific == null && baseType == TypeSemanticType.INSTANCE) {
            specific = switch (memberName) {
                case "name" -> new ResolvedMember(
                        MemberKind.TYPE_NAME,
                        "name",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "superType" -> new ResolvedMember(
                        MemberKind.TYPE_SUPER_TYPE,
                        "superType",
                        new FunctionSemanticType(TypeSemanticType.INSTANCE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "isSubtypeOf" -> new ResolvedMember(
                        MemberKind.TYPE_IS_SUBTYPE_OF,
                        "isSubtypeOf",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(TypeSemanticType.INSTANCE)),
                        true,
                        true,
                        autoDeref
                );
                default -> null;
            };
        }

        if (specific != null) {
            return specific;
        }

        if (!baseType.isVoid() && baseType != NullType.INSTANCE && !baseType.isError()) {
            return switch (memberName) {
                case "equals" -> new ResolvedMember(
                        MemberKind.BUILTIN_EQUALS,
                        "equals",
                        new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(baseType)),
                        true,
                        true,
                        autoDeref
                );
                case "hashCode" -> new ResolvedMember(
                        MemberKind.BUILTIN_HASH_CODE,
                        "hashCode",
                        new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "toString" -> new ResolvedMember(
                        MemberKind.BUILTIN_TO_STRING,
                        "toString",
                        new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                        true,
                        true,
                        autoDeref
                );
                case "compareTo" -> BuiltinTypes.isBuiltInComparable(baseType)
                        ? new ResolvedMember(
                                MemberKind.BUILTIN_COMPARE_TO,
                                "compareTo",
                                new FunctionSemanticType(PrimitiveType.INT, List.of(baseType)),
                                true,
                                true,
                                autoDeref
                        )
                        : null;
                default -> null;
            };
        }
        return null;
    }

    private SemanticType resolveModuleMemberAccess(
            MemberAccessExpression expr,
            IdentifierExpression modId,
            SemanticModel targetModel,
            AnalysisContext context
    ) {
        model.recordExpressionType(modId, ErrorType.INSTANCE);

        if (expr.safe()) {
            model.diagnostics().error(
                    "E3065",
                    expr.identifier().pos(),
                    "Safe member access '?.' cannot be used on module '" + modId.token().lexeme() + "'."
            );
            return ErrorType.INSTANCE;
        }

        String memberName = expr.identifier().lexeme();
        ModuleId ownerMod = targetModel.moduleId();
        ModuleId consumerMod = model.moduleId();
        boolean sawInaccessible = false;

        Optional<SemanticModel.ExportedVariable> varOpt = targetModel.resolveExportedVariable(memberName);
        if (varOpt.isPresent()) {
            SemanticModel.ExportedVariable ev = varOpt.get();
            if (ImportBinder.isVisibleTo(ev.symbol(), ev.ownerModule(), consumerMod)) {
                model.registerExternalSymbol(ev.symbol(), ev.ownerModule());
                model.recordSymbol(expr, ev.symbol());
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_VARIABLE, memberName, ev.symbol().type(), false, ev.symbol().isConst(), false
                ));
                return ev.symbol().type();
            }
            sawInaccessible = true;
        }

        List<SemanticModel.ExportedFunction> allFuncs = targetModel.resolveExportedFunctions(memberName);
        if (!allFuncs.isEmpty()) {
            List<SemanticModel.ExportedFunction> visibleEntries = allFuncs.stream()
                    .filter(ef -> ImportBinder.isVisibleTo(ef.symbol(), ef.ownerModule(), consumerMod))
                    .toList();
            if (!visibleEntries.isEmpty()) {
                List<FunctionSymbol> visible = new ArrayList<>(visibleEntries.size());
                for (SemanticModel.ExportedFunction ef : visibleEntries) {
                    model.registerExternalSymbol(ef.symbol(), ef.ownerModule());
                    visible.add(ef.symbol());
                }
                if (context.isExpectingCallee()) {
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, visible.getFirst().signature(), true, true, false
                    ));
                    return visible.getFirst().signature();
                }
                FunctionSymbol selected = sa.callPass.selectFunctionValue(visible, context.expectedType(), expr.identifier().pos(), memberName);
                if (selected != null) {
                    model.recordSymbol(expr, selected);
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, selected.signature(), true, true, false
                    ));
                    return selected.signature();
                }
                return ErrorType.INSTANCE;
            }
            sawInaccessible = true;
        }

        Optional<SemanticModel.ExportedType> typeOpt = targetModel.resolveExportedType(memberName);
        if (typeOpt.isPresent()) {
            SemanticModel.ExportedType et = typeOpt.get();
            ModuleId trueOwner = et.symbol().type().ownerModule();
            if (ImportBinder.isVisibleTo(et.symbol(), trueOwner, consumerMod)) {
                model.registerExternalSymbol(et.symbol(), trueOwner);
                model.importTypeMetadata(et.symbol().type(), et.sourceModel());
                model.recordSymbol(expr, et.symbol());
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_TYPE, memberName, et.symbol().type(), false, true, false
                ));
                return et.symbol().type();
            }
            sawInaccessible = true;
        }

        List<GenericFunctionTemplate> genFuncs = targetModel.resolveExportedGenericFunctions(memberName);
        if (!genFuncs.isEmpty()) {
            List<GenericFunctionTemplate> visibleGen = genFuncs.stream()
                    .filter(g -> g.isVisibleTo(consumerMod))
                    .toList();
            if (!visibleGen.isEmpty()) {
                if (context.isExpectingCallee()) {
                    model.recordMember(expr, new ResolvedMember(
                            MemberKind.MODULE_FUNCTION, memberName, new FunctionSemanticType(ErrorType.INSTANCE, List.of()), true, true, false
                    ));
                    return ErrorType.INSTANCE;
                }
                model.diagnostics().error(
                        "E3067",
                        expr.identifier().pos(),
                        "Generic function '" + memberName + "' cannot be used as a raw function pointer without calling it."
                );
                return ErrorType.INSTANCE;
            }
            sawInaccessible = true;
        }

        Optional<GenericTypeTemplate> genTypeOpt = targetModel.resolveExportedGenericType(memberName);
        if (genTypeOpt.isPresent()) {
            if (genTypeOpt.get().isVisibleTo(consumerMod)) {
                model.recordMember(expr, new ResolvedMember(
                        MemberKind.MODULE_TYPE, memberName, ErrorType.INSTANCE, false, true, false
                ));
                return ErrorType.INSTANCE;
            }
            sawInaccessible = true;
        }

        if (sawInaccessible) {
            model.diagnostics().error(
                    "E2103",
                    expr.identifier().pos(),
                    "Symbol '" + memberName + "' in module '" + ownerMod.qualifiedName()
                            + "' is not accessible from '" + consumerMod.qualifiedName() + "'."
            );
        } else {
            model.diagnostics().error(
                    "E3066",
                    expr.identifier().pos(),
                    "Module '" + ownerMod.qualifiedName() + "' has no member named '" + memberName + "'."
            );
        }
        return ErrorType.INSTANCE;
    }

    SemanticType resolveModuleFunctionCall(
            CallExpression call,
            MemberAccessExpression mem,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        IdentifierExpression modId = (IdentifierExpression) mem.object();
        SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
        String fnName = mem.identifier().lexeme();
        List<FunctionSymbol> visible = targetModel.resolveExportedFunctions(fnName).stream()
                .filter(ef -> ImportBinder.isVisibleTo(ef.symbol(), ef.ownerModule(), model.moduleId()))
                .map(SemanticModel.ExportedFunction::symbol)
                .toList();
        List<GenericFunctionTemplate> visibleGen = targetModel.resolveExportedGenericFunctions(fnName).stream()
                .filter(g -> g.isVisibleTo(model.moduleId()))
                .toList();

        if (call.hasExplicitTypeArguments()) {
            if (call.diamond()) {
                sa.callPass.visitArguments(rawArgs, context);
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on function call '" + fnName + "'.");
                return ErrorType.INSTANCE;
            }
            if (visibleGen.isEmpty()) {
                sa.callPass.visitArguments(rawArgs, context);
                model.diagnostics().error("E1010", mem.identifier().pos(), "Function '" + modId.token().lexeme() + "." + fnName + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = sa.callPass.resolveExplicitTypeArguments(call, context);
            List<OverloadResolver.CallArgument> genCallArgs = sa.callPass.evalCallArgumentsForGenericCandidates(
                    rawArgs, visibleGen, explicitTypeArgs, context
            );
            return sa.callPass.resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, explicitTypeArgs, genCallArgs, context);
        }

        List<OverloadResolver.CallArgument> callArgs = visible.isEmpty() && !visibleGen.isEmpty()
                ? sa.callPass.evalCallArgumentsForGenericCandidates(rawArgs, visibleGen, List.of(), context)
                : sa.callPass.evalCallArgumentsWithCandidates(rawArgs, visible, context);

        if (false) {
            if (call.diamond()) {
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on function call '" + fnName + "'.");
                return ErrorType.INSTANCE;
            }
            if (visibleGen.isEmpty()) {
                model.diagnostics().error("E1010", mem.identifier().pos(), "Function '" + modId.token().lexeme() + "." + fnName + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = sa.callPass.resolveExplicitTypeArguments(call, context);
            return sa.callPass.resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, explicitTypeArgs, callArgs, context);
        }

        if (visible.isEmpty() && !visibleGen.isEmpty()) {
            return sa.callPass.resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, List.of(), callArgs, context);
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(visible, callArgs);
        if (result instanceof OverloadResolver.NoMatch && !visibleGen.isEmpty()) {
            return sa.callPass.resolveGenericFunctionCallWithArgs(call, null, mem, visibleGen, List.of(), callArgs, context);
        }
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                if (context.isUnsafeContext()) {
                    target = targetModel.findLocalOrReExportedUnsafeVariant(target).orElse(target);
                }
                model.registerExternalSymbol(target, targetModel.getOwnerModule(target));
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                sa.excPass.checkUnhandledThrownExceptions(target, mem.identifier().pos());
                sa.adaptCallFloatArguments(rawArgs, target.signature());
                sa.adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    sa.callPass.recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to '" + modId.token().lexeme() + "." + fnName + "' matching: "
                                + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        mem.identifier().pos(),
                        "No matching overload for '" + modId.token().lexeme() + "." + fnName + "("
                                + sa.formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    Optional<TypeSymbol> resolveTypeSymbol(String name, Position pos, AnalysisContext context) {
        for (CompositeSemanticType cur = context.currentType(); cur != null; cur = model.getEnclosingType(cur).orElse(null)) {
            Optional<TypeSymbol> nested = model.resolveNestedTypeInHierarchy(cur, name);
            if (nested.isPresent()) {
                return nested;
            }
        }
        // 1. Check current module / enclosing local scopes first (before implicit `core` prelude)
        for (Scope s = context.scope(); s != null; s = s.parent()) {
            Optional<TypeSymbol> local = s.resolveLocalType(name);
            if (local.isPresent()) {
                return local;
            }
            if (s == model.moduleScope()) {
                break;
            }
        }
        // 2. Explicitly imported types take precedence over implicit `core` prelude builtins (matching TypeResolver)
        List<TypeSymbol> imported = model.resolveImportedTypes(name);
        if (imported.size() == 1) {
            return Optional.of(imported.getFirst());
        }
        if (imported.size() > 1) {
            reportAmbiguousImport(pos, name, imported);
            return Optional.empty();
        }
        // 3. Fallback to implicit `core` prelude scope (parent of moduleScope)
        return context.scope().resolveType(name);
    }

    boolean spansMultipleModules(List<? extends Symbol> symbols) {
        if (symbols.size() <= 1) {
            return false;
        }
        ModuleId first = model.getOwnerModule(symbols.getFirst());
        for (int i = 1; i < symbols.size(); i++) {
            if (!model.getOwnerModule(symbols.get(i)).equals(first)) {
                return true;
            }
        }
        return false;
    }

    void reportAmbiguousImport(Position pos, String name, List<? extends Symbol> candidates) {
        List<String> modules = candidates.stream()
                .map(s -> model.getOwnerModule(s).qualifiedName())
                .distinct()
                .toList();
        model.diagnostics().error(
                "E3077",
                pos,
                "Ambiguous reference to '" + name + "' imported from modules "
                        + String.join(", ", modules) + "; qualify with module name or alias."
        );
    }
}