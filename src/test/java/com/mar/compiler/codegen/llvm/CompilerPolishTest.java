package com.mar.compiler.codegen.llvm;

import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CompilerPolishTest {

    private void compileAndAssertRun(Path tempDir, String source, int expectedExit) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");
        Path file = tempDir.resolve("main.mar");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang);
        MarProjectCompiler.CompilationResult build = compiler.buildExecutable(
                file, tempDir, tempDir.resolve("app"), null,
                MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O0).withUseCache(false)
        );
        assertTrue(build.succeeded(), "Build failed:\n" + String.join("\n", build.errors()));
        ClangDriver.ProcessResult run = clang.runExecutable(build.outputExecutable());
        assertEquals(expectedExit, run.exitCode(), "Unexpected exit code:\n" + run.output());
    }

    @Test
    @DisplayName("@Pack annotation works on struct/class/generic struct, frees 'pack' as identifier, and standalone 'a * b;' / 'a ^ b;' disambiguate cleanly")
    void packAnnotationAndBinaryDisambiguationE2E(@TempDir Path tempDir) throws Exception {
        String code = """
                @Pack
                struct WireHeader {
                  byte tag;
                  int seq;
                  byte flags;
                }

                @Pack
                struct PackedPair<T> {
                  byte kind;
                  T value;
                }

                int main() {
                  // 1. 'pack' is now a normal identifier!
                  int pack = 7;
                  int b = 6;

                  // 2. Standalone `a * b;` and `a ^ b;` are disambiguated as binary expressions (not pointer/ref declarations)
                  pack * b;
                  pack ^ b;

                  // 3. Regular pointer declaration still works identically
                  int* ptr = &pack;
                  if (*ptr != 7) return 1;

                  // 4. @Pack layout verified on both concrete and generic structs
                  if (sizeof(WireHeader) != 6) return 2;
                  if (sizeof(PackedPair<long>) != 9) return 3;

                  WireHeader h = WireHeader();
                  h.tag = 1;
                  h.seq = 0x11223344;
                  h.flags = 2;
                  if (h.tag != 1 || h.seq != 0x11223344 || h.flags != 2) return 4;

                  PackedPair<long> pp = PackedPair<long>();
                  pp.kind = 9;
                  pp.value = 9876543210l;
                  if (pp.kind != 9 || pp.value != 9876543210l) return 5;

                  return 0;
                }
                """;
        compileAndAssertRun(tempDir, code, 0);
    }

    @Test
    @DisplayName("Generic pure combining interface warning W2010 fires and can be suppressed with @SuppressWarnings(\"combining-interface\")")
    void pureCombiningInterfaceWarningAndSuppression(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("combiner.mar");
        Files.writeString(file, """
                interface Readable {
                  int read();
                }
                interface Writable {
                  void write(int x);
                }
                interface ReadWrite extends Readable, Writable {}

                class SeparateImpl implements Readable, Writable {
                  @Override int read() { return 1; }
                  @Override void write(int x) {}
                }

                @SuppressWarnings("combining-interface")
                class SuppressedImpl implements Readable, Writable {
                  @Override int read() { return 2; }
                  @Override void write(int x) {}
                }

                class CombinedImpl implements ReadWrite {
                  @Override int read() { return 3; }
                  @Override void write(int x) {}
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(file, tempDir, Map.of());
        assertTrue(res.succeeded(), "Analysis should succeed with only a warning");
        List<MarProjectCompiler.FrontendIssue> issues = res.issuesByFile().getOrDefault(file.toAbsolutePath().normalize(), List.of());
        List<MarProjectCompiler.FrontendIssue> w2010 = issues.stream()
                .filter(i -> "W2010".equals(i.code()))
                .toList();
        assertEquals(1, w2010.size(), "Expected exactly 1 W2010 warning (on SeparateImpl only), got: " + w2010);
        assertTrue(w2010.getFirst().message().contains("SeparateImpl"));
        assertTrue(w2010.getFirst().message().contains("ReadWrite"));
    }
}
