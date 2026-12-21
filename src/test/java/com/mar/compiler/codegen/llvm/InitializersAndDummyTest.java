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

class InitializersAndDummyTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("Semantic validation: inline initializers, static dummy restrictions, and compile-time structural destructuring checks")
    void semanticValidationInitializersAndDummy() throws Exception {
        // Inline initializer without target type -> E3048
        assertTrue(analyze("void f() { var x = { 1, 2 }; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));

        // Union initializer with >1 field -> E3048
        assertTrue(analyze("""
                union U { int a; float b; }
                void f() { U u = { .a = 1, .b = 2.0f }; }
                """).diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));

        // Unknown field in designated initializer -> E3066
        assertTrue(analyze("""
                struct P { int x; int y; }
                void f() { P p = { .z = 1 }; }
                """).diagnostics().errors().stream().anyMatch(d -> "E3066".equals(d.code())));

        // Unknown field in static dummy literal -> E3066
        assertTrue(analyze("""
                dummy User { string name; }
                void f() { User u = { nope: 1 }; }
                """).diagnostics().errors().stream().anyMatch(d -> "E3066".equals(d.code())));

        // Structural typed destructure rejects missing required field at compile time!
        SemanticModel badStructCall = analyze("""
                dummy OnlyX { float x; }
                float dist({ float x, float y }) { return x + y; }
                void f() {
                    OnlyX o = { x: 1.0f };
                    dist(o);
                }
                """);
        assertTrue(badStructCall.diagnostics().errors().stream().anyMatch(d -> "E3072".equals(d.code())));

        // Structural typed destructure rejects mismatched field type at compile time!
        SemanticModel badTypeCall = analyze("""
                dummy BadVec { string x; float y; }
                float dist({ float x, float y }) { return x + y; }
                void f() {
                    BadVec v = { x: "no", y: 2.0f };
                    dist(v);
                }
                """);
        assertTrue(badTypeCall.diagnostics().errors().stream().anyMatch(d -> "E3072".equals(d.code())));
    }

    @Test
    @DisplayName("E2E: positional & designated struct/union initializers, static dummy + reflection, dynamic dummy + function fields, and destructuring parameters")
    void initializersStaticDynamicDummyAndDestructuringE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                struct Point {
                    int x;
                    int y = 99;
                }

                union Num {
                    int i;
                    float f;
                }

                dummy User {
                    string username;
                    boolean registered = false;
                    int score = 10;
                }

                dummy Vec3 {
                    float x;
                    float y;
                    float z;
                }

                int addInts(int a, int b) {
                    return a + b;
                }

                // 1. Static type destructuring: User { username, registered }
                int checkUser(User { username, registered }) {
                    return (registered ? 100 : 0) + username.intLength();
                }

                // 2. Typed structural destructuring: { float x, float y } (accepts Vec3, Point-like, dummy, or inline literal!)
                float sumXY({ float x, float y }) {
                    return x + y;
                }

                // 3. Dynamic dummy destructuring: dummy { float x, float y }
                float sumDynXY(dummy { float x, float y }) {
                    return x * 10.0f + y;
                }

                // 4. Untyped destructuring: { a, b }
                int sumUntyped({ a, b }) {
                    int ia = a;
                    int ib = (int) b;
                    return ia + ib;
                }

                int main() {
                    // --- Inline struct & union initializers ---
                    Point p1 = { 3, 4 };
                    Point p2 = { .x = 7 };                 // y keeps default 99
                    Point p3 = (Point) { .y = 5, .x = 2 };
                    Num u1 = { .i = 42 };

                    // --- Static dummy literal + reflection ---
                    User alice = { username: "Alice", registered: true };
                    ulong uCnt = alice.fieldCount;         // 3
                    string[] uFields = alice.fields;       // ["username", "registered", "score"]
                    boolean hasScore = alice.hasField("score");
                    boolean hasNope = alice.hasField("nope");
                    string scoreType = alice.typeOf("score");
                    int dynScore = alice.get("score");     // 10 (default preserved!)
                    int uRes = checkUser(alice);           // 105
                    int uInline = checkUser({ username: "Bo" }); // 2

                    // --- Dynamic dummy literal, mutation, reflection, missing field & function field ---
                    dummy d = { float x: 2.5f, y: 3.5f, int(int, int) sum: addInts };
                    d.extra = 77;
                    d.set("tag", "ok");
                    boolean inserted1 = d.setIfAbsent("tag", "other"); // false
                    boolean inserted2 = d.setIfAbsent("fresh", 9);     // true
                    boolean removed = d.remove("fresh");               // true
                    boolean missIsNull = d.missingField == null;       // true
                    int missCastZero = (int) d.missingField;           // 0
                    int fnRes = d.sum(14, 28);                         // 42
                    int extraVal = d.extra;                            // 77
                    string tagVal = d.tag;                             // "ok"
                    string xType = d.typeOf("x");                      // "float"
                    ulong dCnt = d.fieldCount;                         // 5 (x, y, sum, extra, tag)

                    // --- Structural & dynamic destructuring ---
                    Vec3 v3 = { x: 1.5f, y: 2.5f, z: 9.0f };
                    float s1 = sumXY(v3);                              // 4.0
                    float s2 = sumXY({ x: 3.0f, y: 4.0f });            // 7.0
                    float s3 = sumXY(d);                               // 6.0 (2.5 + 3.5)
                    float s4 = sumDynXY(d);                            // 28.5 (2.5*10 + 3.5)
                    int s5 = sumUntyped({ a: 11, b: 22 });             // 33
                    int s6 = sumUntyped({ a: 5 });                     // 5 (b missing -> (int) null == 0!)

                    printf(c"init=%d|%d|%d|%d|%d\\nsd=%llu|%s|%d|%d|%s|%d|%d|%d\\ndd=%d|%d|%d|%d|%d|%d|%d|%s|%s|%llu\\ndes=%g|%g|%g|%g|%d|%d\\n",
                            p1.x + p1.y, p2.x, p2.y, p3.x + p3.y, u1.i,
                            uCnt, uFields[0].cString(), hasScore ? 1 : 0, hasNope ? 1 : 0, scoreType.cString(), dynScore, uRes, uInline,
                            inserted1 ? 1 : 0, inserted2 ? 1 : 0, removed ? 1 : 0, missIsNull ? 1 : 0, missCastZero, fnRes, extraVal, tagVal.cString(), xType.cString(), dCnt,
                            (double) s1, (double) s2, (double) s3, (double) s4, s5, s6);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "init_dummy_e7");
        assertEquals(0, run.exitCode());
        assertEquals(
                """
                        init=7|7|99|7|42
                        sd=3|username|1|0|int|10|105|2
                        dd=0|1|1|1|0|42|77|ok|float|5
                        des=4|7|6|28.5|33|5
                        """,
                normalizeNewlines(run.output())
        );
    }
}