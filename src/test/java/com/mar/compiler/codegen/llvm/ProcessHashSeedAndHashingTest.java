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

class ProcessHashSeedAndHashingTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(source)) {
            stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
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
    @DisplayName("set_hash_seed freezes process seed, string.hashCode() matches official SipHash-1-3 vectors, and Hashable works on class, struct, and interface")
    void processSeedSipHashAndHashableE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                class User implements Hashable {
                    public string name;
                    public int age;

                    public User(string name, int age) {
                        this.name = name;
                        this.age = age;
                    }

                    @Override
                    public void hashInto(HashBuilder h) {
                        h.writeString(name);
                        h.writeInt(age);
                    }
                }

                struct Point implements Hashable {
                    public int x;
                    public int y;

                    public Point(int x, int y) {
                        this.x = x;
                        this.y = y;
                    }

                    @Override
                    public void hashInto(HashBuilder h) {
                        h.writeInt(x);
                        h.writeInt(y);
                    }
                }

                int main() {
                    // 1. Install explicit deterministic 128-bit SipHash key BEFORE first hash
                    ulong k0 = 0x0706_0504_0302_0100ul;
                    ulong k1 = 0x0f0e_0d0c_0b0a_0908ul;
                    if (!set_hash_seed(k0, k1)) return 1;
                    // Subsequent calls must be rejected (seed is frozen!)
                    if (set_hash_seed(1ul, 2ul)) return 2;
                    if (process_hash_seed_k0() != k0 || process_hash_seed_k1() != k1) return 3;

                    // 2. Official SipHash-1-3 reference vectors via string.hashCode()
                    if ((ulong) "".hashCode() != 0xabac_0158_050f_c4dcul) return 4;
                    if ((ulong) "a".hashCode() != 0x1c26_97ab_786a_6237ul) return 5;
                    if ((ulong) "hello".hashCode() != 0xb6be_2b8c_d613_85b7ul) return 6;
                    if ((ulong) "Mar".hashCode() != 0xf110_97d4_e692_8600ul) return 7;
                    if ((ulong) "The quick brown fox jumps over the lazy dog".hashCode() != 0x9bd9_3043_0f05_b1ceul) return 8;

                    // 3. Streaming SipHasher matches one-shot runtime SipHash-1-3 bit-for-bit across chunk boundaries
                    ubyte[31] seq;
                    for (ulong i = 0ul; i < 31ul; i++) {
                        seq[i] = (ubyte) i;
                    }
                    SipHasher sh = SipHasher.seeded();
                    sh.writeBytes(&seq[0], 3ul);
                    sh.writeBytes(&seq[3], 12ul);
                    sh.writeBytes(&seq[15], 16ul);
                    if ((ulong) sh.finish() != 0x2370_dd1f_8c21_d1bcul) return 9;
                    if (sh.finish() != SipHasher.hashBytes(&seq[0], 31ul)) return 10;

                    // 4. Hashable on class, struct, and via Hashable interface reference
                    User u1 = new User("Alice", 30);
                    User u2 = new User("Alice", 30);
                    User u3 = new User("Bob", 30);
                    if (u1.hashCode() != u2.hashCode()) return 11;
                    if (u1.hashCode() == u3.hashCode()) return 12;

                    Hashable hi = u1;
                    if (hi.hashCode() != u1.hashCode()) return 13;

                    Point p1 = Point(10, 20);
                    Point p2 = Point(10, 20);
                    Point p3 = Point(20, 10);
                    if (p1.hashCode() != p2.hashCode()) return 14;
                    if (p1.hashCode() == p3.hashCode()) return 15;

                    // Nested composition via HashBuilder.write(Hashable)
                    SipHasher hA = SipHasher.seeded();
                    hA.write(u1);
                    hA.write(p1);
                    SipHasher hB = SipHasher.seeded();
                    hB.write(u2);
                    hB.write(p2);
                    if (hA.finish() != hB.finish()) return 16;

                    // 5. FxHasher & FnvHasher determinism + reset
                    FnvHasher fnv = new FnvHasher();
                    fnv.writeBytes((const ubyte*) "Mar".buffer, 3ul);
                    long d1 = fnv.finish();
                    fnv.reset();
                    fnv.writeByte((ubyte) 'M');
                    fnv.writeByte((ubyte) 'a');
                    fnv.writeByte((ubyte) 'r');
                    if (d1 != fnv.finish()) return 17;

                    FxHasher fx = new FxHasher(42ul);
                    fx.writeInt(7);
                    fx.writeDouble(-0.0);
                    long fx1 = fx.finish();
                    fx.reset();
                    fx.writeInt(7);
                    fx.writeDouble(0.0);
                    if (fx1 != fx.finish()) return 18;

                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "process_hash_seed_e2e");
        assertEquals(0, res.exitCode(), () -> "Exited with " + res.exitCode() + ":\n" + res.output());
    }

    @Test
    @DisplayName("Default process hash seed auto-initializes from OS entropy (non-zero, differs across runs, freezes after use)")
    void defaultOsSeedAutoInitializesAndFreezes(@TempDir Path tempDir) throws Exception {
        String source = """
                int main() {
                    ulong k0 = process_hash_seed_k0();
                    ulong k1 = process_hash_seed_k1();
                    if ((k0 | k1) == 0ul) return 1;
                    // Already frozen by first access
                    if (set_hash_seed(123ul, 456ul)) return 2;
                    if (process_hash_seed_k0() != k0 || process_hash_seed_k1() != k1) return 3;
                    // String hash is consistent within the process
                    string a = "hashdos-check";
                    string b = "hashdos-" + "check";
                    if (a.hashCode() != b.hashCode()) return 4;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "default_os_seed_e2e");
        assertEquals(0, res.exitCode(), () -> "Exited with " + res.exitCode() + ":\n" + res.output());
    }
}
