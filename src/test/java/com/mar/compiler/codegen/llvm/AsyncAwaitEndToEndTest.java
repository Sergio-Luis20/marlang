package com.mar.compiler.codegen.llvm;

import com.mar.compiler.driver.MarProjectCompiler;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Phase 3B: Native Stackless async/await & Promise<T> End-to-End Tests")
class AsyncAwaitEndToEndTest {

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private static Path resolveStdlibDir() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isDirectory(cur.resolve("marstdlib"))) {
                return cur.resolve("marstdlib");
            }
            cur = cur.getParent();
        }
        return Path.of("marstdlib").toAbsolutePath().normalize();
    }

    @Test
    @DisplayName("E2E: async functions, async void (Unit), methods, generics, blocks, lambdas, loops, compound awaits, and try/catch/finally/TWR")
    void fullStacklessAsyncAwaitEndToEnd(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path mainFile = tempDir.resolve("main.mar");
        Files.writeString(mainFile, """
                import concurrent;
                import mario;
                import time;

                class Counter {
                    public int base;

                    public Counter(int base) {
                        this.base = base;
                    }

                    public async int addAfterYield(int delta) {
                        await async_yield();
                        return this.base + delta;
                    }
                }

                class TrackedRes implements Closeable {
                    public AtomicInt closeLog;
                    public int id;

                    public TrackedRes(AtomicInt closeLog, int id) {
                        this.closeLog = closeLog;
                        this.id = id;
                    }

                    @Override
                    public void close() {
                        closeLog.fetchAdd(id);
                    }
                }

                async int delayedVal(int v) {
                    await async_yield();
                    return v;
                }

                async void bumpCounter(AtomicInt target, int times) {
                    for (int i = 0; i < times; i++) {
                        await async_yield();
                        target.incrementAndGet();
                    }
                }

                async <T> T echoAsync(T value) {
                    await async_yield();
                    return value;
                }

                async int compoundAndTry(AtomicInt closeLog, AtomicInt finFlag) {
                    // Compound expression with two awaits (tests spill/reload SSA dominance!)
                    int sum = (await delayedVal(10)) + (await delayedVal(32));

                    // Try/catch/finally crossing await suspension points
                    int recovered = 0;
                    try {
                        await async_yield();
                        throw new IllegalStateException("async-err");
                    } catch (IllegalStateException ex) {
                        await async_yield();
                        recovered = 5;
                    } finally {
                        await async_yield();
                        finFlag.store(1);
                    }

                    // Try-with-resources initialized by await and holding resource across await
                    int twrVal = 0;
                    try (TrackedRes r = await async_ready<TrackedRes>(new TrackedRes(closeLog, 7))) {
                        await async_yield();
                        twrVal = r.id;
                    }

                    return sum + recovered + twrVal;
                }

                int main() {
                    try (AsyncRuntime rt = new AsyncRuntime(2ul)) {
                        // 1. async method + async void (Promise<Unit>)
                        Counter c = new Counter(100);
                        int mRes = rt.blockOn<int>(c.addAfterYield(23));

                        AtomicInt bumps = new AtomicInt(0);
                        rt.blockOn<Unit>(bumpCounter(bumps, 4));

                        // 2. Generic async function
                        string echoed = rt.blockOn<string>(echoAsync<string>("mar-async"));

                        // 3. Compound awaits + try/catch/finally + TWR
                        AtomicInt closeLog = new AtomicInt(0);
                        AtomicInt finFlag = new AtomicInt(0);
                        int complexRes = rt.blockOn<int>(compoundAndTry(closeLog, finFlag));

                        // 4. async { ... } block capturing outer variable + async lambda
                        int captured = 9;
                        var fn = async (int x) -> {
                            int y = await delayedVal(x);
                            return y * 2;
                        };
                        int blockAndLam = rt.blockOn<int>(async {
                            int a = await fn(captured);
                            int b = await delayedVal(3);
                            return a + b;
                        });

                        stdout.println("\\{mRes}|\\{bumps.load()}|\\{echoed}|\\{complexRes}|\\{closeLog.load()}|\\{finFlag.load()}|\\{blockAndLam}");
                    }
                    return 0;
                }
                """, StandardCharsets.UTF_8);

        Path exe = tempDir.resolve(ClangDriver.isWindows() ? "async_e2e.exe" : "async_e2e");
        MarProjectCompiler compiler = new MarProjectCompiler(
                com.mar.compiler.semantic.type.TargetLayout.DEFAULT_64BIT,
                new LlvmNativeBackend(),
                clang,
                resolveStdlibDir()
        );
        MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions
                .forBuild(LlvmNativeBackend.OptLevel.O0)
                .withVerifyIr(true)
                .withUseCache(false);

        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(mainFile, tempDir, exe, null, opts);
        assertTrue(res.succeeded(), () -> "Build failed:\n" + String.join("\n", res.errors()));

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode(), () -> "Process failed:\n" + run.output());
        assertEquals("123|4|mar-async|54|7|1|21\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Semantic diagnostics: E3090 (await outside async), E3091 (await inside synchronized), E3092 (non-Promise await)")
    void asyncSemanticDiagnostics(@TempDir Path tempDir) throws Exception {
        Path badFile = tempDir.resolve("bad_async.mar");
        Files.writeString(badFile, """
                class Box {}

                void notAsync() {
                    int x = await 123;
                }

                async void badSyncAndOperand(Box lock) {
                    synchronized (lock) {
                        int y = await 42;
                    }
                }

                int main() { return 0; }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(
                com.mar.compiler.semantic.type.TargetLayout.DEFAULT_64BIT,
                new LlvmNativeBackend(),
                new ClangDriver(),
                resolveStdlibDir()
        );
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                badFile, tempDir, tempDir.resolve("bad_async"), LlvmNativeBackend.OptLevel.O0
        );
        assertFalse(res.succeeded(), "Expected semantic errors for invalid await usages");
        String allErrors = String.join("\n", res.errors());
        assertTrue(allErrors.contains("E3090"), () -> "Expected E3090 in:\n" + allErrors);
        assertTrue(allErrors.contains("E3091"), () -> "Expected E3091 in:\n" + allErrors);
        assertTrue(allErrors.contains("E3092"), () -> "Expected E3092 in:\n" + allErrors);
    }
}
