package com.mar.compiler.semantic;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.type.SimpleType;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.pass.AnalysisContext;
import com.mar.compiler.semantic.pass.LiteralDecoder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SemanticCheckerTest {

    private static final Position POS = new Position(1, 1);

    private List<Statement> parseProgram(String src) throws Exception {
        try (Lexer lexer = new Lexer(src)) {
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);
            return parser.parseStatements(t -> !t.isAtEnd());
        }
    }

    private SemanticModel analyze(String src) throws Exception {
        return new SemanticChecker().analyze(parseProgram(src));
    }

    private SemanticModel analyzeStatements(List<Statement> stmts) {
        return new SemanticChecker().analyze(stmts);
    }

    private void assertNoErrors(SemanticModel model) {
        assertFalse(
                model.hasErrors(),
                () -> "Expected no semantic errors, got: "
                        + model.diagnostics().errors().stream().map(SemanticDiagnostic::format).toList()
        );
    }

    private void assertHasError(SemanticModel model, String expectedCode) {
        assertTrue(
                model.diagnostics().errors().stream().anyMatch(d -> d.code().equals(expectedCode)),
                () -> "Expected error [" + expectedCode + "], got: "
                        + model.diagnostics().all().stream().map(SemanticDiagnostic::format).toList()
        );
    }

    private void assertHasWarning(SemanticModel model, String expectedCode) {
        assertTrue(
                model.diagnostics().warnings().stream().anyMatch(d -> d.code().equals(expectedCode)),
                () -> "Expected warning [" + expectedCode + "], got: "
                        + model.diagnostics().all().stream().map(SemanticDiagnostic::format).toList()
        );
    }

    private void assertNoWarning(SemanticModel model, String unexpectedCode) {
        assertFalse(
                model.diagnostics().warnings().stream().anyMatch(d -> d.code().equals(unexpectedCode)),
                () -> "Did not expect warning [" + unexpectedCode + "], got: "
                        + model.diagnostics().warnings().stream().map(SemanticDiagnostic::format).toList()
        );
    }

    private Statement bodyStmt(List<Statement> topLevel, int fnIndex, int stmtIndex) {
        FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, topLevel.get(fnIndex));
        return fn.body().statements().get(stmtIndex);
    }

    private VariableDeclarationStatement bodyVarDecl(List<Statement> topLevel, int fnIndex, int stmtIndex) {
        return assertInstanceOf(VariableDeclarationStatement.class, bodyStmt(topLevel, fnIndex, stmtIndex));
    }

    private Expression bodyVarInit(List<Statement> topLevel, int fnIndex, int stmtIndex) {
        return bodyVarDecl(topLevel, fnIndex, stmtIndex).declarators().getFirst().initializer();
    }

    private Expression bodyExpr(List<Statement> topLevel, int fnIndex, int stmtIndex) {
        return assertInstanceOf(ExpressionStatement.class, bodyStmt(topLevel, fnIndex, stmtIndex)).expression();
    }

    // =========================================================================
    // 1. Testes unitários dos componentes base (Lote 1 + LiteralDecoder)
    // =========================================================================

    @Nested
    class CoreUnitTests {

        @Test
        @DisplayName("DiagnosticBag separates errors and warnings and formats messages")
        void diagnosticBagBehavior() {
            DiagnosticBag bag = new DiagnosticBag();
            assertFalse(bag.hasErrors());
            assertEquals(0, bag.size());

            bag.warning("W0001", new Position(2, 5), "Sample warning.");
            assertFalse(bag.hasErrors());
            assertEquals(1, bag.warnings().size());
            assertTrue(bag.errors().isEmpty());
            assertTrue(bag.warnings().getFirst().isWarning());
            assertFalse(bag.warnings().getFirst().isError());
            assertEquals(
                    "Semantic warning [W0001] on row 2, column 5: Sample warning.",
                    bag.warnings().getFirst().format()
            );

            bag.error("E0001", new Position(3, 1), "Sample error.");
            assertTrue(bag.hasErrors());
            assertEquals(2, bag.size());
            assertEquals(1, bag.errors().size());
            assertEquals(
                    "Semantic error [E0001] on row 3, column 1: Sample error.",
                    bag.errors().getFirst().format()
            );
            assertThrows(UnsupportedOperationException.class, () -> bag.all().clear());
        }

        @Test
        @DisplayName("PrimitiveType metadata, token lookup, and integer range fitting")
        void primitiveTypeMetadataAndBounds() {
            assertEquals(PrimitiveType.CHAR, PrimitiveType.fromTokenType(TokenType.KW_CHAR).orElseThrow());
            assertTrue(PrimitiveType.fromTokenType(TokenType.KW_STRING).isEmpty());

            assertEquals(4, PrimitiveType.CHAR.sizeBytes());
            assertEquals(4, PrimitiveType.CHAR.alignBytes());
            assertTrue(PrimitiveType.CHAR.isChar());
            assertFalse(PrimitiveType.CHAR.isNumeric());
            assertFalse(PrimitiveType.CHAR.isNullable());

            assertTrue(PrimitiveType.BYTE.isSignedInteger());
            assertTrue(PrimitiveType.BYTE.fitsIn(BigInteger.valueOf(-128)));
            assertTrue(PrimitiveType.BYTE.fitsIn(BigInteger.valueOf(127)));
            assertFalse(PrimitiveType.BYTE.fitsIn(BigInteger.valueOf(128)));

            assertTrue(PrimitiveType.UBYTE.isUnsignedInteger());
            assertTrue(PrimitiveType.UBYTE.fitsIn(BigInteger.ZERO));
            assertTrue(PrimitiveType.UBYTE.fitsIn(BigInteger.valueOf(255)));
            assertFalse(PrimitiveType.UBYTE.fitsIn(BigInteger.valueOf(-1)));

            assertTrue(PrimitiveType.FLOAT.isFloating());
            assertTrue(PrimitiveType.FLOAT.isNumeric());
            assertTrue(PrimitiveType.BOOLEAN.isBoolean());
            assertTrue(PrimitiveType.VOID.isVoid());
            assertFalse(PrimitiveType.VOID.fitsIn(BigInteger.ZERO));
        }

        @Test
        @DisplayName("SemanticType display names, nullability, and FunctionSemanticType helpers")
        void semanticTypeProperties() {
            PointerSemanticType ptr = new PointerSemanticType(PrimitiveType.INT);
            ManagedRefSemanticType ref = new ManagedRefSemanticType(PrimitiveType.INT);
            SliceSemanticType slice = new SliceSemanticType(PrimitiveType.BYTE);
            FunctionSemanticType fn = new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.BYTE, PrimitiveType.INT), true);

            assertEquals("int*", ptr.displayName());
            assertTrue(ptr.isNullable());
            assertEquals("int^", ref.displayName());
            assertTrue(ref.isNullable());
            assertEquals("byte[]", slice.displayName());
            assertFalse(slice.isNullable());
            assertEquals("string", StringSemanticType.INSTANCE.displayName());
            assertFalse(StringSemanticType.INSTANCE.isNullable());
            assertEquals("object", ObjectSemanticType.INSTANCE.displayName());
            assertTrue(ObjectSemanticType.INSTANCE.isNullable());
            assertTrue(NullType.INSTANCE.isNullable());
            assertTrue(ErrorType.INSTANCE.isError());
            assertFalse(ErrorType.INSTANCE.isNullable());

            assertEquals("int(byte, int...)", fn.displayName());
            assertTrue(fn.isNullable());
            assertEquals(1, fn.minArity());
            assertEquals(PrimitiveType.INT, fn.variadicElementType());

            FunctionSemanticType nonVar = new FunctionSemanticType(PrimitiveType.VOID, List.of());
            assertEquals("void()", nonVar.displayName());
            assertEquals(0, nonVar.minArity());
            assertThrows(IllegalStateException.class, nonVar::variadicElementType);
            assertThrows(IllegalArgumentException.class, () -> new FunctionSemanticType(PrimitiveType.VOID, List.of(), true));
        }

        @Test
        @DisplayName("TargetLayout reports 64-bit sizes, alignments, and unsized types")
        void targetLayoutChecks() {
            TargetLayout layout = TargetLayout.DEFAULT_64BIT;

            assertEquals(8, layout.pointerSizeBytes());
            assertEquals(1, layout.sizeOf(PrimitiveType.BYTE).orElseThrow());
            assertEquals(4, layout.sizeOf(PrimitiveType.CHAR).orElseThrow());
            assertEquals(16, layout.sizeOf(PrimitiveType.CENT).orElseThrow());
            assertEquals(16, layout.sizeOf(PrimitiveType.DECIMAL).orElseThrow());
            assertEquals(8, layout.sizeOf(new PointerSemanticType(PrimitiveType.BYTE)).orElseThrow());
            assertEquals(8, layout.sizeOf(new ManagedRefSemanticType(PrimitiveType.INT)).orElseThrow());
            assertEquals(8, layout.sizeOf(new FunctionSemanticType(PrimitiveType.VOID, List.of())).orElseThrow());
            assertEquals(16, layout.sizeOf(new SliceSemanticType(PrimitiveType.BYTE)).orElseThrow());
            assertEquals(16, layout.sizeOf(StringSemanticType.INSTANCE).orElseThrow());

            assertEquals(8, layout.alignOf(new SliceSemanticType(PrimitiveType.BYTE)).orElseThrow());
            assertEquals(4, layout.alignOf(PrimitiveType.INT).orElseThrow());
            assertFalse(layout.isSized(PrimitiveType.VOID));
            assertTrue(layout.isSized(ObjectSemanticType.INSTANCE));
            assertEquals(8, layout.sizeOf(ObjectSemanticType.INSTANCE).orElseThrow());
            assertEquals(8, layout.alignOf(ObjectSemanticType.INSTANCE).orElseThrow());
            assertFalse(layout.isSized(NullType.INSTANCE));
            assertFalse(layout.isSized(ErrorType.INSTANCE));
            assertTrue(layout.alignOf(PrimitiveType.VOID).isEmpty());
        }

        @Test
        @DisplayName("TypeCompatibility checks widening, C ABI, promotions, casts, and main signatures")
        void typeCompatibilityHelpers() {
            assertTrue(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.LONG, PrimitiveType.INT));
            assertTrue(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.ULONG, PrimitiveType.UINT));
            assertTrue(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.DOUBLE, PrimitiveType.FLOAT));
            assertTrue(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.DOUBLE, PrimitiveType.INT));
            assertFalse(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.FLOAT, PrimitiveType.INT));
            assertFalse(TypeCompatibility.isImplicitPrimitiveWidening(PrimitiveType.LONG, PrimitiveType.ULONG));

            assertEquals(PrimitiveType.FLOAT, TypeCompatibility.commonNumericType(PrimitiveType.HALF, PrimitiveType.FLOAT).orElseThrow());
            assertEquals(PrimitiveType.DECIMAL, TypeCompatibility.commonNumericType(PrimitiveType.LONG, PrimitiveType.FLOAT).orElseThrow());
            assertEquals(PrimitiveType.DOUBLE, TypeCompatibility.commonNumericType(PrimitiveType.INT, PrimitiveType.FLOAT).orElseThrow());
            assertTrue(TypeCompatibility.commonNumericType(PrimitiveType.INT, PrimitiveType.ULONG).isEmpty());

            assertEquals(PrimitiveType.INT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.BYTE));
            assertEquals(PrimitiveType.INT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.UBYTE));
            assertEquals(PrimitiveType.INT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.SHORT));
            assertEquals(PrimitiveType.INT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.USHORT));
            assertEquals(PrimitiveType.INT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.BOOLEAN));
            assertEquals(PrimitiveType.DOUBLE, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.HALF));
            assertEquals(PrimitiveType.DOUBLE, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.FLOAT));
            assertEquals(PrimitiveType.UINT, TypeCompatibility.promoteCVariadicArgument(PrimitiveType.CHAR));
            assertEquals(TypeCompatibility.VOID_POINTER_TYPE, TypeCompatibility.promoteCVariadicArgument(NullType.INSTANCE));

            assertTrue(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.INT, List.of())));
            assertTrue(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.VOID, List.of())));
            assertTrue(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.INT, List.of(TypeCompatibility.STRING_SLICE_TYPE))));
            assertTrue(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.VOID, List.of(TypeCompatibility.STRING_SLICE_TYPE))));
            assertFalse(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.INT))));
            assertFalse(TypeCompatibility.isValidMainSignature(new FunctionSemanticType(PrimitiveType.INT, List.of(TypeCompatibility.STRING_SLICE_TYPE), true)));
        }

        @Test
        @DisplayName("Scope resolves hierarchically and detects duplicates locally")
        void scopeHierarchyAndDuplicates() {
            Scope module = new Scope(ScopeKind.MODULE, null);
            Scope loop = new Scope(ScopeKind.LOOP, module);
            Scope block = new Scope(ScopeKind.BLOCK, loop);

            VariableSymbol g = new VariableSymbol("x", PrimitiveType.INT, Set.of(), POS, true, false, false);
            VariableSymbol local = new VariableSymbol("x", PrimitiveType.LONG, Set.of(), POS, false, false, false);
            assertTrue(module.declareVariable(g));
            assertFalse(module.declareVariable(g));
            assertTrue(block.declareVariable(local));
            assertEquals(PrimitiveType.LONG, block.resolveVariable("x").orElseThrow().type());
            assertEquals(PrimitiveType.INT, loop.resolveVariable("x").orElseThrow().type());
            assertTrue(block.resolveLocalVariable("x").isPresent());
            assertTrue(loop.resolveLocalVariable("x").isEmpty());
            assertTrue(block.isInside(ScopeKind.LOOP));
            assertFalse(block.isInside(ScopeKind.SWITCH));
            assertEquals(1, module.localVariables().size());

            FunctionSymbol fn1 = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.INT)), List.of("a"), Set.of(), POS, true);
            FunctionSymbol fn2 = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.DOUBLE)), List.of("a"), Set.of(), POS, true);
            assertTrue(module.declareFunction(fn1));
            assertFalse(module.declareFunction(fn1));
            assertTrue(module.declareFunction(fn2));
            assertEquals(2, block.resolveFunctions("f").size());
            assertEquals(2, module.localFunctions().size());
        }

        @Test
        @DisplayName("OverloadResolver prefers exact over widening, non-variadic over variadic, and handles null for extern object...")
        void overloadResolverScoring() {
            FunctionSymbol fInt = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.INT)), List.of("a"), Set.of(), POS, true);
            FunctionSymbol fLong = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.LONG, List.of(PrimitiveType.LONG)), List.of("a"), Set.of(), POS, true);
            FunctionSymbol fVar = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.INT, List.of(PrimitiveType.INT), true), List.of("a"), Set.of(), POS, true);

            OverloadResolver.ResolutionResult exact = OverloadResolver.resolve(
                    List.of(fLong, fVar, fInt),
                    List.of(new OverloadResolver.CallArgument(PrimitiveType.INT, BigInteger.ONE))
            );
            assertEquals(fInt, assertInstanceOf(OverloadResolver.Resolved.class, exact).function());

            OverloadResolver.ResolutionResult noMatch = OverloadResolver.resolve(
                    List.of(),
                    List.of(new OverloadResolver.CallArgument(PrimitiveType.INT, BigInteger.ONE))
            );
            assertInstanceOf(OverloadResolver.NoMatch.class, noMatch);

            FunctionSymbol printf = new FunctionSymbol(
                    "printf",
                    new FunctionSemanticType(PrimitiveType.INT, List.of(TypeCompatibility.C_STRING_TYPE, ObjectSemanticType.INSTANCE), true),
                    List.of("fmt", "args"),
                    Set.of(TokenType.KW_EXTERN),
                    POS,
                    false
            );
            OverloadResolver.ResolutionResult printfNull = OverloadResolver.resolve(
                    List.of(printf),
                    List.of(
                            new OverloadResolver.CallArgument(TypeCompatibility.C_STRING_TYPE, null),
                            new OverloadResolver.CallArgument(NullType.INSTANCE, null)
                    )
            );
            assertEquals(printf, assertInstanceOf(OverloadResolver.Resolved.class, printfNull).function());
        }

        @Test
        @DisplayName("LiteralDecoder reports direct errors for malformed tokens (E3001, E3002, E3004, E3005, E3006)")
        void literalDecoderDirectErrors() {
            DiagnosticBag bag = new DiagnosticBag();
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.IDENTIFIER, "x", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.INT_LIT, "not_a_number", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.FLOAT_LIT, "bad.float", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.FLOAT_HEX_LIT, "0x1.g", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.FLOAT_HEX_LIT, "0x1.0p", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.FLOAT_HEX_LIT, "0x1p100000", POS), bag).type());
            assertEquals(ErrorType.INSTANCE, LiteralDecoder.decode(new Token(TokenType.CHAR_LIT, "''", POS), bag).type());

            List<String> codes = bag.errors().stream().map(SemanticDiagnostic::code).toList();
            assertEquals(List.of("E3001", "E3002", "E3004", "E3005", "E3005", "E3005", "E3006"), codes);
        }

        @Test
        @DisplayName("SemanticAnalyzer rejects ReturnStatement outside any function (E3093)")
        void returnOutsideFunctionDirect() {
            SemanticModel model = new SemanticModel();
            SemanticAnalyzer analyzer = new SemanticAnalyzer(model);
            ReturnStatement ret = new ReturnStatement(new Token(TokenType.KW_RETURN, "return", POS), null);
            ret.accept(analyzer, AnalysisContext.forModule(model.moduleScope()));
            assertHasError(model, "E3093");
        }
    }

    // =========================================================================
    // 2. Hello, World! e cenários completos de integração
    // =========================================================================

    @Nested
    class EndToEndScenarios {

        @Test
        @DisplayName("Hello, World! with extern puts and c-string literal")
        void helloWorldWithPuts() throws Exception {
            SemanticModel model = analyze("""
                    extern int puts(byte* s);

                    int main() {
                        puts(c"Hello, World!");
                        return 0;
                    }
                    """);
            assertNoErrors(model);
            FunctionSymbol main = model.getMainFunction().orElseThrow();
            assertEquals("main", main.name());
            assertEquals(PrimitiveType.INT, main.signature().returnType());
        }

        @Test
        @DisplayName("Hello, World! with extern printf, string.cString(), promotions, and null")
        void helloWorldWithPrintfAndPromotions() throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    int main(string[] args) {
                        string name = "Mar";
                        printf(c"Hi %s %d %f %c %p\\n", name.cString(), (byte) 1, (float) 2.5, 'A', null);
                        return 0;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            CallExpression call = assertInstanceOf(CallExpression.class, bodyExpr(stmts, 1, 1));
            CVariadicCallInfo info = model.getCVariadicCall(call).orElseThrow();
            assertEquals("printf", info.target().name());
            assertEquals(
                    List.of(
                            TypeCompatibility.C_STRING_TYPE,
                            TypeCompatibility.C_STRING_TYPE,
                            PrimitiveType.INT,
                            PrimitiveType.DOUBLE,
                            PrimitiveType.UINT,
                            TypeCompatibility.VOID_POINTER_TYPE
                    ),
                    info.promotedArgumentTypes()
            );
        }

        @Test
        @DisplayName("Forward function calls work through DeclarationCollector hoisting")
        void forwardFunctionCalls() throws Exception {
            SemanticModel model = analyze("""
                    int main() {
                        return helper(21);
                    }

                    int helper(int x) {
                        return x * 2;
                    }
                    """);
            assertNoErrors(model);
        }
    }

    // =========================================================================
    // 3. Resolução de tipos (E1001–E1007)
    // =========================================================================

    @Nested
    class TypeResolutionTests {

        @Test
        @DisplayName("Reject var in type positions (E1002) and unknown types (E1004), while accepting 'type'")
        void unsupportedAndUnknownTypes() throws Exception {
            assertHasError(analyze("void f() { List<int> xs = null; }"), "E1004");
            assertHasError(analyze("void f(var x) { }"), "E1002");
            assertHasError(analyze("void f() { var* p = null; }"), "E1002");
            assertNoErrors(analyze("void f() { type t = null; }"));
            assertHasError(analyze("void f() { UnknownType u = null; }"), "E1004");
        }

        @Test
        @DisplayName("Reject void^ (E1005), void[] (E1006), and void parameter in function types (E1007)")
        void invalidCompoundVoidTypes() throws Exception {
            assertHasError(analyze("void f() { void^ r = null; }"), "E1005");
            assertHasError(analyze("void f() { void[] s = null; }"), "E1006");
            assertHasError(analyze("void f() { int(void, int) cb = null; }"), "E1007");
        }
    }

    // =========================================================================
    // 4. Declarações de módulo, modificadores, extern e main (E2001–E2021)
    // =========================================================================

    @Nested
    class DeclarationAndModifierTests {

        @Test
        @DisplayName("All 4 main signatures are accepted")
        void validMainSignatures() throws Exception {
            assertNoErrors(analyze("int main() { return 0; }"));
            assertNoErrors(analyze("void main() { }"));
            assertNoErrors(analyze("int main(string[] args) { return 0; }"));
            assertNoErrors(analyze("void main(string[] args) { }"));
        }

        @Test
        @DisplayName("Invalid, extern, and overloaded main functions are rejected")
        void invalidMainSignatures() throws Exception {
            assertHasError(analyze("int main(int argc) { return 0; }"), "E2012");
            assertHasError(analyze("string main() { return \"\"; }"), "E2012");
            assertHasError(analyze("int main(string[] args, int extra) { return 0; }"), "E2012");
            assertHasError(analyze("int main(string... args) { return 0; }"), "E2012");
            assertHasError(analyze("extern int main();"), "E2013");
            assertHasError(analyze("int main() { return 0; } void main(string[] args) { }"), "E2011");
        }

        @Test
        @DisplayName("@FullArgs is accepted only on main(string[] args) without arguments")
        void fullArgsAnnotationValidation() throws Exception {
            SemanticModel okInt = analyze("@FullArgs int main(string[] args) { return 0; }");
            assertNoErrors(okInt);
            assertTrue(okInt.isMainFullArgs());

            SemanticModel okVoid = analyze("@FullArgs void main(string[] args) { }");
            assertNoErrors(okVoid);
            assertTrue(okVoid.isMainFullArgs());

            SemanticModel defaultMain = analyze("int main(string[] args) { return 0; }");
            assertNoErrors(defaultMain);
            assertFalse(defaultMain.isMainFullArgs());

            assertHasError(analyze("@FullArgs int main() { return 0; }"), "E2052");
            assertHasError(analyze("@FullArgs void helper(string[] args) { }"), "E2052");
            assertHasError(analyze("@FullArgs <T> void gen(T x) { }"), "E2052");
            assertHasError(analyze("class C { @FullArgs void main(string[] args) { } }"), "E2052");
            assertHasError(analyze("@FullArgs(1) int main(string[] args) { return 0; }"), "E2056");
        }

        @Test
        @DisplayName("'family' and 'protected' are rejected on top-level functions and variables (E2001), while 'public', 'internal' and 'private' are allowed and 'package' is a normal identifier")
        void moduleVisibilityRules() throws Exception {
            assertNoErrors(analyze("public void f() { }"));
            assertNoErrors(analyze("internal void f() { }"));
            assertNoErrors(analyze("private void f() { }"));
            assertHasError(analyze("family int g = 1;"), "E2001");
            assertHasError(analyze("protected void f() { }"), "E2001");

            SemanticModel model = analyze("""
                    private int counter = 0;
                    private int package = 1;
                    private void inc() { counter += package; }
                    """);
            assertNoErrors(model);
            assertTrue(model.moduleScope().resolveLocalVariable("counter").orElseThrow().isModulePrivate());
            assertTrue(model.moduleScope().resolveLocalVariable("package").orElseThrow().isModulePrivate());
            assertTrue(model.moduleScope().resolveLocalFunctions("inc").getFirst().isModulePrivate());
        }

        @Test
        @DisplayName("Extern function rules: body (E2002), inline (E2003), static (E2004), missing body (E2005)")
        void externFunctionModifierRules() throws Exception {
            assertHasError(analyze("extern void f() { }"), "E2002");
            assertHasError(analyze("@Inline extern void f();"), "E2003");
            assertHasError(analyze("extern static void f();"), "E2004");
            assertHasError(analyze("void f();"), "E2005");
        }

        @Test
        @DisplayName("Extern C ABI compatibility rules for return types (E2006), parameters, and globals (E2007)")
        void externCApiCompatibility() throws Exception {
            assertHasError(analyze("extern string f();"), "E2006");
            assertHasError(analyze("extern int[] f();"), "E2006");
            assertHasError(analyze("extern int^ f();"), "E2006");
            assertHasError(analyze("extern object f();"), "E2006");

            assertHasError(analyze("extern void f(string s);"), "E2007");
            assertHasError(analyze("extern void f(int[] a);"), "E2007");
            assertHasError(analyze("extern void f(int^ r);"), "E2007");
            assertHasError(analyze("extern void f(object o);"), "E2007");
            assertHasError(analyze("extern string g;"), "E2007");
        }

        @Test
        @DisplayName("Duplicate parameter (E2008), extern overload conflict (E2009), and duplicate signature (E2010)")
        void functionDeclarationCollisions() throws Exception {
            assertHasError(analyze("void f(int a, int a) { }"), "E2008");
            assertHasError(analyze("extern void f(); extern void f(int x);"), "E2009");
            assertHasError(analyze("extern void f(); void f(int x) { }"), "E2009");
            assertHasError(analyze("void f(int x) { } int f(int y) { return y; }"), "E2010");
        }

        @Test
        @DisplayName("Global variable rules: inline (E2014), void (E2015), extern var/init (E2016), const (E2017), duplicate (E2021), weak (E3045)")
        void globalVariableRules() throws Exception {
            assertHasError(analyze("@Inline int g = 1;"), "E2052");
            assertHasError(analyze("extern static int g;"), "E2004");
            assertHasError(analyze("void g = null;"), "E2015");
            assertHasError(analyze("extern var g;"), "E2016");
            assertHasError(analyze("extern int g = 1;"), "E2016");
            assertHasError(analyze("const int g;"), "E2017");
            assertHasError(analyze("int g = 1; int g = 2;"), "E2021");
            assertHasError(analyze("weak int g = 1;"), "E3045");
            assertNoErrors(analyze("extern int errno; weak int^ wg = null;"));
        }

        @Test
        @DisplayName("Reject non-trailing variadic (E2018), void parameter (E2019), and module-level expression statement (E2020)")
        void parameterAndModuleLevelErrors() throws Exception {
            FunctionDeclarationStatement badVariadic = new FunctionDeclarationStatement(
                    Set.of(),
                    new SimpleType(new Token(TokenType.KW_VOID, "void", POS), true),
                    new Token(TokenType.IDENTIFIER, "bad", POS),
                    List.of(
                            new Parameter(new SimpleType(new Token(TokenType.KW_INT, "int", POS), true),
                                    new Token(TokenType.IDENTIFIER, "a", POS), true),
                            new Parameter(new SimpleType(new Token(TokenType.KW_INT, "int", POS), true),
                                    new Token(TokenType.IDENTIFIER, "b", POS), false)
                    ),
                    new BlockStatement(POS, List.of())
            );
            assertHasError(analyzeStatements(List.of(badVariadic)), "E2018");
            assertHasError(analyze("void f(void x) { }"), "E2019");
            assertHasError(analyze("int x = 1; x = 2;"), "E2020");
        }
    }

    // =========================================================================
    // 5. Decodificação de literais (números, char, strings UTF-8, c"", r"")
    // =========================================================================

    @Nested
    class LiteralDecodingTests {

        @Test
        @DisplayName("Decode integer bases, underscores, cent bounds, and negative minimum literals")
        void decodeIntegersAndBounds() throws Exception {
            String src = """
                    void f() {
                        var dec = 1_000;
                        var hex = 0x1A;
                        var bin = 0b1010;
                        var oct = 077;
                        var minLong = -9223372036854775808;
                        var minCent = -170141183460469231731687303715884105728;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            assertEquals(new BigInteger("1000"), ((DecodedLiteral.IntLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 0)).orElseThrow()).value());
            assertEquals(new BigInteger("26"), ((DecodedLiteral.IntLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 1)).orElseThrow()).value());
            assertEquals(new BigInteger("10"), ((DecodedLiteral.IntLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 2)).orElseThrow()).value());
            assertEquals(new BigInteger("63"), ((DecodedLiteral.IntLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 3)).orElseThrow()).value());
            assertEquals(PrimitiveType.LONG, model.getExpressionType(bodyVarInit(stmts, 0, 4)).orElseThrow());
            assertEquals(PrimitiveType.CENT, model.getExpressionType(bodyVarInit(stmts, 0, 5)).orElseThrow());

            assertHasError(analyze("void f() { var big = 340282366920938463463374607431768211456; }"), "E3003");
            assertHasError(analyze("void f() { var tooNeg = -170141183460469231731687303715884105729; }"), "E3003");
        }

        @Test
        @DisplayName("Decode decimal and hexadecimal floating-point literals")
        void decodeFloats() throws Exception {
            String src = """
                    void f() {
                        var d = 1.5;
                        var h = 0x1.aP10;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            DecodedLiteral.FloatLiteral dec = (DecodedLiteral.FloatLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 0)).orElseThrow();
            assertFalse(dec.isHexFloat());
            assertEquals(1.5, dec.approxDouble());

            DecodedLiteral.FloatLiteral hex = (DecodedLiteral.FloatLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 1)).orElseThrow();
            assertTrue(hex.isHexFloat());
            assertEquals(1664.0, hex.approxDouble());
        }

        @Test
        @DisplayName("Decode char literals (4-byte Unicode scalar values) and reject surrogates/out-of-range/bad escapes")
        void decodeChars() throws Exception {
            String src = """
                    void f() {
                        var a = 'a';
                        var emoji = '😀';
                        var nl = '\\n';
                        var u = '\\u0041';
                        var max = '\\u10FFFF';
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            assertEquals('a', ((DecodedLiteral.CharLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 0)).orElseThrow()).codePoint());
            assertEquals(0x1F600, ((DecodedLiteral.CharLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 1)).orElseThrow()).codePoint());
            assertEquals('\n', ((DecodedLiteral.CharLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 2)).orElseThrow()).codePoint());
            assertEquals(0x41, ((DecodedLiteral.CharLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 3)).orElseThrow()).codePoint());
            assertEquals(0x10FFFF, ((DecodedLiteral.CharLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 4)).orElseThrow()).codePoint());

            assertHasError(analyze("void f() { var c = '\\u110000'; }"), "E3008");
            assertHasError(analyze("void f() { var c = '\\uD800'; }"), "E3008");
            assertHasError(analyze("void f() { var c = '\\x'; }"), "E3009");
        }

        @Test
        @DisplayName("Decode normal, C, raw, and multiline strings and validate escape/interpolation rules")
        void decodeStrings() throws Exception {
            String src = """
                    void f() {
                        var s = "hi\\n\\t\\u0041";
                        var cs = c"abc\\0";
                        var raw = r"C:\\Users\\test\\n\\{name}";
                        var multi = \"""
                            line1
                            line2
                            \""";
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            DecodedLiteral.StringLiteral s = (DecodedLiteral.StringLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 0)).orElseThrow();
            assertEquals(DecodedLiteral.StringPrefix.NONE, s.prefix());
            assertEquals("hi\n\tA", s.value());
            assertEquals(StringSemanticType.INSTANCE, model.getExpressionType(bodyVarInit(stmts, 0, 0)).orElseThrow());

            DecodedLiteral.StringLiteral cs = (DecodedLiteral.StringLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 1)).orElseThrow();
            assertEquals(DecodedLiteral.StringPrefix.C, cs.prefix());
            assertEquals("abc\0", cs.value());
            assertEquals(TypeCompatibility.C_STRING_TYPE, model.getExpressionType(bodyVarInit(stmts, 0, 1)).orElseThrow());

            DecodedLiteral.StringLiteral raw = (DecodedLiteral.StringLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 2)).orElseThrow();
            assertEquals(DecodedLiteral.StringPrefix.RAW, raw.prefix());
            assertEquals("C:\\Users\\test\\n\\{name}", raw.value());

            DecodedLiteral.StringLiteral multi = (DecodedLiteral.StringLiteral) model.getDecodedLiteral((LiteralExpression) bodyVarInit(stmts, 0, 3)).orElseThrow();
            assertEquals("line1\nline2", multi.value());

            assertHasError(analyze("void f() { var s = c\"hi \\{name}\"; }"), "E3010");
            assertHasError(analyze("void f() { var s = \"\\uD800\"; }"), "E3008");
            assertHasError(analyze("void f() { var s = \"\\u12\"; }"), "E3007");
            assertHasError(analyze("void f() { var s = \"\\u12GZ\"; }"), "E3007");
            assertHasError(analyze("void f() { var s = \"\\q\"; }"), "E3009");
        }

        @Test
        @DisplayName("Empty multiline text blocks")
        void emptyMultilineTextBlocks() throws Exception {
            assertNoErrors(analyze("""
            void f() {
                var empty = \"""
                \""";
                var emptyIndented = \"""

                    \""";
            }
            """));
        }

        @Test
        @DisplayName("Multiline text block opening and closing barriers")
        void multilineTextBlockBarriers() throws Exception {
            assertHasError(analyze("""
            void f() {
                var s = \"""single line\""";
            }
            """), "E3011");

            assertHasError(analyze("""
            void f() {
                var s = \"""
                    content\""";
            }
            """), "E3011");

            assertHasError(analyze("""
            void f() {
                var s = \"""content
                    \""";
            }
            """), "E3011");
        }

        @Test
        @DisplayName("Multiline text block insufficient indentation")
        void multilineTextBlockInsufficientIndentation() throws Exception {
            assertHasError(analyze("""
            void f() {
                var s = \"""
                    valid
                  invalid
                    \""";
            }
            """), "E3011");
        }

        @Test
        @DisplayName("Multiline text block indentation with tabs and spaces")
        void multilineTextBlockMixedIndentation() throws Exception {
            String valid = """
                    void f() {
                    var s = ""\"
                    \t  content
                    \t  ""\";
                    }
                    """;

            String invalid = """
                    void f() {
                    var s = ""\"
                        content
                    \t  ""\";
                    }
                    """;

            assertNoErrors(analyze(valid));
            assertHasError(analyze(invalid), "E3011");
        }

        @Test
        @DisplayName("Multiline text blocks with CRLF line endings")
        void multilineTextBlocksWithCrLf() throws Exception {
            String src = """
                    void f() {
                        var s = ""\"
                            first
                            second
                            ""\";
                    }
                    """;

            assertNoErrors(analyze(src));
            assertNoErrors(analyze(src.replace("\n", "\r\n")));
        }

        @Test
        @DisplayName("Multiline text blocks with raw and C prefixes")
        void multilineTextBlockPrefixes() throws Exception {
            assertNoErrors(analyze("""
            void f() {
                var raw = r\"""
                    C:\\Users\\test
                    \\{name}
                    \""";

                var cstr = c\"""
                    hello
                    world
                    \""";

                var rawCstr = cr\"""
                    C:\\Users\\test
                    \""";
            }
            """));
        }

        @Test
        @DisplayName("Multiline interpolation across lines")
        void multilineInterpolationAcrossLines() throws Exception {
            assertNoErrors(analyze("""
            void f() {
                int a = 10;
                int b = 20;

                var s = \"""
                    \\{a} and \\{b}
                    \\{a}
                    \\{b}
                    \""";
            }
            """));
        }

        @Test
        @DisplayName("Multiline text block line continuation")
        void multilineTextBlockLineContinuation() throws Exception {
            String src = """
                    void f() {
                        var s = ""\"
                            first\\
                            second
                            ""\";
                    }
                    """;

            assertNoErrors(analyze(src));
        }
    }

    // =========================================================================
    // 6. Variáveis locais, var, zero-init com '= null' e modificadores locais
    // =========================================================================

    @Nested
    class VariablesAndNullZeroInitTests {

        @Test
        @DisplayName("'= null' zero-initializes any non-void type on declaration and assignment")
        void nullZeroInitialization() throws Exception {
            String src = """
                    void f() {
                        int x = null;
                        string s = null;
                        int[] arr = null;
                        boolean b = null;
                        char c = null;
                        int(int) fn = null;
                        x = null;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            for (int i = 0; i < 6; i++) {
                assertTrue(model.isZeroInitialized(bodyVarInit(stmts, 0, i)));
            }
            assertTrue(model.isZeroInitialized(((AssignmentExpression) bodyExpr(stmts, 0, 6)).value()));
        }

        @Test
        @DisplayName("Literal range checking, global var visibility, and implicit T* -> void*")
        void variableInitializationCompatibility() throws Exception {
            assertNoErrors(analyze("""
                    var globalVal = 42;
                    void f() {
                        ubyte ok = 255;
                        byte minOk = -128;
                        ulong u = 42;
                        int* ip = null;
                        void* vp = ip;
                        int g = globalVal;
                    }
                    """));

            assertHasError(analyze("void f() { ubyte bad = 256; }"), "E3048");
            assertHasError(analyze("void f() { byte bad = -129; }"), "E3048");
            assertHasError(analyze("void f() { ulong bad = -1; }"), "E3048");
            assertHasError(analyze("void f() { double d = 1.5; float f = d; }"), "E3048");
            assertHasError(analyze("void f() { float f = 1.5d; }"), "E3048");
            assertHasError(analyze("void f() { float f = 1e40; }"), "E3048");
            assertNoErrors(analyze("void f() { float ok = (float) 1.5; }"));
            assertHasError(analyze("void f() { void* vp = null; int* ip = vp; }"), "E3048");
        }

        @Test
        @DisplayName("Validate var inference rules, local modifiers, const, weak, and duplicate declarations")
        void varAndLocalModifierErrors() throws Exception {
            assertHasError(analyze("void f() { var x; }"), "E3040");
            assertHasError(analyze("void f() { var a = 1, b = 2; }"), "E3040");
            assertHasError(analyze("void f() { var x = null; }"), "E3041");
            assertHasError(analyze("void noop() { } void f() { var x = noop(); }"), "E3042");
            assertHasError(analyze("extern void g(); void f() { extern int x; }"), "E3043");
            assertHasError(analyze("void f() { public int x = 1; }"), "E3044");
            assertHasError(analyze("void f() { @Inline int x = 1; }"), "E2052");
            assertHasError(analyze("void f() { weak int x = 1; }"), "E3045");
            assertHasError(analyze("void f() { void x = null; }"), "E3046");
            assertHasError(analyze("void f() { int x = 1; int x = 2; }"), "E3047");
            assertHasError(analyze("void f() { const int c; }"), "E2017");

            assertNoErrors(analyze("void f() { weak int^ wr = null; int x = 1; { int x = 2; } }"));
        }
    }

    // =========================================================================
    // 7. Expressões unárias, binárias, atribuições, folding e nullability
    // =========================================================================

    @Nested
    class OperatorAndExpressionTests {

        @Test
        @DisplayName("Validate unary operators (+, -, !, ~, &, *, ++, --, defer)")
        void unaryOperators() throws Exception {
            assertNoErrors(analyze("""
                    void f() {
                        int x = 1;
                        var p = &x;
                        var v = *p;
                        var r = +x;
                        var n = -x;
                        var b = !false;
                        var bw = ~x;
                        x++;
                        --x;
                        p++;
                        int^ hr = null;
                        int hv = *hr;
                        int* hvp = &(*hr);
                    }
                    """));

            assertHasError(analyze("void f() { var r = +\"hi\"; }"), "E3011");
            assertHasError(analyze("void f() { uint u = 1; var r = -u; }"), "E3011");
            assertHasError(analyze("void f() { var r = !1; }"), "E3012");
            assertHasError(analyze("void f() { var r = ~1.5; }"), "E3013");
            assertHasError(analyze("void f() { var p = &(1 + 2); }"), "E3014");
            assertNoErrors(analyze("void f() { const int c = 1; var p = &c; }"));
            assertHasError(analyze("void f() { const int c = 1; int* p = &c; }"), "E3048");
            assertHasError(analyze("void f() { const int c = 1; var p = &c; *p = 2; }"), "E3030");
            assertHasError(analyze("void f() { void* vp = null; var v = *vp; }"), "E3016");
            assertHasError(analyze("void f() { var v = *42; }"), "E3017");
            assertHasError(analyze("void f() { const int c = 1; c++; }"), "E3030");
            assertHasError(analyze("void f() { boolean b = true; b++; }"), "E3018");
            assertHasError(analyze("void f() { void* vp = null; vp++; }"), "E3018");
            assertNoErrors(analyze("void f() { int x = 0; defer x++; }"));
            assertHasError(analyze("void f() { int x = 0; var r = defer x; }"), "E3021");
            assertHasError(analyze("void f() { defer { return; } }"), "E3093");
        }

        @Test
        @DisplayName("Constant folding for chained string concatenation")
        void stringConstantFolding() throws Exception {
            String src = """
                    void f() {
                        var s = "hello" + " " + "world";
                        var dyn = s + "!";
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            BinaryExpression folded = assertInstanceOf(BinaryExpression.class, bodyVarInit(stmts, 0, 0));
            assertEquals("hello world", model.getFoldedString(folded).orElseThrow());

            BinaryExpression dynamic = assertInstanceOf(BinaryExpression.class, bodyVarInit(stmts, 0, 1));
            assertTrue(model.getFoldedString(dynamic).isEmpty());

            assertHasError(analyze("void f() { var bad = c\"a\" + c\"b\"; }"), "E3026");
        }

        @Test
        @DisplayName("Pointer arithmetic, numeric promotions, bitwise, shifts, equality, relational, and logical checks")
        void binaryOperators() throws Exception {
            String src = """
                    void f() {
                        byte* p = c"abc";
                        var p2 = p + 2;
                        var p3 = 1 + p;
                        var p4 = p2 - 1;
                        var diff = p2 - p;
                        ulong u = 5;
                        var ul = u + 1;
                        boolean eq = u == 0;
                        boolean cmp = p < p2;
                        boolean ch = 'a' < 'z';
                        void* vp = p;
                        boolean peq = p == vp;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            assertEquals(TypeCompatibility.C_STRING_TYPE, model.getExpressionType(bodyVarInit(stmts, 0, 1)).orElseThrow());
            assertEquals(PrimitiveType.LONG, model.getExpressionType(bodyVarInit(stmts, 0, 4)).orElseThrow());
            assertEquals(PrimitiveType.ULONG, model.getExpressionType(bodyVarInit(stmts, 0, 6)).orElseThrow());

            assertHasError(analyze("void f() { void* vp = null; var p = vp + 1; }"), "E3016");
            assertHasError(analyze("void f() { int* a = null; byte* b = null; var d = a - b; }"), "E3026");
            assertHasError(analyze("void f() { int a = 1; ulong b = 2; var r = a + b; }"), "E3026");
            assertHasError(analyze("void f() { var r = 1.5 & 2.5; }"), "E3027");
            assertHasError(analyze("void f() { var r = 1.5 << 1; }"), "E3028");
            assertHasError(analyze("void f() { int x = 1; boolean r = x == null; }"), "E3015");
            assertHasError(analyze("void f() { string s = \"a\"; boolean r = s == null; }"), "E3015");
            assertHasError(analyze("void f() { int[] a = null; boolean r = a == null; }"), "E3015");
            assertHasError(analyze("void f() { int* a = null; byte* b = null; boolean r = a == b; }"), "E3015");
            assertHasError(analyze("void f() { boolean r = \"a\" < \"b\"; }"), "E3022");
            assertHasError(analyze("void f() { boolean r = 1 && 2; }"), "E3023");
            assertHasError(analyze("void f() { int x = 1; boolean r = x is SomeType; }"), "E1004");
            assertHasError(analyze("void f() { int x = 1; boolean r = x has foo; }"), "E1004");
        }

        @Test
        @DisplayName("Nullability rules: pointers, ARC refs, and function pointers are nullable for ==, ??, ??=, ?., !")
        void nullabilityAndCoalescing() throws Exception {
            assertNoErrors(analyze("""
                    void f() {
                        int* a = null;
                        int* b = null;
                        int* c = a ?? b;
                        a ??= b;
                        int* d = c!;
                        int(int) fn = null;
                        boolean isNull = fn == null;
                        int(int) fn2 = fn ?? fn;
                        int(int) fn3 = fn2!;
                    }
                    """));

            assertHasError(analyze("void f() { int x = 1; int y = x ?? 2; }"), "E3029");
            assertHasError(analyze("void f() { string s = \"a\"; var t = s ?? \"b\"; }"), "E3029");
            assertHasError(analyze("void f() { int* a = null; byte* b = null; var c = a ?? b; }"), "E3029");
            assertHasError(analyze("void f() { int x = 1; x ??= 2; }"), "E3033");
            assertHasError(analyze("void f() { int* a = null; byte* b = null; a ??= b; }"), "E3032");
            assertHasError(analyze("void f() { int x = 1; var y = x!; }"), "E3069");
            assertHasError(analyze("void f() { string s = \"a\"; var t = s!; }"), "E3069");
            assertHasWarning(analyze("void f() { var z = null!; }"), "W3002");
        }

        @Test
        @DisplayName("Assignment and compound assignment validation")
        void assignments() throws Exception {
            assertNoErrors(analyze("""
                    void f() {
                        int x = 0;
                        x += 5;
                        x <<= 1;
                        string s = "a";
                        s += "b";
                        boolean b = true;
                        b &&= false;
                        b ||= true;
                        byte* p = c"abc";
                        p += 1;
                    }
                    """));

            assertHasError(analyze("void f() { const int c = 1; c = 2; }"), "E3030");
            assertHasError(analyze("void f() { int x = 1; x = \"str\"; }"), "E3032");
            assertHasError(analyze("void f() { int i = 0; double d = 1.5; i += d; }"), "E3032");
            assertHasError(analyze("void f() { int x = 1; x &&= true; }"), "E3023");
        }

        @Test
        @DisplayName("Strict identity (=== / !==) and universal equals/hashCode/toString methods")
        void identityAndUniversalBuiltInMethods() throws Exception {
            assertNoErrors(analyze("""
                    void f() {
                        int a = 3;
                        boolean eq1 = 3.equals(a);
                        long h1 = 3.hashCode();
                        string s1 = 3.toString();
                        boolean eq2 = "mar".equals("mar");
                        long h2 = "mar".hashCode();
                        int* p = &a;
                        boolean id1 = p === p;
                        boolean id2 = p !== null;
                        int[]^ r1 = new (new int[2]);
                        int[]^ r2 = new (new int[2]);
                        boolean refEq = r1 == r2;
                        boolean refId = r1 === r2;
                    }
                    """));

            assertHasError(analyze("void f() { boolean r = 1 === 1; }"), "E3019");
            assertHasError(analyze("void f() { boolean r = \"a\" === \"a\"; }"), "E3019");
            assertHasError(analyze("void f() { int* a = null; byte* b = null; boolean r = a === b; }"), "E3019");
            assertHasError(analyze("void f() { boolean r = 3.equals(); }"), "E3075");
            assertHasError(analyze("void f() { boolean r = 3.equals(\"bad\"); }"), "E3076");
        }
    }

    // =========================================================================
    // 8. Acesso a membros, auto-deref, sobrecarga, varargs e pipelines
    // =========================================================================

    @Nested
    class MemberCallAndPipelineTests {

        @Test
        @DisplayName("Built-in members on slices and strings with 1-level auto-deref and safe navigation rules")
        void memberAccessAndAutoDeref() throws Exception {
            String src = """
                    void f() {
                        int[] arr = int[4];
                        var ap = arr.buffer;
                        var al = arr.length;
                        string s = "hello";
                        var sl = s.length;
                        var cs = s.cString();
                        var nt = s.isNullTerminated();
                        var ready = s.toCReady();
                        string* sp = &s;
                        var spl = sp.length;
                        var spcs = sp?.cString();
                        int[]^ hr = new (new int[3]);
                        var hrl = hr.length;
                        int[]** pp = null;
                        var ppl = (*pp).length;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            MemberAccessExpression al = assertInstanceOf(MemberAccessExpression.class, bodyVarInit(stmts, 0, 2));
            assertEquals(MemberKind.SLICE_LENGTH, model.getResolvedMember(al).orElseThrow().kind());
            assertEquals(PrimitiveType.ULONG, model.getExpressionType(al).orElseThrow());
            assertFalse(model.getResolvedMember(al).orElseThrow().autoDereferenced());

            MemberAccessExpression spl = assertInstanceOf(MemberAccessExpression.class, bodyVarInit(stmts, 0, 9));
            assertTrue(model.getResolvedMember(spl).orElseThrow().autoDereferenced());

            MemberAccessExpression hrl = assertInstanceOf(MemberAccessExpression.class, bodyVarInit(stmts, 0, 12));
            assertTrue(model.getResolvedMember(hrl).orElseThrow().autoDereferenced());

            assertHasError(analyze("void f() { int[] arr = int[2]; arr.length = 5; }"), "E3030");
            assertHasError(analyze("void f() { int[] arr = int[2]; var p = &arr.length; }"), "E3014");
            assertHasError(analyze("void f() { int[] arr = int[2]; arr.length(); }"), "E3074");
            assertHasError(analyze("void f() { string s = \"a\"; var m = s.cString; }"), "E3067");
            assertHasError(analyze("void f() { string s = \"a\"; var l = s?.length; }"), "E3065");
            assertNoErrors(analyze("void f() { string s = \"a\"; string* sp = &s; ulong? l = sp?.length; }"));
            assertNoErrors(analyze("void f() { string s = \"a\"; string* sp = &s; string? ok = sp?.toCReady(); }"));
            assertHasError(analyze("class A { public void ping() { } } void f(A a) { a?.ping(); }"), "E3068");
            assertHasError(analyze("void f() { int[]** pp = null; var l = pp.length; }"), "E3066");
            assertHasError(analyze("void f() { string s = \"a\"; var x = s.unknown; }"), "E3066");
            assertHasError(analyze("void f() { string s = \"a\"; var x = s.c_string(); }"), "E3066");
            assertHasError(analyze("void f() { int[] arr = int[2]; arr.buffer = null; }"), "E3030");
            assertHasError(analyze("void f() { int[] arr = int[2]; var p = arr.ptr; }"), "E3066");
        }

        @Test
        @DisplayName("Function overloading, function pointer disambiguation, and callable values")
        void overloadingAndFunctionValues() throws Exception {
            assertNoErrors(analyze("""
                    int fmt(int x) { return x; }
                    double fmt(double x) { return x; }
                    void f() {
                        int a = fmt(1);
                        double b = fmt(1.5);
                        int(int) fp = fmt;
                        int c = fp(42);
                    }
                    """));

            assertHasError(analyze("""
                    int amb(long a, int b) { return b; }
                    int amb(int a, long b) { return a; }
                    void f() { amb(1, 2); }
                    """), "E3071");
            assertHasError(analyze("""
                    int fmt(int x) { return x; }
                    double fmt(double x) { return x; }
                    void f() { var fp = fmt; }
                    """), "E3071");
            assertHasError(analyze("""
                    int fmt(int x) { return x; }
                    double fmt(double x) { return x; }
                    void f() { int(float) fp = fmt; }
                    """), "E3072");
            assertHasError(analyze("void f() { missing(); }"), "E3073");
            assertHasError(analyze("void f() { int x = 1; x(); }"), "E3074");
            assertHasError(analyze("""
                    int inc(int x) { return x + 1; }
                    void f() { int(int) fp = inc; fp(); }
                    """), "E3075");
            assertHasError(analyze("""
                    int inc(int x) { return x + 1; }
                    void f() { int(int) fp = inc; fp("bad"); }
                    """), "E3076");
        }

        @Test
        @DisplayName("Mar variadic functions support element lists, empty variadics, and direct slice forwarding")
        void marVariadicFunctions() throws Exception {
            String src = """
                    int sum(byte tag, int... nums) {
                        ulong n = nums.length;
                        return (int) n;
                    }
                    void f() {
                        int a = sum((byte) 1);
                        int b = sum((byte) 1, 10, 20);
                        int[] arr = int[2];
                        int c = sum((byte) 1, arr);
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            CallExpression callEmpty = assertInstanceOf(CallExpression.class, bodyVarInit(stmts, 1, 0));
            MarVariadicCallInfo emptyInfo = model.getMarVariadicCall(callEmpty).orElseThrow();
            assertEquals(1, emptyInfo.variadicStartIndex());
            assertEquals(PrimitiveType.INT, emptyInfo.elementType());
            assertFalse(emptyInfo.passSliceDirectly());

            CallExpression callDirect = assertInstanceOf(CallExpression.class, bodyVarInit(stmts, 1, 3));
            assertTrue(model.getMarVariadicCall(callDirect).orElseThrow().passSliceDirectly());

            assertHasError(analyze("""
                    extern int printf(byte* fmt, object... args);
                    void f() { printf(c"%s", "Mar"); }
                    """), "E3072");
        }

        @Test
        @DisplayName("Pipeline operator (|>) chains functions, extra args, and function variables")
        void pipelineOperator() throws Exception {
            assertNoErrors(analyze("""
                    int inc(int x) { return x + 1; }
                    int add(int a, int b) { return a + b; }
                    void f() {
                        int(int) fp = inc;
                        int r = 10 |> inc |> add(5) |> fp;
                    }
                    """));

            assertHasError(analyze("void f() { var r = 10 |> nope; }"), "E3073");
            assertHasError(analyze("void f() { var r = 10 |> 20; }"), "E3080");
        }
    }

    // =========================================================================
    // 9. Indexação, slicing, alocações, sizeof, casts e ternário
    // =========================================================================

    @Nested
    class MemorySliceCastAndSizeofTests {

        @Test
        @DisplayName("Indexing and slicing validate integer bounds, non-negative literals, and end >= start")
        void indexAndSlice() throws Exception {
            String src = """
                    void f() {
                        byte* raw = c"abcdef";
                        var sub = raw[0..3];
                        var sub2 = sub[1..2];
                        byte ch = sub2[0];
                        sub2[0] = (byte) 65;
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);
            assertEquals(new SliceSemanticType(PrimitiveType.BYTE), model.getExpressionType(bodyVarInit(stmts, 0, 1)).orElseThrow());

            assertHasError(analyze("void f() { int[] a = int[3]; var x = a[1.5]; }"), "E3050");
            assertHasError(analyze("void f() { int[] a = int[3]; var x = a[-1]; }"), "E3051");
            assertHasError(analyze("void f() { int[] a = int[3]; var s = a[2..1]; }"), "E3052");
            assertHasError(analyze("void f() { int x = 1; var y = x[0]; }"), "E3053");
            assertHasError(analyze("void f() { int x = 1; var s = x[0..1]; }"), "E3054");
            assertHasError(analyze("void f() { void* vp = null; var x = vp[0]; }"), "E3016");
            assertHasError(analyze("void f() { void* vp = null; var s = vp[0..2]; }"), "E3016");
        }

        @Test
        @DisplayName("Stack and heap allocations and sizeof")
        void allocationsAndSizeof() throws Exception {
            String src = """
                    void f() {
                        var stackArr = int[10];
                        var heapArr = new int[5];
                        var ptrSz = sizeof(int*);
                        var sliceSz = sizeof(int[]);
                        var strSz = sizeof(string);
                        var charSz = sizeof(char);
                        var boxedInt = new (42);
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            assertEquals(new SliceSemanticType(PrimitiveType.INT), model.getExpressionType(bodyVarInit(stmts, 0, 0)).orElseThrow());
            assertEquals(new SliceSemanticType(PrimitiveType.INT), model.getExpressionType(bodyVarInit(stmts, 0, 1)).orElseThrow());
            assertEquals(PrimitiveType.ULONG, model.getExpressionType(bodyVarInit(stmts, 0, 2)).orElseThrow());
            assertEquals(new ManagedRefSemanticType(PrimitiveType.INT), model.getExpressionType(bodyVarInit(stmts, 0, 6)).orElseThrow());

            assertHasError(analyze("void f() { var a = new int[-1]; }"), "E3056");
            assertHasError(analyze("void f() { var a = int[1.5]; }"), "E3056");
            assertHasError(analyze("void f() { var a = new void[4]; }"), "E3055");
            assertHasError(analyze("void f() { var o = new int(5); }"), "E3058");
            assertHasError(analyze("void f() { var o = new void(); }"), "E3057");
            assertHasError(analyze("void f() { var s = sizeof(void); }"), "E3060");
            assertNoErrors(analyze("void f() { var s = sizeof(object); var arr = new object[4]; }"));
        }

        @Test
        @DisplayName("Classify all CastKind variants and emit W3001 on alignment-increasing slice reinterpret")
        void castClassificationsAndErrors() throws Exception {
            // Build valid program without non-existent 'f' float suffix
            String castsSrc = """
                    int id(int x) { return x; }
                    void f() {
                        int i = 10;
                        double d = 1.5;
                        float fl = (float) d;
                        byte* bp = c"hi";
                        int(int) fn = id;
                        byte[] bs = null;
                        int[] ints = null;
                        var c0 = (int) i;
                        var c1 = (long) i;
                        var c2 = (short) i;
                        var c3 = (uint) i;
                        var c4 = (double) i;
                        var c5 = (int) d;
                        var c6 = (double) fl;
                        var c7 = (uint) 'a';
                        var c8 = (char) 65;
                        var c9 = (int*) bp;
                        var c10 = (byte*) fn;
                        var c11 = (ulong) bp;
                        var c12 = (byte*) 0;
                        var c13 = (byte^) (int^) null;
                        var c14 = (int[]) bs;
                        var c15 = (byte[]) ints;
                        var c16 = (byte*) null;
                    }
                    """;
            List<Statement> stmts = parseProgram(castsSrc);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);
            assertHasWarning(model, "W3001");

            CastKind[] expected = {
                    CastKind.IDENTITY,
                    CastKind.WIDEN_INT,
                    CastKind.NARROW_INT,
                    CastKind.INT_SIGN_REINTERPRET,
                    CastKind.INT_TO_FLOAT,
                    CastKind.FLOAT_TO_INT,
                    CastKind.WIDEN_FLOAT,
                    CastKind.CHAR_TO_INT,
                    CastKind.INT_TO_CHAR,
                    CastKind.POINTER_TO_POINTER,
                    CastKind.FUNCTION_POINTER_CAST,
                    CastKind.POINTER_TO_INT,
                    CastKind.INT_TO_POINTER,
                    CastKind.MANAGED_REF_CAST,
                    CastKind.SLICE_REINTERPRET,
                    CastKind.SLICE_REINTERPRET,
                    CastKind.IDENTITY
            };

            for (int idx = 0; idx < expected.length; idx++) {
                CastExpression cast = assertInstanceOf(CastExpression.class, bodyVarInit(stmts, 1, 7 + idx));
                assertEquals(expected[idx], model.getCastKind(cast).orElseThrow(), "Mismatch at cast c" + idx);
            }

            // Down-aligning slice cast alone must not emit W3001
            SemanticModel downAlign = analyze("void f() { int[] ints = null; var bs = (byte[]) ints; }");
            assertNoErrors(downAlign);
            assertNoWarning(downAlign, "W3001");

            assertHasError(analyze("void f() { var x = (int) null; }"), "E3061");
            assertHasError(analyze("void f() { var x = (int) \"hi\"; }"), "E3061");
            assertHasError(analyze("void f() { var x = (void) 1; }"), "E3061");
            assertHasError(analyze("struct Bad { Bad self; } void f() { Bad[] bs = null; var raw = (byte[]) bs; }"), "E3062");
        }

        @Test
        @DisplayName("Ternary expression unifies numeric and nullable branch types")
        void ternaryBranches() throws Exception {
            assertNoErrors(analyze("""
                    void f(boolean c) {
                        var n = c ? 1 : 2.5;
                        int* p = null;
                        var q = c ? p : null;
                        void* vp = null;
                        var r = c ? p : vp;
                    }
                    """));

            assertHasError(analyze("void f() { var x = 1 ? 2 : 3; }"), "E3025");
            assertHasError(analyze("void f(boolean c) { var x = c ? 1 : \"a\"; }"), "E3085");
            assertHasError(analyze("void f(boolean c) { var x = c ? 1 : null; }"), "E3085");
        }
    }

    // =========================================================================
    // 10. Blocos com yield, controle de fluxo, switch, labels, FlowValidator, asm/swap
    // =========================================================================

    @Nested
    class ControlFlowAndBlockTests {

        @Test
        @DisplayName("Block expressions require yield on all paths when yielding a value")
        void blockExpressionsAndYield() throws Exception {
            SemanticModel model = analyze("""
                    int f(boolean c, int v) {
                        int a = { yield 42; }
                        var b = {
                            if (c) yield 1;
                            else yield 2.5;
                        }
                        int d = {
                            switch (v) {
                                case 1 -> yield 10;
                                default -> yield 20;
                            }
                        }
                        return a + d + (int) b;
                    }
                    """);
            assertNoErrors(model);

            assertHasError(analyze("void f() { yield 1; }"), "E3086");
            assertHasError(analyze("void f(boolean c) { int x = { if (c) yield 1; } }"), "E3087");
        }

        @Test
        @DisplayName("Conditions, break, continue, labels, and switch rules")
        void controlFlowRules() throws Exception {
            assertNoErrors(analyze("""
                    void f(int* p, int(int) fn) {
                        outer: for (int i = 0; i < 3; i++) {
                            while (i < 2) {
                                continue outer;
                            }
                            break outer;
                        }
                        switch (p) {
                            case null -> { }
                            default -> { }
                        }
                        switch (fn) {
                            case null -> { }
                            default -> { }
                        }
                    }
                    """));

            assertHasError(analyze("void f() { if (1) { } }"), "E3025");
            assertHasError(analyze("void f() { while (1) { } }"), "E3025");
            assertHasError(analyze("void f() { do { } while (1); }"), "E3025");
            assertHasError(analyze("void f() { for (; 1; ) { } }"), "E3025");

            assertHasError(analyze("void f() { break; }"), "E3097");
            assertHasError(analyze("void f() { continue; }"), "E3099");
            assertHasError(analyze("void f(int x) { switch (x) { case 1 -> continue; default -> { } } }"), "E3099");
            assertHasError(analyze("void f() { break ghost; }"), "E3096");
            assertHasError(analyze("void f(int x) { lbl: switch (x) { case 1 -> continue lbl; default -> { } } }"), "E3098");
            assertHasError(analyze("void f() { dup: dup: while (true) { break dup; } }"), "E3095");

            assertHasError(analyze("void f(int x) { switch (x) { default -> { } default -> { } } }"), "E3090");
            assertHasError(analyze("void f(int x) { switch (x) { case null -> { } default -> { } } }"), "E3091");
            assertHasError(analyze("void f(string s) { switch (s) { case null -> { } default -> { } } }"), "E3091");
            assertHasError(analyze("void f(int x) { switch (x) { case \"a\" -> { } default -> { } } }"), "E3092");
        }

        @Test
        @DisplayName("Return checks and FlowValidator (E4001 and W4001)")
        void returnAndFlowValidation() throws Exception {
            assertNoErrors(analyze("""
                    int f(int x) {
                        switch (x) {
                            case 1:
                            case 2:
                                return 10;
                            default:
                                return 20;
                        }
                    }
                    int g(boolean c) {
                        do {
                            return 1;
                        } while (c);
                    }
                    int* nullableRet() { return null; }
                    """));

            assertHasError(analyze("int f() { return; }"), "E3094");
            assertHasError(analyze("void f() { return 1; }"), "E3094");
            assertHasError(analyze("int f() { return null; }"), "E3094");
            assertHasError(analyze("ulong f() { return -1; }"), "E3094");
            assertHasError(analyze("int f() { int x = 1; }"), "E4001");
            assertHasError(analyze("int f(boolean c) { if (c) return 1; }"), "E4001");
            assertHasError(analyze("int f(int x) { switch (x) { case 1 -> return 1; } }"), "E4001");
            assertHasError(analyze("int f(boolean c) { do { if (c) break; return 1; } while (true); }"), "E4001");

            assertHasWarning(analyze("int f() { return 1; int dead = 2; }"), "W4001");
        }

        @Test
        @DisplayName("AsmExpression returns ULONG with output register, VOID without; SwapExpression accepts Executor")
        void asmAndSwap() throws Exception {
            String src = """
                    void f(Executor exec) {
                        asm { "nop" }
                        var out = asm { "mov rax, 1" } with { -> rax };
                        swap (exec) { out++; }
                    }
                    """;
            List<Statement> stmts = parseProgram(src);
            SemanticModel model = analyzeStatements(stmts);
            assertNoErrors(model);

            assertEquals(PrimitiveType.VOID, model.getExpressionType(bodyExpr(stmts, 0, 0)).orElseThrow());
            assertEquals(PrimitiveType.ULONG, model.getExpressionType(bodyVarInit(stmts, 0, 1)).orElseThrow());
            assertEquals(PrimitiveType.VOID, model.getExpressionType(bodyExpr(stmts, 0, 2)).orElseThrow());
        }
    }
}