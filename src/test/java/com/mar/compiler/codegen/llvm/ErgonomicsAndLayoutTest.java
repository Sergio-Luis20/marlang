package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ErgonomicsAndLayoutTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("Semantic diagnostics: pack restrictions, const/weak parameter checks, and raw pointer open-end slice")
    void semanticDiagnosticsForEtapa6() throws Exception {
        // pack forbidden on variables, functions, fields, interfaces, enums, parameters
        assertTrue(analyze("pack int x = 1;").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));
        assertTrue(analyze("pack void f() {}").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));
        assertTrue(analyze("pack interface I {}").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));
        assertTrue(analyze("pack enum E { A }").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));
        assertTrue(analyze("struct S { pack int x; }").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));
        assertTrue(analyze("void f(pack int x) {}").diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));

        // Mismatched pack in class inheritance
        SemanticModel mPackMismatch = analyze("""
                pack class A { int x; }
                class B extends A { byte y; }
                """);
        assertTrue(mPackMismatch.diagnostics().errors().stream().anyMatch(d -> "E2030".equals(d.code())));

        // const parameter cannot be reassigned or addressed
        SemanticModel mConstParam = analyze("void f(const int x) { x = 2; }");
        assertTrue(mConstParam.diagnostics().errors().stream().anyMatch(d -> "E3030".equals(d.code())));

        // weak parameter requires ARC ref type
        SemanticModel mWeakParam = analyze("void f(weak int x) {}");
        assertTrue(mWeakParam.diagnostics().errors().stream().anyMatch(d -> "E3045".equals(d.code())));

        // Raw pointer slice without end bound -> E3052
        SemanticModel mPtrSlice = analyze("void f(int* p) { int[] s = p[1..]; }");
        assertTrue(mPtrSlice.diagnostics().errors().stream().anyMatch(d -> "E3052".equals(d.code())));

        // Unknown primitive static member -> E3066
        SemanticModel mPrimUnknown = analyze("void f() { int x = int.NOPE; }");
        assertTrue(mPrimUnknown.diagnostics().errors().stream().anyMatch(d -> "E3066".equals(d.code())));
    }

    @Test
    @DisplayName("E2E: pack structs/classes (size & unaligned access), optional slice bounds, sizeof(expr), const/weak params, and primitive static members")
    void packSlicesSizeofParamsAndPrimitiveStaticsE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                struct Normal {
                    byte a;
                    int b;
                    byte c;
                }

                pack struct Packed {
                    byte a;
                    int b;
                    byte c;
                }

                pack class PackedNode {
                    public byte tag;
                    public long id;
                    public PackedNode(byte t, long i) {
                        this.tag = t;
                        this.id = i;
                    }
                }

                int addConst(const int a, const int b) {
                    return a + b;
                }

                long readWeak(weak PackedNode n) {
                    return n != null ? n.id : -1L;
                }

                int sideEffect(int* counter) {
                    (*counter)++;
                    return 99;
                }

                int main() {
                    // 1. pack struct layout & unaligned reads/writes
                    Packed p = Packed();
                    p.a = 7;
                    p.b = 123456;
                    p.c = 9;
                    p.b += 4;
                    ulong normSz = sizeof(Normal); // 12
                    ulong packSz = sizeof(Packed); // 6

                    PackedNode node = new PackedNode(5, 9876543210L);
                    long nid = readWeak(node);

                    // 2. sizeof(expr) with zero side-effect evaluation
                    int counter = 0;
                    ulong szVar = sizeof(p);                        // 6
                    ulong szExpr = sizeof(sideEffect(&counter));    // 4 (does NOT call sideEffect!)
                    ulong szField = sizeof(p.b);                    // 4

                    // 3. Optional slice bounds: arr[..3], arr[2..], arr[..], ptr[..2]
                    int[] arr = int[5];
                    for (int i = 0; i < 5; i++) {
                        arr[i] = (i + 1) * 10; // 10, 20, 30, 40, 50
                    }
                    Slice<int> head = arr[..3];  // 10, 20, 30
                    Slice<int> tail = arr[2..];  // 30, 40, 50
                    Slice<int> all = arr[..];    // len 5
                    int* rawPtr = arr.buffer;
                    Slice<int> fromPtr = rawPtr[..2]; // 10, 20
                    int sliceSum = head[0] + head[2] + tail[0] + tail[2] + fromPtr[1]; // 10+30+30+50+20 = 140

                    // 4. const parameter
                    int cSum = addConst(15, 27); // 42

                    // 5. Primitive static constants & methods
                    int imax = int.MAX_VALUE;
                    int imin = int.MIN_VALUE;
                    byte bmax = byte.MAX_VALUE;
                    ubyte ubmax = ubyte.MAX_VALUE;
                    int parsedI = int.parse("-12345");
                    ulong parsedU = ulong.parse("18446744073709551615");
                    double parsedD = double.parse("3.5");
                    boolean parsedB = boolean.parse("true");

                    double nan = double.NaN;
                    double inf = double.INFINITY;
                    double ninf = double.NEGATIVE_INFINITY;
                    int flChecks = (double.isNaN(nan) ? 1 : 0)
                            + (double.isInfinite(inf) ? 2 : 0)
                            + (double.isInfinite(ninf) ? 4 : 0)
                            + (double.isFinite(parsedD) ? 8 : 0)
                            + (double.isFinite(inf) ? 16 : 0)
                            + (double.isFinite(nan) ? 32 : 0); // 1+2+4+8 = 15

                    printf(c"pack=%llu|%llu|%d|%d|%d|%lld\\nsizeof=%llu|%llu|%llu|cnt=%d\\nslice=%llu|%llu|%llu|%d|const=%d\\nprim=%d|%d|%d|%u|%d|%llu|%g|%d|fl=%d\\n",
                            normSz, packSz, (int)p.a, p.b, (int)p.c, nid,
                            szVar, szExpr, szField, counter,
                            head.length, tail.length, all.length, sliceSum, cSum,
                            imax, imin, (int)bmax, (uint)ubmax, parsedI, parsedU, parsedD, parsedB ? 1 : 0, flChecks);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "ergonomics_e6");
        assertEquals(0, run.exitCode());
        assertEquals(
                "pack=12|6|7|123460|9|9876543210\n"
                        + "sizeof=6|4|4|cnt=0\n"
                        + "slice=3|3|5|140|const=42\n"
                        + "prim=2147483647|-2147483648|127|255|-12345|18446744073709551615|3.5|1|fl=15\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("E2E multi-module: pipeline '|>' with imported functions, imported function vars, generic functions, and module-qualified calls")
    void pipelineWithImportedSymbolsE2E(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcRoot = tempDir.resolve("src");
        Path outDir = tempDir.resolve("out");
        Files.createDirectories(srcRoot);
        Files.createDirectories(outDir);

        Files.writeString(srcRoot.resolve("ops.mar"), """
                public int dbl(int x) { return x * 2; }
                public int add(int a, int b) { return a + b; }
                public <T> T identity(T v) { return v; }
                public int(int) incFn = inc_impl;
                private int inc_impl(int x) { return x + 1; }
                """);

        Files.writeString(srcRoot.resolve("main.mar"), """
                import ops;
                import ops as m;

                extern int printf(byte* fmt, object... args);

                int main() {
                    int r1 = 5 |> dbl |> add(3) |> incFn |> identity;      // (5*2 + 3) + 1 = 14
                    int r2 = 4 |> m.dbl |> m.add(10) |> m.identity;        // 4*2 + 10 = 18
                    printf(c"%d|%d\\n", r1, r2);
                    return 0;
                }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult result = compiler.buildExecutable(
                srcRoot.resolve("main.mar"),
                srcRoot,
                outDir.resolve("pipe_app"),
                LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(result.succeeded(), () -> "Project compile failed: " + result.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(result.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("14|18\n", normalizeNewlines(run.output()));
    }
}