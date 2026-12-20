package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.BinaryExpression;
import com.mar.compiler.ast.concrete.expression.LiteralExpression;
import com.mar.compiler.ast.concrete.expression.UnaryExpression;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;

public final class DeclarationCollector {

    private static final Set<TokenType> ACCESS_MODIFIERS = EnumSet.of(
            TokenType.KW_PUBLIC,
            TokenType.KW_PRIVATE,
            TokenType.KW_PROTECTED,
            TokenType.KW_INTERNAL,
            TokenType.KW_FAMILY
    );

    private static final Set<TokenType> TOP_LEVEL_DISALLOWED_ACCESS = EnumSet.of(
            TokenType.KW_PROTECTED,
            TokenType.KW_FAMILY
    );

    private static final Set<TokenType> OO_TYPE_MODIFIERS = EnumSet.of(
            TokenType.KW_ABSTRACT,
            TokenType.KW_SEALED,
            TokenType.KW_NONSEALED
    );

    private final SemanticModel model;
    private final TypeResolver typeResolver;
    private final Map<FunctionSymbol, Position> overrideMarkedMethods = new IdentityHashMap<>();

    public DeclarationCollector(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
    }

    public void collect(List<Statement> topLevelDeclarations) {
        List<Statement> typeDecls = new ArrayList<>();

        // Passo 1: registra todos os nomes de tipos (struct, union, class, interface, annotation).
        for (Statement stmt : topLevelDeclarations) {
            switch (stmt) {
                case StructDeclarationStatement s -> {
                    registerCompositeHeader(s, s.modifiers(), s.name(), CompositeSemanticType.Kind.STRUCT);
                    typeDecls.add(s);
                }
                case UnionDeclarationStatement u -> {
                    registerCompositeHeader(u, u.modifiers(), u.name(), CompositeSemanticType.Kind.UNION);
                    typeDecls.add(u);
                }
                case ClassDeclarationStatement c -> {
                    registerCompositeHeader(c, c.modifiers(), c.name(), CompositeSemanticType.Kind.CLASS);
                    typeDecls.add(c);
                }
                case InterfaceDeclarationStatement i -> {
                    registerCompositeHeader(i, i.modifiers(), i.name(), CompositeSemanticType.Kind.INTERFACE);
                    typeDecls.add(i);
                }
                case AnnotationDeclarationStatement a -> {
                    registerCompositeHeader(a, a.modifiers(), a.name(), CompositeSemanticType.Kind.ANNOTATION);
                    typeDecls.add(a);
                }
                case EnumDeclarationStatement e -> {
                    registerCompositeHeader(e, e.modifiers(), e.name(), CompositeSemanticType.Kind.ENUM);
                    typeDecls.add(e);
                }
                default -> {
                }
            }
        }

        // Passo 1.5: resolve hierarquias (extends, implements, permits), detecta ciclos e valida sealed.
        for (Statement stmt : typeDecls) {
            resolveTypeHierarchy(stmt);
        }
        validateSealedHierarchies(typeDecls);

        // Passo 2: coleta campos, construtores e métodos de cada tipo.
        for (Statement stmt : typeDecls) {
            switch (stmt) {
                case StructDeclarationStatement s -> collectCompositeMembers(s, s.members());
                case UnionDeclarationStatement u -> collectCompositeMembers(u, u.members());
                case ClassDeclarationStatement c -> collectCompositeMembers(c, c.members());
                case InterfaceDeclarationStatement i -> collectCompositeMembers(i, i.members());
                case AnnotationDeclarationStatement a -> collectAnnotationFields(a);
                case EnumDeclarationStatement e -> collectEnumDeclaration(e);
                default -> {
                }
            }
        }

        // Passo 2.5: valida sobrescritas, @Override e implementação de métodos abstratos.
        for (Statement stmt : typeDecls) {
            validateTypeContracts(stmt);
        }

        // Passo 3: detecta ciclos de inclusão por valor e calcula layout (tamanho, alinhamento e offsets).
        computeAllCompositeLayouts();

        // Passo 4: coleta funções e variáveis globais (agora podendo referenciar qualquer tipo declarado).
        for (Statement stmt : topLevelDeclarations) {
            switch (stmt) {
                case ImportDeclarationStatement _,
                     StructDeclarationStatement _,
                     UnionDeclarationStatement _,
                     ClassDeclarationStatement _,
                     InterfaceDeclarationStatement _,
                     AnnotationDeclarationStatement _,
                     EnumDeclarationStatement _ -> {
                }
                case FunctionDeclarationStatement fn -> collectFunction(fn);
                case VariableDeclarationStatement varDecl -> collectGlobalVariable(varDecl);
                default -> model.diagnostics().error(
                        "E2020",
                        stmt.pos(),
                        "Only type, function, and variable declarations are allowed at module level."
                );
            }
        }
    }

    // ==================== Passo 1: Headers ====================

