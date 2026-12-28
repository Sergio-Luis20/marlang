package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies memory initialization semantics and allocator selection:
 * <ul>
 *   <li>{@code f128.toString()} uses {@code @__mar_arc_alloc_uninit} instead of raw {@code @malloc} (zero ARC leak);</li>
 *   <li>Zeroed vs. uninitialized ARC allocator variants ({@code __mar_arc_alloc} vs. {@code __mar_arc_alloc_uninit});</li>
 *   <li>POD stack locals/arrays stay uninitialized while ARC slots are zero-initialized;</li>
 *   <li>Heap arrays use uninitialized allocation for POD element types and zeroed allocation for ARC element types;</li>
 *   <li>Classes, dummies, enums, and open-addressing hash tables preserve zero-initialization;</li>
 *   <li>Dynamic dummy backing array growth uses {@code @__mar_raw_alloc} instead of {@code @__mar_raw_calloc}.</li>
 * </ul>
 */
class MemoryInitializationAndAllocatorTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static String emitIr(String source) throws Exception {
        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected semantic errors: " + model.diagnostics().errors());
        return new LlvmCodeGenerator(model).generate(stmts);
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        String ir = emitIr(source);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    /**
     * Extracts the full LLVM IR definition body of a function whose symbol contains {@code nameFragment}.
     */
    private static String extractFunctionIr(String ir, String nameFragment) {
        Pattern p = Pattern.compile("(?m)^define\\b[^\\n]*@[^(\\s]*" + Pattern.quote(nameFragment) + "[^(\\s]*\\([^\\n]*\\{[\\s\\S]*?^\\}");
        Matcher m = p.matcher(ir);
        assertTrue(m.find(), () -> "Could not find LLVM IR function matching '" + nameFragment + "'");
        return m.group(0);
    }

    // ==================== Direct IR Inspection Tests (always run without clang) ====================

    @Test
    @DisplayName("IR: f128.toString() allocates via @__mar_arc_alloc_uninit and never calls raw @malloc")
    void f128ToStringUsesArcAllocUninitNotMalloc() throws Exception {
        String source = """
                int main() {
                    decimal q = 1.0m / 3.0m;
                    string s = q.toString();
                    return s.intLength() > 0 ? 0 : 1;
                }
                """;
        String ir = emitIr(source);
        String f128Fn = extractFunctionIr(ir, "__mar_f128_to_string");

        assertTrue(
                f128Fn.contains("call ptr @__mar_arc_alloc_uninit(i64 96, ptr null)"),
                () -> "Expected @__mar_arc_alloc_uninit(i64 96, ptr null) in __mar_f128_to_string:\n" + f128Fn
        );
        assertFalse(
                f128Fn.contains("@malloc("),
                () -> "Unexpected raw @malloc in __mar_f128_to_string:\n" + f128Fn
        );
    }

    @Test
    @DisplayName("IR: ARC runtime emits distinct zeroed (@__mar_raw_calloc) and uninit (@__mar_raw_alloc) allocators")
    void arcRuntimeEmitsDistinctZeroedAndUninitAllocators() throws Exception {
        String source = """
                int main() {
                    int[] a = new int[4];
                    return a.intLength() == 4 ? 0 : 1;
                }
                """;
        String ir = emitIr(source);
        String tryZeroed = extractFunctionIr(ir, "__mar_arc_try_alloc_aux");
        String tryUninit = extractFunctionIr(ir, "__mar_arc_try_alloc_uninit_aux");

        assertTrue(tryZeroed.contains("@__mar_raw_calloc("), () -> "Expected @__mar_raw_calloc in __mar_arc_try_alloc_aux:\n" + tryZeroed);
        assertFalse(tryZeroed.contains("@__mar_raw_alloc("), () -> "Unexpected @__mar_raw_alloc in __mar_arc_try_alloc_aux:\n" + tryZeroed);

        assertTrue(tryUninit.contains("@__mar_raw_alloc("), () -> "Expected @__mar_raw_alloc in __mar_arc_try_alloc_uninit_aux:\n" + tryUninit);
        assertFalse(tryUninit.contains("@__mar_raw_calloc("), () -> "Unexpected @__mar_raw_calloc in __mar_arc_try_alloc_uninit_aux:\n" + tryUninit);
    }

