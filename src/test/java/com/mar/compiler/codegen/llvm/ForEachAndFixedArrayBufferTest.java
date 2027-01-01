package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.driver.StdlibResolver;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end and semantic tests for simplified {@code for} loops:
 * <ul>
 *   <li>{@code for (Type t : u)} and {@code for (ulong i, Type t : u)} (including {@code var} / {@code const});</li>
 *   <li>Zero-copy lowering over {@code T[]}, {@code Slice<T>}, fixed arrays {@code T[N]} and {@code T[M][N]};</li>
 *   <li>Zero-copy UTF-8 {@code char} iteration over {@code string} (ASCII, Latin, CJK, 4-byte emoji);</li>
 *   <li>Protocol iteration over {@code ReadOnlyIterable<T>} / {@code ArrayList} / {@code HashMap} / custom struct &amp; class iterators;</li>
 *   <li>{@code break}, {@code continue}, labeled nested loops, lambda captures, zero ARC leaks, and {@code async}/{@code await};</li>
 *   <li>Fixed-size array {@code .buffer} pointer decay (1D, 2D matrix, and {@code const} preservation).</li>
 * </ul>
 */
class ForEachAndFixedArrayBufferTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel check(String source) throws Exception {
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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    private ClangDriver.ProcessResult compileProjectWithStdlibAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Path srcFile = tempDir.resolve(name + ".mar");
        Files.writeString(srcFile, source);
        Path exe = tempDir.resolve(name);
        Path cacheDir = tempDir.resolve("cache");
        Files.createDirectories(cacheDir);
        Path stdlib = StdlibResolver.resolve(null, Path.of("").toAbsolutePath())
                .orElseThrow(() -> new IllegalStateException("marstdlib not found"));

        MarProjectCompiler compiler = new MarProjectCompiler(
                TargetLayout.DEFAULT_64BIT,
                nativeBackend,
                clang,
                stdlib
        );
        MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions
                .forRun(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(cacheDir)
                .withVerifyIr(true);
        MarProjectCompiler.CompilationResult build = compiler.buildExecutable(
                srcFile, tempDir, exe, null, options
        );
        assertTrue(build.succeeded(), () -> "Project compilation failed:\n" + String.join("\n", build.errors()));
        return clang.runExecutable(build.outputExecutable());
    }

    @Test
    @DisplayName("E2E: simplified for over T[], Slice<T>, T[N], T[M][N], string UTF-8, labels, closures & FixedArray.buffer")
    void forEachCoreAndFixedArrayBufferEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                int[3] makeFixed() {
                    int[3] out = { 10, 20, 30 };
                    return out;
                }

                struct CounterIter {
                    public int cur;
                    public int end;

                    public CounterIter(int cur, int end) {
                        this.cur = cur;
                        this.end = end;
                    }

                    public boolean hasNext() {
                        return cur < end;
                    }

                    public int next() {
                        int v = cur;
                        cur = cur + 1;
                        return v;
                    }
                }

                struct CounterRange {
                    public int start;
                    public int end;

                    public CounterRange(int start, int end) {
                        this.start = start;
                        this.end = end;
                    }

                    public CounterIter iterator() {
                        return CounterIter(start, end);
                    }
                }

