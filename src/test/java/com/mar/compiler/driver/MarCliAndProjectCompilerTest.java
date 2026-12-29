package com.mar.compiler.driver;

import com.mar.compiler.Main;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarCliAndProjectCompilerTest {

    private final ClangDriver clang = new ClangDriver();
    private final MarProjectCompiler compiler = new MarProjectCompiler();

    // ==================== Helpers ====================

    private record CliOutput(int exitCode, String stdout, String stderr) {
    }

    private static Path writeFile(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content, StandardCharsets.UTF_8);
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
                    normalizeNewlines(outBuf.toString(StandardCharsets.UTF_8)),
                    normalizeNewlines(errBuf.toString(StandardCharsets.UTF_8))
            );
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n");
    }

    private static void assertAnyErrorContains(List<String> errors, String fragment) {
        assertTrue(
                errors.stream().anyMatch(e -> e.contains(fragment)),
                () -> "Expected an error containing '" + fragment + "', got: " + errors
        );
    }

    // ==================== 1. Project Discovery, Topological Order & IR Emission ====================

    @Nested
    @DisplayName("MarProjectCompiler: File Discovery, Cycles, Diagnostics & IR")
    class ProjectDiscoveryAndIrTests {

        @Test
        @DisplayName("Single-file emitIr uses entry file parent as default source root")
        void singleFileDefaultSourceRoot(@TempDir Path tempDir) throws Exception {
            Path entry = writeFile(tempDir, "solo.mar", """
                    int add(int a, int b) { return a + b; }
                    int main() { return add(1, 2); }
                    """);

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, null);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());
            assertNull(res.outputExecutable());
            assertEquals(1, res.modules().size());

            MarProjectCompiler.CompiledModule mod = res.modules().getFirst();
            assertEquals("solo", mod.moduleId().qualifiedName());
            assertEquals(entry.toAbsolutePath().normalize(), mod.sourceFile());
            assertTrue(mod.llvmIr().contains("define i32 @main()"));
            assertTrue(mod.llvmIr().contains("@mar_f_M1_4_solo_3_add__2F_pipi"));
        }

        @Test
        @DisplayName("Multi-file emitIr orders modules topologically and wires dependency init functions into entry")
        void multiFileTopologicalOrderAndInits(@TempDir Path tempDir) throws Exception {
            writeFile(tempDir, "lib/base.mar", "int BASE = 10;");
            writeFile(tempDir, "lib/mid.mar", """
                    import lib.base;
                    int MID = BASE + 5;
                    int mid_val() { return MID; }
                    """);
            Path entry = writeFile(tempDir, "app/main.mar", """
                    import lib.mid;
                    int main() { return mid_val(); }
                    """);

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, tempDir);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());

            List<String> names = res.modules().stream()
                    .map(m -> m.moduleId().qualifiedName())
                    .toList();
            assertEquals(List.of("lib.base", "lib.mid", "app.main"), names);

            String entryIr = res.modules().getLast().llvmIr();
            int baseInitIdx = entryIr.indexOf("call void @__mar_init_M2_3_lib_4_base_globals()");
            int midInitIdx = entryIr.indexOf("call void @__mar_init_M2_3_lib_3_mid_globals()");
            assertTrue(baseInitIdx > 0, () -> "Missing base init call in entry IR:\n" + entryIr);
            assertTrue(midInitIdx > baseInitIdx, () -> "Expected base init before mid init in entry IR:\n" + entryIr);
        }

        @Test
        @DisplayName("Diamond dependency graph compiles shared module once before both branches")
        void diamondDependencyCompilesSharedOnce(@TempDir Path tempDir) throws Exception {
            writeFile(tempDir, "shared.mar", "int COUNTER = 1; int bump() { COUNTER++; return COUNTER; }");
            writeFile(tempDir, "left.mar", "import shared; int from_left() { return bump(); }");
            writeFile(tempDir, "right.mar", "import shared; int from_right() { return bump(); }");
            Path entry = writeFile(tempDir, "main.mar", """
                    import left;
                    import right;
                    int main() { return from_left() + from_right(); }
                    """);

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, tempDir);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());

            List<String> names = res.modules().stream()
                    .map(m -> m.moduleId().qualifiedName())
                    .toList();
            assertEquals(4, names.size());
            assertEquals("shared", names.get(0));
            assertEquals("main", names.get(3));
            assertTrue(names.contains("left") && names.contains("right"));
        }

        @Test
        @DisplayName("Unimported files in source root (even with syntax errors) are ignored")
        void unimportedBrokenFilesIgnored(@TempDir Path tempDir) throws Exception {
            writeFile(tempDir, "broken.mar", "this is not valid mar syntax {{{ !!!");
            writeFile(tempDir, "unused/also_broken.mar", "int x = ;");
            Path entry = writeFile(tempDir, "main.mar", "int main() { return 0; }");

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, tempDir);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());
            assertEquals(1, res.modules().size());
        }

        @Test
        @DisplayName("Wildcard import ignores non-.mar files, subdirectories, and the importing file itself")
        void wildcardIgnoresNonMarAndSubdirsAndSelf(@TempDir Path tempDir) throws Exception {
            writeFile(tempDir, "ops/README.md", "not a mar file");
            writeFile(tempDir, "ops/notes.txt", "ignored");
            writeFile(tempDir, "ops/nested/deep.mar", "int deep() { return 99; }");
            writeFile(tempDir, "ops/add.mar", "int add(int a, int b) { return a + b; }");
            writeFile(tempDir, "ops/mul.mar", "int mul(int a, int b) { return a * b; }");
            Path entry = writeFile(tempDir, "ops/main.mar", """
                    import ops.*;
                    int main() { return add(2, 3) + mul(4, 5); }
                    """);

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, tempDir);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());

            List<String> names = res.modules().stream()
                    .map(m -> m.moduleId().qualifiedName())
                    .toList();
            assertEquals(List.of("ops.add", "ops.mul", "ops.main"), names);
        }

        @Test
        @DisplayName("Self-import does not trigger a circular import error")
        void selfImportIsIgnoredCleanly(@TempDir Path tempDir) throws Exception {
            Path entry = writeFile(tempDir, "self.mar", """
                    import self;
                    int helper() { return 7; }
                    int main() { return helper(); }
                    """);

            MarProjectCompiler.CompilationResult res = compiler.emitIr(entry, tempDir);
            assertTrue(res.succeeded(), () -> "Errors: " + res.errors());
            assertEquals(1, res.modules().size());
        }

        @Test
        @DisplayName("Detects direct, transitive, single-symbol, and wildcard circular imports")
        void detectsAllCircularImportShapes(@TempDir Path tempDir) throws Exception {
            // 1. Direct cycle: a <-> b
            Path d1 = tempDir.resolve("direct");
            Path a1 = writeFile(d1, "a.mar", "import b; int fa() { return 1; } int main() { return fb(); }");
            writeFile(d1, "b.mar", "import a; int fb() { return fa(); }");
            var r1 = compiler.emitIr(a1, d1);
            assertFalse(r1.succeeded());
            assertAnyErrorContains(r1.errors(), "Circular import detected");

            // 2. Transitive cycle: a -> b -> c -> a
            Path d2 = tempDir.resolve("transitive");
            Path a2 = writeFile(d2, "a.mar", "import b; int fa() { return 1; } int main() { return fb(); }");
            writeFile(d2, "b.mar", "import c; int fb() { return fc(); }");
            writeFile(d2, "c.mar", "import a; int fc() { return fa(); }");
            var r2 = compiler.emitIr(a2, d2);
            assertFalse(r2.succeeded());
            assertAnyErrorContains(r2.errors(), "Circular import detected");

            // 3. Single-symbol cycle: a imports b.fb, b imports a.fa
            Path d3 = tempDir.resolve("single_sym");
            Path a3 = writeFile(d3, "a.mar", "import b.fb; int fa() { return 1; } int main() { return fb(); }");
            writeFile(d3, "b.mar", "import a.fa; int fb() { return fa(); }");
            var r3 = compiler.emitIr(a3, d3);
            assertFalse(r3.succeeded());
            assertAnyErrorContains(r3.errors(), "Circular import detected");

            // 4. Wildcard cycle: root imports sub.*, sub/child imports root
            Path d4 = tempDir.resolve("wildcard");
            Path a4 = writeFile(d4, "root.mar", "import sub.*; int r() { return 1; } int main() { return c(); }");
            writeFile(d4, "sub/child.mar", "import root; int c() { return r(); }");
            var r4 = compiler.emitIr(a4, d4);
            assertFalse(r4.succeeded());
            assertAnyErrorContains(r4.errors(), "Circular import detected");
        }

        @Test
        @DisplayName("Reports missing entry file, lexical errors, and syntax errors with file context")
        void fileNotFoundAndFrontendErrors(@TempDir Path tempDir) throws Exception {
            // Missing entry file
            var missing = compiler.emitIr(tempDir.resolve("ghost.mar"), tempDir);
            assertFalse(missing.succeeded());
            assertAnyErrorContains(missing.errors(), "Source file not found");

            // Lexical error in dependency
            Path lexDir = tempDir.resolve("lex");
            writeFile(lexDir, "bad_lex.mar", "string s = \"unterminated;");
            Path lexMain = writeFile(lexDir, "main.mar", "import bad_lex; int main() { return 0; }");
            var lexRes = compiler.emitIr(lexMain, lexDir);
            assertFalse(lexRes.succeeded());
            assertAnyErrorContains(lexRes.errors(), "bad_lex.mar");

            // Syntax error in dependency
            Path synDir = tempDir.resolve("syn");
            writeFile(synDir, "bad_syn.mar", "int broken( { return 1; }");
            Path synMain = writeFile(synDir, "main.mar", "import bad_syn; int main() { return 0; }");
            var synRes = compiler.emitIr(synMain, synDir);
            assertFalse(synRes.succeeded());
            assertAnyErrorContains(synRes.errors(), "bad_syn.mar");
        }

        @Test
        @DisplayName("Reports disk-level semantic errors: missing module, module-vs-symbol ambiguity, visibility, and dep errors")
        void diskLevelSemanticErrors(@TempDir Path tempDir) throws Exception {
            // Missing module (E2101)
            Path d1 = tempDir.resolve("missing_mod");
            Path e1 = writeFile(d1, "main.mar", "import no.such.mod; int main() { return 0; }");
            var r1 = compiler.emitIr(e1, d1);
            assertFalse(r1.succeeded());
            assertAnyErrorContains(r1.errors(), "E2101");

            // Module-vs-symbol ambiguity on disk (pkg/foo.mar declares bar AND pkg/foo/bar.mar exists -> E2102)
            Path d2 = tempDir.resolve("mod_vs_sym");
            writeFile(d2, "pkg/foo.mar", "int bar() { return 1; }");
            writeFile(d2, "pkg/foo/bar.mar", "int other() { return 2; }");
            Path e2 = writeFile(d2, "main.mar", "import pkg.foo.bar; int main() { return 0; }");
            var r2 = compiler.emitIr(e2, d2);
            assertFalse(r2.succeeded());
            assertAnyErrorContains(r2.errors(), "E2102");

            // Bottom-up internal visibility violation on real directories (E2103)
            Path d3 = tempDir.resolve("vis_internal");
            writeFile(d3, "core/sub/secret.mar", "internal int hidden() { return 9; }");
            Path e3 = writeFile(d3, "core/main.mar", "import core.sub.secret as s; int main() { return s.hidden(); }");
            var r3 = compiler.emitIr(e3, d3);
            assertFalse(r3.succeeded());
            assertAnyErrorContains(r3.errors(), "E2103");

            // Private symbol import on disk (E2103)
            Path d4 = tempDir.resolve("vis_private");
            writeFile(d4, "lib.mar", "private int secret() { return 1; }");
            Path e4 = writeFile(d4, "main.mar", "import lib.secret; int main() { return 0; }");
            var r4 = compiler.emitIr(e4, d4);
            assertFalse(r4.succeeded());
            assertAnyErrorContains(r4.errors(), "E2103");

            // Semantic error inside an imported dependency halts compilation
            Path d5 = tempDir.resolve("dep_err");
            writeFile(d5, "dep.mar", "int bad() { return \"not an int\"; }");
            Path e5 = writeFile(d5, "main.mar", "import dep; int main() { return bad(); }");
            var r5 = compiler.emitIr(e5, d5);
            assertFalse(r5.succeeded());
            assertAnyErrorContains(r5.errors(), "dep.mar");
        }
    }

    // ==================== 2. Native Build & Link Tests ====================

    @Nested
    @DisplayName("MarProjectCompiler: Native LLVM 21 Build & Link")
    class ProjectBuildAndLinkTests {

        @Test
        @DisplayName("Returns clean error when clang executable is unavailable")
        void unavailableClangReportsError(@TempDir Path tempDir) throws Exception {
            Path entry = writeFile(tempDir, "main.mar", "int main() { return 0; }");
            MarProjectCompiler badClangCompiler = new MarProjectCompiler(
                    TargetLayout.DEFAULT_64BIT,
                    new LlvmNativeBackend(),
                    new ClangDriver("nonexistent-clang-executable-mar-test")
            );

            MarProjectCompiler.CompilationResult res = badClangCompiler.buildExecutable(
                    entry, tempDir, tempDir.resolve("out"), LlvmNativeBackend.OptLevel.O0
            );
            assertFalse(res.succeeded());
            assertEquals(1, res.modules().size());
            assertAnyErrorContains(res.errors(), "clang is not available");
        }

        @Test
        @DisplayName("Library file without main() succeeds in emitIr but fails cleanly at link step")
        void missingMainFailsAtLink(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
            Path lib = writeFile(tempDir, "lib.mar", "int square(int x) { return x * x; }");

            var irRes = compiler.emitIr(lib, tempDir);
            assertTrue(irRes.succeeded());

            var buildRes = compiler.buildExecutable(lib, tempDir, tempDir.resolve("lib_exe"), LlvmNativeBackend.OptLevel.O0);
            assertFalse(buildRes.succeeded());
            assertEquals(1, buildRes.modules().size());
            assertAnyErrorContains(buildRes.errors(), "Linking failed");
        }

        @ParameterizedTest
        @EnumSource(LlvmNativeBackend.OptLevel.class)
        @DisplayName("Full multi-file project builds and executes identically across O0, O1, O2, and O3")
        void multiFileProjectAcrossAllOptLevels(LlvmNativeBackend.OptLevel optLevel, @TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
            writeFile(srcDir, "core/state.mar", """
                    internal int INIT_HITS = 0;
                    int SEED = bump_init();
                    private int bump_init() {
                        INIT_HITS++;
                        return 100;
                    }
                    """);
            writeFile(srcDir, "core/math/a.mar", """
                    import core.state;
                    int op(int x) { return x + SEED; }
                    struct Vec {
                        int x;
                        int y;
                        Vec(int x, int y) { this.x = x; this.y = y; }
                        int sum() { return this.x + this.y; }
                    }
                    """);
            writeFile(srcDir, "core/math/b.mar", """
                    import core.state;
                    int op(int x) { return x * 2; }
                    int triple(int x) { return x * 3; }
                    """);
            writeFile(srcDir, "core/ops/inc.mar", "int inc(int x) { return x + 1; }");
            writeFile(srcDir, "core/ops/dec.mar", "int dec(int x) { return x - 1; }");
            Path entry = writeFile(srcDir, "core/app/main.mar", """
                    import ffi.stdio;
                    import core.state;
                    import core.math.a.op;
                    import core.math.a as ma;
                    import core.math.b;
                    import core.ops.*;

                    int main() {
                        ma.Vec v = ma.Vec(4, 6);
                        printf(c"%d|%d|%d|%d|%d|%d\\n",
                               INIT_HITS, op(5), b.op(5), triple(v.sum()), inc(10), dec(10));
                        return 0;
                    }
                    """);

            Path outExe = tempDir.resolve("out_" + optLevel.name());
            var res = compiler.buildExecutable(entry, srcDir, outExe, optLevel);
            assertTrue(res.succeeded(), () -> "Build failed at " + optLevel + ": " + res.errors());
            assertNotNull(res.outputExecutable());
            assertTrue(Files.isRegularFile(res.outputExecutable()));

            ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
            assertEquals(0, run.exitCode());
            assertEquals("1|105|10|30|11|9\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("void main() and int main(string[] args) both link and execute cleanly")
        void mainSignatureVariants(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            // void main()
            Path voidMain = writeFile(tempDir, "void_main.mar", """
                    extern int printf(byte* fmt, object... args);
                    void main() {
                        printf(c"void-ok\\n");
                    }
                    """);
            var rVoid = compiler.buildExecutable(voidMain, tempDir, tempDir.resolve("void_exe"), LlvmNativeBackend.OptLevel.O0);
            assertTrue(rVoid.succeeded(), () -> "Errors: " + rVoid.errors());
            var runVoid = clang.runExecutable(rVoid.outputExecutable());
            assertEquals(0, runVoid.exitCode());
            assertEquals("void-ok\n", normalizeNewlines(runVoid.output()));

            // int main(string[] args) - default effective args (without argv[0])
            Path argsMain = writeFile(tempDir, "args_main.mar", """
                    extern int printf(byte* fmt, object... args);
                    int main(string[] args) {
                        printf(c"%d|%s|%s\\n", args.intLength(), args[0].cString(), args[1].cString());
                        return args.intLength() + 10;
                    }
                    """);
            var rArgs = compiler.buildExecutable(argsMain, tempDir, tempDir.resolve("args_exe"), LlvmNativeBackend.OptLevel.O0);
            assertTrue(rArgs.succeeded(), () -> "Errors: " + rArgs.errors());
            var runArgs = clang.runExecutable(rArgs.outputExecutable(), "alpha", "beta");
            assertEquals(12, runArgs.exitCode());
            assertEquals("2|alpha|beta\n", normalizeNewlines(runArgs.output()));
        }
    }

    // ==================== 3. Main CLI Tests ====================

    @Nested
    @DisplayName("Main CLI: Argument Parsing, ir, build & run")
    class MainCliCommandTests {

        @Test
        @DisplayName("Rejects invalid CLI invocations and prints diagnostics to stderr")
        void cliArgumentValidationErrors(@TempDir Path tempDir) throws Exception {
            Path valid = writeFile(tempDir, "a.mar", "int main() { return 0; }");
            Path extra = writeFile(tempDir, "b.mar", "int main() { return 0; }");

            // 0 args and 1 arg
            CliOutput noArgs = invokeCli();
            assertEquals(1, noArgs.exitCode());
            assertTrue(noArgs.stderr().contains("Usage:"));

            CliOutput oneArg = invokeCli("build");
            assertEquals(1, oneArg.exitCode());
            assertTrue(oneArg.stderr().contains("Usage:"));

            // Unknown command
            CliOutput unknownCmd = invokeCli("check", valid.toString());
            assertEquals(1, unknownCmd.exitCode());
            assertTrue(unknownCmd.stderr().contains("Unknown command: check"));
            assertTrue(unknownCmd.stderr().contains("Usage:"));

            // Missing path after -o
            CliOutput missingO = invokeCli("build", valid.toString(), "-o");
            assertEquals(1, missingO.exitCode());
            assertTrue(missingO.stderr().contains("Missing path after -o"));

            // Missing dir after --src
            CliOutput missingSrc = invokeCli("ir", valid.toString(), "--src");
            assertEquals(1, missingSrc.exitCode());
            assertTrue(missingSrc.stderr().contains("Missing directory after --src"));

            // Unknown option
            CliOutput unknownOpt = invokeCli("build", "--turbo", valid.toString());
            assertEquals(1, unknownOpt.exitCode());
            assertTrue(unknownOpt.stderr().contains("Unknown option: --turbo"));

            // Unexpected extra positional arg
            CliOutput extraArg = invokeCli("build", valid.toString(), extra.toString());
            assertEquals(1, extraArg.exitCode());
            assertTrue(extraArg.stderr().contains("Unexpected argument:"));

            // Missing input file (only flags)
            CliOutput noInput = invokeCli("build", "-O2", "--src", tempDir.toString());
            assertEquals(1, noInput.exitCode());
            assertTrue(noInput.stderr().contains("Usage:"));
        }

        @Test
        @DisplayName("'ir' command emits module headers and LLVM IR to stdout and fails cleanly on errors")
        void cliIrCommand(@TempDir Path tempDir) throws Exception {
            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "math/util.mar", "int dbl(int x) { return x * 2; }");
            Path entry = writeFile(srcDir, "app/main.mar", """
                    import math.util;
                    int main() { return dbl(21); }
                    """);

            CliOutput ok = invokeCli("ir", entry.toString(), "--src", srcDir.toString());
            assertEquals(0, ok.exitCode(), () -> "stderr: " + ok.stderr());
            assertEquals("", ok.stderr());
            assertTrue(ok.stdout().contains("; ===== Module: math.util ====="));
            assertTrue(ok.stdout().contains("; ===== Module: app.main ====="));
            assertTrue(ok.stdout().contains("@mar_f_M2_4_math_4_util_3_dbl__1F_pi"));
            assertTrue(ok.stdout().contains("define i32 @main()"));

            // Error case: missing file
            CliOutput missing = invokeCli("ir", tempDir.resolve("nope.mar").toString());
            assertEquals(1, missing.exitCode());
            assertEquals("", missing.stdout());
            assertTrue(missing.stderr().contains("Source file not found"));

            // Error case: semantic error
            Path bad = writeFile(tempDir, "bad.mar", "int main() { return nope; }");
            CliOutput semErr = invokeCli("ir", bad.toString());
            assertEquals(1, semErr.exitCode());
            assertEquals("", semErr.stdout());
            assertTrue(semErr.stderr().contains("E3073"));
        }

        @Test
        @DisplayName("'build' command supports explicit -o, default sibling output path, and flag ordering")
        void cliBuildCommand(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "greet.mar", """
                    extern int printf(byte* fmt, object... args);
                    void say_hi(int n) { printf(c"hi-%d\\n", n); }
                    """);
            Path entry = writeFile(srcDir, "hello.mar", """
                    import greet;
                    int main() {
                        say_hi(7);
                        return 0;
                    }
                    """);

            // 1. Explicit -o with flags BEFORE the input file
            Path explicitOut = tempDir.resolve("bin_custom");
            CliOutput builtExplicit = invokeCli(
                    "build", "-O3", "--src", srcDir.toString(), "-o", explicitOut.toString(), entry.toString()
            );
            assertEquals(0, builtExplicit.exitCode(), () -> "stderr: " + builtExplicit.stderr());
            assertEquals("", builtExplicit.stderr());
            assertTrue(builtExplicit.stdout().contains("Built:"));

            Path expectedExplicit = ClangDriver.normalizeExecutablePath(explicitOut);
            assertTrue(Files.isRegularFile(expectedExplicit));
            ClangDriver.ProcessResult run1 = clang.runExecutable(expectedExplicit);
            assertEquals(0, run1.exitCode());
            assertEquals("hi-7\n", normalizeNewlines(run1.output()));

            // 2. Default output path (sibling of hello.mar, without -o) and -O0
            CliOutput builtDefault = invokeCli("build", entry.toString(), "-O0");
            assertEquals(0, builtDefault.exitCode(), () -> "stderr: " + builtDefault.stderr());
            Path expectedDefault = ClangDriver.normalizeExecutablePath(srcDir.resolve("hello"));
            assertTrue(Files.isRegularFile(expectedDefault));
            ClangDriver.ProcessResult run2 = clang.runExecutable(expectedDefault);
            assertEquals(0, run2.exitCode());
            assertEquals("hi-7\n", normalizeNewlines(run2.output()));

            // 3. Build failure prints errors to stderr and returns exit code 1
            Path noMain = writeFile(tempDir, "nomain.mar", "int helper() { return 1; }");
            CliOutput failBuild = invokeCli("build", noMain.toString(), "-o", tempDir.resolve("fail_exe").toString());
            assertEquals(1, failBuild.exitCode());
            assertTrue(failBuild.stderr().contains("Linking failed"));
        }

        @Test
        @DisplayName("'run' command builds, runs with forwarded '--' args, and propagates exit code")
        void cliRunCommandAndArgForwarding(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "io/out.mar", """
                    extern int printf(byte* fmt, object... args);
                    void show(string[] args) {
                        printf(c"count=%d", args.intLength());
                        for (int i = 0; i < args.intLength(); i++) {
                            printf(c"|%s", args[i].cString());
                        }
                        printf(c"\\n");
                    }
                    """);
            Path entry = writeFile(srcDir, "app/runner.mar", """
                    import io.out;
                    int main(string[] args) {
                        show(args);
                        return 42;
                    }
                    """);

            // Arguments after '--' include flag-like strings that must NOT be parsed by Main.run
            CliOutput run = invokeCli(
                    "run", entry.toString(), "-O1", "--src", srcDir.toString(),
                    "--", "-o", "--src", "-O0", "--unknown", "hello"
            );
            assertEquals(42, run.exitCode(), () -> "stderr: " + run.stderr());
            assertEquals("", run.stderr());
            assertEquals("count=5|-o|--src|-O0|--unknown|hello\n", run.stdout());
        }

        @Test
        @DisplayName("'run' command reports compile/cycle/missing errors cleanly on stderr with exit code 1")
        void cliRunFailurePaths(@TempDir Path tempDir) throws Exception {
            CliOutput missing = invokeCli("run", tempDir.resolve("missing.mar").toString());
            assertEquals(1, missing.exitCode());
            assertTrue(missing.stderr().contains("Source file not found"));

            Path d = tempDir.resolve("cycle");
            Path a = writeFile(d, "a.mar", "import b; int main() { return 0; }");
            writeFile(d, "b.mar", "import a; int f() { return 1; }");
            CliOutput cycle = invokeCli("run", a.toString(), "--src", d.toString());
            assertEquals(1, cycle.exitCode());
            assertTrue(cycle.stderr().contains("Circular import detected"));

            Path bad = writeFile(tempDir, "bad_run.mar", "int main() { return unknown_var; }");
            CliOutput sem = invokeCli("run", bad.toString());
            assertEquals(1, sem.exitCode());
            assertTrue(sem.stderr().contains("E3073"));
        }
    }
}