    @Test
    @DisplayName("IR: stack POD locals stay uninitialized while ARC locals are zero-initialized")
    void stackPodUninitializedVsArcZeroed() throws Exception {
        String source = """
                struct Pod {
                    int x;
                    long y;
                }

                class Box {
                    public int v;
                }

                int touchPod() {
                    int a;
                    double d;
                    Pod p;
                    a = 7;
                    d = 1.5;
                    p.x = a;
                    return p.x;
                }

                int touchArc() {
                    string s;
                    Box b;
                    return 0;
                }

                int main() {
                    return touchPod() - 7 + touchArc();
                }
                """;
        String ir = emitIr(source);
        String podFn = extractFunctionIr(ir, "touchPod");
        String arcFn = extractFunctionIr(ir, "touchArc");

        assertFalse(podFn.contains("zeroinitializer"), () -> "POD stack locals should not be zero-initialized:\n" + podFn);
        assertFalse(podFn.contains("llvm.memset"), () -> "POD stack locals should not call memset:\n" + podFn);

        assertTrue(
                arcFn.contains("zeroinitializer") && arcFn.contains("store ptr null"),
                () -> "ARC stack locals (string & class ref) must be zero-initialized:\n" + arcFn
        );
    }

    @Test
    @DisplayName("IR: heap new int[n] uses @__mar_arc_alloc_uninit_aux while new Box[n] uses @__mar_arc_alloc_aux")
    void heapArrayPodUninitVsArcZeroed() throws Exception {
        String source = """
                class Box {
                    public int v;
                }

                int[] makeInts(int n) {
                    return new int[n];
                }

                Box[] makeBoxes(int n) {
                    return new Box[n];
                }

                int main() {
                    int[] a = makeInts(4);
                    Box[] b = makeBoxes(4);
                    return (a.intLength() == 4 && b.intLength() == 4) ? 0 : 1;
                }
                """;
        String ir = emitIr(source);
        String podArrFn = extractFunctionIr(ir, "makeInts");
        String arcArrFn = extractFunctionIr(ir, "makeBoxes");

        assertTrue(
                podArrFn.contains("@__mar_arc_alloc_uninit_aux("),
                () -> "Expected @__mar_arc_alloc_uninit_aux for new int[n]:\n" + podArrFn
        );
        assertFalse(
                podArrFn.contains("@__mar_arc_alloc_aux("),
                () -> "Unexpected zeroed @__mar_arc_alloc_aux for new int[n]:\n" + podArrFn
        );

        assertTrue(
                arcArrFn.contains("@__mar_arc_alloc_aux("),
                () -> "Expected zeroed @__mar_arc_alloc_aux for new Box[n]:\n" + arcArrFn
        );
        assertFalse(
                arcArrFn.contains("@__mar_arc_alloc_uninit_aux("),
                () -> "Unexpected uninit allocator for new Box[n]:\n" + arcArrFn
        );
    }

