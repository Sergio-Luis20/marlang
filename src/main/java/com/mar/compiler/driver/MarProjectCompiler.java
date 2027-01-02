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
import com.mar.compiler.semantic.pass.DevirtualizationAnalyzer;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.TargetLayout;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    public record BuildOptions(
            LlvmNativeBackend.OptLevel optLevel,
            boolean useCache,
            Path cacheDir,
            boolean verifyIr,
            boolean parallelCodegen,
            boolean useFastLinker,
            boolean allowCachedExecutable,
            boolean reportTimings,
            List<Path> libraryPaths,
            List<String> extraLinks,
            List<Path> resourceDirs
    ) {
        public BuildOptions {
            Objects.requireNonNull(optLevel, "optLevel cannot be null");
            libraryPaths = libraryPaths != null ? List.copyOf(libraryPaths) : List.of();
            extraLinks = extraLinks != null ? List.copyOf(extraLinks) : List.of();
            resourceDirs = resourceDirs != null ? List.copyOf(resourceDirs) : List.of();
        }

        public BuildOptions(
                LlvmNativeBackend.OptLevel optLevel,
                boolean useCache,
                Path cacheDir,
                boolean verifyIr,
                boolean parallelCodegen,
                boolean useFastLinker,
                boolean allowCachedExecutable,
                boolean reportTimings
        ) {
            this(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, List.of(), List.of(), List.of());
        }

        public BuildOptions(
                LlvmNativeBackend.OptLevel optLevel,
                boolean useCache,
                Path cacheDir,
                boolean verifyIr,
                boolean parallelCodegen,
                boolean useFastLinker,
                boolean allowCachedExecutable,
                boolean reportTimings,
                List<Path> libraryPaths,
                List<String> extraLinks
        ) {
            this(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, List.of());
        }

        public static BuildOptions forRun() {
            return forRun(LlvmNativeBackend.OptLevel.O0);
        }

        public static BuildOptions forRun(LlvmNativeBackend.OptLevel optLevel) {
            LlvmNativeBackend.OptLevel effective = optLevel != null ? optLevel : LlvmNativeBackend.OptLevel.O0;
            return new BuildOptions(effective, true, null, false, true, true, true, false, List.of(), List.of(), List.of());
        }

        public static BuildOptions forBuild() {
            return forBuild(LlvmNativeBackend.OptLevel.O2);
        }

        public static BuildOptions forBuild(LlvmNativeBackend.OptLevel optLevel) {
            LlvmNativeBackend.OptLevel effective = optLevel != null ? optLevel : LlvmNativeBackend.OptLevel.O2;
            return new BuildOptions(effective, true, null, false, true, true, false, false, List.of(), List.of(), List.of());
        }

        public BuildOptions withOptLevel(LlvmNativeBackend.OptLevel level) {
            return new BuildOptions(Objects.requireNonNull(level), useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withUseCache(boolean enabled) {
            return new BuildOptions(optLevel, enabled, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable && enabled, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withCacheDir(Path dir) {
            return new BuildOptions(optLevel, useCache, dir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withVerifyIr(boolean enabled) {
            return new BuildOptions(optLevel, useCache, cacheDir, enabled, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withParallelCodegen(boolean enabled) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, enabled, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withUseFastLinker(boolean enabled) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, enabled, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withAllowCachedExecutable(boolean enabled) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, enabled, reportTimings, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withReportTimings(boolean enabled) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, enabled, libraryPaths, extraLinks, resourceDirs);
        }

        public BuildOptions withLibraryPaths(List<Path> libs) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libs, extraLinks, resourceDirs);
        }

        public BuildOptions withExtraLinks(List<String> links) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, links, resourceDirs);
        }

        public BuildOptions withResourceDirs(List<Path> dirs) {
            return new BuildOptions(optLevel, useCache, cacheDir, verifyIr, parallelCodegen, useFastLinker, allowCachedExecutable, reportTimings, libraryPaths, extraLinks, dirs);
        }
    }

    public record LibraryBuildResult(
            boolean succeeded,
            Path outputArchive,
            List<CompiledModule> modules,
            List<String> errors,
            CompilationTimings timings
    ) {
    }

    public record CompilationTimings(
            long discoveryAndParseNanos,
            long semanticAnalysisNanos,
            long irGenerationNanos,
            long objectEmissionNanos,
            int totalModules,
            int irCacheHits,
            int objectCacheHits,
            long linkNanos,
            boolean executableCacheHit,
            boolean manifestCacheHit,
            boolean reusedLspAnalysis,
            String linkerUsed,
            LlvmNativeBackend.OptLevel optLevel,
            long totalNanos
    ) {
        public CompilationTimings(
                long discoveryAndParseNanos,
                long semanticAnalysisNanos,
                long irGenerationNanos,
                long objectEmissionNanos,
                int totalModules,
                int objectCacheHits,
                long linkNanos,
                boolean executableCacheHit,
                String linkerUsed,
                LlvmNativeBackend.OptLevel optLevel,
                long totalNanos
        ) {
            this(
                    discoveryAndParseNanos,
                    semanticAnalysisNanos,
                    irGenerationNanos,
                    objectEmissionNanos,
                    totalModules,
                    0,
                    objectCacheHits,
                    linkNanos,
                    executableCacheHit,
                    false,
                    false,
                    linkerUsed,
                    optLevel,
                    totalNanos
            );
        }

        public String formatSummary(Long jvmUptimeBeforeCompileMs, Long runNanos) {
            StringBuilder sb = new StringBuilder();
            sb.append("[mar timings] opt=").append(optLevel != null ? optLevel.cliFlag() : "-O0");
            if (linkerUsed != null && !linkerUsed.isBlank()) {
                sb.append(" linker=").append(linkerUsed);
            }
            if (manifestCacheHit) {
                sb.append(" (manifest cache hit)");
            } else if (reusedLspAnalysis) {
                sb.append(" (lsp analysis reused)");
            }
            sb.append(System.lineSeparator());
            if (jvmUptimeBeforeCompileMs != null) {
                sb.append(String.format(Locale.ROOT, "  jvm startup:       %6d ms%n", jvmUptimeBeforeCompileMs));
            }
            sb.append(String.format(Locale.ROOT, "  parse & discover:  %6.1f ms (%d modules)%n", discoveryAndParseNanos / 1_000_000.0, totalModules));
            sb.append(String.format(Locale.ROOT, "  semantic & flow:   %6.1f ms%n", semanticAnalysisNanos / 1_000_000.0));
            if (irCacheHits > 0) {
                sb.append(String.format(Locale.ROOT, "  llvm ir codegen:   %6.1f ms (%d/%d cached)%n", irGenerationNanos / 1_000_000.0, irCacheHits, totalModules));
            } else {
                sb.append(String.format(Locale.ROOT, "  llvm ir codegen:   %6.1f ms%n", irGenerationNanos / 1_000_000.0));
            }
            sb.append(String.format(Locale.ROOT, "  llvm obj emit:     %6.1f ms (%d/%d cached)%n", objectEmissionNanos / 1_000_000.0, objectCacheHits, totalModules));
            sb.append(String.format(Locale.ROOT, "  link:              %6.1f ms%s%n", linkNanos / 1_000_000.0, executableCacheHit ? " (exe cache hit)" : ""));
            sb.append(String.format(Locale.ROOT, "  compile total:     %6.1f ms%n", totalNanos / 1_000_000.0));
            if (runNanos != null) {
                sb.append(String.format(Locale.ROOT, "  program run:       %6.1f ms%n", runNanos / 1_000_000.0));
            }
            return sb.toString();
        }
    }

    public record CompilationResult(
            boolean succeeded,
            List<CompiledModule> modules,
            List<String> errors,
            Path outputExecutable,
            CompilationTimings timings
    ) {
        public CompilationResult(
                boolean succeeded,
                List<CompiledModule> modules,
                List<String> errors,
                Path outputExecutable
        ) {
            this(succeeded, modules, errors, outputExecutable, null);
        }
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

    public record GraphMetadata(
            Path sourceRoot,
            Path stdlibRoot,
            Map<Path, String> sourceHashesByFile,
            Map<Path, List<Path>> directDepsByModule,
            Set<Path> absentPrimaryPaths,
            Map<Path, String> wildcardDirHashes
    ) {
    }

    public record ProjectAnalysisResult(
            boolean succeeded,
            Path rootModuleFile,
            List<AnalyzedModule> modules,
            Map<Path, List<FrontendIssue>> issuesByFile,
            List<String> globalErrors,
            GraphMetadata graphMetadata
    ) {
        public ProjectAnalysisResult(
                boolean succeeded,
                Path rootModuleFile,
                List<AnalyzedModule> modules,
                Map<Path, List<FrontendIssue>> issuesByFile,
                List<String> globalErrors
        ) {
            this(succeeded, rootModuleFile, modules, issuesByFile, globalErrors, null);
        }
    }

    private static final class DiscoveryTracker {
        final Map<Path, String> sourceHashesByFile = new LinkedHashMap<>();
        final Map<Path, Set<Path>> directDepsByModule = new LinkedHashMap<>();
        final Set<Path> absentPrimaryPaths = new LinkedHashSet<>();
        final Map<Path, String> wildcardDirHashes = new LinkedHashMap<>();

        void recordDependency(Path moduleFile, Path dependencyFile) {
            if (moduleFile != null && dependencyFile != null && !moduleFile.equals(dependencyFile)) {
                directDepsByModule.computeIfAbsent(moduleFile, _ -> new LinkedHashSet<>()).add(dependencyFile);
            }
        }

        GraphMetadata toMetadata(Path sourceRoot, Path stdlibRoot) {
            Map<Path, List<Path>> depsCopy = new LinkedHashMap<>(directDepsByModule.size());
            for (var e : directDepsByModule.entrySet()) {
                depsCopy.put(e.getKey(), List.copyOf(e.getValue()));
            }
            return new GraphMetadata(
                    sourceRoot,
                    stdlibRoot,
                    Map.copyOf(sourceHashesByFile),
                    Map.copyOf(depsCopy),
                    Set.copyOf(absentPrimaryPaths),
                    Map.copyOf(wildcardDirHashes)
            );
        }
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
    private volatile Path explicitStdlibArchive;
    private record CachedParsedFile(
            long fileSize,
            long lastModifiedMillis,
            String sha256,
            boolean activeForPlatform,
            boolean isChildPart,
            List<Statement> statements,
            ParsedFileMeta meta
    ) {
    }

    private record CachedLoadedLibrary(
            long fileSize,
            long lastModifiedMillis,
            Path cacheRoot,
            MarLibArchive.LoadedLibrary library
    ) {
    }

    private final Map<String, BuildCache.CachedIr> inMemoryIrCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, BuildCache.CachedIr> eldest) {
                    return size() > 256;
                }
            }
    );
    private final ConcurrentHashMap<Path, CachedParsedFile> inMemoryParseCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, CachedLoadedLibrary> inMemoryLibraryCache = new ConcurrentHashMap<>();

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

    public Path explicitStdlibArchive() {
        return explicitStdlibArchive;
    }

    public MarProjectCompiler setExplicitStdlibArchive(Path archivePath) {
        this.explicitStdlibArchive = archivePath != null ? archivePath.toAbsolutePath().normalize() : null;
        return this;
    }

    /**
     * Resolves the effective stdlib source directory for imports, hover docs, and Go To Definition:
     * prefers the configured/auto-discovered raw {@code marstdlib} source tree, and falls back to
     * the {@code sources/} directory extracted from {@code explicitStdlibArchive} ({@code --stdlib-lib})
     * when no raw source tree is present on disk.
     */
    public Optional<Path> resolveEffectiveStdlibRoot(Path contextDir) {
        try {
            return resolveStdlibRootChecked(contextDir);
        } catch (StdlibResolver.InvalidStdlibException ignored) {
            return Optional.empty();
        }
    }

    private Optional<Path> resolveStdlibRootChecked(Path contextDir) throws StdlibResolver.InvalidStdlibException {
        // 1. Explicit --stdlib directory always wins (used for Go To Definition + docs alongside --stdlib-lib)
        if (explicitStdlibRoot != null) {
            return StdlibResolver.resolve(explicitStdlibRoot, contextDir);
        }
        // 2. If --stdlib-lib was explicitly supplied without --stdlib, prefer the archive's embedded sources/
        Path arch = this.explicitStdlibArchive;
        if (arch != null && Files.isRegularFile(arch)) {
            try {
                BuildCache cache = BuildCache.open(null).orElse(null);
                MarLibArchive.LoadedLibrary lib = loadLibraryCached(arch, cache);
                if (lib != null && Files.isDirectory(lib.sourcesRoot())) {
                    return Optional.of(lib.sourcesRoot());
                }
            } catch (IOException ignored) {
            }
        }
        // 3. Otherwise auto-discover marstdlib on disk (env/ancestors/install dir)
        return StdlibResolver.resolve(null, contextDir);
    }

    public CompilationResult emitIr(Path entryFile, Path sourceRoot) {
        return emitIr(entryFile, sourceRoot, null);
    }

    public CompilationResult emitIr(Path entryFile, Path sourceRoot, String entryModuleName) {
        return compileInternal(entryFile, sourceRoot, null, BuildOptions.forRun(LlvmNativeBackend.OptLevel.O0), false, entryModuleName, Map.of());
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
        BuildOptions opts = BuildOptions.forBuild(optLevel).withVerifyIr(true);
        return buildExecutable(entryFile, sourceRoot, outputExecutable, entryModuleName, opts);
    }

    public CompilationResult buildExecutable(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            String entryModuleName,
            BuildOptions options
    ) {
        return buildExecutable(entryFile, sourceRoot, outputExecutable, entryModuleName, options, Map.of());
    }

    public CompilationResult buildExecutable(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            String entryModuleName,
            BuildOptions options,
            Map<Path, String> inMemoryOverlays
    ) {
        BuildOptions effective = options != null ? options : BuildOptions.forBuild();
        return compileInternal(entryFile, sourceRoot, outputExecutable, effective, true, entryModuleName, inMemoryOverlays);
    }

    /**
     * Compiles {@code entryFile} into an executable suitable for immediate execution,
     * reusing the on-disk manifest, IR, object, and executable caches when enabled in {@code options}.
     */
    public CompilationResult compileForRun(
            Path entryFile,
            Path sourceRoot,
            String entryModuleName,
            BuildOptions options
    ) {
        return compileForRun(entryFile, sourceRoot, entryModuleName, options, Map.of());
    }

    /**
     * Compiles {@code entryFile} with optional in-memory file overlays (supporting warm LSP/IDE runs
     * with configurable {@link LlvmNativeBackend.OptLevel}, defaulting to {@code -O0} when omitted).
     */
    public CompilationResult compileForRun(
            Path entryFile,
            Path sourceRoot,
            String entryModuleName,
            BuildOptions options,
            Map<Path, String> inMemoryOverlays
    ) {
        BuildOptions effective = options != null ? options : BuildOptions.forRun();
        return compileInternal(entryFile, sourceRoot, null, effective, true, entryModuleName, inMemoryOverlays);
    }

    /**
     * Compiles directly from a validated, up-to-date {@link ProjectAnalysisResult} (e.g. from the warm LSP),
     * skipping discovery, lexing, parsing, semantic analysis, and flow validation. Still checks the
     * source-manifest fast path first when compiling for {@code run}.
     */
    public CompilationResult compileFromAnalysis(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            String entryModuleName,
            BuildOptions options,
            Map<Path, String> inMemoryOverlays,
            ProjectAnalysisResult analysis
    ) {
        long tStart = System.nanoTime();
        BuildOptions effective = options != null
                ? options
                : (outputExecutable == null ? BuildOptions.forRun() : BuildOptions.forBuild());
        Path absEntry = entryFile.toAbsolutePath().normalize();
        Map<Path, String> overlays = normalizeOverlays(inMemoryOverlays);
        Path absRoot = (sourceRoot != null ? sourceRoot : absEntry.getParent()).toAbsolutePath().normalize();
        GraphMetadata meta = analysis != null ? analysis.graphMetadata() : null;
        Path stdlibRoot = meta != null ? meta.stdlibRoot() : null;
        if (stdlibRoot == null) {
            try {
                stdlibRoot = resolveStdlibRootChecked(absRoot).orElse(null);
            } catch (StdlibResolver.InvalidStdlibException e) {
                return new CompilationResult(false, List.of(), List.of(e.getMessage()), null);
            }
        }

        // Fast path: unchanged source manifest skips even IR/obj/link
        CompilationResult manifestHit = tryManifestFastPath(
                absEntry, absRoot, stdlibRoot, entryModuleName, effective, outputExecutable, overlays, tStart, true
        );
        if (manifestHit != null) {
            return manifestHit;
        }

        if (analysis == null || !analysis.succeeded() || analysis.modules().isEmpty()) {
            return compileInternal(entryFile, sourceRoot, outputExecutable, effective, true, entryModuleName, inMemoryOverlays);
        }

        BuildCache libCache = effective.useCache() ? BuildCache.open(effective.cacheDir()).orElse(null) : null;
        List<MarLibArchive.LoadedLibrary> loadedLibs = new ArrayList<>();
        MarLibArchive.LoadedLibrary precompiledStdlib = null;
        try {
            loadedLibs = loadLibraries(effective.libraryPaths(), libCache);
            precompiledStdlib = discoverPrecompiledStdlib(stdlibRoot, libCache, effective);

            List<Path> topoOrder = new ArrayList<>(analysis.modules().size());
            Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
            Map<Path, List<Path>> partFilesByRoot = new LinkedHashMap<>();
            Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
            for (AnalyzedModule am : analysis.modules()) {
                topoOrder.add(am.rootFile());
                logicalModuleStatements.put(am.rootFile(), am.mergedStatements());
                partFilesByRoot.put(am.rootFile(), am.partFiles());
                modelsByPath.put(am.rootFile(), am.model());
            }

            return compileBackend(
                    absEntry,
                    absRoot,
                    loadedLibs,
                    precompiledStdlib,
                    stdlibRoot,
                    entryModuleName,
                    effective,
                    true,
                    outputExecutable,
                    topoOrder,
                    logicalModuleStatements,
                    partFilesByRoot,
                    modelsByPath,
                    meta,
                    0L,
                    0L,
                    tStart,
                    true
            );
        } catch (IOException e) {
            return new CompilationResult(false, List.of(), List.of("Failed to load .marlib dependency: " + e.getMessage()), null);
        } finally {
            cleanupTempLibraries(loadedLibs, precompiledStdlib);
        }
    }

    /**
     * Frontend-only project analysis (lexing, parsing, multifile assembly, imports, semantic checks, flow validation)
     * with optional in-memory file overlays for IDE/LSP responsiveness. Never invokes LLVM codegen.
     * If {@code focusFile} is a multifile child part ({@code import parent ...}), automatically redirects analysis
     * to its declared parent root module while attributing diagnostics to their exact physical files.
     */
    /**
     * Compiles a Mar library source tree into a precompiled {@code .marlib} archive containing
     * {@code manifest.yml}, {@code sources/}, and precompiled native {@code objects/}.
     */
    public LibraryBuildResult buildMarLib(
            String name,
            String version,
            Path sourceRoot,
            List<Path> rootModules,
            Path outputArchive,
            BuildOptions options
    ) {
        return buildMarLib(name, version, sourceRoot, rootModules, List.of(), outputArchive, options);
    }

    /**
     * Compiles a Mar library source tree and optional resource directories into a precompiled
     * {@code .marlib} archive containing {@code manifest.yml}, {@code sources/}, {@code objects/},
     * and {@code resources/}.
     */
    public LibraryBuildResult buildMarLib(
            String name,
            String version,
            Path sourceRoot,
            List<Path> rootModules,
            List<Path> resourceDirs,
            Path outputArchive,
            BuildOptions options
    ) {
        Path normSrc = sourceRoot != null ? sourceRoot.toAbsolutePath().normalize() : null;
        boolean autoStdlib = "marstdlib".equals(name)
                || (normSrc != null && Files.isRegularFile(normSrc.resolve("core.mar")));
        return buildMarLibInternal(name, version, sourceRoot, rootModules, resourceDirs, outputArchive, options, autoStdlib);
    }

    /**
     * Precompiles all concrete modules of {@code marstdlib} (excluding embedded {@code core})
     * into a reusable {@code .marlib} archive. If {@code outputArchive} is {@code null}, stores
     * the archive in {@code <cache>/stdlib/marstdlib-<triple>-<fp>.marlib} where future
     * {@code mar run} and {@code mar build} invocations discover it automatically.
     */
    public LibraryBuildResult precompileStdlib(
            Path stdlibDirOverride,
            Path outputArchive,
            BuildOptions options
    ) {
        BuildOptions effective = options != null ? options : BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O2);
        Path stdlibRoot;
        try {
            stdlibRoot = StdlibResolver.resolve(
                    stdlibDirOverride != null ? stdlibDirOverride : explicitStdlibRoot,
                    Path.of(".").toAbsolutePath().normalize()
            ).orElse(null);
        } catch (StdlibResolver.InvalidStdlibException e) {
            return new LibraryBuildResult(false, null, List.of(), List.of(e.getMessage()), null);
        }
        if (stdlibRoot == null) {
            return new LibraryBuildResult(false, null, List.of(), List.of("Could not locate marstdlib directory."), null);
        }

        Path finalOut = outputArchive;
        if (finalOut == null) {
            BuildCache cache = BuildCache.open(effective.cacheDir()).orElse(null);
            if (cache == null) {
                return new LibraryBuildResult(false, null, List.of(), List.of("Could not initialize BuildCache for precompiled marstdlib."), null);
            }
            String triple = nativeBackend.resolveEffectiveTriple(layout.platform());
            String fp = BuildCache.compilerFingerprint();
            finalOut = cache.stdlibDir().resolve(MarLibArchive.precompiledStdlibFileName(triple, fp));
        }

        List<Path> stdlibRoots;
        try {
            stdlibRoots = discoverLibraryRootModules(stdlibRoot, true);
        } catch (IOException e) {
            return new LibraryBuildResult(false, null, List.of(), List.of("Failed to scan marstdlib: " + e.getMessage()), null);
        }
        if (stdlibRoots.isEmpty()) {
            return new LibraryBuildResult(false, null, List.of(), List.of("No modules found in marstdlib: " + stdlibRoot), null);
        }
        Path stdlibPkgRoot = stdlibRoot.endsWith(Path.of("src/mar")) && stdlibRoot.getParent() != null
                ? stdlibRoot.getParent().getParent()
                : stdlibRoot;
        List<Path> stdlibRes = new ArrayList<>();
        for (Path cand : List.of(
                stdlibPkgRoot.resolve("src/resources").normalize(),
                stdlibPkgRoot.resolve("resources").normalize(),
                stdlibRoot.resolve("resources").normalize()
        )) {
            if (Files.isDirectory(cand) && !stdlibRes.contains(cand)) {
                stdlibRes.add(cand);
            }
        }
        return buildMarLibInternal("marstdlib", "0.1.7", stdlibRoot, stdlibRoots, stdlibRes, finalOut, effective, true);
    }

    private LibraryBuildResult buildMarLibInternal(
            String name,
            String version,
            Path sourceRoot,
            List<Path> rootModules,
            List<Path> resourceDirs,
            Path outputArchive,
            BuildOptions options,
            boolean isStdlibBuild
    ) {
        long tStart = System.nanoTime();
        BuildOptions effective = options != null ? options : BuildOptions.forBuild();
        Path absRoot = sourceRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(absRoot)) {
            return new LibraryBuildResult(false, null, List.of(), List.of("Library source directory not found: " + absRoot), null);
        }

        final Path stdlibRoot;
        if (isStdlibBuild) {
            stdlibRoot = absRoot;
        } else {
            try {
                stdlibRoot = resolveStdlibRootChecked(absRoot).orElse(null);
            } catch (StdlibResolver.InvalidStdlibException e) {
                return new LibraryBuildResult(false, null, List.of(), List.of(e.getMessage()), null);
            }
        }

        BuildCache cache = effective.useCache() ? BuildCache.open(effective.cacheDir()).orElse(null) : null;
        List<MarLibArchive.LoadedLibrary> loadedLibs = List.of();
        Path tempObjDir = null;
        try {
            loadedLibs = loadLibraries(effective.libraryPaths(), cache);
            List<Path> roots = (rootModules != null && !rootModules.isEmpty())
                    ? rootModules.stream().map(p -> p.toAbsolutePath().normalize()).toList()
                    : discoverLibraryRootModules(absRoot, isStdlibBuild);
            if (roots.isEmpty()) {
                return new LibraryBuildResult(false, null, List.of(), List.of("No root .mar modules found under: " + absRoot), null);
            }

            List<String> errors = new ArrayList<>();
            Map<Path, List<FrontendIssue>> ignoredIssues = new LinkedHashMap<>();
            Map<Path, List<Statement>> rawParsedFiles = new LinkedHashMap<>();
            Map<Path, ParsedFileMeta> parsedMetaByFile = new LinkedHashMap<>();
            Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
            Map<Path, List<Path>> partFilesByRoot = new LinkedHashMap<>();
            Map<Path, Path> childToParentMap = new LinkedHashMap<>();
            DiscoveryTracker tracker = new DiscoveryTracker();
            List<Path> topoOrder = new ArrayList<>();
            Set<Path> visiting = new LinkedHashSet<>();
            Set<Path> visited = new HashSet<>();

            long tParseStart = System.nanoTime();
            for (Path root : roots) {
                discoverAndParse(
                        root, absRoot, loadedLibs, stdlibRoot, Map.of(), rawParsedFiles, parsedMetaByFile,
                        logicalModuleStatements, partFilesByRoot, childToParentMap, topoOrder, visiting, visited,
                        errors, ignoredIssues, tracker
                );
            }
            long parseNanos = System.nanoTime() - tParseStart;
            if (!errors.isEmpty()) {
                return new LibraryBuildResult(false, null, List.of(), errors, null);
            }

            final List<MarLibArchive.LoadedLibrary> activeLibs = loadedLibs;
            long tSemStart = System.nanoTime();
            Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
            ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
                @Override
                public Optional<SemanticModel> resolveModule(List<String> segments) {
                    Path candidate = resolveModuleFileWithFallback(absRoot, activeLibs, stdlibRoot, segments, Map.of(), null);
                    return Optional.ofNullable(modelsByPath.get(candidate));
                }

                @Override
                public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                    List<SemanticModel> found = new ArrayList<>();
                    for (Path file : listMarFilesInWildcardDirectory(absRoot, activeLibs, stdlibRoot, directorySegments, Map.of(), null)) {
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

            analyzeModulesMultiPhase(
                    topoOrder, absRoot, resourceDirs, loadedLibs, stdlibRoot, rawParsedFiles, parsedMetaByFile,
                    logicalModuleStatements, partFilesByRoot, modelsByPath, resolver,
                    null, errors, ignoredIssues, false, tracker
            );
            long semNanos = System.nanoTime() - tSemStart;
            if (!errors.isEmpty()) {
                return new LibraryBuildResult(false, null, List.of(), errors, null);
            }

            List<Path> ownedModules = new ArrayList<>();
            for (Path file : topoOrder) {
                if (file.startsWith(absRoot)) {
                    modelsByPath.get(file).setEntryModule(false);
                    ownedModules.add(file);
                }
            }

            String effectiveTriple = nativeBackend.resolveEffectiveTriple(layout.platform());
            String hostCpu = nativeBackend.hostCpuName();
            String compilerFp = BuildCache.compilerFingerprint();
            String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
            LlvmNativeBackend.OptLevel optLevel = effective.optLevel();

            long tIrStart = System.nanoTime();
            List<CompiledModule> compiledModules = new ArrayList<>(ownedModules.size());
            List<String> initFns = new ArrayList<>(ownedModules.size());
            for (Path file : ownedModules) {
                SemanticModel model = modelsByPath.get(file);
                List<Statement> stmts = logicalModuleStatements.get(file);
                String ir = new LlvmCodeGenerator(model).generate(stmts);
                String initFn = model.getModuleInitFunctionName().orElse("");
                compiledModules.add(new CompiledModule(model.moduleId(), file, stmts, model, ir));
                initFns.add(initFn);
            }
            long irNanos = System.nanoTime() - tIrStart;

            long tObjStart = System.nanoTime();
            int count = compiledModules.size();
            Path[] objFiles = new Path[count];
            List<String> objKeys = new ArrayList<>(count);
            List<Integer> misses = new ArrayList<>();
            int objHits = 0;

            for (int i = 0; i < count; i++) {
                CompiledModule mod = compiledModules.get(i);
                if (cache != null) {
                    String k = cache.computeObjectKey(effectiveTriple, hostCpu, optLevel, mod.llvmIr());
                    objKeys.add(k);
                    Optional<Path> hit = cache.findCachedObject(k, objExt);
                    if (hit.isPresent()) {
                        objFiles[i] = hit.get();
                        objHits++;
                    } else {
                        misses.add(i);
                    }
                } else {
                    objKeys.add(null);
                    misses.add(i);
                }
            }

            if (cache == null && !misses.isEmpty()) {
                tempObjDir = Files.createTempDirectory("mar-libobj-");
            }
            final Path uncachedDir = tempObjDir;
            final BuildCache activeCache = cache;

            if (misses.size() == 1) {
                int idx = misses.getFirst();
                objFiles[idx] = emitSingleModuleObject(
                        compiledModules.get(idx), idx, objKeys.get(idx), objExt,
                        activeCache, uncachedDir, optLevel, effective.verifyIr()
                );
            } else if (misses.size() > 1) {
                if (effective.parallelCodegen()) {
                    int threads = Math.min(misses.size(), Math.max(1, Runtime.getRuntime().availableProcessors()));
                    ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(r, "mar-lib-codegen");
                        t.setDaemon(true);
                        return t;
                    });
                    try {
                        List<Future<Path>> futs = new ArrayList<>(misses.size());
                        for (int idx : misses) {
                            final int mIdx = idx;
                            futs.add(pool.submit(() -> emitSingleModuleObject(
                                    compiledModules.get(mIdx), mIdx, objKeys.get(mIdx), objExt,
                                    activeCache, uncachedDir, optLevel, effective.verifyIr()
                            )));
                        }
                        for (int k = 0; k < misses.size(); k++) {
                            objFiles[misses.get(k)] = futs.get(k).get();
                        }
                    } catch (ExecutionException ee) {
                        Throwable c = ee.getCause();
                        if (c instanceof Exception ex) throw ex;
                        throw new RuntimeException(c);
                    } finally {
                        pool.shutdownNow();
                    }
                } else {
                    for (int idx : misses) {
                        objFiles[idx] = emitSingleModuleObject(
                                compiledModules.get(idx), idx, objKeys.get(idx), objExt,
                                activeCache, uncachedDir, optLevel, effective.verifyIr()
                        );
                    }
                }
            }
            long objNanos = System.nanoTime() - tObjStart;

            Map<String, Path> relativeSources = new LinkedHashMap<>();
            List<MarLibArchive.ModulePackInput> packInputs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                CompiledModule mod = compiledModules.get(i);
                Path rootFile = mod.sourceFile();
                String relRoot = absRoot.relativize(rootFile).toString().replace('\\', '/');
                relativeSources.put(relRoot, rootFile);

                List<Path> parts = partFilesByRoot.getOrDefault(rootFile, List.of());
                for (Path part : parts) {
                    if (part.startsWith(absRoot)) {
                        String relPart = absRoot.relativize(part).toString().replace('\\', '/');
                        relativeSources.put(relPart, part);
                    }
                }

                String modSourceHash = computeModuleSourceFingerprint(rootFile, parts, mod.model().embeddedSourceFiles(), tracker.sourceHashesByFile);
                packInputs.add(new MarLibArchive.ModulePackInput(
                        mod.moduleId(),
                        relRoot,
                        objFiles[i],
                        initFns.get(i),
                        modSourceHash
                ));
            }
            if (isStdlibBuild) {
                try (Stream<Path> walk = Files.walk(absRoot)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".mar"))
                            .forEach(p -> {
                                String rel = absRoot.relativize(p).toString().replace('\\', '/');
                                if (!rel.equals("core.mar") && !rel.startsWith("core/")) {
                                    relativeSources.putIfAbsent(rel, p);
                                }
                            });
                }
            }

            Map<String, Path> relativeResources = PackManifest.collectResourceFiles(resourceDirs);
            List<String> mergedLinks = mergeLinks(effective.extraLinks(), loadedLibs);
            Path written = MarLibArchive.write(
                    outputArchive,
                    name,
                    version,
                    compilerFp,
                    effectiveTriple,
                    hostCpu,
                    optLevel,
                    objExt,
                    mergedLinks,
                    relativeSources,
                    relativeResources,
                    packInputs
            );

            CompilationTimings timings = new CompilationTimings(
                    parseNanos, semNanos, irNanos, objNanos, count, 0, objHits,
                    0L, false, false, false, "marlib", optLevel, System.nanoTime() - tStart
            );
            return new LibraryBuildResult(true, written, compiledModules, List.of(), timings);
        } catch (Exception e) {
            return new LibraryBuildResult(false, null, List.of(), List.of("Library build failed: " + e.getMessage()), null);
        } finally {
            deleteDirectoryQuietly(tempObjDir);
            cleanupTempLibraries(loadedLibs, null);
        }
    }

    private List<Path> discoverLibraryRootModules(Path sourceRoot, boolean skipCore) throws IOException {
        List<Path> allMar = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".mar"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .sorted()
                    .forEach(allMar::add);
        }
        List<Path> roots = new ArrayList<>();
        for (Path file : allMar) {
            String rel = sourceRoot.relativize(file).toString().replace('\\', '/');
            if (skipCore && (rel.equals("core.mar") || rel.startsWith("core/"))) {
                continue;
            }
            try {
                CachedParsedFile parsed = parseDiskFileCached(file);
                if (!parsed.activeForPlatform()) {
                    continue;
                }
                if (!parsed.isChildPart()) {
                    roots.add(file);
                }
            } catch (Exception parseEx) {
                roots.add(file);
            }
        }
        return roots;
    }

    private static String computeModuleSourceFingerprint(
            Path rootFile,
            List<Path> parts,
            Set<Path> embeddedFiles,
            Map<Path, String> fileHashes
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(fileHashes.getOrDefault(rootFile, ""));
        List<String> extraHashes = new ArrayList<>();
        for (Path p : parts) {
            extraHashes.add("part:" + p.getFileName().toString() + ":" + fileHashes.getOrDefault(p, ""));
        }
        if (embeddedFiles != null) {
            for (Path ef : embeddedFiles) {
                extraHashes.add("emb:" + ef.getFileName().toString() + ":" + fileHashes.getOrDefault(ef, ""));
            }
        }
        Collections.sort(extraHashes);
        for (String h : extraHashes) {
            sb.append('|').append(h);
        }
        return BuildCache.sha256Hex(sb.toString());
    }

    private static List<Path> resourceRootsForModule(
            Path moduleFile,
            Path absSourceRoot,
            List<Path> projectResourceDirs,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            Path stdlibRoot
    ) {
        Path normFile = moduleFile.toAbsolutePath().normalize();
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                if (normFile.startsWith(lib.sourcesRoot())) {
                    return Files.isDirectory(lib.resourcesRoot()) ? List.of(lib.resourcesRoot()) : List.of();
                }
            }
        }
        if (stdlibRoot != null && normFile.startsWith(stdlibRoot)) {
            Path stdPkg = stdlibRoot.endsWith(Path.of("src/mar")) && stdlibRoot.getParent() != null
                    ? stdlibRoot.getParent().getParent()
                    : stdlibRoot;
            List<Path> out = new ArrayList<>();
            for (Path cand : List.of(
                    stdPkg.resolve("src/resources").normalize(),
                    stdPkg.resolve("resources").normalize(),
                    stdlibRoot.resolve("resources").normalize()
            )) {
                if (Files.isDirectory(cand) && !out.contains(cand)) {
                    out.add(cand);
                }
            }
            return out;
        }

        Set<Path> roots = new LinkedHashSet<>();
        if (projectResourceDirs != null && !projectResourceDirs.isEmpty()) {
            for (int i = projectResourceDirs.size() - 1; i >= 0; i--) {
                Path d = projectResourceDirs.get(i);
                if (d != null) {
                    Path abs = d.toAbsolutePath().normalize();
                    if (Files.isDirectory(abs)) {
                        roots.add(abs);
                    }
                }
            }
        } else if (absSourceRoot != null) {
            Path siblingRes = absSourceRoot.getParent() != null
                    ? absSourceRoot.getParent().resolve(PackManifest.DEFAULT_RESOURCES_DIR).normalize()
                    : null;
            if (siblingRes != null && Files.isDirectory(siblingRes)) {
                roots.add(siblingRes);
            }
            Path innerRes = absSourceRoot.resolve(PackManifest.DEFAULT_RESOURCES_DIR).normalize();
            if (Files.isDirectory(innerRes)) {
                roots.add(innerRes);
            }
        }
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                if (Files.isDirectory(lib.resourcesRoot())) {
                    roots.add(lib.resourcesRoot());
                }
            }
        }
        return new ArrayList<>(roots);
    }

    private MarLibArchive.LoadedLibrary loadLibraryCached(Path archivePath, BuildCache cache) throws IOException {
        Path abs = archivePath.toAbsolutePath().normalize();
        if (cache == null) {
            return MarLibArchive.load(abs, null);
        }
        BasicFileAttributes attrs = Files.readAttributes(abs, BasicFileAttributes.class);
        long size = attrs.size();
        long mtime = attrs.lastModifiedTime().toMillis();
        Path cacheRoot = cache.rootDir();

        CachedLoadedLibrary existing = inMemoryLibraryCache.get(abs);
        if (existing != null
                && existing.fileSize() == size
                && existing.lastModifiedMillis() == mtime
                && existing.cacheRoot().equals(cacheRoot)
                && Files.isDirectory(existing.library().sourcesRoot())) {
            return existing.library();
        }

        final IOException[] loadErr = new IOException[1];
        CachedLoadedLibrary updated = inMemoryLibraryCache.compute(abs, (_, cur) -> {
            if (cur != null
                    && cur.fileSize() == size
                    && cur.lastModifiedMillis() == mtime
                    && cur.cacheRoot().equals(cacheRoot)
                    && Files.isDirectory(cur.library().sourcesRoot())) {
                return cur;
            }
            try {
                MarLibArchive.LoadedLibrary loaded = MarLibArchive.load(abs, cache);
                return new CachedLoadedLibrary(size, mtime, cacheRoot, loaded);
            } catch (IOException e) {
                loadErr[0] = e;
                return cur;
            }
        });
        if (loadErr[0] != null) {
            throw loadErr[0];
        }
        return updated.library();
    }

    private List<MarLibArchive.LoadedLibrary> loadLibraries(List<Path> libraryPaths, BuildCache cache) throws IOException {
        if (libraryPaths == null || libraryPaths.isEmpty()) {
            return List.of();
        }
        List<MarLibArchive.LoadedLibrary> out = new ArrayList<>(libraryPaths.size());
        Set<String> seenHashes = new HashSet<>();
        for (Path p : libraryPaths) {
            if (p == null) continue;
            MarLibArchive.LoadedLibrary lib = loadLibraryCached(p, cache);
            if (seenHashes.add(lib.archiveHash())) {
                out.add(lib);
            } else if (lib.tempExtracted()) {
                MarLibArchive.deleteQuietly(lib.extractedRoot());
            }
        }
        return out;
    }

    private MarLibArchive.LoadedLibrary discoverPrecompiledStdlib(
            Path stdlibRoot,
            BuildCache cache,
            BuildOptions options
    ) {
        if (options == null || options.verifyIr()) {
            return null;
        }
        String effectiveTriple = nativeBackend.resolveEffectiveTriple(layout.platform());
        String compilerFp = BuildCache.compilerFingerprint();
        List<Path> candidates = new ArrayList<>();
        Path explicitArch = this.explicitStdlibArchive;
        if (explicitArch != null) {
            candidates.add(explicitArch);
        }
        if (stdlibRoot != null) {
            if (cache != null) {
                candidates.add(cache.stdlibDir().resolve(MarLibArchive.precompiledStdlibFileName(effectiveTriple, compilerFp)));
            }
            if (stdlibRoot.getParent() != null) {
                candidates.add(stdlibRoot.getParent().resolve("marstdlib" + MarLibArchive.EXTENSION));
            }
            candidates.add(stdlibRoot.resolve("marstdlib" + MarLibArchive.EXTENSION));
            Path pkgRoot = stdlibRoot.endsWith(Path.of("src/mar")) && stdlibRoot.getParent() != null
                    ? stdlibRoot.getParent().getParent()
                    : null;
            if (pkgRoot != null) {
                candidates.add(pkgRoot.resolve("build/marstdlib" + MarLibArchive.EXTENSION).normalize());
                candidates.add(pkgRoot.resolve("marstdlib" + MarLibArchive.EXTENSION).normalize());
            }
        }

        for (Path cand : candidates) {
            if (Files.isRegularFile(cand)) {
                try {
                    return loadLibraryCached(cand, cache);
                } catch (IOException ignored) {
                }
            }
        }
        return null;
    }

    private static void cleanupTempLibraries(
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            MarLibArchive.LoadedLibrary precompiledStdlib
    ) {
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                if (lib != null && lib.tempExtracted()) {
                    MarLibArchive.deleteQuietly(lib.extractedRoot());
                }
            }
        }
        if (precompiledStdlib != null && precompiledStdlib.tempExtracted()) {
            MarLibArchive.deleteQuietly(precompiledStdlib.extractedRoot());
        }
    }

    private static List<String> mergeLinks(List<String> explicitLinks, List<MarLibArchive.LoadedLibrary> loadedLibs) {
        Set<String> merged = new LinkedHashSet<>();
        if (explicitLinks != null) {
            for (String l : explicitLinks) {
                if (l != null && !l.isBlank()) merged.add(l.trim());
            }
        }
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                if (lib.manifest() != null) {
                    for (String l : lib.manifest().links()) {
                        if (l != null && !l.isBlank()) merged.add(l.trim());
                    }
                }
            }
        }
        return new ArrayList<>(merged);
    }

    public ProjectAnalysisResult analyzeProject(
            Path focusFile,
            Path sourceRoot,
            Map<Path, String> inMemoryOverlays
    ) {
        return analyzeProject(focusFile, sourceRoot, inMemoryOverlays, List.of(), List.of());
    }

    public ProjectAnalysisResult analyzeProject(
            Path focusFile,
            Path sourceRoot,
            Map<Path, String> inMemoryOverlays,
            List<Path> libraryPaths
    ) {
        return analyzeProject(focusFile, sourceRoot, inMemoryOverlays, libraryPaths, List.of());
    }

    public ProjectAnalysisResult analyzeProject(
            Path focusFile,
            Path sourceRoot,
            Map<Path, String> inMemoryOverlays,
            List<Path> libraryPaths,
            List<Path> resourceDirs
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
            stdlibRoot = resolveStdlibRootChecked(absRoot).orElse(null);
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
        DiscoveryTracker tracker = new DiscoveryTracker();

        BuildCache libCache = BuildCache.open(null).orElse(null);
        List<MarLibArchive.LoadedLibrary> loadedLibs;
        try {
            loadedLibs = loadLibraries(libraryPaths, libCache);
        } catch (IOException e) {
            return new ProjectAnalysisResult(false, absFocus, List.of(), Map.of(), List.of("Failed to load .marlib dependency: " + e.getMessage()));
        }

        Path effectiveEntry = absFocus;
        List<Statement> focusStmts = parseFileCached(absFocus, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker);
        if (focusStmts != null) {
            List<ImportDeclarationStatement> pDirs = findDirectives(focusStmts, ImportDeclarationStatement.Kind.PARENT);
            if (pDirs.size() == 1) {
                Path focusOwnerRoot = ownerRootFor(absFocus, absRoot, loadedLibs, stdlibRoot);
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
                    effectiveEntry, absRoot, loadedLibs, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                    partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile, tracker
            );
        }

        final List<MarLibArchive.LoadedLibrary> activeLibs = loadedLibs;
        Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
        ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
            @Override
            public Optional<SemanticModel> resolveModule(List<String> segments) {
                Path candidate = resolveModuleFileWithFallback(absRoot, activeLibs, stdlibRoot, segments, overlays, null);
                return Optional.ofNullable(modelsByPath.get(candidate));
            }

            @Override
            public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                List<SemanticModel> found = new ArrayList<>();
                for (Path file : listMarFilesInWildcardDirectory(absRoot, activeLibs, stdlibRoot, directorySegments, overlays, null)) {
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
        analyzeModulesMultiPhase(
                topoOrder, absRoot, resourceDirs, loadedLibs, stdlibRoot, rawParsedFiles, parsedMetaByFile,
                logicalModuleStatements, partFilesByRoot, modelsByPath, resolver,
                analyzedModules, errors, issuesByFile, true, tracker
        );

        boolean succeeded = errors.isEmpty();
        return new ProjectAnalysisResult(
                succeeded,
                effectiveEntry,
                analyzedModules,
                issuesByFile,
                errors,
                tracker.toMetadata(absRoot, stdlibRoot)
        );
    }

    /**
     * Runs multi-phase semantic analysis across all discovered modules simultaneously so
     * intra-project cyclic imports (direct, transitive, single-symbol, wildcard, and cyclic
     * {@code public import} re-exports) resolve types, hierarchies, layouts, functions, and
     * globals deterministically while still catching illegal cross-module inheritance cycles
     * ({@code E2040}) and by-value struct inclusion cycles ({@code E2033}).
     */
    private void analyzeModulesMultiPhase(
            List<Path> moduleOrder,
            Path absRoot,
            List<Path> projectResourceDirs,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            Path stdlibRoot,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            Map<Path, List<Statement>> logicalModuleStatements,
            Map<Path, List<Path>> partFilesByRoot,
            Map<Path, SemanticModel> modelsByPath,
            ImportBinder.ModuleResolver resolver,
            List<AnalyzedModule> analyzedModulesOut,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile,
            boolean recordIssuesByFile,
            DiscoveryTracker tracker
    ) {
        Map<ModuleId, Path> rootFileByModuleId = new HashMap<>();
        Map<ModuleId, Map<Path, List<Statement>>> perFileByModuleId = new HashMap<>();
        Map<ModuleId, PositionIndex> posIndexByModuleId = new HashMap<>();
        Map<Path, DeclarationCollector> collectorsByPath = new LinkedHashMap<>();
        Map<ModuleId, DeclarationCollector> collectorsByModule = new HashMap<>();
        Map<Path, List<Statement>> stmtsByPath = new LinkedHashMap<>();
        Map<Path, List<Path>> partsByPath = new LinkedHashMap<>();
        Map<Path, Map<Path, List<Statement>>> perFileByPath = new LinkedHashMap<>();

        // Setup: instantiate SemanticModel & DeclarationCollector for every module in the graph.
        for (Path file : moduleOrder) {
            Path ownerRoot = ownerRootFor(file, absRoot, loadedLibs, stdlibRoot);
            ModuleId moduleId = ModuleId.fromRelativePath(ownerRoot, file);
            List<Statement> stmts = logicalModuleStatements.getOrDefault(file, List.of());
            List<Path> parts = partFilesByRoot.getOrDefault(file, List.of());
            Map<Path, List<Statement>> perFile = new LinkedHashMap<>();
            List<Statement> rootList = rawParsedFiles.get(file);
            perFile.put(file, rootList != null ? rootList : List.of());
            for (Path part : parts) {
                List<Statement> partList = rawParsedFiles.get(part);
                perFile.put(part, partList != null ? partList : List.of());
            }
            rootFileByModuleId.put(moduleId, file);
            perFileByModuleId.put(moduleId, perFile);
            stmtsByPath.put(file, stmts);
            partsByPath.put(file, parts);
            perFileByPath.put(file, perFile);

            SemanticModel model = new SemanticModel(layout, moduleId);
            model.setResourceRoots(resourceRootsForModule(file, absRoot, projectResourceDirs, loadedLibs, stdlibRoot));
            if (!parts.isEmpty()) {
                for (var entry : perFile.entrySet()) {
                    model.registerSourceFileStatements(formatTraceFileName(ownerRoot, entry.getKey()), entry.getValue());
                }
            }
            attachModuleDocsAndReportConflicts(file, parts, parsedMetaByFile, model, issuesByFile);
            modelsByPath.put(file, model);

            DeclarationCollector collector = new DeclarationCollector(model);
            collectorsByPath.put(file, collector);
            collectorsByModule.put(moduleId, collector);
        }

        // Phase 1: Register all type headers & generic type templates across every module.
        for (Path file : moduleOrder) {
            collectorsByPath.get(file).collectPhase1TypeHeaders(stmtsByPath.get(file));
        }

        // Phase 2: Bind module aliases, imported types, and public type re-exports to a fixed point.
        int maxRounds = Math.max(2, moduleOrder.size() + 2);
        for (int round = 0; round < maxRounds; round++) {
            int before = totalBoundSymbolCount(moduleOrder, modelsByPath);
            for (Path file : moduleOrder) {
                new ImportBinder(modelsByPath.get(file), resolver, true, false).bind(stmtsByPath.get(file));
            }
            int after = totalBoundSymbolCount(moduleOrder, modelsByPath);
            if (after == before) {
                break;
            }
        }

        try {
            // Phase 3a: Resolve extends/implements/permits hierarchies (catching cross-module E2040 cycles).
            for (Path file : moduleOrder) {
                collectorsByPath.get(file).collectPhase2Hierarchies();
            }

            // Phase 3b: Collect fields, properties, constructors, and methods of all composite types.
            for (Path file : moduleOrder) {
                collectorsByPath.get(file).collectPhase3TypeBodies();
            }

            // Phase 3c: Refresh imported type metadata now that cyclic peer types have their members & hierarchies.
            for (Path file : moduleOrder) {
                modelsByPath.get(file).refreshImportedTypeMetadata();
            }

            // Phase 3d: Validate overrides, @Override annotations, and abstract method implementations.
            for (Path file : moduleOrder) {
                collectorsByPath.get(file).collectPhase4Contracts();
            }

            // Phase 3e: Compute composite layouts across the entire module graph (catching cross-module E2033 cycles).
            Map<CompositeSemanticType, Integer> sharedLayoutState = new IdentityHashMap<>();
            for (Path file : moduleOrder) {
                collectorsByPath.get(file).computeLayoutsCrossModule(sharedLayoutState, collectorsByModule);
            }
        } finally {
            for (Path file : moduleOrder) {
                collectorsByPath.get(file).finishTypeCollectionPhase();
            }
        }

        // Phase 4: Collect top-level functions and global variables across every module.
        for (Path file : moduleOrder) {
            collectorsByPath.get(file).collectPhase5FunctionsAndGlobals();
        }

        // Phase 5: Bind all imports (types, functions, globals, single-symbol, wildcard, public re-exports) to a fixed point,
        // then run one final pass with diagnostics enabled so every import error/warning is reported cleanly once.
        for (int round = 0; round < maxRounds; round++) {
            int before = totalBoundSymbolCount(moduleOrder, modelsByPath);
            for (Path file : moduleOrder) {
                new ImportBinder(modelsByPath.get(file), resolver, false, false).bind(stmtsByPath.get(file));
            }
            int after = totalBoundSymbolCount(moduleOrder, modelsByPath);
            if (after == before) {
                break;
            }
        }
        for (Path file : moduleOrder) {
            new ImportBinder(modelsByPath.get(file), resolver, false, true).bind(stmtsByPath.get(file));
        }
        for (Path file : moduleOrder) {
            modelsByPath.get(file).refreshImportedTypeMetadata();
        }

        // Phase 6: Analyze function/method/initializer bodies, control flow, and devirtualization.
        for (Path file : moduleOrder) {
            SemanticModel model = modelsByPath.get(file);
            List<Statement> stmts = stmtsByPath.get(file);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);
            if (!model.hasErrors()) {
                new DevirtualizationAnalyzer(model).analyze(stmts);
            }
            if (tracker != null && !model.embeddedSourceFiles().isEmpty()) {
                for (Path embFile : model.embeddedSourceFiles()) {
                    tracker.sourceHashesByFile.computeIfAbsent(embFile, p -> {
                        try {
                            return BuildCache.sha256Bytes(Files.readAllBytes(p));
                        } catch (IOException ignored) {
                            return "";
                        }
                    });
                }
            }

            if (analyzedModulesOut != null) {
                analyzedModulesOut.add(new AnalyzedModule(
                        model.moduleId(), file, partsByPath.get(file), perFileByPath.get(file), stmts, model
                ));
            }

            for (SemanticDiagnostic diag : model.diagnostics().errors()) {
                Path ownerFile = resolveDiagnosticFileForModule(
                        diag, model.moduleId(), file, rootFileByModuleId, perFileByModuleId, posIndexByModuleId
                );
                if (recordIssuesByFile) {
                    addIssue(issuesByFile, new FrontendIssue(ownerFile, diag.pos(), diag.code(), diag.message(), false));
                }
                errors.add(ownerFile.getFileName() + ": " + diag.format());
            }
            if (recordIssuesByFile) {
                for (SemanticDiagnostic diag : model.diagnostics().warnings()) {
                    Path ownerFile = resolveDiagnosticFileForModule(
                            diag, model.moduleId(), file, rootFileByModuleId, perFileByModuleId, posIndexByModuleId
                    );
                    addIssue(issuesByFile, new FrontendIssue(ownerFile, diag.pos(), diag.code(), diag.message(), true));
                }
            }
        }
    }

    private static int totalBoundSymbolCount(List<Path> moduleOrder, Map<Path, SemanticModel> modelsByPath) {
        int sum = 0;
        for (Path file : moduleOrder) {
            SemanticModel m = modelsByPath.get(file);
            if (m != null) {
                sum += m.importedAndExportedSymbolCount();
            }
        }
        return sum;
    }

    private CompilationResult tryManifestFastPath(
            Path absEntry,
            Path absRoot,
            Path stdlibRoot,
            String entryModuleName,
            BuildOptions options,
            Path outputExecutable,
            Map<Path, String> overlays,
            long tStart,
            boolean reusedLspAnalysis
    ) {
        if (!options.useCache()
                || !options.allowCachedExecutable()
                || outputExecutable != null
                || options.verifyIr()) {
            return null;
        }
        BuildCache cache = BuildCache.open(options.cacheDir()).orElse(null);
        if (cache == null) {
            return null;
        }
        String effectiveTriple = nativeBackend.resolveEffectiveTriple(layout.platform());
        String hostCpu = nativeBackend.hostCpuName();
        String linkerLabel = clangDriver.activeLinkerLabel(options.useFastLinker());
        String compilerFp = BuildCache.compilerFingerprint();
        List<String> libKeys = new ArrayList<>();
        for (Path lp : options.libraryPaths()) {
            try {
                libKeys.add(Files.isRegularFile(lp) ? BuildCache.sha256Bytes(Files.readAllBytes(lp)) : lp.toString());
            } catch (IOException ignored) {
                libKeys.add(lp.toString());
            }
        }
        String manifestKey = cache.computeManifestKey(
                absEntry, absRoot, stdlibRoot, entryModuleName,
                effectiveTriple, hostCpu, options.optLevel(), linkerLabel, compilerFp,
                libKeys, options.extraLinks()
        );
        Optional<BuildCache.ManifestHit> hitOpt = cache.findValidManifestExecutable(manifestKey, overlays, compilerFp);
        if (hitOpt.isEmpty()) {
            return null;
        }
        BuildCache.ManifestHit hit = hitOpt.get();
        CompilationTimings timings = new CompilationTimings(
                0L,
                0L,
                0L,
                0L,
                hit.moduleCount(),
                hit.moduleCount(),
                hit.moduleCount(),
                0L,
                true,
                true,
                reusedLspAnalysis,
                linkerLabel,
                options.optLevel(),
                System.nanoTime() - tStart
        );
        return new CompilationResult(true, List.of(), List.of(), hit.executable(), timings);
    }

    private CompilationResult compileInternal(
            Path entryFile,
            Path sourceRoot,
            Path outputExecutable,
            BuildOptions options,
            boolean linkExecutable,
            String entryModuleName,
            Map<Path, String> inMemoryOverlays
    ) {
        long tStart = System.nanoTime();
        Path absEntry = entryFile.toAbsolutePath().normalize();
        Map<Path, String> overlays = normalizeOverlays(inMemoryOverlays);
        if (!overlays.containsKey(absEntry) && !Files.isRegularFile(absEntry)) {
            return new CompilationResult(false, List.of(), List.of("Source file not found: " + absEntry), null);
        }

        Path absRoot = (sourceRoot != null ? sourceRoot : absEntry.getParent()).toAbsolutePath().normalize();
        final Path stdlibRoot;
        try {
            stdlibRoot = resolveStdlibRootChecked(absRoot).orElse(null);
        } catch (StdlibResolver.InvalidStdlibException e) {
            return new CompilationResult(false, List.of(), List.of(e.getMessage()), null);
        }

        if (linkExecutable) {
            CompilationResult manifestHit = tryManifestFastPath(
                    absEntry, absRoot, stdlibRoot, entryModuleName, options, outputExecutable, overlays, tStart, false
            );
            if (manifestHit != null) {
                return manifestHit;
            }
        }

        List<String> errors = new ArrayList<>();
        Map<Path, List<FrontendIssue>> ignoredIssues = new LinkedHashMap<>();

        Map<Path, List<Statement>> rawParsedFiles = new LinkedHashMap<>();
        Map<Path, ParsedFileMeta> parsedMetaByFile = new LinkedHashMap<>();
        Map<Path, List<Statement>> logicalModuleStatements = new LinkedHashMap<>();
        Map<Path, List<Path>> partFilesByRoot = new LinkedHashMap<>();
        Map<Path, Path> childToParentMap = new LinkedHashMap<>();
        DiscoveryTracker tracker = new DiscoveryTracker();

        BuildCache libCache = options.useCache() ? BuildCache.open(options.cacheDir()).orElse(null) : null;
        List<MarLibArchive.LoadedLibrary> loadedLibs = List.of();
        MarLibArchive.LoadedLibrary precompiledStdlib = null;
        try {
            loadedLibs = loadLibraries(options.libraryPaths(), libCache);
            if (linkExecutable) {
                precompiledStdlib = discoverPrecompiledStdlib(stdlibRoot, libCache, options);
            }

            List<Path> topoOrder = new ArrayList<>();
            Set<Path> visiting = new LinkedHashSet<>();
            Set<Path> visited = new HashSet<>();

            long tParseStart = System.nanoTime();
            discoverAndParse(
                    absEntry, absRoot, loadedLibs, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                    partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, ignoredIssues, tracker
            );
            long parseNanos = System.nanoTime() - tParseStart;
            if (!errors.isEmpty()) {
                return new CompilationResult(false, List.of(), errors, null);
            }

            final List<MarLibArchive.LoadedLibrary> activeLibs = loadedLibs;
            long tSemStart = System.nanoTime();
            Map<Path, SemanticModel> modelsByPath = new LinkedHashMap<>();
            ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
                @Override
                public Optional<SemanticModel> resolveModule(List<String> segments) {
                    Path candidate = resolveModuleFileWithFallback(absRoot, activeLibs, stdlibRoot, segments, overlays, null);
                    return Optional.ofNullable(modelsByPath.get(candidate));
                }

                @Override
                public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                    List<SemanticModel> found = new ArrayList<>();
                    for (Path file : listMarFilesInWildcardDirectory(absRoot, activeLibs, stdlibRoot, directorySegments, overlays, null)) {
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

            analyzeModulesMultiPhase(
                    topoOrder, absRoot, options.resourceDirs(), loadedLibs, stdlibRoot, rawParsedFiles, parsedMetaByFile,
                    logicalModuleStatements, partFilesByRoot, modelsByPath, resolver,
                    null, errors, ignoredIssues, false, tracker
            );

            long semNanos = System.nanoTime() - tSemStart;
            if (!errors.isEmpty()) {
                return new CompilationResult(false, List.of(), errors, null);
            }

            return compileBackend(
                    absEntry,
                    absRoot,
                    loadedLibs,
                    precompiledStdlib,
                    stdlibRoot,
                    entryModuleName,
                    options,
                    linkExecutable,
                    outputExecutable,
                    topoOrder,
                    logicalModuleStatements,
                    partFilesByRoot,
                    modelsByPath,
                    tracker.toMetadata(absRoot, stdlibRoot),
                    parseNanos,
                    semNanos,
                    tStart,
                    false
            );
        } catch (IOException e) {
            return new CompilationResult(false, List.of(), List.of("Failed to load .marlib dependency: " + e.getMessage()), null);
        } finally {
            cleanupTempLibraries(loadedLibs, precompiledStdlib);
        }
    }

    private CompilationResult compileBackend(
            Path absEntry,
            Path absRoot,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            MarLibArchive.LoadedLibrary precompiledStdlib,
            Path stdlibRoot,
            String entryModuleName,
            BuildOptions options,
            boolean linkExecutable,
            Path outputExecutable,
            List<Path> topoOrder,
            Map<Path, List<Statement>> logicalModuleStatements,
            Map<Path, List<Path>> partFilesByRoot,
            Map<Path, SemanticModel> modelsByPath,
            GraphMetadata graphMetadata,
            long parseNanos,
            long semNanos,
            long tStart,
            boolean reusedLspAnalysis
    ) {
        LlvmNativeBackend.OptLevel optLevel = options.optLevel();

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

        BuildCache cache = (linkExecutable && options.useCache())
                ? BuildCache.open(options.cacheDir()).orElse(null)
                : null;
        String effectiveTriple = linkExecutable ? nativeBackend.resolveEffectiveTriple(layout.platform()) : "";
        String hostCpu = linkExecutable ? nativeBackend.hostCpuName() : "";
        String compilerFp = BuildCache.compilerFingerprint();

        boolean useIrCache = linkExecutable && cache != null && !options.verifyIr() && graphMetadata != null;
        Map<Path, String> transitiveIrKeys = useIrCache
                ? computeTransitiveIrKeys(topoOrder, partFilesByRoot, modelsByPath, graphMetadata, cache, compilerFp, effectiveTriple)
                : Map.of();

        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Map<Path, MarLibArchive.PrecompiledModule> precompiledByPath = new LinkedHashMap<>();
        if (linkExecutable && !options.verifyIr()) {
            Map<Path, String> sourceHashes = graphMetadata != null ? graphMetadata.sourceHashesByFile() : Map.of();
            for (Path file : topoOrder) {
                if (file.equals(selectedEntryFile)) {
                    continue;
                }
                SemanticModel model = modelsByPath.get(file);
                MarLibArchive.PrecompiledModule hit = null;
                if (loadedLibs != null) {
                    for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                        if (file.startsWith(lib.sourcesRoot())) {
                            hit = lib.findCompatibleObject(model.moduleId(), compilerFp, effectiveTriple, hostCpu, objExt).orElse(null);
                            break;
                        }
                    }
                }
                if (hit == null && precompiledStdlib != null && stdlibRoot != null && file.startsWith(stdlibRoot)) {
                    Optional<MarLibArchive.PrecompiledModule> cand = precompiledStdlib.findCompatibleObject(
                            model.moduleId(), compilerFp, effectiveTriple, hostCpu, objExt
                    );
                    if (cand.isPresent()) {
                        String curHash = computeModuleSourceFingerprint(
                                file, partFilesByRoot.getOrDefault(file, List.of()), model.embeddedSourceFiles(), sourceHashes
                        );
                        boolean fromArchiveSources = file.startsWith(precompiledStdlib.sourcesRoot());
                        if (fromArchiveSources
                                || (cand.get().sourceHash() != null && !cand.get().sourceHash().isEmpty()
                                && cand.get().sourceHash().equals(curHash))) {
                            hit = cand.get();
                        }
                    }
                }
                if (hit != null) {
                    precompiledByPath.put(file, hit);
                }
            }
        }

        long tIrStart = System.nanoTime();
        Map<Path, CompiledModule> compiledByPath = new LinkedHashMap<>();
        List<String> dependencyInits = new ArrayList<>();
        int irCacheHits = 0;

        for (Path file : topoOrder) {
            if (file.equals(selectedEntryFile)) {
                continue;
            }
            SemanticModel model = modelsByPath.get(file);
            List<Statement> stmts = logicalModuleStatements.get(file);

            MarLibArchive.PrecompiledModule precomp = precompiledByPath.get(file);
            if (precomp != null) {
                String initFn = precomp.initFunction();
                if (initFn != null && !initFn.isBlank()) {
                    model.setModuleInitFunctionName(initFn);
                    dependencyInits.add(initFn);
                }
                compiledByPath.put(file, new CompiledModule(model.moduleId(), file, stmts, model, ""));
                irCacheHits++;
                continue;
            }

            String irKey = transitiveIrKeys.get(file);
            String ir = null;
            String initFn = null;

            if (useIrCache && irKey != null) {
                BuildCache.CachedIr memHit = inMemoryIrCache.get(irKey);
                if (memHit != null) {
                    ir = memHit.llvmIr();
                    initFn = memHit.initFunctionName();
                    irCacheHits++;
                } else {
                    Optional<BuildCache.CachedIr> diskHit = cache.findCachedIr(irKey);
                    if (diskHit.isPresent()) {
                        ir = diskHit.get().llvmIr();
                        initFn = diskHit.get().initFunctionName();
                        inMemoryIrCache.put(irKey, diskHit.get());
                        irCacheHits++;
                    }
                }
            }

            if (ir == null) {
                ir = new LlvmCodeGenerator(model).generate(stmts);
                initFn = model.getModuleInitFunctionName().orElse(null);
                if (useIrCache && irKey != null) {
                    inMemoryIrCache.put(irKey, new BuildCache.CachedIr(ir, initFn));
                    cache.storeCachedIrBestEffort(irKey, ir, initFn);
                }
            } else if (initFn != null && !initFn.isBlank()) {
                model.setModuleInitFunctionName(initFn);
            }

            compiledByPath.put(file, new CompiledModule(model.moduleId(), file, stmts, model, ir));
            if (initFn != null && !initFn.isBlank()) {
                dependencyInits.add(initFn);
            }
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
        long irNanos = System.nanoTime() - tIrStart;

        if (!linkExecutable) {
            CompilationTimings timings = new CompilationTimings(
                    parseNanos, semNanos, irNanos, 0L, compiledModules.size(), irCacheHits, 0,
                    0L, false, false, reusedLspAnalysis, "", optLevel,
                    System.nanoTime() - tStart
            );
            return new CompilationResult(true, compiledModules, List.of(), null, timings);
        }

        Path tempObjDir = null;
        try {
            long tObjStart = System.nanoTime();
            int moduleCount = compiledModules.size();
            Path[] objFilesArr = new Path[moduleCount];
            List<String> orderedObjectKeys = new ArrayList<>(moduleCount);
            List<Integer> missIndices = new ArrayList<>();
            int cacheHits = 0;

            for (int i = 0; i < moduleCount; i++) {
                CompiledModule mod = compiledModules.get(i);
                MarLibArchive.PrecompiledModule precomp = precompiledByPath.get(mod.sourceFile());
                if (precomp != null) {
                    objFilesArr[i] = precomp.objectFile();
                    orderedObjectKeys.add("precomp:" + precomp.archiveHash() + ":" + mod.moduleId().qualifiedName());
                    cacheHits++;
                    continue;
                }
                if (cache != null) {
                    String objKey = cache.computeObjectKey(effectiveTriple, hostCpu, optLevel, mod.llvmIr());
                    orderedObjectKeys.add(objKey);
                    Optional<Path> cachedObj = cache.findCachedObject(objKey, objExt);
                    if (cachedObj.isPresent()) {
                        objFilesArr[i] = cachedObj.get();
                        cacheHits++;
                    } else {
                        missIndices.add(i);
                    }
                } else {
                    orderedObjectKeys.add(null);
                    missIndices.add(i);
                }
            }

            if (cache == null && !missIndices.isEmpty()) {
                tempObjDir = Files.createTempDirectory("mar-build-");
            }
            final Path uncachedDir = tempObjDir;
            final BuildCache activeCache = cache;

            if (missIndices.size() == 1) {
                int idx = missIndices.getFirst();
                objFilesArr[idx] = emitSingleModuleObject(
                        compiledModules.get(idx), idx, orderedObjectKeys.get(idx), objExt,
                        activeCache, uncachedDir, optLevel, options.verifyIr()
                );
            } else if (missIndices.size() > 1) {
                if (options.parallelCodegen()) {
                    int threads = Math.min(missIndices.size(), Math.max(1, Runtime.getRuntime().availableProcessors()));
                    ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                        Thread t = new Thread(r, "mar-llvm-codegen");
                        t.setDaemon(true);
                        return t;
                    });
                    try {
                        List<Future<Path>> futures = new ArrayList<>(missIndices.size());
                        for (int idx : missIndices) {
                            final int moduleIdx = idx;
                            Callable<Path> task = () -> emitSingleModuleObject(
                                    compiledModules.get(moduleIdx), moduleIdx, orderedObjectKeys.get(moduleIdx), objExt,
                                    activeCache, uncachedDir, optLevel, options.verifyIr()
                            );
                            futures.add(pool.submit(task));
                        }
                        for (int k = 0; k < missIndices.size(); k++) {
                            int idx = missIndices.get(k);
                            objFilesArr[idx] = futures.get(k).get();
                        }
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof Exception ex) {
                            throw ex;
                        }
                        throw new RuntimeException(cause);
                    } finally {
                        pool.shutdownNow();
                    }
                } else {
                    for (int idx : missIndices) {
                        objFilesArr[idx] = emitSingleModuleObject(
                                compiledModules.get(idx), idx, orderedObjectKeys.get(idx), objExt,
                                activeCache, uncachedDir, optLevel, options.verifyIr()
                        );
                    }
                }
            }

            List<Path> objFiles = Arrays.asList(objFilesArr);
            long objNanos = System.nanoTime() - tObjStart;

            long tLinkStart = System.nanoTime();
            List<String> effectiveLinks = mergeLinks(options.extraLinks(), loadedLibs);
            boolean useCachedExe = options.allowCachedExecutable() && outputExecutable == null && cache != null;
            String linkerLabel = clangDriver.activeLinkerLabel(options.useFastLinker());
            Path finalExe;
            boolean exeCacheHit = false;

            if (useCachedExe) {
                String exeKey = cache.computeExecutableKey(effectiveTriple, linkerLabel, orderedObjectKeys, effectiveLinks);
                Optional<Path> cachedExe = cache.findCachedExecutable(exeKey);
                if (cachedExe.isPresent()) {
                    finalExe = cachedExe.get();
                    exeCacheHit = true;
                } else {
                    Path targetExe = cache.executableFilePath(exeKey);
                    String tmpExt = ClangDriver.isWindows() ? ".tmp.exe" : ".tmp";
                    Path tmpExe = cache.createTempSibling(targetExe, tmpExt);
                    try {
                        ClangDriver.ProcessResult linkRes = linkWithFriendlyErrors(objFiles, tmpExe, options.useFastLinker(), effectiveLinks);
                        if (!linkRes.succeeded()) {
                            Files.deleteIfExists(tmpExe);
                            return new CompilationResult(
                                    false,
                                    compiledModules,
                                    List.of(linkRes.output()),
                                    null
                            );
                        }
                        finalExe = cache.publishAtomic(tmpExe, targetExe);
                        cache.pruneExecutablesBestEffort();
                    } catch (Exception linkEx) {
                        Files.deleteIfExists(tmpExe);
                        throw linkEx;
                    }
                }
            } else {
                Path targetOut = outputExecutable != null
                        ? outputExecutable
                        : Files.createTempDirectory("mar-run-").resolve("app");
                ClangDriver.ProcessResult linkRes = linkWithFriendlyErrors(objFiles, targetOut, options.useFastLinker(), effectiveLinks);
                if (!linkRes.succeeded()) {
                    return new CompilationResult(
                            false,
                            compiledModules,
                            List.of(linkRes.output()),
                            null
                    );
                }
                finalExe = ClangDriver.normalizeExecutablePath(targetOut);
            }

            long linkNanos = System.nanoTime() - tLinkStart;
            String actualLinkerLabel = clangDriver.activeLinkerLabel(options.useFastLinker());

            if (useCachedExe && !options.verifyIr() && graphMetadata != null) {
                List<String> libHashes = loadedLibs != null
                        ? loadedLibs.stream().map(MarLibArchive.LoadedLibrary::archiveHash).toList()
                        : List.of();
                String manifestKey = cache.computeManifestKey(
                        absEntry, absRoot, stdlibRoot, entryModuleName,
                        effectiveTriple, hostCpu, optLevel, actualLinkerLabel, compilerFp,
                        libHashes, options.extraLinks()
                );
                cache.storeManifestBestEffort(
                        manifestKey,
                        finalExe,
                        moduleCount,
                        compilerFp,
                        graphMetadata.sourceHashesByFile(),
                        graphMetadata.absentPrimaryPaths(),
                        graphMetadata.wildcardDirHashes()
                );
            }

            CompilationTimings timings = new CompilationTimings(
                    parseNanos, semNanos, irNanos, objNanos, moduleCount, irCacheHits, cacheHits,
                    linkNanos, exeCacheHit, false, reusedLspAnalysis, actualLinkerLabel, optLevel,
                    System.nanoTime() - tStart
            );

            return new CompilationResult(
                    true,
                    compiledModules,
                    List.of(),
                    finalExe,
                    timings
            );
        } catch (Exception e) {
            return new CompilationResult(false, compiledModules, List.of("Build failed: " + e.getMessage()), null);
        } finally {
            deleteDirectoryQuietly(tempObjDir);
        }
    }

    private static Map<Path, String> computeTransitiveIrKeys(
            List<Path> topoOrder,
            Map<Path, List<Path>> partFilesByRoot,
            Map<Path, SemanticModel> modelsByPath,
            GraphMetadata graphMetadata,
            BuildCache cache,
            String compilerFp,
            String effectiveTriple
    ) {
        Map<Path, String> fileHashes = graphMetadata.sourceHashesByFile();
        Map<Path, List<Path>> depsMap = graphMetadata.directDepsByModule();

        // Step 1: Compute each module's own content fingerprint (independent of import order/cycles).
        Map<Path, String> selfKeys = new LinkedHashMap<>();
        Map<Path, List<Map.Entry<String, String>>> partHashesByModule = new LinkedHashMap<>();
        for (Path file : topoOrder) {
            String rootHash = fileHashes.get(file);
            SemanticModel model = modelsByPath.get(file);
            if (rootHash == null || model == null) {
                continue;
            }
            List<Path> parts = partFilesByRoot.getOrDefault(file, List.of());
            List<Map.Entry<String, String>> partHashes = new ArrayList<>(parts.size());
            boolean complete = true;
            for (Path part : parts) {
                String ph = fileHashes.get(part);
                if (ph == null) {
                    complete = false;
                    break;
                }
                partHashes.add(Map.entry(part.toString(), ph));
            }
            if (!complete) {
                continue;
            }
            if (!model.embeddedSourceFiles().isEmpty()) {
                List<Path> sortedEmb = new ArrayList<>(model.embeddedSourceFiles());
                Collections.sort(sortedEmb);
                for (Path ef : sortedEmb) {
                    String eh = fileHashes.get(ef);
                    if (eh == null) {
                        complete = false;
                        break;
                    }
                    partHashes.add(Map.entry("emb:" + ef.toString(), eh));
                }
                if (!complete) {
                    continue;
                }
            }
            partHashesByModule.put(file, partHashes);
            String selfKey = cache.computeModuleIrKey(
                    compilerFp,
                    effectiveTriple,
                    model.moduleId().qualifiedName(),
                    rootHash,
                    partHashes,
                    List.of()
            );
            selfKeys.put(file, selfKey);
        }

        // Step 2: For each module, collect all transitively reachable dependencies via BFS (cycle-safe!)
        //         and combine their sorted (qualifiedName + selfKey) fingerprints deterministically.
        Map<Path, String> keys = new LinkedHashMap<>();
        for (Path file : topoOrder) {
            if (!selfKeys.containsKey(file)) {
                continue;
            }
            Set<Path> reachable = new LinkedHashSet<>();
            ArrayDeque<Path> queue = new ArrayDeque<>(depsMap.getOrDefault(file, List.of()));
            boolean complete = true;
            while (!queue.isEmpty()) {
                Path dep = queue.removeFirst();
                if (dep.equals(file) || !reachable.add(dep)) {
                    continue;
                }
                if (!selfKeys.containsKey(dep)) {
                    complete = false;
                    break;
                }
                for (Path next : depsMap.getOrDefault(dep, List.of())) {
                    if (!next.equals(file) && !reachable.contains(next)) {
                        queue.addLast(next);
                    }
                }
            }
            if (!complete) {
                continue;
            }

            List<String> depFingerprints = new ArrayList<>(reachable.size());
            for (Path dep : reachable) {
                SemanticModel depModel = modelsByPath.get(dep);
                depFingerprints.add(depModel.moduleId().qualifiedName() + "=" + selfKeys.get(dep));
            }
            Collections.sort(depFingerprints);

            SemanticModel model = modelsByPath.get(file);
            String irKey = cache.computeModuleIrKey(
                    compilerFp,
                    effectiveTriple,
                    model.moduleId().qualifiedName(),
                    fileHashes.get(file),
                    partHashesByModule.get(file),
                    depFingerprints
            );
            keys.put(file, irKey);
        }
        return keys;
    }

    private List<Statement> parseFileCached(
            Path file,
            Map<Path, String> overlays,
            Map<Path, List<Statement>> rawParsedFiles,
            Map<Path, ParsedFileMeta> parsedMetaByFile,
            List<String> errors,
            Map<Path, List<FrontendIssue>> issuesByFile,
            DiscoveryTracker tracker
    ) {
        if (rawParsedFiles.containsKey(file)) {
            return rawParsedFiles.get(file);
        }
        try {
            String overlay = overlays.get(file);
            if (overlay == null) {
                CachedParsedFile cached = parseDiskFileCached(file);
                if (tracker != null) {
                    tracker.sourceHashesByFile.put(file, cached.sha256());
                }
                rawParsedFiles.put(file, cached.statements());
                parsedMetaByFile.put(file, cached.meta());
                return cached.statements();
            }
            if (tracker != null) {
                tracker.sourceHashesByFile.put(file, BuildCache.sha256Hex(overlay));
            }
            CachedParsedFile parsed = parseContentForPlatform(overlay, 0L, 0L, "");
            rawParsedFiles.put(file, parsed.statements());
            parsedMetaByFile.put(file, parsed.meta());
            return parsed.statements();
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


    private CachedParsedFile parseDiskFileCached(Path file) throws Exception {
        Path abs = file.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(abs, BasicFileAttributes.class);
        long size = attrs.size();
        long mtime = attrs.lastModifiedTime().toMillis();

        CachedParsedFile hit = inMemoryParseCache.get(abs);
        if (hit != null && hit.fileSize() == size && hit.lastModifiedMillis() == mtime) {
            return hit;
        }

        String content = Files.readString(abs, StandardCharsets.UTF_8);
        String sha256 = BuildCache.sha256Hex(content);
        CachedParsedFile parsed = parseContentForPlatform(content, size, mtime, sha256);
        inMemoryParseCache.put(abs, parsed);
        return parsed;
    }

    private CachedParsedFile parseContentForPlatform(
            String content,
            long fileSize,
            long lastModifiedMillis,
            String sha256
    ) throws Exception {
        List<Token> tokens;
        Map<Token, List<com.mar.compiler.parser.DocumentationParser.RawDocComment>> leadingDocs;
        List<com.mar.compiler.parser.DocumentationParser.RawDocComment> rawModuleDocs;
        try (Lexer lexer = new Lexer(content)) {
            tokens = lexer.getTokens();
            leadingDocs = lexer.getLeadingDocComments();
            rawModuleDocs = lexer.getModuleDocComments();
        }
        Parser parser = new Parser(tokens, leadingDocs, rawModuleDocs);
        List<Statement> rawStmts = parser.parseStatements(_ -> true);
        if (!PlatformFilter.isFileActive(rawStmts, layout.platform(), null)) {
            return new CachedParsedFile(
                    fileSize, lastModifiedMillis, sha256, false, false,
                    List.of(), new ParsedFileMeta(Map.of(), List.of(), List.of())
            );
        }
        boolean isChildPart = false;
        for (Statement s : rawStmts) {
            if (s instanceof ImportDeclarationStatement imp && imp.kind() == ImportDeclarationStatement.Kind.PARENT) {
                isChildPart = true;
                break;
            }
        }
        List<Statement> filtered = List.copyOf(
                PlatformFilter.filterStatements(rawStmts, layout.platform(), parser.getDocCommentsByNode())
        );
        Map<Object, DocComment> docMapCopy = new IdentityHashMap<>(parser.getDocCommentsByNode());
        ParsedFileMeta meta = new ParsedFileMeta(
                Collections.unmodifiableMap(docMapCopy),
                List.copyOf(parser.getModuleDocComments()),
                List.copyOf(parser.getDocConflicts())
        );
        return new CachedParsedFile(fileSize, lastModifiedMillis, sha256, true, isChildPart, filtered, meta);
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
            Map<Path, List<FrontendIssue>> issuesByFile,
            DiscoveryTracker tracker
    ) {
        List<Statement> stmts = parseFileCached(file, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker);
        return stmts != null && !findDirectives(stmts, ImportDeclarationStatement.Kind.PARENT).isEmpty();
    }

    private void discoverAndParse(
            Path file,
            Path sourceRoot,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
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
            Map<Path, List<FrontendIssue>> issuesByFile,
            DiscoveryTracker tracker
    ) {
        if (visited.contains(file)) {
            return;
        }
        if (!visiting.add(file)) {
            // Intra-project cyclic import: dependency edge is already recorded by the caller;
            // unwind DFS cleanly so all participating modules are analyzed jointly in multi-phase mode.
            return;
        }

        List<Statement> rootStmts = parseFileCached(file, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker);
        if (rootStmts == null) {
            visiting.remove(file);
            return;
        }

        Path fileOwnerRoot = ownerRootFor(file, sourceRoot, loadedLibs, stdlibRoot);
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
                List<Statement> pStmts = parseFileCached(declaredParentFile, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker);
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
                if (tracker != null) {
                    tracker.wildcardDirHashes.put(dir, BuildCache.hashDirectoryMarListing(dir, overlays));
                }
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
                List<Statement> childStmts = parseFileCached(childFile, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker);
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
                for (Path target : listMarFilesInWildcardDirectory(sourceRoot, loadedLibs, stdlibRoot, segments, overlays, tracker)) {
                    if (target.equals(file) || ownedChildren.contains(target)) {
                        continue;
                    }
                    if (isChildPartFile(target, overlays, rawParsedFiles, parsedMetaByFile, errors, issuesByFile, tracker)) {
                        continue;
                    }
                    if (tracker != null) {
                        tracker.recordDependency(file, target);
                    }
                    discoverAndParse(
                            target, sourceRoot, loadedLibs, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                            partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile, tracker
                    );
                }
            } else {
                Path exactFile = resolveModuleFileWithFallback(sourceRoot, loadedLibs, stdlibRoot, segments, overlays, tracker);
                if (fileExists(exactFile, overlays) && !exactFile.equals(file)) {
                    if (ownedChildren.contains(exactFile)) {
                        recordStructuralError(file, imp.pos(), "E2112",
                                "Cannot import own child part '" + imp.qualifiedPath() + "' as a regular module.",
                                errors, issuesByFile);
                    } else {
                        if (tracker != null) {
                            tracker.recordDependency(file, exactFile);
                        }
                        discoverAndParse(
                                exactFile, sourceRoot, loadedLibs, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                                partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile, tracker
                        );
                    }
                }
                if (segments.size() >= 2) {
                    Path parentFile = resolveModuleFileWithFallback(sourceRoot, loadedLibs, stdlibRoot, segments.subList(0, segments.size() - 1), overlays, tracker);
                    if (fileExists(parentFile, overlays) && !parentFile.equals(file)) {
                        if (ownedChildren.contains(parentFile)) {
                            recordStructuralError(file, imp.pos(), "E2112",
                                    "Cannot import symbol from child part '"
                                            + String.join(".", segments.subList(0, segments.size() - 1)) + "'.",
                                    errors, issuesByFile);
                        } else {
                            if (tracker != null) {
                                tracker.recordDependency(file, parentFile);
                            }
                            discoverAndParse(
                                    parentFile, sourceRoot, loadedLibs, stdlibRoot, overlays, rawParsedFiles, parsedMetaByFile, logicalModuleStatements,
                                    partFilesByRoot, childToParentMap, topoOrder, visiting, visited, errors, issuesByFile, tracker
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

    private static String formatTraceFileName(Path ownerRoot, Path filePath) {
        if (ownerRoot != null && filePath != null) {
            Path normRoot = ownerRoot.toAbsolutePath().normalize();
            Path normFile = filePath.toAbsolutePath().normalize();
            if (normFile.startsWith(normRoot)) {
                return normRoot.relativize(normFile).toString().replace('\\', '/');
            }
        }
        return filePath != null && filePath.getFileName() != null
                ? filePath.getFileName().toString()
                : "";
    }

    private static Path resolveDiagnosticFileForModule(
            SemanticDiagnostic diag,
            ModuleId currentModule,
            Path defaultFile,
            Map<ModuleId, Path> rootFileByModuleId,
            Map<ModuleId, Map<Path, List<Statement>>> perFileByModuleId,
            Map<ModuleId, PositionIndex> posIndexByModuleId
    ) {
        ModuleId originMod = diag.originModule();
        ModuleId targetMod = (originMod != null && rootFileByModuleId.containsKey(originMod))
                ? originMod
                : currentModule;
        Path fallbackFile = rootFileByModuleId.getOrDefault(targetMod, defaultFile);
        Map<Path, List<Statement>> perFile = perFileByModuleId.get(targetMod);
        if (perFile == null || perFile.size() <= 1) {
            return fallbackFile;
        }
        PositionIndex posIndex = posIndexByModuleId.computeIfAbsent(targetMod, _ -> buildPositionIndex(perFile));
        return resolveDiagnosticFile(diag.pos(), fallbackFile, posIndex);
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

    private static Path inferSiblingSrcMar(Path sourceRoot) {
        if (sourceRoot == null) return null;
        Path norm = sourceRoot.toAbsolutePath().normalize();
        Path testDir = Path.of("src/test");
        Path testMarDir = Path.of("src/test/mar");
        Path srcRoot = null;
        if (norm.endsWith(testMarDir) && norm.getParent() != null && norm.getParent().getParent() != null) {
            srcRoot = norm.getParent().getParent().getParent();
        } else if (norm.endsWith(testDir) && norm.getParent() != null) {
            srcRoot = norm.getParent().getParent();
        }
        if (srcRoot == null) return null;
        Path cand = srcRoot.resolve("src/mar").normalize();
        return Files.isDirectory(cand) ? cand : null;
    }

    private static Path ownerRootFor(
            Path file,
            Path sourceRoot,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            Path stdlibRoot
    ) {
        Path normFile = file.toAbsolutePath().normalize();
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                if (normFile.startsWith(lib.sourcesRoot())) {
                    return lib.sourcesRoot();
                }
            }
        }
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
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            Path stdlibRoot,
            List<String> segments,
            Map<Path, String> overlays,
            DiscoveryTracker tracker
    ) {
        Path primary = resolveModuleFile(sourceRoot, segments);
        if (!fileExists(primary, overlays)) {
            Path siblingSrcMar = inferSiblingSrcMar(sourceRoot);
            if (siblingSrcMar != null) {
                Path sibCandidate = resolveModuleFile(siblingSrcMar, segments);
                if (fileExists(sibCandidate, overlays)) {
                    return sibCandidate;
                }
            }
        }
        if (fileExists(primary, overlays)) {
            return primary;
        }
        if (segments.size() == 1 && "core".equals(segments.getFirst())) {
            return primary;
        }
        if (loadedLibs != null) {
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                Path libCandidate = resolveModuleFile(lib.sourcesRoot(), segments);
                if (fileExists(libCandidate, overlays)) {
                    if (tracker != null) {
                        tracker.absentPrimaryPaths.add(primary);
                    }
                    return libCandidate;
                }
            }
        }
        if (stdlibRoot == null) {
            return primary;
        }
        Path fallback = resolveModuleFile(stdlibRoot, segments);
        if (fileExists(fallback, overlays)) {
            if (tracker != null) {
                tracker.absentPrimaryPaths.add(primary);
            }
            return fallback;
        }
        return primary;
    }

    private static List<Path> listMarFilesInWildcardDirectory(
            Path sourceRoot,
            List<MarLibArchive.LoadedLibrary> loadedLibs,
            Path stdlibRoot,
            List<String> segments,
            Map<Path, String> overlays,
            DiscoveryTracker tracker
    ) {
        Path primaryDir = resolveDirectory(sourceRoot, segments);
        if (tracker != null) {
            tracker.wildcardDirHashes.put(primaryDir, BuildCache.hashDirectoryMarListing(primaryDir, overlays));
        }
        List<Path> primary = listMarFilesInDirectory(primaryDir, overlays);
        if (!primary.isEmpty()) {
            return primary;
        }
        if (loadedLibs != null) {
            List<Path> fromLibs = new ArrayList<>();
            for (MarLibArchive.LoadedLibrary lib : loadedLibs) {
                Path libDir = resolveDirectory(lib.sourcesRoot(), segments);
                fromLibs.addAll(listMarFilesInDirectory(libDir, overlays));
            }
            if (!fromLibs.isEmpty()) {
                return fromLibs;
            }
        }
        if (stdlibRoot == null) {
            return primary;
        }
        Path stdlibDir = resolveDirectory(stdlibRoot, segments);
        if (tracker != null) {
            tracker.wildcardDirHashes.put(stdlibDir, BuildCache.hashDirectoryMarListing(stdlibDir, overlays));
        }
        return listMarFilesInDirectory(stdlibDir, overlays);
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

    private Path emitSingleModuleObject(
            CompiledModule mod,
            int index,
            String objKey,
            String objExt,
            BuildCache cache,
            Path uncachedDir,
            LlvmNativeBackend.OptLevel optLevel,
            boolean verifyIr
    ) throws IOException {
        if (cache != null && objKey != null) {
            Path finalObj = cache.objectFilePath(objKey, objExt);
            Path tmpObj = cache.createTempSibling(finalObj, objExt);
            try {
                nativeBackend.emitObjectFile(mod.llvmIr(), tmpObj, optLevel, layout.platform(), verifyIr);
                return cache.publishAtomic(tmpObj, finalObj);
            } catch (Exception e) {
                Files.deleteIfExists(tmpObj);
                throw e;
            }
        }
        Path objFile = uncachedDir.resolve("mod_" + index + "_" + mod.moduleId().moduleSimpleName() + objExt);
        nativeBackend.emitObjectFile(mod.llvmIr(), objFile, optLevel, layout.platform(), verifyIr);
        return objFile;
    }

    private ClangDriver.ProcessResult linkWithFriendlyErrors(
            List<Path> objFiles,
            Path outputExecutable,
            boolean useFastLinker,
            List<String> extraLinks
    ) throws InterruptedException {
        try {
            ClangDriver.ProcessResult res = clangDriver.linkObjectFiles(objFiles, outputExecutable, useFastLinker, extraLinks);
            if (!res.succeeded()) {
                return new ClangDriver.ProcessResult(res.exitCode(), "Linking failed:\n" + res.output());
            }
            return res;
        } catch (IOException e) {
            return new ClangDriver.ProcessResult(1, "clang is not available on PATH.");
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
