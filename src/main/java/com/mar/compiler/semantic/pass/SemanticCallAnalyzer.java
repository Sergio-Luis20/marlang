package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.*;
import java.util.stream.Stream;

/**
 * Analyzes function/method/constructor calls, pipeline expressions, variadic metadata, and generic call/template instantiation.
 */
final class SemanticCallAnalyzer {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    SemanticCallAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    SemanticType analyzeCall(CallExpression call, AnalysisContext context) {
        Expression callee = call.callee();
        List<Expression> rawArgs = call.arguments();

        if (callee instanceof SuperExpression superExpr) {
            model.diagnostics().error(
                    "E3082",
                    superExpr.pos(),
                    "'super(...)' constructor call must be a top-level statement of a class constructor."
            );
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        if (callee instanceof ThisExpression thisExpr) {
            model.diagnostics().error(
                    "E3082",
                    thisExpr.pos(),
                    "'this(...)' constructor call must be a top-level statement of a constructor."
            );
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        if (callee instanceof IdentifierExpression idExpr) {
            String name = idExpr.token().lexeme();

            // 0. Chamada com argumentos de tipo explícitos ou diamond: foo<int>(x), Pair<int, string>(1, "a"), Pair<>(1, "a").
            if (call.hasExplicitTypeArguments()) {
                return resolveExplicitGenericIdentifierCall(call, idExpr, rawArgs, context);
            }

            // 1. Variável local ou parâmetro (ponteiro de função).
            Optional<VariableSymbol> localVar = sa.resolveNonModuleVariable(context.scope(), name);
            if (localVar.isPresent()) {
                VariableSymbol sym = localVar.get();
                if (context.lambdaFrame() != null) {
                    context.lambdaFrame().recordCaptureIfExternal(sym, context.scope());
                }
                if (context.swapFrame() != null) {
                    context.swapFrame().recordCaptureIfExternal(sym, context.scope());
                }
                if (context.deferFrame() != null) {
                    context.deferFrame().recordCaptureIfExternal(sym, context.scope());
                }
                if (context.asyncBlockFrame() != null) {
                    context.asyncBlockFrame().recordCaptureIfExternal(sym, context.scope());
                }
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 2. Membro do tipo atual ou herdado (campo funcional ou método sem 'this.').
            if (context.currentType() != null) {
                CompositeSemanticType owner = context.currentType();
                List<FunctionSymbol> memberMethods = new ArrayList<>();
                if (context.isThisAllowed()) {
                    memberMethods.addAll(owner.resolveInstanceMethodsInHierarchy(name));
                }
                memberMethods.addAll(owner.resolveStaticMethodsInHierarchy(name));

                Optional<FieldSymbol> fieldOpt = owner.resolveFieldInHierarchy(name);
                if (fieldOpt.isPresent()
                        && (fieldOpt.get().type() instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(fieldOpt.get().type()) || memberMethods.isEmpty())) {
                    FieldSymbol field = fieldOpt.get();
                    if (!field.isStatic() && !context.isThisAllowed()) {
                        model.diagnostics().error("E3083", idExpr.pos(), "Cannot access instance field '" + name + "' from a static context.");
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!sa.isMemberAccessible(field.modifiers(), field.owner(), owner, !field.isStatic(), context)) {
                        sa.reportInaccessibleMember(idExpr.pos(), "Field", name, field.owner());
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!field.isStatic() && context.lambdaFrame() != null) {
                        context.lambdaFrame().markCapturesThis();
                    }
                    if (!field.isStatic() && context.swapFrame() != null) {
                        context.swapFrame().markCapturesThis();
                    }
                    if (!field.isStatic() && context.deferFrame() != null) {
                        context.deferFrame().markCapturesThis();
                    }
                    if (!field.isStatic() && context.asyncBlockFrame() != null) {
                        context.asyncBlockFrame().markCapturesThis();
                    }
                    model.recordSymbol(idExpr, field);
                    model.recordExpressionType(idExpr, field.type());
                    return checkCallableValueCall(field.type(), rawArgs, callee.pos(), context);
                }

                Optional<CompositeSemanticType.PropertyInfo> propOpt = owner.resolvePropertyInHierarchy(name);
                if (propOpt.isPresent()
                        && (propOpt.get().type() instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(propOpt.get().type()) || memberMethods.isEmpty())) {
                    CompositeSemanticType.PropertyInfo prop = propOpt.get();
                    if (!prop.isStatic() && !context.isThisAllowed()) {
                        model.diagnostics().error("E3083", idExpr.pos(), "Cannot access instance property '" + name + "' from a static context.");
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!sa.validatePropertyAccess(prop, owner, !prop.isStatic(), idExpr.pos(), context, idExpr, true)) {
                        visitArguments(rawArgs, context);
                        return ErrorType.INSTANCE;
                    }
                    if (!prop.isStatic() && context.lambdaFrame() != null) {
                        context.lambdaFrame().markCapturesThis();
                    }
                    if (!prop.isStatic() && context.swapFrame() != null) {
                        context.swapFrame().markCapturesThis();
                    }
                    if (!prop.isStatic() && context.deferFrame() != null) {
                        context.deferFrame().markCapturesThis();
                    }
                    if (!prop.isStatic() && context.asyncBlockFrame() != null) {
                        context.asyncBlockFrame().markCapturesThis();
                    }
                    model.recordResolvedProperty(idExpr, prop);
                    model.recordExpressionType(idExpr, prop.type());
                    return checkCallableValueCall(prop.type(), rawArgs, callee.pos(), context);
                }
                List<GenericFunctionTemplate> genMemberMethods = new ArrayList<>();
                if (context.isThisAllowed()) {
                    genMemberMethods.addAll(owner.resolveGenericInstanceMethodsInHierarchy(name));
                }
                genMemberMethods.addAll(owner.resolveGenericStaticMethodsInHierarchy(name));

                if (!memberMethods.isEmpty() || !genMemberMethods.isEmpty()) {
                    List<OverloadResolver.CallArgument> callArgs = memberMethods.isEmpty()
                            ? evalCallArgumentsForGenericCandidates(rawArgs, genMemberMethods, List.of(), context)
                            : evalCallArgumentsWithCandidates(rawArgs, memberMethods, context);
                    if (!memberMethods.isEmpty()) {
                        List<FunctionSymbol> accessible = sa.filterAccessibleMethods(memberMethods, owner, context);
                        List<FunctionSymbol> pool = accessible.isEmpty() ? memberMethods : accessible;
                        OverloadResolver.ResolutionResult res = OverloadResolver.resolve(pool, callArgs);
                        if (!(res instanceof OverloadResolver.NoMatch) || genMemberMethods.isEmpty()) {
                            SemanticType ret = finishFunctionCallWithResult(call, idExpr, res, callArgs, call, context, owner);
                            if (model.getSymbol(call).orElse(null) instanceof FunctionSymbol resolvedFn) {
                                CompositeSemanticType declOwner = model.getMemberOwner(resolvedFn).orElse(owner);
                                boolean isInst = !model.isStaticMethod(resolvedFn);
                                if (isInst && context.lambdaFrame() != null) {
                                    context.lambdaFrame().markCapturesThis();
                                }
                                if (isInst && context.swapFrame() != null) {
                                    context.swapFrame().markCapturesThis();
                                }
                                if (isInst && context.deferFrame() != null) {
                                    context.deferFrame().markCapturesThis();
                                }
                                if (isInst && context.asyncBlockFrame() != null) {
                                    context.asyncBlockFrame().markCapturesThis();
                                }
                                if (!sa.isMemberAccessible(resolvedFn.modifiers(), declOwner, owner, isInst, context)) {
                                    sa.reportInaccessibleMember(idExpr.pos(), "Method", resolvedFn.name(), declOwner);
                                    return ErrorType.INSTANCE;
                                }
                            }
                            return ret;
                        }
                    }
                    SemanticType ret = resolveGenericFunctionCallWithArgs(call, idExpr, null, genMemberMethods, List.of(), callArgs, context);
                    if (model.getSymbol(call).orElse(null) instanceof FunctionSymbol resolvedFn
                            && !model.isStaticMethod(resolvedFn)) {
                        if (context.lambdaFrame() != null) {
                            context.lambdaFrame().markCapturesThis();
                        }
                        if (context.swapFrame() != null) {
                            context.swapFrame().markCapturesThis();
                        }
                        if (context.deferFrame() != null) {
                            context.deferFrame().markCapturesThis();
                        }
                        if (context.asyncBlockFrame() != null) {
                            context.asyncBlockFrame().markCapturesThis();
                        }
                    }
                    return ret;
                }
            }

            // 3. Variável global (ponteiro de função).
            SemanticModel tplDef = model.activeTemplateContext();
            Optional<VariableSymbol> globalVar = tplDef != null
                    ? tplDef.moduleScope().resolveLocalVariable(name)
                    : model.moduleScope().resolveLocalVariable(name);
            if (globalVar.isPresent()) {
                VariableSymbol sym = globalVar.get();
                if (tplDef != null) {
                    model.registerExternalSymbol(sym, tplDef.getOwnerModule(sym));
                }
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 4. Funções livres no módulo (concretas e genéricas/wildcard).
            List<FunctionSymbol> candidates = context.scope().resolveFunctions(name);
            if (tplDef != null) {
                for (FunctionSymbol c : candidates) {
                    model.registerExternalSymbol(c, tplDef.getOwnerModule(c));
                }
            }
            List<GenericFunctionTemplate> localGenFuncs = tplDef != null
                    ? tplDef.resolveLocalGenericFunctions(name)
                    : model.resolveLocalGenericFunctions(name);
            if (!candidates.isEmpty() || !localGenFuncs.isEmpty()) {
                List<OverloadResolver.CallArgument> callArgs = candidates.isEmpty()
                        ? evalCallArgumentsForGenericCandidates(rawArgs, localGenFuncs, List.of(), context)
                        : evalCallArgumentsWithCandidates(rawArgs, candidates, context);
                if (!candidates.isEmpty()) {
                    OverloadResolver.ResolutionResult res = OverloadResolver.resolve(candidates, callArgs);
                    if (!(res instanceof OverloadResolver.NoMatch) || localGenFuncs.isEmpty()) {
                        return finishFunctionCallWithResult(call, idExpr, res, callArgs, call, context, null);
                    }
                }
                return resolveGenericFunctionCallWithArgs(call, idExpr, null, localGenFuncs, List.of(), callArgs, context);
            }

            // 5. Construtor na stack (ex.: Point(1, 2) ou Point() — apenas struct/union, incluindo tipos aninhados).
            Optional<TypeSymbol> typeOpt = sa.memRes.resolveTypeSymbol(name, idExpr.pos(), context);
            if (typeOpt.isPresent()) {
                TypeSymbol typeSym = typeOpt.get();
                CompositeSemanticType composite = typeSym.type();
                model.recordSymbol(idExpr, typeSym);
                model.recordExpressionType(idExpr, composite);
                return resolveStackConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
            }

            // 6. Variável global importada (ponteiro de função).
            List<VariableSymbol> importedVars = model.resolveImportedVariables(name);
            if (!importedVars.isEmpty()) {
                if (importedVars.size() > 1) {
                    sa.memRes.reportAmbiguousImport(idExpr.pos(), name, importedVars);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                VariableSymbol sym = importedVars.getFirst();
                model.recordSymbol(idExpr, sym);
                model.recordExpressionType(idExpr, sym.type());
                return checkCallableValueCall(sym.type(), rawArgs, callee.pos(), context);
            }

            // 7. Funções importadas (explícito > módulo inteiro, concretas e genéricas/wildcard).
            List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
            List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
            if (!importedFuncs.isEmpty() || !importedGenFuncs.isEmpty()) {
                if (sa.memRes.spansMultipleModules(importedFuncs)) {
                    sa.memRes.reportAmbiguousImport(idExpr.pos(), name, importedFuncs);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                List<OverloadResolver.CallArgument> callArgs = importedFuncs.isEmpty()
                        ? evalCallArgumentsForGenericCandidates(rawArgs, importedGenFuncs, List.of(), context)
                        : evalCallArgumentsWithCandidates(rawArgs, importedFuncs, context);
                if (!importedFuncs.isEmpty()) {
                    OverloadResolver.ResolutionResult res = OverloadResolver.resolve(importedFuncs, callArgs);
                    if (!(res instanceof OverloadResolver.NoMatch) || importedGenFuncs.isEmpty()) {
                        return finishFunctionCallWithResult(call, idExpr, res, callArgs, call, context, null);
                    }
                }
                return resolveGenericFunctionCallWithArgs(call, idExpr, null, importedGenFuncs, List.of(), callArgs, context);
            }

            // 8. Construtor de tipo importado na stack.
            List<TypeSymbol> importedTypes = model.resolveImportedTypes(name);
            if (!importedTypes.isEmpty()) {
                if (importedTypes.size() > 1) {
                    sa.memRes.reportAmbiguousImport(idExpr.pos(), name, importedTypes);
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                TypeSymbol typeSym = importedTypes.getFirst();
                CompositeSemanticType composite = typeSym.type();
                model.recordSymbol(idExpr, typeSym);
                model.recordExpressionType(idExpr, composite);
                return resolveStackConstructorCall(call, composite, rawArgs, idExpr.pos(), context);
            }

            // 9. Funções genéricas do prelude (ex.: some(x)).
            List<GenericFunctionTemplate> builtinGenFuncs = model.resolveBuiltinGenericFunctions(name);
            if (!builtinGenFuncs.isEmpty()) {
                List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsForGenericCandidates(
                        rawArgs, builtinGenFuncs, List.of(), context
                );
                return resolveGenericFunctionCallWithArgs(call, idExpr, null, builtinGenFuncs, List.of(), callArgs, context);
            }

            model.diagnostics().error("E3073", idExpr.pos(), "Undefined function, variable, or type '" + name + "'.");
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        SemanticType calleeType = sa.visitExpression(callee, context.withExpectingCallee(true));
        if (callee instanceof MemberAccessExpression mem) {
            Optional<PrimitiveStaticMember> maybePrim = model.getPrimitiveStaticMember(mem);
            if (maybePrim.isPresent() && maybePrim.get().isMethod()) {
                return sa.memRes.resolvePrimitiveStaticMethodCall(call, mem, maybePrim.get(), rawArgs, context);
            }
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.MODULE_FUNCTION) {
                    return sa.memRes.resolveModuleFunctionCall(call, mem, rawArgs, context);
                }
                if (member.kind() == MemberKind.MODULE_TYPE) {
                    Optional<Symbol> symOpt = model.getSymbol(mem);
                    if (symOpt.isPresent() && symOpt.get() instanceof TypeSymbol typeSym) {
                        if (call.hasExplicitTypeArguments()) {
                            model.diagnostics().error("E1010", mem.identifier().pos(), "Type '" + typeSym.name() + "' is not generic.");
                            visitArguments(rawArgs, context);
                            return ErrorType.INSTANCE;
                        }
                        return resolveStackConstructorCall(call, typeSym.type(), rawArgs, mem.identifier().pos(), context);
                    }
                    IdentifierExpression modId = (IdentifierExpression) mem.object();
                    SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
                    Optional<GenericTypeTemplate> tplOpt = targetModel.resolveExportedGenericType(mem.identifier().lexeme());
                    if (tplOpt.isPresent()) {
                        return resolveGenericStackConstructorCall(call, mem, tplOpt.get(), rawArgs, mem.identifier().pos(), context);
                    }
                    visitArguments(rawArgs, context);
                    return ErrorType.INSTANCE;
                }
                if (member.isMethod()) {
                    if (member.kind() == MemberKind.USER_METHOD || member.kind() == MemberKind.STATIC_METHOD) {
                        return resolveUserMethodCall(call, mem, member, rawArgs, context);
                    }
                    return resolveBuiltInMethodCall(call, mem, member, rawArgs, context);
                }
            }
        }

        if (calleeType == DynamicValueType.INSTANCE) {
            sa.dummyPass.checkDynamicCalleeKnownType(callee, callee.pos());
            List<SemanticType> argTypes = new ArrayList<>(rawArgs.size());
            for (Expression arg : rawArgs) {
                argTypes.add(sa.visitExpression(arg, context.withoutCalleeAndExpectedType()));
            }
            SemanticType retType = (context.expectedType() != null
                    && !context.expectedType().isError()
                    && context.expectedType() != DynamicValueType.INSTANCE)
                    ? context.expectedType()
                    : PrimitiveType.VOID;
            model.recordDynamicDummyCall(call, new FunctionSemanticType(retType, argTypes));
            return retType;
        }

        return checkCallableValueCall(calleeType, rawArgs, callee.pos(), context);
    }

    private SemanticType resolveStackConstructorCall(
            CallExpression call,
            CompositeSemanticType composite,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context
    ) {
        if (composite.isAnnotation()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E1009", pos, "Annotation type '" + composite.name() + "' cannot be instantiated.");
            return ErrorType.INSTANCE;
        }
        if (composite.isEnum()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E3058", pos, "Enum type '" + composite.name() + "' cannot be instantiated directly.");
            return ErrorType.INSTANCE;
        }
        if (composite.isDummy()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error(
                    "E3058",
                    pos,
                    "Static dummy '" + composite.name() + "' cannot be instantiated with '()'; use a brace literal '{ ... }'."
            );
            return ErrorType.INSTANCE;
        }
        if (composite.isReferenceType()) {
            visitArguments(rawArgs, context);
            model.diagnostics().error(
                    "E3058",
                    pos,
                    "Reference type '" + composite.name() + "' cannot be allocated on the stack; use 'new "
                            + composite.name() + "(...)'."
            );
            return ErrorType.INSTANCE;
        }
        return resolveConstructorCall(call, composite, rawArgs, pos, context, false);
    }

    private SemanticType resolveUserMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        boolean isSuperCall = mem.object() instanceof SuperExpression;
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        CompositeSemanticType owner = sa.extractCompositeOwner(rawObjType);
        if (owner == null) {
            SemanticType baseObj = QualifiedSemanticType.unwrap(rawObjType);
            if (baseObj instanceof OptionalSemanticType(SemanticType inner)) {
                baseObj = QualifiedSemanticType.unwrap(inner);
            }
            if (baseObj instanceof PointerSemanticType(SemanticType p)) {
                baseObj = QualifiedSemanticType.unwrap(p);
            } else if (baseObj instanceof ManagedRefSemanticType(SemanticType t)) {
                baseObj = QualifiedSemanticType.unwrap(t);
            }
            owner = BuiltinTypes.primitiveCompanionOf(baseObj);
        }
        if (owner == null) {
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        List<FunctionSymbol> allCandidates = member.kind() == MemberKind.STATIC_METHOD
                ? owner.resolveStaticMethodsInHierarchy(member.name())
                : owner.resolveInstanceMethodsInHierarchy(member.name());
        List<GenericFunctionTemplate> genericCandidates = member.kind() == MemberKind.STATIC_METHOD
                ? owner.resolveGenericStaticMethodsInHierarchy(member.name())
                : owner.resolveGenericInstanceMethodsInHierarchy(member.name());
        CompositeSemanticType effectiveReceiver = isSuperCall ? context.currentType() : owner;
        List<FunctionSymbol> accessibleCandidates = sa.filterAccessibleMethods(allCandidates, effectiveReceiver, context);
        List<FunctionSymbol> candidates = accessibleCandidates.isEmpty() ? allCandidates : accessibleCandidates;

        if (call.hasExplicitTypeArguments()) {
            if (call.diamond()) {
                visitArguments(rawArgs, context);
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on method call '" + member.name() + "'.");
                return ErrorType.INSTANCE;
            }
            if (genericCandidates.isEmpty()) {
                visitArguments(rawArgs, context);
                model.diagnostics().error("E1010", mem.identifier().pos(), "Method '" + owner.name() + "." + member.name() + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);
            List<OverloadResolver.CallArgument> genCallArgs = evalCallArgumentsForGenericCandidates(
                    rawArgs, genericCandidates, explicitTypeArgs, context
            );
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, explicitTypeArgs, genCallArgs, context);
        }

        List<OverloadResolver.CallArgument> callArgs = candidates.isEmpty() && !genericCandidates.isEmpty()
                ? evalCallArgumentsForGenericCandidates(rawArgs, genericCandidates, List.of(), context)
                : evalCallArgumentsWithCandidates(rawArgs, candidates, context);

        if (false) {
            if (call.diamond()) {
                model.diagnostics().error("E1011", mem.identifier().pos(), "Diamond '<>' cannot be used on method call '" + member.name() + "'.");
                return ErrorType.INSTANCE;
            }
            if (genericCandidates.isEmpty()) {
                model.diagnostics().error("E1010", mem.identifier().pos(), "Method '" + owner.name() + "." + member.name() + "' is not generic.");
                return ErrorType.INSTANCE;
            }
            List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, explicitTypeArgs, callArgs, context);
        }

        if (candidates.isEmpty() && !genericCandidates.isEmpty()) {
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, List.of(), callArgs, context);
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(candidates, callArgs);
        if (result instanceof OverloadResolver.NoMatch && !genericCandidates.isEmpty()) {
            return resolveGenericMethodCall(call, mem, member, owner, effectiveReceiver, isSuperCall, genericCandidates, List.of(), callArgs, context);
        }
        if (result instanceof OverloadResolver.NoMatch && member.kind() == MemberKind.USER_METHOD) {
            ResolvedMember fallback = sa.memRes.resolveBuiltInMember(owner, member.name(), member.autoDereferenced());
            if (fallback != null && fallback.isMethod()) {
                FunctionSemanticType sig = (FunctionSemanticType) fallback.type();
                if (callArgs.size() == sig.parameterTypes().size()) {
                    boolean matches = true;
                    for (int i = 0; i < callArgs.size(); i++) {
                        if (!TypeCompatibility.isAssignable(
                                sig.parameterTypes().get(i), callArgs.get(i).type(), callArgs.get(i).intLiteralRange(), callArgs.get(i).floatLiteral(), false)) {
                            matches = false;
                            break;
                        }
                    }
                    if (matches) {
                        model.recordMember(mem, fallback);
                        if (mem.safe() && sig.returnType().isVoid()) {
                            model.diagnostics().error(
                                    "E3068",
                                    mem.identifier().pos(),
                                    "Safe navigation '?.' cannot call 'void' method '" + fallback.name() + "'."
                            );
                            return ErrorType.INSTANCE;
                        }
                        return mem.safe() ? SemanticMemberResolver.safeWrapType(sig.returnType()) : sig.returnType();
                    }
                }
            }
        }

        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                sa.checkDeprecated(target, "Method", owner.name() + "." + target.name(), mem.identifier().pos());
                boolean isInst = member.kind() != MemberKind.STATIC_METHOD;
                boolean isVirtual = isInst && !isSuperCall && (owner.isClass() || owner.isInterface())
                        && !target.modifiers().contains(TokenType.KW_PRIVATE);
                // Virtual class/interface calls dispatch through paired [safe, unsafe] vtable/itable slots in codegen;
                // non-virtual calls (static, private, super, struct/union/enum) redirect directly here.
                if (context.isUnsafeContext() && !isVirtual) {
                    target = owner.findUnsafeVariantInHierarchy(target, !isInst).orElse(target);
                }
                CompositeSemanticType declaringOwner = model.getMemberOwner(target).orElse(owner);
                if (!sa.isMemberAccessible(target.modifiers(), declaringOwner, effectiveReceiver, isInst, context)) {
                    sa.reportInaccessibleMember(mem.identifier().pos(), "Method", target.name(), declaringOwner);
                    yield ErrorType.INSTANCE;
                }
                if (isSuperCall && target.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    model.diagnostics().error(
                            "E3088",
                            mem.identifier().pos(),
                            "Cannot directly invoke abstract method '" + target.name() + "' via 'super'."
                    );
                    yield ErrorType.INSTANCE;
                }
                if (mem.safe() && target.signature().returnType().isVoid()) {
                    model.diagnostics().error(
                            "E3068",
                            mem.identifier().pos(),
                            "Safe navigation '?.' cannot call 'void' method '" + target.name() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                recordIntrinsicCallContext(call, target, context);
                sa.excPass.checkUnhandledThrownExceptions(target, mem.identifier().pos());
                sa.adaptCallFloatArguments(rawArgs, target.signature());
                if (isSuperCall) {
                    model.markSuperCall(call);
                }
                sa.adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield mem.safe() ? SemanticMemberResolver.safeWrapType(target.signature().returnType()) : target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to method '" + owner.name() + "." + member.name() + "' matching: "
                                + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        mem.identifier().pos(),
                        "No matching overload for '" + owner.name() + "." + member.name() + "("
                                + sa.formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveBuiltInMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        FunctionSemanticType sig = (FunctionSemanticType) member.type();

        if (mem.safe() && sig.returnType().isVoid()) {
            model.diagnostics().error(
                    "E3068",
                    mem.identifier().pos(),
                    "Safe navigation '?.' cannot call 'void' method '" + member.name() + "'."
            );
            visitArguments(rawArgs, context);
            return ErrorType.INSTANCE;
        }

        List<SemanticType> expectedParams = sig.parameterTypes();
        if (rawArgs.size() != expectedParams.size()) {
            model.diagnostics().error(
                    "E3075",
                    call.pos(),
                    "Method '" + member.name() + "' expects " + expectedParams.size()
                            + " argument(s), got " + rawArgs.size() + "."
            );
            visitArguments(rawArgs, context);
            return sig.returnType();
        }



        List<SemanticType> evaluatedArgTypes = new ArrayList<>(rawArgs.size());
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression argExpr = rawArgs.get(i);
            SemanticType expected = expectedParams.get(i);
            SemanticType argType = sa.visitExpression(
                    argExpr,
                    context.withoutCalleeAndExpectedType().withExpectedType(expected)
            );
            evaluatedArgTypes.add(argType);
            if (!argType.isError()) {
                IntLiteralRange lit = sa.extractIntLiteralRange(argExpr);
                FloatLiteralGroup flit = sa.extractFloatLiteral(argExpr);
                if (!TypeCompatibility.isAssignable(expected, argType, lit, flit, false)) {
                    model.diagnostics().error(
                            "E3076",
                            argExpr.pos(),
                            "Cannot pass '" + argType.displayName() + "' to parameter of type '"
                                    + expected.displayName() + "'."
                    );
                } else {
                    sa.adaptFloatLiteralIfUntyped(argExpr, expected);
                    sa.dummyPass.checkDynamicUnboxing(expected, argExpr, false, argExpr.pos());
                }
            }
        }
        if ((member.kind() == MemberKind.DUMMY_SET
                || member.kind() == MemberKind.DUMMY_FORCE_SET
                || member.kind() == MemberKind.DUMMY_SET_IF_ABSENT)
                && evaluatedArgTypes.size() >= 2) {
            model.recordDummySetValueType(call, evaluatedArgTypes.get(1));
        }
        if (context.isUnsafeContext()
                && (member.kind() == MemberKind.SLICE_GET
                || member.kind() == MemberKind.SLICE_SET
                || member.kind() == MemberKind.SLICE_SLICE)) {
            model.markUnchecked(call);
        }
        sa.dummyPass.onDummyMethodCalled(call, mem, member.kind(), rawArgs, evaluatedArgTypes, call.pos());
        return mem.safe() ? SemanticMemberResolver.safeWrapType(sig.returnType()) : sig.returnType();
    }

    SemanticType resolveConstructorCall(
            ASTNode callNode,
            CompositeSemanticType composite,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context,
            boolean isSuperConstructorCall
    ) {
        return resolveConstructorCallWithArgs(callNode, composite, evalCallArgumentsWithCandidates(rawArgs, composite.constructors(), context), pos, context, isSuperConstructorCall);
    }

    SemanticType resolveConstructorCallWithArgs(
            ASTNode callNode,
            CompositeSemanticType composite,
            List<OverloadResolver.CallArgument> callArgs,
            Position pos,
            AnalysisContext context,
            boolean isSuperConstructorCall
    ) {

        List<FunctionSymbol> ctors = composite.constructors();
        if (ctors.isEmpty()) {
            if (callArgs.isEmpty()) {
                model.recordImplicitDefaultConstructor(callNode, composite);
                return composite;
            }
            model.diagnostics().error(
                    "E3072",
                    pos,
                    "Type '" + composite.name() + "' has no constructor matching (" + sa.formatArgumentTypes(callArgs) + ")."
            );
            return ErrorType.INSTANCE;
        }

        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(ctors, callArgs);
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol ctor = resolved.function();
                sa.checkDeprecated(composite, "Type", composite.displayName(), pos);
                sa.checkDeprecated(ctor, "Constructor", composite.displayName(), pos);
                CompositeSemanticType receiverForAccess = isSuperConstructorCall ? context.currentType() : composite;
                if (!sa.isMemberAccessible(ctor.modifiers(), composite, receiverForAccess, !isSuperConstructorCall, context)) {
                    sa.reportInaccessibleMember(pos, "Constructor", composite.name(), composite);
                    yield ErrorType.INSTANCE;
                }
                model.recordResolvedConstructor(callNode, ctor);
                sa.excPass.checkUnhandledThrownExceptions(ctor, pos);
                if (callNode instanceof CallExpression callExpr) {
                    sa.adaptCallFloatArguments(callExpr.arguments(), ctor.signature());
                    if (ctor.isVariadic()) {
                        recordVariadicMetadata(callExpr, ctor, callArgs);
                    }
                } else if (callNode instanceof NewObjectExpression newObj) {
                    sa.adaptCallFloatArguments(newObj.arguments(), ctor.signature());
                }
                yield composite;
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        pos,
                        "Ambiguous constructor call for '" + composite.name() + "': "
                                + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        pos,
                        "No matching constructor for '" + composite.name() + "("
                                + sa.formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    SemanticType analyzePipeline(PipelineExpression expr, AnalysisContext context) {
        SemanticType leftType = sa.visitExpression(expr.left(), context.withoutCalleeAndExpectedType());
        OverloadResolver.CallArgument pipedArg = buildCallArgument(expr.left(), leftType);

        Expression right = expr.right();
        if (right instanceof IdentifierExpression idExpr) {
            return resolvePipelineIdentifierTarget(expr, idExpr, List.of(pipedArg), List.of(expr.left()), null, context);
        }

        if (right instanceof MemberAccessExpression memExpr) {
            return resolvePipelineMemberTarget(expr, memExpr, List.of(pipedArg), List.of(expr.left()), null, context);
        }

        if (right instanceof CallExpression rightCall) {
            List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(1 + rightCall.arguments().size());
            List<Expression> exprArgs = new ArrayList<>(1 + rightCall.arguments().size());
            callArgs.add(pipedArg);
            exprArgs.add(expr.left());
            for (Expression arg : rightCall.arguments()) {
                SemanticType argType = sa.visitExpression(arg, context.withoutCalleeAndExpectedType());
                callArgs.add(buildCallArgument(arg, argType));
                exprArgs.add(arg);
            }

            if (rightCall.callee() instanceof IdentifierExpression idExpr) {
                SemanticType ret = resolvePipelineIdentifierTarget(expr, idExpr, callArgs, exprArgs, rightCall, context);
                model.recordExpressionType(rightCall, ret);
                return ret;
            }

            if (rightCall.callee() instanceof MemberAccessExpression memExpr) {
                SemanticType ret = resolvePipelineMemberTarget(expr, memExpr, callArgs, exprArgs, rightCall, context);
                model.recordExpressionType(rightCall, ret);
                return ret;
            }

            SemanticType calleeType = sa.visitExpression(rightCall.callee(), context.withExpectingCallee(true));
            SemanticType ret = checkCallableValueWithArgs(calleeType, callArgs, rightCall.callee().pos());
            model.recordExpressionType(rightCall, ret);
            return ret;
        }

        model.diagnostics().error("E3080", right.pos(), "Right-hand side of '|>' must be a function name or function call.");
        sa.visitExpression(right, context.withoutCalleeAndExpectedType());
        return ErrorType.INSTANCE;
    }

    private SemanticType resolvePipelineIdentifierTarget(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        String name = idExpr.token().lexeme();

        // 1. Local variable / parameter
        Optional<VariableSymbol> localVar = sa.resolveNonModuleVariable(context.scope(), name);
        if (localVar.isPresent()) {
            VariableSymbol sym = localVar.get();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 2. Module global variable
        Optional<VariableSymbol> globalVar = model.moduleScope().resolveLocalVariable(name);
        if (globalVar.isPresent()) {
            VariableSymbol sym = globalVar.get();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 3. Local functions (concrete + generic)
        List<FunctionSymbol> localFuncs = context.scope().resolveFunctions(name);
        List<GenericFunctionTemplate> localGenFuncs = model.resolveLocalGenericFunctions(name);
        if (!localFuncs.isEmpty() || !localGenFuncs.isEmpty()) {
            return resolvePipelineFunctionPool(pipeExpr, idExpr, null, localFuncs, localGenFuncs, callArgs, exprArgs, rightCall, context);
        }

        // 4. Imported variables
        List<VariableSymbol> importedVars = model.resolveImportedVariables(name);
        if (!importedVars.isEmpty()) {
            if (importedVars.size() > 1) {
                sa.memRes.reportAmbiguousImport(idExpr.pos(), name, importedVars);
                return ErrorType.INSTANCE;
            }
            VariableSymbol sym = importedVars.getFirst();
            model.recordSymbol(idExpr, sym);
            model.recordExpressionType(idExpr, sym.type());
            return checkCallableValueWithArgs(sym.type(), callArgs, idExpr.pos());
        }

        // 5. Imported functions (concrete + generic)
        List<FunctionSymbol> importedFuncs = model.resolveImportedFunctions(name);
        List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
        if (!importedFuncs.isEmpty() || !importedGenFuncs.isEmpty()) {
            if (sa.memRes.spansMultipleModules(importedFuncs)) {
                sa.memRes.reportAmbiguousImport(idExpr.pos(), name, importedFuncs);
                return ErrorType.INSTANCE;
            }
            return resolvePipelineFunctionPool(pipeExpr, idExpr, null, importedFuncs, importedGenFuncs, callArgs, exprArgs, rightCall, context);
        }

        // 6. Builtin prelude generic functions (e.g. x |> some)
        List<GenericFunctionTemplate> builtinGenFuncs = model.resolveBuiltinGenericFunctions(name);
        if (!builtinGenFuncs.isEmpty()) {
            return resolvePipelineFunctionPool(pipeExpr, idExpr, null, List.of(), builtinGenFuncs, callArgs, exprArgs, rightCall, context);
        }

        model.diagnostics().error("E3073", idExpr.pos(), "Undefined function '" + name + "' in pipeline.");
        return ErrorType.INSTANCE;
    }

    private SemanticType resolvePipelineMemberTarget(
            PipelineExpression pipeExpr,
            MemberAccessExpression memExpr,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        SemanticType memType = sa.visitExpression(memExpr, context.withExpectingCallee(true));
        Optional<ResolvedMember> maybeMember = model.getResolvedMember(memExpr);
        if (maybeMember.isPresent() && maybeMember.get().kind() == MemberKind.MODULE_FUNCTION) {
            IdentifierExpression modId = (IdentifierExpression) memExpr.object();
            SemanticModel targetModel = model.getImportedModuleAlias(modId.token().lexeme()).orElseThrow();
            String fnName = memExpr.identifier().lexeme();
            List<FunctionSymbol> visible = targetModel.resolveExportedFunctions(fnName).stream()
                    .filter(ef -> ImportBinder.isVisibleTo(ef.symbol(), ef.ownerModule(), model.moduleId()))
                    .map(SemanticModel.ExportedFunction::symbol)
                    .toList();
            List<GenericFunctionTemplate> visibleGen = targetModel.resolveExportedGenericFunctions(fnName).stream()
                    .filter(g -> g.isVisibleTo(model.moduleId()))
                    .toList();
            SemanticType ret = resolvePipelineFunctionPool(pipeExpr, null, memExpr, visible, visibleGen, callArgs, exprArgs, rightCall, context);
            if (model.getSymbol(pipeExpr).orElse(null) instanceof FunctionSymbol target) {
                model.registerExternalSymbol(target, targetModel.getOwnerModule(target));
            }
            return ret;
        }
        return checkCallableValueWithArgs(memType, callArgs, memExpr.pos());
    }

    private SemanticType resolvePipelineFunctionPool(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<FunctionSymbol> candidates,
            List<GenericFunctionTemplate> genericCandidates,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        Position errPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
        List<SemanticType> explicitTypeArgs = (rightCall != null && rightCall.hasExplicitTypeArguments() && !rightCall.diamond())
                ? resolveExplicitTypeArguments(rightCall, context) : List.of();

        if (!explicitTypeArgs.isEmpty() || (candidates.isEmpty() && !genericCandidates.isEmpty())) {
            return resolvePipelineGenericPool(pipeExpr, idExpr, memExpr, genericCandidates, explicitTypeArgs, callArgs, exprArgs, rightCall, context);
        }

        OverloadResolver.ResolutionResult res = OverloadResolver.resolve(candidates, callArgs);
        if (res instanceof OverloadResolver.NoMatch && !genericCandidates.isEmpty()) {
            return resolvePipelineGenericPool(pipeExpr, idExpr, memExpr, genericCandidates, List.of(), callArgs, exprArgs, rightCall, context);
        }
        return switch (res) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                sa.checkDeprecated(target, "Function", target.name(), pipeExpr.pos());
                if (context.isUnsafeContext()) {
                    target = model.findUnsafeFunctionVariant(target).orElse(target);
                }
                model.recordSymbol(pipeExpr, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                sa.excPass.checkUnhandledThrownExceptions(target, errPos);
                sa.adaptCallFloatArguments(exprArgs, target.signature());
                if (target.isVariadic() && rightCall != null) {
                    recordVariadicMetadata(rightCall, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        errPos,
                        "Ambiguous call to '" + fnName + "' matching: " + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        errPos,
                        "No matching overload for '" + fnName + "(" + sa.formatArgumentTypes(callArgs)
                                + ")'. Candidates: " + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolvePipelineGenericPool(
            PipelineExpression pipeExpr,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> exprArgs,
            CallExpression rightCall,
            AnalysisContext context
    ) {
        Position callPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), callPos, sa.resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(pipeExpr, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                sa.excPass.checkUnhandledThrownExceptions(target, callPos);
                sa.adaptCallFloatArguments(exprArgs, target.signature());
                if (target.isVariadic() && rightCall != null) {
                    recordVariadicMetadata(rightCall, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric _ -> {
                model.diagnostics().error("E3071", callPos, "Ambiguous call to generic function '" + fnName + "'.");
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    model.diagnostics().error(
                            "E3072",
                            callPos,
                            "No matching generic overload for '" + fnName + "(" + sa.formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveAndRecordFunctionCall(
            CallExpression call,
            IdentifierExpression calleeId,
            List<FunctionSymbol> candidates,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
        return resolveFunctionWithCallArgs(call, calleeId, candidates, callArgs, rawArgs, call, context);
    }

    private SemanticType resolveFunctionWithCallArgs(
            Expression recordOwner,
            IdentifierExpression calleeId,
            List<FunctionSymbol> candidates,
            List<OverloadResolver.CallArgument> callArgs,
            List<Expression> argExprs,
            CallExpression callNodeForVarargs,
            AnalysisContext context
    ) {
        OverloadResolver.ResolutionResult result = OverloadResolver.resolve(candidates, callArgs);
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                sa.checkDeprecated(target, "Function", target.name(), calleeId.pos());
                model.recordSymbol(calleeId, target);
                model.recordSymbol(recordOwner, target);
                recordIntrinsicCallContext(recordOwner, target, context);
                model.recordExpressionType(calleeId, target.signature());
                sa.excPass.checkUnhandledThrownExceptions(target, calleeId.pos());
                sa.adaptCallFloatArguments(argExprs, target.signature());

                if (target.isVariadic() && callNodeForVarargs != null) {
                    recordVariadicMetadata(callNodeForVarargs, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        calleeId.pos(),
                        "Ambiguous call to '" + calleeId.token().lexeme() + "' matching: "
                                + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        calleeId.pos(),
                        "No matching overload for '" + calleeId.token().lexeme() + "("
                                + sa.formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }

    void recordVariadicMetadata(
            CallExpression call,
            FunctionSymbol target,
            List<OverloadResolver.CallArgument> callArgs
    ) {
        FunctionSemanticType sig = target.signature();
        int fixedCount = sig.minArity();

        if (target.isExtern()) {
            List<SemanticType> promoted = new ArrayList<>(callArgs.size());
            for (int i = 0; i < callArgs.size(); i++) {
                if (i < fixedCount) {
                    promoted.add(sig.parameterTypes().get(i));
                } else {
                    promoted.add(TypeCompatibility.promoteCVariadicArgument(callArgs.get(i).type()));
                }
            }
            model.recordCVariadicCall(call, new CVariadicCallInfo(target, promoted));
            return;
        }

        SemanticType elemType = sig.variadicElementType();
        boolean passSliceDirectly = callArgs.size() == sig.parameterTypes().size()
                && callArgs.getLast().type().equals(new SliceSemanticType(elemType));
        model.recordMarVariadicCall(call, new MarVariadicCallInfo(target, fixedCount, elemType, passSliceDirectly));
    }

    private SemanticType checkCallableValueCall(
            SemanticType calleeType,
            List<Expression> rawArgs,
            Position calleePos,
            AnalysisContext context
    ) {
        FunctionSemanticType fnSig = null;
        if (calleeType instanceof FunctionSemanticType f) fnSig = f;
        else if (calleeType instanceof ManagedRefSemanticType(SemanticType rt) && rt instanceof FunctionSemanticType f) fnSig = f;
        List<OverloadResolver.CallArgument> callArgs;
        if (fnSig != null && fnSig.parameterTypes().size() == rawArgs.size()) {
            callArgs = new ArrayList<>(rawArgs.size());
            for (int i = 0; i < rawArgs.size(); i++) {
                Expression arg = rawArgs.get(i);
                SemanticType pType = fnSig.parameterTypes().get(i);
                AnalysisContext argCtx = (arg instanceof LambdaExpression || arg instanceof AsyncBlockExpression || arg instanceof InitializerExpression
                        || arg instanceof DummyLiteralExpression || (arg instanceof BlockExpression b && b.statements().isEmpty()))
                        ? context.withoutCalleeAndExpectedType().withExpectedType(pType)
                        : context.withoutCalleeAndExpectedType();
                callArgs.add(buildCallArgument(arg, sa.visitExpression(arg, argCtx)));
            }
        } else {
            callArgs = evalCallArguments(rawArgs, context);
        }
        SemanticType ret = checkCallableValueWithArgs(calleeType, callArgs, calleePos);
        if (fnSig != null) {
            sa.adaptCallFloatArguments(rawArgs, fnSig);
        }
        return ret;
    }

    private SemanticType checkCallableValueWithArgs(
            SemanticType calleeType,
            List<OverloadResolver.CallArgument> callArgs,
            Position calleePos
    ) {
        if (calleeType.isError()) {
            return ErrorType.INSTANCE;
        }
        FunctionSemanticType fnType;
        if (calleeType instanceof FunctionSemanticType directFn) {
            fnType = directFn;
        } else if (calleeType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType delegateFn) {
            fnType = delegateFn;
        } else {
            model.diagnostics().error("E3074", calleePos, "Type '" + calleeType.displayName() + "' is not callable.");
            return ErrorType.INSTANCE;
        }

        List<SemanticType> params = fnType.parameterTypes();
        if (fnType.variadic()) {
            int fixedCount = params.size() - 1;
            if (callArgs.size() < fixedCount) {
                model.diagnostics().error(
                        "E3075", calleePos,
                        "Expected at least " + fixedCount + " argument(s) for '" + fnType.displayName() + "', got " + callArgs.size() + "."
                );
                return fnType.returnType();
            }
            for (int i = 0; i < fixedCount; i++) {
                OverloadResolver.CallArgument arg = callArgs.get(i);
                if (!TypeCompatibility.isAssignable(params.get(i), arg.type(), arg.intLiteralRange(), arg.floatLiteral(), false)) {
                    model.diagnostics().error(
                            "E3076", calleePos,
                            "Argument " + (i + 1) + " of type '" + arg.type().displayName()
                                    + "' is not assignable to parameter type '" + params.get(i).displayName() + "'."
                    );
                }
            }
            SemanticType elemType = fnType.variadicElementType();
            boolean directSlice = callArgs.size() == params.size()
                    && callArgs.getLast().type().equals(new SliceSemanticType(elemType));
            if (!directSlice) {
                for (int i = fixedCount; i < callArgs.size(); i++) {
                    OverloadResolver.CallArgument arg = callArgs.get(i);
                    if (!TypeCompatibility.isAssignable(elemType, arg.type(), arg.intLiteralRange(), arg.floatLiteral(), false)) {
                        model.diagnostics().error(
                                "E3076", calleePos,
                                "Variadic argument " + (i + 1) + " of type '" + arg.type().displayName()
                                        + "' is not assignable to element type '" + elemType.displayName() + "'."
                        );
                    }
                }
            }
            return fnType.returnType();
        }

        if (callArgs.size() != params.size()) {
            model.diagnostics().error(
                    "E3075", calleePos,
                    "Expected " + params.size() + " argument(s) for '" + fnType.displayName() + "', got " + callArgs.size() + "."
            );
            return fnType.returnType();
        }

        for (int i = 0; i < params.size(); i++) {
            OverloadResolver.CallArgument arg = callArgs.get(i);
            if (!TypeCompatibility.isAssignable(params.get(i), arg.type(), arg.intLiteralRange(), arg.floatLiteral(), false)) {
                model.diagnostics().error(
                        "E3076", calleePos,
                        "Argument " + (i + 1) + " of type '" + arg.type().displayName()
                                + "' is not assignable to parameter type '" + params.get(i).displayName() + "'."
                );
            }
        }
        return fnType.returnType();
    }

    FunctionSymbol selectFunctionValue(
            List<FunctionSymbol> candidates,
            SemanticType expectedType,
            Position pos,
            String name
    ) {
        FunctionSemanticType unwrappedExpectedFn = null;
        if (expectedType instanceof FunctionSemanticType f) {
            unwrappedExpectedFn = f;
        } else if (expectedType instanceof ManagedRefSemanticType(SemanticType t) && t instanceof FunctionSemanticType f) {
            unwrappedExpectedFn = f;
        } else if (expectedType instanceof CompositeSemanticType comp) {
            unwrappedExpectedFn = BuiltinTypes.findSamMethod(comp).map(FunctionSymbol::signature).orElse(null);
        }
        if (unwrappedExpectedFn != null) {
            FunctionSemanticType expectedFn = unwrappedExpectedFn;
            List<FunctionSymbol> exact = candidates.stream()
                    .filter(c -> c.signature().equals(expectedFn))
                    .toList();
            if (exact.size() == 1) {
                FunctionSymbol chosen = exact.getFirst();
                if (chosen.isIntrinsic()) {
                    model.diagnostics().error("E2074", pos, "Intrinsic function '" + name + "' cannot be used as a function value; call it directly.");
                    return null;
                }
                return chosen;
            }
            if (exact.isEmpty()) {
                model.diagnostics().error(
                        "E3072",
                        pos,
                        "No overload of '" + name + "' matches expected function type '" + expectedFn.displayName() + "'."
                );
                return null;
            }
        }

        if (candidates.size() == 1) {
            FunctionSymbol chosen = candidates.getFirst();
            if (chosen.isIntrinsic()) {
                model.diagnostics().error("E2074", pos, "Intrinsic function '" + name + "' cannot be used as a function value; call it directly.");
                return null;
            }
            return chosen;
        }

        model.diagnostics().error(
                "E3071",
                pos,
                "Overloaded function reference '" + name + "' is ambiguous; specify an explicit function type."
        );
        return null;
    }

    void visitArguments(List<Expression> args, AnalysisContext context) {
        for (Expression arg : args) {
            sa.visitExpression(arg, context.withoutCalleeAndExpectedType());
        }
    }

    List<OverloadResolver.CallArgument> evalCallArguments(List<Expression> rawArgs, AnalysisContext context) {
        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (Expression arg : rawArgs) {
            SemanticType argType = sa.visitExpression(arg, context.withoutCalleeAndExpectedType());
            callArgs.add(buildCallArgument(arg, argType));
        }
        return callArgs;
    }

    List<OverloadResolver.CallArgument> evalCallArgumentsWithCandidates(
            List<Expression> rawArgs,
            List<FunctionSymbol> candidates,
            AnalysisContext context
    ) {
        List<FunctionSymbol> arityMatching = candidates.stream()
                .filter(c -> c.isVariadic()
                        ? rawArgs.size() >= c.signature().minArity()
                        : rawArgs.size() == c.signature().parameterTypes().size())
                .toList();
        List<SemanticType> paramHints = (arityMatching.size() == 1)
                ? arityMatching.getFirst().signature().parameterTypes()
                : null;
        boolean hintVariadic = arityMatching.size() == 1 && arityMatching.getFirst().isVariadic();

        List<OverloadResolver.CallArgument> callArgs = new ArrayList<>(rawArgs.size());
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression arg = rawArgs.get(i);
            AnalysisContext argCtx = context.withoutCalleeAndExpectedType();
            if (paramHints != null && (arg instanceof InitializerExpression || arg instanceof DummyLiteralExpression
                    || arg instanceof LambdaExpression || arg instanceof AsyncBlockExpression
                    || (arg instanceof BlockExpression b && b.statements().isEmpty())
                    || (arg instanceof IdentifierExpression && i < paramHints.size() && isFunctionOrSamType(paramHints.get(i))))) {
                SemanticType hint = i < paramHints.size()
                        ? paramHints.get(i)
                        : (hintVariadic && !paramHints.isEmpty() ? paramHints.getLast() : null);
                if (hint != null) {
                    argCtx = argCtx.withExpectedType(hint);
                }
            }
            SemanticType argType = sa.visitExpression(arg, argCtx);
            callArgs.add(buildCallArgument(arg, argType));
        }
        return callArgs;
    }

    private static boolean isFunctionOrSamType(SemanticType t) {
        if (t instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(t)) {
            return true;
        }
        return t instanceof CompositeSemanticType comp && BuiltinTypes.findSamMethod(comp).isPresent();
    }

    List<OverloadResolver.CallArgument> evalCallArgumentsForGenericCandidates(
            List<Expression> rawArgs,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            AnalysisContext context
    ) {
        boolean hasLambda = rawArgs.stream().anyMatch(LambdaExpression.class::isInstance);
        if (!hasLambda || templates.isEmpty()) {
            return evalCallArguments(rawArgs, context);
        }
        OverloadResolver.CallArgument[] evaluated = new OverloadResolver.CallArgument[rawArgs.size()];
        // Pass 1: evaluate all non-lambda arguments so type parameters can be partially inferred
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression arg = rawArgs.get(i);
            if (!(arg instanceof LambdaExpression)) {
                SemanticType t = sa.visitExpression(arg, context.withoutCalleeAndExpectedType());
                evaluated[i] = buildCallArgument(arg, t);
            }
        }
        // Pass 2: evaluate lambda arguments with inferred contextual hints
        for (int i = 0; i < rawArgs.size(); i++) {
            Expression arg = rawArgs.get(i);
            if (arg instanceof LambdaExpression le) {
                Optional<AnalysisContext.LambdaTargetHint> hintOpt = model.genericInstantiator().inferLambdaTargetHint(
                        templates,
                        explicitTypeArgs,
                        Arrays.asList(evaluated),
                        rawArgs.size(),
                        i,
                        le.parameters().size(),
                        context.expectedType(),
                        sa.resolver(context)
                );
                AnalysisContext argCtx = hintOpt.isPresent()
                        ? context.withoutCalleeAndExpectedType().withLambdaTargetHint(hintOpt.get())
                        : context.withoutCalleeAndExpectedType();
                SemanticType t = sa.visitExpression(arg, argCtx);
                evaluated[i] = buildCallArgument(arg, t);
            }
        }
        return Arrays.asList(evaluated);
    }

    OverloadResolver.CallArgument buildCallArgument(Expression arg, SemanticType argType) {
        return new OverloadResolver.CallArgument(argType, sa.extractIntLiteralRange(arg), sa.extractFloatLiteral(arg));
    }

    List<SemanticType> resolveExplicitTypeArguments(CallExpression call, AnalysisContext context) {
        TypeResolver r = sa.resolver(context);
        List<SemanticType> out = new ArrayList<>(call.typeArguments().size());
        for (MarType argAst : call.typeArguments()) {
            out.add(r.resolve(argAst));
        }
        return out;
    }

    Optional<GenericTypeTemplate> resolveGenericTypeTemplateFromExpr(Expression objExpr, AnalysisContext context) {
        if (objExpr instanceof IdentifierExpression idExpr) {
            Optional<GenericTypeTemplate> tplOpt = sa.resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(idExpr.token(), false)
            );
            if (tplOpt.isEmpty()) {
                boolean alreadyReported = model.diagnostics().errors().stream()
                        .anyMatch(d -> d.pos().equals(idExpr.pos()));
                if (!alreadyReported) {
                    model.diagnostics().error("E1010", idExpr.pos(), "Type '" + idExpr.token().lexeme() + "' is not a generic type.");
                }
            }
            return tplOpt;
        }
        if (objExpr instanceof MemberAccessExpression modMem && modMem.object() instanceof IdentifierExpression modId) {
            Optional<GenericTypeTemplate> tplOpt = sa.resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(modId.token(), modMem.identifier(), false)
            );
            if (tplOpt.isEmpty()) {
                boolean alreadyReported = model.diagnostics().errors().stream()
                        .anyMatch(d -> d.pos().equals(modMem.identifier().pos()) || d.pos().equals(modId.pos()));
                if (!alreadyReported) {
                    model.diagnostics().error("E1010", modMem.identifier().pos(), "Type '" + modMem.identifier().lexeme() + "' is not a generic type.");
                }
            }
            return tplOpt;
        }
        model.diagnostics().error("E1010", objExpr.pos(), "Type arguments can only be applied to a generic type or function name.");
        return Optional.empty();
    }

    private SemanticType resolveExplicitGenericIdentifierCall(
            CallExpression call,
            IdentifierExpression idExpr,
            List<Expression> rawArgs,
            AnalysisContext context
    ) {
        String name = idExpr.token().lexeme();

        if (call.diamond()) {
            Optional<GenericTypeTemplate> tplOpt = sa.resolver(context).resolveGenericTypeTemplate(
                    new SimpleType(idExpr.token(), false)
            );
            if (tplOpt.isPresent()) {
                return resolveGenericStackConstructorCall(call, idExpr, tplOpt.get(), rawArgs, idExpr.pos(), context);
            }
            visitArguments(rawArgs, context);
            boolean alreadyReported = model.diagnostics().errors().stream()
                    .anyMatch(d -> d.pos().equals(idExpr.pos()));
            if (!alreadyReported) {
                model.diagnostics().error("E1011", idExpr.pos(), "Diamond '<>' is only valid on generic type constructors.");
            }
            return ErrorType.INSTANCE;
        }

        List<SemanticType> explicitTypeArgs = resolveExplicitTypeArguments(call, context);

        // 1. Generic method in current type
        if (context.currentType() != null) {
            CompositeSemanticType owner = context.currentType();
            List<GenericFunctionTemplate> genMemberMethods = new ArrayList<>();
            if (context.isThisAllowed()) {
                genMemberMethods.addAll(owner.resolveGenericInstanceMethodsInHierarchy(name));
            }
            genMemberMethods.addAll(owner.resolveGenericStaticMethodsInHierarchy(name));
            if (!genMemberMethods.isEmpty()) {
                List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsForGenericCandidates(rawArgs, genMemberMethods, explicitTypeArgs, context);
                SemanticType ret = resolveGenericFunctionCallWithArgs(
                        call, idExpr, null, genMemberMethods, explicitTypeArgs, callArgs, context
                );
                if (model.getSymbol(call).orElse(null) instanceof FunctionSymbol resolvedFn) {
                    CompositeSemanticType declOwner = model.getMemberOwner(resolvedFn).orElse(owner);
                    boolean isInst = !model.isStaticMethod(resolvedFn);
                    if (!sa.isMemberAccessible(resolvedFn.modifiers(), declOwner, owner, isInst, context)) {
                        sa.reportInaccessibleMember(idExpr.pos(), "Method", resolvedFn.name(), declOwner);
                        return ErrorType.INSTANCE;
                    }
                }
                return ret;
            }
        }

        // 2. Local generic free function
        List<GenericFunctionTemplate> localGenFuncs = model.resolveLocalGenericFunctions(name);
        if (!localGenFuncs.isEmpty()) {
            List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsForGenericCandidates(rawArgs, localGenFuncs, explicitTypeArgs, context);
            return resolveGenericFunctionCallWithArgs(call, idExpr, null, localGenFuncs, explicitTypeArgs, callArgs, context);
        }

        // 3. Local generic type stack constructor (e.g. Pair<int, string>(1, "a"))
        Optional<GenericTypeTemplate> localGenType = model.resolveLocalGenericType(name);
        if (localGenType.isPresent()) {
            return resolveGenericStackConstructorCall(call, idExpr, localGenType.get(), rawArgs, idExpr.pos(), context);
        }

        // 4. Imported generic free function
        List<GenericFunctionTemplate> importedGenFuncs = model.resolveImportedGenericFunctions(name);
        if (!importedGenFuncs.isEmpty()) {
            List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsForGenericCandidates(rawArgs, importedGenFuncs, explicitTypeArgs, context);
            return resolveGenericFunctionCallWithArgs(call, idExpr, null, importedGenFuncs, explicitTypeArgs, callArgs, context);
        }

        // 5. Imported generic type stack constructor
        List<GenericTypeTemplate> importedGenTypes = model.resolveImportedGenericTypes(name);
        if (importedGenTypes.size() == 1) {
            return resolveGenericStackConstructorCall(call, idExpr, importedGenTypes.getFirst(), rawArgs, idExpr.pos(), context);
        }
        if (importedGenTypes.size() > 1) {
            visitArguments(rawArgs, context);
            model.diagnostics().error("E1008", idExpr.pos(), "Ambiguous generic type '" + name + "' imported from multiple modules.");
            return ErrorType.INSTANCE;
        }

        // 6. Builtin prelude generic free function (e.g. some<int>(42))
        List<GenericFunctionTemplate> builtinGenFuncs = model.resolveBuiltinGenericFunctions(name);
        if (!builtinGenFuncs.isEmpty()) {
            List<OverloadResolver.CallArgument> callArgs = evalCallArgumentsForGenericCandidates(rawArgs, builtinGenFuncs, explicitTypeArgs, context);
            return resolveGenericFunctionCallWithArgs(call, idExpr, null, builtinGenFuncs, explicitTypeArgs, callArgs, context);
        }

        // 7. Builtin prelude generic type stack constructor (e.g. Maybe<int>(42))
        Optional<GenericTypeTemplate> builtinGenType = model.resolveBuiltinGenericType(name);
        if (builtinGenType.isPresent()) {
            return resolveGenericStackConstructorCall(call, idExpr, builtinGenType.get(), rawArgs, idExpr.pos(), context);
        }

        visitArguments(rawArgs, context);
        boolean knownNonGeneric = !context.scope().resolveFunctions(name).isEmpty()
                || context.scope().resolveType(name).isPresent()
                || !model.resolveImportedFunctions(name).isEmpty()
                || !model.resolveImportedTypes(name).isEmpty();
        if (knownNonGeneric) {
            model.diagnostics().error("E1010", idExpr.pos(), "'" + name + "' is not generic and cannot take type arguments.");
        } else {
            model.diagnostics().error("E3073", idExpr.pos(), "Undefined generic function or type '" + name + "'.");
        }
        return ErrorType.INSTANCE;
    }

    private SemanticType resolveGenericStackConstructorCall(
            CallExpression call,
            ASTNode calleeNode,
            GenericTypeTemplate template,
            List<Expression> rawArgs,
            Position pos,
            AnalysisContext context
    ) {
        List<OverloadResolver.CallArgument> callArgs = evalCallArguments(rawArgs, context);
        SemanticType specialized;
        if (call.diamond()) {
            specialized = model.genericInstantiator().inferDiamondType(
                    template, context.expectedType(), callArgs, pos, sa.resolver(context)
            );
        } else {
            List<SemanticType> explicitArgs = resolveExplicitTypeArguments(call, context);
            specialized = model.genericInstantiator().instantiateType(template, explicitArgs, pos);
        }
        if (!(specialized instanceof CompositeSemanticType composite)) {
            return ErrorType.INSTANCE;
        }
        TypeSymbol typeSym = new TypeSymbol(composite);
        model.recordSymbol(calleeNode, typeSym);
        if (calleeNode instanceof Expression e) {
            model.recordExpressionType(e, composite);
        }
        if (composite.isAnnotation()) {
            model.diagnostics().error("E1009", pos, "Annotation type '" + composite.name() + "' cannot be instantiated.");
            return ErrorType.INSTANCE;
        }
        if (composite.isEnum()) {
            model.diagnostics().error("E3058", pos, "Enum type '" + composite.name() + "' cannot be instantiated directly.");
            return ErrorType.INSTANCE;
        }
        if (composite.isReferenceType()) {
            model.diagnostics().error(
                    "E3058",
                    pos,
                    "Reference type '" + composite.name() + "' cannot be allocated on the stack; use 'new "
                            + composite.name() + "(...)'."
            );
            return ErrorType.INSTANCE;
        }
        return resolveConstructorCallWithArgs(call, composite, callArgs, pos, context, false);
    }

    SemanticType resolveGenericFunctionCallWithArgs(
            CallExpression call,
            IdentifierExpression idExpr,
            MemberAccessExpression memExpr,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            AnalysisContext context
    ) {
        Position callPos = idExpr != null ? idExpr.pos() : memExpr.identifier().pos();
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), callPos, sa.resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                model.recordSymbol(call, target);
                if (idExpr != null) {
                    model.recordSymbol(idExpr, target);
                    model.recordExpressionType(idExpr, target.signature());
                }
                if (memExpr != null) {
                    model.recordSymbol(memExpr, target);
                }
                sa.excPass.checkUnhandledThrownExceptions(target, callPos);
                sa.adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric ambiguous -> {
                String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
                model.diagnostics().error("E3071", callPos, "Ambiguous call to generic function '" + fnName + "'.");
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    String fnName = idExpr != null ? idExpr.token().lexeme() : memExpr.identifier().lexeme();
                    model.diagnostics().error(
                            "E3072",
                            callPos,
                            "No matching generic overload for '" + fnName + "(" + sa.formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    private SemanticType resolveGenericMethodCall(
            CallExpression call,
            MemberAccessExpression mem,
            ResolvedMember member,
            CompositeSemanticType owner,
            CompositeSemanticType effectiveReceiver,
            boolean isSuperCall,
            List<GenericFunctionTemplate> templates,
            List<SemanticType> explicitTypeArgs,
            List<OverloadResolver.CallArgument> callArgs,
            AnalysisContext context
    ) {
        GenericInstantiator.GenericCallResult res = model.genericInstantiator().resolveAndInstantiateCall(
                templates, explicitTypeArgs, callArgs, context.expectedType(), mem.identifier().pos(), sa.resolver(context)
        );
        return switch (res) {
            case GenericInstantiator.ResolvedGeneric resolved -> {
                FunctionSymbol target = resolved.function();
                CompositeSemanticType declaringOwner = model.getMemberOwner(target).orElse(owner);
                boolean isInst = member.kind() != MemberKind.STATIC_METHOD;
                if (!sa.isMemberAccessible(target.modifiers(), declaringOwner, effectiveReceiver, isInst, context)) {
                    sa.reportInaccessibleMember(mem.identifier().pos(), "Method", target.name(), declaringOwner);
                    yield ErrorType.INSTANCE;
                }
                if (mem.safe() && target.signature().returnType().isVoid()) {
                    model.diagnostics().error(
                            "E3068",
                            mem.identifier().pos(),
                            "Safe navigation '?.' cannot call 'void' method '" + target.name() + "'."
                    );
                    yield ErrorType.INSTANCE;
                }
                model.recordSymbol(call, target);
                model.recordSymbol(mem, target);
                recordIntrinsicCallContext(call, target, context);
                sa.excPass.checkUnhandledThrownExceptions(target, mem.identifier().pos());
                if (isSuperCall) {
                    model.markSuperCall(call);
                }
                sa.adaptCallFloatArguments(call.arguments(), target.signature());
                if (target.isVariadic()) {
                    recordVariadicMetadata(call, target, callArgs);
                }
                yield mem.safe() ? SemanticMemberResolver.safeWrapType(target.signature().returnType()) : target.signature().returnType();
            }
            case GenericInstantiator.AmbiguousGeneric _ -> {
                model.diagnostics().error(
                        "E3071",
                        mem.identifier().pos(),
                        "Ambiguous call to generic method '" + owner.name() + "." + member.name() + "'."
                );
                yield ErrorType.INSTANCE;
            }
            case GenericInstantiator.NoMatchGeneric noMatch -> {
                if (!noMatch.errorAlreadyReported()) {
                    model.diagnostics().error(
                            "E3072",
                            mem.identifier().pos(),
                            "No matching generic overload for '" + owner.name() + "." + member.name()
                                    + "(" + sa.formatArgumentTypes(callArgs) + ")'."
                    );
                }
                yield ErrorType.INSTANCE;
            }
        };
    }

    private void recordIntrinsicCallContext(ASTNode owner, FunctionSymbol target, AnalysisContext context) {
        if (!(owner instanceof CallExpression ce) || !target.isIntrinsic()) {
            return;
        }
        String intr = target.intrinsicName();
        if ("mar.is_unsafe".equals(intr)) {
            model.recordIsUnsafeCall(ce, context.isUnsafeContext());
            return;
        }
        if ("mar.embed_bytes".equals(intr)
                || "mar.embed_string".equals(intr)
                || "mar.embed_dir".equals(intr)
                || "mar.embed_fs".equals(intr)) {
            resolveEmbedIntrinsicCall(ce, intr);
        }
    }

    private void resolveEmbedIntrinsicCall(CallExpression ce, String intr) {
        if (ce.arguments().size() != 1) {
            return;
        }
        Expression pathExpr = ce.arguments().getFirst();
        Optional<ConstExpressionEvaluator.ConstValue> evalOpt = ConstExpressionEvaluator.tryEvaluate(pathExpr, model);
        if (evalOpt.isEmpty() || !(evalOpt.get() instanceof ConstExpressionEvaluator.StringVal(String rawPath))) {
            model.diagnostics().error(
                    "E3094",
                    pathExpr.pos(),
                    "Resource path passed to '" + intr + "' must be a compile-time constant string."
            );
            return;
        }

        String normPath = normalizeEmbedPath(rawPath);
        if (normPath == null) {
            model.diagnostics().error(
                    "E3095",
                    pathExpr.pos(),
                    "Invalid resource path '" + rawPath + "': absolute paths and '..' traversal segments are forbidden."
            );
            return;
        }

        List<Path> roots = model.resourceRoots();
        if ("mar.embed_bytes".equals(intr) || "mar.embed_string".equals(intr)) {
            if (normPath.isEmpty() || containsGlobChars(normPath)) {
                model.diagnostics().error(
                        "E3095",
                        pathExpr.pos(),
                        "Resource path '" + rawPath + "' for '" + intr + "' must identify a single relative file."
                );
                return;
            }
            Path found = null;
            for (Path root : roots) {
                if (root == null || !Files.isDirectory(root)) continue;
                Path absRoot = root.toAbsolutePath().normalize();
                Path cand = absRoot.resolve(normPath).normalize();
                if (cand.startsWith(absRoot) && Files.isRegularFile(cand)) {
                    found = cand;
                    break;
                }
            }
            if (found == null) {
                model.diagnostics().error(
                        "E3096",
                        pathExpr.pos(),
                        "Embedded resource file '" + rawPath + "' not found in configured resource directories"
                                + (roots.isEmpty() ? " (no resource directory found)." : ": " + roots)
                );
                return;
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(found);
            } catch (IOException e) {
                model.diagnostics().error(
                        "E3096",
                        pathExpr.pos(),
                        "Failed to read embedded resource '" + rawPath + "': " + e.getMessage()
                );
                return;
            }
            if ("mar.embed_string".equals(intr)) {
                try {
                    StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes));
                } catch (CharacterCodingException cce) {
                    model.diagnostics().error(
                            "E3097",
                            pathExpr.pos(),
                            "Embedded resource '" + rawPath + "' is not valid UTF-8 for 'embed_string'."
                    );
                    return;
                }
            }
            SemanticModel.EmbeddedKind kind = "mar.embed_string".equals(intr)
                    ? SemanticModel.EmbeddedKind.STRING
                    : SemanticModel.EmbeddedKind.BYTES;
            model.recordEmbeddedAsset(ce, new SemanticModel.EmbeddedAsset(
                    kind,
                    normPath,
                    List.of(new SemanticModel.EmbeddedFileData(normPath, found, bytes))
            ));
            return;
        }

        // mar.embed_dir / mar.embed_fs (directory or glob)
        boolean isGlob = containsGlobChars(normPath);
        Map<String, Path> matchedByRel = new TreeMap<>();
        boolean anyDirMatched = false;

        // Roots are ordered highest-priority first, so putIfAbsent keeps highest-priority override
        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) continue;
            Path absRoot = root.toAbsolutePath().normalize();
            if (!isGlob) {
                Path targetDir = normPath.isEmpty() ? absRoot : absRoot.resolve(normPath).normalize();
                if (!targetDir.startsWith(absRoot) || !Files.isDirectory(targetDir)) {
                    continue;
                }
                anyDirMatched = true;
                try (Stream<Path> walk = Files.walk(targetDir)) {
                    walk.filter(Files::isRegularFile).sorted().forEach(p -> {
                        String rel = targetDir.relativize(p).toString().replace('\\', '/');
                        matchedByRel.putIfAbsent(rel, p.toAbsolutePath().normalize());
                    });
                } catch (IOException e) {
                    model.diagnostics().error(
                            "E3096",
                            pathExpr.pos(),
                            "Failed to scan embedded resource directory '" + rawPath + "': " + e.getMessage()
                    );
                    return;
                }
            } else {
                PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + normPath);
                try (Stream<Path> walk = Files.walk(absRoot)) {
                    walk.filter(Files::isRegularFile).sorted().forEach(p -> {
                        Path relPath = absRoot.relativize(p);
                        if (matcher.matches(relPath)) {
                            String rel = relPath.toString().replace('\\', '/');
                            matchedByRel.putIfAbsent(rel, p.toAbsolutePath().normalize());
                        }
                    });
                } catch (IOException e) {
                    model.diagnostics().error(
                            "E3096",
                            pathExpr.pos(),
                            "Failed to expand embedded resource glob '" + rawPath + "': " + e.getMessage()
                    );
                    return;
                }
            }
        }

        if (!isGlob && !anyDirMatched) {
            model.diagnostics().error(
                    "E3096",
                    pathExpr.pos(),
                    "Embedded resource directory '" + rawPath + "' not found in configured resource directories"
                            + (roots.isEmpty() ? " (no resource directory found)." : ": " + roots)
            );
            return;
        }

        List<SemanticModel.EmbeddedFileData> fileList = new ArrayList<>(matchedByRel.size());
        for (var entry : matchedByRel.entrySet()) {
            try {
                byte[] bytes = Files.readAllBytes(entry.getValue());
                fileList.add(new SemanticModel.EmbeddedFileData(entry.getKey(), entry.getValue(), bytes));
            } catch (IOException e) {
                model.diagnostics().error(
                        "E3096",
                        pathExpr.pos(),
                        "Failed to read embedded resource '" + entry.getKey() + "': " + e.getMessage()
                );
                return;
            }
        }
        SemanticModel.EmbeddedKind kind = "mar.embed_fs".equals(intr)
                ? SemanticModel.EmbeddedKind.FS
                : SemanticModel.EmbeddedKind.DIR;
        model.recordEmbeddedAsset(ce, new SemanticModel.EmbeddedAsset(kind, normPath, List.copyOf(fileList)));
    }

    private static String normalizeEmbedPath(String raw) {
        if (raw == null) return null;
        String norm = raw.trim().replace('\\', '/');
        if (norm.isEmpty() || ".".equals(norm) || "./".equals(norm)) {
            return "";
        }
        if (norm.startsWith("/") || (norm.length() >= 2 && Character.isLetter(norm.charAt(0)) && norm.charAt(1) == ':')) {
            return null;
        }
        String[] parts = norm.split("/");
        List<String> clean = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) return null;
            clean.add(p);
        }
        return String.join("/", clean);
    }

    private static boolean containsGlobChars(String s) {
        return s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0 || s.indexOf('{') >= 0;
    }

    private SemanticType finishFunctionCallWithResult(
            Expression recordOwner,
            IdentifierExpression calleeId,
            OverloadResolver.ResolutionResult result,
            List<OverloadResolver.CallArgument> callArgs,
            CallExpression callNodeForVarargs,
            AnalysisContext context,
            CompositeSemanticType memberOwner
    ) {
        return switch (result) {
            case OverloadResolver.Resolved resolved -> {
                FunctionSymbol target = resolved.function();
                if (memberOwner == null) {
                    sa.checkPlatformIsolation(target, "Function", target.name(), calleeId.pos());
                }
                sa.checkDeprecated(target, memberOwner != null ? "Method" : "Function", target.name(), calleeId.pos());
                if (context.isUnsafeContext()) {
                    if (memberOwner != null) {
                        boolean isStatic = model.isStaticMethod(target);
                        boolean isVirtual = !isStatic && (memberOwner.isClass() || memberOwner.isInterface())
                                && !target.modifiers().contains(TokenType.KW_PRIVATE);
                        if (!isVirtual) {
                            target = memberOwner.findUnsafeVariantInHierarchy(target, isStatic).orElse(target);
                        }
                    } else {
                        target = model.findUnsafeFunctionVariant(target).orElse(target);
                    }
                }
                model.recordSymbol(calleeId, target);
                model.recordSymbol(recordOwner, target);
                recordIntrinsicCallContext(recordOwner, target, context);
                model.recordExpressionType(calleeId, target.signature());
                sa.excPass.checkUnhandledThrownExceptions(target, calleeId.pos());
                if (callNodeForVarargs != null) {
                    sa.adaptCallFloatArguments(callNodeForVarargs.arguments(), target.signature());
                }

                if (target.isVariadic() && callNodeForVarargs != null) {
                    recordVariadicMetadata(callNodeForVarargs, target, callArgs);
                }
                yield target.signature().returnType();
            }
            case OverloadResolver.Ambiguous ambiguous -> {
                model.diagnostics().error(
                        "E3071",
                        calleeId.pos(),
                        "Ambiguous call to '" + calleeId.token().lexeme() + "' matching: "
                                + sa.formatSignatures(ambiguous.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
            case OverloadResolver.NoMatch noMatch -> {
                model.diagnostics().error(
                        "E3072",
                        calleeId.pos(),
                        "No matching overload for '" + calleeId.token().lexeme() + "("
                                + sa.formatArgumentTypes(callArgs) + ")'. Candidates: "
                                + sa.formatSignatures(noMatch.candidates()) + "."
                );
                yield ErrorType.INSTANCE;
            }
        };
    }
}