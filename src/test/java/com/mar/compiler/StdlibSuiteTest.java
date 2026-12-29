package com.mar.compiler;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end test runner for the Mar standard library ({@code marstdlib}) test suite
 * located under {@code tests/stdlib/test_*.mar}.
 *
 * <p>All tests in the suite share a single isolated temporary build cache so stdlib modules
 * are compiled once at {@code -O0} with IR verification enabled and reused across tests.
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
        Path stdlibDir = projectRoot.resolve("marstdlib");
        Path testsDir = projectRoot.resolve("tests/stdlib");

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

        Path cacheDir = tempDir.resolve("stdlib-cache");
        Files.createDirectories(cacheDir);
        MarProjectCompiler compiler = new MarProjectCompiler(
                TargetLayout.DEFAULT_64BIT,
                new LlvmNativeBackend(),
                clang,
                stdlibDir
        );
        MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions
                .forRun(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(cacheDir)
                .withVerifyIr(true);

        return testFiles.stream()
                .map(testFile -> {
                    String fileName = testFile.getFileName().toString();
                    String baseName = fileName.substring(0, fileName.length() - ".mar".length());
                    return DynamicTest.dynamicTest(fileName, () -> {
                        Path exePath = tempDir.resolve(baseName);
                        MarProjectCompiler.CompilationResult build = compiler.buildExecutable(
                                testFile,
                                testsDir,
                                exePath,
                                null,
                                options
                        );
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
