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
 * End-to-end and semantic tests for Stage 12b:
 * - Built-in generic ISP protocols: {@code Indexable<K, V>}, {@code WritableIndexable<K, V>},
 *   {@code Sliceable<T>}, {@code WritableSliceable<T>};
 * - Bracket indexing ({@code x[k]}, {@code x[k] = v}, {@code x[k] += v}, {@code x[k]++}) and slicing
 *   ({@code x[a..b]}, {@code x[..b]}, {@code x[a..]}, {@code x[..]}) on custom classes/structs;
 * - Monomorphized generic & polymorphic interface dispatch on built-in {@code T[]}, {@code Slice<T>}, {@code T[N]};
 * - Suppressible warning {@code W2010} when implementing {@code Sliceable<T>} and {@code WritableIndexable<ulong, T>}
 *   separately instead of {@code WritableSliceable<T>};
 * - {@code @Expose} and {@code weak} on static dummies.
 */
class IndexableSliceableProtocolTest {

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
    @DisplayName("E2E: Custom WritableSliceable<T> list and string-keyed WritableIndexable<string, int> map with [] / [a..b] / += / ++")
    void customClassesWithIndexableAndWritableSliceable(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class IntVec implements WritableSliceable<int> {
                    private int[] data;
                    private ulong offset;
                    private ulong count;

                    public IntVec(int[] data, ulong offset, ulong count) {
                        this.data = data;
                        this.offset = offset;
                        this.count = count;
                    }

                    public int get(ulong index) {
                        if (index >= this.count) throw new IndexOutOfBoundsException("oob");
                        return this.data[this.offset + index];
                    }

                    public void set(ulong index, int value) {
                        if (index >= this.count) throw new IndexOutOfBoundsException("oob");
                        this.data[this.offset + index] = value;
                    }

                    public ulong size() {
                        return this.count;
                    }

                    public IntVec slice(ulong start, ulong end) {
                        if (start > end || end > this.count) throw new IndexOutOfBoundsException("slice oob");
                        return new IntVec(this.data, this.offset + start, end - start);
                    }
                }

                class SmallMap implements WritableIndexable<string, int> {
                    private string[4] keys;
                    private int[4] vals;
                    private ulong count = 0;

                    public int get(string key) {
                        for (ulong i = 0; i < this.count; i++) {
                            if (this.keys[i] == key) return this.vals[i];
                        }
                        return -1;
                    }

                    public void set(string key, int value) {
                        for (ulong i = 0; i < this.count; i++) {
                            if (this.keys[i] == key) {
                                this.vals[i] = value;
                                return;
                            }
                        }
                        if (this.count < 4) {
                            this.keys[this.count] = key;
                            this.vals[this.count] = value;
                            this.count++;
                        }
                    }

                    public ulong size() { return this.count; }
                }

                int sumViaInterface(Indexable<ulong, int> seq) {
                    int total = 0;
                    for (ulong i = 0; i < seq.size(); i++) {
                        total += seq[i];
                    }
                    return total;
                }

                int main() {
                    {
                        int[] buf = new int[5];
                        for (int i = 0; i < 5; i++) buf[i] = (i + 1) * 10; // 10, 20, 30, 40, 50

                        IntVec vec = new IntVec(buf, 0, 5);
                        if (vec[0] != 10 || vec[4] != 50) return 1;

                        // Assignment, compound assignment, and prefix/postfix ++ on WritableIndexable
                        vec[1] = 25;
                        vec[1] += 5;
                        int old2 = vec[2]++;
                        int new3 = ++vec[3];
                        if (vec[1] != 30 || old2 != 30 || vec[2] != 31 || new3 != 41) return 2;

                        // Slicing with explicit, omitted start, omitted end, and full '..'
                        IntVec mid = vec[1..4]; // 30, 31, 41
                        if (mid.size() != 3 || mid[0] != 30 || mid[2] != 41) return 3;
                        mid[0] = 100;
                        if (vec[1] != 100) return 4;

                        IntVec head = vec[..2];
                        IntVec tail = vec[3..];
                        IntVec all = vec[..];
                        if (head.size() != 2 || tail.size() != 2 || all.size() != 5) return 5;

                        // Polymorphic dispatch through Sliceable<int> & WritableSliceable<int>
                        WritableSliceable<int> ws = vec;
                        WritableSliceable<int> wsSub = ws[1..3];
                        wsSub[1] = 77;
                        if (vec[2] != 77) return 6;

                        Sliceable<int> sl = vec;
                        Sliceable<int> slSub = sl[1..3]; // covariant interface rewrap!
                        if (sumViaInterface(slSub) != 177) return 7; // 100 + 77

                        // String-keyed WritableIndexable<string, int>
                        SmallMap map = new SmallMap();
                        map["hp"] = 50;
                        map["mp"] = 20;
                        map["hp"] += 25;
                        map["mp"]++;
                        if (map["hp"] != 75 || map["mp"] != 21 || map["missing"] != -1) return 8;
                        if (map.size() != 2) return 9;
                    }
                    if (__mar_arc_live_count() != 0) return 10;
                    if (__mar_arc_header_count() != 0) return 11;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12b_custom_protocols");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Built-in T[], Slice<T>, and T[N] work with generic bounds AND polymorphic WritableSliceable/Indexable interfaces")
    void builtInArraysAndSlicesImplementProtocols(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                <C extends Indexable<ulong, int>> int sumGeneric(C c) {
                    int s = 0;
                    for (ulong i = 0; i < c.size(); i++) {
                        s += c.get(i);
                    }
                    return s;
                }

                <C extends WritableSliceable<int>> void bumpMidGeneric(C c) {
                    var sub = c.slice(1, 3);
                    sub.set(0, sub.get(0) + 10);
                }

                int sumDynamic(Indexable<ulong, int> seq) {
                    int s = 0;
                    for (ulong i = 0; i < seq.size(); i++) {
                        s += seq[i];
                    }
                    return s;
                }

                void doubleMidDynamic(WritableSliceable<int> ws) {
                    WritableSliceable<int> sub = ws[1..3];
                    sub[0] = sub[0] * 2;
                    sub[1] = sub[1] * 2;
                }

                int main() {
                    {
                        // 1. Heap T[]
                        int[] arr = new int[4];
                        arr[0] = 1; arr[1] = 2; arr[2] = 3; arr[3] = 4;
                        if (sumGeneric(arr) != 10) return 1;
                        bumpMidGeneric(arr); // arr[1] becomes 12
                        if (arr[1] != 12) return 2;

                        // 2. Slice<T>
                        Slice<int> view = arr[0..4];
                        if (sumGeneric(view) != 20) return 3;

                        // 3. Fixed array T[N]
                        int[4] fixed = { 5, 6, 7, 8 };
                        if (sumGeneric(fixed) != 26) return 4;
                        fixed.set(0, 50);
                        if (fixed.get(0) != 50) return 5;

                        // 4. Polymorphic interface dispatch (boxing T[], Slice<T>, T[N] into WritableSliceable<int> / Indexable<ulong, int>)
                        WritableSliceable<int> wsArr = arr;
                        doubleMidDynamic(wsArr); // arr[1]=24, arr[2]=6 -> total = 1 + 24 + 6 + 4 = 35
                        if (arr[1] != 24 || arr[2] != 6) return 6;
                        if (sumDynamic(arr) != 35) return 7;
                        if (sumDynamic(arr[1..3]) != 30) return 8;

                        // Slicing a boxed fixed array keeps the boxed copy alive via ARC
                        Sliceable<int> slFixed = fixed;
                        Sliceable<int> subFixed = slFixed[1..3]; // 6, 7
                        if (sumDynamic(subFixed) != 13) return 9;

                        // Direct .get() out of bounds throws IndexOutOfBoundsException
                        int caught = 0;
                        try {
                            int bad = arr.get(99);
                        } catch (IndexOutOfBoundsException e) {
                            caught = 1;
                        }
                        if (caught != 1) return 10;
                    }
                    if (__mar_arc_live_count() != 0) return 11;
                    if (__mar_arc_header_count() != 0) return 12;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12b_builtin_array_protocols");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: @Expose and weak fields work properly on static dummies")
    void staticDummyExposeAndWeakFields(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Node {
                    public int id;
                    public Node(int id) { this.id = id; }
                }

                dummy Stats {
                    int raw;
                    @Expose int primary;
                    weak Node parent;
                }

                int main() {
                    {
                        Node n = new Node(42);
                        Stats s = { raw: 10, primary: 99, parent: n };
                        if (!(s has int p && p == 99)) return 1;
                        if (s.parent.id != 42) return 2;
                        n = null;
                        if (s.parent != null) return 3;
                    }
                    if (__mar_arc_live_count() != 0) return 4;
                    if (__mar_arc_header_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage12b_dummy_expose_weak");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: read-only Indexable rejects writes (E3030), and separate Sliceable+WritableIndexable emits suppressible W2010")
    void semanticProtocolChecksAndRedundantWarning() throws Exception {
        // 1. Read-only Indexable rejects x[0] = v and x[0]++
        SemanticModel m1 = check("""
                class ReadOnlyList implements Indexable<ulong, int> {
                    public int get(ulong i) { return 0; }
                    public ulong size() { return 0; }
                }
                void test(ReadOnlyList r) {
                    int ok = r[0];
                    r[0] = 5;
                    r[0]++;
                }
                """);
        assertEquals(2, m1.diagnostics().errors().stream().filter(d -> "E3030".equals(d.code())).count(),
                "Expected 2 E3030 errors on read-only Indexable, got: " + m1.diagnostics().errors());

        // 2. Implementing Sliceable<T> and WritableIndexable<ulong, T> separately emits W2010
        SemanticModel m2 = check("""
                class Awkward implements Sliceable<int>, WritableIndexable<ulong, int> {
                    public int get(ulong i) { return 0; }
                    public void set(ulong i, int v) {}
                    public ulong size() { return 0; }
                    public Sliceable<int> slice(ulong s, ulong e) { return this; }
                }
                """);
        assertFalse(m2.hasErrors(), "Should compile without errors: " + m2.diagnostics().errors());
        assertTrue(m2.diagnostics().warnings().stream().anyMatch(d -> "W2010".equals(d.code())),
                "Expected W2010 warning, got: " + m2.diagnostics().warnings());

        // 3. @SuppressWarnings("writable-sliceable") suppresses W2010
        SemanticModel m3 = check("""
                @SuppressWarnings("writable-sliceable")
                class Suppressed implements Sliceable<int>, WritableIndexable<ulong, int> {
                    public int get(ulong i) { return 0; }
                    public void set(ulong i, int v) {}
                    public ulong size() { return 0; }
                    public Sliceable<int> slice(ulong s, ulong e) { return this; }
                }
                """);
        assertFalse(m3.hasErrors(), "Should compile without errors: " + m3.diagnostics().errors());
        assertTrue(m3.diagnostics().warnings().stream().noneMatch(d -> "W2010".equals(d.code())),
                "Expected W2010 to be suppressed, got: " + m3.diagnostics().warnings());

        // 4. Implementing WritableSliceable<T> directly does NOT emit W2010
        SemanticModel m4 = check("""
                class Clean implements WritableSliceable<int> {
                    public int get(ulong i) { return 0; }
                    public void set(ulong i, int v) {}
                    public ulong size() { return 0; }
                    public WritableSliceable<int> slice(ulong s, ulong e) { return this; }
                }
                """);
        assertFalse(m4.hasErrors(), "Should compile without errors: " + m4.diagnostics().errors());
        assertTrue(m4.diagnostics().warnings().stream().noneMatch(d -> "W2010".equals(d.code())),
                "WritableSliceable should not trigger W2010, got: " + m4.diagnostics().warnings());
    }
}
