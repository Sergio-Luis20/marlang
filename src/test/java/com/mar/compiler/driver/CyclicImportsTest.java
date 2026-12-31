package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.lsp.MarWorkspaceService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Intra-project cyclic imports (multi-phase resolution, E2E, diagnostics, BuildCache, LSP)")
class CyclicImportsTest {

    private final ClangDriver clang = new ClangDriver();
    private final MarProjectCompiler compiler = new MarProjectCompiler();

    private Path writeFile(Path dir, String rel, String content) throws Exception {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        return p;
    }

    @Test
    @DisplayName("E2E: mutually recursive functions, cross-referencing classes/pointers, and cyclic public re-exports")
    void cyclicModulesEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path src = tempDir.resolve("src");
        writeFile(src, "model/author.mar", """
                import model.book;

                public class Author {
                    public string name;
                    public Book favorite;

                    public Author(string name) {
                        this.name = name;
                        this.favorite = null;
                    }

                    public string describeFavorite() {
                        if (favorite == null) {
                            return name + ":none";
                        }
                        return name + "->" + favorite.title;
                    }
                }

                public int isEven(int n) {
                    if (n == 0) return 1;
                    return isOdd(n - 1);
                }
                """);

        writeFile(src, "model/book.mar", """
                import model.author;

                public class Book {
                    public string title;
                    public Author author;

                    public Book(string title, Author author) {
                        this.title = title;
                        this.author = author;
                    }

                    public string summary() {
                        return title + " by " + author.name;
                    }
                }

                public int isOdd(int n) {
                    if (n == 0) return 0;
                    return isEven(n - 1);
                }
                """);

        writeFile(src, "reexp/x.mar", """
                public import reexp.y;
                public int valX() { return 10; }
                """);

        writeFile(src, "reexp/y.mar", """
                public import reexp.x;
                public int valY() { return 32; }
                """);

        Path entry = writeFile(src, "app/main.mar", """
                import mario;
                import model.author;
                import model.book;
                import reexp.x;

                int main() {
                    Author a = new Author("Ada");
                    Book b = new Book("Notes", a);
                    a.favorite = b;
                    stdout.println(a.describeFavorite() + "|" + b.summary() + "|even=" + isEven(6) + "|odd=" + isOdd(7) + "|sum=" + (valX() + valY()));
                    return 0;
                }
                """);

        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                entry, src, tempDir.resolve("cyclic_app"), LlvmNativeBackend.OptLevel.O0
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), () -> "Run failed:\n" + run.output());
        assertEquals("Ada->Notes|Notes by Ada|even=1|odd=1|sum=42", run.output().trim());
    }

    @Test
    @DisplayName("Cross-module cyclic inheritance (E2040) and cyclic by-value struct fields (E2033) are rejected cleanly")
    void rejectsIllegalCrossModuleCycles(@TempDir Path tempDir) throws Exception {
        // 1. Cross-module class inheritance cycle -> E2040
        Path d1 = tempDir.resolve("inherit_cycle");
        writeFile(d1, "a.mar", "import b; public class A extends B {}");
        writeFile(d1, "b.mar", "import a; public class B extends A {}");
        Path main1 = writeFile(d1, "main.mar", "import a; int main() { return 0; }");
        var r1 = compiler.emitIr(main1, d1);
        assertFalse(r1.succeeded(), "Cross-module cyclic inheritance must fail");
        assertTrue(r1.errors().stream().anyMatch(e -> e.contains("E2040")), () -> "Expected E2040: " + r1.errors());

        // 2. Cross-module by-value struct cycle -> E2033
        Path d2 = tempDir.resolve("struct_cycle");
        writeFile(d2, "a.mar", "import b; public struct SA { public SB b; }");
        writeFile(d2, "b.mar", "import a; public struct SB { public SA a; }");
        Path main2 = writeFile(d2, "main.mar", "import a; int main() { return 0; }");
        var r2 = compiler.emitIr(main2, d2);
        assertFalse(r2.succeeded(), "Cross-module by-value struct cycle must fail");
        assertTrue(r2.errors().stream().anyMatch(e -> e.contains("E2033")), () -> "Expected E2033: " + r2.errors());

        // 3. Cross-module pointer struct cycle is VALID!
        Path d3 = tempDir.resolve("struct_ptr_cycle");
        writeFile(d3, "a.mar", "import b; public struct NodeA { public int v; public NodeB* next; }");
        writeFile(d3, "b.mar", "import a; public struct NodeB { public int v; public NodeA* prev; }");
        Path main3 = writeFile(d3, "main.mar", "import a; import b; int main() { NodeA a = NodeA(); a.v = 1; return a.v - 1; }");
        var r3 = compiler.emitIr(main3, d3);
        assertTrue(r3.succeeded(), () -> "Cross-module pointer struct cycle should succeed: " + r3.errors());
    }

    @Test
    @DisplayName("BuildCache and LSP work seamlessly on cyclic intra-project modules")
    void buildCacheAndLspWithCyclicModules(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path fileA = writeFile(src, "a.mar", """
                import b;
                /** Returns value from A plus B. */
                public int fromA() { return 1 + fromB(); }
                public int baseA() { return 10; }
                """);
        Path fileB = writeFile(src, "b.mar", """
                import a;
                /** Returns value from B using A. */
                public int fromB() { return baseA() + 5; }
                """);
        Path entry = writeFile(src, "main.mar", """
                import a;
                int main() { return fromA(); }
                """);

        // LSP hover & Go To Definition across cyclic modules
        MarWorkspaceService ws = new MarWorkspaceService(compiler, src);
        ws.updateDocument(fileA, Files.readString(fileA));
        ws.updateDocument(fileB, Files.readString(fileB));
        ws.updateDocument(entry, Files.readString(entry));

        String hoverFromB = ws.hover(fileA, 2, 33).orElse("");
        assertTrue(hoverFromB.contains("fromB") && hoverFromB.contains("Returns value from B"),
                () -> "Unexpected hover across cycle: " + hoverFromB);

        var defOpt = ws.definition(fileA, 2, 33);
        assertTrue(defOpt.isPresent(), "Expected Go To Definition across cyclic import");
        assertEquals(fileB.toAbsolutePath().normalize(), defOpt.get().file().toAbsolutePath().normalize());

        // BuildCache incremental build on cyclic graph
        if (clang.isClangAvailable()) {
            Path cacheDir = tempDir.resolve("cache");
            MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions
                    .forRun(LlvmNativeBackend.OptLevel.O0)
                    .withCacheDir(cacheDir);
            var build1 = compiler.buildExecutable(entry, src, tempDir.resolve("out1"), null, opts);
            assertTrue(build1.succeeded(), () -> "Cached build 1 failed: " + build1.errors());
            assertEquals(16, clang.runExecutable(build1.outputExecutable()).exitCode());

            var build2 = compiler.buildExecutable(entry, src, tempDir.resolve("out2"), null, opts);
            assertTrue(build2.succeeded(), () -> "Cached build 2 failed: " + build2.errors());
            assertEquals(16, clang.runExecutable(build2.outputExecutable()).exitCode());

            // Modify B -> invalidates transitive cyclic cache keys and produces new result
            writeFile(src, "b.mar", """
                    import a;
                    public int fromB() { return baseA() + 9; }
                    """);
            var build3 = compiler.buildExecutable(entry, src, tempDir.resolve("out3"), null, opts);
            assertTrue(build3.succeeded(), () -> "Cached build 3 failed: " + build3.errors());
            assertEquals(20, clang.runExecutable(build3.outputExecutable()).exitCode());
        }
    }
}