    private void registerCompositeHeader(
            Statement declNode,
            Set<TokenType> modifiers,
            Token nameToken,
            CompositeSemanticType.Kind kind
    ) {
        validateTopLevelModifiers(modifiers, nameToken.pos(), false);
        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_INLINE)) {
            model.diagnostics().error("E2030", nameToken.pos(), "Modifier not allowed on type declaration '" + nameToken.lexeme() + "'.");
        }

        boolean allowsOoMods = (kind == CompositeSemanticType.Kind.CLASS || kind == CompositeSemanticType.Kind.INTERFACE);
        if (!allowsOoMods) {
            for (TokenType mod : OO_TYPE_MODIFIERS) {
                if (modifiers.contains(mod)) {
                    model.diagnostics().error(
                            "E2030",
                            nameToken.pos(),
                            "Modifier '" + mod.lexeme + "' is only allowed on 'class' or 'interface' declarations."
                    );
                }
            }
        } else if (modifiers.contains(TokenType.KW_SEALED) && modifiers.contains(TokenType.KW_NONSEALED)) {
            model.diagnostics().error(
                    "E2042",
                    nameToken.pos(),
                    "Type '" + nameToken.lexeme() + "' cannot be both 'sealed' and 'nonsealed'."
            );
        }

        if (modifiers.contains(TokenType.KW_RECORD)) {
            if (kind != CompositeSemanticType.Kind.STRUCT && kind != CompositeSemanticType.Kind.CLASS) {
                model.diagnostics().error(
                        "E2030",
                        nameToken.pos(),
                        "Modifier 'record' is only allowed on 'struct' or 'class' declarations."
                );
            } else if (kind == CompositeSemanticType.Kind.CLASS) {
                for (TokenType mod : OO_TYPE_MODIFIERS) {
                    if (modifiers.contains(mod)) {
                        model.diagnostics().error(
                                "E2060",
                                nameToken.pos(),
                                "Record class '" + nameToken.lexeme() + "' cannot be '" + mod.lexeme + "'."
                        );
                    }
                }
            }
        }

        CompositeSemanticType composite = new CompositeSemanticType(nameToken.lexeme(), kind, modifiers, nameToken.pos());
        composite.setOwnerModule(model.moduleId());
        TypeSymbol sym = new TypeSymbol(composite);
        if (!model.moduleScope().declareType(sym)) {
            model.diagnostics().error("E2030", nameToken.pos(), "Type '" + nameToken.lexeme() + "' is already declared.");
            return;
        }
        model.recordSymbol(declNode, sym);
        model.registerDeclaredType(composite);
    }

    // ==================== Passo 1.5: Hierarchy & Sealed ====================

    private void resolveTypeHierarchy(Statement declNode) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        switch (declNode) {
            case ClassDeclarationStatement c -> {
                if (c.superClass() != null) {
                    if (owner.isRecord()) {
                        model.diagnostics().error(
                                "E2060",
                                c.superClass().pos(),
                                "Record class '" + owner.name() + "' cannot extend another class."
                        );
                    } else {
                        SemanticType resolved = typeResolver.resolve(c.superClass());
                        if (!resolved.isError()) {
                            if (!(resolved instanceof CompositeSemanticType superCls) || !superCls.isClass()) {
                                model.diagnostics().error(
                                        "E2041",
                                        c.superClass().pos(),
                                        "Class '" + owner.name() + "' can only extend another class, not '" + resolved.displayName() + "'."
                                );
                            } else if (superCls.isRecord()) {
                                model.diagnostics().error(
                                        "E2060",
                                        c.superClass().pos(),
                                        "Class '" + owner.name() + "' cannot extend record class '" + superCls.name() + "'."
                                );
                            } else if (superCls == owner || superCls.isSubtypeOf(owner)) {
                                model.diagnostics().error(
                                        "E2040",
                                        c.superClass().pos(),
                                        "Cyclic inheritance detected involving class '" + owner.name() + "' and '" + superCls.name() + "'."
                                );
                            } else {
                                owner.setSuperClass(superCls);
                            }
                        }
                    }
                }
                bindInterfaceList(owner, c.implementedInterfaces(), "implement");
                bindPermittedSubtypes(owner, c.permittedSubtypes(), c.name().pos());
            }
            case InterfaceDeclarationStatement i -> {
                bindInterfaceList(owner, i.extendedInterfaces(), "extend");
                bindPermittedSubtypes(owner, i.permittedSubtypes(), i.name().pos());
            }
            case StructDeclarationStatement s -> bindInterfaceList(owner, s.implementedInterfaces(), "implement");
            case UnionDeclarationStatement u -> bindInterfaceList(owner, u.implementedInterfaces(), "implement");
            case EnumDeclarationStatement e -> {
                if (e.backingType() != null) {
                    SemanticType resolved = typeResolver.resolve(e.backingType());
                    if (!resolved.isError()) {
                        if (resolved instanceof PrimitiveType pt && pt.isInteger()) {
                            owner.setEnumBackingType(pt);
                        } else {
                            model.diagnostics().error(
                                    "E2062",
                                    e.backingType().pos(),
                                    "Enum backing type must be a primitive integer type (got '" + resolved.displayName() + "')."
                            );
                        }
                    }
                }
                bindInterfaceList(owner, e.implementedInterfaces(), "implement");
            }
            default -> {
            }
        }
    }

    private void bindInterfaceList(CompositeSemanticType owner, List<MarType> ifaceNodes, String verb) {
        for (MarType ifaceAst : ifaceNodes) {
            SemanticType resolved = typeResolver.resolve(ifaceAst);
            if (resolved.isError()) {
                continue;
            }
            if (!(resolved instanceof CompositeSemanticType iface) || !iface.isInterface()) {
                model.diagnostics().error(
                        "E2041",
                        ifaceAst.pos(),
                        "Type '" + owner.name() + "' can only " + verb + " an interface, not '" + resolved.displayName() + "'."
                );
                continue;
            }
            if (owner.isInterface() && (iface == owner || iface.isSubtypeOf(owner))) {
                model.diagnostics().error(
                        "E2040",
                        ifaceAst.pos(),
                        "Cyclic interface inheritance detected involving '" + owner.name() + "' and '" + iface.name() + "'."
                );
                continue;
            }
            if (!owner.addInterface(iface)) {
                model.diagnostics().error(
                        "E2041",
                        ifaceAst.pos(),
                        "Duplicate interface '" + iface.name() + "' in declaration of '" + owner.name() + "'."
                );
            }
        }
    }

    private void bindPermittedSubtypes(CompositeSemanticType owner, List<MarType> permittedNodes, Position ownerPos) {
        if (permittedNodes.isEmpty()) {
            return;
        }
        if (!owner.isSealed()) {
            model.diagnostics().error(
                    "E2042",
                    permittedNodes.getFirst().pos(),
                    "'permits' clause is only allowed on 'sealed' types."
            );
            return;
        }
        for (MarType permAst : permittedNodes) {
            SemanticType resolved = typeResolver.resolve(permAst);
            if (resolved.isError()) {
                continue;
            }
            if (!(resolved instanceof CompositeSemanticType sub) || sub.isAnnotation()) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Invalid permitted subtype '" + resolved.displayName() + "' in '" + owner.name() + "'."
                );
                continue;
            }
            if (owner.isClass() && !sub.isClass()) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Sealed class '" + owner.name() + "' can only permit classes, not '" + sub.name() + "'."
                );
                continue;
            }
            if (sub == owner) {
                model.diagnostics().error(
                        "E2042",
                        permAst.pos(),
                        "Sealed type '" + owner.name() + "' cannot permit itself."
                );
                continue;
            }
            owner.addPermittedSubtype(sub);
        }
    }

    private void validateSealedHierarchies(List<Statement> typeDecls) {
        for (Statement declNode : typeDecls) {
            Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
            if (ownerOpt.isEmpty()) {
                continue;
            }
            CompositeSemanticType sub = ownerOpt.get();

            if (sub.superClass().isPresent()) {
                checkSealedParent(sub, sub.superClass().get());
            }
            for (CompositeSemanticType iface : sub.interfaces()) {
                checkSealedParent(sub, iface);
            }
            if (sub.isSealed()) {
                for (CompositeSemanticType permitted : sub.permittedSubtypes()) {
                    boolean directlyExtends = permitted.superClass().map(s -> s == sub).orElse(false)
                            || permitted.interfaces().contains(sub);
                    if (!directlyExtends) {
                        model.diagnostics().error(
                                "E2042",
                                sub.declarationPos(),
                                "Permitted subtype '" + permitted.name() + "' does not directly extend or implement sealed type '"
                                        + sub.name() + "'."
                        );
                    }
                }
            }
        }
    }

    private void checkSealedParent(CompositeSemanticType sub, CompositeSemanticType parent) {
        if (!parent.isSealed()) {
            return;
        }
        List<CompositeSemanticType> permitted = parent.permittedSubtypes();
        if (!permitted.isEmpty()) {
            if (!permitted.contains(sub)) {
                model.diagnostics().error(
                        "E2042",
                        sub.declarationPos(),
                        "Type '" + sub.name() + "' is not permitted to extend or implement sealed type '" + parent.name() + "'."
                );
            }
        } else if (!sub.ownerModule().equals(parent.ownerModule())) {
            model.diagnostics().error(
                    "E2042",
                    sub.declarationPos(),
                    "Type '" + sub.name() + "' cannot extend or implement sealed type '" + parent.name()
                            + "' declared in another module without a 'permits' clause."
            );
        }
    }

    // ==================== Passo 2: Members ====================

    private void collectAnnotationFields(AnnotationDeclarationStatement annoDecl) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(annoDecl);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        for (VariableDeclarationStatement fieldDecl : annoDecl.fields()) {
            Set<TokenType> mods = fieldDecl.modifiers();
            validateMemberAccessModifiers(mods, fieldDecl.pos());
            if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_WEAK)
                    || mods.contains(TokenType.KW_EXTERN) || mods.contains(TokenType.KW_INLINE)
                    || mods.contains(TokenType.KW_ABSTRACT)) {
                model.diagnostics().error(
                        "E2055",
                        fieldDecl.pos(),
                        "Invalid modifier on field of annotation '" + owner.name() + "'."
                );
            }
            if (isVarType(fieldDecl)) {
                model.diagnostics().error("E2055", fieldDecl.type().pos(), "Annotation fields must declare an explicit type.");
                continue;
            }
            SemanticType fieldType = typeResolver.resolve(fieldDecl.type());
            if (!isAllowedAnnotationFieldType(fieldType)) {
                model.diagnostics().error(
                        "E2055",
                        fieldDecl.type().pos(),
                        "Annotation field type '" + fieldType.displayName()
                                + "' is not supported; use primitives, 'string', or slices of primitives/'string'."
                );
                fieldType = ErrorType.INSTANCE;
            }
            for (VariableDeclarator declarator : fieldDecl.declarators()) {
                Token name = declarator.name();
                FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, mods, name.pos(), owner, false);
                if (!owner.addField(field)) {
                    model.diagnostics().error(
                            "E2031",
                            name.pos(),
                            "Field '" + name.lexeme() + "' is already declared in annotation '" + owner.name() + "'."
                    );
                } else {
                    model.recordFieldDeclaration(declarator, field);
                }
            }
        }
    }

    private static boolean isAllowedAnnotationFieldType(SemanticType type) {
        if (type.isError()) {
            return true;
        }
        if (type instanceof PrimitiveType p && !p.isVoid()) {
            return true;
        }
        if (type == StringSemanticType.INSTANCE) {
            return true;
        }
        if (type instanceof SliceSemanticType(SemanticType elem)) {
            return (elem instanceof PrimitiveType p && !p.isVoid()) || elem == StringSemanticType.INSTANCE;
        }
        return false;
    }


    private void collectEnumDeclaration(EnumDeclarationStatement enumDecl) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(enumDecl);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();
        PrimitiveType backing = owner.enumBackingType();

        // 1. Coleta e valida variantes (nomes únicos, valores constantes inteiros, faixa e unicidade).
        BigInteger nextValue = BigInteger.ZERO;
        Set<BigInteger> usedValues = new HashSet<>();
        List<CompositeSemanticType.EnumVariantInfo> registeredVariants = new ArrayList<>();

        for (int i = 0; i < enumDecl.variants().size(); i++) {
            EnumVariant variant = enumDecl.variants().get(i);
            BigInteger value = nextValue;
            if (variant.explicitValue() != null) {
                Optional<BigInteger> evalOpt = evalCompileTimeInt(variant.explicitValue());
                if (evalOpt.isEmpty()) {
                    model.diagnostics().error(
                            "E2063",
                            variant.explicitValue().pos(),
                            "Explicit value for enum variant '" + variant.name().lexeme()
                                    + "' must be a compile-time integer constant expression."
                    );
                } else {
                    value = evalOpt.get();
                }
            }

            if (!backing.fitsIn(value)) {
                Position errPos = variant.explicitValue() != null ? variant.explicitValue().pos() : variant.pos();
                model.diagnostics().error(
                        "E2063",
                        errPos,
                        "Enum variant '" + variant.name().lexeme() + "' value " + value
                                + " is out of range for backing type '" + backing.displayName() + "'."
                );
            } else if (!usedValues.add(value)) {
                Position errPos = variant.explicitValue() != null ? variant.explicitValue().pos() : variant.pos();
                model.diagnostics().error(
                        "E2063",
                        errPos,
                        "Duplicate value " + value + " for enum variant '" + variant.name().lexeme()
                                + "' in enum '" + owner.name() + "'."
                );
            }
            nextValue = value.add(BigInteger.ONE);

            CompositeSemanticType.EnumVariantInfo info = new CompositeSemanticType.EnumVariantInfo(
                    variant.name().lexeme(), i, value, variant.pos()
            );
            if (!owner.addEnumVariant(info)) {
                model.diagnostics().error(
                        "E2031",
                        variant.pos(),
                        "Duplicate enum variant '" + variant.name().lexeme() + "' in enum '" + owner.name() + "'."
                );
            } else {
                registeredVariants.add(info);
            }
        }

        // 2. Coleta membros do corpo do enum (campos, construtores privados e métodos).
        for (Statement member : enumDecl.members()) {
            switch (member) {
                case VariableDeclarationStatement fieldDecl -> collectCompositeField(owner, fieldDecl);
                case ConstructorDeclarationStatement ctorDecl -> collectCompositeConstructor(owner, ctorDecl);
                case FunctionDeclarationStatement methodDecl -> collectCompositeMethod(owner, methodDecl);
                default -> model.diagnostics().error(
                        "E2036",
                        member.pos(),
                        "Nested type declarations inside '" + owner.name() + "' are not supported yet."
                );
            }
        }

        // 3. Sintetiza métodos embutidos finais do enum (+ toString padrão caso não declarado no corpo).
        synthesizeEnumBuiltInMembers(owner);

        // 4. Coleta sobrescritas de métodos nos corpos individuais de cada variante.
        for (EnumVariant variant : enumDecl.variants()) {
            if (variant.members().isEmpty()) {
                continue;
            }
            Optional<CompositeSemanticType.EnumVariantInfo> infoOpt = owner.resolveEnumVariant(variant.name().lexeme());
            if (infoOpt.isEmpty()) {
                continue;
            }
            collectEnumVariantMembers(owner, variant, infoOpt.get());
        }
    }

    private void synthesizeEnumBuiltInMembers(CompositeSemanticType owner) {
        Set<TokenType> pubMod = Set.of(TokenType.KW_PUBLIC);
        Set<TokenType> pubStaticMod = Set.of(TokenType.KW_PUBLIC, TokenType.KW_STATIC);
        Position pos = owner.declarationPos();

        FunctionSymbol nameFn = new FunctionSymbol(
                "name", new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol ordinalFn = new FunctionSymbol(
                "ordinal", new FunctionSemanticType(PrimitiveType.INT, List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol valueFn = new FunctionSymbol(
                "value", new FunctionSemanticType(owner.enumBackingType(), List.of()), List.of(), pubMod, pos, true
        );
        FunctionSymbol compareToFn = new FunctionSymbol(
                "compareTo", new FunctionSemanticType(PrimitiveType.INT, List.of(owner)), List.of("other"), pubMod, pos, true
        );
        FunctionSymbol equalsFn = new FunctionSymbol(
                "equals", new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(owner)), List.of("other"), pubMod, pos, true
        );
        FunctionSymbol hashCodeFn = new FunctionSymbol(
                "hashCode", new FunctionSemanticType(PrimitiveType.LONG, List.of()), List.of(), pubMod, pos, true
        );

        FunctionSymbol toStringFn = null;
        if (findDeclaredExactInstanceMethod(owner, "toString", List.of()).isEmpty()) {
            toStringFn = new FunctionSymbol(
                    "toString", new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()), List.of(), pubMod, pos, true
            );
            if (owner.addMethod(toStringFn, false)) {
                model.recordMethodOwner(toStringFn, owner, false);
            }
        }

        FunctionSymbol valuesFn = new FunctionSymbol(
                "values", new FunctionSemanticType(new SliceSemanticType(owner), List.of()), List.of(), pubStaticMod, pos, true
        );
        FunctionSymbol valueOfFn = new FunctionSymbol(
                "valueOf", new FunctionSemanticType(owner, List.of(StringSemanticType.INSTANCE)), List.of("name"), pubStaticMod, pos, true
        );

        for (FunctionSymbol instFn : List.of(nameFn, ordinalFn, valueFn, compareToFn, equalsFn, hashCodeFn)) {
            if (owner.addMethod(instFn, false)) {
                model.recordMethodOwner(instFn, owner, false);
            }
        }
        for (FunctionSymbol staticFn : List.of(valuesFn, valueOfFn)) {
            if (owner.addMethod(staticFn, true)) {
                model.recordMethodOwner(staticFn, owner, true);
            }
        }

        owner.setSynthesizedEnumBuiltIns(
                nameFn, ordinalFn, valueFn, compareToFn, equalsFn, hashCodeFn, toStringFn, valuesFn, valueOfFn
        );
    }

    private void collectEnumVariantMembers(
            CompositeSemanticType owner,
            EnumVariant variant,
            CompositeSemanticType.EnumVariantInfo variantInfo
    ) {
        for (Statement member : variant.members()) {
            if (!(member instanceof FunctionDeclarationStatement method)) {
                model.diagnostics().error(
                        "E2065",
                        member.pos(),
                        "Enum variant '" + variant.name().lexeme() + "' can only declare methods."
                );
                continue;
            }
            Set<TokenType> mods = method.modifiers();
            Position namePos = method.name().pos();
            String name = method.name().lexeme();
            validateMemberAccessModifiers(mods, namePos);

            if (mods.contains(TokenType.KW_STATIC) || mods.contains(TokenType.KW_ABSTRACT)
                    || mods.contains(TokenType.KW_EXTERN)) {
                model.diagnostics().error(
                        "E2065",
                        namePos,
                        "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                + "' cannot be 'static', 'abstract', or 'extern'."
                );
            }
            if (method.body() == null) {
                model.diagnostics().error(
                        "E2005",
                        namePos,
                        "Method '" + name + "' in enum variant '" + variant.name().lexeme() + "' must have a body."
                );
            }

            SemanticType returnType = typeResolver.resolve(method.returnType());
            ResolvedParams resolved = resolveParameters(name, method.parameters(), false);
            FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());

            if (isFinalEnumBuiltIn(owner, name, signature, false)) {
                model.diagnostics().error(
                        "E2064",
                        namePos,
                        "Built-in enum method '" + name + "' cannot be overridden; only 'toString()' is overridable."
                );
                continue;
            }

            FunctionSymbol symbol = new FunctionSymbol(name, signature, resolved.names(), mods, namePos, method.body() != null);
            Optional<AnnotationUse> overrideAnno = findAnnotation(method.annotations(), "Override");

            // Verifica correspondência com método do enum ou das superinterfaces.
            FunctionSymbol matchingBase = null;
            for (FunctionSymbol base : owner.resolveInstanceMethodsInHierarchy(name)) {
                if (!base.modifiers().contains(TokenType.KW_PRIVATE) && base.hasSameParameterSignature(symbol)) {
                    matchingBase = base;
                    break;
                }
            }

            if (matchingBase == null) {
                if (overrideAnno.isPresent()) {
                    model.diagnostics().error(
                            "E2052",
                            overrideAnno.get().pos(),
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' is marked '@Override' but does not override any method of '" + owner.name() + "'."
                    );
                } else if (!mods.contains(TokenType.KW_PRIVATE)) {
                    model.diagnostics().error(
                            "E2065",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' does not override any method of enum '" + owner.name()
                                    + "' or its interfaces; declare it 'private' or add it to the enum."
                    );
                }
            } else {
                if (!TypeCompatibility.isCovariantReturnCompatible(returnType, matchingBase.signature().returnType())) {
                    model.diagnostics().error(
                            "E2049",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' has incompatible return type '" + returnType.displayName()
                                    + "' (expected '" + matchingBase.signature().returnType().displayName() + "')."
                    );
                }
                if (accessLevelRank(mods) < accessLevelRank(matchingBase.modifiers())) {
                    model.diagnostics().error(
                            "E2050",
                            namePos,
                            "Method '" + name + "' in enum variant '" + variant.name().lexeme()
                                    + "' cannot reduce the visibility of '" + matchingBase.name() + "'."
                    );
                }
            }

            if (!variantInfo.addMethodOverride(symbol)) {
                model.diagnostics().error(
                        "E2010",
                        namePos,
                        "Method '" + name + "' with signature '" + signature.displayName()
                                + "' is already declared in enum variant '" + variant.name().lexeme() + "'."
                );
                continue;
            }
            model.recordSymbol(method, symbol);
            model.recordMethodOwner(symbol, owner, false);
            model.recordVariantMethodOwner(method, variantInfo);
        }
    }

    private static boolean isFinalEnumBuiltIn(
            CompositeSemanticType owner,
            String name,
            FunctionSemanticType sig,
            boolean isStatic
    ) {
        if (sig.variadic()) {
            return false;
        }
        List<SemanticType> params = sig.parameterTypes();
        if (isStatic) {
            return ("values".equals(name) && params.isEmpty())
                    || ("valueOf".equals(name) && params.size() == 1 && params.getFirst() == StringSemanticType.INSTANCE);
        }
        return switch (name) {
            case "name", "ordinal", "value", "hashCode" -> params.isEmpty();
            case "compareTo" -> params.size() == 1 && params.getFirst().equals(owner);
            case "equals" -> params.size() == 1
                    && (params.getFirst().equals(owner) || params.getFirst() == ObjectSemanticType.INSTANCE);
            default -> false;
        };
    }

    private Optional<BigInteger> evalCompileTimeInt(Expression expr) {
        if (expr instanceof LiteralExpression lit) {
            LiteralDecoder.DecodeResult res = LiteralDecoder.decode(lit.token(), new com.mar.compiler.semantic.diagnostic.DiagnosticBag());
            if (res.decoded() instanceof com.mar.compiler.semantic.model.DecodedLiteral.IntLiteral(BigInteger value)) {
                return Optional.of(value);
            }
            return Optional.empty();
        }
        if (expr instanceof UnaryExpression u) {
            Optional<BigInteger> inner = evalCompileTimeInt(u.operand());
            if (inner.isEmpty()) {
                return Optional.empty();
            }
            return switch (u.operator().type()) {
                case PLUS -> inner;
                case DASH -> Optional.of(inner.get().negate());
                case BIT_NOT -> Optional.of(inner.get().not());
                default -> Optional.empty();
            };
        }
        if (expr instanceof BinaryExpression b) {
            Optional<BigInteger> l = evalCompileTimeInt(b.left());
            Optional<BigInteger> r = evalCompileTimeInt(b.right());
            if (l.isEmpty() || r.isEmpty()) {
                return Optional.empty();
            }
            BigInteger lv = l.get();
            BigInteger rv = r.get();
            return switch (b.operator().type()) {
                case PLUS -> Optional.of(lv.add(rv));
                case DASH -> Optional.of(lv.subtract(rv));
                case STAR -> Optional.of(lv.multiply(rv));
                case SLASH -> rv.signum() == 0 ? Optional.empty() : Optional.of(lv.divide(rv));
                case PERCENT -> rv.signum() == 0 ? Optional.empty() : Optional.of(lv.remainder(rv));
                case AMPERSAND -> Optional.of(lv.and(rv));
                case BAR -> Optional.of(lv.or(rv));
                case XOR -> Optional.of(lv.xor(rv));
                case BIT_LSHIFT -> (rv.signum() < 0 || rv.compareTo(BigInteger.valueOf(128)) > 0)
                        ? Optional.empty() : Optional.of(lv.shiftLeft(rv.intValue()));
                case BIT_RSHIFT -> (rv.signum() < 0 || rv.compareTo(BigInteger.valueOf(128)) > 0)
                        ? Optional.empty() : Optional.of(lv.shiftRight(rv.intValue()));
                default -> Optional.empty();
            };
        }
        return Optional.empty();
    }

    private void collectCompositeMembers(Statement declNode, List<Statement> members) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();

        for (Statement member : members) {
            switch (member) {
                case VariableDeclarationStatement fieldDecl -> collectCompositeField(owner, fieldDecl);
                case ConstructorDeclarationStatement ctorDecl -> collectCompositeConstructor(owner, ctorDecl);
                case FunctionDeclarationStatement methodDecl -> collectCompositeMethod(owner, methodDecl);
                default -> model.diagnostics().error(
                        "E2036",
                        member.pos(),
                        "Nested type declarations inside '" + owner.name() + "' are not supported yet."
                );
            }
        }

        if (owner.isRecord()) {
            synthesizeRecordMembers(owner);
        }
    }

    private void synthesizeRecordMembers(CompositeSemanticType owner) {
        List<FieldSymbol> components = owner.instanceFields();

        // 1. Accessor methods: <type> <fieldName>() (unless overridden by user).
        for (FieldSymbol comp : components) {
            Optional<FunctionSymbol> userAccessor = findDeclaredExactInstanceMethod(owner, comp.name(), List.of());
            if (userAccessor.isPresent()) {
                SemanticType userRet = userAccessor.get().signature().returnType();
                if (!TypeCompatibility.isCovariantReturnCompatible(userRet, comp.type())) {
                    model.diagnostics().error(
                            "E2061",
                            userAccessor.get().declarationPos(),
                            "Record accessor '" + comp.name() + "()' in '" + owner.name()
                                    + "' must return '" + comp.type().displayName()
                                    + "' (got '" + userRet.displayName() + "')."
                    );
                }
            } else {
                Set<TokenType> accMods = owner.recordComponentAccessorModifiers(comp);
                FunctionSymbol accessor = new FunctionSymbol(
                        comp.name(),
                        new FunctionSemanticType(comp.type(), List.of()),
                        List.of(),
                        accMods,
                        comp.declarationPos(),
                        true
                );
                if (owner.addMethod(accessor, false)) {
                    model.recordMethodOwner(accessor, owner, false);
                    owner.registerSynthesizedAccessor(accessor, comp);
                }
            }
        }

        // 2. Canonical constructor: Owner(T1 f1, T2 f2, ...) (unless already declared by user).
        List<SemanticType> compTypes = new ArrayList<>(components.size());
        List<String> compNames = new ArrayList<>(components.size());
        for (FieldSymbol comp : components) {
            compTypes.add(comp.type());
            compNames.add(comp.name());
        }
        boolean hasCanonicalCtor = owner.constructors().stream()
                .anyMatch(c -> !c.isVariadic() && c.signature().parameterTypes().equals(compTypes));
        if (!hasCanonicalCtor) {
            FunctionSymbol canonicalCtor = new FunctionSymbol(
                    owner.name(),
                    new FunctionSemanticType(PrimitiveType.VOID, compTypes, false),
                    compNames,
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addConstructor(canonicalCtor)) {
                model.recordConstructorOwner(canonicalCtor, owner);
                owner.setSynthesizedCanonicalConstructor(canonicalCtor);
            }
        }

        // 3. Structural equals(Owner other) (unless user declared equals(Owner) or equals(object)).
        boolean hasEquals = findDeclaredExactInstanceMethod(owner, "equals", List.of(owner)).isPresent()
                || findDeclaredExactInstanceMethod(owner, "equals", List.of(ObjectSemanticType.INSTANCE)).isPresent();
        if (!hasEquals) {
            FunctionSymbol eqSym = new FunctionSymbol(
                    "equals",
                    new FunctionSemanticType(PrimitiveType.BOOLEAN, List.of(owner)),
                    List.of("other"),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(eqSym, false)) {
                model.recordMethodOwner(eqSym, owner, false);
                owner.setSynthesizedEquals(eqSym);
            }
        }

        // 4. Structural hashCode() (unless overridden by user).
        if (findDeclaredExactInstanceMethod(owner, "hashCode", List.of()).isEmpty()) {
            FunctionSymbol hashSym = new FunctionSymbol(
                    "hashCode",
                    new FunctionSemanticType(PrimitiveType.LONG, List.of()),
                    List.of(),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(hashSym, false)) {
                model.recordMethodOwner(hashSym, owner, false);
                owner.setSynthesizedHashCode(hashSym);
            }
        }

        // 5. Structural toString() (unless overridden by user).
        if (findDeclaredExactInstanceMethod(owner, "toString", List.of()).isEmpty()) {
            FunctionSymbol strSym = new FunctionSymbol(
                    "toString",
                    new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                    List.of(),
                    Set.of(TokenType.KW_PUBLIC),
                    owner.declarationPos(),
                    true
            );
            if (owner.addMethod(strSym, false)) {
                model.recordMethodOwner(strSym, owner, false);
                owner.setSynthesizedToString(strSym);
            }
        }
    }

    private void collectCompositeField(CompositeSemanticType owner, VariableDeclarationStatement decl) {
        Set<TokenType> modifiers = decl.modifiers();
        validateMemberAccessModifiers(modifiers, decl.pos());

        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);

        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_INLINE)
                || modifiers.contains(TokenType.KW_ABSTRACT)) {
            model.diagnostics().error("E2031", decl.pos(), "Fields cannot be declared 'extern', 'inline', or 'abstract'.");
        }

        if (owner.isInterface()) {
            if (!isStatic) {
                model.diagnostics().error(
                        "E2044",
                        decl.pos(),
                        "Interface '" + owner.name() + "' cannot declare non-static instance fields."
                );
                return;
            }
            if (!isConst) {
                model.diagnostics().error(
                        "E2044",
                        decl.pos(),
                        "Static fields in interface '" + owner.name() + "' must be 'const'."
                );
            }
        }

        if (isVarType(decl)) {
            model.diagnostics().error("E2031", decl.type().pos(), "Fields cannot use 'var'; declare an explicit type.");
            return;
        }

        SemanticType fieldType = typeResolver.resolve(decl.type());
        if (fieldType.isVoid()) {
            model.diagnostics().error("E2015", decl.type().pos(), "Field cannot have type 'void'.");
            fieldType = ErrorType.INSTANCE;
        }
        if (isWeak && !isWeakCompatible(fieldType)) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        boolean isRecordComponent = owner.isRecord() && !isStatic;
        boolean isEnumInstanceField = owner.isEnum() && !isStatic;
        Set<TokenType> effectiveFieldMods = modifiers;
        Set<TokenType> recordAccessorMods = Set.of(TokenType.KW_PUBLIC);
        if (isEnumInstanceField) {
            EnumSet<TokenType> enumMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            enumMods.add(TokenType.KW_CONST);
            effectiveFieldMods = enumMods;
        }
        if (isRecordComponent) {
            EnumSet<TokenType> accMods = EnumSet.noneOf(TokenType.class);
            for (TokenType mod : modifiers) {
                if (ACCESS_MODIFIERS.contains(mod)) {
                    accMods.add(mod);
                }
            }
            if (accMods.isEmpty()) {
                accMods.add(TokenType.KW_PUBLIC);
            }
            recordAccessorMods = accMods;

            EnumSet<TokenType> backingMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            backingMods.removeAll(ACCESS_MODIFIERS);
            backingMods.add(TokenType.KW_PRIVATE);
            backingMods.add(TokenType.KW_CONST);
            effectiveFieldMods = backingMods;
        }

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (isRecordComponent && ("equals".equals(name.lexeme())
                    || "hashCode".equals(name.lexeme()) || "toString".equals(name.lexeme()))) {
                model.diagnostics().error(
                        "E2061",
                        name.pos(),
                        "Record component cannot be named '" + name.lexeme() + "'."
                );
            }
            if (isConst && isStatic && declarator.initializer() == null) {
                model.diagnostics().error("E2017", name.pos(), "Static constant field '" + name.lexeme() + "' must be initialized.");
            }
            if (owner.isEnum() && owner.resolveEnumVariant(name.lexeme()).isPresent()) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' conflicts with enum variant of the same name in '" + owner.name() + "'."
                );
                continue;
            }
            FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, effectiveFieldMods, name.pos(), owner, isStatic);
            if (!owner.addField(field)) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' is already declared in '" + owner.name() + "'."
                );
            } else {
                model.recordFieldDeclaration(declarator, field);
                if (isRecordComponent) {
                    owner.setRecordComponentAccessorModifiers(field, recordAccessorMods);
                }
                if (declarator.initializer() != null) {
                    model.markFieldHasDefault(field);
                }
            }
            if (!isStatic && declarator.initializer() != null) {
                owner.markHasInstanceFieldInitializers();
            }
        }
    }

    private void collectCompositeConstructor(CompositeSemanticType owner, ConstructorDeclarationStatement ctor) {
        if (owner.isInterface()) {
            model.diagnostics().error(
                    "E2043",
                    ctor.pos(),
                    "Interface '" + owner.name() + "' cannot declare constructors."
            );
            return;
        }

        Set<TokenType> modifiers = ctor.modifiers();
        validateMemberAccessModifiers(modifiers, ctor.pos());

        if (modifiers.contains(TokenType.KW_STATIC) || modifiers.contains(TokenType.KW_EXTERN)
                || modifiers.contains(TokenType.KW_ABSTRACT)) {
            model.diagnostics().error("E2032", ctor.pos(), "Constructors cannot be 'static', 'extern', or 'abstract'.");
        }

        Set<TokenType> effectiveCtorMods = modifiers;
        if (owner.isEnum()) {
            if (modifiers.contains(TokenType.KW_PUBLIC) || modifiers.contains(TokenType.KW_PROTECTED)
                    || modifiers.contains(TokenType.KW_FAMILY) || modifiers.contains(TokenType.KW_INTERNAL)) {
                model.diagnostics().error(
                        "E2032",
                        ctor.pos(),
                        "Constructors in enum '" + owner.name() + "' cannot have public/protected/family/internal visibility; they are implicitly private."
                );
            }
            EnumSet<TokenType> privMods = modifiers.isEmpty()
                    ? EnumSet.noneOf(TokenType.class)
                    : EnumSet.copyOf(modifiers);
            privMods.removeAll(ACCESS_MODIFIERS);
            privMods.add(TokenType.KW_PRIVATE);
            effectiveCtorMods = privMods;
        }

        ResolvedParams resolved = resolveParameters(owner.name(), ctor.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(PrimitiveType.VOID, resolved.types(), resolved.variadic());
        FunctionSymbol symbol = new FunctionSymbol(
                owner.name(),
                signature,
                resolved.names(),
                effectiveCtorMods,
                ctor.name().pos(),
                true
        );

        if (!owner.addConstructor(symbol)) {
            model.diagnostics().error(
                    "E2032",
                    ctor.name().pos(),
                    "Duplicate constructor '" + owner.name() + "' with the same parameter types."
            );
            return;
        }

        model.recordSymbol(ctor, symbol);
        model.recordConstructorOwner(symbol, owner);
    }

    private void collectCompositeMethod(CompositeSemanticType owner, FunctionDeclarationStatement method) {
        Set<TokenType> rawMods = method.modifiers();
        validateMemberAccessModifiers(rawMods, method.name().pos());

        String name = method.name().lexeme();
        Position namePos = method.name().pos();
        boolean isStatic = rawMods.contains(TokenType.KW_STATIC);
        boolean hasBody = method.body() != null;

        Set<TokenType> effectiveMods = rawMods.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(rawMods);
        if (owner.isInterface()) {
            if (!hasAnyAccessModifier(effectiveMods)) {
                effectiveMods.add(TokenType.KW_PUBLIC);
            }
            if (!hasBody && !isStatic) {
                effectiveMods.add(TokenType.KW_ABSTRACT);
            }
            if (effectiveMods.contains(TokenType.KW_PROTECTED) || effectiveMods.contains(TokenType.KW_FAMILY)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Interface method '" + name + "' cannot be 'protected' or 'family'."
                );
            }
        }

        boolean isAbstract = effectiveMods.contains(TokenType.KW_ABSTRACT);

        if (effectiveMods.contains(TokenType.KW_EXTERN)) {
            model.diagnostics().error("E2002", namePos, "Methods inside '" + owner.name() + "' cannot be 'extern'.");
        }

        if (isAbstract) {
            if (!owner.isAbstract() && !owner.isEnum()) {
                model.diagnostics().error(
                        "E2046",
                        namePos,
                        "Abstract method '" + name + "' can only be declared in an abstract class, interface, or enum."
                );
            }
            if (hasBody) {
                model.diagnostics().error(
                        "E2045",
                        namePos,
                        "Abstract method '" + name + "' in '" + owner.name() + "' cannot have a body."
                );
            }
            if (isStatic || effectiveMods.contains(TokenType.KW_PRIVATE)) {
                model.diagnostics().error(
                        "E2047",
                        namePos,
                        "Abstract method '" + name + "' cannot be 'static' or 'private'."
                );
            }
        } else if (!hasBody) {
            model.diagnostics().error("E2005", namePos, "Method '" + name + "' in '" + owner.name() + "' must have a body.");
        }

        SemanticType returnType = typeResolver.resolve(method.returnType());
        ResolvedParams resolved = resolveParameters(name, method.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());
        if (owner.isEnum() && isFinalEnumBuiltIn(owner, name, signature, isStatic)) {
            model.diagnostics().error(
                    "E2064",
                    namePos,
                    "Built-in enum method '" + name + "' cannot be overridden; only 'toString()' is overridable."
            );
            return;
        }
        if (owner.isEnum() && !isStatic && "toString".equals(name) && !signature.variadic()
                && signature.parameterTypes().isEmpty() && !returnType.isError()
                && returnType != StringSemanticType.INSTANCE) {
            model.diagnostics().error(
                    "E2049",
                    namePos,
                    "Overridden 'toString()' in enum '" + owner.name() + "' must return 'string'."
            );
        }
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                resolved.names(),
                effectiveMods,
                namePos,
                hasBody
        );

        Optional<AnnotationUse> overrideAnno = findAnnotation(method.annotations(), "Override");
        if (overrideAnno.isPresent()) {
            if (isStatic) {
                model.diagnostics().error(
                        "E2052",
                        overrideAnno.get().pos(),
                        "'@Override' cannot be applied to static method '" + name + "'."
                );
            } else {
                overrideMarkedMethods.put(symbol, overrideAnno.get().pos());
            }
        }

        if (!owner.addMethod(symbol, isStatic)) {
            model.diagnostics().error(
                    "E2010",
                    namePos,
                    "Method '" + name + "' with signature '" + signature.displayName()
                            + "' is already declared in '" + owner.name() + "'."
            );
            return;
        }

        model.recordSymbol(method, symbol);
        model.recordMethodOwner(symbol, owner, isStatic);
    }

    // ==================== Passo 2.5: Override & Abstract Contract Checks ====================

    private void validateTypeContracts(Statement declNode) {
        Optional<CompositeSemanticType> ownerOpt = getRegisteredComposite(declNode);
        if (ownerOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType owner = ownerOpt.get();
        if (owner.isAnnotation()) {
            return;
        }

        // 1. Checa cada método de instância declarado contra métodos herdados (retorno, visibilidade, @Override).
        for (FunctionSymbol method : owner.allDeclaredInstanceMethods()) {
            List<FunctionSymbol> inheritedMatches = owner.findAllInheritedInstanceMethods(method);
            Position overrideAnnoPos = overrideMarkedMethods.get(method);

            if (inheritedMatches.isEmpty()) {
                boolean overridesRecordComponent = owner.isRecord()
                        && !method.isVariadic()
                        && method.signature().parameterTypes().isEmpty()
                        && owner.resolveField(method.name()).filter(f -> !f.isStatic()).isPresent();
                if (overrideAnnoPos != null && !isBuiltInObjectMethod(owner, method) && !overridesRecordComponent) {
                    model.diagnostics().error(
                            "E2052",
                            overrideAnnoPos,
                            "Method '" + method.name() + "' in '" + owner.name()
                                    + "' is marked '@Override' but does not override any superclass or interface method."
                    );
                }
            } else {
                for (FunctionSymbol base : inheritedMatches) {
                    if (base.modifiers().contains(TokenType.KW_PRIVATE)) {
                        continue;
                    }
                    if (!TypeCompatibility.isCovariantReturnCompatible(
                            method.signature().returnType(),
                            base.signature().returnType()
                    )) {
                        model.diagnostics().error(
                                "E2049",
                                method.declarationPos(),
                                "Method '" + method.name() + "' in '" + owner.name()
                                        + "' has incompatible return type '" + method.signature().returnType().displayName()
                                        + "' (expected '" + base.signature().returnType().displayName() + "' or subtype)."
                        );
                    }
                    if (accessLevelRank(method.modifiers()) < accessLevelRank(base.modifiers())) {
                        model.diagnostics().error(
                                "E2050",
                                method.declarationPos(),
                                "Method '" + method.name() + "' in '" + owner.name()
                                        + "' cannot reduce the visibility of inherited method '" + base.name() + "'."
                        );
                    }
                }
            }

            // Conflito com método estático herdado de mesma assinatura.
            if (owner.superClass().isPresent()) {
                for (FunctionSymbol staticBase : owner.superClass().get().resolveStaticMethodsInHierarchy(method.name())) {
                    if (staticBase.hasSameParameterSignature(method)) {
                        model.diagnostics().error(
                                "E2051",
                                method.declarationPos(),
                                "Instance method '" + method.name() + "' in '" + owner.name()
                                        + "' cannot override static method with the same signature."
                        );
                    }
                }
            }
        }

        // 2. Checa se método estático tenta ocultar método de instância herdado com mesma assinatura.
        if (owner.superClass().isPresent()) {
            for (FunctionSymbol staticMethod : owner.allDeclaredStaticMethods()) {
                for (FunctionSymbol instBase : owner.superClass().get().resolveInstanceMethodsInHierarchy(staticMethod.name())) {
                    if (!instBase.modifiers().contains(TokenType.KW_PRIVATE)
                            && instBase.hasSameParameterSignature(staticMethod)) {
                        model.diagnostics().error(
                                "E2051",
                                staticMethod.declarationPos(),
                                "Static method '" + staticMethod.name() + "' in '" + owner.name()
                                        + "' cannot hide instance method with the same signature."
                        );
                    }
                }
            }
        }

        // 3. Valida conflitos entre métodos default de interfaces não relacionadas (E2058).
        List<FunctionSymbol> conflictedInterfaceSignatures = new ArrayList<>();
        Map<String, List<FunctionSymbol>> allIfaceMethods = new LinkedHashMap<>();
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) {
                    addUniqueSignature(allIfaceMethods, m);
                }
            }
        }
        for (List<FunctionSymbol> group : allIfaceMethods.values()) {
            for (FunctionSymbol sig : group) {
                if (owner.declaresOwnNonPrivateInstanceMethod(sig) || owner.hasConcreteClassOrValueMethod(sig)) {
                    continue;
                }
                List<CompositeSemanticType.InterfaceMethodCandidate> maxSpecific =
                        owner.findMaximallySpecificInterfaceMethods(sig);
                if (maxSpecific.size() > 1) {
                    boolean hasConcreteDefault = maxSpecific.stream()
                            .anyMatch(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT));
                    if (hasConcreteDefault) {
                        conflictedInterfaceSignatures.add(sig);
                        String ifaceNames = String.join(
                                ", ",
                                maxSpecific.stream().map(c -> "'" + c.declaringInterface().name() + "'").toList()
                        );
                        model.diagnostics().error(
                                "E2058",
                                owner.declarationPos(),
                                "Type '" + owner.name() + "' inherits conflicting interface methods for '"
                                        + sig.name() + "(" + formatParamTypes(sig.signature())
                                        + ")' from unrelated interfaces " + ifaceNames
                                        + "; override the method explicitly to resolve the ambiguity."
                        );
                    }
                }
            }
        }

        // 4. Se o tipo for concreto (não abstract e não interface), todos os métodos abstratos devem ser implementados.
        if (!owner.isAbstract()) {
            Map<String, List<FunctionSymbol>> requiredAbstracts = new LinkedHashMap<>();
            if (owner.isEnum()) {
                for (FunctionSymbol m : owner.allDeclaredInstanceMethods()) {
                    if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                        addUniqueSignature(requiredAbstracts, m);
                    }
                }
            }
            collectInheritedAbstractMethods(owner, requiredAbstracts);

            for (List<FunctionSymbol> group : requiredAbstracts.values()) {
                for (FunctionSymbol abstractReq : group) {
                    boolean alreadyConflicted = conflictedInterfaceSignatures.stream()
                            .anyMatch(c -> c.name().equals(abstractReq.name()) && c.hasSameParameterSignature(abstractReq));
                    if (alreadyConflicted) {
                        continue;
                    }
                    boolean implementedAtTypeLevel = false;
                    for (FunctionSymbol candidate : owner.resolveInstanceMethodsInHierarchy(abstractReq.name())) {
                        if (candidate.hasSameParameterSignature(abstractReq)
                                && !candidate.modifiers().contains(TokenType.KW_ABSTRACT)) {
                            implementedAtTypeLevel = true;
                            break;
                        }
                    }
                    if (implementedAtTypeLevel) {
                        continue;
                    }
                    if (owner.isEnum() && !owner.enumVariants().isEmpty()) {
                        for (CompositeSemanticType.EnumVariantInfo variant : owner.enumVariants()) {
                            if (variant.findMethodOverride(abstractReq).isEmpty()) {
                                model.diagnostics().error(
                                        "E2048",
                                        variant.declarationPos(),
                                        "Enum variant '" + variant.name() + "' of '" + owner.name()
                                                + "' must implement abstract method '"
                                                + abstractReq.name() + "(" + formatParamTypes(abstractReq.signature()) + ")'."
                                );
                            }
                        }
                    } else {
                        model.diagnostics().error(
                                "E2048",
                                owner.declarationPos(),
                                "Concrete type '" + owner.name() + "' must implement abstract method '"
                                        + abstractReq.name() + "(" + formatParamTypes(abstractReq.signature()) + ")'."
                        );
                    }
                }
            }
        }
    }

    private void collectInheritedAbstractMethods(
            CompositeSemanticType owner,
            Map<String, List<FunctionSymbol>> out
    ) {
        CompositeSemanticType cur = owner.superClass().orElse(null);
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.allDeclaredInstanceMethods()) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    addUniqueSignature(out, m);
                }
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    addUniqueSignature(out, m);
                }
            }
        }
    }

    private static void addUniqueSignature(Map<String, List<FunctionSymbol>> map, FunctionSymbol fn) {
        List<FunctionSymbol> list = map.computeIfAbsent(fn.name(), _ -> new ArrayList<>());
        for (FunctionSymbol existing : list) {
            if (existing.hasSameParameterSignature(fn)) {
                return;
            }
        }
        list.add(fn);
    }

    private static boolean isBuiltInObjectMethod(CompositeSemanticType owner, FunctionSymbol fn) {
        if (fn.isVariadic()) {
            return false;
        }
        List<SemanticType> params = fn.signature().parameterTypes();
        return switch (fn.name()) {
            case "toString" -> params.isEmpty() && fn.signature().returnType() == StringSemanticType.INSTANCE;
            case "hashCode" -> params.isEmpty() && fn.signature().returnType() == PrimitiveType.LONG;
            case "equals" -> params.size() == 1
                    && fn.signature().returnType() == PrimitiveType.BOOLEAN
                    && (params.getFirst().equals(owner) || params.getFirst() == ObjectSemanticType.INSTANCE);
            default -> false;
        };
    }

    private static int accessLevelRank(Set<TokenType> mods) {
        if (mods.contains(TokenType.KW_PRIVATE)) return 0;
        if (mods.contains(TokenType.KW_INTERNAL)) return 1;
        if (mods.contains(TokenType.KW_PROTECTED)) return 2;
        if (mods.contains(TokenType.KW_FAMILY)) return 3;
        return 4; // public (explicit or default)
    }

    private static String formatParamTypes(FunctionSemanticType sig) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sig.parameterTypes().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(sig.parameterTypes().get(i).displayName());
        }
        return sb.toString();
    }

    // ==================== Passo 3: Layouts ====================

    private void computeAllCompositeLayouts() {
        Map<CompositeSemanticType, Integer> state = new IdentityHashMap<>(); // 0=unvisited, 1=visiting, 2=done
        for (CompositeSemanticType composite : model.declaredTypes()) {
            computeLayoutDfs(composite, state);
        }
    }

    private void computeLayoutDfs(CompositeSemanticType composite, Map<CompositeSemanticType, Integer> state) {
        int current = state.getOrDefault(composite, 0);
        if (current == 2) {
            return;
        }
        if (current == 1) {
            composite.markLayoutInvalid();
            return;
        }

        state.put(composite, 1);

        if (composite.isClass() && composite.superClass().isPresent()) {
            CompositeSemanticType superCls = composite.superClass().get();
            if (superCls.ownerModule().equals(model.moduleId())) {
                computeLayoutDfs(superCls, state);
            }
            if (superCls.isLayoutInvalid()) {
                composite.markLayoutInvalid();
            }
        }

        for (FieldSymbol field : composite.instanceFields()) {
            if (field.type() instanceof CompositeSemanticType nested && nested.isValueType() && !nested.isEnum()) {
                if (state.getOrDefault(nested, 0) == 1) {
                    model.diagnostics().error(
                            "E2033",
                            field.declarationPos(),
                            "Cyclic by-value field dependency between '" + composite.name() + "' and '" + nested.name()
                                    + "'; use a pointer ('" + nested.name() + "*') or managed reference ('" + nested.name() + "^')."
                    );
                    composite.markLayoutInvalid();
                    nested.markLayoutInvalid();
                } else if (nested.ownerModule().equals(model.moduleId())) {
                    computeLayoutDfs(nested, state);
                    if (nested.isLayoutInvalid()) {
                        composite.markLayoutInvalid();
                    }
                }
            }
        }

        if (!composite.isLayoutInvalid()) {
            model.layout().computeCompositeLayout(composite);
        }
        state.put(composite, 2);
    }

    // ==================== Passo 4: Top-Level Functions & Globals ====================

    private void collectFunction(FunctionDeclarationStatement fn) {
        Set<TokenType> modifiers = fn.modifiers();
        String name = fn.name().lexeme();
        Position namePos = fn.name().pos();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isInline = modifiers.contains(TokenType.KW_INLINE);

        validateTopLevelModifiers(modifiers, namePos, isExtern);
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", namePos, "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }

        Optional<AnnotationUse> overrideAnno = findAnnotation(fn.annotations(), "Override");
        if (overrideAnno.isPresent()) {
            model.diagnostics().error(
                    "E2052",
                    overrideAnno.get().pos(),
                    "'@Override' can only be applied to instance methods inside types."
            );
        }

        if (isExtern) {
            if (fn.body() != null) {
                model.diagnostics().error("E2002", namePos, "Extern function '" + name + "' cannot have a body.");
            }
            if (isInline) {
                model.diagnostics().error("E2003", namePos, "Extern function '" + name + "' cannot be 'inline'.");
            }
        } else if (fn.body() == null) {
            model.diagnostics().error("E2005", namePos, "Non-extern function '" + name + "' must have a body.");
        }

        SemanticType returnType = typeResolver.resolve(fn.returnType());
        if (isExtern && !TypeCompatibility.isCApiCompatible(returnType, true, false)) {
            model.diagnostics().error(
                    "E2006",
                    fn.returnType().pos(),
                    "Extern function return type '" + returnType.displayName() + "' is not compatible with the C ABI."
            );
        }

        ResolvedParams resolved = resolveParameters(name, fn.parameters(), isExtern);
        FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                resolved.names(),
                modifiers,
                namePos,
                fn.body() != null
        );

        List<FunctionSymbol> existing = model.moduleScope().resolveLocalFunctions(name);
        if (isExtern && !existing.isEmpty()) {
            model.diagnostics().error(
                    "E2009",
                    namePos,
                    "Cannot overload extern function '" + name + "'; C linkage requires unique symbol names."
            );
            return;
        }
        if (!isExtern && existing.stream().anyMatch(FunctionSymbol::isExtern)) {
            model.diagnostics().error(
                    "E2009",
                    namePos,
                    "Function '" + name + "' conflicts with an extern function of the same name."
            );
            return;
        }

        if ("main".equals(name)) {
            if (!existing.isEmpty()) {
                model.diagnostics().error(
                        "E2011",
                        namePos,
                        "Entry-point function 'main' cannot be overloaded or redeclared."
                );
                return;
            }
            if (isExtern) {
                model.diagnostics().error("E2013", namePos, "Entry-point function 'main' cannot be 'extern'.");
            }
            if (!TypeCompatibility.isValidMainSignature(signature)) {
                model.diagnostics().error(
                        "E2012",
                        namePos,
                        "Invalid 'main' signature '" + signature.displayName()
                                + "'. Allowed forms: int main(), void main(), int main(string[] args), void main(string[] args)."
                );
            } else {
                model.setMainFunction(symbol);
            }
        }

        if (!model.moduleScope().declareFunction(symbol)) {
            model.diagnostics().error(
                    "E2010",
                    namePos,
                    "Function '" + name + "' with signature '" + signature.displayName() + "' is already declared."
            );
            return;
        }

        model.recordSymbol(fn, symbol);
    }

    private record ResolvedParams(List<SemanticType> types, List<String> names, boolean variadic) {
    }

    private ResolvedParams resolveParameters(String fnName, List<Parameter> rawParams, boolean isExtern) {
        List<SemanticType> paramTypes = new ArrayList<>(rawParams.size());
        List<String> paramNames = new ArrayList<>(rawParams.size());
        Set<String> seenNames = new HashSet<>();
        boolean variadic = false;

        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            String paramName = param.name().lexeme();

            if (!seenNames.add(paramName)) {
                model.diagnostics().error(
                        "E2008",
                        param.name().pos(),
                        "Duplicate parameter name '" + paramName + "' in function '" + fnName + "'."
                );
            }

            if (param.variadic()) {
                if (i != rawParams.size() - 1) {
                    model.diagnostics().error(
                            "E2018",
                            param.name().pos(),
                            "Variadic parameter '" + paramName + "' must be the last parameter."
                    );
                } else {
                    variadic = true;
                }
            }

            SemanticType paramType = typeResolver.resolve(param.type());
            if (paramType.isVoid()) {
                model.diagnostics().error(
                        "E2019",
                        param.type().pos(),
                        "Parameter '" + paramName + "' cannot have type 'void'."
                );
                paramType = ErrorType.INSTANCE;
            } else if (isExtern && !TypeCompatibility.isCApiCompatible(paramType, false, param.variadic())) {
                model.diagnostics().error(
                        "E2007",
                        param.type().pos(),
                        "Extern parameter type '" + paramType.displayName() + "' is not compatible with the C ABI."
                );
            }

            paramTypes.add(paramType);
            paramNames.add(paramName);
        }

        return new ResolvedParams(paramTypes, paramNames, variadic);
    }

    private void collectGlobalVariable(VariableDeclarationStatement decl) {
        Set<TokenType> modifiers = decl.modifiers();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isInline = modifiers.contains(TokenType.KW_INLINE);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);

        validateTopLevelModifiers(modifiers, decl.pos(), isExtern);
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", decl.pos(), "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }

        if (isInline) {
            model.diagnostics().error("E2014", decl.pos(), "Variables cannot be declared 'inline'.");
        }

        if (isVarType(decl)) {
            if (isExtern) {
                model.diagnostics().error("E2016", decl.pos(), "Extern variable cannot use 'var' type inference.");
            }
            return;
        }

        SemanticType varType = typeResolver.resolve(decl.type());
        if (varType.isVoid()) {
            model.diagnostics().error("E2015", decl.type().pos(), "Variable cannot have type 'void'.");
            varType = ErrorType.INSTANCE;
        }
        if (isExtern && !TypeCompatibility.isCApiCompatible(varType, false, false)) {
            model.diagnostics().error(
                    "E2007",
                    decl.type().pos(),
                    "Extern variable type '" + varType.displayName() + "' is not compatible with the C ABI."
            );
        }
        if (isWeak && !isWeakCompatible(varType)) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^', classes, or interfaces)."
            );
        }

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (isExtern && declarator.initializer() != null) {
                model.diagnostics().error(
                        "E2016",
                        name.pos(),
                        "Extern variable '" + name.lexeme() + "' cannot have an initializer."
                );
            }
            if (isConst && !isExtern && declarator.initializer() == null) {
                model.diagnostics().error(
                        "E2017",
                        name.pos(),
                        "Constant variable '" + name.lexeme() + "' must be initialized."
                );
            }

            VariableSymbol symbol = new VariableSymbol(
                    name.lexeme(),
                    varType,
                    modifiers,
                    name.pos(),
                    true,
                    false,
                    false
            );
            if (!model.moduleScope().declareVariable(symbol)) {
                model.diagnostics().error(
                        "E2021",
                        name.pos(),
                        "Global variable '" + name.lexeme() + "' is already declared."
                );
            } else {
                model.recordVariableDeclaration(declarator, symbol);
            }
        }
    }

    // ==================== Utilities ====================

    private Optional<CompositeSemanticType> getRegisteredComposite(Statement declNode) {
        Optional<Symbol> maybeSym = model.getSymbol(declNode);
        if (maybeSym.isPresent() && maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner)) {
            return Optional.of(owner);
        }
        return Optional.empty();
    }

    private static Optional<AnnotationUse> findAnnotation(List<AnnotationUse> annotations, String simpleName) {
        for (AnnotationUse use : annotations) {
            if (use.nameSegments().size() == 1 && simpleName.equals(use.simpleName())) {
                return Optional.of(use);
            }
        }
        return Optional.empty();
    }

    private static boolean isWeakCompatible(SemanticType type) {
        return type.isError()
                || type instanceof ManagedRefSemanticType
                || type == ObjectSemanticType.INSTANCE
                || (type instanceof CompositeSemanticType comp && comp.isReferenceType());
    }

    private static boolean hasAnyAccessModifier(Set<TokenType> modifiers) {
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                return true;
            }
        }
        return false;
    }

    private void validateTopLevelModifiers(Set<TokenType> modifiers, Position pos, boolean isExtern) {
        int accessCount = 0;
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                accessCount++;
            }
            if (TOP_LEVEL_DISALLOWED_ACCESS.contains(mod)) {
                model.diagnostics().error(
                        "E2001",
                        pos,
                        "Access modifier '" + mod.lexeme + "' is only allowed inside types."
                );
            }
        }
        if (accessCount > 1) {
            model.diagnostics().error("E2034", pos, "A declaration cannot have more than one access modifier.");
        }
        if (modifiers.contains(TokenType.KW_STATIC)) {
            model.diagnostics().error(
                    "E2004",
                    pos,
                    "'static' is only allowed on type members; use 'private' for file-private top-level declarations."
            );
        }
        if (isExtern && modifiers.contains(TokenType.KW_PRIVATE)) {
            model.diagnostics().error("E2004", pos, "An 'extern' declaration cannot be 'private'.");
        }
    }

    private void validateMemberAccessModifiers(Set<TokenType> modifiers, Position pos) {
        int accessCount = 0;
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                accessCount++;
            }
        }
        if (accessCount > 1) {
            model.diagnostics().error("E2034", pos, "A member cannot have more than one access modifier.");
        }
        if (modifiers.contains(TokenType.KW_RECORD)) {
            model.diagnostics().error("E2030", pos, "Modifier 'record' is only allowed on 'struct' or 'class' declarations.");
        }
    }

    static boolean isVarType(VariableDeclarationStatement decl) {
        return decl.type() instanceof SimpleType simple && simple.type().type() == TokenType.KW_VAR;
    }

    private static Optional<FunctionSymbol> findDeclaredExactInstanceMethod(
            CompositeSemanticType owner,
            String methodName,
            List<SemanticType> paramTypes
    ) {
        for (FunctionSymbol fn : owner.resolveInstanceMethods(methodName)) {
            if (!fn.isVariadic() && fn.signature().parameterTypes().equals(paramTypes)) {
                return Optional.of(fn);
            }
        }
        return Optional.empty();
    }
}