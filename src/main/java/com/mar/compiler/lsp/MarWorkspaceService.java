package com.mar.compiler.lsp;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.CallExpression;
import com.mar.compiler.ast.concrete.expression.IdentifierExpression;
import com.mar.compiler.ast.concrete.expression.MemberAccessExpression;
import com.mar.compiler.ast.concrete.expression.NewObjectExpression;
import com.mar.compiler.ast.concrete.expression.SuperExpression;
import com.mar.compiler.ast.concrete.expression.ThisExpression;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MemberType;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarLibArchive;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.driver.PackManifest;
import com.mar.compiler.driver.StdlibResolver;
import com.mar.compiler.driver.MarProjectCompiler.AnalyzedModule;
import com.mar.compiler.driver.MarProjectCompiler.BuildOptions;
import com.mar.compiler.driver.MarProjectCompiler.CompilationResult;
import com.mar.compiler.driver.MarProjectCompiler.FrontendIssue;
import com.mar.compiler.driver.MarProjectCompiler.GraphMetadata;
import com.mar.compiler.driver.MarProjectCompiler.ProjectAnalysisResult;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * In-memory workspace analysis, caching, and semantic query engine backing {@link MarLspServer}.
 * Keeps the last valid {@link ProjectAnalysisResult} per file so hover and completion continue
 * working cleanly even while the user is mid-keystroke on syntactically incomplete code.
 */
public final class MarWorkspaceService {

    private static final Pattern IMPORT_LINE_PATTERN = Pattern.compile(
            "^\\s*(?:public\\s+)?import\\s+(?:(?:child|parent)\\s+)?([A-Za-z_][A-Za-z0-9_.]*)?$"
    );
    private static final Pattern MEMBER_PREFIX_PATTERN = Pattern.compile(
            "([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\?\\.|\\.)\\s*([A-Za-z0-9_]*)$"
    );

    private static final List<String> MAR_KEYWORDS = List.of(
            "public", "private", "protected", "internal", "static", "const", "weak", "volatile",
            "final", "abstract", "override", "default", "extern", "synchronized", "packed",
            "class", "struct", "union", "interface", "enum", "annotation", "dummy", "record", "sealed", "nonsealed",
            "extends", "implements", "permits", "import", "as", "is", "has", "new", "this", "super", "null",
            "true", "false", "if", "else", "while", "do", "for", "switch", "case", "break", "continue",
            "return", "yield", "throw", "throws", "try", "catch", "finally", "defer", "unsafe", "safe",
            "swap", "async", "await", "asm", "sizeof", "typeof", "void", "boolean", "byte", "ubyte", "short", "ushort",
            "int", "uint", "long", "ulong", "float", "double", "decimal", "char", "string", "object", "type"
    );

    private final MarProjectCompiler compiler;
    private volatile Path workspaceRoot;

    private record CachedAnalysis(long version, ProjectAnalysisResult result) {
    }

    private final AtomicLong workspaceVersion = new AtomicLong(0);
    private final Map<TargetPlatform, MarProjectCompiler> platformCompilers = new ConcurrentHashMap<>();
    private final Map<Path, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<Path, CachedAnalysis> latestAnalyses = new ConcurrentHashMap<>();
    private final Map<Path, ProjectAnalysisResult> lastValidAnalyses = new ConcurrentHashMap<>();
    private final Set<Path> filesWithPublishedDiagnostics = ConcurrentHashMap.newKeySet();

    public MarWorkspaceService() {
        this(new MarProjectCompiler(), null);
    }

    public MarWorkspaceService(MarProjectCompiler compiler, Path workspaceRoot) {
        this.compiler = Objects.requireNonNull(compiler, "compiler cannot be null");
        this.workspaceRoot = workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize() : null;
    }

    public void setWorkspaceRoot(Path root) {
        this.workspaceRoot = root != null ? root.toAbsolutePath().normalize() : null;
    }

    public Path workspaceRoot() {
        return workspaceRoot;
    }

    /** Records an in-memory edit immediately without triggering full semantic analysis yet (used by debounced LSP didChange). */
    public long recordDocumentChange(Path file, String text) {
        Path norm = file.toAbsolutePath().normalize();
        openDocuments.put(norm, text);
        return workspaceVersion.incrementAndGet();
    }

    /** Runs full analysis for an already-recorded open document if {@code expectedVersion} is still current. */
    public Optional<Map<Path, List<FrontendIssue>>> analyzeOpenDocumentIfCurrent(Path file, long expectedVersion) {
        Path norm = file.toAbsolutePath().normalize();
        if (workspaceVersion.get() != expectedVersion || !openDocuments.containsKey(norm)) {
            return Optional.empty();
        }
        Map<Path, List<FrontendIssue>> diagnostics = new LinkedHashMap<>(analyzeFileAtVersion(norm, expectedVersion));
        revalidateDependentOpenDocuments(norm, expectedVersion, diagnostics);
        return Optional.of(diagnostics);
    }

