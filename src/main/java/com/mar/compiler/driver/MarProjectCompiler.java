package com.mar.compiler.driver;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.ImportDeclarationStatement;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.TargetLayout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

public final class MarProjectCompiler {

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

    private final TargetLayout layout;
    private final LlvmNativeBackend nativeBackend;
    private final ClangDriver clangDriver;

    public MarProjectCompiler() {
        this(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
    }

    public MarProjectCompiler(TargetLayout layout, LlvmNativeBackend nativeBackend, ClangDriver clangDriver) {
        this.layout = layout;
        this.nativeBackend = nativeBackend;
        this.clangDriver = clangDriver;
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
        List<String> errors = new ArrayList<>();

        Map<Path, List<Statement>> rawParsedFiles = new LinkedHashMap<>();
        Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
        Map<Path, Path> childToParentMap = new LinkedHashMap<>();

        List<Path> topoOrder = new ArrayList<>();
        Set<Path> visiting = new LinkedHashSet<>();
        Set<Path> visited = new HashSet<>();

        discoverAndParse(
                absEntry, absRoot, rawParsedFiles, logicalModuleStatements,
                childToParentMap, topoOrder, visiting, visited, errors
        );
        if (!errors.isEmpty()) {
            return new CompilationResult(false, List.of(), errors, null);
        }

        Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
        ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
            @Override
            public Optional<SemanticModel> resolveModule(List<String> segments) {
                Path candidate = resolveModuleFile(absRoot, segments);
                return Optional.ofNullable(modelsByPath.get(candidate));
            }

            @Override
            public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                Path dir = resolveDirectory(absRoot, directorySegments);
                List<SemanticModel> found = new ArrayList<>();
                for (Path file : listMarFilesInDirectory(dir)) {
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
            ModuleId moduleId = ModuleId.fromRelativePath(absRoot, file);
            List<Statement> stmts = logicalModuleStatements.get(file);
            SemanticModel model = new SemanticModel(layout, moduleId);

            new ImportBinder(model, resolver).bind(stmts);
            new DeclarationCollector(model).collect(stmts);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);

            modelsByPath.put(file, model);
            for (SemanticDiagnostic diag : model.diagnostics().errors()) {
                errors.add(file.getFileName() + ": " + diag);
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
                nativeBackend.emitObjectFile(mod.llvmIr(), objFile, optLevel);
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
            Map<Path, List<Statement>> rawParsedFiles,
            List<String> errors
    ) {
        List<Statement> existing = rawParsedFiles.get(file);
        if (existing != null) {
            return existing;
        }
        try (Lexer lexer = new Lexer(Files.newBufferedReader(file, StandardCharsets.UTF_8))) {
            List<Token> tokens = lexer.getTokens();
            List<Statement> stmts = new Parser(tokens).parseStatements(_ -> true);
            rawParsedFiles.put(file, stmts);
            return stmts;
        } catch (Exception e) {
            errors.add(file.getFileName() + ": " + e.getMessage());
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

    private boolean isChildPartFile(Path file, Map<Path, List<Statement>> rawParsedFiles, List<String> errors) {
        List<Statement> stmts = parseFileCached(file, rawParsedFiles, errors);
        return stmts != null && !findDirectives(stmts, ImportDeclarationStatement.Kind.PARENT).isEmpty();
    }

    private void discoverAndParse(
            Path file,
            Path sourceRoot,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, List<Statement>> logicalModuleStatements,
            Map<Path, Path> childToParentMap,
            List<Path> topoOrder,
            Set<Path> visiting,
            Set<Path> visited,
            List<String> errors
    ) {
        if (visited.contains(file)) {
            return;
        }
        if (!visiting.add(file)) {
            errors.add("Circular import detected involving: " + file);
            return;
        }

        List<Statement> rootStmts = parseFileCached(file, rawParsedFiles, errors);
        if (rootStmts == null) {
            visiting.remove(file);
            return;
        }

        ModuleId thisModuleId = ModuleId.fromRelativePath(sourceRoot, file);

        List<ImportDeclarationStatement> parentDirs = findDirectives(rootStmts, ImportDeclarationStatement.Kind.PARENT);
        if (!parentDirs.isEmpty()) {
            if (parentDirs.size() > 1) {
                errors.add(file.getFileName() + ": [E2110] Part file '" + thisModuleId.qualifiedName()
                        + "' cannot declare multiple 'import parent' directives.");
            }
            ImportDeclarationStatement pDir = parentDirs.getFirst();
            Path declaredParentFile = resolveModuleFile(sourceRoot, pDir.pathSegments().stream().map(Token::lexeme).toList());
            boolean handshakeConfirmed = false;
            if (Files.isRegularFile(declaredParentFile)) {
                List<Statement> pStmts = parseFileCached(declaredParentFile, rawParsedFiles, errors);
                if (pStmts != null) {
                    handshakeConfirmed = parentDeclaresChild(declaredParentFile, pStmts, file, sourceRoot);
                }
            }
            if (!handshakeConfirmed) {
                errors.add(file.getFileName() + ": [E2114] Handshake mismatch: '" + thisModuleId.qualifiedName()
                        + "' declares 'import parent " + pDir.qualifiedPath()
                        + "', but '" + pDir.qualifiedPath() + "' does not declare it via 'import child'.");
            } else {
                errors.add(file.getFileName() + ": [E2112] File '" + thisModuleId.qualifiedName()
                        + "' is a child part of module '" + pDir.qualifiedPath()
                        + "'; import '" + pDir.qualifiedPath() + "' instead.");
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
                Path dir = resolveDirectory(sourceRoot, segs);
                for (Path p : listMarFilesInDirectory(dir)) {
                    if (!p.equals(file)) {
                        candidateParts.add(p);
                    }
                }
                if (candidateParts.isEmpty()) {
                    errors.add(file.getFileName() + ": [E2101] No child part files found for 'import child "
                            + cImp.qualifiedPath() + ".*'.");
                    continue;
                }
            } else {
                Path childFile = resolveModuleFile(sourceRoot, segs);
                if (childFile.equals(file)) {
                    errors.add(file.getFileName() + ": [E2113] Module '" + thisModuleId.qualifiedName()
                            + "' cannot declare itself via 'import child'.");
                    continue;
                }
                if (!Files.isRegularFile(childFile)) {
                    errors.add(file.getFileName() + ": [E2101] Child part file '" + cImp.qualifiedPath() + "' not found.");
                    continue;
                }
                candidateParts.add(childFile);
            }

            for (Path childFile : candidateParts) {
                if (!ownedChildren.add(childFile)) {
                    continue;
                }
                List<Statement> childStmts = parseFileCached(childFile, rawParsedFiles, errors);
                if (childStmts == null) {
                    continue;
                }
                ModuleId childModId = ModuleId.fromRelativePath(sourceRoot, childFile);

                List<ImportDeclarationStatement> childParentDirs = findDirectives(childStmts, ImportDeclarationStatement.Kind.PARENT);
                List<ImportDeclarationStatement> childChildDirs = findDirectives(childStmts, ImportDeclarationStatement.Kind.CHILD);

                if (!childChildDirs.isEmpty()) {
                    errors.add(childFile.getFileName() + ": [E2111] Part file '" + childModId.qualifiedName()
                            + "' cannot declare 'import child' (only the root module declares its parts).");
                    continue;
                }
                if (childParentDirs.size() > 1) {
                    errors.add(childFile.getFileName() + ": [E2110] Part file '" + childModId.qualifiedName()
                            + "' cannot declare multiple 'import parent' directives.");
                    continue;
                }
                if (childParentDirs.isEmpty()) {
                    errors.add(file.getFileName() + ": [E2113] Handshake mismatch: module '" + thisModuleId.qualifiedName()
                            + "' declares 'import child " + childModId.qualifiedName()
                            + "', but '" + childModId.qualifiedName()
                            + "' does not declare 'import parent " + thisModuleId.qualifiedName() + "'.");
                    continue;
                }
                ImportDeclarationStatement declaredParent = childParentDirs.getFirst();
                Path declaredParentFile = resolveModuleFile(
                        sourceRoot, declaredParent.pathSegments().stream().map(Token::lexeme).toList()
                );
                if (!declaredParentFile.equals(file)) {
                    errors.add(file.getFileName() + ": [E2113] Handshake mismatch: module '" + thisModuleId.qualifiedName()
                            + "' declares 'import child " + childModId.qualifiedName()
                            + "', but '" + childModId.qualifiedName()
                            + "' declares 'import parent " + declaredParent.qualifiedPath() + "'.");
                    continue;
                }

                Path existingParent = childToParentMap.putIfAbsent(childFile, file);
                if (existingParent != null && !existingParent.equals(file)) {
                    errors.add(childFile.getFileName() + ": [E2113] Child part '" + childModId.qualifiedName()
                            + "' is claimed by multiple parent modules.");
                    continue;
                }

                for (Statement s : childStmts) {
                    if (!(s instanceof ImportDeclarationStatement imp && imp.isStructural())) {
                        mergedStatements.add(s);
                    }
                }
            }
        }

        logicalModuleStatements.put(file, mergedStatements);

        for (Statement stmt : mergedStatements) {
            if (!(stmt instanceof ImportDeclarationStatement imp) || imp.isStructural()) {
                continue;
            }
            List<String> segments = imp.pathSegments().stream().map(Token::lexeme).toList();
            if (imp.wildcard()) {
                Path dir = resolveDirectory(sourceRoot, segments);
                for (Path target : listMarFilesInDirectory(dir)) {
                    if (target.equals(file) || ownedChildren.contains(target)) {
                        continue;
                    }
                    if (isChildPartFile(target, rawParsedFiles, errors)) {
                        continue;
                    }
                    discoverAndParse(
                            target, sourceRoot, rawParsedFiles, logicalModuleStatements,
                            childToParentMap, topoOrder, visiting, visited, errors
                    );
                }
            } else {
                Path exactFile = resolveModuleFile(sourceRoot, segments);
                if (Files.isRegularFile(exactFile) && !exactFile.equals(file)) {
                    if (ownedChildren.contains(exactFile)) {
                        errors.add(file.getFileName() + ": [E2112] Cannot import own child part '"
                                + imp.qualifiedPath() + "' as a regular module.");
                    } else {
                        discoverAndParse(
                                exactFile, sourceRoot, rawParsedFiles, logicalModuleStatements,
                                childToParentMap, topoOrder, visiting, visited, errors
                        );
                    }
                }
                if (segments.size() >= 2) {
                    Path parentFile = resolveModuleFile(sourceRoot, segments.subList(0, segments.size() - 1));
                    if (Files.isRegularFile(parentFile) && !parentFile.equals(file)) {
                        if (ownedChildren.contains(parentFile)) {
                            errors.add(file.getFileName() + ": [E2112] Cannot import symbol from child part '"
                                    + String.join(".", segments.subList(0, segments.size() - 1)) + "'.");
                        } else {
                            discoverAndParse(
                                    parentFile, sourceRoot, rawParsedFiles, logicalModuleStatements,
                                    childToParentMap, topoOrder, visiting, visited, errors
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

    private static Path resolveModuleFile(Path sourceRoot, List<String> segments) {
        Path p = sourceRoot;
        for (int i = 0; i < segments.size() - 1; i++) {
            p = p.resolve(segments.get(i));
        }
        return p.resolve(segments.getLast() + ".mar").toAbsolutePath().normalize();
    }

    private static Path resolveDirectory(Path sourceRoot, List<String> segments) {
        Path p = sourceRoot;
        for (String seg : segments) {
            p = p.resolve(seg);
        }
        return p.toAbsolutePath().normalize();
    }

    private static List<Path> listMarFilesInDirectory(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".mar"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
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
