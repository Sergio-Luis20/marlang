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
 * End-to-end and semantic tests for Stage 14b:
 * - {@code Executor} built-in SAM interface;
 * - {@code swap (exec) { ... }}, {@code swap (exec) { yield expr; }}, {@code swap (exec) stmt;},
 *   and {@code swap (exec) -> expr};
 * - Zero-deadlock inline execution (3/4-state atomic machine fast path);
 * - Real multi-threaded OS execution with full happens-before barriers, thread-safe ARC,
 *   thread-local exception stacks, and cross-thread exception propagation;
 * - Language-wide {@code volatile} happens-before semantics ({@code load/store atomic seq_cst}
 *   and atomic reference exchange for ARC objects).
 */
class SwapAndHappensBeforeTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("E2E: Inline Executor swap (zero deadlock!), arrow shorthand, yield, local/this mutation, ARC return, and exception propagation")
    void inlineSwapNoDeadlockAndExceptions(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class InlineExecutor implements Executor {
                    public int runCount = 0;
                    public void execute(Runnable task) {
                        this.runCount++;
                        task.run(); // Runs synchronously on calling thread: MUST NOT deadlock!
                    }
                }

                class Counter {
                    public int value;
                    public Counter(int value) { this.value = value; }

                    public int bumpOn(Executor exec, int delta) {
                        // Captures 'this' and parameter 'delta' across swap
                        return swap (exec) {
                            this.value += delta;
                            yield this.value;
                        };
                    }
                }

                int main() {
                    {
                        InlineExecutor exec = new InlineExecutor();

                        // 1. Void swap mutating outer local variable directly
                        int local = 10;
                        swap (exec) {
                            local += 32;
                        }
                        if (local != 42 || exec.runCount != 1) return 1;

                        // 2. Yielding value (including ARC-managed string!) from swap block
                        string msg = swap (exec) {
                            string prefix = "val=";
                            yield prefix + local;
                        };
                        if (msg != "val=42" || exec.runCount != 2) return 2;

                        // 3. Arrow shorthand 'swap (exec) -> expr' + SAM lambda Executor
                        int doubled = swap (task -> task.run()) -> local * 2;
                        if (doubled != 84) return 3;

                        // 4. Single-statement swap body
                        int single = swap (exec) yield local + 8;
                        if (single != 50) return 4;

                        // 5. Swap inside class method capturing 'this'
                        Counter c = new Counter(100);
                        if (c.bumpOn(exec, 23) != 123 || c.value != 123) return 5;

                        // 6. Exception thrown inside swap propagates cleanly to caller's try/catch with zero ARC leaks
                        int caught = 0;
                        try {
                            int nope = swap (exec) {
                                string temp = "will be unwound " + local;
                                if (local > 0) {
                                    throw new IllegalArgumentException("boom:" + temp);
                                }
                                yield 0;
                            };
                        } catch (IllegalArgumentException e) {
                            if (e.getMessage() == "boom:will be unwound 42") {
                                caught = 1;
                            }
                        }
                        if (caught != 1) return 6;

                        // 7. Nested swap + lambda capturing mutable variable
                        int shared = 1;
                        int()^ inc = () -> { shared += 5; return shared; };
                        int nested = swap (exec) {
                            int r1 = inc();
                            int r2 = swap (exec) -> inc() + shared;
                            yield r1 + r2;
                        };
                        // r1 = 6 (shared=6), r2 = 11 + 11 = 22 -> nested = 28
                        if (nested != 28 || shared != 11) return 7;
                    }
                    if (__mar_arc_live_count() != 0) return 8;
                    if (__mar_arc_header_count() != 0) return 9;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14b_inline_swap");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Real OS thread Executor with swap (true thread handoff, happens-before, volatile, thread-safe ARC, and cross-thread exception propagation)")
    void realOsThreadSwapAndVolatileHappensBefore(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(ClangDriver.isWindows(), "Windows kernel32 CreateThread E2E test");
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                // Win32 kernel32 FFI (linked by default on Windows)
                extern void* CreateThread(void* attrs, ulong stackSize, uint(void*) startFn, void* param, uint flags, uint* threadId);
                extern uint WaitForSingleObject(void* handle, uint millis);
                extern int CloseHandle(void* handle);
                extern uint GetCurrentThreadId();
                extern void Sleep(uint ms);

                struct JobBox {
                    public Runnable task;
                }
    
                // Globals for volatile happens-before verification across OS threads
                int gPayload = 0;
                volatile int gReady = 0;
                volatile string gSharedMsg = "init";

                uint workerEntry(void* raw) {
                    JobBox* box = (JobBox*) raw;
                    // Sleep briefly so caller definitely enters the slow-path OS WaitForSingleObject!
                    Sleep(15u);
                    box.task.run();
                    return 0u;
                }

                class ThreadExecutor implements Executor {
                    public void* lastThread = null;
                    public JobBox lastJob;
                    public void execute(Runnable task) {
                        this.lastJob.task = task;
                        this.lastThread = CreateThread(null, 0UL, workerEntry, &this.lastJob, 0u, null);
                    }
                }

                // Dedicated volatile happens-before publisher thread
                uint volatilePublisher(void* unused) {
                    Sleep(10u);
                    gPayload = 98765;
                    gSharedMsg = "published-from-worker";
                    gReady = 1; // volatile seq_cst store -> happens-before caller's volatile read!
                    return 0u;
                }

                int main() {
                    {
                        uint mainTid = GetCurrentThreadId();

                        // 1. Real cross-thread swap: executes on a genuinely different OS thread!
                        ThreadExecutor exec = new ThreadExecutor();
                        int plainData = 10;
                        uint workerTid = 0u;

                        string result = swap (exec) {
                            workerTid = GetCurrentThreadId();
                            plainData = plainData * 4 + 2; // 42
                            string s = "from-thread:" + plainData;
                            yield s;
                        };
                        WaitForSingleObject(exec.lastThread, 0xFFFFFFFFu);
                        CloseHandle(exec.lastThread);

                        if (workerTid == 0u || workerTid == mainTid) return 1;
                        if (plainData != 42) return 2;
                        if (result != "from-thread:42") return 3;

                        // 2. Cross-thread exception thrown on worker thread and caught on main thread!
                        int caughtRemote = 0;
                        try {
                            swap (exec) {
                                string s = "remote-err";
                                throw new IllegalArgumentException(s);
                            }
                        } catch (IllegalArgumentException e) {
                            if (e.getMessage() == "remote-err") {
                                caughtRemote = 1;
                            }
                        }
                        WaitForSingleObject(exec.lastThread, 0xFFFFFFFFu);
                        CloseHandle(exec.lastThread);
                        if (caughtRemote != 1) return 4;

                        // 3. Standalone volatile happens-before (outside of swap!)
                        void* pubThread = CreateThread(null, 0UL, volatilePublisher, null, 0u, null);
                        while (gReady == 0) {
                            Sleep(1u);
                        }
                        // Because gReady write happens-before gReady read, gPayload and gSharedMsg MUST be visible!
                        if (gPayload != 98765) return 5;
                        if (gSharedMsg != "published-from-worker") return 6;
                        WaitForSingleObject(pubThread, 0xFFFFFFFFu);
                        CloseHandle(pubThread);
                        gSharedMsg = "";
                    }
                    if (__mar_arc_live_count() != 0) return 7;
                    if (__mar_arc_header_count() != 0) return 8;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14b_real_thread_swap");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("IR + Semantic: volatile emits atomic seq_cst, thread_local ARC/EX stacks, and semantic errors for invalid swap/volatile")
    void semanticAndIrHappensBeforeChecks() throws Exception {
        // 1. Verify LLVM IR has thread_local ARC/EX stacks and atomic seq_cst for volatile
        String ir = emitIr("""
                volatile int flag = 0;
                int main() {
                    flag = 1;
                    int v = flag;
                    return v - 1;
                }
                """);
        assertTrue(ir.contains("store atomic i32 1, ptr @mar_g_4_flag seq_cst, align 4"),
                "Expected seq_cst atomic store for volatile global:\n" + ir);
        assertTrue(ir.contains("load atomic i32, ptr @mar_g_4_flag seq_cst, align 4"),
                "Expected seq_cst atomic load for volatile global:\n" + ir);
        assertTrue(ir.contains("@__mar_arc_top = linkonce_odr thread_local global ptr null"),
                "Expected thread_local @__mar_arc_top:\n" + ir);

        // 2. Non-Executor passed to swap -> E3100
        SemanticModel m1 = check("""
                void f() {
                    swap (123) { }
                }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E3100".equals(d.code())),
                "Expected E3100 for non-Executor in swap: " + m1.diagnostics().errors());

        // 3. 'return' crossing swap boundary -> E3093
        SemanticModel m2 = check("""
                int f(Executor e) {
                    swap (e) {
                        return 1;
                    }
                    return 0;
                }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E3093".equals(d.code())),
                "Expected E3093 for return inside swap: " + m2.diagnostics().errors());

        // 4. 'const volatile' local/field and 'volatile' in packed struct -> E2031
        SemanticModel m3 = check("""
                @Pack struct Packed {
                    volatile int x;
                }
                class Bad {
                    const volatile int y = 1;
                }
                """);
        assertEquals(2, m3.diagnostics().errors().stream().filter(d -> "E2031".equals(d.code())).count(),
                "Expected 2 E2031 errors for invalid volatile: " + m3.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: inline swap completes before execute returns and supports nesting")
    void inlineSwapNestedCompletion(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            class InlineExecutor implements Executor {
                public int count = 0;

                public void execute(Runnable task) {
                    this.count++;
                    task.run();
                }
            }

            int main() {
                {
                    InlineExecutor exec = new InlineExecutor();
                    int value = 10;

                    int result = swap (exec) {
                        value += 5;
                        int nested = swap (exec) {
                            value *= 2;
                            yield value;
                        };
                        yield nested + 12;
                    };

                    if (value != 30 || result != 42) return 1;
                    if (exec.count != 2) return 2;

                    int caught = 0;
                    try {
                        swap (exec) {
                            string msg = "inline-" + 42;
                            throw new IllegalArgumentException(msg);
                        }
                    } catch (IllegalArgumentException e) {
                        if (e.getMessage() == "inline-42") caught = 1;
                    }

                    if (caught != 1 || exec.count != 3) return 3;
                }

                if (__mar_arc_live_count() != 0) return 4;
                if (__mar_arc_header_count() != 0) return 5;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "swap_inline_nested");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: repeated cross-thread swap completion and ARC cleanup")
    void swapConcurrentCompletionStress(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(
                ClangDriver.isWindows(),
                "Win32 thread executor"
        );

        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            extern void* CreateThread(
                void* attrs, ulong stackSize,
                uint(void*) start, void* param,
                uint flags, uint* tid
            );
            extern uint WaitForSingleObject(void* handle, uint ms);
            extern int CloseHandle(void* handle);
            extern uint GetCurrentThreadId();

            struct JobBox {
                public Runnable task;
            }

            uint worker(void* raw) {
                JobBox* box = (JobBox*) raw;
                box.task.run();
                return 0u;
            }

            class ThreadExecutor implements Executor {
                public JobBox job;
                public void* handle = null;

                public void execute(Runnable task) {
                    this.job.task = task;
                    this.handle = CreateThread(
                        null, 0UL, worker, &this.job, 0u, null
                    );
                }

                public void join() {
                    WaitForSingleObject(this.handle, 0xFFFFFFFFu);
                    CloseHandle(this.handle);
                    this.handle = null;
                    this.job.task = null;
                }
            }

            int main() {
                {
                    ThreadExecutor exec = new ThreadExecutor();
                    uint mainId = GetCurrentThreadId();

                    for (int i = 0; i < 100; i++) {
                        uint workerId = 0u;
                        int shared = i;

                        string result = swap (exec) {
                            workerId = GetCurrentThreadId();
                            shared += 42;
                            yield "result-" + shared;
                        };

                        exec.join();

                        if (workerId == 0u || workerId == mainId) return 1;
                        if (shared != i + 42) return 2;
                        if (result != "result-" + (i + 42)) return 3;
                    }

                    int caught = 0;
                    try {
                        swap (exec) {
                            throw new IllegalArgumentException("worker-" + 42);
                        }
                    } catch (IllegalArgumentException e) {
                        if (e.getMessage() == "worker-42") caught = 1;
                    }
                    exec.join();

                    if (caught != 1) return 4;
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "swap_concurrent_completion");

        assertEquals(0, res.exitCode(), res.output());
    }
}