    /** Revalidates open documents when an external file (e.g., sibling import child, imported module, or pack.yml) changes on disk. */
    public Map<Path, List<FrontendIssue>> onWatchedFilesChanged(List<Path> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return Map.of();
        }
        long version = workspaceVersion.incrementAndGet();
        Map<Path, List<FrontendIssue>> diagnostics = new LinkedHashMap<>();
        boolean manifestChanged = changedFiles.stream()
                .anyMatch(p -> p.getFileName() != null && PackManifest.FILE_NAME.equals(p.getFileName().toString()));
        if (manifestChanged) {
            for (Path openDoc : new ArrayList<>(openDocuments.keySet())) {
                Map<Path, List<FrontendIssue>> d = analyzeFileAtVersion(openDoc, version);
                d.forEach(diagnostics::putIfAbsent);
            }
            return diagnostics;
        }
        for (Path changed : changedFiles) {
            Path norm = changed.toAbsolutePath().normalize();
            if (!openDocuments.containsKey(norm)) {
                revalidateDependentOpenDocuments(norm, version, diagnostics);
            }
        }
        return diagnostics;
    }

    public Map<Path, List<FrontendIssue>> updateDocument(Path file, String text) {
        Path norm = file.toAbsolutePath().normalize();
        openDocuments.put(norm, text);
        long version = workspaceVersion.incrementAndGet();
        Map<Path, List<FrontendIssue>> diagnostics = new LinkedHashMap<>(analyzeFileAtVersion(norm, version));
        revalidateDependentOpenDocuments(norm, version, diagnostics);
        return diagnostics;
    }

    public Map<Path, List<FrontendIssue>> closeDocument(Path file) {
        Path norm = file.toAbsolutePath().normalize();
        openDocuments.remove(norm);
        long version = workspaceVersion.incrementAndGet();
        Map<Path, List<FrontendIssue>> diagnostics = new LinkedHashMap<>();
        if (Files.isRegularFile(norm)) {
            diagnostics.putAll(analyzeFileAtVersion(norm, version));
        } else {
            latestAnalyses.remove(norm);
            lastValidAnalyses.remove(norm);
            diagnostics.put(norm, List.of());
        }
        revalidateDependentOpenDocuments(norm, version, diagnostics);
        return diagnostics;
    }

    private void revalidateDependentOpenDocuments(
            Path changedFile,
            long version,
            Map<Path, List<FrontendIssue>> diagnostics
    ) {
        for (Path openDoc : new ArrayList<>(openDocuments.keySet())) {
            if (sameFile(openDoc, changedFile) || diagnostics.containsKey(openDoc)) {
                continue;
            }
            CachedAnalysis prev = latestAnalyses.get(openDoc);
            boolean shouldRevalidate = prev == null || !prev.result().succeeded();
            if (!shouldRevalidate) {
                for (AnalyzedModule am : prev.result().modules()) {
                    if (sameFile(am.rootFile(), changedFile)) {
                        shouldRevalidate = true;
                        break;
                    }
                    for (Path part : am.partFiles()) {
                        if (sameFile(part, changedFile)) {
                            shouldRevalidate = true;
                            break;
                        }
                    }
                    if (shouldRevalidate) break;
                }
            }
            if (shouldRevalidate) {
                Map<Path, List<FrontendIssue>> depDiags = analyzeFileAtVersion(openDoc, version);
                for (var entry : depDiags.entrySet()) {
                    diagnostics.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    public Map<Path, List<FrontendIssue>> analyzeFile(Path file) {
        long version = workspaceVersion.incrementAndGet();
        return analyzeFileAtVersion(file, version);
    }

    private MarProjectCompiler compilerForFile(Path norm) {
        TargetPlatform defaultPlat = compiler.layout().platform();
        String text = getDocumentText(norm);
        TargetPlatform required = PlatformFilter.pickCompatiblePlatform(text, defaultPlat);
        if (required == defaultPlat) {
            return compiler;
        }
        return platformCompilers.computeIfAbsent(required, p -> new MarProjectCompiler(
                TargetLayout.forPlatform(p),
                new com.mar.compiler.codegen.llvm.LlvmNativeBackend(),
                new com.mar.compiler.codegen.llvm.ClangDriver(),
                compiler.explicitStdlibRoot()
        ).setExplicitStdlibArchive(compiler.explicitStdlibArchive()));
    }

    private Map<Path, List<FrontendIssue>> analyzeFileAtVersion(Path file, long version) {
        Path norm = file.toAbsolutePath().normalize();
        Path root = effectiveSourceRoot(norm);
        List<Path> depLibs = resolveManifestLibraries(norm);
        List<Path> resDirs = resolveManifestResourceDirs(norm);
        ProjectAnalysisResult result = compilerForFile(norm).analyzeProject(norm, root, openDocuments, depLibs, resDirs);
        CachedAnalysis cached = new CachedAnalysis(version, result);
        latestAnalyses.put(norm, cached);
        if (!result.modules().isEmpty()) {
            lastValidAnalyses.put(norm, result);
            for (AnalyzedModule am : result.modules()) {
                latestAnalyses.put(am.rootFile(), cached);
                lastValidAnalyses.put(am.rootFile(), result);
                for (Path part : am.partFiles()) {
                    latestAnalyses.put(part, cached);
                    lastValidAnalyses.put(part, result);
                }
            }
        }
        Map<Path, List<FrontendIssue>> diagnostics = new LinkedHashMap<>();
        List<FrontendIssue> focusIssues = result.issuesByFile().getOrDefault(norm, List.of());
        diagnostics.put(norm, focusIssues);
        if (focusIssues.isEmpty()) {
            filesWithPublishedDiagnostics.remove(norm);
        } else {
            filesWithPublishedDiagnostics.add(norm);
        }
        for (var entry : result.issuesByFile().entrySet()) {
            Path p = entry.getKey();
            List<FrontendIssue> issues = entry.getValue();
            if (!issues.isEmpty() || openDocuments.containsKey(p) || filesWithPublishedDiagnostics.contains(p)) {
                diagnostics.putIfAbsent(p, issues);
                if (issues.isEmpty()) {
                    filesWithPublishedDiagnostics.remove(p);
                } else {
                    filesWithPublishedDiagnostics.add(p);
                }
            }
        }
        for (AnalyzedModule am : result.modules()) {
            maybeClearStaleDiagnostic(am.rootFile(), diagnostics);
            for (Path part : am.partFiles()) {
                maybeClearStaleDiagnostic(part, diagnostics);
            }
        }
        return diagnostics;
    }


    private void maybeClearStaleDiagnostic(Path p, Map<Path, List<FrontendIssue>> diagnostics) {
        if (p == null || diagnostics.containsKey(p)) {
            return;
        }
        if (openDocuments.containsKey(p) || filesWithPublishedDiagnostics.remove(p)) {
            diagnostics.put(p, List.of());
        }
    }

    private Optional<PackManifest> findManifestForFile(Path file) {
        try {
            Optional<Path> found = PackManifest.findInDirectoryOrAncestors(file);
            if (found.isPresent()) {
                return Optional.of(PackManifest.load(found.get()));
            }
        } catch (PackManifest.InvalidManifestException ignored) {
        }
        return Optional.empty();
    }

    private List<Path> resolveManifestLibraries(Path file) {
        Optional<PackManifest> manifest = findManifestForFile(file);
        if (manifest.isEmpty()) {
            return List.of();
        }
        try {
            return manifest.get().resolveDependencyArchives();
        } catch (PackManifest.InvalidManifestException ignored) {
            return List.of();
        }
    }

    private List<String> resolveManifestLinks(Path file) {
        return findManifestForFile(file).map(PackManifest::links).orElse(List.of());
    }

    private List<Path> resolveManifestResourceDirs(Path file) {
        Optional<PackManifest> manifest = findManifestForFile(file);
        if (manifest.isEmpty()) {
            return List.of();
        }
        try {
            return manifest.get().resolveResourceDirs();
        } catch (PackManifest.InvalidManifestException ignored) {
            return List.of();
        }
    }

    private Path effectiveSourceRoot(Path file) {
        Optional<PackManifest> manifest = findManifestForFile(file);
        if (manifest.isPresent()) {
            Path manifestSrc = manifest.get().resolveSourceRoot();
            if (file.startsWith(manifestSrc) && Files.isDirectory(manifestSrc)) {
                return manifestSrc;
            }
        }
        if (workspaceRoot != null) {
            Path srcChild = workspaceRoot.resolve("src");
            if (file.startsWith(srcChild) && Files.isDirectory(srcChild)) {
                return srcChild;
            }
            if (file.startsWith(workspaceRoot)) {
                return workspaceRoot;
            }
        }
        return file.getParent();
    }

    // ==================== WARM COMPILE (RUN / BUILD) ====================

    /**
     * Compiles {@code file} for immediate execution using the warm JVM/LLVM backend and caches.
     * Reuses the latest cached {@link ProjectAnalysisResult} when it is still valid and fresh,
     * otherwise compiles directly through {@link MarProjectCompiler#compileForRun}.
     *
     * @param optLevel optional optimization level; defaults to {@code -O0} when {@code null}.
     */
    public CompilationResult compileForRun(
            Path file,
            Path explicitSourceRoot,
            String entryModuleName,
            LlvmNativeBackend.OptLevel optLevel,
            boolean useCache,
            boolean verifyIr,
            boolean useFastLinker,
            boolean reportTimings,
            Path explicitCacheDir
    ) {
        Path norm = file.toAbsolutePath().normalize();
        Path effectiveRoot = explicitSourceRoot != null
                ? explicitSourceRoot.toAbsolutePath().normalize()
                : effectiveSourceRoot(norm);
        BuildOptions options = BuildOptions.forRun(optLevel)
                .withUseCache(useCache)
                .withVerifyIr(verifyIr)
                .withUseFastLinker(useFastLinker)
                .withReportTimings(reportTimings)
                .withCacheDir(explicitCacheDir)
                .withLibraryPaths(resolveManifestLibraries(norm))
                .withExtraLinks(resolveManifestLinks(norm))
                .withResourceDirs(resolveManifestResourceDirs(norm));

        Map<Path, String> overlays = Map.copyOf(openDocuments);
        ProjectAnalysisResult reusable = findReusableAnalysisForCompile(norm, effectiveRoot, overlays);
        if (reusable != null) {
            return compiler.compileFromAnalysis(
                    norm, effectiveRoot, null, entryModuleName, options, overlays, reusable
            );
        }
        return compiler.compileForRun(norm, effectiveRoot, entryModuleName, options, overlays);
    }

    /**
     * Builds a standalone native executable for {@code file} using the warm JVM/LLVM backend.
     *
     * @param outputExecutable optional output path; defaults to the sibling binary path of {@code file}.
     * @param optLevel         optional optimization level; defaults to {@code -O2} when {@code null}.
     */
    public CompilationResult buildFile(
            Path file,
            Path explicitSourceRoot,
            Path outputExecutable,
            String entryModuleName,
            LlvmNativeBackend.OptLevel optLevel,
            boolean useCache,
            boolean verifyIr,
            boolean useFastLinker,
            boolean reportTimings,
            Path explicitCacheDir
    ) {
        Path norm = file.toAbsolutePath().normalize();
        Path effectiveRoot = explicitSourceRoot != null
                ? explicitSourceRoot.toAbsolutePath().normalize()
                : effectiveSourceRoot(norm);
        Path finalOut = outputExecutable != null
                ? outputExecutable.toAbsolutePath().normalize()
                : defaultExecutablePath(norm);
        BuildOptions options = BuildOptions.forBuild(optLevel)
                .withUseCache(useCache)
                .withVerifyIr(verifyIr)
                .withUseFastLinker(useFastLinker)
                .withReportTimings(reportTimings)
                .withCacheDir(explicitCacheDir)
                .withLibraryPaths(resolveManifestLibraries(norm))
                .withExtraLinks(resolveManifestLinks(norm))
                .withResourceDirs(resolveManifestResourceDirs(norm));

        Map<Path, String> overlays = Map.copyOf(openDocuments);
        ProjectAnalysisResult reusable = findReusableAnalysisForCompile(norm, effectiveRoot, overlays);
        if (reusable != null) {
            return compiler.compileFromAnalysis(
                    norm, effectiveRoot, finalOut, entryModuleName, options, overlays, reusable
            );
        }
        return compiler.buildExecutable(norm, effectiveRoot, finalOut, entryModuleName, options, overlays);
    }

    private ProjectAnalysisResult findReusableAnalysisForCompile(
            Path normEntry,
            Path effectiveRoot,
            Map<Path, String> overlays
    ) {
        CachedAnalysis cached = latestAnalyses.get(normEntry);
        if (cached == null || cached.version() != workspaceVersion.get()) {
            return null;
        }
        ProjectAnalysisResult res = cached.result();
        if (res == null || !res.succeeded() || res.modules().isEmpty()) {
            return null;
        }
        if (!sameFile(normEntry, res.rootModuleFile())) {
            return null;
        }
        if (res.modules().getFirst().model().layout().platform() != compiler.layout().platform()) {
            return null;
        }
        GraphMetadata meta = res.graphMetadata();
        if (meta == null || !sameFile(effectiveRoot, meta.sourceRoot())) {
            return null;
        }
        if (!isGraphMetadataStillFresh(meta, overlays)) {
            return null;
        }
        return res;
    }

    private static boolean isGraphMetadataStillFresh(GraphMetadata meta, Map<Path, String> overlays) {
        try {
            for (var entry : meta.sourceHashesByFile().entrySet()) {
                Path p = entry.getKey();
                String content = overlays.get(p);
                if (content == null) {
                    if (!Files.isRegularFile(p)) {
                        return false;
                    }
                    content = Files.readString(p, StandardCharsets.UTF_8);
                }
                if (!entry.getValue().equals(BuildCache.sha256Hex(content))) {
                    return false;
                }
            }
            for (Path absent : meta.absentPrimaryPaths()) {
                if (overlays.containsKey(absent) || Files.isRegularFile(absent)) {
                    return false;
                }
            }
            for (var dirEntry : meta.wildcardDirHashes().entrySet()) {
                if (!dirEntry.getValue().equals(BuildCache.hashDirectoryMarListing(dirEntry.getKey(), overlays))) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Path defaultExecutablePath(Path inputFile) {
        String name = inputFile.getFileName().toString();
        if (name.endsWith(".mar")) {
            name = name.substring(0, name.length() - 4);
        }
        return inputFile.toAbsolutePath().normalize().resolveSibling(name);
    }

    // ==================== HOVER ====================

    public Optional<String> hover(Path file, int lspLine, int lspChar) {
        Path norm = file.toAbsolutePath().normalize();
        int row = lspLine + 1;
        int col = lspChar + 1;

        ProjectAnalysisResult analysis = getBestAnalysis(norm);
        if (analysis == null) {
            return Optional.empty();
        }
        AnalyzedModule mod = findModuleForFile(analysis, norm);
        if (mod == null) {
            return Optional.empty();
        }
        SemanticModel model = mod.model();
        List<Statement> fileStmts = statementsForFile(mod, norm);

        // 0. Check if cursor is on an ImportDeclarationStatement -> show module or imported symbol doc
        for (Statement stmt : fileStmts) {
            if (stmt instanceof ImportDeclarationStatement imp && imp.pos() != null && imp.pos().contains(row, col)) {
                String modHover = describeImportForHover(imp, norm, analysis, row, col);
                if (modHover != null) {
                    return Optional.of(modHover);
                }
            }
        }

        // 1. Check AST node directly under cursor (exact token hits only; avoids unrelated symbols earlier on the line)
        List<Object> hits = findExactNodesAt(fileStmts, row, col);
        for (int i = hits.size() - 1; i >= 0; i--) {
            Object node = hits.get(i);
            String desc = describeNodeForHover(node, model, analysis);
            if (desc != null) {
                return Optional.of(desc);
            }
        }

        // 2. Fallback: look up identifier word under cursor in module / imported symbols
        String word = identifierAt(getDocumentText(norm), lspLine, lspChar);
        if (word != null && !word.isEmpty()) {
            return describeIdentifierInModule(word, model, analysis);
        }
        return Optional.empty();
    }

    private String describeImportForHover(
            ImportDeclarationStatement imp,
            Path currentFile,
            ProjectAnalysisResult analysis,
            int row,
            int col
    ) {
        List<Token> segTokens = imp.pathSegments();
        if (segTokens.isEmpty()) {
            return null;
        }
        List<String> segs = segTokens.stream().map(Token::lexeme).toList();
        Path root = effectiveSourceRoot(currentFile);
        Path exact = MarProjectCompiler.resolveModuleFile(root, segs);
        AnalyzedModule target = findAnalyzedModuleByPath(analysis, exact);
        if (target != null) {
            return formatModuleMarkdown(target.model());
        }
        if (segs.size() >= 2) {
            Path parent = MarProjectCompiler.resolveModuleFile(root, segs.subList(0, segs.size() - 1));
            target = findAnalyzedModuleByPath(analysis, parent);
            if (target != null) {
                Token lastSeg = segTokens.getLast();
                if (!imp.wildcard() && lastSeg.pos() != null && lastSeg.pos().contains(row, col)) {
                    Optional<String> symDoc = describeIdentifierInModule(lastSeg.lexeme(), target.model(), analysis);
                    if (symDoc.isPresent()) {
                        return symDoc.get();
                    }
                }
                return formatModuleMarkdown(target.model());
            }
        }
        return null;
    }

    private static AnalyzedModule findAnalyzedModuleByPath(ProjectAnalysisResult analysis, Path file) {
        if (analysis == null || file == null) {
            return null;
        }
        Path norm = file.toAbsolutePath().normalize();
        for (AnalyzedModule am : analysis.modules()) {
            if (sameFile(am.rootFile(), norm)) {
                return am;
            }
            for (Path part : am.partFiles()) {
                if (sameFile(part, norm)) {
                    return am;
                }
            }
        }
        return null;
    }

    private static boolean sameFile(Path a, Path b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        try {
            if (Files.exists(a) && Files.exists(b)) {
                return Files.isSameFile(a, b);
            }
        } catch (IOException ignored) {
        }
        return a.toAbsolutePath().normalize().toString()
                .equalsIgnoreCase(b.toAbsolutePath().normalize().toString());
    }

    private static List<Statement> statementsForFile(AnalyzedModule mod, Path norm) {
        if (mod == null || norm == null) {
            return List.of();
        }
        List<Statement> direct = mod.statementsByFile().get(norm);
        if (direct != null) {
            return direct;
        }
        for (var entry : mod.statementsByFile().entrySet()) {
            if (sameFile(entry.getKey(), norm) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        // Only fall back to mergedStatements for single-file modules; NEVER mix sibling part files!
        if (mod.partFiles().isEmpty() && sameFile(mod.rootFile(), norm)) {
            return mod.mergedStatements();
        }
        return List.of();
    }

    private static String formatModuleMarkdown(SemanticModel targetModel) {
        String header = codeBlock("module " + targetModel.moduleId().qualifiedName());
        return withDoc(header, targetModel.getModuleDocComment().orElse(null));
    }

    private static DocComment findDirectDocComment(Object key, SemanticModel primaryModel, ProjectAnalysisResult analysis) {
        if (key == null) {
            return null;
        }
        if (primaryModel != null) {
            Optional<DocComment> direct = primaryModel.getDocComment(key);
            if (direct.isPresent()) {
                return direct.get();
            }
        }
        if (analysis != null) {
            for (AnalyzedModule am : analysis.modules()) {
                Optional<DocComment> found = am.model().getDocComment(key);
                if (found.isPresent()) {
                    return found.get();
                }
            }
        }
        return BuiltinTypes.coreModel().getDocComment(key).orElse(null);
    }

    private static DocComment findDocComment(Object key, SemanticModel primaryModel, ProjectAnalysisResult analysis) {
        DocComment direct = findDirectDocComment(key, primaryModel, analysis);
        if (direct != null) {
            return direct;
        }
        // Fallback: inherit doc from overridden superclass / interface method if subclass didn't add its own
        if (key instanceof FunctionSymbol fn) {
            CompositeSemanticType owner = findMemberOwnerAcrossModules(fn, primaryModel, analysis);
            if (owner != null) {
                for (CompositeSemanticType sup = owner.superClass().orElse(null); sup != null; sup = sup.superClass().orElse(null)) {
                    for (FunctionSymbol cand : sup.resolveInstanceMethods(fn.name())) {
                        if (cand.hasSameParameterSignature(fn)) {
                            DocComment supDoc = findDirectDocComment(cand, primaryModel, analysis);
                            if (supDoc != null) {
                                return supDoc;
                            }
                        }
                    }
                }
                for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
                    for (FunctionSymbol cand : iface.resolveInstanceMethods(fn.name())) {
                        if (cand.hasSameParameterSignature(fn)) {
                            DocComment ifaceDoc = findDirectDocComment(cand, primaryModel, analysis);
                            if (ifaceDoc != null) {
                                return ifaceDoc;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private static CompositeSemanticType findMemberOwnerAcrossModules(
            FunctionSymbol fn,
            SemanticModel primaryModel,
            ProjectAnalysisResult analysis
    ) {
        if (primaryModel != null) {
            Optional<CompositeSemanticType> owner = primaryModel.getMemberOwner(fn);
            if (owner.isPresent()) {
                return owner.get();
            }
        }
        if (analysis != null) {
            for (AnalyzedModule am : analysis.modules()) {
                Optional<CompositeSemanticType> owner = am.model().getMemberOwner(fn);
                if (owner.isPresent()) {
                    return owner.get();
                }
            }
        }
        return null;
    }

    private static String withDoc(String signatureMarkdown, DocComment doc) {
        if (signatureMarkdown == null || doc == null || doc.isEmpty()) {
            return signatureMarkdown;
        }
        String md = doc.toMarkdown();
        if (md.isEmpty()) {
            return signatureMarkdown;
        }
        return signatureMarkdown + "\n\n---\n\n" + md;
    }

    private String describeNodeForHover(Object node, SemanticModel model, ProjectAnalysisResult analysis) {
        String desc = switch (node) {
            case MemberAccessExpression mem -> {
                Optional<FieldSymbol> fs = model.getResolvedField(mem);
                if (fs.isPresent()) {
                    FieldSymbol f = fs.get();
                    yield withDoc(
                            codeBlock(formatModifiers(f.modifiers()) + f.type().displayName()
                                    + " " + f.owner().name() + "." + f.name()),
                            findDocComment(f, model, analysis)
                    );
                }
                Optional<CompositeSemanticType.PropertyInfo> prop = model.getResolvedProperty(mem);
                if (prop.isPresent()) {
                    CompositeSemanticType.PropertyInfo p = prop.get();
                    yield withDoc(
                            codeBlock(p.owner().name() + "." + p.name() + ": " + p.type().displayName()),
                            findDocComment(p, model, analysis)
                    );
                }
                Optional<ResolvedMember> rm = model.getResolvedMember(mem);
                if (rm.isPresent()) {
                    ResolvedMember m = rm.get();
                    if (m.kind() == MemberKind.MODULE_FUNCTION
                            || m.kind() == MemberKind.USER_METHOD
                            || m.kind() == MemberKind.STATIC_METHOD) {
                        Optional<Symbol> sym = model.getSymbol(mem);
                        if (sym.isPresent() && sym.get() instanceof FunctionSymbol fn) {
                            CompositeSemanticType owner = findMemberOwnerAcrossModules(fn, model, analysis);
                            yield withDoc(
                                    formatFunctionMarkdown(fn, owner),
                                    findDocComment(fn, model, analysis)
                            );
                        }
                    }
                    if (m.kind() == MemberKind.MODULE_VARIABLE || m.kind() == MemberKind.MODULE_TYPE) {
                        Optional<Symbol> sym = model.getSymbol(mem);
                        if (sym.isPresent()) {
                            yield formatSymbolMarkdown(sym.get(), model, analysis);
                        }
                    }
                    if (m.kind() == MemberKind.ENUM_VARIANT && m.type() instanceof CompositeSemanticType enumComp) {
                        DocComment vDoc = enumComp.resolveEnumVariant(m.name())
                                .map(v -> findDocComment(v, model, analysis))
                                .orElse(null);
                        yield withDoc(codeBlock(enumComp.name() + "." + m.name()), vDoc);
                    }
                    yield codeBlock(m.type().displayName() + " " + m.name());
                }
                yield null;
            }
            case IdentifierExpression id -> {
                Optional<Symbol> sym = model.getSymbol(id);
                if (sym.isPresent()) {
                    yield formatSymbolMarkdown(sym.get(), model, analysis);
                }
                Optional<SemanticModel> modAlias = model.getImportedModuleAlias(id.token().lexeme());
                if (modAlias.isPresent()) {
                    yield formatModuleMarkdown(modAlias.get());
                }
                Optional<SemanticType> et = model.getExpressionType(id);
                yield et.filter(t -> !t.isError())
                        .map(t -> codeBlock(id.token().lexeme() + ": " + t.displayName()))
                        .orElse(null);
            }
            case CallExpression call -> {
                Optional<Symbol> sym = model.getSymbol(call);
                if (sym.isPresent() && sym.get() instanceof FunctionSymbol fn) {
                    yield withDoc(
                            formatFunctionMarkdown(fn, findMemberOwnerAcrossModules(fn, model, analysis)),
                            findDocComment(fn, model, analysis)
                    );
                }
                yield model.getResolvedConstructor(call)
                        .map(ctor -> withDoc(
                                formatFunctionMarkdown(ctor, findMemberOwnerAcrossModules(ctor, model, analysis)),
                                findDocComment(ctor, model, analysis)
                        ))
                        .orElse(null);
            }
            case NewObjectExpression newObj -> {
                Optional<FunctionSymbol> ctorOpt = model.getResolvedConstructor(newObj);
                if (ctorOpt.isPresent()) {
                    FunctionSymbol ctor = ctorOpt.get();
                    CompositeSemanticType owner = findMemberOwnerAcrossModules(ctor, model, analysis);
                    DocComment doc = findDocComment(ctor, model, analysis);
                    if (doc == null && owner != null) {
                        doc = findDocComment(owner, model, analysis);
                    }
                    yield withDoc(formatFunctionMarkdown(ctor, owner), doc);
                }
                yield model.getResolvedType(newObj.targetType())
                        .filter(CompositeSemanticType.class::isInstance)
                        .map(CompositeSemanticType.class::cast)
                        .map(comp -> {
                            String mod = comp.ownerModule().isAnonymous() ? "" : " // " + comp.ownerModule().qualifiedName();
                            return withDoc(
                                    codeBlock(comp.kind().name().toLowerCase(Locale.ROOT) + " " + comp.displayName() + mod),
                                    findDocComment(comp, model, analysis)
                            );
                        })
                        .orElse(null);
            }
            case MarType mt -> model.getResolvedType(mt)
                    .filter(t -> !t.isError())
                    .map(t -> {
                        if (t instanceof CompositeSemanticType comp) {
                            String mod = comp.ownerModule().isAnonymous() ? "" : " // " + comp.ownerModule().qualifiedName();
                            return withDoc(
                                    codeBlock(comp.kind().name().toLowerCase(Locale.ROOT) + " " + comp.displayName() + mod),
                                    findDocComment(comp, model, analysis)
                            );
                        }
                        return codeBlock(t.displayName());
                    })
                    .orElse(null);
            case FunctionDeclarationStatement fnDecl -> model.getSymbol(fnDecl)
                    .filter(FunctionSymbol.class::isInstance)
                    .map(FunctionSymbol.class::cast)
                    .map(fn -> withDoc(
                            formatFunctionMarkdown(fn, model.getMemberOwner(fn).orElse(null)),
                            findDocComment(fn, model, analysis)
                    ))
                    .orElseGet(() -> model.getAstDocComment(fnDecl)
                            .map(doc -> withDoc(codeBlock(fnDecl.name().lexeme()), doc))
                            .orElse(null));
            case ConstructorDeclarationStatement ctorDecl -> model.getSymbol(ctorDecl)
                    .filter(FunctionSymbol.class::isInstance)
                    .map(FunctionSymbol.class::cast)
                    .map(ctor -> withDoc(
                            formatFunctionMarkdown(ctor, model.getMemberOwner(ctor).orElse(null)),
                            findDocComment(ctor, model, analysis)
                    ))
                    .orElse(null);
            case PropertyDeclarationStatement propDecl -> model.getPropertyDeclaration(propDecl)
                    .map(p -> withDoc(
                            codeBlock(p.owner().name() + "." + p.name() + ": " + p.type().displayName()),
                            findDocComment(p, model, analysis)
                    ))
                    .orElse(null);
            case VariableDeclarator decl -> model.getVariableDeclaration(decl)
                    .map(v -> formatSymbolMarkdown(v, model, analysis))
                    .or(() -> model.getFieldDeclaration(decl).map(f -> formatSymbolMarkdown(f, model, analysis)))
                    .orElse(null);
            case Parameter param -> model.getParameterDeclaration(param)
                    .map(ps -> formatSymbolMarkdown(ps, model, analysis))
                    .orElse(null);
            default -> null;
        };
        if (desc != null) {
            return desc;
        }
        if (node instanceof ASTNode ast) {
            Optional<Symbol> sym = model.getSymbol(ast);
            if (sym.isPresent()) {
                return formatSymbolMarkdown(sym.get(), model, analysis);
            }
        }
        if (node instanceof Expression expr) {
            Optional<SemanticType> et = model.getExpressionType(expr);
            if (et.isPresent() && !et.get().isError()) {
                return codeBlock(et.get().displayName());
            }
        }
        return null;
    }

    private Optional<String> describeIdentifierInModule(String name, SemanticModel model, ProjectAnalysisResult analysis) {
        Optional<SemanticModel> alias = model.getImportedModuleAlias(name);
        if (alias.isPresent()) {
            return Optional.of(formatModuleMarkdown(alias.get()));
        }
        Optional<VariableSymbol> lv = model.moduleScope().resolveLocalVariable(name);
        if (lv.isPresent()) {
            return Optional.of(formatSymbolMarkdown(lv.get(), model, analysis));
        }
        Optional<TypeSymbol> lt = model.moduleScope().resolveType(name);
        if (lt.isPresent()) {
            return Optional.of(formatSymbolMarkdown(lt.get(), model, analysis));
        }
        List<FunctionSymbol> lfs = model.moduleScope().resolveLocalFunctions(name);
        if (!lfs.isEmpty()) {
            FunctionSymbol fn = lfs.getFirst();
            return Optional.of(withDoc(formatFunctionMarkdown(fn, null), findDocComment(fn, model, analysis)));
        }
        List<VariableSymbol> iv = model.resolveImportedVariables(name);
        if (!iv.isEmpty()) {
            return Optional.of(formatSymbolMarkdown(iv.getFirst(), model, analysis));
        }
        List<TypeSymbol> it = model.resolveImportedTypes(name);
        if (!it.isEmpty()) {
            return Optional.of(formatSymbolMarkdown(it.getFirst(), model, analysis));
        }
        List<FunctionSymbol> ifs = model.resolveImportedFunctions(name);
        if (!ifs.isEmpty()) {
            FunctionSymbol fn = ifs.getFirst();
            return Optional.of(withDoc(formatFunctionMarkdown(fn, null), findDocComment(fn, model, analysis)));
        }
        return Optional.empty();
    }

    private static String formatSymbolMarkdown(Symbol sym, SemanticModel model, ProjectAnalysisResult analysis) {
        return switch (sym) {
            case FunctionSymbol fn -> withDoc(
                    formatFunctionMarkdown(fn, findMemberOwnerAcrossModules(fn, model, analysis)),
                    findDocComment(fn, model, analysis)
            );
            case FieldSymbol f -> withDoc(
                    codeBlock(formatModifiers(f.modifiers()) + f.type().displayName()
                            + " " + f.owner().name() + "." + f.name()),
                    findDocComment(f, model, analysis)
            );
            case VariableSymbol v -> withDoc(
                    codeBlock(formatModifiers(v.modifiers()) + v.type().displayName() + " " + v.name()),
                    findDocComment(v, model, analysis)
            );
            case TypeSymbol ts -> {
                CompositeSemanticType c = ts.type();
                String mod = c.ownerModule().isAnonymous() ? "" : " // " + c.ownerModule().qualifiedName();
                DocComment doc = findDocComment(c, model, analysis);
                if (doc == null) {
                    doc = findDocComment(ts, model, analysis);
                }
                yield withDoc(codeBlock(c.kind().name().toLowerCase(Locale.ROOT) + " " + c.displayName() + mod), doc);
            }
            default -> codeBlock(sym.name());
        };
    }

    private static String formatFunctionMarkdown(FunctionSymbol fn, CompositeSemanticType owner) {
        FunctionSemanticType sig = fn.signature();
        StringBuilder sb = new StringBuilder();
        sb.append(formatModifiers(fn.modifiers()));
        sb.append(sig.returnType().displayName()).append(' ');
        if (owner != null) {
            sb.append(owner.name()).append('.');
        }
        sb.append(fn.name()).append('(');
        List<SemanticType> pts = sig.parameterTypes();
        for (int i = 0; i < pts.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(pts.get(i).displayName());
        }
        if (sig.variadic()) {
            sb.append("...");
        }
        sb.append(')');
        return codeBlock(sb.toString());
    }

    private static String formatModifiers(Set<TokenType> mods) {
        if (mods == null || mods.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (TokenType m : mods) {
            String kw = m.name();
            if (kw.startsWith("KW_")) {
                sb.append(kw.substring(3).toLowerCase(Locale.ROOT)).append(' ');
            }
        }
        return sb.toString();
    }

    private static String codeBlock(String code) {
        return "```mar\n" + code + "\n```";
    }

    // ==================== GO TO DEFINITION ====================

    public record TargetLocation(Path file, Position pos, int length) {
    }

    public Optional<TargetLocation> definition(Path file, int lspLine, int lspChar) {
        Path norm = file.toAbsolutePath().normalize();
        int row = lspLine + 1;
        int col = lspChar + 1;

        ProjectAnalysisResult analysis = getBestAnalysis(norm);
        if (analysis == null) {
            return Optional.empty();
        }
        AnalyzedModule mod = findModuleForFile(analysis, norm);
        if (mod == null) {
            return Optional.empty();
        }
        SemanticModel model = mod.model();
        List<Statement> fileStmts = statementsForFile(mod, norm);

        // 1. Check if cursor is on an ImportDeclarationStatement -> jump to imported module file (project, stdlib, or .marlib)
        for (Statement stmt : fileStmts) {
            if (stmt instanceof ImportDeclarationStatement imp && imp.pos() != null && imp.pos().row() == row) {
                Optional<TargetLocation> impTarget = resolveImportDefinition(imp, norm, analysis, row, col);
                if (impTarget.isPresent()) {
                    return impTarget;
                }
            }
        }

        // 2. Resolve AST node directly under cursor (prefer exact token hits over broad line hits!)
        List<Object> hits = findExactNodesAt(fileStmts, row, col);
        if (hits.isEmpty()) {
            hits = findNodesAt(fileStmts, row, col);
        }
        for (int i = hits.size() - 1; i >= 0; i--) {
            Object node = hits.get(i);
            Optional<TargetLocation> loc = resolveDefinitionOfNode(node, model, analysis, norm);
            if (loc.isPresent()) {
                return loc;
            }
        }

        // 3. Fallback by word under cursor
        String word = identifierAt(getDocumentText(norm), lspLine, lspChar);
        if (word != null && !word.isEmpty()) {
            Optional<SemanticModel> alias = model.getImportedModuleAlias(word);
            if (alias.isPresent() && alias.get().moduleId().sourceFile() != null) {
                return Optional.of(new TargetLocation(alias.get().moduleId().sourceFile(), new Position(1, 1), 1));
            }
            Optional<TypeSymbol> lt = model.moduleScope().resolveType(word);
            if (lt.isPresent()) {
                return locateSymbol(lt.get(), model, analysis, norm);
            }
            List<FunctionSymbol> lfs = model.moduleScope().resolveLocalFunctions(word);
            if (!lfs.isEmpty()) {
                return locateSymbol(lfs.getFirst(), model, analysis, norm);
            }
            Optional<VariableSymbol> lv = model.moduleScope().resolveLocalVariable(word);
            if (lv.isPresent()) {
                return locateSymbol(lv.get(), model, analysis, norm);
            }
            List<TypeSymbol> it = model.resolveImportedTypes(word);
            if (!it.isEmpty()) {
                return locateSymbol(it.getFirst(), model, analysis, norm);
            }
            List<FunctionSymbol> ifs = model.resolveImportedFunctions(word);
            if (!ifs.isEmpty()) {
                return locateSymbol(ifs.getFirst(), model, analysis, norm);
            }
            List<VariableSymbol> iv = model.resolveImportedVariables(word);
            if (!iv.isEmpty()) {
                return locateSymbol(iv.getFirst(), model, analysis, norm);
            }
        }
        return Optional.empty();
    }

    private Optional<TargetLocation> resolveImportDefinition(
            ImportDeclarationStatement imp,
            Path currentFile,
            ProjectAnalysisResult analysis,
            int row,
            int col
    ) {
        List<Token> segTokens = imp.pathSegments();
        if (segTokens.isEmpty()) {
            return Optional.empty();
        }
        List<String> segs = segTokens.stream().map(Token::lexeme).toList();
        Path root = effectiveSourceRoot(currentFile);

        List<Path> candidateRoots = new ArrayList<>();
        if (root != null) {
            candidateRoots.add(root);
        }
        compiler.resolveEffectiveStdlibRoot(root).ifPresent(candidateRoots::add);
        for (AnalyzedModule am : analysis.modules()) {
            if (am.moduleId().segments().equals(segs) && am.rootFile() != null) {
                return Optional.of(new TargetLocation(am.rootFile(), new Position(1, 1), 1));
            }
        }
        for (Path searchRoot : candidateRoots) {
            Path exact = MarProjectCompiler.resolveModuleFile(searchRoot, segs);
            if (Files.isRegularFile(exact) || openDocuments.containsKey(exact)) {
                return Optional.of(new TargetLocation(exact, new Position(1, 1), 1));
            }
        }
        if (segs.size() >= 2) {
            List<String> parentSegs = segs.subList(0, segs.size() - 1);
            Token lastTok = segTokens.getLast();
            boolean cursorOnLast = !imp.wildcard() && lastTok.pos() != null && lastTok.pos().contains(row, col);
            for (AnalyzedModule am : analysis.modules()) {
                if (am.moduleId().segments().equals(parentSegs)) {
                    if (cursorOnLast) {
                        Optional<TargetLocation> symLoc = locateNamedMemberInModule(lastTok.lexeme(), am, analysis, currentFile);
                        if (symLoc.isPresent()) {
                            return symLoc;
                        }
                    }
                    if (am.rootFile() != null) {
                        return Optional.of(new TargetLocation(am.rootFile(), new Position(1, 1), 1));
                    }
                }
            }
            for (Path searchRoot : candidateRoots) {
                Path parent = MarProjectCompiler.resolveModuleFile(searchRoot, parentSegs);
                if (Files.isRegularFile(parent) || openDocuments.containsKey(parent)) {
                    return Optional.of(new TargetLocation(parent, new Position(1, 1), 1));
                }
            }
        }
        return Optional.empty();
    }

    private Optional<TargetLocation> locateNamedMemberInModule(
            String name,
            AnalyzedModule targetMod,
            ProjectAnalysisResult analysis,
            Path fallbackFile
    ) {
        SemanticModel tm = targetMod.model();
        Optional<TypeSymbol> ts = tm.moduleScope().resolveLocalType(name);
        if (ts.isPresent()) {
            return locateSymbol(ts.get(), tm, analysis, fallbackFile);
        }
        List<FunctionSymbol> fns = tm.moduleScope().resolveLocalFunctions(name);
        if (!fns.isEmpty()) {
            return locateSymbol(fns.getFirst(), tm, analysis, fallbackFile);
        }
        Optional<VariableSymbol> vs = tm.moduleScope().resolveLocalVariable(name);
        if (vs.isPresent()) {
            return locateSymbol(vs.get(), tm, analysis, fallbackFile);
        }
        return Optional.empty();
    }

    private Optional<TargetLocation> resolveDefinitionOfNode(
            Object node,
            SemanticModel model,
            ProjectAnalysisResult analysis,
            Path currentFile
    ) {
        if (node instanceof MemberAccessExpression mem) {
            Optional<FieldSymbol> fs = model.getResolvedField(mem);
            if (fs.isPresent()) {
                return locateSymbol(fs.get(), model, analysis, currentFile);
            }
            Optional<Symbol> sym = model.getSymbol(mem);
            if (sym.isPresent()) {
                return locateSymbol(sym.get(), model, analysis, currentFile);
            }
            Optional<CompositeSemanticType.PropertyInfo> prop = model.getResolvedProperty(mem);
            if (prop.isPresent()) {
                CompositeSemanticType owner = prop.get().owner();
                ModuleId ownerMod = owner.genericTemplate().map(GenericTypeTemplate::ownerModule).orElse(owner.ownerModule());
                Position p = extractPosition(prop.get());
                if (p == null && prop.get().getter().isPresent()) {
                    p = prop.get().getter().get().declarationPos();
                }
                if (p != null && p.row() > 0) {
                    return locatePositionInModule(ownerMod, p, prop.get().name().length(), prop.get().name(), analysis, currentFile);
                }
            }
        }
        if (node instanceof NewObjectExpression newObj) {
            Optional<FunctionSymbol> ctor = model.getResolvedConstructor(newObj);
            if (ctor.isPresent()) {
                Optional<TargetLocation> ctorLoc = locateSymbol(ctor.get(), model, analysis, currentFile);
                if (ctorLoc.isPresent()) {
                    return ctorLoc;
                }
            }
            if (newObj.targetType() != null) {
                Optional<TargetLocation> typeLoc = resolveDefinitionOfNode(newObj.targetType(), model, analysis, currentFile);
                if (typeLoc.isPresent()) {
                    return typeLoc;
                }
            }
        }
        if (node instanceof CallExpression call) {
            Optional<Symbol> sym = model.getSymbol(call);
            if (sym.isPresent()) {
                return locateSymbol(sym.get(), model, analysis, currentFile);
            }
            Optional<FunctionSymbol> ctor = model.getResolvedConstructor(call);
            if (ctor.isPresent()) {
                return locateSymbol(ctor.get(), model, analysis, currentFile);
            }
        }
        if (node instanceof MarType mt) {
            Optional<SemanticType> rt = model.getResolvedType(mt);
            if (rt.isPresent()) {
                SemanticType unwrapped = unwrapComposite(rt.get());
                if (unwrapped instanceof CompositeSemanticType comp) {
                    if (comp.genericTemplate().isPresent()) {
                        GenericTypeTemplate tpl = comp.genericTemplate().get();
                        Position tp = tpl.declarationPos();
                        if (tp != null && tp.row() > 0) {
                            return locatePositionInModule(tpl.ownerModule(), tp, tpl.name().length(), tpl.name(), analysis, currentFile);
                        }
                    }
                    Position p = extractPosition(comp);
                    if (p != null && p.row() > 0) {
                        return locatePositionInModule(comp.ownerModule(), p, comp.name().length(), comp.name(), analysis, currentFile);
                    }
                }
            }
        }
        if (node instanceof ASTNode ast) {
            Optional<Symbol> sym = model.getSymbol(ast);
            if (sym.isPresent()) {
                return locateSymbol(sym.get(), model, analysis, currentFile);
            }
        }
        if (node instanceof IdentifierExpression id) {
            Optional<SemanticModel> alias = model.getImportedModuleAlias(id.token().lexeme());
            if (alias.isPresent() && alias.get().moduleId().sourceFile() != null) {
                return Optional.of(new TargetLocation(alias.get().moduleId().sourceFile(), new Position(1, 1), 1));
            }
        }
        return Optional.empty();
    }

    private Optional<TargetLocation> locateSymbol(
            Symbol sym,
            SemanticModel currentModel,
            ProjectAnalysisResult analysis,
            Path currentFile
    ) {
        Position pos = extractPosition(sym);
        String symName = sym.name();
        ModuleId ownerMod = currentModel.getOwnerModule(sym);

        if (sym instanceof FunctionSymbol fn) {
            Optional<GenericSpecialization.FunctionSpecialization> spec = currentModel.getFunctionSpecialization(fn);
            if (spec.isPresent()) {
                GenericFunctionTemplate tpl = spec.get().template();
                if (tpl.declarationPos() != null && tpl.declarationPos().row() > 0) {
                    pos = tpl.declarationPos();
                }
                if (tpl.ownerModule() != null) {
                    ownerMod = tpl.ownerModule();
                }
                symName = tpl.name();
            } else {
                CompositeSemanticType memOwner = currentModel.getMemberOwner(fn).orElse(null);
                if (memOwner == null) {
                    for (AnalyzedModule am : analysis.modules()) {
                        Optional<CompositeSemanticType> foundOwner = am.model().getMemberOwner(fn);
                        if (foundOwner.isPresent()) {
                            memOwner = foundOwner.get();
                            break;
                        }
                    }
                }
                if (memOwner != null) {
                    ownerMod = memOwner.genericTemplate().map(GenericTypeTemplate::ownerModule).orElse(memOwner.ownerModule());
                } else if (ownerMod == null || ownerMod.equals(currentModel.moduleId())) {
                    for (AnalyzedModule am : analysis.modules()) {
                        if (am.model() == currentModel) continue;
                        for (FunctionSymbol lf : am.model().moduleScope().localFunctions()) {
                            if (lf == fn) {
                                ownerMod = am.moduleId();
                                break;
                            }
                        }
                    }
                }
            }
        } else if (sym instanceof TypeSymbol(CompositeSemanticType comp) && comp.genericTemplate().isPresent()) {
            GenericTypeTemplate tpl = comp.genericTemplate().get();
            if (tpl.declarationPos() != null && tpl.declarationPos().row() > 0) {
                pos = tpl.declarationPos();
            }
            if (tpl.ownerModule() != null) {
                ownerMod = tpl.ownerModule();
            }
            symName = tpl.name();
        } else if (sym instanceof FieldSymbol field) {
            CompositeSemanticType owner = field.owner();
            ownerMod = owner.genericTemplate().map(GenericTypeTemplate::ownerModule).orElse(owner.ownerModule());
        }

        if (pos == null || pos.row() <= 0) {
            return Optional.empty();
        }
        if (ownerMod == null || ownerMod.isAnonymous()) {
            ownerMod = currentModel.moduleId();
        }
        int len = symName != null ? Math.max(1, symName.length()) : 1;
        return locatePositionInModule(ownerMod, pos, len, symName, analysis, currentFile);
    }

    private Optional<TargetLocation> locatePositionInModule(
            ModuleId ownerMod,
            Position pos,
            int len,
            String symName,
            ProjectAnalysisResult analysis,
            Path fallbackFile
    ) {
        AnalyzedModule targetMod = null;
        for (AnalyzedModule am : analysis.modules()) {
            if (am.moduleId().equals(ownerMod)) {
                targetMod = am;
                break;
            }
        }
        if (targetMod != null) {
            // Pass 1: Exact Position object identity (==) inside targetMod's physical files.
            for (var entry : targetMod.statementsByFile().entrySet()) {
                if (containsPositionIdentity(entry.getValue(), pos)) {
                    return Optional.of(new TargetLocation(entry.getKey(), pos, len));
                }
            }
        }
        // Pass 2: Exact Position object identity (==) across ALL analyzed modules
        for (AnalyzedModule am : analysis.modules()) {
            if (am == targetMod) continue;
            for (var entry : am.statementsByFile().entrySet()) {
                if (containsPositionIdentity(entry.getValue(), pos)) {
                    return Optional.of(new TargetLocation(entry.getKey(), pos, len));
                }
            }
        }
        if (targetMod != null) {
            // Pass 3: Match a declaration node with matching Position.equals AND symbol name inside targetMod
            if (symName != null && !symName.isEmpty()) {
                for (var entry : targetMod.statementsByFile().entrySet()) {
                    if (containsDeclarationAt(entry.getValue(), pos, symName)) {
                        return Optional.of(new TargetLocation(entry.getKey(), pos, len));
                    }
                }
            }
            // Pass 4: Fallback to Position.equals inside targetMod
            if (!targetMod.partFiles().isEmpty()) {
                for (var entry : targetMod.statementsByFile().entrySet()) {
                    if (containsPosition(entry.getValue(), pos)) {
                        return Optional.of(new TargetLocation(entry.getKey(), pos, len));
                    }
                }
            }
            return Optional.of(new TargetLocation(targetMod.rootFile(), pos, len));
        }
        if (ownerMod != null && BuiltinTypes.CORE_MODULE_ID.segments().equals(ownerMod.segments())) {
            Optional<String> coreRel = BuiltinTypes.resolveSourceFileName(pos);
            if (coreRel.isPresent()) {
                Path root = effectiveSourceRoot(fallbackFile);
                Optional<Path> stdlibOpt = compiler.resolveEffectiveStdlibRoot(root);
                if (stdlibOpt.isPresent()) {
                    Path phys = stdlibOpt.get().resolve(coreRel.get()).toAbsolutePath().normalize();
                    if (Files.isRegularFile(phys)) {
                        return Optional.of(new TargetLocation(phys, pos, len));
                    }
                }
            }
            return Optional.empty();
        }
        if (ownerMod != null && ownerMod.sourceFile() != null) {
            return Optional.of(new TargetLocation(ownerMod.sourceFile(), pos, len));
        }
        return Optional.of(new TargetLocation(fallbackFile, pos, len));
    }

    // ==================== DOCUMENT SYMBOLS ====================

    public List<Map<String, Object>> documentSymbols(Path file) {
        Path norm = file.toAbsolutePath().normalize();
        ProjectAnalysisResult analysis = getBestAnalysis(norm);
        if (analysis == null) {
            return List.of();
        }
        AnalyzedModule mod = findModuleForFile(analysis, norm);
        if (mod == null) {
            return List.of();
        }
        List<Statement> stmts = statementsForFile(mod, norm);
        List<Map<String, Object>> symbols = new ArrayList<>();
        for (Statement stmt : stmts) {
            collectDocumentSymbols(stmt, symbols);
        }
        return symbols;
    }

    private void collectDocumentSymbols(Statement stmt, List<Map<String, Object>> out) {
        if (stmt instanceof ClassDeclarationStatement c) {
            out.add(buildTypeSymbolNode(c.name(), 5, c.members())); // Class = 5
        } else if (stmt instanceof StructDeclarationStatement s) {
            out.add(buildTypeSymbolNode(s.name(), 23, s.members())); // Struct = 23
        } else if (stmt instanceof UnionDeclarationStatement u) {
            out.add(buildTypeSymbolNode(u.name(), 23, u.members()));
        } else if (stmt instanceof InterfaceDeclarationStatement i) {
            out.add(buildTypeSymbolNode(i.name(), 11, i.members())); // Interface = 11
        } else if (stmt instanceof EnumDeclarationStatement e) {
            List<Statement> children = new ArrayList<>(e.members());
            Map<String, Object> node = buildTypeSymbolNode(e.name(), 10, children); // Enum = 10
            @SuppressWarnings("unchecked")
            List<Object> childList = (List<Object>) node.get("children");
            for (EnumVariant v : e.variants()) {
                Token vn = extractToken(v, "name");
                if (vn != null && vn.pos() != null) {
                    childList.add(makeDocumentSymbol(vn.lexeme(), 22, vn.pos(), vn.lexeme().length(), List.of())); // EnumMember = 22
                }
            }
            out.add(node);
        } else if (stmt instanceof DummyDeclarationStatement d) {
            List<Statement> children = new ArrayList<>(d.fields());
            out.add(buildTypeSymbolNode(d.name(), 23, children));
        } else if (stmt instanceof AnnotationDeclarationStatement a) {
            List<Statement> children = new ArrayList<>(a.fields());
            out.add(buildTypeSymbolNode(a.name(), 11, children));
        } else if (stmt instanceof FunctionDeclarationStatement f) {
            Token fnTok = f.name();
            if (fnTok != null && fnTok.pos() != null) {
                out.add(makeDocumentSymbol(fnTok.lexeme(), 12, fnTok.pos(), fnTok.lexeme().length(), List.of())); // Function = 12
            }
        } else if (stmt instanceof ConstructorDeclarationStatement ctor) {
            Token cn = extractToken(ctor, "name");
            Position p = cn != null ? cn.pos() : ctor.pos();
            String label = cn != null ? cn.lexeme() : "constructor";
            if (p != null) {
                out.add(makeDocumentSymbol(label, 9, p, label.length(), List.of())); // Constructor = 9
            }
        } else if (stmt instanceof PropertyDeclarationStatement prop) {
            Token pn = extractToken(prop, "name");
            if (pn != null && pn.pos() != null) {
                out.add(makeDocumentSymbol(pn.lexeme(), 7, pn.pos(), pn.lexeme().length(), List.of())); // Property = 7
            }
        } else if (stmt instanceof VariableDeclarationStatement v) {
            for (VariableDeclarator d : v.declarators()) {
                Token vn = d.name();
                if (vn != null && vn.pos() != null) {
                    out.add(makeDocumentSymbol(vn.lexeme(), 13, vn.pos(), vn.lexeme().length(), List.of())); // Variable = 13
                }
            }
        }
    }

    private Map<String, Object> buildTypeSymbolNode(Token nameTok, int lspKind, List<Statement> members) {
        List<Map<String, Object>> children = new ArrayList<>();
        if (members != null) {
            for (Statement m : members) {
                if (m instanceof FunctionDeclarationStatement fn) {
                    Token fnTok = fn.name();
                    if (fnTok != null && fnTok.pos() != null) {
                        children.add(makeDocumentSymbol(fnTok.lexeme(), 6, fnTok.pos(), fnTok.lexeme().length(), List.of())); // Method = 6
                    }
                } else if (m instanceof VariableDeclarationStatement vd) {
                    for (VariableDeclarator d : vd.declarators()) {
                        Token dn = d.name();
                        if (dn != null && dn.pos() != null) {
                            children.add(makeDocumentSymbol(dn.lexeme(), 8, dn.pos(), dn.lexeme().length(), List.of())); // Field = 8
                        }
                    }
                } else {
                    collectDocumentSymbols(m, children);
                }
            }
        }
        String label = nameTok != null ? nameTok.lexeme() : "<anonymous>";
        Position pos = nameTok != null ? nameTok.pos() : new Position(1, 1);
        return makeDocumentSymbol(label, lspKind, pos, label.length(), children);
    }

    private static Map<String, Object> makeDocumentSymbol(
            String name,
            int kind,
            Position pos,
            int len,
            List<Map<String, Object>> children
    ) {
        Map<String, Object> range = toLspRange(pos, len);
        return JsonCodec.obj(
                "name", name,
                "kind", kind,
                "range", range,
                "selectionRange", range,
                "children", new ArrayList<Object>(children)
        );
    }

    // ==================== COMPLETION ("GOOD ENOUGH" WITHOUT PARSER RECOVERY REWORK) ====================

    public List<Map<String, Object>> completion(Path file, int lspLine, int lspChar) {
        Path norm = file.toAbsolutePath().normalize();
        String text = getDocumentText(norm);
        String linePrefix = linePrefixAt(text, lspLine, lspChar);

        // 1. Import path completion: 'import ...', 'public import ...', 'import child ...', 'import parent ...'
        Matcher impMatcher = IMPORT_LINE_PATTERN.matcher(linePrefix);
        if (impMatcher.matches()) {
            String typedPath = impMatcher.group(1) != null ? impMatcher.group(1) : "";
            return completeImportPath(norm, typedPath);
        }

        ProjectAnalysisResult analysis = getBestAnalysis(norm);
        AnalyzedModule mod = analysis != null ? findModuleForFile(analysis, norm) : null;
        SemanticModel model = mod != null ? mod.model() : null;

        // 2. Member completion after '.' or '?.' (also supports string literals like `"abc".`)
        if (linePrefix.matches(".*\"\\s*\\.\\s*[A-Za-z0-9_]*$")) {
            int dot = linePrefix.lastIndexOf('.');
            String mp = linePrefix.substring(dot + 1).trim();
            Map<String, Map<String, Object>> strItems = new LinkedHashMap<>();
            collectMembersOfType(StringSemanticType.INSTANCE, mp, strItems, model, analysis);
            if (!strItems.isEmpty()) {
                return new ArrayList<>(strItems.values());
            }
        }
        Matcher memMatcher = MEMBER_PREFIX_PATTERN.matcher(linePrefix);
        if (memMatcher.find()) {
            String receiverName = memMatcher.group(1);
            String memberPrefix = memMatcher.group(2);
            List<Map<String, Object>> memberItems = completeMembersOf(receiverName, memberPrefix, norm, mod, analysis);
            if (!memberItems.isEmpty()) {
                return memberItems;
            }
        }

        // 3. Scope symbols + keywords filtered by current identifier prefix
        String prefix = trailingIdentifierPrefix(linePrefix);
        return completeScopeAndKeywords(prefix, model);
    }

    private List<Map<String, Object>> completeImportPath(Path file, String typedPath) {
        Path root = effectiveSourceRoot(file);
        int lastDot = typedPath.lastIndexOf('.');
        String dirPart = lastDot >= 0 ? typedPath.substring(0, lastDot) : "";
        String itemPrefix = lastDot >= 0 ? typedPath.substring(lastDot + 1) : typedPath;

        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        if (root != null && Files.isDirectory(root)) {
            collectImportCompletions(root, dirPart, itemPrefix, "package", "module", items);
        }
        List<Path> depLibs = resolveManifestLibraries(file);
        if (!depLibs.isEmpty()) {
            BuildCache libCache = BuildCache.open(null).orElse(null);
            for (Path libPath : depLibs) {
                try {
                    MarLibArchive.LoadedLibrary lib = MarLibArchive.load(libPath, libCache);
                    String libTag = lib.manifest() != null ? lib.manifest().name() : "marlib";
                    collectImportCompletions(
                            lib.sourcesRoot(), dirPart, itemPrefix,
                            libTag + " package", libTag + " module", items
                    );
                } catch (IOException ignored) {
                }
            }
        }
        try {
            StdlibResolver.resolve(compiler.explicitStdlibRoot(), root).ifPresent(stdlibRoot ->
                    collectImportCompletions(stdlibRoot, dirPart, itemPrefix, "stdlib package", "stdlib module", items)
            );
        } catch (StdlibResolver.InvalidStdlibException ignored) {
        }
        return new ArrayList<>(items.values());
    }

    private static void collectImportCompletions(
            Path baseRoot,
            String dirPart,
            String itemPrefix,
            String pkgDetail,
            String modDetail,
            Map<String, Map<String, Object>> items
    ) {
        Path searchDir = baseRoot;
        if (!dirPart.isEmpty()) {
            for (String seg : dirPart.split("\\.")) {
                searchDir = searchDir.resolve(seg);
            }
        }
        if (!Files.isDirectory(searchDir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(searchDir)) {
            stream.sorted().forEach(p -> {
                String fn = p.getFileName().toString();
                if (Files.isDirectory(p) && !fn.startsWith(".")) {
                    if (fn.startsWith(itemPrefix)) {
                        items.putIfAbsent(fn, makeCompletionItem(fn, 9, pkgDetail)); // Module = 9
                    }
                } else if (Files.isRegularFile(p) && fn.endsWith(".mar")) {
                    String modName = fn.substring(0, fn.length() - 4);
                    if (modName.startsWith(itemPrefix)) {
                        items.putIfAbsent(modName, makeCompletionItem(modName, 9, modDetail));
                    }
                }
            });
        } catch (IOException ignored) {
        }
    }

    private List<Map<String, Object>> completeMembersOf(
            String receiverName,
            String memberPrefix,
            Path file,
            AnalyzedModule mod,
            ProjectAnalysisResult analysis
    ) {
        SemanticModel model = mod != null ? mod.model() : null;
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();

        // 2a. Module qualifier (e.g. 'math.' or 'f.')
        if (model != null) {
            Optional<SemanticModel> modAlias = model.getImportedModuleAlias(receiverName);
            if (modAlias.isPresent()) {
                SemanticModel target = modAlias.get();
                for (SemanticModel.ExportedType et : target.allExportedTypes()) {
                    if (et.exportedName().startsWith(memberPrefix)) {
                        items.putIfAbsent(et.exportedName(), makeCompletionItem(et.exportedName(), 7, et.symbol().type().displayName(), findDocComment(et.symbol().type(), target, analysis)));
                    }
                }
                for (SemanticModel.ExportedGenericType egt : target.allExportedGenericTypes()) {
                    if (egt.exportedName().startsWith(memberPrefix)) {
                        items.putIfAbsent(egt.exportedName(), makeCompletionItem(egt.exportedName(), 7, egt.template().name() + "<...>", findDocComment(egt.template(), target, analysis)));
                    }
                }
                for (SemanticModel.ExportedFunction ef : target.allExportedFunctions()) {
                    if (ef.exportedName().startsWith(memberPrefix)) {
                        items.putIfAbsent(ef.exportedName(), makeCompletionItem(ef.exportedName(), 3, formatSignatureDetail(ef.symbol()), findDocComment(ef.symbol(), target, analysis)));
                    }
                }
                for (SemanticModel.ExportedGenericFunction egf : target.allExportedGenericFunctions()) {
                    if (egf.exportedName().startsWith(memberPrefix)) {
                        items.putIfAbsent(egf.exportedName(), makeCompletionItem(egf.exportedName(), 3, egf.template().name() + "<...>(...)", findDocComment(egf.template(), target, analysis)));
                    }
                }
                for (SemanticModel.ExportedVariable ev : target.allExportedVariables()) {
                    if (ev.exportedName().startsWith(memberPrefix)) {
                        items.putIfAbsent(ev.exportedName(), makeCompletionItem(ev.exportedName(), 6, ev.symbol().type().displayName(), findDocComment(ev.symbol(), target, analysis)));
                    }
                }
                return new ArrayList<>(items.values());
            }
        }

        // 2a-bis. Built-in static members on 'string.' and primitive types ('int.', 'double.', etc.)
        //         driven directly from the Mar companion structs in core!
        if ("string".equals(receiverName)) {
            CompositeSemanticType strComp = BuiltinTypes.primitiveCompanionOf(StringSemanticType.INSTANCE);
            if (strComp != null) {
                collectStaticMembersOfComposite(strComp, memberPrefix, items, model, analysis, true);
            }
            return new ArrayList<>(items.values());
        }
        PrimitiveType staticPrim = resolvePrimitiveByName(receiverName);
        if (staticPrim != null) {
            CompositeSemanticType primComp = BuiltinTypes.primitiveCompanionOf(staticPrim);
            if (primComp != null) {
                collectStaticMembersOfComposite(primComp, memberPrefix, items, model, analysis, true);
            }
            return new ArrayList<>(items.values());
        }

        // 2b. Static access on a type name (e.g. 'TargetPlatform.', 'User.', 'Color.')
        CompositeSemanticType staticType = model != null
                ? resolveTypeNameInModel(receiverName, model)
                : BuiltinTypes.coreModel().moduleScope().resolveLocalType(receiverName)
                        .map(TypeSymbol::type)
                        .filter(t -> !t.modifiers().contains(TokenType.KW_PRIVATE) && !BuiltinTypes.isPrimitiveCompanion(t))
                        .orElse(null);
        if (staticType != null) {
            collectStaticMembersOfComposite(staticType, memberPrefix, items, model, analysis, false);
            if (!items.isEmpty()) {
                return new ArrayList<>(items.values());
            }
        }

        // 2c. Instance variable/parameter/field in this file -> complete instance members of its SemanticType!
        SemanticType receiverType = mod != null ? findVariableTypeByName(receiverName, file, mod) : null;
        if (receiverType == null) {
            receiverType = inferVariableTypeFromText(receiverName, file, model);
        }
        if (receiverType != null) {
            collectMembersOfType(receiverType, memberPrefix, items, model, analysis);
        }
        return new ArrayList<>(items.values());
    }

    private void collectStaticMembersOfComposite(
            CompositeSemanticType staticType,
            String memberPrefix,
            Map<String, Map<String, Object>> items,
            SemanticModel model,
            ProjectAnalysisResult analysis,
            boolean publicOnly
    ) {
        for (FieldSymbol f : staticType.staticFields()) {
            if (publicOnly && !isPublicMember(f.modifiers())) {
                continue;
            }
            if (f.name().startsWith(memberPrefix)) {
                int kind = f.isConst() ? 21 : 5; // Constant = 21, Field = 5
                items.putIfAbsent(f.name(), makeCompletionItem(f.name(), kind, f.type().displayName(), findDocComment(f, model, analysis)));
            }
        }
        for (CompositeSemanticType.PropertyInfo prop : staticType.allDeclaredProperties()) {
            if (!prop.isStatic()) continue;
            if (publicOnly && !isPublicMember(prop.modifiers())) continue;
            if (prop.name().startsWith(memberPrefix)) {
                items.putIfAbsent(prop.name(), makeCompletionItem(prop.name(), 10, prop.type().displayName(), findDocComment(prop, model, analysis)));
            }
        }
        for (FunctionSymbol m : staticType.allDeclaredStaticMethods()) {
            if (publicOnly && !isPublicMember(m.modifiers())) {
                continue;
            }
            if (m.name().startsWith(memberPrefix)) {
                items.putIfAbsent(m.name(), makeCompletionItem(m.name(), 2, formatSignatureDetail(m), findDocComment(m, model, analysis)));
            }
        }
        for (CompositeSemanticType.EnumVariantInfo ev : staticType.enumVariants()) {
            String evName = extractName(ev);
            if (evName != null && evName.startsWith(memberPrefix)) {
                items.putIfAbsent(evName, makeCompletionItem(evName, 20, staticType.name(), findDocComment(ev, model, analysis)));
            }
        }
    }

    private static boolean isPublicMember(Set<TokenType> modifiers) {
        return !modifiers.contains(TokenType.KW_PRIVATE)
                && !modifiers.contains(TokenType.KW_INTERNAL)
                && !modifiers.contains(TokenType.KW_PROTECTED)
                && !modifiers.contains(TokenType.KW_FAMILY);
    }

    private static PrimitiveType resolvePrimitiveByName(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        for (PrimitiveType pt : PrimitiveType.values()) {
            if (!pt.isVoid() && pt.displayName().equals(name)) {
                return pt;
            }
        }
        return null;
    }

    private static void collectPrimitiveStaticMembers(
            PrimitiveType prim,
            String prefix,
            Map<String, Map<String, Object>> items
    ) {
        String pName = prim.displayName();
        if ("BITS".startsWith(prefix)) {
            items.putIfAbsent("BITS", makeCompletionItem("BITS", 21, "int"));
        }
        if ("BYTES".startsWith(prefix)) {
            items.putIfAbsent("BYTES", makeCompletionItem("BYTES", 21, "ulong"));
        }
        if (prim.isInteger()) {
            if ("MIN_VALUE".startsWith(prefix)) items.putIfAbsent("MIN_VALUE", makeCompletionItem("MIN_VALUE", 21, pName));
            if ("MAX_VALUE".startsWith(prefix)) items.putIfAbsent("MAX_VALUE", makeCompletionItem("MAX_VALUE", 21, pName));
            if ("parse".startsWith(prefix)) items.putIfAbsent("parse", makeCompletionItem("parse", 2, pName + " (string)"));
        } else if (prim.isFloating()) {
            if ("MIN_VALUE".startsWith(prefix)) items.putIfAbsent("MIN_VALUE", makeCompletionItem("MIN_VALUE", 21, pName));
            if ("MAX_VALUE".startsWith(prefix)) items.putIfAbsent("MAX_VALUE", makeCompletionItem("MAX_VALUE", 21, pName));
            if ("MIN_NORMAL".startsWith(prefix)) items.putIfAbsent("MIN_NORMAL", makeCompletionItem("MIN_NORMAL", 21, pName));
            if ("NAN".startsWith(prefix)) items.putIfAbsent("NAN", makeCompletionItem("NAN", 21, pName));
            if ("POS_INF".startsWith(prefix)) items.putIfAbsent("POS_INF", makeCompletionItem("POS_INF", 21, pName));
            if ("NEG_INF".startsWith(prefix)) items.putIfAbsent("NEG_INF", makeCompletionItem("NEG_INF", 21, pName));
            if ("isNaN".startsWith(prefix)) items.putIfAbsent("isNaN", makeCompletionItem("isNaN", 2, "boolean (" + pName + ")"));
            if ("isInfinite".startsWith(prefix)) items.putIfAbsent("isInfinite", makeCompletionItem("isInfinite", 2, "boolean (" + pName + ")"));
            if ("isFinite".startsWith(prefix)) items.putIfAbsent("isFinite", makeCompletionItem("isFinite", 2, "boolean (" + pName + ")"));
            if ("parse".startsWith(prefix)) items.putIfAbsent("parse", makeCompletionItem("parse", 2, pName + " (string)"));
        } else if (prim.isChar()) {
            if ("MIN_VALUE".startsWith(prefix)) items.putIfAbsent("MIN_VALUE", makeCompletionItem("MIN_VALUE", 21, pName));
            if ("MAX_VALUE".startsWith(prefix)) items.putIfAbsent("MAX_VALUE", makeCompletionItem("MAX_VALUE", 21, pName));
        } else if (prim.isBoolean()) {
            if ("parse".startsWith(prefix)) items.putIfAbsent("parse", makeCompletionItem("parse", 2, "boolean (string)"));
        }
    }

    private void collectMembersOfType(
            SemanticType rawType,
            String prefix,
            Map<String, Map<String, Object>> items,
            SemanticModel model,
            ProjectAnalysisResult analysis
    ) {
        SemanticType t = unwrapComposite(rawType);
        if (t instanceof CompositeSemanticType comp) {
            for (FieldSymbol f : comp.allInstanceFields()) {
                if (f.name().startsWith(prefix)) {
                    items.putIfAbsent(f.name(), makeCompletionItem(f.name(), 5, f.type().displayName(), findDocComment(f, model, analysis)));
                }
            }
            for (CompositeSemanticType.PropertyInfo prop : comp.allDeclaredProperties()) {
                if (!prop.isStatic() && prop.name().startsWith(prefix)) {
                    items.putIfAbsent(prop.name(), makeCompletionItem(prop.name(), 10, prop.type().displayName(), findDocComment(prop, model, analysis)));
                }
            }
            for (CompositeSemanticType cur = comp; cur != null; cur = cur.superClass().orElse(null)) {
                for (FunctionSymbol m : cur.allDeclaredInstanceMethods()) {
                    if (m.name().startsWith(prefix)) {
                        items.putIfAbsent(m.name(), makeCompletionItem(m.name(), 2, formatSignatureDetail(m), findDocComment(m, model, analysis)));
                    }
                }
            }
            for (CompositeSemanticType iface : comp.allSuperInterfaces()) {
                for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                    if (m.name().startsWith(prefix)) {
                        items.putIfAbsent(m.name(), makeCompletionItem(m.name(), 2, formatSignatureDetail(m), findDocComment(m, model, analysis)));
                    }
                }
            }
        } else if (t == StringSemanticType.INSTANCE) {
            if ("length".startsWith(prefix)) {
                items.putIfAbsent("length", makeCompletionItem("length", 10, "ulong", "Number of UTF-8 bytes in this string."));
            }
            if ("buffer".startsWith(prefix)) {
                items.putIfAbsent("buffer", makeCompletionItem("buffer", 10, "const ubyte*", "Read-only pointer to this string's underlying UTF-8 byte buffer."));
            }
            CompositeSemanticType strComp = BuiltinTypes.primitiveCompanionOf(StringSemanticType.INSTANCE);
            if (strComp != null) {
                for (FunctionSymbol m : strComp.allDeclaredInstanceMethods()) {
                    if (isPublicMember(m.modifiers()) && m.name().startsWith(prefix)) {
                        items.putIfAbsent(m.name(), makeCompletionItem(m.name(), 2, formatSignatureDetail(m), findDocComment(m, model, analysis)));
                    }
                }
                for (CompositeSemanticType.PropertyInfo prop : strComp.allDeclaredProperties()) {
                    if (!prop.isStatic() && isPublicMember(prop.modifiers()) && prop.name().startsWith(prefix)) {
                        items.putIfAbsent(prop.name(), makeCompletionItem(prop.name(), 10, prop.type().displayName(), findDocComment(prop, model, analysis)));
                    }
                }
            }
            for (String m : List.of("equals", "hashCode", "toString", "compareTo")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, 2, "string"));
                }
            }
        } else if (t instanceof RectangularArraySemanticType) {
            for (String m : List.of("length", "buffer", "rank", "dim", "size", "intLength", "uintLength", "clone", "toArray")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, (m.equals("length") || m.equals("buffer") || m.equals("rank")) ? 10 : 2, t.displayName()));
                }
            }
        } else if (t instanceof SliceSemanticType || t instanceof SliceViewSemanticType || t instanceof FixedArraySemanticType) {
            for (String m : List.of("length", "buffer", "size", "intLength", "uintLength", "clone", "toArray", "get", "set", "slice")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, (m.equals("length") || m.equals("buffer")) ? 10 : 2, t.displayName()));
                }
            }
        } else if (t == TypeSemanticType.INSTANCE) {
            for (String m : List.of("name", "superType", "isSubtypeOf")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, 2, "type"));
                }
            }
        } else if (t instanceof DummySemanticType) {
            for (String m : List.of("fieldCount", "fields", "hasField", "get", "set", "forceSet",
                    "setIfAbsent", "remove", "clear", "clone", "toDynamic", "dynamicCopy",
                    "addAll", "addAllIfAbsent", "matchesSchema", "sameSchema", "isDynamic", "typeOf")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, (m.equals("fieldCount") || m.equals("fields")) ? 10 : 2, "dummy"));
                }
            }
        } else if (t instanceof PrimitiveType p && !p.isVoid()) {
            CompositeSemanticType primComp = BuiltinTypes.primitiveCompanionOf(p);
            if (primComp != null) {
                for (FunctionSymbol m : primComp.allDeclaredInstanceMethods()) {
                    if (isPublicMember(m.modifiers()) && m.name().startsWith(prefix)) {
                        items.putIfAbsent(m.name(), makeCompletionItem(m.name(), 2, formatSignatureDetail(m), findDocComment(m, model, analysis)));
                    }
                }
                for (CompositeSemanticType.PropertyInfo prop : primComp.allDeclaredProperties()) {
                    if (!prop.isStatic() && isPublicMember(prop.modifiers()) && prop.name().startsWith(prefix)) {
                        items.putIfAbsent(prop.name(), makeCompletionItem(prop.name(), 10, prop.type().displayName(), findDocComment(prop, model, analysis)));
                    }
                }
            }
            for (String m : List.of("equals", "hashCode", "toString", "compareTo")) {
                if (m.startsWith(prefix)) {
                    items.putIfAbsent(m, makeCompletionItem(m, 2, p.displayName()));
                }
            }
        }
    }

    private List<Map<String, Object>> completeScopeAndKeywords(String prefix, SemanticModel model) {
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        if (model != null) {
            for (TypeSymbol ts : model.moduleScope().localTypes()) {
                if (ts.name().startsWith(prefix)) {
                    items.putIfAbsent(ts.name(), makeCompletionItem(ts.name(), 7, ts.type().displayName()));
                }
            }
            for (FunctionSymbol fn : model.moduleScope().localFunctions()) {
                if (fn.name().startsWith(prefix)) {
                    items.putIfAbsent(fn.name(), makeCompletionItem(fn.name(), 3, formatSignatureDetail(fn)));
                }
            }
            for (VariableSymbol v : model.moduleScope().localVariables()) {
                if (v.name().startsWith(prefix)) {
                    items.putIfAbsent(v.name(), makeCompletionItem(v.name(), 6, v.type().displayName()));
                }
            }
            for (var entry : model.importedModuleAliases().entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 9, "module " + entry.getValue().moduleId().qualifiedName()));
                }
            }
            for (var entry : model.allImportedTypes().entrySet()) {
                if (entry.getKey().startsWith(prefix) && !entry.getValue().isEmpty()) {
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 7, entry.getValue().getFirst().type().displayName()));
                }
            }
            for (var entry : model.allImportedFunctions().entrySet()) {
                if (entry.getKey().startsWith(prefix) && !entry.getValue().isEmpty()) {
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 3, formatSignatureDetail(entry.getValue().getFirst())));
                }
            }
            for (var entry : model.allImportedVariables().entrySet()) {
                if (entry.getKey().startsWith(prefix) && !entry.getValue().isEmpty()) {
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 6, entry.getValue().getFirst().type().displayName()));
                }
            }
            for (var entry : model.allImportedGenericTypes().entrySet()) {
                if (entry.getKey().startsWith(prefix) && !entry.getValue().isEmpty()) {
                    GenericTypeTemplate tpl = entry.getValue().getFirst();
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 7, tpl.name() + "<...>", findDocComment(tpl, model, null)));
                }
            }
            for (var entry : model.allImportedGenericFunctions().entrySet()) {
                if (entry.getKey().startsWith(prefix) && !entry.getValue().isEmpty()) {
                    GenericFunctionTemplate fnTpl = entry.getValue().getFirst();
                    items.putIfAbsent(entry.getKey(), makeCompletionItem(entry.getKey(), 3, fnTpl.name() + "<...>(...)", findDocComment(fnTpl, model, null)));
                }
            }
        }
        for (CompositeSemanticType builtin : BuiltinTypes.allBuiltinTypes()) {
            if (builtin.modifiers().contains(TokenType.KW_PRIVATE) || BuiltinTypes.isPrimitiveCompanion(builtin)) {
                continue;
            }
            if (builtin.name().startsWith(prefix)) {
                items.putIfAbsent(builtin.name(), makeCompletionItem(
                        builtin.name(), 7,
                        "builtin " + builtin.kind().name().toLowerCase(Locale.ROOT),
                        findDocComment(builtin, model, null)
                ));
            }
        }
        for (GenericTypeTemplate tpl : BuiltinTypes.allBuiltinGenericTypes()) {
            if (tpl.name().startsWith(prefix)) {
                items.putIfAbsent(tpl.name(), makeCompletionItem(
                        tpl.name(), 7,
                        "builtin " + tpl.name() + "<...>",
                        findDocComment(tpl, model, null)
                ));
            }
        }
        for (GenericFunctionTemplate fnTpl : BuiltinTypes.allBuiltinGenericFunctions()) {
            if (fnTpl.name().startsWith(prefix)) {
                items.putIfAbsent(fnTpl.name(), makeCompletionItem(
                        fnTpl.name(), 3,
                        "builtin " + fnTpl.name() + "<...>(...)",
                        findDocComment(fnTpl, model, null)
                ));
            }
        }
        for (String kw : MAR_KEYWORDS) {
            if (kw.startsWith(prefix)) {
                items.putIfAbsent(kw, makeCompletionItem(kw, 14, "keyword")); // Keyword = 14
            }
        }
        return new ArrayList<>(items.values());
    }

    private static Map<String, Object> makeCompletionItem(String label, int kind, String detail) {
        return JsonCodec.obj("label", label, "kind", kind, "detail", detail);
    }

    private static Map<String, Object> makeCompletionItem(String label, int kind, String detail, DocComment doc) {
        if (doc == null || doc.isEmpty()) {
            return makeCompletionItem(label, kind, detail);
        }
        String md = doc.toMarkdown();
        if (md.isEmpty()) {
            return makeCompletionItem(label, kind, detail);
        }
        return makeCompletionItem(label, kind, detail, md);
    }

    private static Map<String, Object> makeCompletionItem(String label, int kind, String detail, String markdownDoc) {
        if (markdownDoc == null || markdownDoc.isEmpty()) {
            return makeCompletionItem(label, kind, detail);
        }
        return JsonCodec.obj(
                "label", label,
                "kind", kind,
                "detail", detail,
                "documentation", JsonCodec.obj("kind", "markdown", "value", markdownDoc)
        );
    }

    private static String formatSignatureDetail(FunctionSymbol fn) {
        FunctionSemanticType sig = fn.signature();
        StringBuilder sb = new StringBuilder(sig.returnType().displayName()).append(" (");
        for (int i = 0; i < sig.parameterTypes().size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(sig.parameterTypes().get(i).displayName());
        }
        if (sig.variadic()) sb.append("...");
        sb.append(')');
        return sb.toString();
    }

    // ==================== AST / MODEL HELPERS ====================

    private ProjectAnalysisResult getBestAnalysis(Path norm) {
        long curVersion = workspaceVersion.get();
        CachedAnalysis latest = latestAnalyses.get(norm);
        if (latest != null && latest.version() == curVersion && !latest.result().modules().isEmpty()) {
            return latest.result();
        }
        if (openDocuments.containsKey(norm) || Files.isRegularFile(norm)) {
            analyzeFileAtVersion(norm, curVersion);
            CachedAnalysis fresh = latestAnalyses.get(norm);
            if (fresh != null && !fresh.result().modules().isEmpty()) {
                return fresh.result();
            }
        }
        if (latest != null && !latest.result().modules().isEmpty()) {
            return latest.result();
        }
        return lastValidAnalyses.get(norm);
    }

    private static AnalyzedModule findModuleForFile(ProjectAnalysisResult analysis, Path file) {
        for (AnalyzedModule am : analysis.modules()) {
            if (sameFile(am.rootFile(), file)) {
                return am;
            }
            for (Path part : am.partFiles()) {
                if (sameFile(part, file)) {
                    return am;
                }
            }
        }
        return analysis.modules().isEmpty() ? null : analysis.modules().getLast();
    }

    private static CompositeSemanticType resolveTypeNameInModel(String name, SemanticModel model) {
        Optional<TypeSymbol> local = model.moduleScope().resolveType(name);
        if (local.isPresent()) {
            return local.get().type();
        }
        List<TypeSymbol> imported = model.resolveImportedTypes(name);
        if (!imported.isEmpty()) {
            return imported.getFirst().type();
        }
        return null;
    }

    private SemanticType findVariableTypeByName(String name, Path file, AnalyzedModule mod) {
        SemanticModel model = mod.model();
        Optional<VariableSymbol> global = model.moduleScope().resolveLocalVariable(name);
        if (global.isPresent()) {
            return global.get().type();
        }
        List<VariableSymbol> imp = model.resolveImportedVariables(name);
        if (!imp.isEmpty()) {
            return imp.getFirst().type();
        }
        List<Statement> stmts = statementsForFile(mod, file);
        SemanticType[] found = new SemanticType[1];
        walkAst(stmts, node -> {
            if (found[0] != null) return;
            switch (node) {
                case VariableDeclarator d when d.name() != null && name.equals(d.name().lexeme()) -> {
                    model.getVariableDeclaration(d).ifPresent(v -> found[0] = v.type());
                    if (found[0] == null) {
                        model.getFieldDeclaration(d).ifPresent(f -> found[0] = f.type());
                    }
                }
                case Parameter p when p.name() != null && name.equals(p.name().lexeme()) ->
                        model.getParameterDeclaration(p).ifPresent(v -> found[0] = v.type());
                case IdentifierExpression id when name.equals(id.token().lexeme()) ->
                        model.getExpressionType(id).filter(t -> !t.isError()).ifPresent(t -> found[0] = t);
                default -> {}
            }
        });
        return found[0];
    }

    private SemanticType inferVariableTypeFromText(String varName, Path file, SemanticModel model) {
        String text = getDocumentText(file);
        if (text == null || text.isEmpty()) {
            return null;
        }
        Pattern declPat = Pattern.compile(
                "(?:^|[;{(,\\s])([A-Za-z_][A-Za-z0-9_<>\\[\\]?*^]*)\\s+" + Pattern.quote(varName) + "\\b"
        );
        Matcher m = declPat.matcher(text);
        String matchedType = null;
        while (m.find()) {
            String candidate = m.group(1);
            if (!MAR_KEYWORDS.contains(candidate) || "string".equals(candidate) || resolvePrimitiveByName(candidate) != null) {
                matchedType = candidate;
            }
        }
        if (matchedType == null) {
            return null;
        }
        if ("string".equals(matchedType)) {
            return StringSemanticType.INSTANCE;
        }
        PrimitiveType pt = resolvePrimitiveByName(matchedType);
        if (pt != null) {
            return pt;
        }
        if ("type".equals(matchedType)) {
            return TypeSemanticType.INSTANCE;
        }
        if ("dummy".equals(matchedType)) {
            return DummySemanticType.INSTANCE;
        }
        if (matchedType.endsWith("[]")) {
            return new SliceSemanticType(PrimitiveType.BYTE);
        }
        if (model != null) {
            int lt = matchedType.indexOf('<');
            String baseName = lt > 0 ? matchedType.substring(0, lt) : matchedType;
            CompositeSemanticType comp = resolveTypeNameInModel(baseName, model);
            if (comp != null) {
                return comp;
            }
        }
        return null;
    }

    private static SemanticType unwrapComposite(SemanticType type) {
        SemanticType cur = QualifiedSemanticType.unwrap(type);
        while (true) {
            if (cur instanceof OptionalSemanticType(SemanticType inner)) {
                cur = QualifiedSemanticType.unwrap(inner);
            } else if (cur instanceof ManagedRefSemanticType(SemanticType inner)) {
                cur = QualifiedSemanticType.unwrap(inner);
            } else if (cur instanceof PointerSemanticType(SemanticType inner)) {
                cur = QualifiedSemanticType.unwrap(inner);
            } else {
                break;
            }
        }
        return cur;
    }

    private static List<Object> findExactNodesAt(List<Statement> stmts, int row, int col) {
        List<Object> exactMatches = new ArrayList<>();
        walkAst(stmts, node -> {
            Token primaryTok = primaryIdentifierToken(node);
            if (primaryTok == null || primaryTok.pos() == null) {
                return;
            }
            Position p = primaryTok.pos();
            if (p.row() != row) {
                return;
            }
            int len = Math.max(1, primaryTok.lexeme().length());
            if (col >= p.col() && col <= p.col() + len) {
                exactMatches.add(node);
            }
        });
        return exactMatches;
    }

    private static List<Object> findNodesAt(List<Statement> stmts, int row, int col) {
        List<Object> exactMatches = new ArrayList<>();
        List<Object> lineMatches = new ArrayList<>();
        walkAst(stmts, node -> {
            Token primaryTok = primaryIdentifierToken(node);
            Position p = primaryTok != null ? primaryTok.pos() : nodePosition(node);
            if (p == null || p.row() != row) {
                return;
            }
            int len = primaryTok != null ? primaryTok.lexeme().length() : 1;
            if (col >= p.col() && col <= p.col() + Math.max(1, len)) {
                exactMatches.add(node);
            } else if (col >= p.col()) {
                lineMatches.add(node);
            }
        });
        if (!exactMatches.isEmpty()) {
            return exactMatches;
        }
        // Sort by closest column <= cursor
        lineMatches.sort(Comparator.comparingInt(n -> {
            Position p = nodePosition(n);
            return p != null ? p.col() : 0;
        }));
        return lineMatches;
    }

    private static Position nodePosition(Object node) {
        return switch (node) {
            case ASTNode ast -> ast.pos();
            case VariableDeclarator vd -> vd.name() != null ? vd.name().pos() : null;
            case Parameter p -> p.name() != null ? p.name().pos() : null;
            default -> null;
        };
    }

    private static Token primaryIdentifierToken(Object node) {
        return switch (node) {
            case IdentifierExpression id -> id.token();
            case ThisExpression th -> th.keyword();
            case SuperExpression su -> su.keyword();
            case MemberAccessExpression mem -> mem.identifier();
            case SimpleType st -> st.type();
            case MemberType mt -> mt.name();
            case VariableDeclarator vd -> vd.name();
            case Parameter p -> p.name();
            case FunctionDeclarationStatement fn -> fn.name();
            case ConstructorDeclarationStatement ctor -> ctor.name();
            case PropertyDeclarationStatement prop -> prop.name();
            case ClassDeclarationStatement c -> c.name();
            case StructDeclarationStatement s -> s.name();
            case UnionDeclarationStatement u -> u.name();
            case InterfaceDeclarationStatement i -> i.name();
            case EnumDeclarationStatement e -> e.name();
            case DummyDeclarationStatement d -> d.name();
            case AnnotationDeclarationStatement a -> a.name();
            default -> null;
        };
    }

    private static void walkAst(Object root, java.util.function.Consumer<Object> consumer) {
        walkAstRec(root, consumer, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static void walkAstRec(Object obj, java.util.function.Consumer<Object> consumer, Set<Object> visited) {
        if (obj == null || !visited.add(obj)) {
            return;
        }
        if (obj instanceof Iterable<?> it) {
            for (Object child : it) {
                walkAstRec(child, consumer, visited);
            }
            return;
        }
        if (obj instanceof ASTNode || obj instanceof VariableDeclarator || obj instanceof Parameter) {
            consumer.accept(obj);
        }
        Class<?> cls = obj.getClass();
        if (cls.isRecord()) {
            for (RecordComponent rc : cls.getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(obj);
                    if (val instanceof ASTNode || val instanceof Iterable<?> || (val != null && val.getClass().isRecord() && !(val instanceof Position) && !(val instanceof Token))) {
                        walkAstRec(val, consumer, visited);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
    }

    private static boolean containsPositionIdentity(List<Statement> stmts, Position target) {
        if (stmts == null || target == null) {
            return false;
        }
        boolean[] found = new boolean[1];
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        containsPosIdentityRec(stmts, target, visited, found);
        return found[0];
    }

    private static void containsPosIdentityRec(Object obj, Position target, Set<Object> visited, boolean[] found) {
        if (obj == null || found[0] || !visited.add(obj)) return;
        if (obj instanceof Position p) {
            if (p == target) found[0] = true;
            return;
        }
        if (obj instanceof Token tok) {
            if (tok.pos() == target) found[0] = true;
            return;
        }
        if (obj instanceof Iterable<?> it) {
            for (Object c : it) containsPosIdentityRec(c, target, visited, found);
            return;
        }
        if (obj instanceof ASTNode ast && ast.pos() == target) {
            found[0] = true;
            return;
        }
        Class<?> cls = obj.getClass();
        if (cls.isRecord()) {
            for (RecordComponent rc : cls.getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(obj);
                    if (val instanceof ASTNode || val instanceof Token || val instanceof Position
                            || val instanceof Iterable<?> || (val != null && val.getClass().isRecord())) {
                        containsPosIdentityRec(val, target, visited, found);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
    }

    private static boolean containsDeclarationAt(List<Statement> stmts, Position target, String symName) {
        if (stmts == null || target == null || symName == null) {
            return false;
        }
        boolean[] found = new boolean[1];
        walkAst(stmts, node -> {
            if (found[0]) return;
            Token nameTok = switch (node) {
                case ClassDeclarationStatement c -> c.name();
                case StructDeclarationStatement s -> s.name();
                case UnionDeclarationStatement u -> u.name();
                case InterfaceDeclarationStatement i -> i.name();
                case EnumDeclarationStatement e -> e.name();
                case DummyDeclarationStatement d -> d.name();
                case AnnotationDeclarationStatement a -> a.name();
                case FunctionDeclarationStatement f -> f.name();
                case ConstructorDeclarationStatement c -> c.name();
                case PropertyDeclarationStatement p -> p.name();
                case VariableDeclarator vd -> vd.name();
                case Parameter p -> p.name();
                case EnumVariant ev -> extractToken(ev, "name");
                default -> null;
            };
            if (nameTok != null && symName.equals(nameTok.lexeme())) {
                if (target.equals(nameTok.pos()) || (node instanceof ASTNode ast && target.equals(ast.pos()))) {
                    found[0] = true;
                }
            }
        });
        return found[0];
    }

    private static boolean containsPosition(List<Statement> stmts, Position target) {
        boolean[] found = new boolean[1];
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        containsPosRec(stmts, target, visited, found);
        return found[0];
    }

    private static void containsPosRec(Object obj, Position target, Set<Object> visited, boolean[] found) {
        if (obj == null || found[0] || !visited.add(obj)) return;
        if (obj instanceof Position p) {
            if (p.equals(target)) found[0] = true;
            return;
        }
        if (obj instanceof Token tok) {
            if (target.equals(tok.pos())) found[0] = true;
            return;
        }
        if (obj instanceof Iterable<?> it) {
            for (Object c : it) containsPosRec(c, target, visited, found);
            return;
        }
        if (obj instanceof ASTNode ast && target.equals(ast.pos())) {
            found[0] = true;
            return;
        }
        Class<?> cls = obj.getClass();
        if (cls.isRecord()) {
            for (RecordComponent rc : cls.getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(obj);
                    if (val instanceof ASTNode || val instanceof Token || val instanceof Position || val instanceof Iterable<?> || (val != null && val.getClass().isRecord())) {
                        containsPosRec(val, target, visited, found);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
    }

    private static Position extractPosition(Object obj) {
        if (obj == null) return null;
        if (obj instanceof FunctionSymbol fn) return fn.declarationPos();
        for (String methodName : List.of("declarationPos", "pos")) {
            try {
                Method m = obj.getClass().getMethod(methodName);
                Object res = m.invoke(obj);
                if (res instanceof Position p) {
                    return p;
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    private static Token extractToken(Object obj, String accessor) {
        if (obj == null) return null;
        try {
            Method m = obj.getClass().getMethod(accessor);
            Object res = m.invoke(obj);
            return res instanceof Token t ? t : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static String extractName(Object obj) {
        if (obj == null) return null;
        try {
            Method m = obj.getClass().getMethod("name");
            Object res = m.invoke(obj);
            return res instanceof String s ? s : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private String getDocumentText(Path norm) {
        String open = openDocuments.get(norm);
        if (open != null) {
            return open;
        }
        if (Files.isRegularFile(norm)) {
            try {
                return Files.readString(norm, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
        return "";
    }

    private static String linePrefixAt(String text, int lspLine, int lspChar) {
        if (text == null || text.isEmpty() || lspLine < 0) return "";
        String[] lines = text.split("\r?\n", -1);
        if (lspLine >= lines.length) return "";
        String line = lines[lspLine];
        int end = Math.max(0, Math.min(lspChar, line.length()));
        return line.substring(0, end);
    }

    private static String trailingIdentifierPrefix(String linePrefix) {
        int i = linePrefix.length();
        while (i > 0 && (Character.isLetterOrDigit(linePrefix.charAt(i - 1)) || linePrefix.charAt(i - 1) == '_')) {
            i--;
        }
        return linePrefix.substring(i);
    }

    private static String identifierAt(String text, int lspLine, int lspChar) {
        if (text == null || text.isEmpty() || lspLine < 0) return null;
        String[] lines = text.split("\r?\n", -1);
        if (lspLine >= lines.length) return null;
        String line = lines[lspLine];
        if (line.isEmpty()) return null;
        int idx = Math.max(0, Math.min(lspChar, line.length() - 1));
        if (!isIdentChar(line.charAt(idx)) && idx > 0 && isIdentChar(line.charAt(idx - 1))) {
            idx--;
        }
        if (!isIdentChar(line.charAt(idx))) return null;
        int start = idx;
        while (start > 0 && isIdentChar(line.charAt(start - 1))) start--;
        int end = idx + 1;
        while (end < line.length() && isIdentChar(line.charAt(end))) end++;
        return line.substring(start, end);
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public static Map<String, Object> toLspRange(Position pos) {
        if (pos == null) {
            return JsonCodec.obj(
                    "start", JsonCodec.obj("line", 0, "character", 0),
                    "end", JsonCodec.obj("line", 0, "character", 1)
            );
        }
        int startLine = Math.max(0, pos.row() - 1);
        int startCol = Math.max(0, pos.col() - 1);
        if (pos.hasSpan()) {
            int endLine = Math.max(startLine, pos.endRow() - 1);
            int endCol = Math.max(0, pos.endCol() - 1);
            if (endLine == startLine && endCol <= startCol) {
                endCol = startCol + 1;
            }
            return JsonCodec.obj(
                    "start", JsonCodec.obj("line", startLine, "character", startCol),
                    "end", JsonCodec.obj("line", endLine, "character", endCol)
            );
        }
        return JsonCodec.obj(
                "start", JsonCodec.obj("line", startLine, "character", startCol),
                "end", JsonCodec.obj("line", startLine, "character", startCol + 1)
        );
    }

    public static Map<String, Object> toLspRange(Position pos, int length) {
        if (pos != null && pos.hasSpan() && length <= 1) {
            return toLspRange(pos);
        }
        int line = pos != null ? Math.max(0, pos.row() - 1) : 0;
        int col = pos != null ? Math.max(0, pos.col() - 1) : 0;
        int endCol = col + Math.max(1, length);
        return JsonCodec.obj(
                "start", JsonCodec.obj("line", line, "character", col),
                "end", JsonCodec.obj("line", line, "character", endCol)
        );
    }

    public static Path uriToPath(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        try {
            if (uri.startsWith("file:")) {
                return Path.of(URI.create(uri)).toAbsolutePath().normalize();
            }
            return Path.of(uri).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    public static String pathToUri(Path path) {
        return path.toAbsolutePath().normalize().toUri().toString();
    }
}