    @Test
    @DisplayName("IR: classes, static/dynamic dummies, and enums retain zero-initialization")
    void classesDummiesAndEnumsKeepZeroInit() throws Exception {
        String source = """
                class Box {
                    public int value;
                    public string label;
                }

                dummy User {
                    int age;
                    string name;
                }

                enum Status {
                    OK,
                    ERR;
                    public int code;
                }

                Box makeBox() {
                    return new Box();
                }

                User makeStaticDummy() {
                    User u = {}
                    return u;
                }

                dummy makeDynamicDummy() {
                    dummy d = {}
                    return d;
                }

                int main() {
                    Box b = makeBox();
                    User u = makeStaticDummy();
                    dummy d = makeDynamicDummy();
                    Status s = Status.OK;
                    return b.value + u.age + s.code;
                }
                """;
        String ir = emitIr(source);
        String boxFn = extractFunctionIr(ir, "makeBox");
        String staticDummyFn = extractFunctionIr(ir, "makeStaticDummy");
        String dynDummyNewFn = extractFunctionIr(ir, "__mar_dummy_new");

        assertTrue(boxFn.contains("@__mar_arc_alloc("), () -> "Expected zeroed @__mar_arc_alloc for class:\n" + boxFn);
        assertFalse(boxFn.contains("@__mar_arc_alloc_uninit("), () -> "Unexpected uninit alloc for class:\n" + boxFn);

        assertTrue(staticDummyFn.contains("@__mar_arc_alloc("), () -> "Expected zeroed @__mar_arc_alloc for static dummy:\n" + staticDummyFn);
        assertTrue(dynDummyNewFn.contains("@__mar_arc_alloc("), () -> "Expected zeroed @__mar_arc_alloc for dynamic dummy:\n" + dynDummyNewFn);

        assertTrue(
                ir.contains("@__mar_enum_data_") && ir.contains("zeroinitializer"),
                () -> "Expected @__mar_enum_data_* global with zeroinitializer"
        );
    }

    @Test
    @DisplayName("IR: ARC/monitor hash table rehashes keep @__mar_raw_calloc while dynamic dummy growth uses @__mar_raw_alloc")
    void hashTablesKeepRawCallocAndDynamicDummyGrowthUsesRawAlloc() throws Exception {
        String source = """
                class LockObj {
                    public int v;
                }

                int main() {
                    LockObj lock = new LockObj();
                    synchronized (lock) {
                        dummy d = {}
                        d.set("a", 1);
                    }
                    return 0;
                }
                """;
        String ir = emitIr(source);
        String arcRehashFn = extractFunctionIr(ir, "__mar_arc_table_rehash");
        String monRehashFn = extractFunctionIr(ir, "__mar_mon_rehash");
        String dummySetFn = extractFunctionIr(ir, "__mar_dummy_set");

        assertTrue(arcRehashFn.contains("@__mar_raw_calloc("), () -> "ARC table rehash must keep @__mar_raw_calloc:\n" + arcRehashFn);
        assertTrue(monRehashFn.contains("@__mar_raw_calloc("), () -> "Monitor table rehash must keep @__mar_raw_calloc:\n" + monRehashFn);

        assertTrue(dummySetFn.contains("@__mar_raw_alloc("), () -> "Dynamic dummy growth should use @__mar_raw_alloc:\n" + dummySetFn);
        assertFalse(dummySetFn.contains("@__mar_raw_calloc("), () -> "Dynamic dummy growth should not use @__mar_raw_calloc:\n" + dummySetFn);
    }

    // ==================== End-to-End Runtime Tests (require clang) ====================

