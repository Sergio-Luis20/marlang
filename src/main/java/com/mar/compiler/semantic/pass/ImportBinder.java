package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.ImportDeclarationStatement;
import com.mar.compiler.semantic.model.GenericFunctionTemplate;
import com.mar.compiler.semantic.model.GenericTypeTemplate;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class ImportBinder {

    public interface ModuleResolver {
        Optional<SemanticModel> resolveModule(List<String> segments);

        List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments);
    }

    private final SemanticModel consumer;
    private final ModuleResolver resolver;

    public ImportBinder(SemanticModel consumer, ModuleResolver resolver) {
        this.consumer = consumer;
        this.resolver = resolver;
    }

    public static boolean isVisibleTo(Symbol symbol, ModuleId ownerModule, ModuleId consumerModule) {
        if (symbol.modifiers().contains(TokenType.KW_PRIVATE)) {
            return ownerModule.equals(consumerModule);
        }
        if (symbol.modifiers().contains(TokenType.KW_INTERNAL)) {
            return ownerModule.isInternalVisibleTo(consumerModule);
        }
        return true;
    }

    public void bind(List<Statement> topLevelDeclarations) {
        for (Statement stmt : topLevelDeclarations) {
            if (stmt instanceof ImportDeclarationStatement imp) {
                bindImport(imp);
            }
        }
    }

    private void bindImport(ImportDeclarationStatement imp) {
        List<String> segments = imp.pathSegments().stream().map(Token::lexeme).toList();

        if (!imp.wildcard() && segments.equals(consumer.moduleId().segments())) {
            return;
        }

        if (imp.wildcard()) {
            List<SemanticModel> targets = resolver.resolveWildcardDirectory(segments);
            if (targets.isEmpty()) {
                consumer.diagnostics().error(
                        "E2101",
                        imp.pos(),
                        "No modules found for wildcard import '" + imp.qualifiedPath() + ".*'."
                );
                return;
            }
            for (SemanticModel target : targets) {
                if (target.moduleId().equals(consumer.moduleId())) {
                    continue;
                }
                String simpleName = target.moduleId().moduleSimpleName();
                if (!simpleName.isEmpty() && consumer.getImportedModuleAlias(simpleName).isEmpty()) {
                    consumer.registerImportedModuleAlias(simpleName, target);
                }
                bindWholeModuleSymbols(target);
            }
            return;
        }

        Optional<SemanticModel> exactModule = resolver.resolveModule(segments);
        Optional<SemanticModel> parentModule = Optional.empty();
        String symbolName = segments.getLast();
        boolean parentHasSymbol = false;

        if (segments.size() >= 2) {
            parentModule = resolver.resolveModule(segments.subList(0, segments.size() - 1));
            if (parentModule.isPresent()) {
                parentHasSymbol = moduleDeclaresAny(parentModule.get(), symbolName);
            }
        }

        if (exactModule.isPresent() && parentHasSymbol) {
            consumer.diagnostics().error(
                    "E2102",
                    imp.pos(),
                    "Ambiguous import '" + imp.qualifiedPath() + "': matches both a module file and a symbol in '"
                            + parentModule.get().moduleId().qualifiedName() + "'."
            );
            return;
        }

        if (exactModule.isPresent()) {
            SemanticModel target = exactModule.get();
            if (target.moduleId().equals(consumer.moduleId())) {
                return;
            }
            String qualifier = imp.qualifierName();
            Optional<SemanticModel> existingAlias = consumer.getImportedModuleAlias(qualifier);
            if (existingAlias.isPresent() && !existingAlias.get().moduleId().equals(target.moduleId())) {
                consumer.diagnostics().error(
                        "E2104",
                        imp.pos(),
                        "Import alias '" + qualifier + "' conflicts between modules '"
                                + existingAlias.get().moduleId().qualifiedName() + "' and '"
                                + target.moduleId().qualifiedName() + "'."
                );
                return;
            }
            consumer.registerImportedModuleAlias(qualifier, target);
            if (imp.alias() == null) {
                bindWholeModuleSymbols(target);
            }
            return;
        }

        if (parentModule.isPresent() && parentHasSymbol) {
            SemanticModel target = parentModule.get();
            if (target.moduleId().equals(consumer.moduleId())) {
                return;
            }
            String localName = imp.alias() != null ? imp.alias().lexeme() : symbolName;
            bindSingleSymbol(target, symbolName, localName, imp.pos());
            return;
        }

        if (parentModule.isPresent()) {
            consumer.diagnostics().error(
                    "E2101",
                    imp.pos(),
                    "Module '" + parentModule.get().moduleId().qualifiedName()
                            + "' has no symbol named '" + symbolName + "'."
            );
        } else {
            consumer.diagnostics().error(
                    "E2101",
                    imp.pos(),
                    "Module '" + imp.qualifiedPath() + "' not found."
            );
        }
    }

    private void bindWholeModuleSymbols(SemanticModel target) {
        ModuleId ownerMod = target.moduleId();
        ModuleId consumerMod = consumer.moduleId();

        for (VariableSymbol varSym : target.moduleScope().localVariables()) {
            if (isVisibleTo(varSym, ownerMod, consumerMod)) {
                consumer.addImportedVariable(varSym, ownerMod);
            }
        }
        for (TypeSymbol typeSym : target.moduleScope().localTypes()) {
            if (isVisibleTo(typeSym, ownerMod, consumerMod)) {
                consumer.addImportedType(typeSym, target);
            }
        }
        for (FunctionSymbol fnSym : target.moduleScope().localFunctions()) {
            if ("main".equals(fnSym.name())) {
                continue;
            }
            if (isVisibleTo(fnSym, ownerMod, consumerMod)) {
                consumer.addImportedFunction(fnSym, ownerMod);
            }
        }
        for (GenericTypeTemplate genType : target.localGenericTypes()) {
            if (genType.isVisibleTo(consumerMod)) {
                consumer.addImportedGenericType(genType);
            }
        }
        for (GenericFunctionTemplate genFn : target.localGenericFunctions()) {
            if (genFn.isVisibleTo(consumerMod)) {
                consumer.addImportedGenericFunction(genFn);
            }
        }
    }

    private void bindSingleSymbol(SemanticModel target, String originalName, String localName, Position pos) {
        ModuleId ownerMod = target.moduleId();
        ModuleId consumerMod = consumer.moduleId();
        boolean foundAny = false;
        boolean boundAny = false;

        Optional<VariableSymbol> varOpt = target.moduleScope().resolveLocalVariable(originalName);
        if (varOpt.isPresent()) {
            foundAny = true;
            VariableSymbol varSym = varOpt.get();
            if (isVisibleTo(varSym, ownerMod, consumerMod)) {
                List<VariableSymbol> existing = consumer.resolveExplicitImportedVariables(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, ownerMod);
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ownerMod, pos);
                } else {
                    consumer.addExplicitImportedVariable(localName, varSym, ownerMod);
                }
                boundAny = true;
            }
        }

        Optional<TypeSymbol> typeOpt = target.moduleScope().resolveLocalType(originalName);
        if (typeOpt.isPresent()) {
            foundAny = true;
            TypeSymbol typeSym = typeOpt.get();
            if (isVisibleTo(typeSym, ownerMod, consumerMod)) {
                List<TypeSymbol> existing = consumer.resolveExplicitImportedTypes(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, ownerMod);
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ownerMod, pos);
                } else {
                    consumer.addExplicitImportedType(localName, typeSym, target);
                }
                boundAny = true;
            }
        }

        List<FunctionSymbol> funcs = target.moduleScope().resolveLocalFunctions(originalName).stream()
                .filter(f -> !"main".equals(f.name()))
                .toList();
        if (!funcs.isEmpty()) {
            foundAny = true;
            List<FunctionSymbol> visible = new ArrayList<>();
            for (FunctionSymbol fn : funcs) {
                if (isVisibleTo(fn, ownerMod, consumerMod)) {
                    visible.add(fn);
                }
            }
            if (!visible.isEmpty()) {
                List<FunctionSymbol> existing = consumer.resolveExplicitImportedFunctions(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, ownerMod);
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ownerMod, pos);
                } else {
                    for (FunctionSymbol fn : visible) {
                        consumer.addExplicitImportedFunction(localName, fn, ownerMod);
                    }
                }
                boundAny = true;
            }
        }

        Optional<GenericTypeTemplate> genTypeOpt = target.resolveLocalGenericType(originalName);
        if (genTypeOpt.isPresent()) {
            foundAny = true;
            GenericTypeTemplate tpl = genTypeOpt.get();
            if (tpl.isVisibleTo(consumerMod)) {
                List<GenericTypeTemplate> existing = consumer.resolveExplicitImportedGenericTypes(localName);
                Optional<ModuleId> conflict = existing.stream()
                        .map(GenericTypeTemplate::ownerModule)
                        .filter(m -> !m.equals(ownerMod))
                        .findFirst();
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ownerMod, pos);
                } else {
                    consumer.addExplicitImportedGenericType(localName, tpl);
                }
                boundAny = true;
            }
        }

        List<GenericFunctionTemplate> genFuncs = target.resolveLocalGenericFunctions(originalName);
        if (!genFuncs.isEmpty()) {
            foundAny = true;
            List<GenericFunctionTemplate> visible = genFuncs.stream()
                    .filter(g -> g.isVisibleTo(consumerMod))
                    .toList();
            if (!visible.isEmpty()) {
                List<GenericFunctionTemplate> existing = consumer.resolveExplicitImportedGenericFunctions(localName);
                Optional<ModuleId> conflict = existing.stream()
                        .map(GenericFunctionTemplate::ownerModule)
                        .filter(m -> !m.equals(ownerMod))
                        .findFirst();
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ownerMod, pos);
                } else {
                    for (GenericFunctionTemplate g : visible) {
                        consumer.addExplicitImportedGenericFunction(localName, g);
                    }
                }
                boundAny = true;
            }
        }

        if (foundAny && !boundAny) {
            consumer.diagnostics().error(
                    "E2103",
                    pos,
                    "Symbol '" + originalName + "' in module '" + ownerMod.qualifiedName()
                            + "' is not accessible from '" + consumerMod.qualifiedName() + "'."
            );
        }
    }

    private Optional<ModuleId> findConflictingModule(List<? extends Symbol> existing, ModuleId incoming) {
        for (Symbol sym : existing) {
            ModuleId other = consumer.getOwnerModule(sym);
            if (!other.equals(incoming)) {
                return Optional.of(other);
            }
        }
        return Optional.empty();
    }

    private void reportExplicitConflict(String localName, ModuleId first, ModuleId second, Position pos) {
        consumer.diagnostics().error(
                "E2105",
                pos,
                "Conflicting explicit import '" + localName + "' from modules '"
                        + first.qualifiedName() + "' and '" + second.qualifiedName()
                        + "'; disambiguate using 'as'."
        );
    }

    private static boolean moduleDeclaresAny(SemanticModel target, String name) {
        if (target.moduleScope().resolveLocalVariable(name).isPresent()) {
            return true;
        }
        if (target.moduleScope().resolveLocalType(name).isPresent()) {
            return true;
        }
        if (target.resolveLocalGenericType(name).isPresent()) {
            return true;
        }
        if (!target.resolveLocalGenericFunctions(name).isEmpty()) {
            return true;
        }
        return target.moduleScope().resolveLocalFunctions(name).stream()
                .anyMatch(f -> !"main".equals(f.name()));
    }
}