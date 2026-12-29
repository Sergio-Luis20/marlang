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
 * End-to-end tests for Stage 10A: Automatic Reference Counting (ARC) runtime,
 * 16-byte inline header, drop functions, scope/assignment/return/loop/exception unwinding,
 * strings, arrays, structs with managed fields, interfaces, and AllocationException.
 */
class ArcMemoryManagementTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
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

    @Test
    @DisplayName("E2E ARC: single object freed immediately on scope exit")
    void singleObjectFreedOnScopeExit(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Box {
                    public int value;
                    public Box(int v) { this.value = v; }
                }

                int main() {
                    if (__mar_arc_live_count() != 0) return 1;
                    {
                        Box b = new Box(42);
                        if (b.value != 42) return 2;
                        if (__mar_arc_live_count() != 1) return 3;
                    }
                    if (__mar_arc_live_count() != 0) return 4;
                    if (__mar_arc_header_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_scope_exit");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: shared reference, reassignment, null overwrite, and self-assignment")
    void sharedReferenceAndReassignmentAndSelfAssign(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Item {
                    public int id;
                    public Item(int id) { this.id = id; }
                }

                int main() {
                    {
                        Item a = new Item(1);
                        Item b = a;
                        if (__mar_arc_live_count() != 1) return 1;

                        // Self-assignment must retain before releasing
                        a = a;
                        if (a.id != 1 || __mar_arc_live_count() != 1) return 2;

                        // Reassign a -> Item(1) still kept alive by b
                        a = new Item(2);
                        if (__mar_arc_live_count() != 2) return 3;

                        // Overwrite b -> Item(1) freed immediately
                        b = null;
                        if (__mar_arc_live_count() != 1) return 4;
                        if (a.id != 2) return 5;
                    }
                    if (__mar_arc_live_count() != 0) return 6;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_shared_reassign");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: recursive and polymorphic drop through subclasses and dynamic strings")
    void recursiveDropThroughNestedClassesAndPolymorphism(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Leaf {
                    public int x;
                    public Leaf(int x) { this.x = x; }
                }

                class Base {
                    public int id;
                    public Base(int id) { this.id = id; }
                }

                class Derived extends Base {
                    public Leaf child;
                    public string label;
                    public Derived(int id, Leaf c, string lbl) {
                        super(id);
                        this.child = c;
                        this.label = lbl;
                    }
                }

                int main() {
                    {
                        string dynLabel = "item-" + 99;
                        // Base ref holds Derived instance -> polymorphic drop must release Leaf and dynLabel
                        Base poly = new Derived(7, new Leaf(123), dynLabel);
                        if (__mar_arc_live_count() != 3) return 1;
                    }
                    if (__mar_arc_live_count() != 0) return 2;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_polymorphic_drop");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: discarded temporaries and returned object ownership")
    void discardedTemporariesAndReturnValueOwnership(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Node {
                    public int v;
                    public Node(int v) { this.v = v; }
                    public int getV() { return this.v; }
                }

                Node makeNode(int v) {
                    Node local = new Node(v);
                    return local;
                }

                int main() {
                    // Discarded temporary freed immediately at end of statement
                    new Node(10).getV();
                    if (__mar_arc_live_count() != 0) return 1;

                    // Discarded return value freed at end of statement
                    makeNode(20);
                    if (__mar_arc_live_count() != 0) return 2;

                    {
                        Node kept = makeNode(30);
                        if (kept.v != 30) return 3;
                        if (__mar_arc_live_count() != 1) return 4;
                    }
                    if (__mar_arc_live_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_temps_returns");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: loop iterations, break, continue, and early return leave zero leaks")
    void loopIterationsBreakContinueAndEarlyReturnNoLeaks(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Payload {
                    public int n;
                    public Payload(int n) { this.n = n; }
                }

                int earlyExit(int limit) {
                    Payload outer = new Payload(100);
                    for (int i = 0; i < 10; i++) {
                        Payload p = new Payload(i);
                        if (i == 2) {
                            continue;
                        }
                        if (i == limit) {
                            return outer.n + p.n;
                        }
                    }
                    return 0;
                }

                int main() {
                    int sum = 0;
                    for (int i = 0; i < 50; i++) {
                        Payload p = new Payload(i);
                        string s = "n=" + i + "!";
                        sum += p.n;
                        if (i == 10) {
                            break;
                        }
                    }
                    if (__mar_arc_live_count() != 0) return 1;

                    int r = earlyExit(5);
                    if (r != 105) return 2;
                    if (__mar_arc_live_count() != 0) return 3;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_loops_control");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: exception unwinding, catch, finally, and try-with-resources leave zero leaks")
    void exceptionUnwindingAndTryWithResourcesNoLeaks(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                int closedCount = 0;

                class Res implements Closeable {
                    public string name;
                    public Res(string name) { this.name = name; }
                    public void close() { closedCount++; }
                }

                class Temp {
                    public int x;
                    public Temp(int x) { this.x = x; }
                }

                void deepThrow() {
                    Temp t1 = new Temp(1);
                    Temp t2 = new Temp(2);
                    throw new Exception("boom-" + t1.x + "-" + t2.x);
                }

                int main() {
                    boolean caught = false;
                    try {
                        try (Res r = new Res("res-" + 1)) {
                            Temp inner = new Temp(3);
                            deepThrow();
                        }
                    } catch (Exception e) {
                        caught = e.getMessage() == "boom-1-2";
                    } finally {
                        Temp fin = new Temp(4);
                    }
                    if (!caught) return 1;
                    if (closedCount != 1) return 2;
                    if (__mar_arc_live_count() != 0) return 3;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_exceptions_twr");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: heap arrays, structs with managed fields, and interfaces freed cleanly")
    void heapArraysAndManagedStructsAndInterfacesFreedCleanly(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                interface Speaker {
                    public int speak();
                }

                class Dog implements Speaker {
                    public int age;
                    public Dog(int age) { this.age = age; }
                    public int speak() { return this.age; }
                }

                struct Holder {
                    public Dog dog;
                    public string tag;
                    public Holder(Dog d, string t) {
                        this.dog = d;
                        this.tag = t;
                    }
                }

                int main() {
                    {
                        Dog[] dogs = new Dog[3];
                        Dog[] view = dogs;
                        view[0] = new Dog(1);
                        view[1] = new Dog(2);
                        view[2] = new Dog(3);
                        // 1 heap array buffer + 3 Dogs = 4
                        if (__mar_arc_live_count() != 4) return 1;

                        // Overwrite element 1 releases Dog(2)
                        view[1] = new Dog(20);
                        if (__mar_arc_live_count() != 4) return 2;

                        Speaker s = view[1];
                        if (s.speak() != 20) return 3;

                        Holder h = Holder(new Dog(9), "tag-" + 9);
                        if (h.dog.age != 9) return 4;
                    }
                    if (__mar_arc_live_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_arrays_structs_ifaces");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E ARC: dynamic dummy entries and built-in AllocationException freed cleanly")
    void dynamicDummyAndAllocationExceptionBuiltin(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Tag {
                    public int v;
                    public Tag(int v) { this.v = v; }
                }

                int main() {
                    {
                        dummy d = {
                            Tag t: new Tag(55),
                            string msg: "hello-" + 55
                        }
                        Tag extracted = d.t;
                        if (extracted.v != 55) return 1;
                        d.t = new Tag(77);
                        d.clear();
                    }
                    if (__mar_arc_live_count() != 0) return 2;

                    // Verify AllocationException is a built-in subclass of Exception
                    boolean caughtAlloc = false;
                    try {
                        throw new AllocationException("out of memory");
                    } catch (AllocationException ae) {
                        caughtAlloc = ae.getMessage() == "out of memory";
                    }
                    if (!caughtAlloc) return 3;
                    if (__mar_arc_live_count() != 0) return 4;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_dummy_alloc_ex");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Repeated string.toCReady() on heap-allocated strings preserves refcount (no UAF, zero ARC leaks)")
    void stringToCReadyPreservesHeapRefcountAndLeaksZero(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                struct PathBox {
                    private string raw;
                    public PathBox(string s) {
                        this.raw = s;
                    }
                    public string value => raw;
                }

                interface Ops {
                    boolean check(PathBox p);
                    void finish(PathBox p);
                    default void runAll(PathBox p) {
                        if (!check(p)) return;
                        finish(p);
                    }
                }

                class Impl implements Ops {
                    @Override
                    public boolean check(PathBox p) {
                        string c1 = p.value.toCReady();
                        string c2 = p.value.toCReady();
                        return c1 == c2 && c1.length == p.value.length;
                    }

                    @Override
                    public void finish(PathBox p) {
                        string c3 = p.value.toCReady();
                        if (c3 != "dir/sub/file_42") {
                            throw new IllegalStateException("Corrupted heap string after toCReady");
                        }
                    }
                }

                int exercise() {
                    int n = 42;
                    PathBox p = PathBox("dir/sub/file_\\{n}");
                    Ops ops = new Impl();
                    for (int i = 0; i < 10; i++) {
                        ops.runAll(p);
                    }
                    if (p.value != "dir/sub/file_42") {
                        return 1;
                    }
                    return 0;
                }

                int main() {
                    long before = __mar_arc_live_count();
                    int rc = exercise();
                    if (rc != 0) return rc;
                    long after = __mar_arc_live_count();
                    if (after != before) return 99;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "arc_to_c_ready_uaf");
        assertEquals(0, res.exitCode(), res.output());
    }
}
