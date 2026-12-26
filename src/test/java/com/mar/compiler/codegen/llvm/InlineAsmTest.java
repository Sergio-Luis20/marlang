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
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end, IR, and semantic tests for Stage 14d-1 (full extended inline {@code asm}):
 * - Intel and AT&amp;T dialects ({@code asm ("intel")}, {@code asm ("att")}) with automatic {@code $} escaping;
 * - Single typed expression outputs ({@code -> rax}, {@code -> (int) "=&r" out}, {@code -> (double) "=&x" out});
 * - Multiple lvalue outputs &amp; {@code inout} operands (tested live with x86-64 {@code cpuid});
 * - Memory constraints ({@code "m"}, {@code "=m"}, {@code inout "m"}) with opaque-pointer {@code elementtype};
 * - Immediate constraints ({@code "i"}), {@code const string} instruction blocks, clobbers, and {@code options}.
 */
class InlineAsmTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static boolean isX86_64() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return arch.contains("amd64") || arch.contains("x86_64");
    }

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

    @Test
    @DisplayName("E2E (x86-64): Intel & AT&T dialects, early-clobber, inout, cpuid multi-output, memory, immediate, SSE double, const string")
    void x86ExtendedInlineAsmEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(isX86_64(), "x86-64 inline assembly E2E test");
        String source = """
                const string ADD_INSTR = "add {dst}, {src}";

                int main() {
                    // 1. Default Intel dialect & classic '-> rax' returning ulong
                    ulong one = asm { "mov rax, 1" } with { -> rax };
                    if (one != 1UL) return 1;

                    // 2. Explicit Intel dialect with early-clobber '=&r', 2 inputs, typed return & clobber { cc }
                    int a = 17;
                    int b = 25;
                    int sum = asm ("intel") {
                        "mov {out}, {x}",
                        "add {out}, {y}"
                    } with {
                        x => a,
                        y => b,
                        -> (int) "=&r" out,
                        clobber { cc }
                    };
                    if (sum != 42) return 2;

                    // 3. Explicit AT&T dialect with automatic literal '$' escaping ('$10' -> '$$10')
                    int attRes = asm ("att") {
                        "movl {inVal}, {res}",
                        "addl $10, {res}"
                    } with {
                        inVal => sum,
                        -> (int) "=&r" res,
                        clobber { cc }
                    };
                    if (attRes != 52) return 3;

                    // 4. Symbolic 'inout' + compile-time 'const string' instruction block
                    int acc = 30;
                    asm ("intel") {
                        ADD_INSTR
                    } with {
                        inout dst => acc,
                        src => 12,
                        clobber { cc }
                    }
                    if (acc != 42) return 4;

                    // 5. Real hardware CPUID leaf 0: 4 simultaneous fixed-register outputs (2 inout + 2 out)
                    uint eax = 0u;
                    uint ebx = 0u;
                    uint ecx = 0u;
                    uint edx = 0u;
                    asm ("intel") volatile {
                        "cpuid"
                    } with {
                        inout eax => eax,
                        -> ebx => ebx,
                        inout ecx => ecx,
                        -> edx => edx,
                        clobber { cc }
                    }
                    if (eax < 1u || (ebx == 0u && edx == 0u && ecx == 0u)) return 5;

                    // 6. Memory constraints: '=m' write, 'm' read, and inout 'm' read-modify-write
                    int memSlot = 0;
                    asm ("intel") volatile {
                        "mov dword ptr {m}, 70"
                    } with {
                        -> "=m" m => memSlot,
                        clobber { memory }
                    }
                    if (memSlot != 70) return 6;

                    asm ("intel") volatile {
                        "add dword ptr {m}, 7"
                    } with {
                        inout "m" m => memSlot,
                        clobber { cc, memory }
                    }
                    if (memSlot != 77) return 7;

                    int readBack = asm ("intel") {
                        "mov {out}, dword ptr {m}"
                    } with {
                        "m" m => memSlot,
                        -> (int) out
                    };
                    if (readBack != 77) return 8;

                    // 7. Immediate constraint "i"
                    int shifted = asm ("intel") {
                        "mov {out}, {val}",
                        "shl {out}, {amt}"
                    } with {
                        val => 5,
                        "i" amt => 3,
                        -> (int) "=&r" out,
                        clobber { cc }
                    };
                    if (shifted != 40) return 9;

                    // 8. Floating-point SSE2 registers ('x' / '=&x') on double
                    double d1 = 1.5;
                    double d2 = 2.75;
                    double dSum = asm ("intel") {
                        "movsd {out}, {x}",
                        "addsd {out}, {y}"
                    } with {
                        x => d1,
                        y => d2,
                        -> (double) "=&x" out
                    };
                    if (dSum < 4.24 || dSum > 4.26) return 10;

                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d1_inline_asm");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("IR + Semantic: LLVM call asm emission, options { alignstack, noreturn }, FlowValidator, and diagnostics")
    void irAndSemanticChecks() throws Exception {
        String ir = emitIr("""
                int haltOrVal(int x) {
                    int outSlot;
                    asm ("intel") volatile {
                        "mov dword ptr {m}, {v}"
                    } with {
                        -> "=m" m => outSlot,
                        v => x,
                        clobber { cc, memory },
                        options { alignstack }
                    }
                    if (outSlot > 0) return outSlot;
                    asm ("intel") volatile {
                        "ud2"
                    } with {
                        options { noreturn }
                    }
                }
                int main() { return 0; }
                """);
        assertTrue(ir.contains("asm sideeffect alignstack inteldialect"), "Expected sideeffect alignstack inteldialect:\n" + ir);
        assertTrue(ir.contains("ptr elementtype(i32)"), "Expected opaque-pointer elementtype(i32) for =*m:\n" + ir);
        assertTrue(ir.contains("~{cc},~{memory}"), "Expected clobbers ~{cc},~{memory}:\n" + ir);
        assertTrue(ir.contains("unreachable"), "Expected unreachable after noreturn asm:\n" + ir);

        SemanticModel mNoWarn = check("""
                int f() {
                    int out;
                    asm ("intel") { "mov {o}, 5" } with { -> o => out }
                    return out;
                }
                """);
        assertFalse(mNoWarn.hasErrors(), "Unexpected errors: " + mNoWarn.diagnostics().errors());
        assertTrue(mNoWarn.diagnostics().warnings().stream().noneMatch(w -> "W3011".equals(w.code())),
                "Expected no W3011 for asm output target: " + mNoWarn.diagnostics().warnings());

        SemanticModel mBadImm = check("""
                void f(int x) {
                    asm ("intel") { "add eax, {imm}" } with { "i" imm => x }
                }
                """);
        assertTrue(mBadImm.diagnostics().errors().stream().anyMatch(e -> "E3101".equals(e.code())),
                "Expected E3101 for non-constant immediate: " + mBadImm.diagnostics().errors());

        SemanticModel mBadOut = check("""
                void f() {
                    const int c = 1;
                    asm ("intel") { "mov {o}, 2" } with { -> o => c }
                }
                """);
        assertTrue(mBadOut.diagnostics().errors().stream().anyMatch(e -> "E3030".equals(e.code())),
                "Expected E3030 for const output target: " + mBadOut.diagnostics().errors());

        SemanticModel mBadMem = check("""
                void f() {
                    asm ("intel") { "mov eax, dword ptr {m}" } with { "m" m => 1 + 2 }
                }
                """);
        assertTrue(mBadMem.diagnostics().errors().stream().anyMatch(e -> "E3014".equals(e.code())),
                "Expected E3014 for non-addressable memory input: " + mBadMem.diagnostics().errors());

        SemanticModel mBadOpt = check("""
                void f() {
                    asm { "nop" } with { options { bogus } }
                }
                """);
        assertTrue(mBadOpt.diagnostics().errors().stream().anyMatch(e -> "E3101".equals(e.code())),
                "Expected E3101 for unknown option: " + mBadOpt.diagnostics().errors());
    }
}
