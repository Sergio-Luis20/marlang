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

    @Test
    @DisplayName("E2E: diamond reexports resolve the same declaration through multiple paths")
    void diamondPublicReexports(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path src = tempDir.resolve("src");

        writeMar(src, "core.mar", """
            public class Token {
                public int value;
                public Token(int value) {
                    this.value = value;
                }
            }

            public int answer() {
                return 42;
            }
            """);

        writeMar(src, "left.mar", """
            public import core;
            """);

        writeMar(src, "right.mar", """
            public import core;
            """);

        writeMar(src, "facade.mar", """
            public import left;
            public import right;
            """);

        Path app = writeMar(src, "app.mar", """
            import facade;
            import left as l;
            import right as r;

            int main() {
                Token a = new Token(answer());
                l.Token b = a;
                r.Token c = b;

                if (!(a === b) || !(b === c)) return 1;
                if (a.value != 42) return 2;
                if (l.answer() != r.answer()) return 3;
                return 0;
            }
            """);

        Path exe = tempDir.resolve("diamond_reexports");
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                app, src, exe, LlvmNativeBackend.OptLevel.O2
        );

        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }

    @Test
    @DisplayName("E2E: repeated imports and aliases preserve declaration identity")
    void duplicateImportsAndAliases(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path src = tempDir.resolve("src");

        writeMar(src, "lib/math.mar", """
            public int twice(int x) {
                return x * 2;
            }
            """);

        writeMar(src, "facade.mar", """
            public import lib.math.twice as doubleValue;
            """);

        Path app = writeMar(src, "app.mar", """
            import lib.math;
            import lib.math;
            import lib.math as m;
            import facade;

            int main() {
                if (twice(21) != 42) return 1;
                if (m.twice(21) != 42) return 2;
                if (doubleValue(21) != 42) return 3;
                return 0;
            }
            """);

        Path exe = tempDir.resolve("duplicate_imports");
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                app, src, exe, LlvmNativeBackend.OptLevel.O2
        );

        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());

        assertTrue(
                res.modules().stream()
                        .filter(m -> "app".equals(m.moduleId().qualifiedName()))
                        .flatMap(m -> m.model().diagnostics().warnings().stream())
                        .anyMatch(w -> "W2101".equals(w.code())),
                "Expected redundant import warning W2101"
        );
    }

    @Test
    @DisplayName("Diagnostics: ordinary cyclic imports terminate with a diagnostic")
    void cyclicImportsRejected(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");

        writeMar(src, "a.mar", """
            import b;
            public int aValue() { return 1; }
            """);

        writeMar(src, "b.mar", """
            import a;
            public int bValue() { return 2; }
            """);

        Path app = writeMar(src, "app.mar", """
            import a;
            int main() { return aValue(); }
            """);

        MarProjectCompiler.CompilationResult res = compiler.emitIr(app, src);

        assertFalse(res.succeeded(), "Ordinary cyclic imports must be rejected");
        assertTrue(
                res.errors().stream().anyMatch(e -> e.contains("Circular import")),
                () -> "Expected circular import diagnostic: " + res.errors()
        );
    }

    @Test
    @DisplayName("Diagnostics: cyclic public reexports terminate without recursion overflow")
    void cyclicPublicReexports(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");

        writeMar(src, "a.mar", """
            public import b;
            public int aValue() { return 1; }
            """);

        writeMar(src, "b.mar", """
            public import c;
            public int bValue() { return 2; }
            """);

        writeMar(src, "c.mar", """
            public import a;
            public int cValue() { return 3; }
            """);

        Path app = writeMar(src, "app.mar", """
            import a;
            int main() { return aValue(); }
            """);

        MarProjectCompiler.CompilationResult res = compiler.emitIr(app, src);

        assertFalse(res.succeeded(), "Cyclic reexports must be rejected");
        assertTrue(
                res.errors().stream().anyMatch(e -> e.contains("Circular import")),
                () -> "Expected circular import diagnostic: " + res.errors()
        );
    }

    @Test
    @DisplayName("Diagnostics: distinct declarations with the same reexported name (function, variable, type)")
    void conflictingPublicReexports(@TempDir Path tempDir) throws Exception {
        // 1. Conflicting re-exported functions
        Path fnSrc = tempDir.resolve("fn_conflict");
        writeMar(fnSrc, "left.mar", """
            public int value() { return 1; }
            """);
        writeMar(fnSrc, "right.mar", """
            public int value() { return 2; }
            """);
        writeMar(fnSrc, "facade.mar", """
            public import left;
            public import right;
            """);
        Path fnApp = writeMar(fnSrc, "app.mar", """
            import facade;
            int main() { return value(); }
            """);
        MarProjectCompiler.CompilationResult fnRes = compiler.emitIr(fnApp, fnSrc);
        assertFalse(fnRes.succeeded(), "Conflicting re-exported functions must not silently collapse");

        // 2. Conflicting re-exported variables
        Path varSrc = tempDir.resolve("var_conflict");
        writeMar(varSrc, "left.mar", """
            public int SHARED = 1;
            """);
        writeMar(varSrc, "right.mar", """
            public int SHARED = 2;
            """);
        writeMar(varSrc, "facade.mar", """
            public import left;
            public import right;
            """);
        Path varApp = writeMar(varSrc, "app.mar", """
            import facade;
            int main() { return SHARED; }
            """);
        MarProjectCompiler.CompilationResult varRes = compiler.emitIr(varApp, varSrc);
        assertFalse(varRes.succeeded(), "Conflicting re-exported variables must not silently collapse");

        // 3. Conflicting re-exported types
        Path typeSrc = tempDir.resolve("type_conflict");
        writeMar(typeSrc, "left.mar", """
            public class Dup {
                public int a = 1;
            }
            """);
        writeMar(typeSrc, "right.mar", """
            public class Dup {
                public int b = 2;
            }
            """);
        writeMar(typeSrc, "facade.mar", """
            public import left;
            public import right;
            """);
        Path typeApp = writeMar(typeSrc, "app.mar", """
            import facade;
            int main() {
                Dup d = new Dup();
                return d != null ? 0 : 1;
            }
            """);
        MarProjectCompiler.CompilationResult typeRes = compiler.emitIr(typeApp, typeSrc);
        assertFalse(typeRes.succeeded(), "Conflicting re-exported types must not silently collapse");
    }

    @Test
    @DisplayName("E2E: polymorphic dummy clone across module boundaries")
    void dummyCloneAcrossModules(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path src = tempDir.resolve("src");

        writeMar(src, "model.mar", """
            public class Payload {
                public string label;
                public Payload(string label) {
                    this.label = label;
                }
            }

            public dummy Base {
                string name;
                Payload payload;
            }

            public dummy Derived extends Base {
                int level;
                string role;
            }
            """);

        writeMar(src, "service.mar", """
            import model;

            public Base duplicate(Base value) {
                return value.clone();
            }

            public dummy duplicateOpaque(dummy value) {
                return value.clone();
            }
            """);

        Path app = writeMar(src, "app.mar", """
            import model;
            import service;

            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            int main() {
                {
                    Payload p = new Payload("managed-" + 1);
                    Derived original = {
                        name: "base",
                        payload: p,
                        level: 42,
                        role: "admin"
                    }

                    Base copy = duplicate(original);
                    if (copy === original) return 1;
                    if (!(copy is Derived)) return 2;

                    Derived derived = (Derived) copy;
                    if (derived.level != 42 || derived.role != "admin") return 3;
                    if (!(derived.payload === p)) return 4;

                    derived.level = 7;
                    derived.name = "changed";
                    if (original.level != 42 || original.name != "base") return 5;

                    dummy opaque = duplicateOpaque(original);
                    if (!(opaque is Derived)) return 6;
                    if (opaque === original || opaque === copy) return 7;
                    if (!opaque.sameSchema(original)) return 8;
                }

                if (__mar_arc_live_count() != 0) return 9;
                if (__mar_arc_header_count() != 0) return 10;
                return 0;
            }
            """);

        Path exe = tempDir.resolve("dummy_clone_modules");
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                app, src, exe, LlvmNativeBackend.OptLevel.O2
        );

        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }
}
