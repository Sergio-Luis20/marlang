package com.mar.compiler.driver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class StdlibResolverTest {

    private static Path createStdlib(Path parent) throws IOException {
        Path dir = Files.createDirectories(parent.resolve("marstdlib/src/mar"));
        Files.writeString(dir.resolve(StdlibResolver.STDLIB_MARKER_FILE), "// core marker\n");
        return dir;
    }

    @Test
    @DisplayName("Strict precedence: --stdlib > MAR_STDLIB > compilationDir > user.dir > jarDir")
    void resolvesInStrictPrecedenceOrder(@TempDir Path tempDir) throws Exception {
        Path cliDir = Files.createDirectories(tempDir.resolve("cli_std"));
        Path envDir = Files.createDirectories(tempDir.resolve("env_std"));
        Path compRoot = Files.createDirectories(tempDir.resolve("comp"));
        Path compStd = createStdlib(compRoot);
        Path userDir = Files.createDirectories(tempDir.resolve("cwd"));
        Path cwdStd = createStdlib(userDir);
        Path jarDir = Files.createDirectories(tempDir.resolve("jar"));
        Path jarStd = createStdlib(jarDir);

        // 1. --stdlib wins over everything
        assertEquals(
                Optional.of(cliDir.toAbsolutePath().normalize()),
                StdlibResolver.resolve(cliDir, compRoot, _ -> envDir.toString(), userDir::toString, () -> Optional.of(jarDir))
        );

        // 2. MAR_STDLIB wins when --stdlib is null
        assertEquals(
                Optional.of(envDir.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, compRoot, _ -> envDir.toString(), userDir::toString, () -> Optional.of(jarDir))
        );

        // 3. <compilationDir>/marstdlib wins when --stdlib and MAR_STDLIB are unset
        assertEquals(
                Optional.of(compStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, compRoot, _ -> null, userDir::toString, () -> Optional.of(jarDir))
        );

        // 4. <user.dir>/marstdlib wins when compilationDir has no marstdlib
        Path emptyComp = Files.createDirectories(tempDir.resolve("empty_comp"));
        assertEquals(
                Optional.of(cwdStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, emptyComp, _ -> "", userDir::toString, () -> Optional.of(jarDir))
        );

        // 5. <jarDir>/marstdlib is used as final fallback
        Path emptyCwd = Files.createDirectories(tempDir.resolve("empty_cwd"));
        assertEquals(
                Optional.of(jarStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, emptyComp, _ -> "   ", emptyCwd::toString, () -> Optional.of(jarDir))
        );

        // 6. Empty when none exist
        Path emptyJar = Files.createDirectories(tempDir.resolve("empty_jar"));
        assertEquals(
                Optional.empty(),
                StdlibResolver.resolve(null, emptyComp, _ -> null, emptyCwd::toString, () -> Optional.of(emptyJar))
        );
    }

    @Test
    @DisplayName("Auto-discovery walks up ancestor directories from compilationDir, user.dir, and compilerJarDir")
    void walksUpAncestorsAndValidatesMarker(@TempDir Path tempDir) throws Exception {
        // Repo layout: repo/marstdlib/core.mar, repo/tests/stdlib/, repo/target/classes/
        Path repo = Files.createDirectories(tempDir.resolve("repo"));
        Path repoStd = createStdlib(repo);
        Path testsSubdir = Files.createDirectories(repo.resolve("tests/stdlib"));
        Path targetClasses = Files.createDirectories(repo.resolve("target/classes"));
        Path outside = Files.createDirectories(tempDir.resolve("unrelated/app"));

        // 1. Opening repo/tests/stdlib finds repo/marstdlib via compilationDir ancestor climb
        assertEquals(
                Optional.of(repoStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, testsSubdir, _ -> null, outside::toString, Optional::empty)
        );

        // 2. Running from repo/tests/stdlib with an external compilationDir finds repo/marstdlib via user.dir ancestor climb
        assertEquals(
                Optional.of(repoStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, outside, _ -> null, testsSubdir::toString, Optional::empty)
        );

        // 3. Running from an unrelated project finds repo/marstdlib via compilerJarDir (repo/target/classes -> repo/marstdlib)
        assertEquals(
                Optional.of(repoStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, outside, _ -> null, outside::toString, () -> Optional.of(targetClasses))
        );

        // 4. Installed layout: <install>/bin -> <install>/lib/marstdlib
        Path installRoot = Files.createDirectories(tempDir.resolve("install"));
        Path installBin = Files.createDirectories(installRoot.resolve("bin"));
        Path installLibStd = createStdlib(Files.createDirectories(installRoot.resolve("lib")));
        assertEquals(
                Optional.of(installLibStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, outside, _ -> null, outside::toString, () -> Optional.of(installBin))
        );

        // 5. Decoy empty 'marstdlib' directory without core.mar is ignored in favor of real ancestor stdlib
        Files.createDirectories(testsSubdir.resolve("marstdlib"));
        assertEquals(
                Optional.of(repoStd.toAbsolutePath().normalize()),
                StdlibResolver.resolve(null, testsSubdir, _ -> null, outside::toString, Optional::empty)
        );
    }

    @Test
    @DisplayName("Fail-fast when --stdlib points to a nonexistent path or regular file")
    void failsFastOnInvalidCliStdlib(@TempDir Path tempDir) throws Exception {
        Path missing = tempDir.resolve("does_not_exist");
        assertThrows(
                StdlibResolver.InvalidStdlibException.class,
                () -> StdlibResolver.resolve(missing, tempDir, _ -> null, tempDir::toString, Optional::empty)
        );

        Path regularFile = Files.writeString(tempDir.resolve("not_a_dir.txt"), "hello");
        assertThrows(
                StdlibResolver.InvalidStdlibException.class,
                () -> StdlibResolver.resolve(regularFile, tempDir, _ -> null, tempDir::toString, Optional::empty)
        );
    }

    @Test
    @DisplayName("Fail-fast when MAR_STDLIB is set to an invalid directory instead of falling back")
    void failsFastOnInvalidEnvStdlib(@TempDir Path tempDir) throws Exception {
        createStdlib(tempDir);
        Path missingEnv = tempDir.resolve("bad_env_stdlib");
        assertThrows(
                StdlibResolver.InvalidStdlibException.class,
                () -> StdlibResolver.resolve(null, tempDir, _ -> missingEnv.toString(), tempDir::toString, () -> Optional.of(tempDir))
        );
    }
}
