package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.LlvmNativeBackend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

/**
 * Parser, validator, and path resolver for Mar project manifests ({@code pack.yml}).
 *
 * <p>Uses a strict, safe YAML 1.2 Core Schema subset in {@code snake_case}:
 * <pre>{@code
 * package:
 *   name: my-app
 *   version: 0.1.0
 *   kind: bin            # bin | marlib
 *   entry: src/main.mar  # required for bin; optional for marlib
 *   src: src
 *
 * build:
 *   opt: O2              # O0 | O1 | O2 | O3
 *   out_dir: build
 *   links: []
 *
 * resources:             # optional extra resource directories (default 'resources/' is auto-included if present)
 *   - assets
 *   - /absolute/shared_assets
 *
 * dependencies:
 *   - libs/*.marlib
 *   - /absolute/path/to/lib.marlib
 * }</pre>
 *
 * <p>Every configured path ({@code src}, {@code entry}, {@code out_dir}, {@code resources}, and
 * {@code dependencies}) accepts both absolute paths and paths relative to the directory containing
 * {@code pack.yml}. Dependency entries may point to a single {@code .marlib} file, a directory
 * (automatically loading all {@code *.marlib} files inside), or a glob pattern.
 */
public final class PackManifest {

    public static final String FILE_NAME = "pack.yml";
    public static final String DEFAULT_SRC_DIR = "src/mar";
    public static final String DEFAULT_RESOURCES_DIR = "src/resources";
    public static final String LEGACY_RESOURCES_DIR = "resources";
    public static final String DEFAULT_TEST_SRC_DIR = "src/test";
    public static final String DEFAULT_TEST_RESOURCES_DIR = "src/test_resources";

    public enum PackageKind {
        BIN("bin"),
        MARLIB("marlib");

        private final String yamlName;

        PackageKind(String yamlName) {
            this.yamlName = yamlName;
        }

        public String yamlName() {
            return yamlName;
        }