                int main() {
                    {
                        // 1. Dynamic slice T[] (simple + indexed + var + const)
                        int[] nums = (int[]) { 2, 4, 6, 8 };
                        int sum = 0;
                        for (int n : nums) {
                            sum += n;
                        }
                        if (sum != 20) return 1;

                        ulong weighted = 0ul;
                        for (ulong i, const var n : nums) {
                            weighted += (i + 1ul) * (ulong) n;
                        }
                        if (weighted != 60ul) return 2; // 1*2 + 2*4 + 3*6 + 4*8 = 60

                        // 2. Slice<T> view
                        Slice<int> sub = nums[1..3];
                        int subSum = 0;
                        for (var i, var v : sub) {
                            subSum += (int) i * 100 + v;
                        }
                        if (subSum != 110) return 3; // (0+4) + (100+6)

                        // 3. Fixed array T[N] (lvalue + rvalue) & .buffer decay
                        int[4] fx = { 1, 3, 5, 7 };
                        int fxSum = 0;
                        for (var x : fx) {
                            fxSum += x;
                        }
                        if (fxSum != 16) return 4;

                        unsafe {
                            int* p = fx.buffer;
                            p[2] = 50;
                        }
                        if (fx[2] != 50) return 5;

                        int rvalSum = 0;
                        for (var i, int v : makeFixed()) {
                            rvalSum += (int) i + v;
                        }
                        if (rvalSum != 63) return 6; // (0+10)+(1+20)+(2+30)

                        // 4. 2D fixed matrix T[M][N]: nested for-each + .buffer pointer decay
                        int[2][3] mat = { { 1, 2, 3 }, { 4, 5, 6 } };
                        int matSum = 0;
                        for (var row : mat) {
                            for (var cell : row) {
                                matSum += cell;
                            }
                        }
                        if (matSum != 21) return 7;

                        unsafe {
                            int[3]* rowPtr = mat.buffer;
                            if (rowPtr[1][2] != 6) return 8;
                            int* flat = (int*) mat.buffer;
                            flat[5] = 99;
                        }
                        if (mat[1][2] != 99) return 9;

                        const int[2] cfx = { 7, 8 };
                        unsafe {
                            const int* cp = cfx.buffer;
                            if (cp[0] != 7 || cp[1] != 8) return 10;
                        }

                        // 5. Zero-copy UTF-8 string iteration -> var infers char, i is character index
                        string text = "Ação🚀";
                        ulong charCount = 0ul;
                        uint cpSum = 0u32;
                        for (var i, var ch : text) {
                            if (i != charCount) return 11;
                            if (i == 0ul && ch != 'A') return 12;
                            if (i == 1ul && ch != 'ç') return 13;
                            if (i == 2ul && ch != 'ã') return 14;
                            if (i == 3ul && ch != 'o') return 15;
                            if (i == 4ul && ch != '🚀') return 16;
                            cpSum += (uint) ch;
                            charCount++;
                        }
                        if (charCount != 5ul) return 17;

                        // Empty string must not execute loop body
                        int emptyHit = 0;
                        for (var c : "") {
                            emptyHit++;
                        }
                        if (emptyHit != 0) return 18;

                        // 6. Custom value-type struct iterable (zero heap alloc) + break/continue/labels
                        int rangeSum = 0;
                        outer: for (var r : CounterRange(0, 4)) {
                            for (var c : CounterRange(0, 4)) {
                                if (c == 1) continue;
                                if (r == 2 && c == 2) break outer;
                                rangeSum += r * 10 + c;
                            }
                        }
                        // r=0: c=0,2,3 -> 0+2+3=5; r=1: c=0,2,3 -> 10+12+13=35; r=2: c=0 -> 20; total = 60
                        if (rangeSum != 60) return 19;

                        // 7. Managed string[] ARC retention & lambda per-iteration capture
                        string[] words = (string[]) { "um", "dois", "tres" };
                        int()^[] fns = new int()^[3];
                        for (ulong i, var w : words) {
                            fns[i] = () -> (int) w.length + (int) i;
                        }
                        if (fns[0]() != 2) return 20; // 2 + 0
                        if (fns[1]() != 5) return 21; // 4 + 1
                        if (fns[2]() != 6) return 22; // 4 + 2
                    }

                    if (__mar_arc_live_count() != 0l) return 23;
                    if (__mar_arc_header_count() != 0l) return 24;
                    return 0;
                }
                """;

        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "foreach_core_and_buffer");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: simplified for over stdlib collections (ArrayList, HashMap, Pipeline) and async/await inside body")
    void forEachStdlibCollectionsAndAsyncAwait(@TempDir Path tempDir) throws Exception {
        String source = """
                import collections;
                import concurrent;
                import mario;

