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

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end and semantic tests for Stage 12a: Array & Slice Refinement.
 * Covers:
 * - {@code new T[n]} returning {@code T[]} directly with ARC aux count and zero leaks;
 * - {@code new (expr)} explicit value boxing into {@code T^};
 * - {@code Slice<T>} (24-byte ARC-safe view) returned by {@code arr[a..b]} keeping parent buffers alive;
 * - {@code .clone()} shallow copy on {@code T[]}, {@code Slice<T>}, and {@code T[N]};
 * - Fixed-size value arrays {@code T[N]} with {@code { ... }} init, copy-by-value return,
 *   implicit {@code T[N] -> T[]} / {@code Slice<T>} and checked {@code T[]} / {@code Slice<T> -> T[N]}
 *   throwing {@code IndexOutOfBoundsException} on length mismatch.
 */
class ArraySliceRefinementTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("E2E: new T[n] returns T[] directly (16 bytes) with ARC buffer & managed element cleanup")
    void heapArrayReturnsSliceWithArcZeroLeak(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Box {
                    public int v;
                    public Box(int v) { this.v = v; }
                }

                int[] makeRange(int n) {
                    int[] arr = new int[n];
                    for (int i = 0; i < n; i++) {
                        arr[i] = i * 10;
                    }
                    return arr;
                }

                Box[] makeBoxes(int n) {
                    Box[] arr = new Box[n];
                    for (int i = 0; i < n; i++) {
                        arr[i] = new Box(i + 1);
                    }
                    return arr;
                }

                int main() {
                    if (sizeof(int[]) != 16) return 1;
                    if (sizeof(Slice<int>) != 24) return 2;

                    {
                        int[] empty = new int[0];
                        if (empty.length != 0 || empty.size() != 0) return 3;
                        if (__mar_arc_live_count() != 0) return 4;

                        int[] nums = makeRange(5);
                        if (nums.length != 5 || nums.intLength() != 5) return 5;
                        if (nums[0] != 0 || nums[4] != 40) return 6;

                        // Alias shares buffer cleanly via ARC
                        int[] alias = nums;
                        alias[2] = 777;
                        if (nums[2] != 777) return 7;

                        // Heap array of ARC-managed objects + strings
                        Box[] boxes = makeBoxes(3);
                        if (boxes[0].v + boxes[1].v + boxes[2].v != 6) return 8;
                        boxes[1] = new Box(99);
                        if (boxes[1].v != 99) return 9;

                        string[] strs = new string[2];
                        strs[0] = "hello-" + 1;
                        strs[1] = "world-" + 2;
                        if (strs[0] != "hello-1" || strs[1] != "world-2") return 10;
                    }

                    if (__mar_arc_live_count() != 0) return 11;
                    if (__mar_arc_header_count() != 0) return 12;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12a_heap_array_arc");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Slice<T> view keeps parent ARC buffer alive across return & chained slicing, plus .clone() materialization")
    void sliceViewArcLifetimeAndClone(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Item {
                    public int id;
                    public Item(int id) { this.id = id; }
                }

                Slice<Item> makeMidView() {
                    Item[] items = new Item[5];
                    for (int i = 0; i < 5; i++) {
                        items[i] = new Item(100 + i);
                    }
                    // Returns subslice while local 'items' goes out of scope: owner keeps heap buffer alive!
                    return items[1..4];
                }

                int main() {
                    {
                        Slice<Item> mid = makeMidView();
                        if (mid.length != 3 || mid.size() != 3) return 1;
                        if (mid[0].id != 101 || mid[2].id != 103) return 2;

                        // Chained slicing preserves the original root owner
                        Slice<Item> inner = mid[1..3];
                        if (inner.length != 2 || inner[0].id != 102 || inner[1].id != 103) return 3;

                        // Mutation through view mutates underlying parent buffer
                        inner[0] = new Item(555);
                        if (mid[1].id != 555) return 4;

                        // .clone() preserves exact type Slice<Item> with a fresh independent ARC buffer
                        Slice<Item> clonedView = inner.clone();
                        if (clonedView.length != 2) return 5;
                        if (!(clonedView[0] === inner[0])) return 6; // shallow copy of element reference
                        clonedView[0] = new Item(888);
                        if (inner[0].id != 555 || clonedView[0].id != 888) return 7;

                        // .toArray() materializes Slice<Item> into an independent T[] on the ARC heap
                        Item[] materialized = inner.toArray();
                        if (materialized.length != 2 || !(materialized[0] === inner[0])) return 70;
                        materialized[0] = new Item(999);
                        if (inner[0].id != 555 || materialized[0].id != 999) return 71;

                        // Out-of-bounds slice throws IndexOutOfBoundsException
                        int caught = 0;
                        try {
                            Slice<Item> bad = mid[1..9];
                        } catch (IndexOutOfBoundsException e) {
                            caught |= 1;
                        }
                        int badStart = 3;
                        try {
                            Slice<Item> bad2 = mid[badStart..1];
                        } catch (IndexOutOfBoundsException e) {
                            caught |= 2;
                        }
                        if (caught != 3) return 8;

                        // Reinterpret Slice<int> -> Slice<byte> preserves ARC owner
                        int[] rawNums = new int[4];
                        rawNums[1] = 0x01020304;
                        Slice<byte> bview = (Slice<byte>) rawNums[1..3];
                        if (bview.length != 8) return 80;
                    }

                    if (__mar_arc_live_count() != 0) return 9;
                    if (__mar_arc_header_count() != 0) return 10;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12a_slice_view_clone");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: new (expr) explicit boxing into T^ for primitives, structs, strings, slices, and fixed arrays")
    void newValueExplicitBoxingE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                struct Pair {
                    public int a;
                    public string label;
                    public Pair(int a, string l) { this.a = a; this.label = l; }
                }

                int^ boxInt(int x) {
                    return new (x * 2);
                }

                int main() {
                    {
                        int^ pInt = boxInt(21);
                        if (*pInt != 42) return 1;
                        *pInt = 100;
                        if (*pInt != 100) return 2;

                        Pair local = Pair(7, "tag-" + 1);
                        Pair^ boxedPair = new (local);
                        boxedPair.a = 99;
                        if (local.a != 7 || boxedPair.a != 99) return 3;
                        if (boxedPair.label != "tag-1") return 4;

                        // Box a string and a T[] slice explicitly
                        string^ boxedStr = new ("dyn-" + 5);
                        if (*boxedStr != "dyn-5") return 5;

                        int[]^ boxedSlice = new (new int[3]);
                        (*boxedSlice)[0] = 11;
                        (*boxedSlice)[2] = 33;
                        if ((*boxedSlice)[0] + (*boxedSlice)[2] != 44) return 6;

                        // Box a fixed-size array containing managed strings
                        string[2] fa = { "a-" + 1, "b-" + 2 };
                        string[2]^ boxedFa = new (fa);
                        if ((*boxedFa)[0] != "a-1" || (*boxedFa)[1] != "b-2") return 7;
                    }

                    if (__mar_arc_live_count() != 0) return 8;
                    if (__mar_arc_header_count() != 0) return 9;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12a_new_value_box");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: fixed-size value arrays T[N] (init, copy-by-value return, T[]/Slice<T> <-> T[N], equals/hash/toString, ARC)")
    void fixedSizeValueArraysE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                int[3] sliceFromStack() {
                    int[] arr = int[10];
                    for (int i = 0; i < 10; i++) {
                        arr[i] = i * 10;
                    }
                    // Safe copy-by-value return of subslice into fixed array T[3]!
                    return arr[2..5];
                }

                string[2] sliceStringsFromHeap() {
                    string[] arr = new string[4];
                    arr[0] = "s-" + 0;
                    arr[1] = "s-" + 1;
                    arr[2] = "s-" + 2;
                    arr[3] = "s-" + 3;
                    return arr[1..3];
                }

                void bumpFirst(int[] s) {
                    s[0] = s[0] + 100;
                }

                int main() {
                    if (sizeof(int[3]) != 12) return 1;
                    if (sizeof(int[2][3]) != 24) return 2;

                    {
                        // 1. Positional brace init + sizeof(arr[0]) disambiguation
                        int[3] a = { 10, 20, 30 };
                        if (a.length != 3 || a.size() != 3) return 3;
                        if (sizeof(a[0]) != 4) return 4;
                        if (a[0] != 10 || a[2] != 30) return 5;

                        // 2. Value semantics on copy
                        int[3] b = a;
                        b[1] = 999;
                        if (a[1] != 20 || b[1] != 999) return 6;

                        // 3. Implicit T[N] -> T[] (zero-copy over lvalue)
                        bumpFirst(a);
                        if (a[0] != 110) return 7;

                        // 4. Return by value from stack array subslice (no dangling pointer!)
                        int[3] sub = sliceFromStack();
                        if (sub[0] != 20 || sub[1] != 30 || sub[2] != 40) return 8;

                        // 5. Structural equality, hashCode, toString, and .clone()
                        int[3] sub2 = { 20, 30, 40 };
                        if (!(sub == sub2) || sub != sub2) return 9;
                        if (sub.hashCode() != sub2.hashCode()) return 10;
                        if (sub.toString() != "[20, 30, 40]") return 11;

                        int[3] clonedFixed = sub.clone();
                        clonedFixed[0] = 5;
                        if (sub[0] != 20 || clonedFixed[0] != 5) return 12;

                        int[] materialized = sub.toArray();
                        materialized[0] = 7;
                        if (sub[0] != 20 || materialized[0] != 7) return 120;

                        // 6. ARC-managed elements inside T[N] returned from heap subslice
                        string[2] sArr = sliceStringsFromHeap();
                        if (sArr[0] != "s-1" || sArr[1] != "s-2") return 13;
                        if (sArr.toString() != "[s-1, s-2]") return 14;

                        // 7. Nested fixed-size matrix int[2][3] & heap array of fixed arrays new int[3][2]
                        int[2][3] mat = { { 1, 2, 3 }, { 4, 5, 6 } };
                        if (mat[1][2] != 6) return 15;
                        int[3][] rows = new int[3][2];
                        rows[0] = { 7, 8, 9 };
                        rows[1] = sub;
                        if (rows[0][1] != 8 || rows[1][2] != 40) return 16;

                        // 8. Length mismatch T[] / Slice<T> -> T[N] throws IndexOutOfBoundsException
                        int caught = 0;
                        try {
                            int[] four = new int[4];
                            int[3] wrong = four;
                        } catch (IndexOutOfBoundsException e) {
                            caught |= 1;
                        }
                        try {
                            int[] four2 = new int[4];
                            int[3] wrong2 = four2[0..2];
                        } catch (IndexOutOfBoundsException e) {
                            caught |= 2;
                        }
                        if (caught != 3) return 17;
                    }

                    if (__mar_arc_live_count() != 0) return 18;
                    if (__mar_arc_header_count() != 0) return 19;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12a_fixed_arrays");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: Slice<T> cannot implicitly degrade to T[], new (expr) rejects ref types, fixed array static checks")
    void semanticRulesForStage12a() throws Exception {
        // 1. Slice<T> -> T[] is NOT implicit (must call .clone())
        SemanticModel m1 = check("""
                void take(int[] s) {}
                void test() {
                    int[] arr = new int[5];
                    Slice<int> v = arr[1..3];
                    take(v);
                }
                """);
        assertTrue(m1.hasErrors(), "Expected error passing Slice<int> where int[] is expected");

        // 2. new (expr) rejects implicit reference types (class, dummy, object) and untyped null
        SemanticModel m2 = check("""
                class Foo {}
                dummy Bar { int x; }
                void test() {
                    var a = new (new Foo());
                    Bar b = { x: 1 };
                    var c = new (b);
                    var d = new (null);
                }
                """);
        assertEquals(3, m2.diagnostics().errors().size(),
                "Expected 3 errors for new(class/dummy/null), got: " + m2.diagnostics().errors());

        // 3. Fixed array constant out-of-bounds index and excess initializer elements
        SemanticModel m3 = check("""
                void test() {
                    int[2] a = { 1, 2, 3 };
                    int x = a[2];
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())),
                "Expected E3048 for excess elements in fixed array init: " + m3.diagnostics().errors());
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3051".equals(d.code())),
                "Expected E3051 for static out-of-bounds index on fixed array: " + m3.diagnostics().errors());

        // 4. '(arr[0]) + 1' parses as parenthesized indexing, NOT a cast!
        SemanticModel m4 = check("""
                int test(int[] arr) {
                    return (arr[0]) + 1;
                }
                """);
        assertFalse(m4.hasErrors(), "Expected '(arr[0]) + 1' to parse and type-check cleanly: " + m4.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: nested slices preserve the original owner after intermediate views leave scope")
    void nestedSliceOwnerLifetime(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            class Item {
                public int value;
                public Item(int value) {
                    this.value = value;
                }
            }

            Slice<Item> makeNested() {
                Item[] owner = new Item[6];
                for (int i = 0; i < 6; i++) {
                    owner[i] = new Item(i + 10);
                }

                Slice<Item> first = owner[1..6];
                Slice<Item> second = first[1..4];

                return second[1..3];
            }

            int main() {
                {
                    Slice<Item> result = makeNested();

                    if (result.length != 2) return 1;
                    if (result[0].value != 13) return 2;
                    if (result[1].value != 14) return 3;

                    Slice<Item> last = result[1..2];
                    result = null;

                    if (last.length != 1 || last[0].value != 14) return 4;

                    Slice<Item> copy = last.clone();
                    if (!(copy[0] === last[0])) return 5;

                    last[0] = new Item(99);
                    if (copy[0].value != 14) return 6;

                    last = null;
                    if (copy[0].value != 14) return 7;
                }

                if (__mar_arc_live_count() != 0) return 8;
                if (__mar_arc_header_count() != 0) return 9;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "slice_nested_owner");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: fixed array to slice conversion and materialization before stack exit")
    void fixedArraySliceLifetime(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            Slice<int>? makeSlice() {
                int[4] local = { 10, 20, 30, 40 };

                Slice<int> view = local;
                view[1] = 99;

                if (local[1] != 99) return null;

                // Materialize while the stack storage is still alive.
                return view.clone();
            }

            int main() {
                {
                    Slice<int>? result = makeSlice();
                    if (result == null) return 1;
                    Slice<int> s = result!!;
                    if (s.length != 4) return 2;
                    if (s[0] != 10 || s[1] != 99) return 3;
                    if (s[2] != 30 || s[3] != 40) return 4;

                    int[3] fixed = { 1, 2, 3 };
                    Slice<int> borrowed = fixed;
                    borrowed[2] = 42;
                    if (fixed[2] != 42) return 5;

                    int[] independent = borrowed.toArray();
                    independent[2] = 100;
                    if (fixed[2] != 42) return 6;
                }

                if (__mar_arc_live_count() != 0) return 7;
                if (__mar_arc_header_count() != 0) return 8;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "slice_fixed_array_lifetime");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: nested slices over managed strings retain and release elements")
    void nestedSlicesWithManagedElements(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            Slice<string> makeStrings() {
                string[] data = new string[4];
                for (int i = 0; i < 4; i++) {
                    data[i] = "value-" + i;
                }

                Slice<string> view = data[1..4];
                return view[1..3];
            }

            int main() {
                {
                    Slice<string> view = makeStrings();
                    if (view.length != 2) return 1;
                    if (view[0] != "value-2" || view[1] != "value-3") return 2;

                    Slice<string> copy = view.clone();
                    view[0] = "replacement-" + 9;

                    if (copy[0] != "value-2") return 3;
                    view = null;

                    if (copy[1] != "value-3") return 4;
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "slice_nested_strings");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: borrowed external buffer and independently owned slice copy")
    void externalBufferSliceLifetime(@TempDir Path tempDir) throws Exception {
        String source = """
            extern void* malloc(ulong size);
            extern void free(void* ptr);
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            Slice<int>? copyExternalBuffer() {
                int* raw = (int*) malloc(4UL * sizeof(int));
                if (raw == null) return null;

                raw[0] = 10;
                raw[1] = 20;
                raw[2] = 30;
                raw[3] = 40;

                int[] borrowed = raw[0..4];
                Slice<int> sub = borrowed[1..3];

                if (sub.length != 2 || sub[0] != 20) {
                    free(raw);
                    return null;
                }

                sub[1] = 42;
                if (raw[2] != 42) {
                    free(raw);
                    return null;
                }

                Slice<int> owned = sub.clone();
                free(raw);
                return owned;
            }

            int main() {
                {
                    Slice<int>? result = copyExternalBuffer();
                    if (result == null) return 1;
                    Slice<int> s = result!!;
                    if (s.length != 2) return 2;
                    if (s[0] != 20 || s[1] != 42) return 3;

                    s[0] = 99;
                    if (s[0] != 99) return 4;
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "slice_external_buffer");

        assertEquals(0, res.exitCode(), res.output());
    }
}
