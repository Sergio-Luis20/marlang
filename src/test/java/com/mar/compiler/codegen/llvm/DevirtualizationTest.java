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
 * End-to-end and LLVM IR verification tests for the 3-level static devirtualization pass
 * and the {@code @OpenForMetacode} core annotation:
 * <ol>
 *   <li>Level 1: Concrete {@code sealed} leaf classes devirtualize across parameters, locals,
 *       fields, {@code is} bindings, and implicit {@code this} calls without vtable loads.</li>
 *   <li>Level 2: Effectively-{@code const} local variables typed as interfaces or base classes
 *       (e.g. {@code Seq xs = new FastSeq();}) devirtualize methods, properties, {@code []},
 *       {@code []=}, default interface methods, and {@code @UnsafeCall} siblings without itable/vtable
 *       dispatch, while mutable or address-taken locals safely retain dynamic dispatch.</li>
 *   <li>Level 3: {@code const} instance fields on {@code class} types initialized inline or
 *       unanimously across constructors (including {@code this(...)} delegation and
 *       {@code x is SealedLeaf s ? s : new SealedLeaf()}) devirtualize without itable dispatch,
 *       while non-{@code const}, mixed-type, or non-sealed-{@code is} fields retain dynamic dispatch.</li>
 *   <li>{@code @OpenForMetacode} in {@code core} validates targets cleanly.</li>
 * </ol>
 */
class DevirtualizationTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static String extractFunctionIr(String fullIr, String fnNameFragment) {
        int defIdx = fullIr.indexOf("define ");
        while (defIdx >= 0) {
            int lineEnd = fullIr.indexOf('\n', defIdx);
            String header = lineEnd >= 0 ? fullIr.substring(defIdx, lineEnd) : fullIr.substring(defIdx);
            if (header.contains(fnNameFragment)) {
                int bodyEnd = fullIr.indexOf("\n}\n", defIdx);
                return bodyEnd >= 0 ? fullIr.substring(defIdx, bodyEnd + 3) : fullIr.substring(defIdx);
            }
            defIdx = fullIr.indexOf("define ", defIdx + 7);
        }
        fail("Function containing '" + fnNameFragment + "' not found in IR:\n" + fullIr);
        return "";
    }

    private record BuildOutput(String ir, ClangDriver.ProcessResult run) {
    }

    private BuildOutput compileAndRun(String source, Path tempDir, String name) throws Exception {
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
        return new BuildOutput(ir, clang.runExecutable(exe));
    }

    @Test
    @DisplayName("Level 1: Sealed leaf classes eliminate vtable dispatch; sealed classes with subclasses stay virtual")
    void level1SealedLeafDevirtualization(@TempDir Path tempDir) throws Exception {
        String source = """
                sealed class LeafCounter {
                    private int n;
                    public LeafCounter(int start) { this.n = start; }
                    public int bump(int d) { n += d; return n; }
                    public int doubleBump(int d) { return bump(d) + bump(d); }
                }

                sealed class SealedBase {
                    public int tag() { return 1; }
                }

                class SealedChild extends SealedBase {
                    @Override
                    public int tag() { return 2; }
                }

                int useLeafParam(LeafCounter c) {
                    return c.bump(5) + c.doubleBump(2);
                }

                int useSealedBaseParam(SealedBase b) {
                    return b.tag();
                }

                int main() {
                    LeafCounter lc = new LeafCounter(10);
                    // bump(5) -> 15; doubleBump(2) -> 17 + 19 = 36; sum = 51
                    if (useLeafParam(lc) != 51) return 1;

                    SealedBase s1 = new SealedBase();
                    SealedBase s2 = new SealedChild();
                    if (useSealedBaseParam(s1) != 1) return 2;
                    if (useSealedBaseParam(s2) != 2) return 3;
                    return 0;
                }
                """;
        BuildOutput out = compileAndRun(source, tempDir, "devirt_level1");
        assertEquals(0, out.run().exitCode(), out.run().output());

        String leafFnIr = extractFunctionIr(out.ir(), "_useLeafParam__");
        assertFalse(leafFnIr.contains("%vt.fn"), "Sealed leaf parameter should not use vtable dispatch:\n" + leafFnIr);
        assertTrue(leafFnIr.contains("_LeafCounter_4_bump__"), "Expected direct call to LeafCounter.bump:\n" + leafFnIr);

        String doubleBumpIr = extractFunctionIr(out.ir(), "_LeafCounter_10_doubleBump__");
        assertFalse(doubleBumpIr.contains("%vt.fn"), "Implicit this call on sealed leaf class should not use vtable:\n" + doubleBumpIr);

        String baseFnIr = extractFunctionIr(out.ir(), "_useSealedBaseParam__");
        assertTrue(baseFnIr.contains("%vt.fn"), "Sealed class WITH subclass must preserve virtual dispatch:\n" + baseFnIr);
    }

    @Test
    @DisplayName("Level 2: Effectively-const interface locals eliminate itable dispatch (methods, props, [], unsafe, defaults); mutable/addr-taken stay dynamic")
    void level2EffectivelyConstLocals(@TempDir Path tempDir) throws Exception {
        String source = """
                interface IntBag extends WritableIndexable<ulong, int> {
                    int total();
                    int value { get; set; }
                    default int doubledTotal() { return total() * 2; }
                }

                class FastBag implements IntBag {
                    private int a;
                    private int b;
                    public FastBag(int a, int b) { this.a = a; this.b = b; }

                    @Override
                    public int total() { return a + b; }

                    @UnsafeCall
                    public int total() { return a + b + 100; }

                    @Override
                    public int value {
                        get => a;
                        set => a = value;
                    }

                    @Override
                    public int get(ulong index) { return index == 0ul ? a : b; }

                    @Override
                    public void set(ulong index, int val) {
                        if (index == 0ul) a = val; else b = val;
                    }

                    @Override
                    public ulong size() { return 2ul; }
                }

                class AltBag implements IntBag {
                    public int total() { return 999; }
                    public int value { get => 999; set {} }
                    public int get(ulong index) { return 999; }
                    public void set(ulong index, int val) {}
                    public ulong size() { return 1ul; }
                }

                int fastLocalPath() {
                    IntBag bag = new FastBag(3, 4);
                    bag.value = 10;
                    bag[1ul] = 20;
                    int safeSum = bag.total() + bag[0ul] + bag[1ul] + bag.value + bag.doubledTotal();
                    int unsafeSum;
                    unsafe {
                        unsafeSum = bag.total();
                    }
                    // a=10, b=20 -> safeSum = 30 + 10 + 20 + 10 + 60 = 130; unsafeSum = 130
                    return safeSum + unsafeSum;
                }

                int mutableLocalPath(boolean flip) {
                    IntBag bag = new FastBag(1, 2);
                    if (flip) {
                        bag = new AltBag();
                    }
                    return bag.total();
                }

                void swapBag(IntBag* p) {
                    *p = new AltBag();
                }

                int addressTakenLocalPath() {
                    IntBag bag = new FastBag(1, 2);
                    swapBag(&bag);
                    return bag.total();
                }

                int main() {
                    if (fastLocalPath() != 260) return 1;
                    if (mutableLocalPath(false) != 3) return 2;
                    if (mutableLocalPath(true) != 999) return 3;
                    if (addressTakenLocalPath() != 999) return 4;
                    return 0;
                }
                """;
        BuildOutput out = compileAndRun(source, tempDir, "devirt_level2");
        assertEquals(0, out.run().exitCode(), out.run().output());

        String fastIr = extractFunctionIr(out.ir(), "_fastLocalPath__");
        assertFalse(fastIr.contains("%if.fn"), "Effectively-const interface local must NOT dispatch via itable:\n" + fastIr);
        assertFalse(fastIr.contains("%vt.fn"), "Effectively-const interface local must NOT dispatch via vtable:\n" + fastIr);
        assertTrue(fastIr.contains("_FastBag_5_total__"), "Expected direct call to FastBag.total:\n" + fastIr);
        assertTrue(fastIr.contains("_FastBag_3_get__"), "Expected direct call to FastBag.get:\n" + fastIr);
        assertTrue(fastIr.contains("_FastBag_5_total__0F___unsafe"), "Expected direct call to @UnsafeCall FastBag.total:\n" + fastIr);

        String mutIr = extractFunctionIr(out.ir(), "_mutableLocalPath__");
        assertTrue(mutIr.contains("%if.fn"), "Reassigned local must preserve itable dispatch:\n" + mutIr);

        String addrIr = extractFunctionIr(out.ir(), "_addressTakenLocalPath__");
        assertTrue(addrIr.contains("%if.fn"), "Address-taken local must preserve itable dispatch:\n" + addrIr);
    }

    @Test
    @DisplayName("Level 3: Const interface fields initialized inline or unanimously in constructors (with sealed-leaf `is` and `this(...)`) devirtualize cleanly")
    void level3ConstFieldsDevirtualization(@TempDir Path tempDir) throws Exception {
        String source = """
                interface Counter {
                    int next();
                }

                sealed class SealedCounter implements Counter {
                    private int v;
                    public SealedCounter() { this.v = 1; }
                    public SealedCounter(Counter other) { this.v = other.next() + 10; }
                    @Override
                    public int next() { v += 1; return v; }
                }

                class OpenCounter implements Counter {
                    private int v;
                    public OpenCounter(int v) { this.v = v; }
                    @Override
                    public int next() { return v; }
                }

                class SubOpenCounter extends OpenCounter {
                    public SubOpenCounter(int v) { super(v); }
                    @Override
                    public int next() { return 777; }
                }

                class AlwaysSealedHolder {
                    public const Counter counter;

                    public AlwaysSealedHolder() {
                        this.counter = new SealedCounter();
                    }

                    public AlwaysSealedHolder(int ignored) {
                        this();
                    }

                    public AlwaysSealedHolder(Counter input) {
                        this.counter = input is SealedCounter sc ? sc : new SealedCounter(input);
                    }

                    public int readNext() {
                        return counter.next();
                    }
                }

                class InlineConstHolder {
                    public const Counter counter = new OpenCounter(50);
                    public int readInline() { return counter.next(); }
                }

                class OpenIsHolder {
                    public const Counter counter;
                    public OpenIsHolder(Counter input) {
                        // OpenCounter is NOT sealed, so `input is OpenCounter oc` might be a SubOpenCounter!
                        this.counter = input is OpenCounter oc ? oc : new OpenCounter(5);
                    }
                    public int readOpen() { return counter.next(); }
                }

                int main() {
                    AlwaysSealedHolder h1 = new AlwaysSealedHolder();
                    if (h1.readNext() != 2) return 1;

                    AlwaysSealedHolder h2 = new AlwaysSealedHolder(99);
                    if (h2.readNext() != 2) return 2;

                    AlwaysSealedHolder h3 = new AlwaysSealedHolder(new OpenCounter(7));
                    // new SealedCounter(OpenCounter(7)) -> v = 17, next() -> 18
                    if (h3.readNext() != 18) return 3;

                    SealedCounter existing = new SealedCounter();
                    AlwaysSealedHolder h4 = new AlwaysSealedHolder(existing);
                    if (h4.readNext() != 2) return 4;

                    InlineConstHolder ih = new InlineConstHolder();
                    if (ih.readInline() != 50) return 5;

                    OpenIsHolder oh = new OpenIsHolder(new SubOpenCounter(1));
                    // Must NOT devirtualize to OpenCounter.next() — must call SubOpenCounter.next() == 777!
                    if (oh.readOpen() != 777) return 6;

                    return 0;
                }
                """;
        BuildOutput out = compileAndRun(source, tempDir, "devirt_level3");
        assertEquals(0, out.run().exitCode(), out.run().output());

        String sealedHolderIr = extractFunctionIr(out.ir(), "_AlwaysSealedHolder_8_readNext__");
        assertFalse(sealedHolderIr.contains("%if.fn"), "Unanimous const field with sealed-leaf `is` must devirtualize:\n" + sealedHolderIr);
        assertTrue(sealedHolderIr.contains("_SealedCounter_4_next__"), "Expected direct call to SealedCounter.next:\n" + sealedHolderIr);

        String inlineIr = extractFunctionIr(out.ir(), "_InlineConstHolder_10_readInline__");
        assertFalse(inlineIr.contains("%if.fn"), "Inline const field initialized with `new` must devirtualize:\n" + inlineIr);
        assertTrue(inlineIr.contains("_OpenCounter_4_next__"), "Expected direct call to OpenCounter.next:\n" + inlineIr);

        String openIsIr = extractFunctionIr(out.ir(), "_OpenIsHolder_8_readOpen__");
        assertTrue(openIsIr.contains("%if.fn"), "Const field with non-sealed `is` branch MUST preserve virtual dispatch:\n" + openIsIr);
    }

    @Test
    @DisplayName("@OpenForMetacode annotation in core accepts valid targets and rejects invalid targets (E2052)")
    void openForMetacodeAnnotationValidation(@TempDir Path tempDir) throws Exception {
        String validSource = """
                @OpenForMetacode
                class Model {
                    @OpenForMetacode
                    private int secret;

                    @OpenForMetacode
                    public Model(int s) { this.secret = s; }

                    @OpenForMetacode
                    public int getSecret() { return secret; }
                }

                @OpenForMetacode
                int helper() {
                    Model m = new Model(42);
                    return m.getSecret();
                }

                int main() {
                    return helper() == 42 ? 0 : 1;
                }
                """;
        BuildOutput out = compileAndRun(validSource, tempDir, "open_for_metacode_valid");
        assertEquals(0, out.run().exitCode(), out.run().output());

        String invalidSource = """
                int main() {
                    @OpenForMetacode
                    int x = 1;
                    return x;
                }
                """;
        SemanticModel badModel = new SemanticChecker().analyze(parse(invalidSource));
        assertTrue(badModel.hasErrors(), "Expected E2052 when applying @OpenForMetacode to a local variable");
        assertTrue(
                badModel.diagnostics().errors().stream().anyMatch(d -> "E2052".equals(d.code())),
                () -> "Expected E2052, got: " + badModel.diagnostics().errors()
        );
    }
}
