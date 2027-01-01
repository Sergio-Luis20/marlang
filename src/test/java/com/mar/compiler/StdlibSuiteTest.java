package com.mar.compiler;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.driver.StdlibResolver;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end test runner for the Mar standard library ({@code marstdlib}) test suite
 * located under {@code tests/stdlib/test_*.mar}.
 *
 * <p>Accelerates the full 50+ module suite via three layers while preserving strict isolation:
 * <ol>
 *   <li>Precompiles {@code marstdlib} once at {@code -O0} into a temporary {@code marstdlib.marlib}
 *       (warming the in-memory parsed AST cache and precompiled native object files);</li>
 *   <li>Compiles and links all {@code test_*.mar} executables concurrently in a bounded daemon pool,
 *       reusing precompiled stdlib objects directly;</li>
 *   <li>Executes each compiled test binary sequentially inside its own {@link DynamicTest} so
 *       networking, timing, and concurrency tests never contend on CPU or localhost ports.</li>
 * </ol>
 *
 * <p>Pass {@code -Dmar.verifyIr=true} to force full {@code LLVMVerifyModule} verification on every module.
 */
@DisplayName("marstdlib End-to-End Test Suite (tests/stdlib/test_*.mar)")
class StdlibSuiteTest {

    private static Path resolveProjectRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("marstdlib")) && Files.isDirectory(cur.resolve("tests/stdlib"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Path.of("").toAbsolutePath().normalize();
    }

    @TestFactory
    @DisplayName("Compile and run all tests/stdlib/test_*.mar modules")
    List<DynamicTest> runStdlibTests(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path projectRoot = resolveProjectRoot();
        Path stdlibDir = StdlibResolver.normalizeStdlibSourceRoot(projectRoot.resolve("marstdlib"));
        Path testsDir = Files.isDirectory(projectRoot.resolve("marstdlib/src/test"))
                ? projectRoot.resolve("marstdlib/src/test")
                : projectRoot.resolve("tests/stdlib");

        Assumptions.assumeTrue(
                Files.isDirectory(stdlibDir) && Files.isDirectory(testsDir),
                "marstdlib/ or tests/stdlib/ directory not found at " + projectRoot
        );

        List<Path> testFiles;
        try (Stream<Path> listing = Files.list(testsDir)) {
            testFiles = listing
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("test_") && name.endsWith(".mar");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        assertFalse(testFiles.isEmpty(), "Expected at least one test_*.mar file in " + testsDir);

        boolean verifyIr = Boolean.getBoolean("mar.verifyIr");
        Path cacheDir = tempDir.resolve("stdlib-cache");
        Files.createDirectories(cacheDir);

        MarProjectCompiler compiler = new MarProjectCompiler(
                TargetLayout.DEFAULT_64BIT,
                new LlvmNativeBackend(),
                clang,
                stdlibDir
        );

        // 1. Precompile all concrete marstdlib modules ONCE in parallel at -O0 into cacheDir/stdlib/
        MarProjectCompiler.BuildOptions precompileOpts = MarProjectCompiler.BuildOptions
                .forBuild(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(cacheDir)
                .withVerifyIr(verifyIr)
                .withParallelCodegen(true);
        MarProjectCompiler.LibraryBuildResult precompiled = compiler.precompileStdlib(stdlibDir, null, precompileOpts);
        assertTrue(
                precompiled.succeeded(),
                () -> "Failed to precompile marstdlib:\n" + String.join("\n", precompiled.errors())
        );

        // 2. Compile all test_*.mar executables in parallel (reusing precompiled marstdlib.marlib + AST cache)
        MarProjectCompiler.BuildOptions testBuildOpts = MarProjectCompiler.BuildOptions
                .forRun(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(cacheDir)
                .withVerifyIr(verifyIr)
                .withParallelCodegen(false);

        int compileWorkers = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors()));
        ExecutorService compilePool = Executors.newFixedThreadPool(compileWorkers, r -> {
            Thread t = new Thread(r, "mar-stdlib-test-compile");
            t.setDaemon(true);
            return t;
        });

        Map<Path, CompletableFuture<MarProjectCompiler.CompilationResult>> compileFutures = new LinkedHashMap<>();
        for (Path testFile : testFiles) {
            String fileName = testFile.getFileName().toString();
            String baseName = fileName.substring(0, fileName.length() - ".mar".length());
            Path exePath = tempDir.resolve(baseName);
            compileFutures.put(testFile, CompletableFuture.supplyAsync(
                    () -> compiler.buildExecutable(testFile, testsDir, exePath, null, testBuildOpts),
                    compilePool
            ));
        }
        // Pool drains all queued compile tasks and terminates worker threads automatically
        compilePool.shutdown();

        // 3. Run each compiled test binary sequentially inside its DynamicTest
        return testFiles.stream()
                .map(testFile -> {
                    String fileName = testFile.getFileName().toString();
                    CompletableFuture<MarProjectCompiler.CompilationResult> future = compileFutures.get(testFile);
                    return DynamicTest.dynamicTest(fileName, () -> {
                        MarProjectCompiler.CompilationResult build = future.get();
                        assertTrue(
                                build.succeeded(),
                                () -> "Compilation failed for " + fileName + ":\n" + String.join("\n", build.errors())
                        );

                        ClangDriver.ProcessResult run = clang.runExecutable(build.outputExecutable());
                        assertEquals(
                                0,
                                run.exitCode(),
                                () -> fileName + " exited with code " + run.exitCode() + ":\n" + run.output()
                        );
                    });
                })
                .toList();
    }

    @Test
    @DisplayName("BuildCache directory fingerprint changes when any class file changes, not just BuildCache.class")
    void buildCacheDirectoryFingerprintTracksAllClasses(@TempDir Path tempDir) throws Exception {
        Path classesDir = tempDir.resolve("classes");
        Path driverDir = classesDir.resolve("com/mar/compiler/driver");
        Path codegenDir = classesDir.resolve("com/mar/compiler/codegen/llvm");
        Files.createDirectories(driverDir);
        Files.createDirectories(codegenDir);

        Path cacheCls = driverDir.resolve("BuildCache.class");
        Path codegenCls = codegenDir.resolve("LlvmCodeGenerator.class");
        Files.writeString(cacheCls, "v1");
        Files.writeString(codegenCls, "codegen-v1");

        String fp1 = BuildCache.computeDirectoryFingerprint(classesDir);

        // Modify only LlvmCodeGenerator.class while leaving BuildCache.class untouched
        Files.writeString(codegenCls, "codegen-v2-modified");
        Files.setLastModifiedTime(codegenCls, FileTime.fromMillis(System.currentTimeMillis() + 5000L));

        String fp2 = BuildCache.computeDirectoryFingerprint(classesDir);
        assertNotEquals(fp1, fp2, "Directory fingerprint must invalidate when any compiler class changes");

        // Adding a new class file must also invalidate the fingerprint
        Path semCls = classesDir.resolve("com/mar/compiler/semantic/SemanticAnalyzer.class");
        Files.createDirectories(semCls.getParent());
        Files.writeString(semCls, "sem-v1");
        String fp3 = BuildCache.computeDirectoryFingerprint(classesDir);
        assertNotEquals(fp2, fp3, "Directory fingerprint must invalidate when a class file is added");
    }
}
