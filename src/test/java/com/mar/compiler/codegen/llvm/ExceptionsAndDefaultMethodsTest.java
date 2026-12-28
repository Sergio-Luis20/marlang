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

class ExceptionsAndDefaultMethodsTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel analyze(String source) throws Exception {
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

    @Test
    @DisplayName("Semantic validation: throw/catch/multi-catch/try-with-resources, advisory throws warnings, and bodyless default interface methods")
    void semanticValidationExceptionsAndDefaults() throws Exception {
        assertTrue(analyze("void f() { throw 42; }").diagnostics().errors().stream().anyMatch(d -> "E3101".equals(d.code())));
        assertTrue(analyze("void f() { throw null; }").diagnostics().errors().stream().anyMatch(d -> "E3101".equals(d.code())));
        assertTrue(analyze("void f() { try {} catch (int e) {} }").diagnostics().errors().stream().anyMatch(d -> "E3102".equals(d.code())));
        assertTrue(analyze("void f() { try {} catch (Exception | CastException e) {} }")
                .diagnostics().errors().stream().anyMatch(d -> "E3103".equals(d.code())));
        assertTrue(analyze("void f() { try {} catch (CastException | NullPointerException e) { e = new CastException(); } }")
                .diagnostics().errors().stream().anyMatch(d -> "E3030".equals(d.code())));
        assertTrue(analyze("void f() { try {} catch (Exception e) {} catch (CastException e) {} }")
                .diagnostics().errors().stream().anyMatch(d -> "E3104".equals(d.code())));
        assertTrue(analyze("class NotRes {} void f() { try (NotRes r = new NotRes()) {} }")
                .diagnostics().errors().stream().anyMatch(d -> "E3105".equals(d.code())));
        assertTrue(analyze("void f() throws string {}").diagnostics().errors().stream().anyMatch(d -> "E3100".equals(d.code())));

        SemanticModel warnModel = analyze("""
                class IoEx extends Exception {}
                void risky() throws IoEx { throw new IoEx(); }
                void caller() { risky(); }
                """);
        assertFalse(warnModel.hasErrors(), () -> "throws must not produce errors: " + warnModel.diagnostics().errors());
        assertTrue(warnModel.diagnostics().warnings().stream().anyMatch(d -> "W3010".equals(d.code())),
                () -> "Expected W3010 warning, got: " + warnModel.diagnostics().warnings());

        SemanticModel handledModel = analyze("""
                class IoEx extends Exception {}
                void risky() throws IoEx { throw new IoEx(); }
                void caught() { try { risky(); } catch (IoEx e) {} }
                void redeclared() throws IoEx { risky(); }
                @SuppressWarnings("throws")
                void suppressed() { risky(); }
                """);
        assertFalse(handledModel.hasErrors(), () -> "Unexpected errors: " + handledModel.diagnostics().errors());
        assertTrue(handledModel.diagnostics().warnings().stream().noneMatch(d -> "W3010".equals(d.code())),
                () -> "Unexpected W3010 warning: " + handledModel.diagnostics().warnings());

        SemanticModel flowOk = analyze("""
                int f(boolean fail) {
                    try {
                        if (fail) throw new Exception("boom");
                        return 1;
                    } catch (Exception e) {
                        return 2;
                    }
                }
                """);
        assertFalse(flowOk.hasErrors(), () -> "FlowValidator should accept try/catch returning: " + flowOk.diagnostics().errors());

        assertTrue(analyze("struct S { int x; } interface I { default S make(); }")
                .diagnostics().errors().stream().anyMatch(d -> "E2069".equals(d.code())));
        assertTrue(analyze("union U { int x; } interface I { default U make(); }")
                .diagnostics().errors().stream().anyMatch(d -> "E2069".equals(d.code())));
        assertTrue(analyze("enum E { A = 1 } interface I { default E make(); }")
                .diagnostics().errors().stream().anyMatch(d -> "E2069".equals(d.code())));
        assertTrue(analyze("class C { default int f() { return 1; } }")
                .diagnostics().errors().stream().anyMatch(d -> "E2068".equals(d.code())));

        SemanticModel defaultOk = analyze("""
                class Box {}
                interface Defaults {
                    default void onEvent();
                    default int count();
                    default double ratio();
                    default boolean flag();
                    default char ch();
                    default string label();
                    default Box item();
                    default int[] items();
                }
                class Impl implements Defaults {}
                """);
        assertFalse(defaultOk.hasErrors(), () -> "Valid bodyless default methods failed: " + defaultOk.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: try/catch/finally, multi-catch, cross-function propagation, and cleanup on return/break/yield")
    void tryCatchFinallyMultiCatchAndJumps(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                class AppEx extends Exception {
                    int code;
                    public AppEx(string msg, int code) {
                        super(msg);
                        this.code = code;
                    }
                }

                class NetEx extends Exception {
                    public NetEx(string msg) { super(msg); }
                }

                class DbEx extends Exception {
                    public DbEx(string msg) { super(msg); }
                }

                int finLog = 0;

                void deepThrow(int mode) throws AppEx, NetEx, DbEx {
                    if (mode == 1) throw new AppEx("app-fail", 503);
                    if (mode == 2) throw new NetEx("net-down");
                    if (mode == 3) throw new DbEx("db-lock");
                }

                int midLayer(int mode) throws AppEx, NetEx, DbEx {
                    try {
                        deepThrow(mode);
                        return 10;
                    } finally {
                        finLog += 1;
                    }
                }

                int returnInsideTry() {
                    try {
                        return 77;
                    } finally {
                        finLog += 10;
                    }
                }

                int breakInsideTry() {
                    int acc = 0;
                    for (int i = 0; i < 5; i++) {
                        try {
                            acc += 1;
                            if (i == 2) break;
                        } finally {
                            finLog += 100;
                        }
                    }
                    return acc;
                }

                int yieldInsideTry() {
                    return {
                        try {
                            yield 42;
                        } finally {
                            finLog += 1000;
                        }
                    };
                }

                int main() {
                    int c1 = 0;
                    string s1 = "";
                    try {
                        midLayer(1);
                    } catch (AppEx e) {
                        c1 = e.code;
                        s1 = e.toString();
                    } catch (Exception e) {
                        c1 = -1;
                    }

                    string s2 = "";
                    try {
                        midLayer(2);
                    } catch (NetEx | DbEx e) {
                        s2 = e.getMessage();
                    }

                    string s3 = "";
                    try {
                        midLayer(3);
                    } catch (NetEx | DbEx e) {
                        s3 = e.toString();
                    }

                    int r1 = returnInsideTry();
                    int r2 = breakInsideTry();
                    int r3 = yieldInsideTry();

                    Throwable root = new IllegalArgumentException("bad-arg");
                    Exception wrapped = new Exception("outer", root);
                    string causeMsg = wrapped.getCause().getMessage();

                    printf(c"c1=%d|s1=%s|s2=%s|s3=%s|r=%d,%d,%d|fin=%d|cause=%s\\n",
                        c1, s1.cString(), s2.cString(), s3.cString(), r1, r2, r3, finLog, causeMsg.cString());
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "try_catch_all");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals(
                "c1=503|s1=AppEx: app-fail|s2=net-down|s3=DbEx: db-lock|r=77,3,42|fin=1313|cause=bad-arg\n",
                normalizeNewlines(res.output())
        );
    }

    @Test
    @DisplayName("E2E: try-with-resources with Closeable (LIFO order, null safety, and suppressed exceptions)")
    void tryWithResourcesCloseableAndSuppressed(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                int closeOrder = 0;

                class Res implements Closeable {
                    int id;
                    boolean failClose;
                    public Res(int id, boolean failClose) {
                        this.id = id;
                        this.failClose = failClose;
                    }
                    public void close() {
                        closeOrder = closeOrder * 10 + this.id;
                        if (this.failClose) {
                            throw new Exception("close-" + this.id);
                        }
                    }
                }

                int main() {
                    try (Res r1 = new Res(1, false); Res rNull = null; Res r2 = new Res(2, false)) {
                        closeOrder = closeOrder * 10 + 9;
                    }
                    int order1 = closeOrder;

                    closeOrder = 0;
                    string primaryMsg = "";
                    ulong supCount = 0;
                    string sup0 = "";
                    string sup1 = "";
                    try {
                        try (Res a = new Res(3, true); Res b = new Res(4, true)) {
                            throw new Exception("body-err");
                        }
                    } catch (Exception e) {
                        primaryMsg = e.getMessage();
                        Throwable[] sups = e.getSuppressed();
                        supCount = sups.length;
                        if (supCount >= 2) {
                            sup0 = sups[0].getMessage();
                            sup1 = sups[1].getMessage();
                        }
                    }

                    printf(c"o1=%d|o2=%d|p=%s|sc=%llu|s0=%s|s1=%s\\n",
                        order1, closeOrder, primaryMsg.cString(), supCount, sup0.cString(), sup1.cString());
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "try_with_resources");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals(
                "o1=921|o2=43|p=body-err|sc=2|s0=close-4|s1=close-3\n",
                normalizeNewlines(res.output())
        );
    }

    @Test
    @DisplayName("E2E: migrated runtime traps throw catchable standard exceptions (NPE, Cast, IllegalArgument)")
    void migratedRuntimeTrapsThrowRealExceptions(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                class Animal {}
                class Dog extends Animal {}
                class Cat extends Animal {}
                enum Color { RED, BLUE }
                
                dummy giveDummy() {
                    return {
                        x: "hello"
                    }
                }

                int main() {
                    int caughtMask = 0;

                    try {
                        Animal a = null;
                        Animal b = a!!;
                    } catch (NullPointerException e) {
                        caughtMask |= 1;
                    }

                    try {
                        Animal a = new Dog();
                        Cat c = (Cat) a;
                    } catch (CastException e) {
                        caughtMask |= 2;
                    }

                    try {
                        int x = int.parse("not_a_number");
                    } catch (IllegalArgumentException e) {
                        caughtMask |= 4;
                    }

                    try {
                        Color c = Color.valueOf("GREEN");
                    } catch (IllegalArgumentException e) {
                        caughtMask |= 8;
                    }

                    try {
                        dummy d = giveDummy();
                        int n = d.x;
                    } catch (CastException e) {
                        caughtMask |= 16;
                    }

                    try {
                        dummy d = { x: 1 };
                        int m = d.missing;
                    } catch (NullPointerException e) {
                        caughtMask |= 32;
                    }

                    printf(c"mask=%d\\n", caughtMask);
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "runtime_traps_ex");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals("mask=63\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: uncaught exception reports message and exits with non-zero code")
    void uncaughtExceptionReportsAndExitsNonZero(@TempDir Path tempDir) throws Exception {
        String source = """
                int main() {
                    throw new IllegalArgumentException("fatal-boom");
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "uncaught_ex");
        assertEquals(1, res.exitCode());
        assertTrue(res.output().contains("core.IllegalArgumentException: fatal-boom"),
                () -> "Unexpected uncaught output: " + res.output());
        assertFalse(res.output().contains("Uncaught exception:"),
                () -> "Should not include hardcoded 'Uncaught exception:' prefix: " + res.output());
    }

    @Test
    @DisplayName("E2E: bodyless 'default' interface methods return zero/empty defaults and allow overriding")
    void bodylessDefaultInterfaceMethods(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                class Box {}

                interface Hooks {
                    default void onStart();
                    default int count();
                    default double weight();
                    default boolean enabled();
                    default char marker();
                    default string title();
                    default Box box();
                    default int[] tags();
                }

                class DefaultImpl implements Hooks {}

                class CustomImpl implements Hooks {
                    @Override
                    public int count() { return 99; }
                }

                int main() {
                    DefaultImpl d = new DefaultImpl();
                    Hooks h = d;
                    h.onStart();
                    d.onStart();

                    int c = h.count();
                    int wZero = h.weight() == 0.0 ? 1 : 0;
                    int en = h.enabled() ? 1 : 0;
                    int chZero = h.marker() == '\\0' ? 1 : 0;
                    string title = h.title();
                    int boxNull = h.box() == null ? 1 : 0;
                    int[] tags = h.tags();

                    Hooks custom = new CustomImpl();
                    int cc = custom.count();

                    printf(c"c=%d|w=%d|en=%d|ch=%d|tlen=%llu|tnt=%d|bn=%d|tags=%llu|cc=%d\\n",
                        c, wZero, en, chZero, title.length, title.isNullTerminated() ? 1 : 0, boxNull, tags.length, cc);
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "bodyless_defaults");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals(
                "c=0|w=1|en=0|ch=1|tlen=0|tnt=1|bn=1|tags=0|cc=99\n",
                normalizeNewlines(res.output())
        );
    }

    @Test
    @DisplayName("E2E: exception thrown in finally replaces pending exception")
    void exceptionThrownInFinally(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                string msg = "";
                int count = 0;

                try {
                    try {
                        throw new Exception("original");
                    } finally {
                        count += 1;
                        throw new IllegalArgumentException("finally");
                    }
                } catch (IllegalArgumentException e) {
                    msg = e.getMessage();
                } catch (Exception e) {
                    msg = "wrong";
                }

                printf(c"msg=%s count=%d\\n", msg.cString(), count);
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "throw_in_finally");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("msg=finally count=1\n",
                normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: finally executes on continue")
    void finallyOnContinue(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                int body = 0;
                int cleanup = 0;

                for (int i = 0; i < 5; i++) {
                    try {
                        if (i % 2 == 0) continue;
                        body += i;
                    } finally {
                        cleanup += 1;
                    }
                }

                printf(c"body=%d cleanup=%d\\n", body, cleanup);
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "finally_continue");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("body=4 cleanup=5\n",
                normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: Exception(Throwable cause) and custom subclass super(cause) propagate cause and message")
    void exceptionCauseOnlyConstructor(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(const byte* fmt, object... args);

            class IOException extends Exception {
                public IOException(Throwable cause) {
                    super(cause);
                }
            }

            int main() {
                Exception root = new Exception("disk full");
                IOException wrapped = new IOException(root);
                IOException nullWrapped = new IOException(null);

                printf(c"msg=%s sameCause=%d nullMsgLen=%llu\n",
                    wrapped.getMessage().cString(),
                    wrapped.getCause() == root ? 1 : 0,
                    nullWrapped.getMessage().length);
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "exception_cause_ctor");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("msg=disk full sameCause=1 nullMsgLen=0\n",
                normalizeNewlines(res.output()));
    }
}