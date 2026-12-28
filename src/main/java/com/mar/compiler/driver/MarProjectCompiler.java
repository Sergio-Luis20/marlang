package com.mar.compiler.driver;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.ImportDeclarationStatement;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.PlatformFilter;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.TargetLayout;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class MarProjectCompiler {

    private static final Pattern ROW_COL_PATTERN =
            Pattern.compile("(?:row|line)\\s+(\\d+)\\s*,\\s*(?:col(?:umn)?)\\s+(\\d+)", Pattern.CASE_INSENSITIVE);

    public record CompiledModule(
            ModuleId moduleId,
            Path sourceFile,
            List<Statement> statements,
            SemanticModel model,
            String llvmIr
    ) {
    }

    public record CompilationResult(
            boolean succeeded,
            List<CompiledModule> modules,
            List<String> errors,
            Path outputExecutable
    ) {
    }

    public record FrontendIssue(
            Path file,
            Position pos,
            String code,
            String message,
            boolean warning
    ) {
    }

    public record AnalyzedModule(
            ModuleId moduleId,
            Path rootFile,
            List<Path> partFiles,
            Map<Path, List<Statement>> statementsByFile,
            List<Statement> mergedStatements,
            SemanticModel model
    ) {
    }

    public record ProjectAnalysisResult(
            boolean succeeded,
            Path rootModuleFile,
            List<AnalyzedModule> modules,
            Map<Path, List<FrontendIssue>> issuesByFile,
            List<String> globalErrors
    ) {
    }

    private record ParsedFileMeta(
            Map<Object, DocComment> docCommentsByNode,
            List<DocComment> moduleDocComments,
            List<Parser.DocConflict> docConflicts
    ) {
    }

    private record PositionIndex(
            Map<Path, Set<Position>> identityPositions,
            Map<Path, Set<Position>> valuePositions
    ) {
    }

    private final TargetLayout layout;
    private final LlvmNativeBackend nativeBackend;
    private final ClangDriver clangDriver;
    private final Path explicitStdlibRoot;

    public MarProjectCompiler() {
        this(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver(), null);
    }

    public MarProjectCompiler(TargetLayout layout, LlvmNativeBackend nativeBackend, ClangDriver clangDriver) {
        this(layout, nativeBackend, clangDriver, null);
    }

    public MarProjectCompiler(
            TargetLayout layout,
            LlvmNativeBackend nativeBackend,
            ClangDriver clangDriver,
            Path explicitStdlibRoot
    ) {
        this.layout = layout;
        this.nativeBackend = nativeBackend;
        this.clangDriver = clangDriver;
        this.explicitStdlibRoot = explicitStdlibRoot != null ? explicitStdlibRoot.toAbsolutePath().normalize() : null;
    }

    public TargetLayout layout() {
        return layout;
    }

    public Path explicitStdlibRoot() {
        return explicitStdlibRoot;
    }

    public CompilationResult emitIr(Path entryFile, Path sourceRoot) {
        return emitIr(entryFile, sourceRoot, null);
    }

    public CompilationResult emitIr(Path entryFile, Path sourceRoot, String entryModuleName) {
        return compileInternal(entryFile, sourceRoot, null, LlvmNativeBackend.OptLevel.O0, false, entryModuleName);
    }

    public CompilationResult buildExecutable(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            LlvmNativeBackend.OptLevel optLevel
    ) {
        return buildExecutable(entryFile, sourceRoot, outputExecutable, optLevel, null);
    }

    public CompilationResult buildExecutable(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            LlvmNativeBackend.OptLevel optLevel,
            String entryModuleName
    ) {
        return compileInternal(entryFile, sourceRoot, outputExecutable, optLevel, true, entryModuleName);
    }

    /**
     * Frontend-only project analysis (lexing, parsing, multifile assembly, imports, semantic checks, flow validation)
     * with optional in-memory file overlays for IDE/LSP responsiveness. Never invokes LLVM codegen.
     * If {@code focusFile} is a multifile child part ({@code import parent ...}), automatically redirects analysis
     * to its declared parent root module while attributing diagnostics to their exact physical files.
     */
    public ProjectAnalysisResult analyzeProject(
            Path focusFile,
            Path sourceRoot,
            Map<Path, String> inMemoryOverlays
    ) {
        Path absFocus = focusFile.toAbsolutePath().normalize();
        Map<Path, String> overlays = normalizeOverlays(inMemoryOverlays);
        if (!overlays.containsKey(absFocus) && !Files.isRegularFile(absFocus)) {
            return new ProjectAnalysisResult(
                    false,
                    absFocus,
                    List.of(),
                    Map.of(),
                    List.of("Source file not found: " + absFocus)
            );
        }

        Path absRoot = (sourceRoot != null ? sourceRoot : absFocus.getParent()).toAbsolutePath().normalize();
        final Path stdlibRoot;
        try {
            stdlibRoot = StdlibResolver.resolve(explicitStdlibRoot, absRoot).orElse(null);
        } catch (StdlibResolver.InvalidStdlibException e) {
            return new ProjectAnalysisResult(false, absFocus, List.of(), Map.of(), List.of(e.getMessage()));
        }
        List<String> errors = new ArrayList<>();
        Map<Path, List<FrontendIssue>> issuesByFile = new LinkedHashMap<>();

        Map<Path, List<Statement>> rawParsedFiles = new LinkedHashMap<>();
        Map<Path, ParsedFileMeta> parsedMetaByFile = new LinkedHashMap<>();
        Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
        Map<Path, List<Path>> partFilesByRoot = new LinkedHashMap<>();
        Map<Path, Path> childToParentMap = new LinkedHashMap<>();

        Path effectiveEntry = absFocus;
        List<Statement> focusStmts = parseFileCached(absFocus, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile);
        if (focusStmts != null) {
            List<ImportDeclarationStatement> pDirs = findDirectives(focusStmts, ImportDeclarationStatement.Kind.PARENT);
            if (pDirs.size() == 1) {
                Path focusOwnerRoot = ownerRootFor(absFocus, absRoot, stdlibRoot);
                Path candidateParent = resolveModuleFile(
                        focusOwnerRoot, pDirs.getFirst().pathSegments().stream().map(Token::lexeme).toList()
                );
                if (fileExists(candidateParent, overlays)) {
                    effectiveEntry = candidateParent;
                }
            }
        }

        List<Path> topoOrder = new ArrayList<>();
        Set<Path> visiting = new LinkedHashSet<>();
        Set<Path> visited = new HashSet<>();

        if (focusStmts != null) {
            discoverAndParse(
                    effectiveEntry, absRoot, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                    partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile
            );
        }

        Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
        ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
            @Override
            public Optional<SemanticModel> resolveModule(List<String> segments) {
                Path candidate = resolveModuleFileWithFallback(absRoot, stdlibRoot, segments, overlays);
                return Optional.ofNullable(modelsByPath.get(candidate));
            }

            @Override
            public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                List<SemanticModel> found = new ArrayList<>();
                for (Path file : listMarFilesInWildcardDirectory(absRoot, stdlibRoot, directorySegments, overlays)) {
                    if (childToParentMap.containsKey(file)) {
                        continue;
                    }
                    SemanticModel m = modelsByPath.get(file);
                    if (m != null) {
                        found.add(m);
                    }
                }
                return found;
            }
        };

        List<AnalyzedModule> analyzedModules = new ArrayList<>(topoOrder.size());
        for (Path file : topoOrder) {
            ModuleId moduleId = ModuleId.fromRelativePath(ownerRootFor(file, absRoot, stdlibRoot), file);
            List<Statement> stmts = logicalModuleStatements.getOrDefault(file, List.of());
            List<Path> parts = partFilesByRoot.getOrDefault(file, List.of());
            Map<Path, List<Statement>> perFile = new LinkedHashMap<>();
            List<Statement> rootList = rawParsedFiles.get(file);
            perFile.put(file, rootList != null ? rootList : List.of());
            for (Path part : parts) {
                List<Statement> partList = rawParsedFiles.get(part);
                perFile.put(part, partList != null ? partList : List.of());
            }

            SemanticModel model = new SemanticModel(layout, moduleId);
            attachModuleDocsAndReportConflicts(file, parts, parsedMetaByFile, model, issuesByFile);
            new ImportBinder(model, resolver).bind(stmts);
            new DeclarationCollector(model).collect(stmts);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);

            modelsByPath.put(file, model);
            analyzedModules.add(new AnalyzedModule(moduleId, file, parts, perFile, stmts, model));

            PositionIndex posIndex = parts.isEmpty() ? null : buildPositionIndex(perFile);
            for (SemanticDiagnostic diag : model.diagnostics().errors()) {
                Path ownerFile = resolveDiagnosticFile(diag.pos(), file, posIndex);
                addIssue(issuesByFile, new FrontendIssue(ownerFile, diag.pos(), diag.code(), diag.message(), false));
                errors.add(ownerFile.getFileName() + ": " + diag.format());
            }
            for (SemanticDiagnostic diag : model.diagnostics().warnings()) {
                Path ownerFile = resolveDiagnosticFile(diag.pos(), file, posIndex);
                addIssue(issuesByFile, new FrontendIssue(ownerFile, diag.pos(), diag.code(), diag.message(), true));
            }
        }

        boolean succeeded = errors.isEmpty();
        return new ProjectAnalysisResult(succeeded, effectiveEntry, analyzedModules, issuesByFile, errors);
    }

    private CompilationResult compileInternal(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            LlvmNativeBackend.OptLevel optLevel,
            boolean linkExecutable,
            String entryModuleName
    ) {
        Path absEntry = entryFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absEntry)) {
            return new CompilationResult(false, List.of(), List.of("Source file not found: " + absEntry), null);
        }

        Path absRoot = (sourceRoot != null ? sourceRoot : absEntry.getParent()).toAbsolutePath().normalize();
        final Path stdlibRoot;
        try {
            stdlibRoot = StdlibResolver.resolve(explicitStdlibRoot, absRoot).orElse(null);
        } catch (StdlibResolver.InvalidStdlibException e) {
            return new CompilationResult(false, List.of(), List.of(e.getMessage()), null);
        }
        List<String> errors = new ArrayList<>();
        Map<Path, List<FrontendIssue>> ignoredIssues = new LinkedHashMap<>();

        Map<Path, List<Statement>> rawParsedFiles = new LinkedHashMap<>();
        Map<Path, ParsedFileMeta> parsedMetaByFile = new LinkedHashMap<>();
        Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
        Map<Path, List<Path>> partFilesByRoot = new LinkedHashMap<>();
        Map<Path, Path> childToParentMap = new LinkedHashMap<>();

        List<Path> topoOrder = new ArrayList<>();
        Set<Path> visiting = new LinkedHashSet<>();
        Set<Path> visited = new HashSet<>();

        discoverAndParse(
                absEntry, absRoot, stdlibRoot, Map.of(), rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, ignoredIssues
        );
        if (!errors.isEmpty()) {
            return new CompilationResult(false, List.of(), errors, null);
        }

        Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
        ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
            @Override
            public Optional<SemanticModel> resolveModule(List<String> segments) {
                Path candidate = resolveModuleFileWithFallback(absRoot, stdlibRoot, segments, Map.of());
                return Optional.ofNullable(modelsByPath.get(candidate));
            }

            @Override
            public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                List<SemanticModel> found = new ArrayList<>();
                for (Path file : listMarFilesInWildcardDirectory(absRoot, stdlibRoot, directorySegments, Map.of())) {
                    if (childToParentMap.containsKey(file)) {
                        continue;
                    }
                    SemanticModel m = modelsByPath.get(file);
                    if (m != null) {
                        found.add(m);
                    }
                }
                return found;
            }
        };

        for (Path file : topoOrder) {
            ModuleId moduleId = ModuleId.fromRelativePath(ownerRootFor(file, absRoot, stdlibRoot), file);
            List<Statement> stmts = logicalModuleStatements.get(file);
            List<Path> parts = partFilesByRoot.getOrDefault(file, List.of());
            SemanticModel model = new SemanticModel(layout, moduleId);
            attachModuleDocsAndReportConflicts(file, parts, parsedMetaByFile, model, ignoredIssues);

            new ImportBinder(model, resolver).bind(stmts);
            new DeclarationCollector(model).collect(stmts);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);

            modelsByPath.put(file, model);
            if (model.hasErrors()) {
                PositionIndex posIndex = null;
                if (!parts.isEmpty()) {
                    Map<Path, List<Statement>> perFile = new LinkedHashMap<>();
                    List<Statement> rootList = rawParsedFiles.get(file);
                    perFile.put(file, rootList != null ? rootList : List.of());
                    for (Path part : parts) {
                        List<Statement> partList = rawParsedFiles.get(part);
                        perFile.put(part, partList != null ? partList : List.of());
                    }
                    posIndex = buildPositionIndex(perFile);
                }
                for (SemanticDiagnostic diag : model.diagnostics().errors()) {
                    Path ownerFile = resolveDiagnosticFile(diag.pos(), file, posIndex);
                    errors.add(ownerFile.getFileName() + ": " + diag);
                }
            }
        }

        if (!errors.isEmpty()) {
            return new CompilationResult(false, List.of(), errors, null);
        }

        List<Path> mainModules = new ArrayList<>();
        for (Path file : topoOrder) {
            if (modelsByPath.get(file).getMainFunction().isPresent()) {
                mainModules.add(file);
            }
        }

        Path selectedEntryFile;
        if (entryModuleName != null && !entryModuleName.isBlank()) {
            Path matched = null;
            for (Path file : topoOrder) {
                if (modelsByPath.get(file).moduleId().qualifiedName().equals(entryModuleName)) {
                    matched = file;
                    break;
                }
            }
            if (matched == null) {
                return new CompilationResult(
                        false,
                        List.of(),
                        List.of("Entry module '" + entryModuleName + "' was not found in the compilation graph."),
                        null
                );
            }
            if (modelsByPath.get(matched).getMainFunction().isEmpty()) {
                return new CompilationResult(
                        false,
                        List.of(),
                        List.of("Selected entry module '" + entryModuleName + "' does not declare a 'main' function."),
                        null
                );
            }
            selectedEntryFile = matched;
        } else if (mainModules.size() > 1) {
            List<String> names = mainModules.stream()
                    .map(p -> modelsByPath.get(p).moduleId().qualifiedName())
                    .toList();
            return new CompilationResult(
                    false,
                    List.of(),
                    List.of("Multiple 'main' functions found in modules: " + names
                            + ". Specify which one to use with '--entry <module>'."),
                    null
            );
        } else if (mainModules.size() == 1) {
            selectedEntryFile = mainModules.getFirst();
        } else {
            selectedEntryFile = absEntry;
        }

        for (Path file : topoOrder) {
            modelsByPath.get(file).setEntryModule(file.equals(selectedEntryFile));
        }

        Map<Path, CompiledModule> compiledByPath = new LinkedHashMap<>();
        List<String> dependencyInits = new ArrayList<>();

        for (Path file : topoOrder) {
            if (file.equals(selectedEntryFile)) {
                continue;
            }
            SemanticModel model = modelsByPath.get(file);
            List<Statement> stmts = logicalModuleStatements.get(file);
            String ir = new LlvmCodeGenerator(model).generate(stmts);
            compiledByPath.put(file, new CompiledModule(model.moduleId(), file, stmts, model, ir));
            model.getModuleInitFunctionName().ifPresent(dependencyInits::add);
        }

        SemanticModel entryModel = modelsByPath.get(selectedEntryFile);
        List<Statement> entryStmts = logicalModuleStatements.get(selectedEntryFile);
        entryModel.setDependencyInitFunctions(dependencyInits);
        String entryIr = new LlvmCodeGenerator(entryModel).generate(entryStmts);
        compiledByPath.put(
                selectedEntryFile,
                new CompiledModule(entryModel.moduleId(), selectedEntryFile, entryStmts, entryModel, entryIr)
        );

        List<CompiledModule> compiledModules = new ArrayList<>(topoOrder.size());
        for (Path file : topoOrder) {
            compiledModules.add(compiledByPath.get(file));
        }

        if (!linkExecutable) {
            return new CompilationResult(true, compiledModules, List.of(), null);
        }

        if (!clangDriver.isClangAvailable()) {
            return new CompilationResult(false, compiledModules, List.of("clang is not available on PATH."), null);
        }

        Path tempObjDir = null;
        try {
            tempObjDir = Files.createTempDirectory("mar-build-");
            String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
            List<Path> objFiles = new ArrayList<>(compiledModules.size());

            for (int i = 0; i < compiledModules.size(); i++) {
                CompiledModule mod = compiledModules.get(i);
                Path objFile = tempObjDir.resolve("mod_" + i + "_" + mod.moduleId().moduleSimpleName() + objExt);
                nativeBackend.emitObjectFile(mod.llvmIr(), objFile, optLevel, layout.platform());
                objFiles.add(objFile);
            }

            ClangDriver.ProcessResult linkRes = clangDriver.linkObjectFiles(objFiles, outputExecutable);
            if (!linkRes.succeeded()) {
                return new CompilationResult(
                        false,
                        compiledModules,
                        List.of("Linking failed:\n" + linkRes.output()),
                        null
                );
            }

            return new CompilationResult(
                    true,
                    compiledModules,
                    List.of(),
                    ClangDriver.normalizeExecutablePath(outputExecutable)
            );
        } catch (Exception e) {
            return new CompilationResult(false, compiledModules, List.of("Build failed: " + e.getMessage()), null);
        } finally {
            deleteDirectoryQuietly(tempObjDir);
        }
    }

    private List<Statement> parseFileCached(
            Path file,
            Map<Path, String> overlays,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile
    ) {
        if (rawParsedFiles.containsKey(file)) {
            return rawParsedFiles.get(file);
        }
        try {
            List<Token> tokens;
            Map<Token, List<com.mar.compiler.parser.DocumentationParser.RawDocComment>> leadingDocs;
            List<com.mar.compiler.parser.DocumentationParser.RawDocComment> rawModuleDocs;
            String overlay = overlays.get(file);
            if (overlay != null) {
                try (Lexer lexer = new Lexer(overlay)) {
                    tokens = lexer.getTokens();
                    leadingDocs = lexer.getLeadingDocComments();
                    rawModuleDocs = lexer.getModuleDocComments();
                }
            } else {
                try (Lexer lexer = new Lexer(Files.newBufferedReader(file, StandardCharsets.UTF_8))) {
                    tokens = lexer.getTokens();
                    leadingDocs = lexer.getLeadingDocComments();
                    rawModuleDocs = lexer.getModuleDocComments();
                }
            }
            Parser parser = new Parser(tokens, leadingDocs, rawModuleDocs);
            List<Statement> rawStmts = parser.parseStatements(_ -> true);
            if (!PlatformFilter.isFileActive(rawStmts, layout.platform(), null)) {
                rawParsedFiles.put(file, List.of());
                parsedMetaByFile.put(file, new ParsedFileMeta(Map.of(), List.of(), List.of()));
                return List.of();
            }
            List<Statement> stmts = PlatformFilter.filterStatements(
                    rawStmts, layout.platform(), parser.getDocCommentsByNode()
            );
            rawParsedFiles.put(file, stmts);
            parsedMetaByFile.put(file, new ParsedFileMeta(
                    parser.getDocCommentsByNode(),
                    parser.getModuleDocComments(),
                    parser.getDocConflicts()
            ));
            return stmts;
        } catch (SyntaxException se) {
            Position pos = se.getPos() != null ? se.getPos() : extractPositionFromMessage(se.getMessage());
            addIssue(issuesByFile, new FrontendIssue(file, pos, "E0001", se.getMessage(), false));
            errors.add(file.getFileName() + ": " + se.getMessage());
            rawParsedFiles.put(file, null);
            return null;
        } catch (Exception e) {
            Position pos = extractPositionFromMessage(e.getMessage());
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            addIssue(issuesByFile, new FrontendIssue(file, pos, "E0000", msg, false));
            errors.add(file.getFileName() + ": " + msg);
            rawParsedFiles.put(file, null);
            return null;
        }
    }

    private List<ImportDeclarationStatement> findDirectives(List<Statement> stmts, ImportDeclarationStatement.Kind kind) {
        List<ImportDeclarationStatement> out = new ArrayList<>();
        for (Statement s : stmts) {
            if (s instanceof ImportDeclarationStatement imp && imp.kind() == kind) {
                out.add(imp);
            }
        }
        return out;
    }

    private boolean isChildPartFile(
            Path file,
            Map<Path, String> overlays,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile
    ) {
        List<Statement> stmts = parseFileCached(file, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile);
        return stmts != null && !findDirectives(stmts, ImportDeclarationStatement.Kind.PARENT).isEmpty();
    }

    private void discoverAndParse(
            Path file,
            Path sourceRoot,
            Path stdlibRoot,
            Map<Path, String> overlays,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            Map<Path, List<Statement>> logicalModuleStatements,
            Map<Path, List<Path>> partFilesByRoot,
            Map<Path, Path> childToParentMap,
            List<Path> topoOrder,
            Set<Path> visiting,
            Set<Path> visited,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile
    ) {
        if (visited.contains(file)) {
            return;
        }
        if (!visiting.add(file)) {
            String msg = "Circular import detected involving: " + file;
            errors.add(msg);
            addIssue(issuesByFile, new FrontendIssue(file, new Position(1, 1), "E2109", msg, false));
            return;
        }

        List<Statement> rootStmts = parseFileCached(file, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile);
        if (rootStmts == null) {
            visiting.remove(file);
            return;
        }

        Path fileOwnerRoot = ownerRootFor(file, sourceRoot, stdlibRoot);
        ModuleId thisModuleId = ModuleId.fromRelativePath(fileOwnerRoot, file);

        List<ImportDeclarationStatement> parentDirs = findDirectives(rootStmts, ImportDeclarationStatement.Kind.PARENT);
        if (!parentDirs.isEmpty()) {
            if (parentDirs.size() > 1) {
                recordStructuralError(file, parentDirs.get(1).pos(), "E2110",
                        "Part file '" + thisModuleId.qualifiedName() + "' cannot declare multiple 'import parent' directives.",
                        errors, issuesByFile);
            }
            ImportDeclarationStatement pDir = parentDirs.getFirst();
            Path declaredParentFile = resolveModuleFile(fileOwnerRoot, pDir.pathSegments().stream().map(Token::lexeme).toList());
            boolean handshakeConfirmed = false;
            if (fileExists(declaredParentFile, overlays)) {
                List<Statement> pStmts = parseFileCached(declaredParentFile, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile);
                if (pStmts != null) {
                    handshakeConfirmed = parentDeclaresChild(declaredParentFile, pStmts, file, fileOwnerRoot);
                }
            }
            if (!handshakeConfirmed) {
                recordStructuralError(file, pDir.pos(), "E2114",
                        "Handshake mismatch: '" + thisModuleId.qualifiedName()
                                + "' declares 'import parent " + pDir.qualifiedPath()
                                + "', but '" + pDir.qualifiedPath() + "' does not declare it via 'import child'.",
                        errors, issuesByFile);
            } else {
                recordStructuralError(file, pDir.pos(), "E2112",
                        "File '" + thisModuleId.qualifiedName()
                                + "' is a child part of module '" + pDir.qualifiedPath()
                                + "'; import '" + pDir.qualifiedPath() + "' instead.",
                        errors, issuesByFile);
            }
            visiting.remove(file);
            return;
        }

        List<Statement> mergedStatements = new ArrayList<>();
        for (Statement s : rootStmts) {
            if (!(s instanceof ImportDeclarationStatement imp && imp.isStructural())) {
                mergedStatements.add(s);
            }
        }

        Set<Path> ownedChildren = new LinkedHashSet<>();
        List<ImportDeclarationStatement> childDirs = findDirectives(rootStmts, ImportDeclarationStatement.Kind.CHILD);
        for (ImportDeclarationStatement cImp : childDirs) {
            List<String> segs = cImp.pathSegments().stream().map(Token::lexeme).toList();
            List<Path> candidateParts = new ArrayList<>();
            if (cImp.wildcard()) {
                Path dir = resolveDirectory(fileOwnerRoot, segs);
                for (Path p : listMarFilesInDirectory(dir, overlays)) {
                    if (!p.equals(file)) {
                        candidateParts.add(p);
                    }
                }
                if (candidateParts.isEmpty()) {
                    recordStructuralError(file, cImp.pos(), "E2101",
                            "No child part files found for 'import child " + cImp.qualifiedPath() + ".*'.",
                            errors, issuesByFile);
                    continue;
                }
            } else {
                Path childFile = resolveModuleFile(fileOwnerRoot, segs);
                if (childFile.equals(file)) {
                    recordStructuralError(file, cImp.pos(), "E2113",
                            "Module '" + thisModuleId.qualifiedName() + "' cannot declare itself via 'import child'.",
                            errors, issuesByFile);
                    continue;
                }
                if (!fileExists(childFile, overlays)) {
                    recordStructuralError(file, cImp.pos(), "E2101",
                            "Child part file '" + cImp.qualifiedPath() + "' not found.",
                            errors, issuesByFile);
                    continue;
                }
                candidateParts.add(childFile);
            }

            for (Path childFile : candidateParts) {
                if (!ownedChildren.add(childFile)) {
                    continue;
                }
                List<Statement> childStmts = parseFileCached(childFile, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile);
                if (childStmts == null || childStmts.isEmpty()) {
                    ownedChildren.remove(childFile);
                    continue;
                }
                ModuleId childModId = ModuleId.fromRelativePath(fileOwnerRoot, childFile);

                List<ImportDeclarationStatement> childParentDirs = findDirectives(childStmts, ImportDeclarationStatement.Kind.PARENT);
                List<ImportDeclarationStatement> childChildDirs = findDirectives(childStmts, ImportDeclarationStatement.Kind.CHILD);

                if (!childChildDirs.isEmpty()) {
                    recordStructuralError(childFile, childChildDirs.getFirst().pos(), "E2111",
                            "Part file '" + childModId.qualifiedName()
                                    + "' cannot declare 'import child' (only the root module declares its parts).",
                            errors, issuesByFile);
                    continue;
                }
                if (childParentDirs.size() > 1) {
                    recordStructuralError(childFile, childParentDirs.get(1).pos(), "E2110",
                            "Part file '" + childModId.qualifiedName()
                                    + "' cannot declare multiple 'import parent' directives.",
                            errors, issuesByFile);
                    continue;
                }
                if (childParentDirs.isEmpty()) {
                    recordStructuralError(file, cImp.pos(), "E2113",
                            "Handshake mismatch: module '" + thisModuleId.qualifiedName()
                                    + "' declares 'import child " + childModId.qualifiedName()
                                    + "', but '" + childModId.qualifiedName()
                                    + "' does not declare 'import parent " + thisModuleId.qualifiedName() + "'.",
                            errors, issuesByFile);
                    continue;
                }
                ImportDeclarationStatement declaredParent = childParentDirs.getFirst();
                Path declaredParentFile = resolveModuleFile(
                        fileOwnerRoot, declaredParent.pathSegments().stream().map(Token::lexeme).toList()
                );
                if (!declaredParentFile.equals(file)) {
                    recordStructuralError(file, cImp.pos(), "E2113",
                            "Handshake mismatch: module '" + thisModuleId.qualifiedName()
                                    + "' declares 'import child " + childModId.qualifiedName()
                                    + "', but '" + childModId.qualifiedName()
                                    + "' declares 'import parent " + declaredParent.qualifiedPath() + "'.",
                            errors, issuesByFile);
                    continue;
                }

                Path existingParent = childToParentMap.putIfAbsent(childFile, file);
                if (existingParent != null && !existingParent.equals(file)) {
                    recordStructuralError(childFile, declaredParent.pos(), "E2113",
                            "Child part '" + childModId.qualifiedName() + "' is claimed by multiple parent modules.",
                            errors, issuesByFile);
                    continue;
                }

                for (Statement s : childStmts) {
                    if (!(s instanceof ImportDeclarationStatement imp && imp.isStructural())) {
                        mergedStatements.add(s);
                    }
                }
            }
        }

        partFilesByRoot.put(file, new ArrayList<>(ownedChildren));
        logicalModuleStatements.put(file, mergedStatements);

        for (Statement stmt : mergedStatements) {
            if (!(stmt instanceof ImportDeclarationStatement imp) || imp.isStructural()) {
                continue;
            }
            List<String> segments = imp.pathSegments().stream().map(Token::lexeme).toList();
            if (imp.wildcard()) {
                for (Path target : listMarFilesInWildcardDirectory(sourceRoot, stdlibRoot, segments, overlays)) {
                    if (target.equals(file) || ownedChildren.contains(target)) {
                        continue;
                    }
                    if (isChildPartFile(target, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile)) {
                        continue;
                    }
                    discoverAndParse(
                            target, sourceRoot, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                            partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile
                    );
                }
            } else {
                Path exactFile = resolveModuleFileWithFallback(sourceRoot, stdlibRoot, segments, overlays);
                if (fileExists(exactFile, overlays) && !exactFile.equals(file)) {
                    if (ownedChildren.contains(exactFile)) {
                        recordStructuralError(file, imp.pos(), "E2112",
                                "Cannot import own child part '" + imp.qualifiedPath() + "' as a regular module.",
                                errors, issuesByFile);
                    } else {
                        discoverAndParse(
                                exactFile, sourceRoot, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                                partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile
                        );
                    }
                }
                if (segments.size() >= 2) {
                    Path parentFile = resolveModuleFileWithFallback(sourceRoot, stdlibRoot, segments.subList(0, segments.size() - 1), overlays);
                    if (fileExists(parentFile, overlays) && !parentFile.equals(file)) {
                        if (ownedChildren.contains(parentFile)) {
                            recordStructuralError(file, imp.pos(), "E2112",
                                    "Cannot import symbol from child part '"
                                            + String.join(".", segments.subList(0, segments.size() - 1)) + "'.",
                                    errors, issuesByFile);
                        } else {
                            discoverAndParse(
                                    parentFile, sourceRoot, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                                    partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile
                            );
                        }
                    }
                }
            }
        }

        visiting.remove(file);
        visited.add(file);
        topoOrder.add(file);
    }

    private static void recordStructuralError(
            Path file,
            Position pos,
            String code,
            String message,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile
    ) {
        errors.add(file.getFileName() + ": [" + code + "] " + message);
        addIssue(issuesByFile, new FrontendIssue(file, pos != null ? pos : new Position(1, 1), code, message, false));
    }

    private static void addIssue(Map<Path, List<FrontendIssue>> map, FrontendIssue issue) {
        map.computeIfAbsent(issue.file(), _ -> new ArrayList<>()).add(issue);
    }

    private static Position extractPositionFromMessage(String message) {
        if (message != null) {
            Matcher m = ROW_COL_PATTERN.matcher(message);
            if (m.find()) {
                try {
                    return new Position(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new Position(1, 1);
    }

    private static void attachModuleDocsAndReportConflicts(
            Path rootFile,
            List<Path> partFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            SemanticModel model,
            Map<Path, List<FrontendIssue>> issuesByFile
    ) {
        List<Path> orderedFiles = new ArrayList<>(1 + partFiles.size());
        orderedFiles.add(rootFile);
        orderedFiles.addAll(partFiles);

        DocComment primaryModuleDoc = null;
        for (Path physFile : orderedFiles) {
            ParsedFileMeta meta = parsedMetaByFile.get(physFile);
            if (meta == null) {
                continue;
            }
            model.registerAstDocComments(meta.docCommentsByNode());

            for (Parser.DocConflict conflict : meta.docConflicts()) {
                addIssue(issuesByFile, new FrontendIssue(
                        physFile, conflict.overwrittenDocPos(), "W2013", conflict.message(), true
                ));
            }

            for (DocComment modDoc : meta.moduleDocComments()) {
                if (primaryModuleDoc == null) {
                    primaryModuleDoc = modDoc;
                    model.setModuleDocComment(modDoc);
                } else {
                    String msg = "Conflicting module documentation comment ('/**module ... */') in module '"
                            + model.moduleId().qualifiedName()
                            + "'; only the first module documentation comment will be used.";
                    addIssue(issuesByFile, new FrontendIssue(physFile, modDoc.pos(), "W2013", msg, true));
                }
            }
        }
    }

    private static PositionIndex buildPositionIndex(Map<Path, List<Statement>> perFile) {
        Map<Path, Set<Position>> identityMap = new LinkedHashMap<>();
        Map<Path, Set<Position>> valueMap = new LinkedHashMap<>();
        for (var entry : perFile.entrySet()) {
            Set<Position> idSet = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<Position> valSet = new HashSet<>();
            collectPositions(entry.getValue(), idSet, valSet, Collections.newSetFromMap(new IdentityHashMap<>()));
            identityMap.put(entry.getKey(), idSet);
            valueMap.put(entry.getKey(), valSet);
        }
        return new PositionIndex(identityMap, valueMap);
    }

    private static void collectPositions(Object node, Set<Position> idOut, Set<Position> valOut, Set<Object> visited) {
        if (node == null || !visited.add(node)) {
            return;
        }
        if (node instanceof Position pos) {
            idOut.add(pos);
            valOut.add(pos);
            return;
        }
        if (node instanceof Token tok) {
            if (tok.pos() != null) {
                idOut.add(tok.pos());
                valOut.add(tok.pos());
            }
            return;
        }
        if (node instanceof Iterable<?> it) {
            for (Object child : it) {
                collectPositions(child, idOut, valOut, visited);
            }
            return;
        }
        if (node instanceof ASTNode ast) {
            Position p = ast.pos();
            if (p != null) {
                idOut.add(p);
                valOut.add(p);
            }
        }
        Class<?> cls = node.getClass();
        if (cls.isRecord()) {
            for (RecordComponent rc : cls.getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(node);
                    if (val instanceof ASTNode || val instanceof Token || val instanceof Position || val instanceof Iterable<?> || (val != null && val.getClass().isRecord())) {
                        collectPositions(val, idOut, valOut, visited);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
    }

    private static Path resolveDiagnosticFile(Position pos, Path defaultFile, PositionIndex posIndex) {
        if (pos == null || posIndex == null) {
            return defaultFile;
        }
        // 1. Exact Position object identity (100% immune to (row, col) collisions across child files)
        for (var entry : posIndex.identityPositions().entrySet()) {
            if (entry.getValue().contains(pos)) {
                return entry.getKey();
            }
        }
        // 2. Full 4-tuple span match (for synthesized AST spans like start.to(end))
        for (var entry : posIndex.valuePositions().entrySet()) {
            if (entry.getValue().contains(pos)) {
                return entry.getKey();
            }
        }
        return defaultFile;
    }

    private static Map<Path, String> normalizeOverlays(Map<Path, String> overlays) {
        if (overlays == null || overlays.isEmpty()) {
            return Map.of();
        }
        Map<Path, String> out = new LinkedHashMap<>(overlays.size());
        for (var e : overlays.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(e.getKey().toAbsolutePath().normalize(), e.getValue());
            }
        }
        return out;
    }

    private static boolean fileExists(Path file, Map<Path, String> overlays) {
        return overlays.containsKey(file) || Files.isRegularFile(file);
    }

    private boolean parentDeclaresChild(
            Path parentFile,
            List<Statement> parentStmts,
            Path childFile,
            Path sourceRoot
    ) {
        for (ImportDeclarationStatement cImp : findDirectives(parentStmts, ImportDeclarationStatement.Kind.CHILD)) {
            List<String> segs = cImp.pathSegments().stream().map(Token::lexeme).toList();
            if (cImp.wildcard()) {
                Path dir = resolveDirectory(sourceRoot, segs);
                if (childFile.getParent() != null && childFile.getParent().equals(dir) && !childFile.equals(parentFile)) {
                    return true;
                }
            } else if (resolveModuleFile(sourceRoot, segs).equals(childFile)) {
                return true;
            }
        }
        return false;
    }

    private static Path ownerRootFor(Path file, Path sourceRoot, Path stdlibRoot) {
        Path normFile = file.toAbsolutePath().normalize();
        if (stdlibRoot != null && normFile.startsWith(stdlibRoot)) {
            return stdlibRoot;
        }
        return sourceRoot;
    }

    public static Path resolveModuleFile(Path sourceRoot, List<String> segments) {
        Path p = sourceRoot;
        for (int i = 0; i < segments.size() - 1; i++) {
            p = p.resolve(segments.get(i));
        }
        return p.resolve(segments.getLast() + ".mar").toAbsolutePath().normalize();
    }

    private static Path resolveModuleFileWithFallback(
            Path sourceRoot,
            Path stdlibRoot,
            List<String> segments,
            Map<Path, String> overlays
    ) {
        Path primary = resolveModuleFile(sourceRoot, segments);
        if (fileExists(primary, overlays) || stdlibRoot == null) {
            return primary;
        }
        if (segments.size() == 1 && "core".equals(segments.getFirst())) {
            return primary;
        }
        Path fallback = resolveModuleFile(stdlibRoot, segments);
        return fileExists(fallback, overlays) ? fallback : primary;
    }

    private static List<Path> listMarFilesInWildcardDirectory(
            Path sourceRoot,
            Path stdlibRoot,
            List<String> segments,
            Map<Path, String> overlays
    ) {
        List<Path> primary = listMarFilesInDirectory(resolveDirectory(sourceRoot, segments), overlays);
        if (!primary.isEmpty() || stdlibRoot == null) {
            return primary;
        }
        return listMarFilesInDirectory(resolveDirectory(stdlibRoot, segments), overlays);
    }

    private static Path resolveDirectory(Path sourceRoot, List<String> segments) {
        Path p = sourceRoot;
        for (String seg : segments) {
            p = p.resolve(seg);
        }
        return p.toAbsolutePath().normalize();
    }

    private static List<Path> listMarFilesInDirectory(Path dir, Map<Path, String> overlays) {
        Set<Path> found = new TreeSet<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".mar"))
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(found::add);
            } catch (IOException ignored) {
            }
        }
        for (Path overlayPath : overlays.keySet()) {
            if (overlayPath.getParent() != null
                    && overlayPath.getParent().equals(dir)
                    && overlayPath.getFileName().toString().endsWith(".mar")) {
                found.add(overlayPath);
            }
        }
        return new ArrayList<>(found);
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
