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
 *   <li>{@code <compilationDir>/marstdlib};</li>
 *   <li>{@code <user.dir>/marstdlib} (process working directory via {@code System.getProperty("user.dir")});</li>
 *   <li>{@code <compilerJarDir>/marstdlib} (resolved from the running JVM {@link CodeSource}).</li>
 * </ol>
 */
public final class StdlibResolver {

    public static final String STDLIB_DIR_NAME = "marstdlib";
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
            return Optional.of(explicit);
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
            return Optional.of(envPath);
        }

        Set<Path> candidates = new LinkedHashSet<>();

        // 3. <compilationDir>/marstdlib
        if (compilationDir != null) {
            candidates.add(compilationDir.toAbsolutePath().normalize().resolve(STDLIB_DIR_NAME));
        }

        // 4. <user.dir>/marstdlib (direct property read so -Duser.dir=... overrides cleanly)
        String userDir = userDirSupplier.get();
        if (userDir != null && !userDir.isBlank()) {
            candidates.add(Paths.get(userDir).toAbsolutePath().normalize().resolve(STDLIB_DIR_NAME));
        }

        // 5. <compilerJarDir>/marstdlib
        jarDirSupplier.get().ifPresent(jarDir ->
                candidates.add(jarDir.toAbsolutePath().normalize().resolve(STDLIB_DIR_NAME))
        );

        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return Optional.of(candidate);
            }
        }

        return Optional.empty();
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
