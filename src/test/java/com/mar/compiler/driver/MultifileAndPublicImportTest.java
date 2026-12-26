package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end and diagnostic tests for Stage 14e-2:
 * - Multifile logical modules via contextual {@code import child} / {@code import parent}
 *   (bidirectional handshake, sibling and same-dir wildcard {@code import child dir.*},
 *   shared {@code private} visibility, mutual references across parts without cycle errors,
 *   shared imports + redundant import warning {@code W2101}, blocking direct child imports {@code E2112}
 *   and unreciprocated handshakes {@code E2113}/{@code E2114}, preserving {@code child}/{@code parent}
 *   as normal identifiers);
 * - {@code public import} transitive re-exports (whole module, wildcard, single symbol with {@code as} alias,
 *   both unqualified and qualified access {@code facade.Sym}, respecting {@code internal} visibility boundaries).
 */
class MultifileAndPublicImportTest {

    private final ClangDriver clang = new ClangDriver();
    private final MarProjectCompiler compiler = new MarProjectCompiler();

    private static Path writeMar(Path root, String relativePath, String content) throws Exception {
        Path p = root.resolve(relativePath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    @Test
    @DisplayName("E2E: Multifile logical module (import child / import parent, shared private, mutual refs, shared imports + W2101, child/parent as identifiers)")
    void multifileLogicalModuleEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path src = tempDir.resolve("src");

        writeMar(src, "util/math.mar", """
                public int triple(int x) {
                    return x * 3;
                }
                """);

        writeMar(src, "mario.mar", """
                import child mario.*;
                import util.math;

                private int secretSeed = 7;

                public int readAndTransform(int v) {
                    Reader r = new Reader(v);
                    return r.compute();
                }
                """);

        writeMar(src, "mario/reader.mar", """
                import parent mario;
                import util.math;

                public class Reader {
                    public int child;
                    public int parent;

                    public Reader(int v) {
                        this.child = v;
                        this.parent = secretSeed;
                    }

                    public int compute() {
                        return formatScore(triple(this.child) + this.parent);
                    }
                }
                """);

        writeMar(src, "mario/writer.mar", """
                import parent mario;

                private int formatScore(int raw) {
                    Reader check = new Reader(1);
                    return raw + check.child + secretSeed;
                }
                """);

        writeMar(src, "pkg/pkg.mar", """
                import child pkg.*;

                public int baseVal() {
                    return extraVal() + 10;
                }
                """);

        writeMar(src, "pkg/extra.mar", """
                import parent pkg.pkg;

                private int extraVal() {
                    return 32;
                }
                """);

        Path app = writeMar(src, "app.mar", """
                import mario;
                import pkg.*;

                int main() {
                    int r1 = readAndTransform(10);
                    if (r1 != 45) return 1;

                    Reader rd = new Reader(4);
                    if (rd.child != 4 || rd.parent != 7) return 2;

                    if (baseVal() != 42) return 3;

                    return 0;
                }
                """);

        Path exe = tempDir.resolve("multifile_app");
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                app, src, exe, LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        var marioMod = res.modules().stream()
                .filter(m -> "mario".equals(m.moduleId().qualifiedName()))
                .findFirst()
                .orElseThrow();
        assertTrue(
                marioMod.model().diagnostics().warnings().stream().anyMatch(w -> "W2101".equals(w.code())),
                "Expected W2101 redundant import warning on mario: " + marioMod.model().diagnostics().warnings()
        );

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }

    @Test
    @DisplayName("E2E: public import transitive chains (whole module, wildcard, aliased symbol, qualified access, internal isolation)")
    void publicImportEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path src = tempDir.resolve("src");

        writeMar(src, "core/leaf.mar", """
                public struct Vec {
                    public int x;
                    public int y;
                    public Vec(int x, int y) {
                        this.x = x;
                        this.y = y;
                    }
                    public int sum() {
                        return this.x + this.y;
                    }
                }

                public int leafAdd(int a, int b) {
                    return a + b;
                }

                public int LEAF_CONST = 100;

                internal int internalSecret() {
                    return 999;
                }
                """);

        writeMar(src, "core/extra.mar", """
                public int extraMul(int a, int b) {
                    return a * b;
                }
                """);

        writeMar(src, "core/bundle.mar", """
                public import core.leaf;
                public import core.extra.extraMul as multiply;
                """);

        writeMar(src, "facade.mar", """
                public import core.bundle;
                """);

        Path app = writeMar(src, "app.mar", """
                import facade;
                import facade as f;

                int main() {
                    Vec v1 = Vec(10, 32);
                    f.Vec v2 = f.Vec(20, 22);
                    if (v1.sum() != 42 || v2.sum() != 42) return 1;
                    if (leafAdd(15, 27) != 42) return 2;
                    if (f.leafAdd(15, 27) != 42) return 3;
                    if (multiply(6, 7) != 42) return 4;
                    if (f.multiply(6, 7) != 42) return 5;
                    if (LEAF_CONST != 100 || f.LEAF_CONST != 100) return 6;
                    return 0;
                }
                """);

        Path exe = tempDir.resolve("public_import_app");
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                app, src, exe, LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());

        Path badApp = writeMar(src, "bad_app.mar", """
                import facade;
                int main() {
                    return internalSecret();
                }
                """);
        MarProjectCompiler.CompilationResult badRes = compiler.emitIr(badApp, src);
        assertFalse(badRes.succeeded(), "internal symbol from core.leaf must not leak through public import to outer module");
    }

    @Test
    @DisplayName("Diagnostics: enforce bidirectional child/parent handshake (E2112, E2113, E2114)")
    void handshakeValidationErrors(@TempDir Path tempDir) throws Exception {
        Path src1 = tempDir.resolve("case1");
        writeMar(src1, "a/a.mar", """
                import child a.b;
                public int root() { return 1; }
                """);
        writeMar(src1, "a/b.mar", """
                import parent a.a;
                public int part() { return 2; }
                """);
        Path app1 = writeMar(src1, "app.mar", """
                import a.b;
                int main() { return part(); }
                """);
        MarProjectCompiler.CompilationResult r1 = compiler.emitIr(app1, src1);
        assertFalse(r1.succeeded());
        assertTrue(r1.errors().stream().anyMatch(e -> e.contains("E2112")), "Expected E2112, got: " + r1.errors());

        Path src2 = tempDir.resolve("case2");
        writeMar(src2, "a/a.mar", """
                import child a.b;
                public int root() { return 1; }
                """);
        writeMar(src2, "a/b.mar", """
                public int part() { return 2; }
                """);
        Path app2 = writeMar(src2, "app.mar", """
                import a.a;
                int main() { return root(); }
                """);
        MarProjectCompiler.CompilationResult r2 = compiler.emitIr(app2, src2);
        assertFalse(r2.succeeded());
        assertTrue(r2.errors().stream().anyMatch(e -> e.contains("E2113")), "Expected E2113, got: " + r2.errors());

        Path src3 = tempDir.resolve("case3");
        writeMar(src3, "a/a.mar", """
                public int root() { return 1; }
                """);
        Path rogue = writeMar(src3, "a/rogue.mar", """
                import parent a.a;
                public int hack() { return 9; }
                """);
        MarProjectCompiler.CompilationResult r3 = compiler.emitIr(rogue, src3);
        assertFalse(r3.succeeded());
        assertTrue(r3.errors().stream().anyMatch(e -> e.contains("E2114")), "Expected E2114, got: " + r3.errors());
    }
}
