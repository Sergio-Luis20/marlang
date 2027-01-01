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

class DynamicChainingAndCompanionsTest {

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
    @DisplayName("DynamicValue direct chaining: nested fields, safe '?.', slice indexing, string-key indexing, mutations, JSON.parse, exceptions, and zero ARC leaks")
    void dynamicValueChainingEndToEnd(@TempDir Path tempDir) throws Exception {
        String code = """
                import json;
                extern long __mar_arc_live_count();

                extern int printf(const ubyte* fmt, object... args);

                int checkStep(const ubyte* label, long before) {
                  long after = __mar_arc_live_count();
                  if (after != before) {
                    printf("ARC_LEAK step=%s delta=%lld (before=%lld after=%lld)\n".buffer, label, after - before, before, after);
                    return 1;
                  }
                  return 0;
                }

                int runTests() {
                  int leaks = 0;

                  // 0. JSON.parse alone
                  {
                    long b0 = __mar_arc_live_count();
                    {
                      dummy d0 = JSON.parse("{\\"user\\":{\\"name\\":\\"Ana\\",\\"meta\\":{\\"score\\":42}},\\"tags\\":[\\"mar\\",\\"llvm\\"],\\"nums\\":[10,20,30],\\"users\\":[{\\"id\\":1},{\\"id\\":2}]}");
                      if ((string) d0.user.name != "Ana") return 1;
                    }
                    leaks += checkStep("0_json_parse_and_read".buffer, b0);
                  }

                  // 1-2. Nested reads & slice indexing
                  {
                    long b1 = __mar_arc_live_count();
                    {
                      dummy d = JSON.parse("{\\"user\\":{\\"name\\":\\"Ana\\",\\"meta\\":{\\"score\\":42}},\\"tags\\":[\\"mar\\",\\"llvm\\"],\\"nums\\":[10,20,30],\\"users\\":[{\\"id\\":1},{\\"id\\":2}]}");
                      string name = d.user.name;
                      if (name != "Ana") return 1;
                      long score = d.user.meta.score;
                      if (score != 42) return 2;
                      string t0 = d.tags[0];
                      string t1 = d.tags[1];
                      if (t0 != "mar" || t1 != "llvm") return 3;
                      long n2 = d.nums[2];
                      if (n2 != 30) return 4;
                      long u1Id = d.users[1].id;
                      if (u1Id != 2) return 5;
                      ulong tagLen = d.tags.length;
                      ulong nameLen = d.user.name.length;
                      if (tagLen != 2 || nameLen != 3) return 6;
                    }
                    leaks += checkStep("1_2_nested_and_slice_reads".buffer, b1);
                  }

                  // 3. Dummy literal nested .length
                  {
                    long b3 = __mar_arc_live_count();
                    {
                      dummy innerBox = { int length: 99 };
                      dummy rect = { dummy box: innerBox };
                      int boxLen = rect.box.length;
                      if (boxLen != 99) return 7;
                    }
                    leaks += checkStep("3_dummy_literal_length".buffer, b3);
                  }

                  // 4. Direct mutations on nested fields and slice elements
                  {
                    long b4 = __mar_arc_live_count();
                    {
                      dummy d = JSON.parse("{\\"user\\":{\\"name\\":\\"Ana\\",\\"meta\\":{\\"score\\":42}},\\"tags\\":[\\"mar\\",\\"llvm\\"],\\"nums\\":[10,20,30]}");
                      d.user.name = "Bia";
                      if ((string) d.user.name != "Bia") return 8;
                      d.tags[1] = "native";
                      if ((string) d.tags[1] != "native") return 9;
                      d.nums[0] = 777;
                      if ((long) d.nums[0] != 777) return 10;
                    }
                    leaks += checkStep("4_mutations".buffer, b4);
                  }

                  // 5-6. String-key indexing, reflection, safe navigation
                  {
                    long b5 = __mar_arc_live_count();
                    {
                      dummy d = JSON.parse("{\\"user\\":{\\"name\\":\\"Ana\\",\\"meta\\":{\\"score\\":42}}}");
                      if ((long) d.user["meta"]["score"] != 42) return 11;
                      if (!d.user.hasField("meta") || d.user.fieldCount != 2) return 12;
                      var missing = d.nope?.deep?.leaf;
                      if (missing != null) return 13;
                    }
                    leaks += checkStep("5_6_strkey_refl_safe".buffer, b5);
                  }

                  // 7. Chained delegate invocation
                  {
                    long b7 = __mar_arc_live_count();
                    {
                      int(int)^ inc = (int x) -> x + 5;
                      dummy mathOps = { int(int)^ addFive: inc };
                      dummy ops = { dummy math: mathOps };
                      int res = ops.math.addFive(37);
                      if (res != 42) return 14;
                    }
                    leaks += checkStep("7_delegate_call".buffer, b7);
                  }

                  // 8a. CastException on non-dummy member access
                  {
                    long b8a = __mar_arc_live_count();
                    {
                      dummy d = JSON.parse("{\\"user\\":{\\"name\\":\\"Ana\\"}}");
                      boolean caughtCast = false;
                      try {
                        var bad = d.user.name.nope;
                      } catch (CastException _) {
                        caughtCast = true;
                      }
                      if (!caughtCast) return 15;
                    }
                    leaks += checkStep("8a_cast_exception".buffer, b8a);
                  }

                  // 8b. IndexOutOfBoundsException on slice OOB
                  {
                    long b8b = __mar_arc_live_count();
                    {
                      dummy d = JSON.parse("{\\"nums\\":[10,20,30]}");
                      boolean caughtOob = false;
                      try {
                        var oob = d.nums[99];
                      } catch (IndexOutOfBoundsException _) {
                        caughtOob = true;
                      }
                      if (!caughtOob) return 16;
                    }
                    leaks += checkStep("8b_oob_exception".buffer, b8b);
                  }

                  return leaks == 0 ? 0 : 99;
                }

                int main() {
                  long baseLive = __mar_arc_live_count();
                  int r = runTests();
                  if (r != 0) return r;
                  long after = __mar_arc_live_count();
                  if (after != baseLive) {
                    printf("ARC_LEAK main delta=%lld (base=%lld after=%lld)\n".buffer, after - baseLive, baseLive, after);
                    return 99;
                  }
                  return 0;
                }
                """;
        compileAndAssertRun(tempDir, code, 0);
    }

