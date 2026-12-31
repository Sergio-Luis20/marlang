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

import java.util.*;

public final class ImportBinder {

    public interface ModuleResolver {
        Optional<SemanticModel> resolveModule(List<String> segments);

        List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments);
    }

    private final SemanticModel consumer;
    private final ModuleResolver resolver;
    private final boolean typesOnly;
    private final boolean reportDiagnostics;
    private final Map<String, Boolean> seenImports = new HashMap<>();

    public ImportBinder(SemanticModel consumer, ModuleResolver resolver) {
        this(consumer, resolver, false, true);
    }

    public ImportBinder(
            SemanticModel consumer,
            ModuleResolver resolver,
            boolean typesOnly,
            boolean reportDiagnostics
    ) {
        this.consumer = consumer;
        this.resolver = resolver;
        this.typesOnly = typesOnly;
        this.reportDiagnostics = reportDiagnostics;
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
                if (imp.isStructural()) {
                    // 'import child' / 'import parent' are structural multifile module directives handled by MarProjectCompiler.
                    continue;
                }
                bindImport(imp);
            }
        }
    }

    private void bindImport(ImportDeclarationStatement imp) {
        List<String> segments = imp.pathSegments().stream().map(Token::lexeme).toList();
        boolean isPublic = imp.isPublic();

        if (!imp.wildcard() && segments.equals(consumer.moduleId().segments())) {
            if (reportDiagnostics) {
                consumer.diagnostics().warning(
                        "W2101",
                        imp.pos(),
                        "Redundant self-import '" + imp.qualifiedPath() + "'."
                );
            }
            return;
        }

        // Detect redundant imports (including across parent/child files of the same logical module).
        String dedupKey = (imp.wildcard() ? "*:" : ":") + imp.qualifiedPath()
                + (imp.alias() != null ? " as " + imp.alias().lexeme() : "");
        Boolean prevWasPublic = seenImports.get(dedupKey);
        if (prevWasPublic != null) {
            if (reportDiagnostics) {
                consumer.diagnostics().warning(
                        "W2101",
                        imp.pos(),
                        "Redundant import '" + imp.qualifiedPath() + (imp.wildcard() ? ".*" : "")
                                + "' (already imported in this module)."
                );
            }
            if (!isPublic || prevWasPublic) {
                return;
            }
        }
        seenImports.put(dedupKey, isPublic || Boolean.TRUE.equals(prevWasPublic));

        if (imp.wildcard()) {
            List<SemanticModel> targets = resolver.resolveWildcardDirectory(segments);
            if (targets.isEmpty()) {
                if (reportDiagnostics) {
                    consumer.diagnostics().error(
                            "E2101",
                            imp.pos(),
                            "No modules found for wildcard import '" + imp.qualifiedPath() + ".*'."
                    );
                }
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
                bindWholeModuleSymbols(target, isPublic);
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
                parentHasSymbol = typesOnly
                        ? moduleDeclaresOrExportsType(parentModule.get(), symbolName)
                        : moduleDeclaresOrExportsAny(parentModule.get(), symbolName);
            }
        }

        if (exactModule.isPresent() && parentHasSymbol) {
            if (reportDiagnostics) {
                consumer.diagnostics().error(
                        "E2102",
                        imp.pos(),
                        "Ambiguous import '" + imp.qualifiedPath() + "': matches both a module file and a symbol in '"
                                + parentModule.get().moduleId().qualifiedName() + "'."
                );
            }
            return;
        }

        if (exactModule.isPresent()) {
            SemanticModel target = exactModule.get();
            if (target.moduleId().equals(consumer.moduleId())) {
                return;
            }
            if (isPublic && imp.alias() != null) {
                if (reportDiagnostics) {
                    consumer.diagnostics().error(
                            "E2115",
                            imp.pos(),
                            "'public import' of a whole module cannot use an 'as' alias (use 'public import "
                                    + imp.qualifiedPath() + ";' or re-export individual symbols with 'as')."
                    );
                }
                return;
            }
            String qualifier = imp.qualifierName();
            Optional<SemanticModel> existingAlias = consumer.getImportedModuleAlias(qualifier);
            if (existingAlias.isPresent() && !existingAlias.get().moduleId().equals(target.moduleId())) {
                if (reportDiagnostics) {
                    consumer.diagnostics().error(
                            "E2104",
                            imp.pos(),
                            "Import alias '" + qualifier + "' conflicts between modules '"
                                    + existingAlias.get().moduleId().qualifiedName() + "' and '"
                                    + target.moduleId().qualifiedName() + "'."
                    );
                }
                return;
            }
            consumer.registerImportedModuleAlias(qualifier, target);
            if (imp.alias() == null) {
                bindWholeModuleSymbols(target, isPublic);
            }
            return;
        }

        if (parentModule.isPresent() && parentHasSymbol) {
            SemanticModel target = parentModule.get();
            if (target.moduleId().equals(consumer.moduleId())) {
                return;
            }
            String localName = imp.alias() != null ? imp.alias().lexeme() : symbolName;
            bindSingleSymbol(target, symbolName, localName, imp.pos(), isPublic);
            return;
        }

        if (!reportDiagnostics) {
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

    private void bindWholeModuleSymbols(SemanticModel target, boolean reExport) {
        consumer.registerReferencedModel(target);
        ModuleId consumerMod = consumer.moduleId();

        for (SemanticModel.ExportedType et : target.allExportedTypes()) {
            ModuleId trueOwner = et.symbol().type().ownerModule();
            if (trueOwner.equals(consumerMod)) {
                continue;
            }
            if (isVisibleTo(et.symbol(), trueOwner, consumerMod)) {
                if (et.exportedName().equals(et.symbol().name())) {
                    consumer.addImportedType(et.symbol(), et.sourceModel());
                } else {
                    consumer.addExplicitImportedType(et.exportedName(), et.symbol(), et.sourceModel());
                }
                if (reExport) {
                    consumer.addReExportedType(et.exportedName(), et.symbol(), et.sourceModel());
                }
            }
        }
        for (SemanticModel.ExportedGenericType eg : target.allExportedGenericTypes()) {
            if (eg.template().ownerModule().equals(consumerMod)) {
                continue;
            }
            if (eg.template().isVisibleTo(consumerMod)) {
                if (eg.exportedName().equals(eg.template().name())) {
                    consumer.addImportedGenericType(eg.template());
                } else {
                    consumer.addExplicitImportedGenericType(eg.exportedName(), eg.template());
                }
                if (reExport) {
                    consumer.addReExportedGenericType(eg.exportedName(), eg.template());
                }
            }
        }
        if (typesOnly) {
            return;
        }
        for (SemanticModel.ExportedVariable ev : target.allExportedVariables()) {
            if (ev.ownerModule().equals(consumerMod)) {
                continue;
            }
            if (isVisibleTo(ev.symbol(), ev.ownerModule(), consumerMod)) {
                if (ev.exportedName().equals(ev.symbol().name())) {
                    consumer.addImportedVariable(ev.symbol(), ev.ownerModule());
                } else {
                    consumer.addExplicitImportedVariable(ev.exportedName(), ev.symbol(), ev.ownerModule());
                }
                if (reExport) {
                    consumer.addReExportedVariable(ev.exportedName(), ev.symbol(), ev.ownerModule());
                }
            }
        }
        for (SemanticModel.ExportedFunction ef : target.allExportedFunctions()) {
            if ("main".equals(ef.symbol().name()) || ef.ownerModule().equals(consumerMod)) {
                continue;
            }
            if (isVisibleTo(ef.symbol(), ef.ownerModule(), consumerMod)) {
                if (ef.exportedName().equals(ef.symbol().name())) {
                    consumer.addImportedFunction(ef.symbol(), ef.ownerModule());
                } else {
                    consumer.addExplicitImportedFunction(ef.exportedName(), ef.symbol(), ef.ownerModule());
                }
                if (reExport) {
                    consumer.addReExportedFunction(ef.exportedName(), ef.symbol(), ef.ownerModule());
                }
            }
        }
        for (SemanticModel.ExportedGenericFunction egf : target.allExportedGenericFunctions()) {
            if (egf.template().ownerModule().equals(consumerMod)) {
                continue;
            }
            if (egf.template().isVisibleTo(consumerMod)) {
                if (egf.exportedName().equals(egf.template().name())) {
                    consumer.addImportedGenericFunction(egf.template());
                } else {
                    consumer.addExplicitImportedGenericFunction(egf.exportedName(), egf.template());
                }
                if (reExport) {
                    consumer.addReExportedGenericFunction(egf.exportedName(), egf.template());
                }
            }
        }
    }

    private void bindSingleSymbol(
            SemanticModel target,
            String originalName,
            String localName,
            Position pos,
            boolean reExport
    ) {
        consumer.registerReferencedModel(target);
        ModuleId consumerMod = consumer.moduleId();
        boolean foundAny = false;
        boolean boundAny = false;

        Optional<SemanticModel.ExportedVariable> varOpt = typesOnly ? Optional.empty() : target.resolveExportedVariable(originalName);
        if (varOpt.isPresent() && !varOpt.get().ownerModule().equals(consumerMod)) {
            foundAny = true;
            SemanticModel.ExportedVariable ev = varOpt.get();
            if (isVisibleTo(ev.symbol(), ev.ownerModule(), consumerMod)) {
                List<VariableSymbol> existing = consumer.resolveExplicitImportedVariables(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, ev.ownerModule());
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), ev.ownerModule(), pos);
                } else {
                    consumer.addExplicitImportedVariable(localName, ev.symbol(), ev.ownerModule());
                    if (reExport) {
                        consumer.addReExportedVariable(localName, ev.symbol(), ev.ownerModule());
                    }
                }
                boundAny = true;
            }
        }

        Optional<SemanticModel.ExportedType> typeOpt = target.resolveExportedType(originalName);
        if (typeOpt.isPresent() && !typeOpt.get().symbol().type().ownerModule().equals(consumerMod)) {
            foundAny = true;
            SemanticModel.ExportedType et = typeOpt.get();
            ModuleId trueOwner = et.symbol().type().ownerModule();
            if (isVisibleTo(et.symbol(), trueOwner, consumerMod)) {
                List<TypeSymbol> existing = consumer.resolveExplicitImportedTypes(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, trueOwner);
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), trueOwner, pos);
                } else {
                    consumer.addExplicitImportedType(localName, et.symbol(), et.sourceModel());
                    if (reExport) {
                        consumer.addReExportedType(localName, et.symbol(), et.sourceModel());
                    }
                }
                boundAny = true;
            }
        }

        List<SemanticModel.ExportedFunction> funcs = typesOnly
                ? List.of()
                : target.resolveExportedFunctions(originalName).stream()
                        .filter(ef -> !ef.ownerModule().equals(consumerMod))
                        .toList();
        if (!funcs.isEmpty()) {
            foundAny = true;
            List<SemanticModel.ExportedFunction> visible = new ArrayList<>();
            for (SemanticModel.ExportedFunction ef : funcs) {
                if (isVisibleTo(ef.symbol(), ef.ownerModule(), consumerMod)) {
                    visible.add(ef);
                }
            }
            if (!visible.isEmpty()) {
                ModuleId incomingOwner = visible.getFirst().ownerModule();
                List<FunctionSymbol> existing = consumer.resolveExplicitImportedFunctions(localName);
                Optional<ModuleId> conflict = findConflictingModule(existing, incomingOwner);
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), incomingOwner, pos);
                } else {
                    for (SemanticModel.ExportedFunction ef : visible) {
                        consumer.addExplicitImportedFunction(localName, ef.symbol(), ef.ownerModule());
                        if (reExport) {
                            consumer.addReExportedFunction(localName, ef.symbol(), ef.ownerModule());
                        }
                    }
                }
                boundAny = true;
            }
        }

        Optional<GenericTypeTemplate> genTypeOpt = target.resolveExportedGenericType(originalName);
        if (genTypeOpt.isPresent() && !genTypeOpt.get().ownerModule().equals(consumerMod)) {
            foundAny = true;
            GenericTypeTemplate tpl = genTypeOpt.get();
            if (tpl.isVisibleTo(consumerMod)) {
                List<GenericTypeTemplate> existing = consumer.resolveExplicitImportedGenericTypes(localName);
                Optional<ModuleId> conflict = existing.stream()
                        .map(GenericTypeTemplate::ownerModule)
                        .filter(m -> !m.equals(tpl.ownerModule()))
                        .findFirst();
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), tpl.ownerModule(), pos);
                } else {
                    consumer.addExplicitImportedGenericType(localName, tpl);
                    if (reExport) {
                        consumer.addReExportedGenericType(localName, tpl);
                    }
                }
                boundAny = true;
            }
        }

        List<GenericFunctionTemplate> genFuncs = typesOnly
                ? List.of()
                : target.resolveExportedGenericFunctions(originalName).stream()
                        .filter(g -> !g.ownerModule().equals(consumerMod))
                        .toList();
        if (!genFuncs.isEmpty()) {
            foundAny = true;
            List<GenericFunctionTemplate> visible = genFuncs.stream()
                    .filter(g -> g.isVisibleTo(consumerMod))
                    .toList();
            if (!visible.isEmpty()) {
                ModuleId incomingOwner = visible.getFirst().ownerModule();
                List<GenericFunctionTemplate> existing = consumer.resolveExplicitImportedGenericFunctions(localName);
                Optional<ModuleId> conflict = existing.stream()
                        .map(GenericFunctionTemplate::ownerModule)
                        .filter(m -> !m.equals(incomingOwner))
                        .findFirst();
                if (conflict.isPresent()) {
                    reportExplicitConflict(localName, conflict.get(), incomingOwner, pos);
                } else {
                    for (GenericFunctionTemplate g : visible) {
                        consumer.addExplicitImportedGenericFunction(localName, g);
                        if (reExport) {
                            consumer.addReExportedGenericFunction(localName, g);
                        }
                    }
                }
                boundAny = true;
            }
        }

        if (foundAny && !boundAny && reportDiagnostics) {
            consumer.diagnostics().error(
                    "E2103",
                    pos,
                    "Symbol '" + originalName + "' in module '" + target.moduleId().qualifiedName()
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
        if (!reportDiagnostics) {
            return;
        }
        consumer.diagnostics().error(
                "E2105",
                pos,
                "Conflicting explicit import '" + localName + "' from modules '"
                        + first.qualifiedName() + "' and '" + second.qualifiedName()
                        + "'; disambiguate using 'as'."
        );
    }

    private static boolean moduleDeclaresOrExportsType(SemanticModel target, String name) {
        return target.resolveExportedType(name).isPresent()
                || target.resolveExportedGenericType(name).isPresent();
    }

    private static boolean moduleDeclaresOrExportsAny(SemanticModel target, String name) {
        if (target.resolveExportedVariable(name).isPresent()) {
            return true;
        }
        if (target.resolveExportedType(name).isPresent()) {
            return true;
        }
        if (target.resolveExportedGenericType(name).isPresent()) {
            return true;
        }
        if (!target.resolveExportedGenericFunctions(name).isEmpty()) {
            return true;
        }
        return !target.resolveExportedFunctions(name).isEmpty();
    }
}
