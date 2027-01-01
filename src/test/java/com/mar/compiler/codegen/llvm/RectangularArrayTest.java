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

class RectangularArrayTest {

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
    @DisplayName("Rectangular arrays T[,], T[,,]: contiguous row-major layout, .buffer, .length, .rank, .dim(n), .clone(), .toArray(), for-each, generics, bounds checks, and zero ARC leaks")
    void rectangularArraysEndToEnd(@TempDir Path tempDir) throws Exception {
        String code = """
                extern long __mar_arc_live_count();

                class Cell {
                  int id;
                  string label;
                  Cell(int id, string label) {
                    this.id = id;
                    this.label = label;
                  }
                }

                <T> ulong matrixTotal(T[,] m) {
                  return m.length;
                }

                <T> T matrixCorner(T[,] m) {
                  return m[m.dim(0) - 1, m.dim(1) - 1];
                }

                int runTests() {
                  // 1. 2D POD matrix: allocation, indexing, compound assignment, row-major contiguity via .buffer
                  int[,] mat = new int[3, 4];
                  if (mat.rank != 2 || mat.dim(0) != 3 || mat.dim(1) != 4) return 1;
                  if (mat.length != 12 || mat.size() != 12 || mat.intLength() != 12) return 2;

                  for (ulong r = 0; r < mat.dim(0); r++) {
                    for (ulong c = 0; c < mat.dim(1); c++) {
                      mat[r, c] = (int) (r * 10 + c);
                    }
                  }
                  mat[2, 3] += 100;
                  if (mat[0, 0] != 0 || mat[1, 2] != 12 || mat[2, 3] != 123) return 3;

                  // Verify exact contiguous row-major layout through raw .buffer pointer
                  int* ptr = mat.buffer;
                  if (ptr[0] != 0 || ptr[6] != 12 || ptr[11] != 123) return 4;

                  // 2. Simplified for-each over matrix in row-major order (both 1-var and indexed 2-var)
                  int sum = 0;
                  ulong visited = 0;
                  for (var idx, var v : mat) {
                    if (idx == 6 && v != 12) return 5;
                    sum += v;
                    visited++;
                  }
                  // Expected: sum_{r=0..2, c=0..3} (10r + c) + 100 = 4*(0+10+20) + 3*(0+1+2+3) + 100 = 120 + 18 + 100 = 238
                  if (visited != 12 || sum != 238) return 6;

                  // 3. .clone() independence and .toArray() flat copy
                  int[,] copy = mat.clone();
                  if (copy == mat) return 7; // distinct backing buffers
                  if (copy.dim(0) != 3 || copy.dim(1) != 4 || copy[2, 3] != 123) return 8;
                  copy[2, 3] = -5;
                  if (mat[2, 3] != 123) return 9;

                  int[] flat = mat.toArray();
                  if (flat.length != 12 || flat[6] != 12 || flat[11] != 123) return 10;

                  // 4. 3D rectangular matrix T[,,]
                  long[,,] cube = new long[2, 3, 4];
                  if (cube.rank != 3 || cube.length != 24) return 11;
                  if (cube.dim(0) != 2 || cube.dim(1) != 3 || cube.dim(2) != 4) return 12;
                  cube[1, 2, 3] = 987654321;
                  if (cube.buffer[23] != 987654321 || cube[1, 2, 3] != 987654321) return 13;

                  // 5. Zero-sized axis preserves non-zero sibling dims
                  int[,] empty = new int[5, 0];
                  if (empty.dim(0) != 5 || empty.dim(1) != 0 || empty.length != 0 || empty.buffer != null) return 14;

                  // 6. ARC-managed elements (class & string) + clone + generic inference
                  Cell[,] grid = new Cell[2, 2];
                  grid[0, 0] = new Cell(1, "a" + "1");
                  grid[0, 1] = new Cell(2, "b" + "2");
                  grid[1, 0] = new Cell(3, "c" + "3");
                  grid[1, 1] = new Cell(4, "d" + "4");
                  if (matrixTotal(grid) != 4) return 15;
                  Cell corner = matrixCorner(grid);
                  if (corner.id != 4 || corner.label != "d4") return 16;

                  Cell[,] gridClone = grid.clone();
                  gridClone[1, 1] = new Cell(99, "z");
                  if (grid[1, 1].id != 4 || gridClone[1, 1].id != 99) return 17;

                  // 7. Const view conversion int[,] -> const int[,]
                  const int[,] ro = mat;
                  if (ro[1, 2] != 12) return 18;

                  // 8. Unsafe unchecked indexing
                  unsafe {
                    mat[0, 1] = 55;
                    if (mat[0, 1] != 55) return 19;
                  }

                  // 9. Runtime bounds checks on element indices and .dim(axis)
                  boolean caughtRowOob = false;
                  try {
                    var _ = mat[3, 0];
                  } catch (IndexOutOfBoundsException _) {
                    caughtRowOob = true;
                  }
                  if (!caughtRowOob) return 20;

                  boolean caughtColOob = false;
                  try {
                    var _ = mat[0, 4];
                  } catch (IndexOutOfBoundsException _) {
                    caughtColOob = true;
                  }
                  if (!caughtColOob) return 21;

                  boolean caughtAxisOob = false;
                  try {
                    var _ = mat.dim(2);
                  } catch (IndexOutOfBoundsException _) {
                    caughtAxisOob = true;
                  }
                  if (!caughtAxisOob) return 22;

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
    }

    @Test
    @DisplayName("Rectangular array semantic checks: rank mismatch (E3050), negative index literal (E3051), const mutation (E3030), and multi-index on 1D slice (E3053)")
    void rectangularArraySemanticErrors(@TempDir Path tempDir) throws Exception {
        Path badFile = tempDir.resolve("bad_rect.mar");
        Files.writeString(badFile, """
                void bad() {
                  int[,] m = new int[2, 3];
                  int a = m[0];
                  int b = m[-1, 0];
                  const int[,] ro = m;
                  ro[0, 0] = 5;
                  int[] s = new int[4];
                  int c = s[0, 1];
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(badFile, tempDir, Map.of());
        assertFalse(res.succeeded());
        List<String> codes = res.issuesByFile().getOrDefault(badFile.toAbsolutePath().normalize(), List.of())
                .stream().map(MarProjectCompiler.FrontendIssue::code).toList();
        assertTrue(codes.contains("E3050"), "Expected E3050 for rank mismatch, got: " + codes);
        assertTrue(codes.contains("E3051"), "Expected E3051 for negative index literal, got: " + codes);
        assertTrue(codes.contains("E3030"), "Expected E3030 for mutating const int[,], got: " + codes);
        assertTrue(codes.contains("E3053"), "Expected E3053 for multi-index on 1D slice, got: " + codes);
    }
}
