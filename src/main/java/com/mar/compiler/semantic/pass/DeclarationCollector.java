package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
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

    private final SemanticModel model;
    private final TypeResolver typeResolver;

    public DeclarationCollector(SemanticModel model) {
        this.model = model;
        this.typeResolver = new TypeResolver(model);
    }

    public void collect(List<Statement> topLevelDeclarations) {
        for (Statement stmt : topLevelDeclarations) {
            switch (stmt) {
                case FunctionDeclarationStatement fn -> collectFunction(fn);
                case VariableDeclarationStatement varDecl -> collectGlobalVariable(varDecl);
                default -> model.diagnostics().error(
                        "E2020",
                        stmt.pos(),
                        "Only function and variable declarations are allowed at module level."
                );
            }
        }
    }

    private void collectFunction(FunctionDeclarationStatement fn) {
        Set<TokenType> modifiers = fn.modifiers();
        String name = fn.name().lexeme();
        Position namePos = fn.name().pos();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);
        boolean isInline = modifiers.contains(TokenType.KW_INLINE);

        rejectAccessModifiers(modifiers, namePos);

        if (isExtern) {
            if (fn.body() != null) {
                model.diagnostics().error("E2002", namePos, "Extern function '" + name + "' cannot have a body.");
            }
            if (isInline) {
                model.diagnostics().error("E2003", namePos, "Extern function '" + name + "' cannot be 'inline'.");
            }
            if (isStatic) {
                model.diagnostics().error("E2004", namePos, "Function '" + name + "' cannot be both 'extern' and 'static'.");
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

        List<Parameter> rawParams = fn.parameters();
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
                        "Duplicate parameter name '" + paramName + "' in function '" + name + "'."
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

        FunctionSemanticType signature = new FunctionSemanticType(returnType, paramTypes, variadic);
        FunctionSymbol symbol = new FunctionSymbol(
                name,
                signature,
                paramNames,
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

    private void collectGlobalVariable(VariableDeclarationStatement decl) {
        Set<TokenType> modifiers = decl.modifiers();
        boolean isExtern = modifiers.contains(TokenType.KW_EXTERN);
        boolean isStatic = modifiers.contains(TokenType.KW_STATIC);
        boolean isInline = modifiers.contains(TokenType.KW_INLINE);
        boolean isConst = modifiers.contains(TokenType.KW_CONST);
        boolean isWeak = modifiers.contains(TokenType.KW_WEAK);

        rejectAccessModifiers(modifiers, decl.pos());

        if (isInline) {
            model.diagnostics().error("E2014", decl.pos(), "Variables cannot be declared 'inline'.");
        }
        if (isExtern && isStatic) {
            model.diagnostics().error("E2004", decl.pos(), "Global variable cannot be both 'extern' and 'static'.");
        }

        // Declarações 'var' globais são inferidas e inseridas no escopo durante o SemanticAnalyzer.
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

    private void rejectAccessModifiers(Set<TokenType> modifiers, Position pos) {
        for (TokenType mod : modifiers) {
            if (ACCESS_MODIFIERS.contains(mod)) {
                model.diagnostics().error(
                        "E2001",
                        pos,
                        "Access modifier '" + mod.lexeme
                                + "' is only allowed inside classes, interfaces, enums, or records."
                );
            }
        }
    }

    static boolean isVarType(VariableDeclarationStatement decl) {
        return decl.type() instanceof SimpleType simple && simple.type().type() == TokenType.KW_VAR;
    }
}