package com.mar.compiler.driver;

import com.mar.compiler.Main;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class BuildCacheAndFastBuildTest {

    private final ClangDriver clang = new ClangDriver();
    private final MarProjectCompiler compiler = new MarProjectCompiler();

    private static Path writeFile(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private record CliOutput(int exitCode, String stdout, String stderr) {
    }

    private static synchronized CliOutput invokeCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            int code = Main.run(args);
            return new CliOutput(
                    code,
                    outBuf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"),
                    errBuf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n")
            );
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    @Test
    @DisplayName("BuildOptions defaults: run defaults to -O0 (overrideable), build defaults to -O2")
    void buildOptionsDefaultsAndOverrides() {
        MarProjectCompiler.BuildOptions runDefault = MarProjectCompiler.BuildOptions.forRun();
        assertEquals(LlvmNativeBackend.OptLevel.O0, runDefault.optLevel());
        assertTrue(runDefault.useCache());
        assertTrue(runDefault.allowCachedExecutable());
        assertFalse(runDefault.verifyIr());
        assertTrue(runDefault.parallelCodegen());
        assertTrue(runDefault.useFastLinker());

        MarProjectCompiler.BuildOptions runNullOpt = MarProjectCompiler.BuildOptions.forRun(null);
        assertEquals(LlvmNativeBackend.OptLevel.O0, runNullOpt.optLevel());

        MarProjectCompiler.BuildOptions runO2 = MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O2);
        assertEquals(LlvmNativeBackend.OptLevel.O2, runO2.optLevel());

        MarProjectCompiler.BuildOptions buildDefault = MarProjectCompiler.BuildOptions.forBuild();
        assertEquals(LlvmNativeBackend.OptLevel.O2, buildDefault.optLevel());
        assertFalse(buildDefault.allowCachedExecutable());

        assertEquals(Optional.of(LlvmNativeBackend.OptLevel.O0), LlvmNativeBackend.OptLevel.parse("-O0"));
        assertEquals(Optional.of(LlvmNativeBackend.OptLevel.O1), LlvmNativeBackend.OptLevel.parse("O1"));
        assertEquals(Optional.of(LlvmNativeBackend.OptLevel.O2), LlvmNativeBackend.OptLevel.parse("2"));
        assertEquals(Optional.of(LlvmNativeBackend.OptLevel.O3), LlvmNativeBackend.OptLevel.parse(" -o3 "));
        assertEquals(Optional.empty(), LlvmNativeBackend.OptLevel.parse("-O9"));
    }

    @Test
    @DisplayName("BuildCache hashes distinguish optLevel, triple, CPU, and IR content and publish atomically")
    void buildCacheHashingAndAtomicPublish(@TempDir Path tempDir) throws Exception {
        BuildCache cache = BuildCache.open(tempDir.resolve("cache")).orElseThrow();
        String k1 = cache.computeObjectKey("x86_64-pc-windows-msvc", "znver3", LlvmNativeBackend.OptLevel.O0, "define i32 @f() { ret i32 1 }");
        String k2 = cache.computeObjectKey("x86_64-pc-windows-msvc", "znver3", LlvmNativeBackend.OptLevel.O0, "define i32 @f() { ret i32 1 }");
        String kOpt = cache.computeObjectKey("x86_64-pc-windows-msvc", "znver3", LlvmNativeBackend.OptLevel.O2, "define i32 @f() { ret i32 1 }");
        String kTriple = cache.computeObjectKey("x86_64-unknown-linux-gnu", "znver3", LlvmNativeBackend.OptLevel.O0, "define i32 @f() { ret i32 1 }");
        String kIr = cache.computeObjectKey("x86_64-pc-windows-msvc", "znver3", LlvmNativeBackend.OptLevel.O0, "define i32 @f() { ret i32 2 }");

        assertEquals(k1, k2);
        assertNotEquals(k1, kOpt);
        assertNotEquals(k1, kTriple);
        assertNotEquals(k1, kIr);

        assertTrue(cache.findCachedObject(k1, ".obj").isEmpty());
        Path finalObj = cache.objectFilePath(k1, ".obj");
        Path tmpObj = cache.createTempSibling(finalObj, ".obj");
        Files.writeString(tmpObj, "dummy-obj-bytes", StandardCharsets.UTF_8);
        cache.publishAtomic(tmpObj, finalObj);

        Optional<Path> hit = cache.findCachedObject(k1, ".obj");
        assertTrue(hit.isPresent());
        assertEquals(finalObj, hit.get());
        assertFalse(Files.exists(tmpObj));

        // Cache root precedence: explicit > env > user.home
        Path explicit = tempDir.resolve("explicit");
        assertEquals(explicit.toAbsolutePath().normalize(), BuildCache.resolveCacheRoot(explicit, tempDir.resolve("env").toString(), tempDir.toString()));
        assertEquals(tempDir.resolve("env").toAbsolutePath().normalize(), BuildCache.resolveCacheRoot(null, tempDir.resolve("env").toString(), tempDir.toString()));
        assertEquals(tempDir.resolve(".mar").resolve("cache").toAbsolutePath().normalize(), BuildCache.resolveCacheRoot(null, null, tempDir.toString()));
    }

    @Test
    @DisplayName("E2E: compileForRun caches .obj and .exe across runs, reuses unchanged deps on edit, and separates -O0/-O2")
    void compileForRunIncrementalCacheAndOptLevels(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcDir = tempDir.resolve("src");
        Path cacheDir = tempDir.resolve("mar-cache");
        writeFile(srcDir, "lib/math.mar", "int square(int x) { return x * x; }");
        Path entry = writeFile(srcDir, "app/main.mar", """
                import lib.math;
                int main() { return square(4); }
                """);

        MarProjectCompiler.BuildOptions runO0 = MarProjectCompiler.BuildOptions.forRun()
                .withCacheDir(cacheDir);

        // 1. Cold build at -O0: 0 cache hits, links fresh executable
        MarProjectCompiler.CompilationResult cold = compiler.compileForRun(entry, srcDir, null, runO0);
        assertTrue(cold.succeeded(), () -> "Errors: " + cold.errors());
        assertNotNull(cold.timings());
        assertEquals(2, cold.timings().totalModules());
        assertEquals(0, cold.timings().objectCacheHits());
        assertFalse(cold.timings().executableCacheHit());
        assertEquals(LlvmNativeBackend.OptLevel.O0, cold.timings().optLevel());
        assertEquals(16, clang.runExecutable(cold.outputExecutable()).exitCode());

        // 2. Identical warm build at -O0: all .obj cached + .exe cache hit (link skipped!)
        MarProjectCompiler.CompilationResult warm = compiler.compileForRun(entry, srcDir, null, runO0);
        assertTrue(warm.succeeded(), () -> "Errors: " + warm.errors());
        assertEquals(2, warm.timings().objectCacheHits());
        assertTrue(warm.timings().executableCacheHit());
        assertEquals(cold.outputExecutable(), warm.outputExecutable());

        // 3. Edit only main.mar: lib.math stays cached (1/2 hits), only main.mar re-emitted + relinked
        writeFile(srcDir, "app/main.mar", """
                import lib.math;
                int main() { return square(5); }
                """);
        MarProjectCompiler.CompilationResult incremental = compiler.compileForRun(entry, srcDir, null, runO0);
        assertTrue(incremental.succeeded(), () -> "Errors: " + incremental.errors());
        assertEquals(1, incremental.timings().objectCacheHits());
        assertFalse(incremental.timings().executableCacheHit());
        assertEquals(25, clang.runExecutable(incremental.outputExecutable()).exitCode());

        // 4. Switch to -O2 explicitly: distinct cache entry (0 hits at -O2), runs correctly
        MarProjectCompiler.BuildOptions runO2 = MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O2)
                .withCacheDir(cacheDir);
        MarProjectCompiler.CompilationResult optBuild = compiler.compileForRun(entry, srcDir, null, runO2);
        assertTrue(optBuild.succeeded(), () -> "Errors: " + optBuild.errors());
        assertEquals(0, optBuild.timings().objectCacheHits());
        assertEquals(LlvmNativeBackend.OptLevel.O2, optBuild.timings().optLevel());
        assertEquals(25, clang.runExecutable(optBuild.outputExecutable()).exitCode());
    }

    @Test
    @DisplayName("E2E CLI: 'run --timings' defaults to -O0 and prints timing breakdown to stderr without polluting stdout")
    void cliRunTimingsAndFlags(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path entry = writeFile(tempDir, "hello_fast.mar", """
                extern int printf(byte* fmt, object... args);
                int main() {
                    printf(c"fast-ok\\n");
                    return 0;
                }
                """);

        CliOutput out = invokeCli("run", "--timings", entry.toString());
        assertEquals(0, out.exitCode(), () -> "stderr: " + out.stderr());
        assertEquals("fast-ok\n", out.stdout());
        assertTrue(out.stderr().contains("[mar timings] opt=-O0"), () -> "stderr:\n" + out.stderr());
        assertTrue(out.stderr().contains("compile total:"), () -> "stderr:\n" + out.stderr());
        assertTrue(out.stderr().contains("program run:"), () -> "stderr:\n" + out.stderr());

        CliOutput noCache = invokeCli("run", "--no-cache", "--verify-ir", "-O2", "--timings", entry.toString());
        assertEquals(0, noCache.exitCode(), () -> "stderr: " + noCache.stderr());
        assertEquals("fast-ok\n", noCache.stdout());
        assertTrue(noCache.stderr().contains("[mar timings] opt=-O2"), () -> "stderr:\n" + noCache.stderr());
        assertTrue(noCache.stderr().contains("(0/1 cached)"), () -> "stderr:\n" + noCache.stderr());
    }
}
