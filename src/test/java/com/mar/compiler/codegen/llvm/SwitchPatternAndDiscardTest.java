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

class SwitchPatternAndDiscardTest {

    private MarProjectCompiler.CompilationResult compileAndAssertRun(Path tempDir, String source, int expectedExit) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");
        Path file = tempDir.resolve("main.mar");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang);
        MarProjectCompiler.CompilationResult irRes = compiler.emitIr(file, tempDir, null);
        assertTrue(irRes.succeeded(), "IR generation failed:\n" + String.join("\n", irRes.errors()));

        MarProjectCompiler.CompilationResult build = compiler.buildExecutable(
                file, tempDir, tempDir.resolve("app"), null,
                MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O0).withUseCache(false)
        );
        assertTrue(build.succeeded(), "Build failed:\n" + String.join("\n", build.errors()));
        ClangDriver.ProcessResult run = clang.runExecutable(build.outputExecutable());
        assertEquals(expectedExit, run.exitCode(), "Unexpected exit code:\n" + run.output());
        return irRes;
    }

    @Test
    @DisplayName("Switch optimization: native LLVM switch i32 for int/char/enum and O(1) length+trie switch for string")
    void nativeIntAndStringTrieSwitchOptimization(@TempDir Path tempDir) throws Exception {
        String code = """
                enum Op { ADD, SUB, MUL, DIV }

                int evalInt(int x) {
                  switch (x) {
                    case 10 -> return 1;
                    case 20, 30 -> return 2;
                    case 10 -> return 999; // duplicate: first-match-wins!
                    default -> return 0;
                  }
                }

                int evalEnum(Op op) {
                  switch (op) {
                    case ADD -> return 1;
                    case SUB -> return 2;
                    case MUL -> return 3;
                    case DIV -> return 4;
                  }
                }

                int classifyWord(string s) {
                  switch (s) {
                    case "" -> return 100;
                    case "a" -> return 1;
                    case "b" -> return 2;
                    case "cat", "dog" -> return 3;
                    case "car" -> return 4;
                    case "cap" -> return 5;
                    case "hello" -> return 6;
                    case "world" -> return 7;
                    case "café" -> return 8;
                    case "cat" -> return 999; // duplicate: first-match-wins!
                    default -> return -1;
                  }
                }

                int main() {
                  if (evalInt(10) != 1) return 1;
                  if (evalInt(20) != 2 || evalInt(30) != 2) return 2;
                  if (evalInt(99) != 0) return 3;
                  if (evalEnum(Op.ADD) != 1 || evalEnum(Op.DIV) != 4) return 4;

                  if (classifyWord("") != 100) return 5;
                  if (classifyWord("a") != 1 || classifyWord("b") != 2) return 6;
                  if (classifyWord("cat") != 3 || classifyWord("dog") != 3) return 7;
                  if (classifyWord("car") != 4 || classifyWord("cap") != 5) return 8;
                  if (classifyWord("hello") != 6 || classifyWord("world") != 7) return 9;
                  if (classifyWord("café") != 8) return 10;
                  if (classifyWord("cab") != -1 || classifyWord("unknown") != -1) return 11;
                  return 0;
                }
                """;

        MarProjectCompiler.CompilationResult irRes = compileAndAssertRun(tempDir, code, 0);
        String ir = irRes.modules().getLast().llvmIr();
        assertTrue(ir.contains("switch i32 "), "Expected native LLVM 'switch i32' for int/enum:\n" + ir);
        assertTrue(ir.contains("switch i64 "), "Expected O(1) string length 'switch i64':\n" + ir);
        assertTrue(ir.contains("switch i8 "), "Expected discriminating-byte trie 'switch i8':\n" + ir);
    }

    @Test
    @DisplayName("Switch type pattern matching: sealed exhaustiveness, guards ('when'), interfaces, optionals, null, '_' binding, and zero ARC leaks")
    void switchTypePatternMatchingAndSealedExhaustiveness(@TempDir Path tempDir) throws Exception {
        String code = """
                extern long __mar_arc_live_count();

                sealed interface Shape permits Circle, Rect, Point {}

                class Circle implements Shape {
                  int r;
                  Circle(int r) { this.r = r; }
                }

                class Rect implements Shape {
                  int w;
                  int h;
                  Rect(int w, int h) { this.w = w; this.h = h; }
                }

                class Point implements Shape {}

                // Exhaustive over sealed hierarchy — NO default needed!
                int scoreShape(Shape s) {
                  switch (s) {
                    case Circle c when c.r > 10 -> return c.r * 10;
                    case Circle c -> return c.r;
                    case Rect r when r.w == r.h -> return r.w * r.w + 1;
                    case Rect r -> return r.w * r.h;
                    case Point _ -> return 7;
                  }
                }

                int classifyAny(object o) {
                  switch (o) {
                    case null -> return 0;
                    case Circle c -> return 10 + c.r;
                    case Point -> return 20; // bindingless bare type pattern
                    case Shape _ -> return 30;
                    default -> return -1;
                  }
                }

                int unwrapOpt(int? v) {
                  switch (v) {
                    case null -> return -1;
                    case int n when n < 0 -> return -n;
                    case int n -> return n;
                  }
                }

                int runScope() {
                  Shape s1 = new Circle(15);
                  Shape s2 = new Circle(4);
                  Shape s3 = new Rect(5, 5);
                  Shape s4 = new Rect(3, 7);
                  Shape s5 = new Point();

                  if (scoreShape(s1) != 150) return 1;
                  if (scoreShape(s2) != 4) return 2;
                  if (scoreShape(s3) != 26) return 3;
                  if (scoreShape(s4) != 21) return 4;
                  if (scoreShape(s5) != 7) return 5;

                  if (classifyAny(null) != 0) return 6;
                  if (classifyAny(new Circle(2)) != 12) return 7;
                  if (classifyAny(new Point()) != 20) return 8;
                  if (classifyAny(new Rect(2, 3)) != 30) return 9;

                  if (unwrapOpt(null) != -1) return 10;
                  if (unwrapOpt(-9) != 9) return 11;
                  if (unwrapOpt(42) != 42) return 12;
                  return 0;
                }

                int main() {
                  int r = runScope();
                  if (r != 0) return r;
                  if (__mar_arc_live_count() != 0) return 99;
                  return 0;
                }
                """;
        compileAndAssertRun(tempDir, code, 0);
    }

    @Test
    @DisplayName("Unnamed variable '_': locals, TWR close(), params, lambdas, simplified for, catch, pattern bindings, discard assignment, and E3098 errors")
    void unnamedDiscardVariableEverywhereAndErrors(@TempDir Path tempDir) throws Exception {
        String code = """
                int sideEffects = 0;
                int closedCount = 0;

                int bump(int delta) {
                  sideEffects += delta;
                  return sideEffects;
                }

                class Guard implements Closeable {
                  @Override
                  void close() {
                    closedCount++;
                  }
                }

                int ignoreParams(int _, int keep, string _) {
                  return keep * 2;
                }

                int main() {
                  // Multiple local '_' declarations in the same scope (no E3047 collision!)
                  int _ = bump(3);
                  var _ = bump(4);
                  const var _ = bump(5);
                  _ = bump(8); // discard assignment
                  if (sideEffects != 20) return 1;

                  // Multiple '_' parameters in function and lambda
                  if (ignoreParams(1, 21, "ignored") != 42) return 2;
                  BiFunction<int, string, int> fn = (_, _) -> 77;
                  if (fn.apply(1, "x") != 77) return 3;

                  // Simplified for loop with '_' for index or element or both
                  int[] nums = (int[]) { 10, 20, 30 };
                  int sum = 0;
                  for (var _, var n : nums) {
                    sum += n;
                  }
                  if (sum != 60) return 4;
                  int count = 0;
                  for (var _, var _ : nums) {
                    count++;
                  }
                  if (count != 3) return 5;

                  // try-with-resources with '_' still invokes close()!
                  try (var _ = new Guard(); var _ = new Guard()) {
                    bump(1);
                  }
                  if (closedCount != 2) return 6;

                  // catch with '_' (multiple catches in same function)
                  int caught = 0;
                  try {
                    throw new IllegalArgumentException("boom");
                  } catch (IllegalArgumentException _) {
                    caught++;
                  }
                  try {
                    throw new IllegalStateException("boom2");
                  } catch (IllegalStateException _) {
                    caught++;
                  }
                  if (caught != 2) return 7;

                  // Multiple `is Tipo _` in same scope without E3047
                  object g1 = new Guard();
                  object g2 = new Guard();
                  if (!(g1 is Guard _ && g2 is Guard _)) return 8;

                  return 0;
                }
                """;
        compileAndAssertRun(tempDir, code, 0);

        // Semantic error checks: reading '_' or compound assignment '_ += 1' or global '_'
        Path badFile = tempDir.resolve("bad_discard.mar");
        Files.writeString(badFile, """
                int _ = 1;
                int bad() {
                  int _ = 10;
                  _ += 5;
                  return _;
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(badFile, tempDir, Map.of());
        assertFalse(res.succeeded());
        List<String> codes = res.issuesByFile().getOrDefault(badFile.toAbsolutePath().normalize(), List.of())
                .stream().map(MarProjectCompiler.FrontendIssue::code).toList();
        assertTrue(codes.contains("E2075"), "Expected E2075 for global '_', got: " + codes);
        assertTrue(codes.contains("E3098"), "Expected E3098 for referencing/compound-assigning '_', got: " + codes);
    }
}
