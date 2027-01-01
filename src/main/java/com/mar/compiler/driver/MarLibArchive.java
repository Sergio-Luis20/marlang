package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.semantic.model.ModuleId;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Reader, writer, and content-addressed cache extractor for precompiled Mar library
 * archives ({@code .marlib}).
 *
 * <p>A {@code .marlib} is a standard ZIP archive with four well-defined sections:
 * <ul>
 *   <li>{@code manifest.yml}: compiler-generated metadata ({@code format_version},
 *       {@code name}, {@code version}, {@code compiler_fingerprint}, {@code target_triple},
 *       {@code host_cpu}, {@code opt_level}, {@code obj_ext}, {@code links}, {@code resources},
 *       and the {@code modules} index with {@code qualified_name}, {@code source_path},
 *       {@code object_path}, {@code init_function}, and {@code source_hash});</li>
 *   <li>{@code sources/...}: Mar source files ({@code .mar}) enabling full semantic checking,
 *       generic template monomorphization, {@code @Inline} expansion, LSP hover/Go-To-Definition,
 *       and transparent fallback recompilation when target/compiler changes;</li>
 *   <li>{@code objects/...}: precompiled native object files ({@code .obj}/{@code .o}) ready
 *       for direct linking without invoking LLVM codegen or backend compilation;</li>
 *   <li>{@code resources/...} (optional): arbitrary bundled data files (SQL, configs, icons,
 *       assets) collected from the project's default {@code resources/} folder and any extra
 *       {@code resources:} directories declared in {@code pack.yml}.</li>
 * </ul>
 */
public final class MarLibArchive {

    public static final String EXTENSION = ".marlib";
    public static final String MANIFEST_ENTRY = "manifest.yml";
    public static final String SOURCES_PREFIX = "sources/";
    public static final String OBJECTS_PREFIX = "objects/";
    public static final String RESOURCES_PREFIX = "resources/";
    public static final int FORMAT_VERSION = 1;

    public record ModuleEntry(
            String qualifiedName,
            String sourcePath,
            String objectPath,
            String initFunction,
            String sourceHash
    ) {
    }

    public record ArchiveManifest(
            int formatVersion,
            String name,
            String version,
            String compilerFingerprint,
            String targetTriple,
            String hostCpu,
            String optLevel,
            String objExt,
            List<String> links,
            List<String> resources,
            List<ModuleEntry> modules
    ) {
        public Optional<ModuleEntry> findModule(String qualifiedName) {
            for (ModuleEntry m : modules) {
                if (m.qualifiedName().equals(qualifiedName)) {
                    return Optional.of(m);
                }
            }
            return Optional.empty();
        }
    }

    public record PrecompiledModule(
            String archiveHash,
            Path objectFile,
            String initFunction,
            String sourceHash
    ) {
    }

    public record LoadedLibrary(
            Path archivePath,
            String archiveHash,
            Path extractedRoot,
            Path sourcesRoot,
            Path objectsRoot,
            Path resourcesRoot,
            ArchiveManifest manifest,
            boolean tempExtracted
    ) {
        /**
         * Returns the extracted physical file for a bundled resource path (relative to
         * {@code resources/}), guarding against path traversal.
         */
        public Optional<Path> findResource(String relativePath) {
            if (relativePath == null || relativePath.isBlank() || resourcesRoot == null) {
                return Optional.empty();
            }
            String norm = normalizeZipPath(relativePath);
            if (norm.contains("..")) {
                return Optional.empty();
            }
            Path candidate = resourcesRoot.resolve(norm).normalize();
            if (!candidate.startsWith(resourcesRoot) || !Files.isRegularFile(candidate)) {
                return Optional.empty();
            }
            return Optional.of(candidate);
        }

        /**
         * Returns the precompiled native object for {@code moduleId} if this archive was built
         * with a matching compiler fingerprint, target triple, host CPU, and object extension.
         */
        public Optional<PrecompiledModule> findCompatibleObject(
                ModuleId moduleId,
                String expectedCompilerFp,
                String expectedTriple,
                String expectedHostCpu,
                String expectedObjExt
        ) {
            if (moduleId == null || manifest == null) {
                return Optional.empty();
            }
            if (!Objects.equals(manifest.compilerFingerprint(), expectedCompilerFp)
                    || !Objects.equals(manifest.targetTriple(), expectedTriple)
                    || !Objects.equals(manifest.hostCpu(), expectedHostCpu)
                    || !Objects.equals(manifest.objExt(), expectedObjExt)) {
                return Optional.empty();
            }
            Optional<ModuleEntry> entryOpt = manifest.findModule(moduleId.qualifiedName());
            if (entryOpt.isEmpty()) {
                return Optional.empty();
            }
            ModuleEntry entry = entryOpt.get();
            if (entry.objectPath() == null || entry.objectPath().isBlank()) {
                return Optional.empty();
            }
            String rel = entry.objectPath().startsWith(OBJECTS_PREFIX)
                    ? entry.objectPath().substring(OBJECTS_PREFIX.length())
                    : entry.objectPath();
            Path objFile = objectsRoot.resolve(rel).normalize();
            if (!objFile.startsWith(objectsRoot) || !Files.isRegularFile(objFile)) {
                return Optional.empty();
            }
            return Optional.of(new PrecompiledModule(archiveHash, objFile, entry.initFunction(), entry.sourceHash()));
        }
    }