                async int addOneAsync(int x) {
                    return x + 1;
                }

                async int sumAsync(ArrayList<int> list, string tag) {
                    int total = 0;
                    for (var i, var v : list) {
                        int inc = await addOneAsync(v);
                        total += inc + (int) i;
                    }
                    for (var ch : tag) {
                        int one = await addOneAsync((int) ch);
                        total += one;
                    }
                    return total;
                }

                int main() {
                    ArrayList<string> list = new ArrayList<string>();
                    list.add("alpha");
                    list.add("beta");
                    list.add("gamma");

                    ulong totalLen = 0ul;
                    for (var i, var item : list) {
                        totalLen += item.length + i;
                    }
                    if (totalLen != 17ul) return 1; // (5+0) + (4+1) + (5+2) = 17

                    // Iterate via ReadOnlyIterable<string> interface
                    ReadOnlyIterable<string> ro = list;
                    int count = 0;
                    for (string s : ro) {
                        if (s.length > 0ul) count++;
                    }
                    if (count != 3) return 2;

                    // Iterate over HashMap entries
                    HashMap<string, int> map = new HashMap<string, int>();
                    map.put("a", 10);
                    map.put("b", 25);
                    int mapSum = 0;
                    for (var entry : map) {
                        mapSum += entry.value;
                    }
                    if (mapSum != 35) return 3;

                    // Iterate over lazy Pipeline<T>
                    int pipeSum = 0;
                    for (var v : range(1l, 5l)) {
                        pipeSum += (int) v;
                    }
                    if (pipeSum != 10) return 4; // 1+2+3+4

                    // Async/await inside for-each over both ArrayList and string
                    ArrayList<int> nums = new ArrayList<int>();
                    nums.add(10);
                    nums.add(20);
                    nums.add(30);
                    try (AsyncRuntime rt = new AsyncRuntime(2ul)) {
                        TaskHandle<int> h = rt.spawn<int>(sumAsync(nums, "AB"));
                        // list: (11+0) + (21+1) + (31+2) = 66; "AB": (66) + (67) = 133 -> 199
                        if (h.blockGet() != 199) return 5;
                    }
                    return 0;
                }
                """;

        ClangDriver.ProcessResult res = compileProjectWithStdlibAndRun(source, tempDir, "foreach_stdlib_async");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: simplified for rejects non-iterable types, incompatible element/index types, and mutating const element")
    void forEachSemanticDiagnostics() throws Exception {
        SemanticModel m1 = check("""
                void test() {
                    int x = 42;
                    for (var v : x) { }
                }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E3053".equals(d.code())),
                "Expected E3053 for non-iterable int: " + m1.diagnostics().errors());

        SemanticModel m2 = check("""
                void test() {
                    int[] arr = new int[2];
                    for (string s : arr) { }
                }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())),
                "Expected E3048 for incompatible element type: " + m2.diagnostics().errors());

        SemanticModel m3 = check("""
                void test() {
                    int[] arr = new int[2];
                    for (string i, int v : arr) { }
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())),
                "Expected E3048 for non-integer index type: " + m3.diagnostics().errors());

        SemanticModel m4 = check("""
                void test() {
                    int[] arr = new int[2];
                    for (const var v : arr) {
                        v = 10;
                    }
                }
                """);
        assertTrue(m4.diagnostics().hasErrors(), "Expected error mutating const loop variable");

        SemanticModel m5 = check("""
                void test() {
                    int[]? maybeArr = null;
                    for (var v : maybeArr) { }
                }
                """);
        assertTrue(m5.diagnostics().errors().stream().anyMatch(d -> "E3065".equals(d.code())),
                "Expected E3065 for optional iterable: " + m5.diagnostics().errors());
    }
}