    @Test
    @DisplayName("E2E: Java-style default zero-initialization in classes, dummies, and enums with zero ARC leaks")
    void e2eJavaStyleDefaultsForClassesDummiesAndEnums(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Node {
                    public int id;
                }

                class Holder {
                    public int i;
                    public long l;
                    public double d;
                    public boolean flag;
                    public string name;
                    public Node child;
                }

                dummy Profile {
                    int score;
                    boolean active;
                    string nick;
                    Node refNode;
                }

                enum Mode {
                    DEFAULT,
                    CUSTOM(42);

                    public int weight;
                    public string tag;

                    Mode() {}
                    Mode(int w) { this.weight = w; }
                }

                int main() {
                    if (__mar_arc_live_count() != 0) return 1;
                    {
                        Holder h = new Holder();
                        if (h.i != 0) return 2;
                        if (h.l != 0L) return 3;
                        if (h.d != 0.0) return 4;
                        if (h.flag) return 5;
                        if (h.name.intLength() != 0) return 6;
                        if (h.child != null) return 7;

                        Profile p = {}
                        if (p.score != 0) return 8;
                        if (p.active) return 9;
                        if (p.nick.intLength() != 0) return 10;
                        if (p.refNode != null) return 11;

                        Mode m0 = Mode.DEFAULT;
                        Mode m1 = Mode.CUSTOM;
                        if (m0.weight != 0) return 12;
                        if (m0.tag.intLength() != 0) return 13;
                        if (m1.weight != 42) return 14;
                        if (m1.tag.intLength() != 0) return 15;
                    }
                    if (__mar_arc_live_count() != 0) return 16;
                    if (__mar_arc_header_count() != 0) return 17;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "defaults_zero_init");
        assertEquals(0, res.exitCode(), () -> "Run failed with exit " + res.exitCode() + ": " + res.output());
    }

    @Test
    @DisplayName("E2E: f128.toString() produces exact decimal string and leaks zero ARC allocations")
    void e2eF128ToStringZeroArcLeak(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                int main() {
                    if (__mar_arc_live_count() != 0) return 1;
                    {
                        decimal q = 1.0m / 3.0m;
                        decimal neg = -12345.6789m;
                        for (int i = 0; i < 32; i++) {
                            string s1 = q.toString();
                            string s2 = neg.toString();
                            if (s1 != "0.3333333333333333333333333333333333") return 2;
                            if (s2 != "-12345.6789") return 3;
                        }
                    }
                    if (__mar_arc_live_count() != 0) return 4;
                    if (__mar_arc_header_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "f128_tostring_arc");
        assertEquals(0, res.exitCode(), () -> "Run failed with exit " + res.exitCode() + ": " + res.output());
    }

    @Test
    @DisplayName("E2E: POD & ARC heap arrays and dynamic dummy growth (>8 entries) run cleanly with zero ARC leaks")
    void e2eHeapArraysAndDynamicDummyGrowthZeroLeak(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Box {
                    public int v;
                    public Box(int v) { this.v = v; }
                }

                int main() {
                    if (__mar_arc_live_count() != 0) return 1;
                    {
                        int[] nums = new int[16];
                        for (int i = 0; i < 16; i++) {
                            nums[i] = i * 3 + 1;
                        }
                        int sum = 0;
                        for (int i = 0; i < 16; i++) {
                            sum += nums[i];
                        }
                        if (sum != 376) return 2;

                        Box[] boxes = new Box[4];
                        for (int i = 0; i < 4; i++) {
                            if (boxes[i] != null) return 3;
                        }
                        boxes[0] = new Box(10);
                        boxes[3] = new Box(30);
                        if (boxes[0].v + boxes[3].v != 40) return 4;

                        // Insert 12 entries (> initial capacity 8) to exercise RAW_ALLOC_FN growth path
                        dummy d = {}
                        d.set("k0", 0);
                        d.set("k1", 1);
                        d.set("k2", 2);
                        d.set("k3", 3);
                        d.set("k4", 4);
                        d.set("k5", 5);
                        d.set("k6", 6);
                        d.set("k7", 7);
                        d.set("k8", 8);
                        d.set("k9", 9);
                        d.set("k10", "v10");
                        d.set("k11", new Box(111));

                        if ((int) d.get("k0") != 0) return 5;
                        if ((int) d.get("k9") != 9) return 6;
                        if ((string) d.get("k10") != "v10") return 7;
                        if (((Box) d.get("k11")).v != 111) return 8;
                    }
                    if (__mar_arc_live_count() != 0) return 9;
                    if (__mar_arc_header_count() != 0) return 10;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "heap_arrays_and_dummy_growth");
        assertEquals(0, res.exitCode(), () -> "Run failed with exit " + res.exitCode() + ": " + res.output());
    }
}
