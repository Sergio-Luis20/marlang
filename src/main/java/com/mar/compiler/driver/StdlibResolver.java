package com.mar.compiler.driver;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves the {@code marstdlib} root directory in strict precedence order:
 * <ol>
 *   <li>Explicit CLI flag {@code --stdlib <dir>} (fail-fast if invalid);</li>
 *   <li>Environment variable {@code MAR_STDLIB} (fail-fast if set and invalid);</li>
 *   <li>{@code marstdlib} in {@code compilationDir} or any ancestor directory;</li>
 *   <li>{@code marstdlib} in {@code user.dir} (working directory) or any ancestor directory;</li>
 *   <li>{@code marstdlib} or {@code lib/marstdlib} in {@code compilerJarDir} or any ancestor directory
 *       (covering installed layouts such as {@code <install>/bin/} and dev builds such as {@code <repo>/target/}).</li>
 * </ol>
 *
 * <p>Auto-discovered directories (steps 3&ndash;5) must contain {@code core.mar} to avoid
 * matching unrelated folders coincidentally named {@code marstdlib}.
 */
public final class StdlibResolver {

    public static final String STDLIB_DIR_NAME = "marstdlib";
    public static final String STDLIB_MARKER_FILE = "core.mar";
    public static final String SRC_MAR_SUBDIR = "src/mar";
    public static final String ENV_VAR = "MAR_STDLIB";

    public static final class InvalidStdlibException extends IllegalArgumentException {
        public InvalidStdlibException(String message) {
            super(message);
        }
    }

    private StdlibResolver() {
    }

    public static Optional<Path> resolve(Path cliStdlib, Path compilationDir) {
        return resolve(
                cliStdlib,
                compilationDir,
                System::getenv,
                () -> System.getProperty("user.dir"),
                StdlibResolver::getCompilerJarDir
        );
    }

    static Optional<Path> resolve(
            Path cliStdlib,
            Path compilationDir,
            Function<String, String> envLookup,
            Supplier<String> userDirSupplier,
            Supplier<Optional<Path>> jarDirSupplier
    ) {
        // 1. --stdlib <dir> (fail-fast)
        if (cliStdlib != null) {
            Path explicit = cliStdlib.toAbsolutePath().normalize();
            if (!Files.isDirectory(explicit)) {
                throw new InvalidStdlibException(
                        "Invalid --stdlib path (not an existing directory): " + explicit
                );
            }
            return Optional.of(normalizeStdlibSourceRoot(explicit));
        }

        // 2. Environment variable MAR_STDLIB (fail-fast if set and non-blank)
        String envRaw = envLookup.apply(ENV_VAR);
        if (envRaw != null && !envRaw.isBlank()) {
            Path envPath = Paths.get(envRaw.trim()).toAbsolutePath().normalize();
            if (!Files.isDirectory(envPath)) {
                throw new InvalidStdlibException(
                        "Invalid " + ENV_VAR + " environment variable (not an existing directory): " + envPath
                );
            }
            return Optional.of(normalizeStdlibSourceRoot(envPath));
        }

        Set<Path> candidates = new LinkedHashSet<>();

        // 3. <compilationDir> and its ancestors
        if (compilationDir != null) {
            collectAncestorCandidates(compilationDir, false, candidates);
        }

        // 4. <user.dir> and its ancestors (direct property read so -Duser.dir=... overrides cleanly)
        String userDir = userDirSupplier.get();
        if (userDir != null && !userDir.isBlank()) {
            collectAncestorCandidates(Paths.get(userDir), false, candidates);
        }

        // 5. <compilerJarDir> and its ancestors (including <ancestor>/lib/marstdlib for installed layouts)
        jarDirSupplier.get().ifPresent(jarDir ->
                collectAncestorCandidates(jarDir, true, candidates)
        );

        for (Path candidate : candidates) {
            if (isValidStdlibDir(candidate)) {
                return Optional.of(normalizeStdlibSourceRoot(candidate));
            }
        }

        return Optional.empty();
    }

    private static void collectAncestorCandidates(Path startDir, boolean includeLibSubdir, Set<Path> out) {
        Path cur = startDir.toAbsolutePath().normalize();
        if (Files.isRegularFile(cur)) {
            cur = cur.getParent();
        }
        while (cur != null) {
            out.add(cur.resolve(STDLIB_DIR_NAME));
            if (includeLibSubdir) {
                out.add(cur.resolve("lib").resolve(STDLIB_DIR_NAME));
            }
            cur = cur.getParent();
        }
    }

    /** Normalizes a stdlib directory to {@code <dir>/src/mar} when that layout is present. */
    public static Path normalizeStdlibSourceRoot(Path candidate) {
        if (candidate == null) {
            return null;
        }
        Path abs = candidate.toAbsolutePath().normalize();
        Path nested = abs.resolve(SRC_MAR_SUBDIR).normalize();
        if (Files.isDirectory(nested) && Files.isRegularFile(nested.resolve(STDLIB_MARKER_FILE))) {
            return nested;
        }
        return abs;
    }

    static boolean isValidStdlibDir(Path candidate) {
        if (candidate == null || !Files.isDirectory(candidate)) {
            return false;
        }
        if (Files.isRegularFile(candidate.resolve(STDLIB_MARKER_FILE))) {
            return true;
        }
        Path nested = candidate.resolve(SRC_MAR_SUBDIR).normalize();
        return Files.isDirectory(nested) && Files.isRegularFile(nested.resolve(STDLIB_MARKER_FILE));
    }

    static Optional<Path> getCompilerJarDir() {
        try {
            CodeSource codeSource = StdlibResolver.class.getProtectionDomain().getCodeSource();
            if (codeSource == null) {
                return Optional.empty();
            }
            URL location = codeSource.getLocation();
            if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
                return Optional.empty();
            }
            Path path = Paths.get(location.toURI()).toRealPath();
            Path dir = Files.isRegularFile(path) ? path.getParent() : path;
            return Optional.ofNullable(dir);
        } catch (URISyntaxException | IOException | SecurityException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