    public record ModulePackInput(
            ModuleId moduleId,
            String relativeSourcePath,
            Path objectFile,
            String initFunction,
            String sourceHash
    ) {
    }

    private MarLibArchive() {
    }

    /** Writes a {@code .marlib} ZIP archive atomically with {@code manifest.yml}, {@code sources/}, {@code objects/}, and optional {@code resources/}. */
    public static Path write(
            Path outputFile,
            String name,
            String version,
            String compilerFingerprint,
            String targetTriple,
            String hostCpu,
            LlvmNativeBackend.OptLevel optLevel,
            String objExt,
            List<String> links,
            Map<String, Path> relativeSources,
            Map<String, Path> relativeResources,
            List<ModulePackInput> modules
    ) throws IOException {
        Path absOut = outputFile.toAbsolutePath().normalize();
        if (absOut.getParent() != null) {
            Files.createDirectories(absOut.getParent());
        }

        TreeMap<String, Path> sortedResources = new TreeMap<>();
        if (relativeResources != null) {
            for (var e : relativeResources.entrySet()) {
                String norm = normalizeZipPath(e.getKey());
                if (!norm.isEmpty()) {
                    sortedResources.put(norm, e.getValue());
                }
            }
        }

        List<ModuleEntry> manifestModules = new ArrayList<>(modules.size());
        for (ModulePackInput m : modules) {
            String objEntry = m.objectFile() != null
                    ? OBJECTS_PREFIX + sanitizeObjectFileName(m.moduleId().qualifiedName()) + objExt
                    : "";
            manifestModules.add(new ModuleEntry(
                    m.moduleId().qualifiedName(),
                    SOURCES_PREFIX + normalizeZipPath(m.relativeSourcePath()),
                    objEntry,
                    m.initFunction() != null ? m.initFunction() : "",
                    m.sourceHash() != null ? m.sourceHash() : ""
            ));
        }

        ArchiveManifest manifest = new ArchiveManifest(
                FORMAT_VERSION,
                name,
                version != null && !version.isBlank() ? version : "0.1.0",
                compilerFingerprint,
                targetTriple,
                hostCpu,
                optLevel.name(),
                objExt,
                List.copyOf(links != null ? links : List.of()),
                List.copyOf(sortedResources.keySet()),
                List.copyOf(manifestModules)
        );

        Path tmp = Files.createTempFile(absOut.getParent(), ".marlib-pack-", ".tmp");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp))) {
                // 1. manifest.yml
                writeZipEntry(zos, MANIFEST_ENTRY, serializeManifest(manifest).getBytes(StandardCharsets.UTF_8));

                // 2. sources/...
                TreeMap<String, Path> sortedSources = new TreeMap<>();
                for (var e : relativeSources.entrySet()) {
                    sortedSources.put(normalizeZipPath(e.getKey()), e.getValue());
                }
                for (var e : sortedSources.entrySet()) {
                    byte[] bytes = Files.readAllBytes(e.getValue());
                    writeZipEntry(zos, SOURCES_PREFIX + e.getKey(), bytes);
                }

                // 3. objects/...
                Map<String, Path> objectsByEntry = new TreeMap<>();
                for (int i = 0; i < modules.size(); i++) {
                    ModulePackInput m = modules.get(i);
                    ModuleEntry me = manifestModules.get(i);
                    if (m.objectFile() != null && !me.objectPath().isEmpty()) {
                        objectsByEntry.put(me.objectPath(), m.objectFile());
                    }
                }
                for (var e : objectsByEntry.entrySet()) {
                    byte[] bytes = Files.readAllBytes(e.getValue());
                    writeZipEntry(zos, e.getKey(), bytes);
                }

                // 4. resources/... (optional)
                for (var e : sortedResources.entrySet()) {
                    byte[] bytes = Files.readAllBytes(e.getValue());
                    writeZipEntry(zos, RESOURCES_PREFIX + e.getKey(), bytes);
                }
            }
            try {
                Files.move(tmp, absOut, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, absOut, StandardCopyOption.REPLACE_EXISTING);
            }
            return absOut;
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    /** Reads only {@code manifest.yml} from a {@code .marlib} archive without extracting it. */
    public static ArchiveManifest readManifest(Path archivePath) throws IOException {
        Path abs = archivePath.toAbsolutePath().normalize();
        try (ZipFile zip = new ZipFile(abs.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry entry = zip.getEntry(MANIFEST_ENTRY);
            if (entry == null) {
                throw new IOException("Invalid .marlib archive (missing '" + MANIFEST_ENTRY + "'): " + abs);
            }
            try (InputStream in = zip.getInputStream(entry)) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                return parseManifest(text, abs);
            }
        }
    }

    /**
     * Extracts {@code archivePath} into the content-addressed {@link BuildCache#marlibsDir()}
     * (idempotent across calls) or into a temporary directory if {@code cache == null}.
     */
    public static LoadedLibrary load(Path archivePath, BuildCache cache) throws IOException {
        Path abs = archivePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(abs)) {
            throw new IOException(".marlib archive not found: " + abs);
        }
        byte[] archiveBytes = Files.readAllBytes(abs);
        String archiveHash = BuildCache.sha256Bytes(archiveBytes);

        if (cache != null) {
            Path targetDir = cache.marlibsDir().resolve(archiveHash);
            Path marker = targetDir.resolve(".complete");
            if (Files.isRegularFile(marker) && Files.isRegularFile(targetDir.resolve(MANIFEST_ENTRY))) {
                ArchiveManifest manifest = parseManifest(
                        Files.readString(targetDir.resolve(MANIFEST_ENTRY), StandardCharsets.UTF_8), abs
                );
                return new LoadedLibrary(
                        abs,
                        archiveHash,
                        targetDir,
                        targetDir.resolve("sources"),
                        targetDir.resolve("objects"),
                        targetDir.resolve("resources"),
                        manifest,
                        false
                );
            }
            Path tmpDir = Files.createTempDirectory(cache.marlibsDir(), ".extract-" + archiveHash.substring(0, 12) + "-");
            try {
                ArchiveManifest manifest = extractZipSafe(abs, tmpDir);
                Files.writeString(tmpDir.resolve(".complete"), archiveHash, StandardCharsets.UTF_8);
                try {
                    Files.move(tmpDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException raceOrNonAtomic) {
                    if (!Files.isRegularFile(marker)) {
                        try {
                            Files.move(tmpDir, targetDir);
                        } catch (IOException lostRace) {
                            deleteQuietly(tmpDir);
                            if (!Files.isRegularFile(marker)) {
                                throw lostRace;
                            }
                        }
                    } else {
                        deleteQuietly(tmpDir);
                    }
                }
                return new LoadedLibrary(
                        abs,
                        archiveHash,
                        targetDir,
                        targetDir.resolve("sources"),
                        targetDir.resolve("objects"),
                        targetDir.resolve("resources"),
                        manifest,
                        false
                );
            } catch (IOException e) {
                deleteQuietly(tmpDir);
                throw e;
            }
        }

        Path tempDir = Files.createTempDirectory("mar-marlib-");
        try {
            ArchiveManifest manifest = extractZipSafe(abs, tempDir);
            return new LoadedLibrary(
                    abs,
                    archiveHash,
                    tempDir,
                    tempDir.resolve("sources"),
                    tempDir.resolve("objects"),
                    tempDir.resolve("resources"),
                    manifest,
                    true
            );
        } catch (IOException e) {
            deleteQuietly(tempDir);
            throw e;
        }
    }

    /** Computes the canonical filename for a cached precompiled {@code marstdlib.marlib}. */
    public static String precompiledStdlibFileName(String targetTriple, String compilerFingerprint) {
        String safeTriple = (targetTriple != null ? targetTriple : "host").replaceAll("[^a-zA-Z0-9._-]", "_");
        String shortFp = compilerFingerprint != null && compilerFingerprint.length() >= 12
                ? compilerFingerprint.substring(0, 12)
                : (compilerFingerprint != null ? compilerFingerprint : "dev");
        return "marstdlib-" + safeTriple + "-" + shortFp + EXTENSION;
    }

    private static ArchiveManifest extractZipSafe(Path archivePath, Path destDir) throws IOException {
        Path absDest = destDir.toAbsolutePath().normalize();
        Files.createDirectories(absDest.resolve("sources"));
        Files.createDirectories(absDest.resolve("objects"));
        Files.createDirectories(absDest.resolve("resources"));
        ArchiveManifest manifest = null;

        try (ZipFile zip = new ZipFile(archivePath.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName().replace('\\', '/');
                if (name.contains("..") || name.startsWith("/")) {
                    throw new IOException("Unsafe ZIP path traversal entry in " + archivePath + ": " + name);
                }
                Path target = absDest.resolve(name).normalize();
                if (!target.startsWith(absDest)) {
                    throw new IOException("ZIP entry escapes destination directory: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] bytes = in.readAllBytes();
                    Files.write(target, bytes);
                    if (MANIFEST_ENTRY.equals(name)) {
                        manifest = parseManifest(new String(bytes, StandardCharsets.UTF_8), archivePath);
                    }
                }
            }
        }
        if (manifest == null) {
            throw new IOException("Invalid .marlib archive (missing '" + MANIFEST_ENTRY + "'): " + archivePath);
        }
        return manifest;
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry ze = new ZipEntry(name);
        ze.setTime(0L);
        zos.putNextEntry(ze);
        zos.write(data);
        zos.closeEntry();
    }

    private static String sanitizeObjectFileName(String qualifiedName) {
        return qualifiedName.replace('/', '.').replace('\\', '.').replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String normalizeZipPath(String relPath) {
        String norm = relPath.replace('\\', '/');
        while (norm.startsWith("/")) {
            norm = norm.substring(1);
        }
        return norm;
    }

    static String serializeManifest(ArchiveManifest m) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("format_version: ").append(m.formatVersion()).append('\n');
        sb.append("name: ").append(PackManifest.quoteIfNeeded(m.name())).append('\n');
        sb.append("version: ").append(PackManifest.quoteIfNeeded(m.version())).append('\n');
        sb.append("compiler_fingerprint: ").append(PackManifest.quoteIfNeeded(m.compilerFingerprint())).append('\n');
        sb.append("target_triple: ").append(PackManifest.quoteIfNeeded(m.targetTriple())).append('\n');
        sb.append("host_cpu: ").append(PackManifest.quoteIfNeeded(m.hostCpu())).append('\n');
        sb.append("opt_level: ").append(PackManifest.quoteIfNeeded(m.optLevel())).append('\n');
        sb.append("obj_ext: ").append(PackManifest.quoteIfNeeded(m.objExt())).append('\n');
        if (m.links().isEmpty()) {
            sb.append("links: []\n");
        } else {
            sb.append("links:\n");
            for (String link : m.links()) {
                sb.append("  - ").append(PackManifest.quoteIfNeeded(link)).append('\n');
            }
        }
        if (m.resources().isEmpty()) {
            sb.append("resources: []\n");
        } else {
            sb.append("resources:\n");
            for (String res : m.resources()) {
                sb.append("  - ").append(PackManifest.quoteIfNeeded(res)).append('\n');
            }
        }
        if (m.modules().isEmpty()) {
            sb.append("modules: []\n");
        } else {
            sb.append("modules:\n");
            for (ModuleEntry mod : m.modules()) {
                sb.append("  - qualified_name: ").append(PackManifest.quoteIfNeeded(mod.qualifiedName())).append('\n');
                sb.append("    source_path: ").append(PackManifest.quoteIfNeeded(mod.sourcePath())).append('\n');
                sb.append("    object_path: ").append(PackManifest.quoteIfNeeded(mod.objectPath())).append('\n');
                sb.append("    init_function: ").append(PackManifest.quoteIfNeeded(mod.initFunction())).append('\n');
                sb.append("    source_hash: ").append(PackManifest.quoteIfNeeded(mod.sourceHash())).append('\n');
            }
        }
        return sb.toString();
    }

    static ArchiveManifest parseManifest(String text, Path archivePath) throws IOException {
        Map<String, String> top = new LinkedHashMap<>();
        List<String> links = new ArrayList<>();
        List<String> resources = new ArrayList<>();
        List<ModuleEntry> modules = new ArrayList<>();
        Map<String, String> curMod = null;

        String section = "";
        String[] lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        for (String raw : lines) {
            int indent = 0;
            while (indent < raw.length() && raw.charAt(indent) == ' ') {
                indent++;
            }
            String trimmed = PackManifest.stripYamlComment(raw.substring(indent)).trim();
            if (trimmed.isEmpty() || "---".equals(trimmed) || "...".equals(trimmed)) {
                continue;
            }
            if (indent == 0) {
                if (curMod != null) {
                    modules.add(buildModuleEntry(curMod));
                    curMod = null;
                }
                int colon = PackManifest.findMappingColon(trimmed);
                if (colon < 0) continue;
                String k = PackManifest.unquoteScalar(trimmed.substring(0, colon).trim());
                String v = trimmed.substring(colon + 1).trim();
                section = k;
                if ("links".equals(k)) {
                    if (v.startsWith("[")) {
                        links.addAll(PackManifest.parseFlowStringList(v, archivePath, 1));
                    }
                } else if ("resources".equals(k)) {
                    if (v.startsWith("[")) {
                        resources.addAll(PackManifest.parseFlowStringList(v, archivePath, 1));
                    }
                } else if (!"modules".equals(k)) {
                    top.put(k, PackManifest.unquoteScalar(v));
                }
            } else if ("links".equals(section) && trimmed.startsWith("-")) {
                String item = PackManifest.unquoteScalar(trimmed.substring(1).trim());
                if (!item.isEmpty()) links.add(item);
            } else if ("resources".equals(section) && trimmed.startsWith("-")) {
                String item = PackManifest.unquoteScalar(trimmed.substring(1).trim());
                if (!item.isEmpty()) resources.add(item);
            } else if ("modules".equals(section)) {
                if (trimmed.startsWith("-")) {
                    if (curMod != null) {
                        modules.add(buildModuleEntry(curMod));
                    }
                    curMod = new LinkedHashMap<>();
                    String rest = trimmed.substring(1).trim();
                    int colon = PackManifest.findMappingColon(rest);
                    if (colon >= 0) {
                        curMod.put(
                                PackManifest.unquoteScalar(rest.substring(0, colon).trim()),
                                PackManifest.unquoteScalar(rest.substring(colon + 1).trim())
                        );
                    }
                } else if (curMod != null) {
                    int colon = PackManifest.findMappingColon(trimmed);
                    if (colon >= 0) {
                        curMod.put(
                                PackManifest.unquoteScalar(trimmed.substring(0, colon).trim()),
                                PackManifest.unquoteScalar(trimmed.substring(colon + 1).trim())
                        );
                    }
                }
            }
        }
        if (curMod != null) {
            modules.add(buildModuleEntry(curMod));
        }

        int fmtVer = FORMAT_VERSION;
        if (top.containsKey("format_version") && !top.get("format_version").isEmpty()) {
            try {
                fmtVer = Integer.parseInt(top.get("format_version"));
            } catch (NumberFormatException ignored) {
            }
        }
        return new ArchiveManifest(
                fmtVer,
                top.getOrDefault("name", "unknown"),
                top.getOrDefault("version", "0.1.0"),
                top.getOrDefault("compiler_fingerprint", ""),
                top.getOrDefault("target_triple", ""),
                top.getOrDefault("host_cpu", ""),
                top.getOrDefault("opt_level", "O2"),
                top.getOrDefault("obj_ext", ".o"),
                List.copyOf(links),
                List.copyOf(resources),
                List.copyOf(modules)
        );
    }

    private static ModuleEntry buildModuleEntry(Map<String, String> m) {
        return new ModuleEntry(
                m.getOrDefault("qualified_name", ""),
                m.getOrDefault("source_path", ""),
                m.getOrDefault("object_path", ""),
                m.getOrDefault("init_function", ""),
                m.getOrDefault("source_hash", "")
        );
    }

    public static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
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
