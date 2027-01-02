package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Content-addressed on-disk build cache for:
 * <ul>
 *   <li>{@code obj/}: compiled native object files keyed by (triple, hostCpu, optLevel, llvmIr);</li>
 *   <li>{@code exe/}: linked {@code run} executables keyed by ordered object keys + triple + linker;</li>
 *   <li>{@code ir/}: generated LLVM IR for non-entry modules keyed by transitive source hashes;</li>
 *   <li>{@code manifest/}: source-fingerprint manifests enabling zero-frontend hits on unchanged projects.</li>
 * </ul>
 *
 * <p>Cache root precedence:
 * <ol>
 *   <li>Explicit {@code cacheDir} configured in {@link MarProjectCompiler.BuildOptions};</li>
 *   <li>Environment variable {@code MAR_CACHE_DIR};</li>
 *   <li>{@code <user.home>/.mar/cache}.</li>
 * </ol>
 */
public final class BuildCache {

    public static final String ENV_CACHE_DIR = "MAR_CACHE_DIR";
    private static final String OBJECT_CACHE_SCHEMA = "mar-obj-v3";
    private static final String EXECUTABLE_CACHE_SCHEMA = "mar-exe-v3";
    private static final String IR_CACHE_SCHEMA = "mar-ir-v3";
    private static final String MANIFEST_CACHE_SCHEMA = "mar-manifest-v3";
    private static final int DEFAULT_MAX_CACHED_EXECUTABLES = 64;
    private static final int DEFAULT_MAX_CACHED_MANIFESTS = 128;

    private static volatile String cachedCompilerFingerprint;

    public record CachedIr(String llvmIr, String initFunctionName) {
    }

    public record ManifestHit(Path executable, int moduleCount) {
    }

    private final Path rootDir;
    private final Path objDir;
    private final Path exeDir;
    private final Path irDir;
    private final Path manifestDir;
    private final Path marlibsDir;
    private final Path stdlibDir;

