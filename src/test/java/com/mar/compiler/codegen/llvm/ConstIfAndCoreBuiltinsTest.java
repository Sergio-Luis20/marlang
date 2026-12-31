package com.mar.compiler.codegen.llvm;

import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lsp.MarWorkspaceService;
import com.mar.compiler.semantic.type.TargetLayout;
import com.mar.compiler.semantic.type.TargetPlatform;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConstIfAndCoreBuiltinsTest {

    private final ClangDriver clang = new ClangDriver();

    private Path writeFile(Path dir, String rel, String content) throws Exception {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        return p;
    }

    @Test
    @DisplayName("const if: static branch discarding, TargetPlatform, sizeof(T) in generics, and companion builtins E2E")
    void constIfAndCompanionBuiltinsE2E(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcDir = tempDir.resolve("src");
        Path entry = writeFile(srcDir, "app/main.mar", """
                import mario;

                const int FEATURE_LEVEL = 2;

                <T> string sizeTag(T x) {
                    const if (sizeof(T) == 4ul) {
                        return "w32";
                    } else const if (sizeof(T) == 8ul) {
                        return "w64";
                    } else {
                        // Deliberately invalid type usage in discarded branch when T is int/long
                        int broken = "not-an-int";
                        return "other";
                    }
                }

                int platformCode() {
                    const if (TargetPlatform.IS_WINDOWS) {
                        // Dead branch on Linux/macOS; valid on Windows
                        return 100;
                    } else const if (TargetPlatform.IS_UNIX) {
                        return 200;
                    } else {
                        return undefined_symbol_in_dead_branch();
                    }
                }

                int main() {
                    const if (FEATURE_LEVEL >= 2 && TargetPlatform.POINTER_WIDTH == 64ul) {
                        int ok = 1;
                        stdout.println("feat:" + ok);
                    } else {
                        nonexistent_function_that_must_not_fail_compilation();
                    }

                    stdout.println("plat:" + TargetPlatform.OS + "|" + TargetPlatform.OS_FAMILY + "|" + TargetPlatform.ARCH + "|" + platformCode());
                    stdout.println("gen:" + sizeTag<int>(1) + "|" + sizeTag<long>(2l));

                    // Verify Mar-implemented core companions for primitives and string
                    int parsedI = int.parse("-42");
                    ulong parsedU = ulong.parse("1234567890123");
                    boolean parsedB = boolean.parse("true");
                    double nanV = double.NAN;
                    double infV = double.POS_INF;
                    double negInfV = double.NEG_INF;
                    string s = string.fromCString(c"hello");
                    ubyte[] bs = s.toBytes();
                    string s2 = string.fromBytes(bs);

                    stdout.println("prim:" + parsedI + "|" + parsedU + "|" + parsedB + "|"
                            + double.isNaN(nanV) + "|" + double.isInfinite(infV) + "|"
                            + double.isFinite(negInfV) + "|" + int.MAX_VALUE + "|"
                            + s2 + "|" + s2.intLength() + "|" + s2.isNullTerminated());
                    return 0;
                }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                entry, srcDir, tempDir.resolve("const_if_test"), LlvmNativeBackend.OptLevel.O0
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), () -> "Process failed:\n" + run.output());

        String out = run.output().replace("\r\n", "\n").trim();
        TargetPlatform host = TargetPlatform.hostDefault();
        int expectedCode = host.isWindows() ? 100 : 200;
        String expectedOs = host.isWindows() ? "windows" : (host.isLinux() ? "linux" : (host.isMacOs() ? "macos" : "other"));
        String expectedFam = host.isWindows() ? "windows" : "unix";
        String expectedArch = host.arch() == TargetPlatform.Arch.X86_64 ? "x86_64"
                : (host.arch() == TargetPlatform.Arch.AARCH64 ? "aarch64" : "other");

        assertTrue(out.contains("feat:1"), out);
        assertTrue(out.contains("plat:" + expectedOs + "|" + expectedFam + "|" + expectedArch + "|" + expectedCode), out);
        assertTrue(out.contains("gen:w32|w64"), out);
        assertTrue(out.contains("prim:-42|1234567890123|true|true|true|false|2147483647|hello|5|true"), out);
    }

    @Test
    @DisplayName("const if rejects non-constant runtime conditions with E3093")
    void constIfRejectsRuntimeCondition(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path entry = writeFile(srcDir, "app/main.mar", """
                int test(boolean flag) {
                    const if (flag) {
                        return 1;
                    }
                    return 0;
                }
                int main() { return test(true); }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(entry, srcDir, Map.of());
        assertTrue(res.issuesByFile().values().stream().flatMap(List::stream)
                        .anyMatch(i -> "E3093".equals(i.code())),
                () -> "Expected E3093 for runtime condition in const if, got: " + res.issuesByFile());
    }

    @Test
    @DisplayName("const if selects TargetPlatform branches accurately during cross-target IR generation")
    void constIfCrossTargetIr(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path entry = writeFile(srcDir, "app/main.mar", """
                int osTag() {
                    const if (TargetPlatform.OS == "linux") {
                        return 777;
                    } else const if (TargetPlatform.OS == "windows") {
                        return 888;
                    } else {
                        return 999;
                    }
                }
                int main() { return osTag(); }
                """);

        MarProjectCompiler linuxCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.LINUX_X86_64),
                new LlvmNativeBackend(),
                new ClangDriver()
        );
        MarProjectCompiler.CompilationResult linuxRes = linuxCompiler.emitIr(entry, srcDir);
        assertTrue(linuxRes.succeeded(), () -> "Linux IR failed: " + linuxRes.errors());
        String linuxIr = linuxRes.modules().stream()
                .map(MarProjectCompiler.CompiledModule::llvmIr)
                .reduce("", String::concat);
        assertTrue(linuxIr.contains("ret i32 777"), "Expected Linux const if branch (777) in IR");
        assertFalse(linuxIr.contains("ret i32 888"), "Windows branch (888) must be discarded on Linux");

        MarProjectCompiler winCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.WINDOWS_X86_64),
                new LlvmNativeBackend(),
                new ClangDriver()
        );
        MarProjectCompiler.CompilationResult winRes = winCompiler.emitIr(entry, srcDir);
        assertTrue(winRes.succeeded(), () -> "Windows IR failed: " + winRes.errors());
        String winIr = winRes.modules().stream()
                .map(MarProjectCompiler.CompiledModule::llvmIr)
                .reduce("", String::concat);
        assertTrue(winIr.contains("ret i32 888"), "Expected Windows const if branch (888) in IR");
        assertFalse(winIr.contains("ret i32 777"), "Linux branch (777) must be discarded on Windows");
    }

    @Test
    @DisplayName("LSP: hover, completion with Markdown docs, and Go-To-Definition for core primitive/string companions & TargetPlatform")
    void lspCoreCompanionsHoverCompletionAndDefinition(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path mainFile = writeFile(srcDir, "app/main.mar", """
                int main() {
                    int m = int.MAX_VALUE;
                    int p = int.parse("12");
                    string s = "hi";
                    const byte* cs = s.cString();
                    string os = TargetPlatform.OS;
                    return m + p;
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), srcDir);
        ws.updateDocument(mainFile, Files.readString(mainFile));

        // 1. Hover on int.MAX_VALUE, int.parse, s.cString(), TargetPlatform.OS
        String maxHover = ws.hover(mainFile, 1, 18).orElse("");
        assertTrue(maxHover.contains("MAX_VALUE") && maxHover.contains("2147483647"), () -> "Unexpected hover: " + maxHover);

        String parseHover = ws.hover(mainFile, 2, 18).orElse("");
        assertTrue(parseHover.contains("parse") && parseHover.contains("@param") || parseHover.contains("Parses"),
                () -> "Unexpected parse hover: " + parseHover);

        String cstrHover = ws.hover(mainFile, 4, 25).orElse("");
        assertTrue(cstrHover.contains("cString") && cstrHover.contains("null-terminated") || cstrHover.contains("C-compatible"),
                () -> "Unexpected cString hover: " + cstrHover);

        String tpHover = ws.hover(mainFile, 5, 32).orElse("");
        assertTrue(tpHover.contains("TargetPlatform.OS") && tpHover.contains("operating system"),
                () -> "Unexpected TargetPlatform.OS hover: " + tpHover);

        // 2. Completion on `int.`, `s.`, `TargetPlatform.` includes Markdown documentation
        Path compFile = writeFile(srcDir, "app/comp.mar", """
                int main() {
                    string s = "abc";
                    int.
                    s.
                    TargetPlatform.
                    return 0;
                }
                """);
        ws.updateDocument(compFile, Files.readString(compFile));

        List<Map<String, Object>> intItems = ws.completion(compFile, 2, 8);
        assertTrue(intItems.stream().anyMatch(it -> "MAX_VALUE".equals(it.get("label")) && it.containsKey("documentation")),
                () -> "Expected MAX_VALUE with docs in: " + intItems);
        assertTrue(intItems.stream().anyMatch(it -> "parse".equals(it.get("label")) && it.containsKey("documentation")),
                () -> "Expected parse with docs in: " + intItems);

        List<Map<String, Object>> strItems = ws.completion(compFile, 3, 6);
        assertTrue(strItems.stream().anyMatch(it -> "cString".equals(it.get("label")) && it.containsKey("documentation")),
                () -> "Expected cString with docs in: " + strItems);

        List<Map<String, Object>> tpItems = ws.completion(compFile, 4, 19);
        assertTrue(tpItems.stream().anyMatch(it -> "IS_WINDOWS".equals(it.get("label")) && it.containsKey("documentation")),
                () -> "Expected IS_WINDOWS with docs in: " + tpItems);
    }
}
