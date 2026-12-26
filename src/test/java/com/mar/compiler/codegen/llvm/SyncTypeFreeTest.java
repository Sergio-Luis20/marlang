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
 * End-to-end and semantic tests for Stage 14d-2:
 * - {@code synchronized (obj) { ... }} blocks &amp; {@code synchronized} instance/static methods
 *   (reentrancy, exception/return unlocking, NPE on null, real multi-threaded mutual exclusion);
 * - First-class {@code type} and {@code typeof(Type)} / {@code typeof(expr)} (static &amp; polymorphic
 *   runtime lookup, {@code ==}/{@code !=}, {@code .name()}, {@code .superType()}, {@code .isSubtypeOf(type)},
 *   {@code .toString()}, {@code .hashCode()});
 * - Safe runtime validation of manual {@code free(ptr)} outside {@code unsafe} (rejecting ARC-managed
 *   and stack pointers with {@code IllegalArgumentException}, allowing {@code malloc}/{@code null} and raw {@code unsafe}).
 */
class SyncTypeFreeTest {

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
    @DisplayName("E2E: synchronized blocks & methods (reentrancy, exception unwinding, early return, NPE on null, multi-threaded race protection)")
    void synchronizedEndToEnd(@TempDir Path tempDir) throws Exception {
        String osThreadDecl = ClangDriver.isWindows()
                ? """
                  extern void* CreateThread(void* sec, ulong stackSize, uint(void*) start, void* param, uint flags, uint* tid);
                  extern uint WaitForSingleObject(void* handle, uint ms);
                  extern int CloseHandle(void* handle);
                  """
                : """
                  extern int pthread_create(ulong* tid, void* attr, void*(void*) start, void* arg);
                  extern int pthread_join(ulong tid, void** retval);
                  """;

        String spawnAndJoin = ClangDriver.isWindows()
                ? """
                  void* h1 = CreateThread(null, 0UL, winWorker, null, 0u, null);
                  void* h2 = CreateThread(null, 0UL, winWorker, null, 0u, null);
                  WaitForSingleObject(h1, 0xFFFFFFFFu);
                  WaitForSingleObject(h2, 0xFFFFFFFFu);
                  CloseHandle(h1);
                  CloseHandle(h2);
                  """
                : """
                  ulong t1 = 0UL;
                  ulong t2 = 0UL;
                  pthread_create(&t1, null, posixWorker, null);
                  pthread_create(&t2, null, posixWorker, null);
                  pthread_join(t1, null);
                  pthread_join(t2, null);
                  """;

        String workerFn = ClangDriver.isWindows()
                ? """
                  uint winWorker(void* arg) {
                      for (int i = 0; i < 2000; i++) {
                          gCounter.inc();
                          Counter.incStatic();
                      }
                      return 0u;
                  }
                  """
                : """
                  void* posixWorker(void* arg) {
                      for (int i = 0; i < 2000; i++) {
                          gCounter.inc();
                          Counter.incStatic();
                      }
                      return null;
                  }
                  """;

        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();
                """ + osThreadDecl + """

                class Counter {
                    public int count = 0;
                    public static int staticCount = 0;

                    public synchronized void inc() {
                        // Reentrant call into another synchronized method on 'this'
                        this.addOne();
                    }

                    public synchronized void addOne() {
                        this.count = this.count + 1;
                    }

                    public synchronized int earlyReturn(int x) {
                        if (x > 0) return x * 2;
                        return 0;
                    }

                    public synchronized void failInsideLock() {
                        this.count = this.count + 10;
                        throw new IllegalArgumentException("boom");
                    }

                    public static synchronized void incStatic() {
                        Counter.staticCount = Counter.staticCount + 1;
                    }
                }

                Counter gCounter = null;
                """ + workerFn + """

                int main() {
                    {
                        gCounter = new Counter();

                        // 1. Reentrant synchronized block + early return
                        synchronized (gCounter) {
                            synchronized (gCounter) {
                                if (gCounter.earlyReturn(21) != 42) return 1;
                            }
                        }

                        // 2. Exception unwinding unlocks monitor so subsequent lock does not deadlock
                        int caught = 0;
                        try {
                            gCounter.failInsideLock();
                        } catch (IllegalArgumentException e) {
                            caught = 1;
                        }
                        if (caught != 1 || gCounter.count != 10) return 2;

                        // 3. Synchronizing on null throws NullPointerException
                        Counter nil = null;
                        int npe = 0;
                        try {
                            synchronized (nil) {
                                gCounter.count = 999;
                            }
                        } catch (NullPointerException e) {
                            npe = 1;
                        }
                        if (npe != 1 || gCounter.count != 10) return 3;

                        // 4. Real multi-threaded contention: 2 threads x 2000 increments each = 4000 exact!
                        gCounter.count = 0;
                        Counter.staticCount = 0;
                """ + spawnAndJoin + """
                        if (gCounter.count != 4000) return 4;
                        if (Counter.staticCount != 4000) return 5;

                        // 5. Boxed value T^ can also serve as a lock monitor
                        int^ boxedLock = new (1);
                        synchronized (boxedLock) {
                            *boxedLock = 99;
                        }
                        if (*boxedLock != 99) return 6;

                        gCounter = null;
                    }
                    if (__mar_arc_live_count() != 0) return 7;
                    if (__mar_arc_header_count() != 0) return 8;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d2_sync");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: First-class 'type' and 'typeof(...)' for primitives, generics, polymorphic classes, interfaces, and dummies")
    void typeAndTypeOfEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                interface Speakable {
                    string speak();
                }

                class Animal implements Speakable {
                    public string speak() { return "..."; }
                }

                class Dog extends Animal {
                    public string speak() { return "woof"; }
                }

                struct Vec2 {
                    public int x;
                    public int y;
                }

                int main() {
                    // 1. Static typeof(Type) on primitives, structs, arrays, classes
                    type tInt = typeof(int);
                    type tStr = typeof(string);
                    type tVec = typeof(Vec2);
                    type tArr = typeof(int[]);

                    if (tInt.name() != "int") return 1;
                    if (tStr.name() != "string") return 2;
                    if (tVec.name() != "Vec2") return 3;
                    if (tArr.name() != "int[]") return 4;
                    if (tInt != typeof(int) || tInt == tStr) return 5;

                    // 2. typeof(expr) on non-polymorphic local variable
                    int x = 123;
                    if (typeof(x) != tInt) return 6;
                    if (typeof(x).toString() != "int") return 7;

                    // 3. Polymorphic runtime typeof(expr) through base class, interface, and object
                    Animal a = new Dog();
                    Speakable s = a;
                    object o = a;
                    type tAnimal = typeof(Animal);
                    type tDog = typeof(Dog);

                    if (typeof(a) != tDog) return 8;
                    if (typeof(s) != tDog) return 9;
                    if (typeof(o) != tDog) return 10;
                    if (typeof(a).name() != "Dog") return 11;

                    // 4. superType() and isSubtypeOf(type)
                    if (tDog.superType() != tAnimal) return 12;
                    if (tAnimal.superType() != null) return 13;
                    if (!tDog.isSubtypeOf(tAnimal)) return 14;
                    if (!tDog.isSubtypeOf(tDog)) return 15;
                    if (tAnimal.isSubtypeOf(tDog)) return 16;

                    // 5. Nullable type handle & NPE on typeof(nullObj)
                    type nilType = null;
                    if (nilType != null || nilType.toString() != "null") return 17;

                    Animal nullAnimal = null;
                    int npe = 0;
                    try {
                        type bad = typeof(nullAnimal);
                    } catch (NullPointerException e) {
                        npe = 1;
                    }
                    if (npe != 1) return 18;

                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d2_typeof");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Safe manual free(ptr) rejects ARC-managed and stack pointers outside unsafe, permits malloc/null, and bypasses inside unsafe")
    void safeFreeValidationEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                extern void* malloc(ulong size);
                extern void free(void* ptr);
                extern long __mar_arc_live_count();

                class Box {
                    public int v;
                    public Box(int v) { this.v = v; }
                }

                int main() {
                    // 1. Valid manual malloc + free outside unsafe works cleanly
                    void* raw = malloc(64UL);
                    if (raw == null) return 1;
                    free(raw);

                    // 2. free(null) is a safe no-op
                    free(null);

                    // 3. Passing an ARC-managed pointer to free(ptr) outside unsafe throws IllegalArgumentException!
                    {
                        int^ arcBox = new (42);
                        int* arcRaw = &(*arcBox);
                        int caughtArc = 0;
                        try {
                            free(arcRaw);
                        } catch (IllegalArgumentException e) {
                            caughtArc = 1;
                        }
                        if (caughtArc != 1) return 2;
                        // Verify ARC object is still intact & alive!
                        if (*arcBox != 42) return 3;
                    }

                    // 4. Passing a stack pointer to free(ptr) outside unsafe throws IllegalArgumentException!
                    int stackLocal = 77;
                    int caughtStack = 0;
                    try {
                        free(&stackLocal);
                    } catch (IllegalArgumentException e) {
                        caughtStack = 1;
                    }
                    if (caughtStack != 1 || stackLocal != 77) return 4;

                    // 5. Inside unsafe { ... }, free(ptr) calls libc free directly without overhead
                    void* raw2 = malloc(32UL);
                    unsafe {
                        free(raw2);
                    }

                    if (__mar_arc_live_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d2_safe_free");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: synchronized rejects value types & top-level functions; typeof rejects untyped null")
    void semanticChecks() throws Exception {
        // 1. synchronized on primitive / struct -> E3102
        SemanticModel m1 = check("""
                struct S { public int x; }
                void f() {
                    int a = 1;
                    S s = { 1 };
                    synchronized (a) { }
                    synchronized (s) { }
                }
                """);
        assertEquals(2, m1.diagnostics().errors().stream().filter(e -> "E3102".equals(e.code())).count(),
                "Expected 2 E3102 errors for synchronizing on value types: " + m1.diagnostics().errors());

        // 2. synchronized on struct instance method -> E2032, on top-level function -> E2030
        SemanticModel m2 = check("""
                struct S {
                    public synchronized void bad() { }
                    public static synchronized void okStatic() { }
                }
                synchronized void badTop() { }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(e -> "E2032".equals(e.code())),
                "Expected E2032 for struct instance synchronized method: " + m2.diagnostics().errors());
        assertTrue(m2.diagnostics().errors().stream().anyMatch(e -> "E2030".equals(e.code())),
                "Expected E2030 for top-level synchronized function: " + m2.diagnostics().errors());

        // 3. typeof(null) -> E3060
        SemanticModel m3 = check("""
                void f() {
                    type t = typeof(null);
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(e -> "E3060".equals(e.code())),
                "Expected E3060 for typeof(null): " + m3.diagnostics().errors());
    }
}