    private BuildCache(Path rootDir) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.objDir = this.rootDir.resolve("obj");
        this.exeDir = this.rootDir.resolve("exe");
        this.irDir = this.rootDir.resolve("ir");
        this.manifestDir = this.rootDir.resolve("manifest");
        this.marlibsDir = this.rootDir.resolve("marlibs");
        this.stdlibDir = this.rootDir.resolve("stdlib");
    }

    public static Path resolveDefaultCacheRoot() {
        return resolveCacheRoot(null, System.getenv(ENV_CACHE_DIR), System.getProperty("user.home"));
    }

    public static Path resolveCacheRoot(Path explicitCacheDir, String envCacheDir, String userHome) {
        if (explicitCacheDir != null) {
            return explicitCacheDir.toAbsolutePath().normalize();
        }
        if (envCacheDir != null && !envCacheDir.isBlank()) {
            return Paths.get(envCacheDir.trim()).toAbsolutePath().normalize();
        }
        String home = (userHome != null && !userHome.isBlank()) ? userHome : ".";
        return Paths.get(home, ".mar", "cache").toAbsolutePath().normalize();
    }

    /**
     * Opens and prepares the cache directories, returning {@link Optional#empty()} if the
     * filesystem cannot be initialized (allowing transparent fallback to temp directories).
     */
    public static Optional<BuildCache> open(Path explicitCacheDir) {
        try {
            Path root = resolveCacheRoot(
                    explicitCacheDir,
                    System.getenv(ENV_CACHE_DIR),
                    System.getProperty("user.home")
            );
            BuildCache cache = new BuildCache(root);
            Files.createDirectories(cache.objDir);
            Files.createDirectories(cache.exeDir);
            Files.createDirectories(cache.irDir);
            Files.createDirectories(cache.manifestDir);
            Files.createDirectories(cache.marlibsDir);
            Files.createDirectories(cache.stdlibDir);
            return Optional.of(cache);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Returns a stable fingerprint of the currently running compiler binary (JAR size + mtime, or
     * classes directory + class mtime) so rebuilding the compiler automatically invalidates
     * IR and source-manifest caches.
     */
    public static String compilerFingerprint() {
        String existing = cachedCompilerFingerprint;
        if (existing != null) {
            return existing;
        }
        String computed = computeCompilerFingerprint();
        cachedCompilerFingerprint = computed;
        return computed;
    }

    private static String computeCompilerFingerprint() {
        try {
            CodeSource cs = BuildCache.class.getProtectionDomain().getCodeSource();
            URL loc = cs != null ? cs.getLocation() : null;
            if (loc != null) {
                URI uri = loc.toURI();
                Path p = Paths.get(uri).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) {
                    long size = Files.size(p);
                    long mtime = Files.getLastModifiedTime(p).toMillis();
                    return sha256Hex("jar|" + p + "|" + size + "|" + mtime).substring(0, 24);
                }
                if (Files.isDirectory(p)) {
                    return computeDirectoryFingerprint(p);
                }
            }
        } catch (Exception ignored) {
        }
        return "dev";
    }

    public static String computeDirectoryFingerprint(Path dir) throws IOException {
        Path normDir = dir.toAbsolutePath().normalize();
        MessageDigest md = newSha256();
        md.update(("dir|" + normDir + "\n").getBytes(StandardCharsets.UTF_8));
        List<Path> regularFiles;
        try (Stream<Path> walk = Files.walk(normDir)) {
            regularFiles = walk
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(f -> normDir.relativize(f).toString().replace('\\', '/')))
                    .toList();
        }
        for (Path f : regularFiles) {
            String rel = normDir.relativize(f).toString().replace('\\', '/');
            long size = Files.size(f);
            long mtime = Files.getLastModifiedTime(f).toMillis();
            md.update((rel + "|" + size + "|" + mtime + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return toHex(md.digest()).substring(0, 24);
    }

    public static String sha256Hex(String content) {
        return sha256Bytes(content.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Bytes(byte[] bytes) {
        MessageDigest md = newSha256();
        md.update(bytes);
        return toHex(md.digest());
    }

    public static String hashDirectoryMarListing(Path dir, Map<Path, String> overlays) {
        Path normDir = dir.toAbsolutePath().normalize();
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(normDir)) {
            try (Stream<Path> stream = Files.list(normDir)) {
                stream.filter(Files::isRegularFile)
                        .map(p -> p.getFileName().toString())
                        .filter(name -> name.endsWith(".mar"))
                        .forEach(names::add);
            } catch (IOException ignored) {
            }
        }
        if (overlays != null) {
            for (Path overlayPath : overlays.keySet()) {
                if (overlayPath.getParent() != null
                        && overlayPath.getParent().equals(normDir)
                        && overlayPath.getFileName().toString().endsWith(".mar")) {
                    names.add(overlayPath.getFileName().toString());
                }
            }
        }
        MessageDigest md = newSha256();
        updatePart(md, "dir-mar-v1");
        for (String name : names) {
            updatePart(md, name);
        }
        return toHex(md.digest());
    }

    public Path rootDir() {
        return rootDir;
    }

    public Path objDir() {
        return objDir;
    }

    public Path exeDir() {
        return exeDir;
    }

    public Path irDir() {
        return irDir;
    }

    public Path manifestDir() {
        return manifestDir;
    }

    public Path marlibsDir() {
        return marlibsDir;
    }

    public Path stdlibDir() {
        return stdlibDir;
    }

    public String computeObjectKey(
            String targetTriple,
            String hostCpu,
            LlvmNativeBackend.OptLevel optLevel,
            String llvmIr
    ) {
        MessageDigest md = newSha256();
        updatePart(md, OBJECT_CACHE_SCHEMA);
        updatePart(md, targetTriple != null ? targetTriple : "");
        updatePart(md, hostCpu != null ? hostCpu : "");
        updatePart(md, optLevel.name());
        updatePart(md, llvmIr);
        return toHex(md.digest());
    }

    public String computeExecutableKey(
            String targetTriple,
            String linkerLabel,
            List<String> orderedObjectKeys
    ) {
        return computeExecutableKey(targetTriple, linkerLabel, orderedObjectKeys, List.of());
    }

    public String computeExecutableKey(
            String targetTriple,
            String linkerLabel,
            List<String> orderedObjectKeys,
            List<String> extraLinks
    ) {
        MessageDigest md = newSha256();
        updatePart(md, EXECUTABLE_CACHE_SCHEMA);
        updatePart(md, targetTriple != null ? targetTriple : "");
        updatePart(md, linkerLabel != null ? linkerLabel : "");
        for (String key : orderedObjectKeys) {
            updatePart(md, key);
        }
        if (extraLinks != null && !extraLinks.isEmpty()) {
            updatePart(md, "links:" + extraLinks.size());
            for (String link : extraLinks) {
                updatePart(md, link != null ? link : "");
            }
        }
        return toHex(md.digest());
    }

    public String computeModuleIrKey(
            String compilerFingerprint,
            String targetTriple,
            String moduleQualifiedName,
            String rootSourceHash,
            List<Map.Entry<String, String>> orderedPartHashes,
            List<String> orderedDepTransitiveHashes
    ) {
        MessageDigest md = newSha256();
        updatePart(md, IR_CACHE_SCHEMA);
        updatePart(md, compilerFingerprint != null ? compilerFingerprint : "");
        updatePart(md, targetTriple != null ? targetTriple : "");
        updatePart(md, moduleQualifiedName != null ? moduleQualifiedName : "");
        updatePart(md, rootSourceHash != null ? rootSourceHash : "");
        updatePart(md, String.valueOf(orderedPartHashes.size()));
        for (Map.Entry<String, String> part : orderedPartHashes) {
            updatePart(md, part.getKey());
            updatePart(md, part.getValue());
        }
        updatePart(md, String.valueOf(orderedDepTransitiveHashes.size()));
        for (String depHash : orderedDepTransitiveHashes) {
            updatePart(md, depHash);
        }
        return toHex(md.digest());
    }

    public String computeManifestKey(
            Path entryFile,
            Path sourceRoot,
            Path stdlibRoot,
            String entryModuleName,
            String targetTriple,
            String hostCpu,
            LlvmNativeBackend.OptLevel optLevel,
            String linkerLabel,
            String compilerFingerprint
    ) {
        return computeManifestKey(
                entryFile, sourceRoot, stdlibRoot, entryModuleName,
                targetTriple, hostCpu, optLevel, linkerLabel, compilerFingerprint,
                List.of(), List.of()
        );
    }

    public String computeManifestKey(
            Path entryFile,
            Path sourceRoot,
            Path stdlibRoot,
            String entryModuleName,
            String targetTriple,
            String hostCpu,
            LlvmNativeBackend.OptLevel optLevel,
            String linkerLabel,
            String compilerFingerprint,
            List<String> libraryHashes,
            List<String> extraLinks
    ) {
        MessageDigest md = newSha256();
        updatePart(md, MANIFEST_CACHE_SCHEMA);
        updatePart(md, entryFile.toAbsolutePath().normalize().toString());
        updatePart(md, sourceRoot != null ? sourceRoot.toAbsolutePath().normalize().toString() : "");
        updatePart(md, stdlibRoot != null ? stdlibRoot.toAbsolutePath().normalize().toString() : "");
        updatePart(md, entryModuleName != null ? entryModuleName : "");
        updatePart(md, targetTriple != null ? targetTriple : "");
        updatePart(md, hostCpu != null ? hostCpu : "");
        updatePart(md, optLevel.name());
        updatePart(md, linkerLabel != null ? linkerLabel : "");
        updatePart(md, compilerFingerprint != null ? compilerFingerprint : "");
        if (libraryHashes != null && !libraryHashes.isEmpty()) {
            updatePart(md, "libs:" + libraryHashes.size());
            for (String h : libraryHashes) {
                updatePart(md, h != null ? h : "");
            }
        }
        if (extraLinks != null && !extraLinks.isEmpty()) {
            updatePart(md, "links:" + extraLinks.size());
            for (String link : extraLinks) {
                updatePart(md, link != null ? link : "");
            }
        }
        return toHex(md.digest());
    }

    public Path objectFilePath(String objectKey, String objExt) {
        return objDir.resolve(objectKey + objExt);
    }

    public Optional<Path> findCachedObject(String objectKey, String objExt) {
        Path candidate = objectFilePath(objectKey, objExt);
        if (isValidCachedFile(candidate)) {
            return Optional.of(candidate);
        }
        return Optional.empty();
    }

    public Path executableFilePath(String executableKey) {
        String shortKey = executableKey.length() > 32 ? executableKey.substring(0, 32) : executableKey;
        return ClangDriver.normalizeExecutablePath(exeDir.resolve("mar_" + shortKey));
    }

    public Optional<Path> findCachedExecutable(String executableKey) {
        Path candidate = executableFilePath(executableKey);
        if (isValidCachedFile(candidate)) {
            touchBestEffort(candidate);
            return Optional.of(candidate);
        }
        return Optional.empty();
    }

    public Path irFilePath(String irKey) {
        return irDir.resolve(irKey + ".mir");
    }

    public Optional<CachedIr> findCachedIr(String irKey) {
        Path candidate = irFilePath(irKey);
        if (!isValidCachedFile(candidate)) {
            return Optional.empty();
        }
        try {
            String raw = Files.readString(candidate, StandardCharsets.UTF_8);
            if (!raw.startsWith("INIT=")) {
                return Optional.empty();
            }
            int nl = raw.indexOf('\n');
            if (nl < 0) {
                return Optional.empty();
            }
            String initFn = raw.substring(5, nl).trim();
            String ir = raw.substring(nl + 1);
            if (ir.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new CachedIr(ir, initFn.isEmpty() ? null : initFn));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void storeCachedIrBestEffort(String irKey, String llvmIr, String initFunctionName) {
        if (irKey == null || llvmIr == null || llvmIr.isEmpty()) {
            return;
        }
        Path finalFile = irFilePath(irKey);
        Path tmpFile = null;
        try {
            tmpFile = createTempSibling(finalFile, ".tmp");
            String payload = "INIT=" + (initFunctionName != null ? initFunctionName : "") + "\n" + llvmIr;
            Files.writeString(tmpFile, payload, StandardCharsets.UTF_8);
            publishAtomic(tmpFile, finalFile);
        } catch (IOException ignored) {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored2) {
                }
            }
        }
    }

    public Path manifestFilePath(String manifestKey) {
        String shortKey = manifestKey.length() > 32 ? manifestKey.substring(0, 32) : manifestKey;
        return manifestDir.resolve(shortKey + ".manifest");
    }

    public Optional<ManifestHit> findValidManifestExecutable(
            String manifestKey,
            Map<Path, String> overlays,
            String expectedCompilerFingerprint
    ) {
        Path manifestFile = manifestFilePath(manifestKey);
        if (!isValidCachedFile(manifestFile)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(manifestFile, StandardCharsets.UTF_8);
            Path executable = null;
            String compiler = null;
            int moduleCount = 0;
            int verifiedFiles = 0;

            for (String line : lines) {
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("EXECUTABLE=")) {
                    executable = Paths.get(line.substring("EXECUTABLE=".length())).toAbsolutePath().normalize();
                } else if (line.startsWith("COMPILER=")) {
                    compiler = line.substring("COMPILER=".length());
                } else if (line.startsWith("MODULE_COUNT=")) {
                    moduleCount = Integer.parseInt(line.substring("MODULE_COUNT=".length()));
                } else if (line.startsWith("FILE\t")) {
                    int tab2 = line.indexOf('\t', 5);
                    if (tab2 < 0) {
                        return Optional.empty();
                    }
                    String expectedHash = line.substring(5, tab2);
                    Path p = Paths.get(line.substring(tab2 + 1)).toAbsolutePath().normalize();
                    String content = overlays != null ? overlays.get(p) : null;
                    String actualHash;
                    if (content != null) {
                        actualHash = sha256Hex(content);
                    } else {
                        if (!Files.isRegularFile(p)) {
                            return Optional.empty();
                        }
                        actualHash = sha256Bytes(Files.readAllBytes(p));
                    }
                    if (!expectedHash.equals(actualHash)) {
                        return Optional.empty();
                    }
                    verifiedFiles++;
                } else if (line.startsWith("ABSENT\t")) {
                    Path p = Paths.get(line.substring("ABSENT\t".length())).toAbsolutePath().normalize();
                    if ((overlays != null && overlays.containsKey(p)) || Files.isRegularFile(p)) {
                        return Optional.empty();
                    }
                } else if (line.startsWith("DIR\t")) {
                    int tab2 = line.indexOf('\t', 4);
                    if (tab2 < 0) {
                        return Optional.empty();
                    }
                    String expectedDirHash = line.substring(4, tab2);
                    Path dir = Paths.get(line.substring(tab2 + 1)).toAbsolutePath().normalize();
                    if (!expectedDirHash.equals(hashDirectoryMarListing(dir, overlays))) {
                        return Optional.empty();
                    }
                } else {
                    return Optional.empty();
                }
            }

            if (executable == null
                    || compiler == null
                    || !compiler.equals(expectedCompilerFingerprint)
                    || moduleCount <= 0
                    || verifiedFiles <= 0
                    || !isValidCachedFile(executable)) {
                return Optional.empty();
            }

            touchBestEffort(executable);
            touchBestEffort(manifestFile);
            return Optional.of(new ManifestHit(executable, moduleCount));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public void storeManifestBestEffort(
            String manifestKey,
            Path executable,
            int moduleCount,
            String compilerFingerprint,
            Map<Path, String> fileHashes,
            Set<Path> absentPrimaryPaths,
            Map<Path, String> wildcardDirHashes
    ) {
        if (manifestKey == null || executable == null || fileHashes == null || fileHashes.isEmpty()) {
            return;
        }
        String exeStr = executable.toAbsolutePath().normalize().toString();
        if (hasUnsafeManifestChar(exeStr)) {
            return;
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("EXECUTABLE=").append(exeStr).append('\n');
        sb.append("COMPILER=").append(compilerFingerprint != null ? compilerFingerprint : "").append('\n');
        sb.append("MODULE_COUNT=").append(moduleCount).append('\n');
        for (Map.Entry<Path, String> entry : fileHashes.entrySet()) {
            String pathStr = entry.getKey().toAbsolutePath().normalize().toString();
            if (hasUnsafeManifestChar(pathStr)) {
                return;
            }
            sb.append("FILE\t").append(entry.getValue()).append('\t').append(pathStr).append('\n');
        }
        if (absentPrimaryPaths != null) {
            for (Path p : absentPrimaryPaths) {
                String pathStr = p.toAbsolutePath().normalize().toString();
                if (hasUnsafeManifestChar(pathStr)) {
                    return;
                }
                sb.append("ABSENT\t").append(pathStr).append('\n');
            }
        }
        if (wildcardDirHashes != null) {
            for (Map.Entry<Path, String> entry : wildcardDirHashes.entrySet()) {
                String pathStr = entry.getKey().toAbsolutePath().normalize().toString();
                if (hasUnsafeManifestChar(pathStr)) {
                    return;
                }
                sb.append("DIR\t").append(entry.getValue()).append('\t').append(pathStr).append('\n');
            }
        }

        Path finalFile = manifestFilePath(manifestKey);
        Path tmpFile = null;
        try {
            tmpFile = createTempSibling(finalFile, ".tmp");
            Files.writeString(tmpFile, sb.toString(), StandardCharsets.UTF_8);
            publishAtomic(tmpFile, finalFile);
            pruneDirectoryBestEffort(manifestDir, DEFAULT_MAX_CACHED_MANIFESTS);
        } catch (IOException ignored) {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored2) {
                }
            }
        }
    }

    private static boolean hasUnsafeManifestChar(String s) {
        return s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\t') >= 0;
    }

    public Path createTempSibling(Path finalTarget, String suffix) throws IOException {
        Path parent = finalTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String unique = "." + finalTarget.getFileName()
                + "." + ProcessHandle.current().pid()
                + "." + Thread.currentThread().threadId()
                + "." + System.nanoTime()
                + suffix;
        return parent != null ? parent.resolve(unique) : Paths.get(unique);
    }

    /**
     * Atomically publishes {@code tempFile} to {@code finalTarget}. If another concurrent process
     * already published the identical content-addressed artifact (e.g. a running {@code .exe} on Windows),
     * the existing artifact is preserved and {@code tempFile} is cleaned up.
     */
    public Path publishAtomic(Path tempFile, Path finalTarget) throws IOException {
        try {
            Files.move(tempFile, finalTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return finalTarget;
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.move(tempFile, finalTarget, StandardCopyOption.REPLACE_EXISTING);
                return finalTarget;
            } catch (IOException moveErr) {
                if (isValidCachedFile(finalTarget)) {
                    Files.deleteIfExists(tempFile);
                    return finalTarget;
                }
                throw moveErr;
            }
        } catch (IOException e) {
            if (isValidCachedFile(finalTarget)) {
                Files.deleteIfExists(tempFile);
                return finalTarget;
            }
            throw e;
        }
    }


    /**
     * Deletes all cached artifacts under {@code cacheRoot} (and {@code cacheRoot} itself when empty)
     * in a best-effort, symlink-safe manner. If {@code cacheRoot} lives inside a {@code .mar} parent
     * directory that becomes empty after cleanup, that empty {@code .mar} directory is also removed
     * without touching any sibling user files.
     *
     * <p>Locked files (e.g., an executable currently running on Windows) are skipped silently.
     */

    /**
     * Deletes transient per-session cache subdirectories ({@code obj/}, {@code ir/}, {@code exe/},
     * {@code manifest/}, {@code libs/}) while preserving {@code stdlib/} (precompiled
     * {@code marstdlib.marlib} archives) so closing the LSP never forces stdlib recompilation.
     */
    public static void clearTransientCacheBestEffort(Path cacheRoot) {
        if (cacheRoot == null) {
            return;
        }
        Path norm = cacheRoot.toAbsolutePath().normalize();
        if (norm.getParent() == null || Files.isSymbolicLink(norm) || !Files.isDirectory(norm)) {
            return;
        }
        for (String sub : List.of("obj", "ir", "exe", "manifest", "marlibs")) {
            clearCacheDirectoryBestEffort(norm.resolve(sub));
        }
    }

    public static void clearCacheDirectoryBestEffort(Path cacheRoot) {
        if (cacheRoot == null) {
            return;
        }
        Path norm = cacheRoot.toAbsolutePath().normalize();
        // Safety guard: never wipe a filesystem root or the user's home directory itself
        if (norm.getParent() == null) {
            return;
        }
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            Path homePath = Paths.get(userHome).toAbsolutePath().normalize();
            if (norm.equals(homePath)) {
                return;
            }
        }
        if (Files.isSymbolicLink(norm) || !Files.isDirectory(norm)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(norm)) {
            List<Path> paths = walk
                    .sorted(Comparator.reverseOrder())
                    .toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort: skip files/directories currently locked by another process
                }
            }
        } catch (IOException ignored) {
        }

        // Remove parent ".mar" directory only if it is now completely empty
        Path parent = norm.getParent();
        if (parent != null && parent.getFileName() != null && ".mar".equals(parent.getFileName().toString())) {
            try {
                if (Files.isDirectory(parent) && !Files.isSymbolicLink(parent)) {
                    boolean empty;
                    try (Stream<Path> entries = Files.list(parent)) {
                        empty = entries.findAny().isEmpty();
                    }
                    if (empty) {
                        Files.deleteIfExists(parent);
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    public void pruneExecutablesBestEffort() {
        pruneDirectoryBestEffort(exeDir, DEFAULT_MAX_CACHED_EXECUTABLES);
    }

    public void pruneDirectoryBestEffort(Path dir, int maxEntries) {
        if (maxEntries <= 0 || dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(BuildCache::lastModifiedQuietly).reversed())
                    .toList();
            for (int i = maxEntries; i < files.size(); i++) {
                try {
                    Files.deleteIfExists(files.get(i));
                } catch (IOException ignored) {
                    // Best-effort: skip executables currently locked on Windows
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static boolean isValidCachedFile(Path path) {
        try {
            return Files.isRegularFile(path) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static void touchBestEffort(Path path) {
        try {
            Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
        }
    }

    private static FileTime lastModifiedQuietly(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return FileTime.fromMillis(0L);
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    private static void updatePart(MessageDigest md, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        int len = bytes.length;
        md.update((byte) (len >>> 24));
        md.update((byte) (len >>> 16));
        md.update((byte) (len >>> 8));
        md.update((byte) len);
        md.update(bytes);
    }

    private static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }
}