    @Test
    @DisplayName("Companions implementing interfaces: String implements core.ReadOnlyIterable<char>, pipeline(string), forEach, boxing, and sealed numeric protocols")
    void companionsImplementsAndSealedNumerics(@TempDir Path tempDir) throws Exception {
        String code = """
                import collections;
                extern long __mar_arc_live_count();

                int countChars(ReadOnlyIterable<char> iterable) {
                  int n = 0;
                  ReadOnlyIterator<char> it = iterable.iterator();
                  while (it.hasNext()) {
                    var _ = it.next();
                    n++;
                  }
                  return n;
                }

                int runTests() {
                  string s = "Olá🚀";

                  // 1. Direct companion interface method & default forEach()
                  ReadOnlyIterator<char> it = s.iterator();
                  if (!it.hasNext() || it.next() != 'O') return 1;
                  if (!it.hasNext() || it.next() != 'l') return 2;
                  if (!it.hasNext() || it.next() != 'á') return 3;
                  if (!it.hasNext() || it.next() != '🚀') return 4;
                  if (it.hasNext()) return 5;

                  int seen = 0;
                  s.forEach((char c) -> { seen++; });
                  if (seen != 4) return 6;

                  // 2. Boxing string -> ReadOnlyIterable<char> interface
                  ReadOnlyIterable<char> boxed = s;
                  if (countChars(boxed) != 4) return 7;
                  if (countChars("abc") != 3) return 8;

                  // 3. Generic type inference & pipeline over string (T inferred as char!)
                  ArrayList<char> filtered = pipeline("a1b2c3")
                      |> filter((char c) -> c >= 'a' && c <= 'z')
                      |> collect_list;
                  if (filtered.size() != 3) return 9;
                  if (filtered[0] != 'a' || filtered[1] != 'b' || filtered[2] != 'c') return 10;

                  // 4. `is` type check with companion interface
                  if (!(s is ReadOnlyIterable<char>)) return 11;

                  return 0;
                }

                int main() {
                  long baseLive = __mar_arc_live_count();
                  int r = runTests();
                  if (r != 0) return r;
                  if (__mar_arc_live_count() != baseLive) return 99;
                  return 0;
                }
                """;
        compileAndAssertRun(tempDir, code, 0);

        Path badFile = tempDir.resolve("bad_sealed_num.mar");
        Files.writeString(badFile, """
                struct FakeNum implements Number {}
                class FakeFloat implements FloatingPoint {}
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(badFile, tempDir, Map.of());
        assertFalse(res.succeeded());
        List<String> codes = res.issuesByFile().getOrDefault(badFile.toAbsolutePath().normalize(), List.of())
                .stream().map(MarProjectCompiler.FrontendIssue::code).toList();
        assertTrue(codes.contains("E2042"), "Expected E2042 for implementing sealed numeric protocol, got: " + codes);
    }
}
