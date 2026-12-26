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
 * End-to-end, IR, and semantic tests for Stage 13:
 * - Default array/slice/fixed-array bounds checking ({@code IndexOutOfBoundsException});
 * - Static Bounds Check Elimination (BCE) on fixed-array literals and canonical bounded {@code for} loops;
 * - Lexical {@code unsafe { ... }} and {@code safe { ... }} statements and expressions;
 * - {@code @UnsafeCall} polymorphic dispatch via paired [safe, unsafe] vtable/itable slots on free functions,
 *   classes, inheritance overrides, default interface methods, generic {@code WritableSliceable<T>}, and built-in arrays;
 * - Compile-time rejection of {@code @UnsafeCall} on abstract / non-default interface methods ({@code E2067}),
 *   missing/mismatched safe sibling ({@code E2068}/{@code E2069}), duplicates ({@code E2070}),
 *   and suppressible redundancy warnings ({@code W2011}).
 */
class UnsafeAndBoundsCheckingTest {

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

    private String emitIr(String source) throws Exception {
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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    private static String extractFunctionIr(String rawIr, String symbolPrefix) {
        String ir = rawIr.replace("\r\n", "\n");
        int symIdx = ir.indexOf("@" + symbolPrefix);
        assertTrue(symIdx >= 0, () -> "Symbol @" + symbolPrefix + " not found in IR:\n" + ir);
        int start = ir.lastIndexOf("define ", symIdx);
        assertTrue(start >= 0, () -> "Missing 'define' header for @" + symbolPrefix);
        int end = ir.indexOf("\n}", start);
        assertTrue(end > start, () -> "Missing closing '}' for @" + symbolPrefix);
        return ir.substring(start, end + 2);
    }

    @Test
    @DisplayName("E2E: Default bounds checking on T[], Slice<T>, and T[N] throws IndexOutOfBoundsException; !! stays checked in unsafe")
    void defaultBoundsCheckingAndSafeInsideUnsafe(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Box {
                    public int v;
                    public Box(int v) { this.v = v; }
                }

                int main() {
                    {
                        int[] arr = new int[4];
                        for (int i = 0; i < arr.length; i++) {
                            arr[i] = (i + 1) * 10;
                        }

                        // 1. Out-of-bounds positive & negative index on T[]
                        int caught = 0;
                        int neg = -1;
                        try { int x = arr[4]; } catch (IndexOutOfBoundsException e) { caught |= 1; }
                        try { int x = arr[neg]; } catch (IndexOutOfBoundsException e) { caught |= 2; }
                        try { arr[9] = 1; } catch (IndexOutOfBoundsException e) { caught |= 4; }

                        // 2. Out-of-bounds on Slice<T>
                        Slice<int> mid = arr[1..3]; // [20, 30]
                        try { int x = mid[2]; } catch (IndexOutOfBoundsException e) { caught |= 8; }
                        try { int x = mid[neg]; } catch (IndexOutOfBoundsException e) { caught |= 16; }

                        // 3. Out-of-bounds on fixed-size array T[N] with dynamic index
                        int[3] fixed = { 5, 6, 7 };
                        int dynIdx = 3;
                        try { int x = fixed[dynIdx]; } catch (IndexOutOfBoundsException e) { caught |= 32; }
                        try { int x = fixed[neg]; } catch (IndexOutOfBoundsException e) { caught |= 64; }

                        if (caught != 127) return 1;

                        // 4. unsafe expression yields unchecked value; safe block inside unsafe restores bounds check!
                        int val = unsafe {
                            int y = arr[2];
                            int restored = 0;
                            safe {
                                try {
                                    int boom = arr[10];
                                } catch (IndexOutOfBoundsException e) {
                                    restored = 1;
                                }
                            }
                            if (restored != 1) yield -1;

                            // 5. Explicit '!!' MUST remain checked even inside unsafe!
                            Box nil = null;
                            int npeCaught = 0;
                            try {
                                Box nonNil = nil!!;
                            } catch (NullPointerException e) {
                                npeCaught = 1;
                            }
                            if (npeCaught != 1) yield -2;

                            yield y;
                        };
                        if (val != 30) return 2;

                        // 6. safe expression nested inside unsafe statement
                        int safeVal = 0;
                        unsafe {
                            safeVal = safe {
                                yield arr[1] + mid[1];
                            };
                        }
                        if (safeVal != 50) return 3;
                    }
                    if (__mar_arc_live_count() != 0) return 4;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage13_bounds_and_safety");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("IR + E2E: Static BCE eliminates bounds checks completely in canonical loops and fixed-array constants")
    void staticBoundsCheckEliminationVerifiedInIr(@TempDir Path tempDir) throws Exception {
        String source = """
                int sumSlice(int[] arr) {
                    int total = 0;
                    for (ulong i = 0; i < arr.length; i++) {
                        total += arr[i];
                    }
                    return total;
                }

                int sumFixed(int[4] arr) {
                    int total = arr[0] + arr[3];
                    for (int i = 0; i < 4; i += 1) {
                        total += arr[i];
                    }
                    return total;
                }

                int readUnsafe(int[] arr, int idx) {
                    unsafe {
                        return arr[idx];
                    }
                }

                int main() {
                    int[] a = new int[4];
                    a[0] = 1; a[1] = 2; a[2] = 3; a[3] = 4;
                    int[4] f = { 1, 2, 3, 4 };
                    if (sumSlice(a) != 10) return 1;
                    if (sumFixed(f) != 15) return 2;
                    if (readUnsafe(a, 2) != 3) return 3;
                    return 0;
                }
                """;
        String ir = emitIr(source);
        String sumSliceIr = extractFunctionIr(ir, "mar_f_8_sumSlice");
        assertFalse(sumSliceIr.contains("idx.oob"),
                "Expected BCE to eliminate bounds check in sumSlice:\n" + sumSliceIr);

        String sumFixedIr = extractFunctionIr(ir, "mar_f_8_sumFixed");
        assertFalse(sumFixedIr.contains("idx.oob"),
                "Expected BCE to eliminate bounds check in sumFixed:\n" + sumFixedIr);

        String readUnsafeIr = extractFunctionIr(ir, "mar_f_10_readUnsafe");
        assertFalse(readUnsafeIr.contains("idx.oob"),
                "Expected unsafe block to eliminate bounds check in readUnsafe:\n" + readUnsafeIr);
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage13_bce");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: @UnsafeCall polymorphic dispatch on free functions, classes, interfaces (without @UnsafeCall on abstract iface methods!), default interface methods, and built-in arrays")
    void unsafeCallPolymorphicDispatchE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                // 1. Free function pair: safe vs @UnsafeCall
                int compute(int x) {
                    return x + 1;
                }
                @UnsafeCall
                int compute(int x) {
                    int fromSafe = safe { yield compute(x); };
                    return fromSafe + 100;
                }

                // 2. Interface with default method + @UnsafeCall default sibling (allowed!)
                interface FastDefault {
                    public default int ping() { return 1; }
                    @UnsafeCall
                    public default int ping() { return 2; }
                }
                class UsesDefault implements FastDefault {}

                // 3. Generic list implementing WritableSliceable<T> (pure abstract interface, NO @UnsafeCall on interface!)
                class MiniList<T> implements WritableSliceable<T> {
                    private T[] data;
                    private ulong count;
                    public int safeHits = 0;
                    public int unsafeHits = 0;

                    public MiniList(T[] backing, ulong count) {
                        this.data = backing;
                        this.count = count;
                    }

                    public T get(ulong index) {
                        this.safeHits++;
                        if (index >= this.count) throw new IndexOutOfBoundsException("oob");
                        return this.data[index];
                    }

                    @UnsafeCall
                    public T get(ulong index) {
                        this.unsafeHits++;
                        return this.data[index];
                    }

                    public void set(ulong index, T value) {
                        this.safeHits++;
                        if (index >= this.count) throw new IndexOutOfBoundsException("oob");
                        this.data[index] = value;
                    }

                    @UnsafeCall
                    public void set(ulong index, T value) {
                        this.unsafeHits++;
                        this.data[index] = value;
                    }

                    public ulong size() { return this.count; }

                    public MiniList<T> slice(ulong start, ulong end) {
                        return new MiniList<T>(this.data[start..end].toArray(), end - start);
                    }
                }

                // 4. Class hierarchy: Base has NO @UnsafeCall, Sub adds @UnsafeCall; Sub2 overrides safe only -> no stale @UnsafeCall!
                class PlainBase {
                    public int tag() { return 1; }
                }
                class FastChild extends PlainBase {
                    @Override
                    public int tag() { return 2; }
                    @UnsafeCall
                    public int tag() { return 20; }
                }
                class SafeOnlyGrandchild extends FastChild {
                    @Override
                    public int tag() { return 3; }
                }

                int helperSafeCaller(Indexable<ulong, int> seq) {
                    return seq[0];
                }

                int main() {
                    {
                        // Free function dispatch
                        if (compute(5) != 6) return 1;
                        int ures = unsafe { yield compute(5); };
                        if (ures != 106) return 2;

                        // Default interface method + @UnsafeCall default sibling
                        FastDefault fd = new UsesDefault();
                        if (fd.ping() != 1) return 20;
                        int uPing = unsafe { yield fd.ping(); };
                        if (uPing != 2) return 21;

                        // Polymorphic interface dispatch via WritableSliceable<int>
                        int[] buf = new int[3];
                        buf[0] = 11; buf[1] = 22; buf[2] = 33;
                        MiniList<int> list = new MiniList<int>(buf, 3);
                        WritableSliceable<int> iface = list;

                        int a = iface[0]; // safe -> safeHits = 1
                        int b = unsafe {
                            iface[1] = 220; // unsafe -> unsafeHits = 1
                            int c = iface[1]; // unsafe -> unsafeHits = 2
                            int d = helperSafeCaller(iface); // safe (non-propagating!) -> safeHits = 2
                            int e = safe { yield iface[2]; }; // safe -> safeHits = 3
                            yield c + d + e;
                        };
                        if (a != 11 || b != 220 + 11 + 33) return 3;
                        if (list.safeHits != 3 || list.unsafeHits != 2) return 4;

                        // Class hierarchy via PlainBase reference
                        PlainBase p1 = new PlainBase();
                        PlainBase p2 = new FastChild();
                        PlainBase p3 = new SafeOnlyGrandchild();
                        if (p1.tag() != 1 || p2.tag() != 2 || p3.tag() != 3) return 5;
                        unsafe {
                            if (p1.tag() != 1) return 6;
                            if (p2.tag() != 20) return 7; // FastChild's @UnsafeCall dispatched via PlainBase!
                            if (p3.tag() != 3) return 8;  // SafeOnlyGrandchild does NOT call stale FastChild @UnsafeCall!
                        }

                        // Built-in array boxed to Indexable<ulong, int> uses unchecked thunk in unsafe and checked in safe
                        Indexable<ulong, int> arrIface = buf;
                        int got = unsafe { yield arrIface[1]; };
                        if (got != 220) return 9;
                        int oobCaught = 0;
                        try {
                            int bad = arrIface[99];
                        } catch (IndexOutOfBoundsException e) {
                            oobCaught = 1;
                        }
                        if (oobCaught != 1) return 10;
                    }
                    if (__mar_arc_live_count() != 0) return 11;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage13_unsafe_call");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: @UnsafeCall forbidden on abstract/non-default interface methods (E2067), sibling/duplicate/visibility errors, and suppressible W2011")
    void semanticUnsafeCallAndRedundancyDiagnostics() throws Exception {
        // 1. @UnsafeCall forbidden on abstract interface method and abstract class method -> E2067
        SemanticModel m0 = check("""
                interface BadIface {
                    public int get(int i);
                    @UnsafeCall
                    public int get(int i);
                }
                abstract class BadAbs {
                    public abstract int f();
                    @UnsafeCall
                    public abstract int f();
                }
                """);
        assertEquals(2, m0.diagnostics().errors().stream().filter(d -> "E2067".equals(d.code())).count(),
                "Expected 2 E2067 errors on abstract/non-default interface @UnsafeCall, got: " + m0.diagnostics().errors());

        // 2. @UnsafeCall without safe sibling (free function & method) -> E2068
        SemanticModel m1 = check("""
                @UnsafeCall
                int orphan(int x) { return x; }

                class A {
                    @UnsafeCall
                    public int lonely() { return 0; }
                }
                """);
        assertEquals(2, m1.diagnostics().errors().stream().filter(d -> "E2068".equals(d.code())).count(),
                "Expected 2 E2068 errors, got: " + m1.diagnostics().errors());

        // 3. Duplicate @UnsafeCall -> E2070
        SemanticModel m2 = check("""
                int f(int x) { return x; }
                @UnsafeCall int f(int x) { return x; }
                @UnsafeCall int f(int x) { return x; }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E2070".equals(d.code())),
                "Expected E2070 duplicate @UnsafeCall, got: " + m2.diagnostics().errors());

        // 4. Mismatched return type (E2068) and visibility (E2069)
        SemanticModel m3 = check("""
                class B {
                    public int m() { return 1; }
                    @UnsafeCall
                    private long m() { return 1L; }
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E2068".equals(d.code())),
                "Expected E2068 mismatched return type: " + m3.diagnostics().errors());
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E2069".equals(d.code())),
                "Expected E2069 mismatched visibility: " + m3.diagnostics().errors());

        // 5. Redundant unsafe/safe blocks emit W2011
        SemanticModel m4 = check("""
                void foo() {
                    safe { int a = 1; }
                    unsafe {
                        unsafe { int b = 2; }
                        safe {
                            safe { int c = 3; }
                        }
                    }
                }
                @UnsafeCall
                void foo() {
                    unsafe { int d = 4; }
                }
                """);
        assertFalse(m4.hasErrors(), "Unexpected errors: " + m4.diagnostics().errors());
        assertEquals(4, m4.diagnostics().warnings().stream().filter(d -> "W2011".equals(d.code())).count(),
                "Expected 4 W2011 warnings, got: " + m4.diagnostics().warnings());

        // 6. @SuppressWarnings("unsafe") / @SuppressWarnings("safe") suppresses W2011
        SemanticModel m5 = check("""
                @SuppressWarnings("unsafe")
                void bar() {
                    unsafe {
                        unsafe { int x = 1; }
                    }
                    safe { int y = 2; }
                }
                """);
        assertFalse(m5.hasErrors(), "Unexpected errors: " + m5.diagnostics().errors());
        assertTrue(m5.diagnostics().warnings().stream().noneMatch(d -> "W2011".equals(d.code())),
                "Expected W2011 to be suppressed, got: " + m5.diagnostics().warnings());
    }
}