        public static PackageKind parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return BIN;
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            return switch (norm) {
                case "bin", "exe", "executable" -> BIN;
                case "marlib", "lib", "library" -> MARLIB;
                default -> throw new InvalidManifestException(
                        "Invalid package.kind '" + raw + "' (expected 'bin' or 'marlib')."
                );
            };
        }
    }

    public static final class InvalidManifestException extends RuntimeException {
        public InvalidManifestException(String message) {
            super(message);
        }

        public InvalidManifestException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final Path manifestFile;
    private final Path projectDir;
    private final String name;
    private final String version;
    private final PackageKind kind;
    private final String entry;
    private final String src;
    private final LlvmNativeBackend.OptLevel optLevel;
    private final String outDir;
    private final List<String> links;
    private final List<String> resources;
    private final List<String> dependencies;

    public PackManifest(
            Path manifestFile,
            String name,
            String version,
            PackageKind kind,
            String entry,
            String src,
            LlvmNativeBackend.OptLevel optLevel,
            String outDir,
            List<String> links,
            List<String> resources,
            List<String> dependencies
    ) {
        this.manifestFile = manifestFile.toAbsolutePath().normalize();
        this.projectDir = this.manifestFile.getParent();
        this.name = Objects.requireNonNull(name, "package.name cannot be null");
        this.version = version != null && !version.isBlank() ? version : "0.1.0";
        this.kind = kind != null ? kind : PackageKind.BIN;
        this.entry = entry;
        if (src != null && !src.isBlank()) {
            this.src = src;
        } else {
            Path candidate = this.projectDir.resolve(DEFAULT_SRC_DIR).normalize();
            this.src = Files.isDirectory(candidate) ? DEFAULT_SRC_DIR : "src";
        }
        this.optLevel = optLevel != null ? optLevel : LlvmNativeBackend.OptLevel.O2;
        this.outDir = outDir != null && !outDir.isBlank() ? outDir : "build";
        this.links = List.copyOf(links != null ? links : List.of());
        this.resources = List.copyOf(resources != null ? resources : List.of());
        this.dependencies = List.copyOf(dependencies != null ? dependencies : List.of());
    }

    public Path manifestFile() { return manifestFile; }
    public Path projectDir() { return projectDir; }
    public String name() { return name; }
    public String version() { return version; }
    public PackageKind kind() { return kind; }
    public String entry() { return entry; }
    public String src() { return src; }
    public LlvmNativeBackend.OptLevel optLevel() { return optLevel; }
    public String outDir() { return outDir; }
    public List<String> links() { return links; }
    public List<String> resources() { return resources; }
    public List<String> dependencies() { return dependencies; }

    /** Resolves a configured path relative to {@link #projectDir()}, preserving absolute paths. */
    public Path resolvePath(String rawPath) {
        return resolvePathFrom(projectDir, rawPath);
    }

    public static Path resolvePathFrom(Path baseDir, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return baseDir.toAbsolutePath().normalize();
        }
        Path p = Paths.get(rawPath.trim());
        if (p.isAbsolute()) {
            return p.normalize();
        }
        return baseDir.toAbsolutePath().normalize().resolve(p).normalize();
    }

    public Path resolveSourceRoot() {
        return resolvePath(src);
    }

    public Path resolveOutDir() {
        return resolvePath(outDir);
    }

    /**
     * Resolves all active resource directories for this project:
     * <ol>
     *   <li>The default {@code resources/} folder under {@link #projectDir()}, if it exists;</li>
     *   <li>Every extra directory declared in {@code resources:} (or {@code build.resources:}),
     *       resolving both relative and absolute paths (fail-fast if a declared directory does not exist).</li>
     * </ol>
     */
    public List<Path> resolveResourceDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        Path defaultDir = projectDir.resolve(DEFAULT_RESOURCES_DIR).normalize();
        if (Files.isDirectory(defaultDir)) {
            dirs.add(defaultDir);
        }
        Path legacyDir = projectDir.resolve(LEGACY_RESOURCES_DIR).normalize();
        if (Files.isDirectory(legacyDir)) {
            dirs.add(legacyDir);
        }
        for (String raw : resources) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Path resolved = resolvePath(raw);
            if (!Files.isDirectory(resolved)) {
                throw new InvalidManifestException(
                        "Resource directory not found: " + resolved + " (from '" + raw + "')"
                );
            }
            dirs.add(resolved);
        }
        return new ArrayList<>(dirs);
    }

    /**
     * Collects all files under {@code resourceDirs} keyed by normalized relative path.
     * Later directories override earlier ones if identical relative paths exist.
     */
    public static Map<String, Path> collectResourceFiles(List<Path> resourceDirs) throws IOException {
        Map<String, Path> collected = new TreeMap<>();
        if (resourceDirs == null || resourceDirs.isEmpty()) {
            return collected;
        }
        for (Path dir : resourceDirs) {
            if (dir == null) continue;
            Path absDir = dir.toAbsolutePath().normalize();
            if (!Files.isDirectory(absDir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(absDir)) {
                walk.filter(Files::isRegularFile)
                        .sorted()
                        .forEach(p -> {
                            String rel = absDir.relativize(p).toString().replace('\\', '/');
                            collected.put(rel, p.toAbsolutePath().normalize());
                        });
            }
        }
        return collected;
    }

    public Optional<Path> resolveEntryFile() {
        if (entry != null && !entry.isBlank()) {
            return Optional.of(resolvePath(entry));
        }
        if (kind == PackageKind.BIN) {
            Path defaultMain = resolveSourceRoot().resolve("main.mar").normalize();
            if (!Files.isRegularFile(defaultMain)) {
                Path srcMain = projectDir.resolve("src/main.mar").normalize();
                if (Files.isRegularFile(srcMain)) {
                    defaultMain = srcMain;
                }
            }
            if (Files.isRegularFile(defaultMain)) {
                return Optional.of(defaultMain);
            }
        }
        return Optional.empty();
    }

    public Path resolveDefaultOutputArtifact() {
        Path dir = resolveOutDir();
        if (kind == PackageKind.MARLIB) {
            String baseName = name.endsWith(MarLibArchive.EXTENSION)
                    ? name
                    : name + MarLibArchive.EXTENSION;
            return dir.resolve(baseName).normalize();
        }
        return dir.resolve(name).normalize();
    }

    /**
     * Expands all entries in {@link #dependencies()} into a deterministic, de-duplicated
     * list of concrete {@code .marlib} archive paths.
     */
    public List<Path> resolveDependencyArchives() {
        return expandLibrarySpecs(projectDir, dependencies);
    }

    /**
     * Expands CLI {@code --lib} or {@code pack.yml} dependency specs (each may be a single
     * {@code .marlib} file, a directory containing {@code .marlib} files, or a glob pattern
     * such as {@code libs/*.marlib} or {@code /opt/mar/libs/**\/*.marlib}) into concrete files.
     */
    public static List<Path> expandLibrarySpecs(Path baseDir, List<String> specs) {
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }
        Path absBase = baseDir.toAbsolutePath().normalize();
        Set<Path> resolved = new LinkedHashSet<>();
        for (String rawSpec : specs) {
            if (rawSpec == null || rawSpec.isBlank()) {
                continue;
            }
            expandSingleLibrarySpec(absBase, rawSpec.trim(), resolved);
        }
        return new ArrayList<>(resolved);
    }

    private static void expandSingleLibrarySpec(Path baseDir, String rawSpec, Set<Path> out) {
        if (containsGlobMeta(rawSpec)) {
            expandGlobSpec(baseDir, rawSpec, out);
            return;
        }
        Path target = resolvePathFrom(baseDir, rawSpec);
        if (Files.isDirectory(target)) {
            try (Stream<Path> s = Files.list(target)) {
                s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(MarLibArchive.EXTENSION))
                        .map(p -> p.toAbsolutePath().normalize())
                        .sorted()
                        .forEach(out::add);
            } catch (IOException e) {
                throw new InvalidManifestException("Failed to scan dependency directory '" + target + "': " + e.getMessage(), e);
            }
            return;
        }
        if (!Files.isRegularFile(target)) {
            throw new InvalidManifestException("Dependency archive not found: " + target + " (from '" + rawSpec + "')");
        }
        out.add(target);
    }

    private static boolean containsGlobMeta(String s) {
        return s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0 || s.indexOf('{') >= 0;
    }

    private static void expandGlobSpec(Path baseDir, String rawSpec, Set<Path> out) {
        String unix = rawSpec.replace('\\', '/');
        int firstMeta = -1;
        for (int i = 0; i < unix.length(); i++) {
            char c = unix.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '{') {
                firstMeta = i;
                break;
            }
        }
        int slashBeforeMeta = unix.lastIndexOf('/', firstMeta);
        String prefix = slashBeforeMeta >= 0 ? unix.substring(0, slashBeforeMeta) : "";
        String patternPart = slashBeforeMeta >= 0 ? unix.substring(slashBeforeMeta + 1) : unix;

        Path searchRoot;
        if (prefix.isEmpty()) {
            if (unix.startsWith("/")) {
                searchRoot = Paths.get("/").toAbsolutePath().normalize();
            } else {
                searchRoot = baseDir;
            }
        } else if (prefix.length() == 2 && prefix.charAt(1) == ':') {
            searchRoot = Paths.get(prefix + "/").toAbsolutePath().normalize();
        } else {
            searchRoot = resolvePathFrom(baseDir, prefix);
        }

        if (!Files.isDirectory(searchRoot)) {
            return;
        }

        boolean recursive = patternPart.contains("**");
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + patternPart);
        int maxDepth = recursive ? Integer.MAX_VALUE : 1 + countChar(patternPart, '/');

        List<Path> matched = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(searchRoot, maxDepth)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                Path rel = searchRoot.relativize(p);
                if (matcher.matches(rel)) {
                    matched.add(p.toAbsolutePath().normalize());
                }
            });
        } catch (IOException e) {
            throw new InvalidManifestException("Failed to expand dependency glob '" + rawSpec + "': " + e.getMessage(), e);
        }
        Collections.sort(matched);
        out.addAll(matched);
    }

    private static int countChar(String s, char ch) {
        int c = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == ch) c++;
        }
        return c;
    }

    /** Searches {@code startPath} (or its parent if a file) and ancestor directories for {@code pack.yml}. */
    public static Optional<Path> findInDirectoryOrAncestors(Path startPath) {
        if (startPath == null) {
            return Optional.empty();
        }
        Path cur = startPath.toAbsolutePath().normalize();
        if (Files.isRegularFile(cur)) {
            cur = cur.getParent();
        }
        while (cur != null) {
            Path candidate = cur.resolve(FILE_NAME);
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
            cur = cur.getParent();
        }
        return Optional.empty();
    }

    /** Loads and validates a {@code pack.yml} file. */
    public static PackManifest load(Path manifestFile) {
        Path abs = manifestFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(abs)) {
            throw new InvalidManifestException("Project manifest not found: " + abs);
        }
        String content;
        try {
            content = Files.readString(abs, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new InvalidManifestException("Failed to read " + abs + ": " + e.getMessage(), e);
        }
        return parse(abs, content);
    }

    static PackManifest parse(Path manifestFile, String content) {
        Map<String, String> pkg = new LinkedHashMap<>();
        Map<String, String> build = new LinkedHashMap<>();
        List<String> links = new ArrayList<>();
        List<String> resources = new ArrayList<>();
        List<String> dependencies = new ArrayList<>();

        String section = "";
        String subList = "";
        int lineNo = 0;
        String[] lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);

        for (String rawLine : lines) {
            lineNo++;
            if (lineNo == 1 && !rawLine.isEmpty() && rawLine.charAt(0) == '\uFEFF') {
                rawLine = rawLine.substring(1);
            }
            int indent = 0;
            while (indent < rawLine.length()) {
                char ch = rawLine.charAt(indent);
                if (ch == ' ') {
                    indent++;
                } else if (ch == '\t') {
                    throw new InvalidManifestException(
                            manifestFile.getFileName() + ":" + lineNo + ": Tab indentation is not allowed in pack.yml."
                    );
                } else {
                    break;
                }
            }
            String trimmed = stripYamlComment(rawLine.substring(indent)).trim();
            if (trimmed.isEmpty() || "---".equals(trimmed) || "...".equals(trimmed)) {
                continue;
            }
            if (trimmed.startsWith("&") || trimmed.startsWith("*") || trimmed.startsWith("!")) {
                throw new InvalidManifestException(
                        manifestFile.getFileName() + ":" + lineNo + ": Anchors, aliases, and custom tags are not allowed in pack.yml."
                );
            }

            if (indent == 0) {
                subList = "";
                if (trimmed.startsWith("- ") || "-".equals(trimmed)) {
                    throw new InvalidManifestException(
                            manifestFile.getFileName() + ":" + lineNo + ": Unexpected top-level sequence item."
                    );
                }
                int colon = findMappingColon(trimmed);
                if (colon < 0) {
                    throw new InvalidManifestException(
                            manifestFile.getFileName() + ":" + lineNo + ": Expected 'key: value' mapping entry."
                    );
                }
                String key = unquoteScalar(trimmed.substring(0, colon).trim());
                String val = trimmed.substring(colon + 1).trim();
                section = key;
                if ("dependencies".equals(section) && !val.isEmpty()) {
                    if (val.startsWith("[")) {
                        dependencies.addAll(parseFlowStringList(val, manifestFile, lineNo));
                    } else if (!"null".equals(val) && !"~".equals(val)) {
                        dependencies.add(unquoteScalar(val));
                    }
                } else if ("resources".equals(section) && !val.isEmpty()) {
                    if (val.startsWith("[")) {
                        resources.addAll(parseFlowStringList(val, manifestFile, lineNo));
                    } else if (!"null".equals(val) && !"~".equals(val)) {
                        resources.add(unquoteScalar(val));
                    }
                }
                continue;
            }

            // Indented inside top-level 'dependencies'
            if ("dependencies".equals(section)) {
                if (trimmed.startsWith("-")) {
                    String item = trimmed.substring(1).trim();
                    if (item.isEmpty()) continue;
                    int colon = findMappingColon(item);
                    if (colon >= 0) {
                        String k = unquoteScalar(item.substring(0, colon).trim());
                        String v = unquoteScalar(item.substring(colon + 1).trim());
                        if ("path".equals(k) && !v.isEmpty()) {
                            dependencies.add(v);
                        }
                    } else {
                        dependencies.add(unquoteScalar(item));
                    }
                } else {
                    int colon = findMappingColon(trimmed);
                    if (colon >= 0) {
                        String k = unquoteScalar(trimmed.substring(0, colon).trim());
                        String v = unquoteScalar(trimmed.substring(colon + 1).trim());
                        if ("path".equals(k) && !v.isEmpty()) {
                            dependencies.add(v);
                        }
                    }
                }
                continue;
            }

            // Indented inside top-level 'resources'
            if ("resources".equals(section)) {
                if (trimmed.startsWith("-")) {
                    String item = unquoteScalar(trimmed.substring(1).trim());
                    if (!item.isEmpty()) {
                        resources.add(item);
                    }
                }
                continue;
            }

            if ("build".equals(section) && "links".equals(subList) && trimmed.startsWith("-")) {
                String item = unquoteScalar(trimmed.substring(1).trim());
                if (!item.isEmpty()) {
                    links.add(item);
                }
                continue;
            }

            if ("build".equals(section) && "resources".equals(subList) && trimmed.startsWith("-")) {
                String item = unquoteScalar(trimmed.substring(1).trim());
                if (!item.isEmpty()) {
                    resources.add(item);
                }
                continue;
            }

            subList = "";
            int colon = findMappingColon(trimmed);
            if (colon < 0) {
                throw new InvalidManifestException(
                        manifestFile.getFileName() + ":" + lineNo + ": Expected 'key: value' inside '" + section + "'."
                );
            }
            String key = unquoteScalar(trimmed.substring(0, colon).trim());
            String val = trimmed.substring(colon + 1).trim();

            if ("package".equals(section)) {
                pkg.put(key, unquoteScalar(val));
            } else if ("build".equals(section)) {
                if ("links".equals(key)) {
                    if (val.isEmpty()) {
                        subList = "links";
                    } else if (val.startsWith("[")) {
                        links.addAll(parseFlowStringList(val, manifestFile, lineNo));
                    } else if (!"null".equals(val) && !"~".equals(val)) {
                        links.add(unquoteScalar(val));
                    }
                } else if ("resources".equals(key)) {
                    if (val.isEmpty()) {
                        subList = "resources";
                    } else if (val.startsWith("[")) {
                        resources.addAll(parseFlowStringList(val, manifestFile, lineNo));
                    } else if (!"null".equals(val) && !"~".equals(val)) {
                        resources.add(unquoteScalar(val));
                    }
                } else {
                    build.put(key, unquoteScalar(val));
                }
            }
        }

        String name = pkg.get("name");
        if (name == null || name.isBlank()) {
            throw new InvalidManifestException(manifestFile.getFileName() + ": Missing required 'package.name'.");
        }
        String version = pkg.getOrDefault("version", "0.1.0");
        PackageKind kind = PackageKind.parse(pkg.get("kind"));
        String entry = pkg.get("entry");
        String src = pkg.getOrDefault("src", "src");

        String rawOpt = build.get("opt");
        LlvmNativeBackend.OptLevel optLevel = LlvmNativeBackend.OptLevel.O2;
        if (rawOpt != null && !rawOpt.isBlank()) {
            optLevel = LlvmNativeBackend.OptLevel.parse(rawOpt).orElseThrow(() ->
                    new InvalidManifestException("Invalid build.opt '" + rawOpt + "' (expected O0, O1, O2, or O3).")
            );
        }
        String outDir = build.getOrDefault("out_dir", "build");

        return new PackManifest(
                manifestFile, name, version, kind, entry, src, optLevel, outDir, links, resources, dependencies
        );
    }

    /** Scaffolds a new {@code pack.yml} project directory ({@code mar init}). */
    public static PackManifest writeDefault(Path projectDir, String projectName, PackageKind kind) throws IOException {
        Path absDir = projectDir.toAbsolutePath().normalize();
        Files.createDirectories(absDir);
        Path srcDir = absDir.resolve(DEFAULT_SRC_DIR);
        Files.createDirectories(srcDir);

        String effectiveName = (projectName != null && !projectName.isBlank())
                ? projectName.trim()
                : (absDir.getFileName() != null ? absDir.getFileName().toString() : "mar-project");
        String safeModuleName = effectiveName.replaceAll("[^a-zA-Z0-9_]", "_");
        if (safeModuleName.isEmpty() || Character.isDigit(safeModuleName.charAt(0))) {
            safeModuleName = "lib_" + safeModuleName;
        }

        StringBuilder yaml = new StringBuilder();
        yaml.append("package:\n");
        yaml.append("  name: ").append(quoteIfNeeded(effectiveName)).append('\n');
        yaml.append("  version: \"0.1.0\"\n");
        yaml.append("  kind: ").append(kind.yamlName()).append('\n');
        if (kind == PackageKind.BIN) {
            yaml.append("  entry: src/mar/main.mar\n");
        }
        yaml.append("  src: ").append(DEFAULT_SRC_DIR).append("\n\n");
        yaml.append("build:\n");
        yaml.append("  opt: O2\n");
        yaml.append("  out_dir: build\n");
        yaml.append("  links: []\n\n");
        yaml.append("resources: []\n\n");
        yaml.append("dependencies: []\n");

        Path manifestPath = absDir.resolve(FILE_NAME);
        Files.writeString(manifestPath, yaml.toString(), StandardCharsets.UTF_8);

        if (kind == PackageKind.BIN) {
            Path mainFile = srcDir.resolve("main.mar");
            if (!Files.exists(mainFile)) {
                Files.writeString(mainFile, """
                        import mario;

                        int main() {
                          stdout.println("Hello from Mar!");
                          return 0;
                        }
                        """, StandardCharsets.UTF_8);
            }
        } else {
            Path libFile = srcDir.resolve(safeModuleName + ".mar");
            if (!Files.exists(libFile)) {
                Files.writeString(libFile, """
                        /**module
                         * Starter library module.
                         */

                        public string greeting(string target) {
                          return "Hello, \\{target}!";
                        }
                        """, StandardCharsets.UTF_8);
            }
        }

        return load(manifestPath);
    }

    static String stripYamlComment(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inDouble) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inDouble = false;
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '"') inDouble = true;
            else if (c == '\'') inSingle = true;
            else if (c == '#' && (i == 0 || s.charAt(i - 1) == ' ' || s.charAt(i - 1) == '\t')) {
                return s.substring(0, i);
            }
        }
        return s;
    }

    static int findMappingColon(String s) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean esc = false;
        int bracket = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inDouble) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inDouble = false;
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') i++;
                    else inSingle = false;
                }
                continue;
            }
            if (c == '"') inDouble = true;
            else if (c == '\'') inSingle = true;
            else if (c == '[') bracket++;
            else if (c == ']' && bracket > 0) bracket--;
            else if (bracket == 0 && c == ':' && (i + 1 == s.length() || s.charAt(i + 1) == ' ' || s.charAt(i + 1) == '\t')) {
                return i;
            }
        }
        return -1;
    }

    static String unquoteScalar(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            String inner = t.substring(1, t.length() - 1);
            StringBuilder sb = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char n = inner.charAt(++i);
                    switch (n) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> sb.append(n);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        if (t.length() >= 2 && t.startsWith("'") && t.endsWith("'")) {
            return t.substring(1, t.length() - 1).replace("''", "'");
        }
        if ("~".equals(t) || "null".equals(t) || "Null".equals(t) || "NULL".equals(t)) {
            return "";
        }
        return t;
    }

    static List<String> parseFlowStringList(String raw, Path file, int lineNo) {
        String t = raw.trim();
        if (!t.startsWith("[") || !t.endsWith("]")) {
            throw new InvalidManifestException(file.getFileName() + ":" + lineNo + ": Unterminated flow list.");
        }
        String inner = t.substring(1, t.length() - 1).trim();
        if (inner.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean esc = false;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (inDouble) {
                cur.append(c);
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inDouble = false;
                continue;
            }
            if (inSingle) {
                cur.append(c);
                if (c == '\'') {
                    if (i + 1 < inner.length() && inner.charAt(i + 1) == '\'') {
                        cur.append('\'');
                        i++;
                    } else {
                        inSingle = false;
                    }
                }
                continue;
            }
            if (c == '"') {
                inDouble = true;
                cur.append(c);
            } else if (c == '\'') {
                inSingle = true;
                cur.append(c);
            } else if (c == ',') {
                String tok = unquoteScalar(cur.toString());
                if (!tok.isEmpty()) out.add(tok);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String tail = unquoteScalar(cur.toString());
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    static String quoteIfNeeded(String s) {
        if (s == null || s.isEmpty()) return "\"\"";
        boolean needs = s.contains(":") || s.contains("#") || s.contains(" ") || s.contains("*")
                || s.contains("\"") || s.contains("'") || s.startsWith("-") || s.startsWith("[") || s.startsWith("{");
        if (!needs) return s;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
