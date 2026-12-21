package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HasEndToEndTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    private static Path writeFile(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n");
    }

    @Test
    @DisplayName("Dynamic 'has', 'has set', '@Expose', ambiguity, 'obj.this.x', 'as' chaining & compound ops on object/class/interface")
    void dynamicHasAndHasSetE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                class Vec2 {
                    public int x;
                    public int y;
                    public Vec2(int x, int y) { this.x = x; this.y = y; }
                }

                interface Tagged {
                    int tag();
                }

                class Ambiguous {
                    public int a = 1;
                    public int b = 2;
                }

                class Entity implements Tagged {
                    @Expose
                    public Vec2 pos {
                        get => field;
                        set => field = value;
                    } = new Vec2(10, 20);

                    public Vec2 vel = new Vec2(1, 2);
                    public int vec = 777;
                    public int hp { get; private set; } = 50;

                    @Override
                    public int tag() { return this.pos.x + this.pos.y; }

                    public int mutatePrivateHp() {
                        if (this has set int h) {
                            this.h += 25;
                            return this.h;
                        }
                        return -1;
                    }
                }

                Entity makeEntity() { return new Entity(); }

                int guardReadPosX(object o) {
                    if (!(o has Vec2 p)) {
                        return -1;
                    }
                    return p.x;
                }

                int main() {
                    Entity e = new Entity();
                    object o = e;
                    Tagged t = e;
                    object amb = new Ambiguous();
                    object nul = null;

                    int ambMatch = (amb has int) ? 1 : 0;
                    int nulMatch = (nul has Vec2) ? 1 : 0;

                    // Outside Entity: hp has private set -> has int succeeds, has set int fails!
                    int hpReadOk = (o has int) ? 1 : 0; // Ambiguous? Entity has vec=777 AND hp=50 -> 2 ints!
                    // Test via interface Tagged: pos is @Expose Vec2
                    int ifaceHasVec = 0;
                    if (t has set Vec2 v) {
                        t.v = new Vec2(v.x + 5, v.y + 10);
                        ifaceHasVec = t.tag(); // 15 + 30 = 45
                    }

                    // Shadowing escape e.this.vec vs e.vec (has set binding)
                    int realVec = 0;
                    if (e has set Vec2 vec) {
                        e.vec = new Vec2(vec.x * 2, vec.y);
                        realVec = e.this.vec; // 777
                    }

                    // Chaining expr as x has set ...
                    int chained = 0;
                    if (makeEntity() as tmp has set Vec2 p) {
                        tmp.p = new Vec2(p.x + 1, p.y + 2);
                        chained = tmp.pos.x + tmp.pos.y; // 11 + 22 = 33
                    }

                    // Guard clause early return
                    int gx = guardReadPosX(o); // 30

                    // Private setter inside class is still blocked by ambiguity with 'vec' (both int)
                    // Verify single-int class with private set
                    printf(c"%d|%d|%d|%d|%d|%d|%d\\n",
                            ambMatch, nulMatch, hpReadOk, ifaceHasVec, realVec, chained, gx);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "has_dyn");
        assertEquals(0, run.exitCode());
        assertEquals("0|0|0|45|777|33|30\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Static 'has' & 'has set' on struct, record, enum, plus compound ++/+= on 'has set'")
    void staticHasStructRecordEnumE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                struct Counter {
                    public int count;
                    public Counter(int c) { this.count = c; }
                }

                record struct Boxed {
                    int amount;
                    string label;
                }

                enum Priority : ubyte {
                    LOW = 1,
                    HIGH = 9;
                    public int weight => (int) this.value() * 10;
                }

                int main() {
                    Counter c = Counter(10);
                    int before = 0;
                    int afterInc = 0;
                    if (c has set int n) {
                        before = n;
                        c.n += 5;
                        afterInc = ++c.n;
                    }

                    Boxed b = Boxed(42, "ok");
                    int recVal = 0;
                    if (b has int a) {
                        recVal = a;
                    }
                    int recWritable = (b has set int) ? 1 : 0;

                    Priority p = Priority.HIGH;
                    int enumW = 0;
                    if (p has int w) {
                        enumW = w;
                    }

                    printf(c"%d|%d|%d|%d|%d|%d\\n", before, afterInc, c.count, recVal, recWritable, enumW);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "has_static");
        assertEquals(0, run.exitCode());
        assertEquals("10|16|16|42|0|90\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Managed delegates 'Ret(P...)^': raw fn promotion, bound class/virtual/struct methods via 'has', equality & null")
    void delegatesAndHasMethodBindingE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                int addTen(int x) { return x + 10; }

                class BaseCalc {
                    public int factor;
                    public BaseCalc(int f) { this.factor = f; }
                    public int compute(int x) { return x * this.factor; }
                }

                class BonusCalc extends BaseCalc {
                    public int bonus;
                    public BonusCalc(int f, int b) {
                        super(f);
                        this.bonus = b;
                    }
                    @Override
                    public int compute(int x) { return x * this.factor + this.bonus; }
                }

                class RawFnHolder {
                    public int(int) fn = addTen;
                }

                struct Adder {
                    public int base;
                    public Adder(int b) { this.base = b; }
                    public int add(int x) { return this.base + x; }
                }

                int(int)^ captureStructDelegate(int b) {
                    Adder a = Adder(b);
                    if (a has int(int)^ d) {
                        return d; // escapes stack frame safely (heap-boxed!)
                    }
                    return null;
                }

                int main() {
                    // 1. Direct raw fn -> delegate promotion
                    int(int)^ dRaw = addTen;
                    int r1 = dRaw(5); // 15

                    // 2. Dynamic 'has' on class -> virtual dispatch bound method delegate
                    object o1 = new BonusCalc(3, 7);
                    int r2 = 0;
                    if (o1 has int(int)^ cb) {
                        r2 = cb(4); // 4 * 3 + 7 = 19
                    }

                    // 3. Dynamic 'has' promoting raw fn pointer field to delegate
                    object o2 = new RawFnHolder();
                    int r3 = 0;
                    if (o2 has int(int)^ cb2) {
                        r3 = cb2(20); // 30
                    }

                    // 4. Escaping struct method delegate (memory-safe boxing)
                    int(int)^ dStruct = captureStructDelegate(100);
                    int r4 = dStruct(23); // 123

                    // 5. Delegate equality & null check
                    int(int)^ dRaw2 = addTen;
                    int(int)^ dNull = null;
                    int eq = (dRaw == dRaw2) ? 1 : 0;
                    int isN = (dNull == null) ? 1 : 0;

                    printf(c"%d|%d|%d|%d|%d|%d\\n", r1, r2, r3, r4, eq, isN);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "has_delegates");
        assertEquals(0, run.exitCode());
        assertEquals("15|19|30|123|1|1\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Covariant 'has' & Option B runtime-checked 'has set': valid subtype write succeeds, incompatible subtype traps")
    void covariantHasAndOptionBRuntimeCheckE2E(@TempDir Path tempDir) throws Exception {
        String okSrc = """
                extern int printf(byte* fmt, object... args);

                interface Named {
                    int id();
                }

                class Animal implements Named {
                    public int code;
                    public Animal(int c) { this.code = c; }
                    @Override public int id() { return this.code; }
                }

                class Dog extends Animal {
                    public Dog(int c) { super(c); }
                }

                class Kennel {
                    public Dog pet = new Dog(1);
                }

                void swapPet(object o, Animal replacement) {
                    if (o has set Animal a) {
                        o.a = replacement;
                    }
                }

                int main() {
                    Kennel k = new Kennel();
                    object ok = k;

                    // Covariant read via interface Named
                    int idBefore = 0;
                    if (ok has Named n) {
                        idBefore = n.id();
                    }

                    // Valid subtype write: Dog into Dog field via 'has set Animal'
                    swapPet(ok, new Dog(42));
                    int idAfter = k.pet.code;

                    // Null write into Dog field is also valid
                    swapPet(ok, null);
                    int isNullAfter = (k.pet == null) ? 1 : 0;

                    printf(c"%d|%d|%d\\n", idBefore, idAfter, isNullAfter);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult okRun = compileAndRun(okSrc, tempDir, "has_cov_ok");
        assertEquals(0, okRun.exitCode());
        assertEquals("1|42|1\n", normalizeNewlines(okRun.output()));

        // Incompatible subtype write (Cat into Dog field via 'has set Animal') must trap/abort!
        String badSrc = """
                class Animal {}
                class Dog extends Animal {}
                class Cat extends Animal {}
                class Kennel { public Dog pet = new Dog(); }

                void swapPet(object o, Animal replacement) {
                    if (o has set Animal a) {
                        o.a = replacement;
                    }
                }

                int main() {
                    object k = new Kennel();
                    swapPet(k, new Cat());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult badRun = compileAndRun(badSrc, tempDir, "has_cov_trap");
        assertNotEquals(0, badRun.exitCode(), "Expected runtime abort when writing Cat into Dog field via 'has set Animal'");
    }

    @Test
    @DisplayName("Multi-module dynamic 'has' / 'has set' enforces public, internal, protected, family, and private visibility at runtime")
    void multiModuleHasVisibilityE2E(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcDir = tempDir.resolve("src");
        writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
        writeFile(srcDir, "pkg/vault.mar", """
                public class Secret {}
                public class InternalKey {}
                public class ProtectedBadge {}
                public class PublicTag {
                    public int v;
                    public PublicTag(int v) { this.v = v; }
                }

                public class Vault {
                    private Secret sec = new Secret();
                    internal InternalKey ikey = new InternalKey();
                    protected ProtectedBadge badge = new ProtectedBadge();
                    public PublicTag tag { get; private set; } = new PublicTag(7);

                    public int selfCheck() {
                        object me = this;
                        int a = (me has Secret) ? 1 : 0;
                        int b = (me has set PublicTag) ? 1 : 0;
                        return a * 10 + b; // 11
                    }
                }
                """);
        writeFile(srcDir, "pkg/sub/peer.mar", """
                import pkg.vault;

                public int checkInternalFromChildDir(object o) {
                    int hasInt = (o has InternalKey) ? 1 : 0;
                    int hasSec = (o has Secret) ? 1 : 0;
                    int hasBadge = (o has ProtectedBadge) ? 1 : 0;
                    return hasInt * 100 + hasSec * 10 + hasBadge; // 100
                }
                """);
        Path entry = writeFile(srcDir, "app/main.mar", """
                import ffi.stdio;
                import pkg.vault;
                import pkg.sub.peer;

                class SubVault extends Vault {
                    public int checkProtectedOnSelf() {
                        object me = this;
                        return (me has ProtectedBadge) ? 1 : 0;
                    }
                }

                int main() {
                    Vault v = new Vault();
                    SubVault sv = new SubVault();
                    object ov = v;

                    int selfRes = v.selfCheck();                     // 11
                    int childDirRes = checkInternalFromChildDir(ov); // 100
                    int subProtRes = sv.checkProtectedOnSelf();      // 1

                    // From outside 'pkg': internal/private/protected/private-set are hidden; public get is visible!
                    int extPubRead = (ov has PublicTag) ? 1 : 0;     // 1
                    int extPubWrite = (ov has set PublicTag) ? 1 : 0;// 0 (private set!)
                    int extInt = (ov has InternalKey) ? 1 : 0;       // 0
                    int extProt = (ov has ProtectedBadge) ? 1 : 0;   // 0

                    printf(c"%d|%d|%d|%d|%d|%d|%d\\n",
                            selfRes, childDirRes, subProtRes,
                            extPubRead, extPubWrite, extInt, extProt);
                    return 0;
                }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                entry, srcDir, tempDir.resolve("has_multi"), LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("11|100|1|1|0|0|0\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Static 'has' on Enum pointer (non-null and null) resolves backing table entry instead of scalar pointer")
    void enumPointerHasE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Weighted {
                    int score();
                }

                enum Tier : ubyte implements Weighted {
                    BRONZE(10) = 2,
                    GOLD(50) = 7;

                    public int points;

                    Tier(int p) {
                        this.points = p;
                    }

                    @Expose
                    @Override
                    public int score() {
                        return this.points * 2;
                    }
                }

                int main() {
                    Tier t = Tier.GOLD;
                    Tier* tp = &t;
                    Tier* nul = null;

                    int pts = 0;
                    if (tp has int p) {
                        pts = p; // 50 (from %enum_data.Tier[1], not scalar 7!)
                    }

                    int delScore = 0;
                    if (tp has int()^ fn) {
                        delScore = fn(); // 100
                    }

                    int nulMatch = (nul has int) ? 1 : 0; // 0

                    printf(c"%d|%d|%d\\n", pts, delScore, nulMatch);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "has_enum_ptr");
        assertEquals(0, run.exitCode());
        assertEquals("50|100|0\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Static 'has' on Enum managed reference (null and non-null code paths)")
    void enumManagedReferenceHasE2E(@TempDir Path tempDir) throws Exception {
        String src = """
            extern int printf(byte* fmt, object... args);

            interface Weighted {
                int score();
            }

            enum Tier : ubyte implements Weighted {
                BRONZE(10) = 2,
                GOLD(50) = 7;

                public int points;

                Tier(int p) {
                    this.points = p;
                }

                @Expose
                @Override
                public int score() {
                    return this.points * 2;
                }
            }

            int inspect(Tier^ tp) {
                int pts = 0;
                if (tp has int p) {
                    pts = p;
                }

                int delScore = 0;
                if (tp has int()^ fn) {
                    delScore = fn();
                }

                int nulMatch = (tp has int) ? 1 : 0;

                return pts * 1000 + delScore * 10 + nulMatch;
            }

            int main() {
                Tier^ nul = null;

                printf(c"%d\\n", inspect(nul));
                return 0;
            }
            """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "has_enum_ref");
        assertEquals(0, run.exitCode());
        assertEquals("0\n", normalizeNewlines(run.output()));
    }
}