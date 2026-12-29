package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LlvmCodeGeneratorTest {

    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();
    private final ClangDriver clang = new ClangDriver();

    private String emitIr(String source) throws Exception {
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(source)) {
            List<Token> tokens = lexer.getTokens();
            stmts = new Parser(tokens).parseStatements(t -> !t.isAtEnd());
        }
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(
                model.hasErrors(),
                () -> "Semantic errors: " + model.diagnostics().errors().stream().map(SemanticDiagnostic::format).toList()
        );
        return new LlvmCodeGenerator(model).generate(stmts);
    }

    private ClangDriver.ProcessResult compileViaNativeLlvmAndRun(
            String source,
            Path tempDir,
            String name,
            LlvmNativeBackend.OptLevel optLevel,
            String... args
    ) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        String ir = emitIr(source);
        Path objFile = tempDir.resolve(name + (ClangDriver.isWindows() ? ".obj" : ".o"));
        Path exeFile = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, objFile, optLevel);
        ClangDriver.ProcessResult link = clang.linkObjectFile(objFile, exeFile);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- LLVM IR ---\n" + ir);
        return clang.runExecutable(exeFile, args);
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name, String... args) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        String ir = emitIr(source);
        Path llFile = tempDir.resolve(name + ".ll");
        Path exeFile = tempDir.resolve(name);
        ClangDriver.ProcessResult build = clang.compileIr(ir, llFile, exeFile);
        assertTrue(build.succeeded(), () -> "clang failed:\n" + build.output() + "\n--- LLVM IR ---\n" + ir);
        return clang.runExecutable(exeFile, args);
    }

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    @Test
    @DisplayName("Hello, World! with extern puts compiles and executes natively")
    void helloWorldPuts(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int puts(byte* s);

                int main() {
                    puts(c"Hello, World!");
                    return 0;
                }
                """, tempDir, "hello_puts");

        assertEquals(0, run.exitCode());
        assertEquals("Hello, World!\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("void main() returns exit code 0 and prints string with cString(), concatenation, and zero-init")
    void voidMainAndStrings(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                void main() {
                    string folded = "Hello" + ", " + "Mar";
                    string suffix = "!";
                    string dyn = folded + suffix;
                    string empty = null;
                    printf(c"%s|%llu|%s|%d\\n",
                           dyn.cString(),
                           dyn.length,
                           empty.cString(),
                           dyn.isNullTerminated());
                }
                """, tempDir, "void_main_strings");

        assertEquals(0, run.exitCode());
        assertEquals("Hello, Mar!|11||1\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("int main(string[] args) receives effective arguments by default (without argv[0]), and @FullArgs includes argv[0]")
    void mainWithArgs(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult runDefault = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int main(string[] args) {
                    printf(c"count=%llu first=%s second=%s\\n",
                           args.length,
                           args[0].cString(),
                           args[1].cString());
                    return 7;
                }
                """, tempDir, "main_args_default", "alpha", "beta");

        assertEquals(7, runDefault.exitCode());
        assertEquals("count=2 first=alpha second=beta\n", normalizeNewlines(runDefault.output()));

        ClangDriver.ProcessResult runEmpty = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int main(string[] args) {
                    printf(c"count=%llu\\n", args.length);
                    return 0;
                }
                """, tempDir, "main_args_empty");
        assertEquals(0, runEmpty.exitCode());
        assertEquals("count=0\n", normalizeNewlines(runEmpty.output()));

        ClangDriver.ProcessResult runFull = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                @FullArgs
                int main(string[] args) {
                    printf(c"count=%llu has0=%d first=%s second=%s\\n",
                           args.length,
                           args[0].length > 0ul ? 1 : 0,
                           args[1].cString(),
                           args[2].cString());
                    return 9;
                }
                """, tempDir, "main_args_full", "alpha", "beta");

        assertEquals(9, runFull.exitCode());
        assertEquals("count=3 has0=1 first=alpha second=beta\n", normalizeNewlines(runFull.output()));
    }

    @Test
    @DisplayName("Function overloading, pipelines, varargs, and global variables")
    void overloadingPipelinesAndVarargs(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int factor = 10;

                int scale(int x) { return x * factor; }
                double scale(double x) { return x * 2.5; }

                int add(int a, int b) { return a + b; }

                int sum(int... nums) {
                    int total = 0;
                    for (ulong i = 0; i < nums.length; i++) {
                        total += nums[i];
                    }
                    return total;
                }

                int main() {
                    int piped = 3 |> scale |> add(5);
                    double d = scale(4.0);
                    int s1 = sum(1, 2, 3, 4);
                    int[] arr = int[2];
                    arr[0] = 20;
                    arr[1] = 22;
                    int s2 = sum(arr);
                    printf(c"%d %.1f %d %d\\n", piped, d, s1, s2);
                    return 0;
                }
                """, tempDir, "overloads_varargs");

        assertEquals(0, run.exitCode());
        assertEquals("35 10.0 10 42\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Control flow: if, while-else, do-while, labeled break/continue, switch, and block yield")
    void controlFlowAndYield(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int classify(int x) {
                    switch (x) {
                        case 1:
                        case 2:
                            return 100;
                        case 3 -> return 300;
                        default -> return -1;
                    }
                }

                int main() {
                    int w = 0;
                    int elseRan = 0;
                    while (w < 3) {
                        w++;
                    } else {
                        elseRan = 1;
                    }

                    int breakSkippedElse = 1;
                    while (true) {
                        break;
                    } else {
                        breakSkippedElse = 0;
                    }

                    int hits = 0;
                    outer: for (int i = 0; i < 4; i++) {
                        for (int j = 0; j < 4; j++) {
                            if (j == 2) continue outer;
                            hits++;
                        }
                    }

                    int yielded = {
                        if (hits == 8) yield 99;
                        else yield 0;
                    }

                    printf(c"%d %d %d %d %d %d\\n",
                           classify(1), classify(3), elseRan, breakSkippedElse, hits, yielded);
                    return 0;
                }
                """, tempDir, "control_flow");

        assertEquals(0, run.exitCode());
        assertEquals("100 300 1 1 8 99\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Pointers, slices, heap new int[n], slice reinterpret cast, sizeof, and null coalescing")
    void memorySlicesAndCasts(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int main() {
                    int[] heapArr = new int[3];
                    heapArr[0] = 10;
                    heapArr[1] = 20;
                    heapArr[2] = 30;
                    var sub = heapArr[1..3];

                    Slice<byte> bytes = (Slice<byte>) sub;
                    int* pNull = null;
                    int fallback = 77;
                    int* chosen = pNull ?? &fallback;

                    printf(c"%llu %d %llu %llu %d\\n",
                           heapArr.length,
                           sub[0],
                           bytes.length,
                           sizeof(string),
                           *chosen);
                    return 0;
                }
                """, tempDir, "memory_slices");

        assertEquals(0, run.exitCode());
        assertEquals("3 20 8 16 77\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Universal equals, hashCode, toString, and === vs == on managed refs execute natively")
    void universalMethodsAndIdentity(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileAndRun("""
                extern int printf(byte* fmt, object... args);

                int main() {
                    int x = -42;
                    double negZero = -0.0;
                    double posZero = 0.0;
                    boolean sameZeroHash = negZero.hashCode() == posZero.hashCode();
                    boolean litEq = 3.equals(3);
                    boolean sameIntHash = 3.hashCode() == (1 + 2).hashCode();

                    string s1 = "Mar";
                    string s2 = "M" + "ar";
                    boolean sameStrHash = s1.hashCode() == s2.hashCode();

                    int[]^ r1 = new (new int[1]);
                    int[]^ r2 = new (new int[1]);
                    boolean sameRef = r1 === r2;
                    boolean nullRefEq = (r1 == null);

                    printf(c"%s|%s|%s|%s|%d|%d|%d|%d|%d|%d\\n",
                           x.toString().cString(),
                           true.toString().cString(),
                           'A'.toString().cString(),
                           (3.5).toString().cString(),
                           sameZeroHash,
                           litEq,
                           sameIntHash,
                           sameStrHash,
                           sameRef,
                           nullRefEq);
                    return 0;
                }
                """, tempDir, "universal_methods");

        assertEquals(0, run.exitCode());
        assertEquals("-42|true|A|3.5|1|1|1|1|0|0\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Struct with fields, default initializers, constructors, this, static members, stack/heap allocation, and built-in equals/hashCode/toString")
    void structsEndToEndWithNativeLlvm(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileViaNativeLlvmAndRun("""
                extern int printf(byte* fmt, object... args);

                struct Point {
                    static int created = 0;
                    int x = 1;
                    int y = 2;

                    Point() {
                        created++;
                    }

                    Point(int x, int y) {
                        this.x = x;
                        this.y = y;
                        created++;
                    }

                    int sum() {
                        return x + y;
                    }

                    void translate(int dx, int dy) {
                        this.x += dx;
                        this.y += dy;
                    }

                    static Point origin() {
                        return Point(0, 0);
                    }
                }

                int main() {
                    Point p0 = Point();
                    Point p1 = Point(3, 4);
                    Point p2 = Point(3, 4);
                    p1.translate(1, 2);

                    Point^ hp = new Point(4, 6);
                    Point orig = Point.origin();

                    Point[] pts = Point[2];
                    pts[0] = p0;
                    pts[1] = orig;

                    boolean sameVal = (p1 == *hp);
                    boolean sameHash = (p1.hashCode() == (*hp).hashCode());
                    boolean diffVal = (p1 != p2);

                    printf(c"%d|%d|%d|%d|%d|%d|%d|%s|%llu\\n",
                           p0.sum(),
                           p1.sum(),
                           hp.sum(),
                           Point.created,
                           sameVal,
                           sameHash,
                           diffVal,
                           p2.toString().cString(),
                           sizeof(Point));
                    return 0;
                }
                """, tempDir, "structs_e2e", LlvmNativeBackend.OptLevel.O0);

        assertEquals(0, run.exitCode());
        assertEquals("3|10|10|5|1|1|1|Point{x=3, y=4}|8\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Struct custom overrides of equals, hashCode, and toString work via operators and managed refs")
    void structCustomOverrides(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileViaNativeLlvmAndRun("""
                extern int printf(byte* fmt, object... args);

                struct UserId {
                    int id;
                    int tag;

                    UserId(int id, int tag) {
                        this.id = id;
                        this.tag = tag;
                    }

                    boolean equals(UserId other) {
                        return this.id == other.id;
                    }

                    long hashCode() {
                        return (long) this.id * 100;
                    }

                    string toString() {
                        return "User#" + this.id.toString();
                    }
                }

                int main() {
                    UserId a = UserId(7, 1);
                    UserId b = UserId(7, 99);
                    UserId^ ra = new UserId(7, 2);
                    UserId^ rb = new UserId(7, 3);

                    printf(c"%d|%d|%d|%lld|%s\\n",
                           a == b,
                           ra == rb,
                           ra === rb,
                           a.hashCode(),
                           ra.toString().cString());
                    return 0;
                }
                """, tempDir, "struct_overrides", LlvmNativeBackend.OptLevel.O0);

        assertEquals(0, run.exitCode());
        assertEquals("1|1|0|700|User#7\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Non-POD union supports constructors, methods, raw-byte hashCode/equals, and default toString")
    void unionNonPodAndDefaults(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileViaNativeLlvmAndRun("""
                extern int printf(byte* fmt, object... args);

                union Bits {
                    int i;
                    long l;

                    Bits(long v) {
                        this.l = v;
                    }

                    int low32() {
                        return this.i;
                    }
                }

                int main() {
                    Bits u1 = Bits(42);
                    Bits u2 = Bits(42);
                    Bits u3 = Bits(99);

                    printf(c"%d|%d|%d|%d|%s|%llu\\n",
                           u1.low32(),
                           u1 == u2,
                           u1.hashCode() == u2.hashCode(),
                           u1 != u3,
                           u1.toString().cString(),
                           sizeof(Bits));
                    return 0;
                }
                """, tempDir, "union_e2e", LlvmNativeBackend.OptLevel.O0);

        assertEquals(0, run.exitCode());
        assertEquals("42|1|1|1|union length: 8|8\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Safe signed vs unsigned comparisons and slice/string intLength/uintLength")
    void signedUnsignedComparisonsAndNarrowLengths(@TempDir Path tempDir) throws Exception {
        ClangDriver.ProcessResult run = compileViaNativeLlvmAndRun("""
                extern int printf(byte* fmt, object... args);

                int main() {
                    int neg = -1;
                    ulong uZero = 0;
                    ulong uMax = (ulong) -1;
                    byte bNeg = -5;
                    ubyte ubHigh = 250;

                    int[] arr = int[4];
                    int sum = 0;
                    for (int i = 0; i < arr.length; i++) {
                        arr[i] = i + 1;
                    }
                    for (int i = 0; i < arr.intLength(); i++) {
                        sum += arr[i];
                    }

                    string text = "Mar!";
                    printf(c"%d|%d|%d|%d|%d|%d|%d|%u|%d\\n",
                           neg < uZero,
                           neg == uMax,
                           uZero > neg,
                           bNeg < ubHigh,
                           bNeg == ubHigh,
                           sum,
                           arr.intLength(),
                           arr.uintLength(),
                           text.intLength());
                    return 0;
                }
                """, tempDir, "signed_unsigned_and_lengths", LlvmNativeBackend.OptLevel.O0);

        assertEquals(0, run.exitCode());
        assertEquals("1|0|1|1|0|10|4|4|4\n", normalizeNewlines(run.output()));
    }
}