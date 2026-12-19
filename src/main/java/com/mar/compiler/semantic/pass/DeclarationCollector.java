package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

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

    private final SemanticModel model;
    private final TypeResolver typeResolver;

    public DeclarationCollector(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
    }

    public void collect(List<Statement> topLevelDeclarations) {
        List<Statement> typeDecls = new ArrayList<>();

        // Passo 1: registra todos os nomes de struct/union para permitir referências antecipadas e recursivas.
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof StructDeclarationStatement s) {
                registerCompositeHeader(s, s.modifiers(), s.name(), CompositeSemanticType.Kind.STRUCT);
                typeDecls.add(s);
            } else if (stmt instanceof UnionDeclarationStatement u) {
                registerCompositeHeader(u, u.modifiers(), u.name(), CompositeSemanticType.Kind.UNION);
                typeDecls.add(u);
            }
        }

        // Passo 2: coleta campos, construtores e métodos de cada struct/union.
        for (Statement stmt : typeDecls) {
            if (stmt instanceof StructDeclarationStatement s) {
                collectCompositeMembers(s, s.implementedInterfaces(), s.members());
            } else if (stmt instanceof UnionDeclarationStatement u) {
                collectCompositeMembers(u, u.implementedInterfaces(), u.members());
            }
        }

        // Passo 3: detecta ciclos de inclusão por valor e calcula layout (tamanho, alinhamento e offsets).
        computeAllCompositeLayouts();

        // Passo 4: coleta funções e variáveis globais (agora podendo referenciar qualquer struct/union).
        for (Statement stmt : topLevelDeclarations) {
            switch (stmt) {
                case ImportDeclarationStatement _, StructDeclarationStatement _, UnionDeclarationStatement _ -> {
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

    private void collectCompositeMembers(
            Statement declNode,
            List<MarType> implementedInterfaces,
            List<Statement> members
    ) {
        Optional<com.mar.compiler.semantic.symbol.Symbol> maybeSym = model.getSymbol(declNode);
        if (maybeSym.isEmpty() || !(maybeSym.get() instanceof TypeSymbol(CompositeSemanticType owner))) {
            return;
        }

        if (!implementedInterfaces.isEmpty()) {
            model.diagnostics().error(
                    "E2035",
                    implementedInterfaces.getFirst().pos(),
                    "Interfaces in 'implements' are not supported yet."
            );
        }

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
    }

    private void collectCompositeField(CompositeSemanticType owner, VariableDeclarationStatement decl) {
        Set<TokenType> modifiers = decl.modifiers();
        validateMemberAccessModifiers(modifiers, decl.pos());

        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);

        if (modifiers.contains(TokenType.KW_EXTERN) || modifiers.contains(TokenType.KW_INLINE)) {
            model.diagnostics().error("E2031", decl.pos(), "Fields cannot be declared 'extern' or 'inline'.");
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
        if (isWeak && !(fieldType instanceof ManagedRefSemanticType) && !fieldType.isError()) {
            model.diagnostics().error("E3045", decl.pos(), "Modifier 'weak' can only be applied to managed ARC references ('T^').");
        }

        for (VariableDeclarator declarator : decl.declarators()) {
            Token name = declarator.name();
            if (isConst && isStatic && declarator.initializer() == null) {
                model.diagnostics().error("E2017", name.pos(), "Static constant field '" + name.lexeme() + "' must be initialized.");
            }
            FieldSymbol field = new FieldSymbol(name.lexeme(), fieldType, modifiers, name.pos(), owner, isStatic);
            if (!owner.addField(field)) {
                model.diagnostics().error(
                        "E2031",
                        name.pos(),
                        "Field '" + name.lexeme() + "' is already declared in '" + owner.name() + "'."
                );
            } else {
                model.recordFieldDeclaration(declarator, field);
            }
            if (!isStatic && declarator.initializer() != null) {
                owner.markHasInstanceFieldInitializers();
            }
        }
    }

    private void collectCompositeConstructor(CompositeSemanticType owner, ConstructorDeclarationStatement ctor) {
        Set<TokenType> modifiers = ctor.modifiers();
        validateMemberAccessModifiers(modifiers, ctor.pos());

        if (modifiers.contains(TokenType.KW_STATIC) || modifiers.contains(TokenType.KW_EXTERN)) {
            model.diagnostics().error("E2032", ctor.pos(), "Constructors cannot be 'static' or 'extern'.");
        }

        ResolvedParams resolved = resolveParameters(owner.name(), ctor.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(PrimitiveType.VOID, resolved.types(), resolved.variadic());
        FunctionSymbol symbol = new FunctionSymbol(
                owner.name(),
                signature,
                resolved.names(),
                modifiers,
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
        Set<TokenType> modifiers = method.modifiers();
        validateMemberAccessModifiers(modifiers, method.name().pos());

        String name = method.name().lexeme();
        Position namePos = method.name().pos();
        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);

        if (modifiers.contains(TokenType.KW_EXTERN)) {
            model.diagnostics().error("E2002", namePos, "Methods inside '" + owner.name() + "' cannot be 'extern'.");
        }
        if (method.body() == null) {
            model.diagnostics().error("E2005", namePos, "Method '" + name + "' in '" + owner.name() + "' must have a body.");
        }

        SemanticType returnType = typeResolver.resolve(method.returnType());
        ResolvedParams resolved = resolveParameters(name, method.parameters(), false);
        FunctionSemanticType signature = new FunctionSemanticType(returnType, resolved.types(), resolved.variadic());
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                resolved.names(),
                modifiers,
                namePos,
                method.body() != null
        );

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
        for (FieldSymbol field : composite.instanceFields()) {
            if (field.type() instanceof CompositeSemanticType nested) {
                if (state.getOrDefault(nested, 0) == 1) {
                    model.diagnostics().error(
                            "E2033",
                            field.declarationPos(),
                            "Cyclic by-value field dependency between '" + composite.name() + "' and '" + nested.name()
                                    + "'; use a pointer ('" + nested.name() + "*') or managed reference ('" + nested.name() + "^')."
                    );
                    composite.markLayoutInvalid();
                    nested.markLayoutInvalid();
                } else {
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

    private void collectFunction(FunctionDeclarationStatement fn) {
        Set<TokenType> modifiers = fn.modifiers();
        String name = fn.name().lexeme();
        Position namePos = fn.name().pos();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isInline = modifiers.contains(TokenType.KW_INLINE);

        validateTopLevelModifiers(modifiers, namePos, isExtern);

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
        if (isWeak && !(varType instanceof ManagedRefSemanticType) && !varType.isError()) {
            model.diagnostics().error(
                    "E3045",
                    decl.pos(),
                    "Modifier 'weak' can only be applied to managed ARC references ('T^')."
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
    }

    static boolean isVarType(VariableDeclarationStatement decl) {
        return decl.type() instanceof SimpleType simple && simple.type().type() == TokenType.KW_VAR;
    }
}