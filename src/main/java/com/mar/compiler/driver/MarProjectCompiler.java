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

        Map<Path, List<Statement>> parsedFiles = new LinkedHashMap<>();
        List<Path> topoOrder = new ArrayList<>();
        Set<Path> visiting = new LinkedHashSet<>();
        Set<Path> visited = new HashSet<>();

        discoverAndParse(absEntry, absRoot, parsedFiles, topoOrder, visiting, visited, errors);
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
                    SemanticModel m = modelsByPath.get(file);
                    if (m != null) {
                        found.add(m);
                    }
                }
                return found;
            }
        };

        // Análise semântica em ordem topológica (dependências antes do consumidor).
        for (Path file : topoOrder) {
            ModuleId moduleId = ModuleId.fromRelativePath(absRoot, file);
            List<Statement> stmts = parsedFiles.get(file);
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

        // Seleção e validação do módulo de entrada quando múltiplos 'main' existem no grafo.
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

        // Emite IR das dependências primeiro (coletando inits em ordem topológica), e por fim o módulo de entrada.
        Map<Path, CompiledModule> compiledByPath = new LinkedHashMap<>();
        List<String> dependencyInits = new ArrayList<>();

        for (Path file : topoOrder) {
            if (file.equals(selectedEntryFile)) {
                continue;
            }
            SemanticModel model = modelsByPath.get(file);
            List<Statement> stmts = parsedFiles.get(file);
            String ir = new LlvmCodeGenerator(model).generate(stmts);
            compiledByPath.put(file, new CompiledModule(model.moduleId(), file, stmts, model, ir));
            model.getModuleInitFunctionName().ifPresent(dependencyInits::add);
        }

        SemanticModel entryModel = modelsByPath.get(selectedEntryFile);
        List<Statement> entryStmts = parsedFiles.get(selectedEntryFile);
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

    private void discoverAndParse(
            Path file,
            Path sourceRoot,
            Map<Path, List<Statement>> parsedFiles,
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

        List<Statement> stmts;
        try (Lexer lexer = new Lexer(Files.newBufferedReader(file, StandardCharsets.UTF_8))) {
            List<Token> tokens = lexer.getTokens();
            stmts = new Parser(tokens).parseStatements(_ -> true);
        } catch (Exception e) {
            errors.add(file.getFileName() + ": " + e.getMessage());
            visiting.remove(file);
            return;
        }

        parsedFiles.put(file, stmts);

        for (Statement stmt : stmts) {
            if (!(stmt instanceof ImportDeclarationStatement imp)) {
                continue;
            }
            List<String> segments = imp.pathSegments().stream().map(Token::lexeme).toList();
            if (imp.wildcard()) {
                Path dir = resolveDirectory(sourceRoot, segments);
                for (Path child : listMarFilesInDirectory(dir)) {
                    if (!child.equals(file)) {
                        discoverAndParse(child, sourceRoot, parsedFiles, topoOrder, visiting, visited, errors);
                    }
                }
            } else {
                Path exactFile = resolveModuleFile(sourceRoot, segments);
                if (Files.isRegularFile(exactFile) && !exactFile.equals(file)) {
                    discoverAndParse(exactFile, sourceRoot, parsedFiles, topoOrder, visiting, visited, errors);
                }
                if (segments.size() >= 2) {
                    Path parentFile = resolveModuleFile(sourceRoot, segments.subList(0, segments.size() - 1));
                    if (Files.isRegularFile(parentFile) && !parentFile.equals(file)) {
                        discoverAndParse(parentFile, sourceRoot, parsedFiles, topoOrder, visiting, visited, errors);
                    }
                }
            }
        }

        visiting.remove(file);
        visited.add(file);
        topoOrder.add(file);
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