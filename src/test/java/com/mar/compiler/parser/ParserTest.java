package com.mar.compiler.parser;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.lexer.Lexer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class ParserTest {

    private Statement parseStmt(String src) throws Exception {
        try (Lexer lexer = new Lexer(src)) {
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);
            return parser.parseStatement();
        }
    }

    private Expression parseExpr(String src) throws Exception {
        try (Lexer lexer = new Lexer(src)) {
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);
            return parser.parseExpression();
        }
    }

    @Nested
    class Statements {

        @Nested
        class ControlFlowStatementTests {

            void testIdentifierStatementCallExpression(Statement stmt, String expectedLexeme) {
                ExpressionStatement exprStmt = assertInstanceOf(ExpressionStatement.class, stmt);
                CallExpression call = assertInstanceOf(CallExpression.class, exprStmt.expression());
                IdentifierExpression identifierExpr = assertInstanceOf(IdentifierExpression.class, call.callee());

                Token token = identifierExpr.token();
                assertEquals(TokenType.IDENTIFIER, token.type());
                assertEquals(expectedLexeme, token.lexeme());
            }

            @Nested
            class IfStatements {

                @Test
                @DisplayName("Parse simple if statement")
                void parseIf() throws Exception {
                    Statement stmt = parseStmt("if (cond) { doSomething(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, ifStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    BlockStatement bodyBlock = assertInstanceOf(BlockStatement.class, ifStmt.thenBranch());
                    assertEquals(1, bodyBlock.statements().size());
                    testIdentifierStatementCallExpression(bodyBlock.statements().getFirst(), "doSomething");
                    assertNull(ifStmt.elseBranch());
                }

                @Test
                @DisplayName("Parse single line if statement")
                void parseIfSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (cond) doSomething();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, ifStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doSomething");
                    assertNull(ifStmt.elseBranch());
                }

                @Test
                @DisplayName("Parse if-else statement")
                void parseIfWithElse() throws Exception {
                    Statement stmt = parseStmt("if (cond) { doSomething(); } else { fallback(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, ifStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    BlockStatement thenBlock = assertInstanceOf(BlockStatement.class, ifStmt.thenBranch());
                    BlockStatement elseBlock = assertInstanceOf(BlockStatement.class, ifStmt.elseBranch());

                    testIdentifierStatementCallExpression(thenBlock.statements().getFirst(), "doSomething");
                    testIdentifierStatementCallExpression(elseBlock.statements().getFirst(), "fallback");
                }

                @Test
                @DisplayName("Parse single line if-else statement")
                void parseIfWithElseSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (cond) doSomething(); else fallback();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, ifStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doSomething");
                    testIdentifierStatementCallExpression(ifStmt.elseBranch(), "fallback");
                }

                @Test
                @DisplayName("Parse if with one else if statement")
                void parseIfWithOneElseIf() throws Exception {
                    Statement stmt = parseStmt("if (a) { doA(); } else if (b) { doB(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    BlockStatement thenBlock = assertInstanceOf(BlockStatement.class, ifStmt.thenBranch());
                    testIdentifierStatementCallExpression(thenBlock.statements().getFirst(), "doA");

                    IfStatement elseIfStmt = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    BlockStatement elseIfThenBlock = assertInstanceOf(BlockStatement.class, elseIfStmt.thenBranch());
                    testIdentifierStatementCallExpression(elseIfThenBlock.statements().getFirst(), "doB");
                    assertNull(elseIfStmt.elseBranch());
                }

                @Test
                @DisplayName("Parse single line if with one else if statement")
                void parseIfWithOneElseIfSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (a) doA(); else if (b) doB();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doA");

                    IfStatement elseIfStmt = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(elseIfStmt.thenBranch(), "doB");
                    assertNull(elseIfStmt.elseBranch());
                }

                @Test
                @DisplayName("Parse if with more than one else if statement")
                void parseIfWithMultipleElseIf() throws Exception {
                    Statement stmt = parseStmt("if (a) { doA(); } else if (b) { doB(); } else if (c) { doC(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(((BlockStatement) ifStmt.thenBranch()).statements().getFirst(), "doA");

                    IfStatement firstElseIf = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(((BlockStatement) firstElseIf.thenBranch()).statements().getFirst(), "doB");

                    IfStatement secondElseIf = assertInstanceOf(IfStatement.class, firstElseIf.elseBranch());
                    testIdentifierStatementCallExpression(((BlockStatement) secondElseIf.thenBranch()).statements().getFirst(), "doC");
                    assertNull(secondElseIf.elseBranch());
                }

                @Test
                @DisplayName("Parse single line if with more than one else if statement")
                void parseIfWithMultipleElseIfSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (a) doA(); else if (b) doB(); else if (c) doC();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doA");

                    IfStatement firstElseIf = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(firstElseIf.thenBranch(), "doB");

                    IfStatement secondElseIf = assertInstanceOf(IfStatement.class, firstElseIf.elseBranch());
                    testIdentifierStatementCallExpression(secondElseIf.thenBranch(), "doC");
                    assertNull(secondElseIf.elseBranch());
                }

                @Test
                @DisplayName("Parse if with one else if and else statement")
                void parseIfWithOneElseIfAndElse() throws Exception {
                    Statement stmt = parseStmt("if (a) { doA(); } else if (b) { doB(); } else { fallback(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(((BlockStatement) ifStmt.thenBranch()).statements().getFirst(), "doA");

                    IfStatement elseIfStmt = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(((BlockStatement) elseIfStmt.thenBranch()).statements().getFirst(), "doB");

                    BlockStatement elseBlock = assertInstanceOf(BlockStatement.class, elseIfStmt.elseBranch());
                    testIdentifierStatementCallExpression(elseBlock.statements().getFirst(), "fallback");
                }

                @Test
                @DisplayName("Parse single line if with one else if and else statement")
                void parseIfWithOneElseIfAndElseSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (a) doA(); else if (b) doB(); else fallback();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doA");

                    IfStatement elseIfStmt = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(elseIfStmt.thenBranch(), "doB");

                    testIdentifierStatementCallExpression(elseIfStmt.elseBranch(), "fallback");
                }

                @Test
                @DisplayName("Parse if with more than one else if and else statement")
                void parseIfWithMultipleElseIfAndElse() throws Exception {
                    Statement stmt = parseStmt("if (a) { doA(); } else if (b) { doB(); } else if (c) { doC(); } else { fallback(); }");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(((BlockStatement) ifStmt.thenBranch()).statements().getFirst(), "doA");

                    IfStatement firstElseIf = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(((BlockStatement) firstElseIf.thenBranch()).statements().getFirst(), "doB");

                    IfStatement secondElseIf = assertInstanceOf(IfStatement.class, firstElseIf.elseBranch());
                    testIdentifierStatementCallExpression(((BlockStatement) secondElseIf.thenBranch()).statements().getFirst(), "doC");

                    BlockStatement elseBlock = assertInstanceOf(BlockStatement.class, secondElseIf.elseBranch());
                    testIdentifierStatementCallExpression(elseBlock.statements().getFirst(), "fallback");
                }

                @Test
                @DisplayName("Parse single line if with more than one else if and else statement")
                void parseIfWithMultipleElseIfAndElseSingleLine() throws Exception {
                    Statement stmt = parseStmt("if (a) doA(); else if (b) doB(); else if (c) doC(); else fallback();");
                    IfStatement ifStmt = assertInstanceOf(IfStatement.class, stmt);

                    testIdentifierStatementCallExpression(ifStmt.thenBranch(), "doA");

                    IfStatement firstElseIf = assertInstanceOf(IfStatement.class, ifStmt.elseBranch());
                    testIdentifierStatementCallExpression(firstElseIf.thenBranch(), "doB");

                    IfStatement secondElseIf = assertInstanceOf(IfStatement.class, firstElseIf.elseBranch());
                    testIdentifierStatementCallExpression(secondElseIf.thenBranch(), "doC");

                    testIdentifierStatementCallExpression(secondElseIf.elseBranch(), "fallback");
                }

            }

            @Nested
            class WhileStatements {

                @Test
                @DisplayName("Parse while statement")
                void parseWhileStatement() throws Exception {
                    Statement stmt = parseStmt("while (cond) { doSomething(); }");
                    WhileStatement whileStmt = assertInstanceOf(WhileStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, whileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    BlockStatement bodyBlock = assertInstanceOf(BlockStatement.class, whileStmt.body());
                    assertEquals(1, bodyBlock.statements().size());

                    testIdentifierStatementCallExpression(bodyBlock.statements().getFirst(), "doSomething");
                    assertNull(whileStmt.elseBody());
                }

                @Test
                @DisplayName("Parse while statement single line")
                void parseWhileSingleLine() throws Exception {
                    Statement stmt = parseStmt("while (cond) doSomething();");
                    WhileStatement whileStmt = assertInstanceOf(WhileStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, whileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    testIdentifierStatementCallExpression(whileStmt.body(), "doSomething");
                    assertNull(whileStmt.elseBody());
                }

                @Test
                @DisplayName("Parse while statement with else branch")
                void parseWhileWithElse() throws Exception {
                    Statement stmt = parseStmt("while (cond) { doSomething(); } else { fallback(); }");
                    WhileStatement whileStmt = assertInstanceOf(WhileStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, whileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    BlockStatement body = assertInstanceOf(BlockStatement.class, whileStmt.body());
                    BlockStatement elseBody = assertInstanceOf(BlockStatement.class, whileStmt.elseBody());

                    assertEquals(1, body.statements().size());
                    assertEquals(1, elseBody.statements().size());

                    testIdentifierStatementCallExpression(body.statements().getFirst(), "doSomething");
                    testIdentifierStatementCallExpression(elseBody.statements().getFirst(), "fallback");
                }

                @Test
                @DisplayName("Parse while statement with else branch single line")
                void parseWhileWithElseSingleLine() throws Exception {
                    Statement stmt = parseStmt("while (cond) doSomething(); else fallback();");
                    WhileStatement whileStmt = assertInstanceOf(WhileStatement.class, stmt);

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, whileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());

                    testIdentifierStatementCallExpression(whileStmt.body(), "doSomething");
                    testIdentifierStatementCallExpression(whileStmt.elseBody(), "fallback");
                }

            }

            @Nested
            class DoWhileStatements {

                @Test
                @DisplayName("Parse do-while statement with block body")
                void parseDoWhileBlock() throws Exception {
                    Statement stmt = parseStmt("do { doSomething(); } while (cond);");
                    DoWhileStatement doWhileStmt = assertInstanceOf(DoWhileStatement.class, stmt);

                    BlockStatement body = assertInstanceOf(BlockStatement.class, doWhileStmt.body());
                    assertEquals(1, body.statements().size());

                    testIdentifierStatementCallExpression(body.statements().getFirst(), "doSomething");

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, doWhileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());
                }

                @Test
                @DisplayName("Parse do-while statement with single line body")
                void parseDoWhileSingleLine() throws Exception {
                    Statement stmt = parseStmt("do doSomething(); while (cond);");
                    DoWhileStatement doWhileStmt = assertInstanceOf(DoWhileStatement.class, stmt);

                    testIdentifierStatementCallExpression(doWhileStmt.body(), "doSomething");

                    IdentifierExpression expr = assertInstanceOf(IdentifierExpression.class, doWhileStmt.condition());
                    assertEquals("cond", expr.token().lexeme());
                }

            }

            @Nested
            class ForStatements {

                @Test
                @DisplayName("Parse for statement with variable declaration and block body")
                void parseForStatementBlock() throws Exception {
                    Statement stmt = parseStmt("for (int i = 0; i < 10; i++) { doSomething(); }");
                    ForStatement forStmt = assertInstanceOf(ForStatement.class, stmt);

                    VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, forStmt.initializer());
                    assertEquals("int", decl.type().simpleType().type().lexeme());
                    assertEquals("i", decl.declarators().getFirst().name().lexeme());

                    BinaryExpression cond = assertInstanceOf(BinaryExpression.class, forStmt.condition());
                    assertEquals("<", cond.operator().lexeme());

                    assertEquals(1, forStmt.updates().size());
                    assertInstanceOf(UnaryExpression.class, forStmt.updates().getFirst()); // i++

                    BlockStatement bodyBlock = assertInstanceOf(BlockStatement.class, forStmt.body());
                    assertEquals(1, bodyBlock.statements().size());
                    testIdentifierStatementCallExpression(bodyBlock.statements().getFirst(), "doSomething");
                }

                @Test
                @DisplayName("Parse for statement with single line body and multiple updates")
                void parseForMultipleUpdatesSingleLine() throws Exception {
                    Statement stmt = parseStmt("for (int x = 0, y = 10; x < y; x++, y--) doSomething();");
                    ForStatement forStmt = assertInstanceOf(ForStatement.class, stmt);

                    VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, forStmt.initializer());
                    assertEquals(2, decl.declarators().size());
                    assertEquals("x", decl.declarators().get(0).name().lexeme());
                    assertEquals("y", decl.declarators().get(1).name().lexeme());

                    BinaryExpression cond = assertInstanceOf(BinaryExpression.class, forStmt.condition());
                    assertEquals("<", cond.operator().lexeme());

                    assertEquals(2, forStmt.updates().size());

                    testIdentifierStatementCallExpression(forStmt.body(), "doSomething");
                }

                @Test
                @DisplayName("Parse for statement with omitted clauses (infinite-style loop)")
                void parseForOmittedClauses() throws Exception {
                    Statement stmt = parseStmt("for (;;) doSomething();");
                    ForStatement forStmt = assertInstanceOf(ForStatement.class, stmt);

                    assertNull(forStmt.initializer());
                    assertNull(forStmt.condition());
                    assertTrue(forStmt.updates().isEmpty());
                    testIdentifierStatementCallExpression(forStmt.body(), "doSomething");
                }

            }

            @Nested
            class SwitchStatements {

                @Test
                @DisplayName("Parse traditional switch statement with colons and fall-through")
                void parseTraditionalSwitch() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case 1: doOne(); break; case 2: doTwo(); break; default: doDefault(); }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    assertEquals(3, switchStmt.cases().size());

                    // Case 1: 1
                    SwitchCase case1 = switchStmt.cases().getFirst();
                    assertFalse(case1.isDefault());
                    assertFalse(case1.isArrow());
                    assertEquals(1, case1.expressions().size());
                    assertNotNull(case1.expressions().getFirst());

                    // Case 2: 2
                    SwitchCase case2 = switchStmt.cases().get(1);
                    assertFalse(case2.isDefault());
                    assertFalse(case2.isArrow());
                    assertEquals(1, case2.expressions().size());

                    // Default branch
                    SwitchCase defaultCase = switchStmt.cases().get(2);
                    assertTrue(defaultCase.isDefault());
                    assertFalse(defaultCase.isArrow());
                    assertTrue(defaultCase.expressions().isEmpty());
                }

                @Test
                @DisplayName("Parse modern arrow syntax switch statement")
                void parseArrowSwitch() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case 1 -> doOne(); case 2 -> doTwo(); default -> doDefault(); }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    assertEquals(3, switchStmt.cases().size());

                    SwitchCase case1 = switchStmt.cases().getFirst();
                    assertFalse(case1.isDefault());
                    assertTrue(case1.isArrow());
                    testIdentifierStatementCallExpression(case1.statements().getFirst(), "doOne");

                    SwitchCase defaultCase = switchStmt.cases().get(2);
                    assertTrue(defaultCase.isDefault());
                    assertTrue(defaultCase.isArrow());
                    testIdentifierStatementCallExpression(defaultCase.statements().getFirst(), "doDefault");
                }

                @Test
                @DisplayName("Parse arrow switch with block bodies")
                void parseArrowSwitchWithBlocks() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case 1 -> { doOne(); } default -> { doDefault(); } }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    assertEquals(2, switchStmt.cases().size());

                    SwitchCase case1 = switchStmt.cases().getFirst();
                    assertTrue(case1.isArrow());
                    assertInstanceOf(BlockStatement.class, case1.statements().getFirst());

                    SwitchCase defaultCase = switchStmt.cases().get(1);
                    assertTrue(defaultCase.isArrow());
                    assertInstanceOf(BlockStatement.class, defaultCase.statements().getFirst());
                }

                @Test
                @DisplayName("Parse switch with multiple expressions per case")
                void parseSwitchMultipleExpressions() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case 1, 2, 3 -> doMany(); default -> doDefault(); }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    SwitchCase case1 = switchStmt.cases().getFirst();
                    assertEquals(3, case1.expressions().size());
                    assertTrue(case1.isArrow());
                    testIdentifierStatementCallExpression(case1.statements().getFirst(), "doMany");
                }

                @Test
                @DisplayName("Parse switch containing case null")
                void parseSwitchCaseNull() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case null -> handleNull(); default -> doDefault(); }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    assertEquals(2, switchStmt.cases().size());

                    SwitchCase caseNull = switchStmt.cases().getFirst();
                    assertEquals(1, caseNull.expressions().size());
                    LiteralExpression nullExpr = assertInstanceOf(LiteralExpression.class, caseNull.expressions().getFirst());
                    assertEquals(TokenType.KW_NULL, nullExpr.token().type());
                    assertTrue(caseNull.isArrow());
                    testIdentifierStatementCallExpression(caseNull.statements().getFirst(), "handleNull");
                }

                @Test
                @DisplayName("Parse switch with combined case null and regular values")
                void parseSwitchCombinedNullAndValues() throws Exception {
                    Statement stmt = parseStmt("switch (val) { case null, 1, 2 -> handleSpecial(); default -> doDefault(); }");
                    SwitchStatement switchStmt = assertInstanceOf(SwitchStatement.class, stmt);

                    SwitchCase caseSpecial = switchStmt.cases().getFirst();
                    assertEquals(3, caseSpecial.expressions().size());
                    LiteralExpression nullExpr = assertInstanceOf(LiteralExpression.class, caseSpecial.expressions().getFirst());
                    assertEquals(TokenType.KW_NULL, nullExpr.token().type());
                    assertNotNull(caseSpecial.expressions().get(1), "Second expression should be non-null");
                    assertNotNull(caseSpecial.expressions().get(2), "Third expression should be non-null");
                }
            }

            @Nested
            class SwapStatements {

                static void testSwap(Expression expr, boolean hasBlock) {
                    SwapExpression swap = assertInstanceOf(SwapExpression.class, expr);

                    IdentifierExpression executor = assertInstanceOf(IdentifierExpression.class, swap.executor());
                    assertEquals("executor", executor.token().lexeme());

                    ExpressionStatement stmt;
                    if (hasBlock) {
                        BlockStatement body = assertInstanceOf(BlockStatement.class, swap.body());
                        assertEquals(1, body.statements().size());
                        stmt = assertInstanceOf(ExpressionStatement.class, body.statements().getFirst());
                    } else {
                        stmt = assertInstanceOf(ExpressionStatement.class, swap.body());
                    }

                    CallExpression call = assertInstanceOf(CallExpression.class, stmt.expression());
                    IdentifierExpression functionName = assertInstanceOf(IdentifierExpression.class, call.callee());
                    assertEquals("doSomething", functionName.token().lexeme());
                }

                @Test
                @DisplayName("Swap statement with block")
                void swapStatementWithBlock() throws Exception {
                    Statement stmt = parseStmt("swap (executor) { doSomething(); }");
                    ExpressionStatement expr = assertInstanceOf(ExpressionStatement.class, stmt);
                    testSwap(expr.expression(), true);
                }

                @Test
                @DisplayName("Swap statement without block")
                void swapStatementWithoutBlock() throws Exception {
                    Statement stmt = parseStmt("swap (executor) doSomething();");
                    ExpressionStatement expr = assertInstanceOf(ExpressionStatement.class, stmt);
                    testSwap(expr.expression(), false);
                }

            }

            @Nested
            class AsmStatements {

                @Test
                @DisplayName("Full assembly with simple strings and 'with' block with inputs and output register")
                void testAsmExpressionFull() throws Exception {
                    Expression expr = parseExpr("asm { \"mov rax, {val}\", \"inc rax\" } with { val => x, -> rax }");

                    AsmExpression asm = assertInstanceOf(AsmExpression.class, expr);
                    assertEquals(2, asm.instructionBlocks().size());
                    assertEquals(1, asm.bindings().size());
                    assertNotNull(asm.outputRegister());
                    assertEquals("rax", asm.outputRegister().lexeme());
                    assertFalse(asm.isVolatile());
                }

                @Test
                @DisplayName("Assembly with simple string instruction and without 'with' block")
                void testAsmExpressionMinimal() throws Exception {
                    Expression expr = parseExpr("asm { \"nop\" }");

                    AsmExpression asm = assertInstanceOf(AsmExpression.class, expr);
                    assertEquals(1, asm.instructionBlocks().size());

                    LiteralExpression instruction = assertInstanceOf(LiteralExpression.class, asm.instructionBlocks().getFirst());
                    assertEquals("\"nop\"", instruction.token().lexeme());

                    assertTrue(asm.bindings().isEmpty());
                    assertNull(asm.outputRegister());
                    assertFalse(asm.isVolatile());
                }

                @Test
                @DisplayName("Assembly with single string constant and 'with' block with input only")
                void testAsmExpressionWithConstants() throws Exception {
                    Expression expr = parseExpr("asm { SYS_CALL_CONST } with { fd => fileDescriptor }");

                    AsmExpression asm = assertInstanceOf(AsmExpression.class, expr);
                    assertEquals(1, asm.instructionBlocks().size());
                    assertInstanceOf(IdentifierExpression.class, asm.instructionBlocks().getFirst());
                    assertEquals(1, asm.bindings().size());
                    assertFalse(asm.isVolatile());
                }

                @Test
                @DisplayName("Assembly with string blocks and no 'with' block")
                void testAsmWithStringBlocks() throws Exception {
                    Expression expr = parseExpr("asm { \"\"\"mov rax, {val}\ninc rax\"\"\", \"mov eax {val2}\", \"\"\"int\nsyscall\"\"\" }");

                    AsmExpression asm = assertInstanceOf(AsmExpression.class, expr);
                    assertEquals(3, asm.instructionBlocks().size());
                    assertFalse(asm.isVolatile());
                }

                @Test
                @DisplayName("Assembly volatile")
                void testAsmVolatile() throws Exception {
                    Expression expr = parseExpr("asm volatile { \"nop\" }");

                    AsmExpression asm = assertInstanceOf(AsmExpression.class, expr);
                    assertTrue(asm.isVolatile());
                }

            }

        }

        @Nested
        class ExpressionStatementTests {

            @Test
            @DisplayName("Parse simple expression statement")
            void parseSimpleExpressionStatement() throws Exception {
                Statement stmt = parseStmt("x = 42;");
                assertInstanceOf(ExpressionStatement.class, stmt);
                ExpressionStatement exprStmt = (ExpressionStatement) stmt;
                assertNotNull(exprStmt.expression());
            }

            @Test
            @DisplayName("Throw syntax exception when semicolon is missing")
            void parseMissingSemicolon() {
                assertThrows(SyntaxException.class, () -> parseStmt("x = 42"));
            }

        }

        @Nested
        class BlockStatementTests {

            @Test
            @DisplayName("Parse block statement with multiple statements")
            void parseBlockStatement() throws Exception {
                Statement stmt = parseStmt("{ int x = 10; x = x + 1; }");
                assertInstanceOf(BlockStatement.class, stmt);
                BlockStatement block = (BlockStatement) stmt;
                assertEquals(2, block.statements().size());

                assertInstanceOf(VariableDeclarationStatement.class, block.statements().get(0));
                assertInstanceOf(ExpressionStatement.class, block.statements().get(1));
            }

            @Test
            @DisplayName("Parse empty block statement")
            void parseEmptyBlockStatement() throws Exception {
                Statement stmt = parseStmt("{ }");
                assertInstanceOf(BlockStatement.class, stmt);
                BlockStatement block = (BlockStatement) stmt;
                assertTrue(block.statements().isEmpty());
            }

        }

        @Nested
        class VariableDeclarationStatementTests {

            @Test
            @DisplayName("Parse single variable declaration with and without initializer")
            void parseSingleVariableDeclaration() throws Exception {
                Statement stmt1 = parseStmt("int x;");
                VariableDeclarationStatement decl1 = assertInstanceOf(VariableDeclarationStatement.class, stmt1);
                assertEquals("int", decl1.type().simpleType().type().lexeme());
                assertEquals(1, decl1.declarators().size());
                assertEquals("x", decl1.declarators().getFirst().name().lexeme());
                assertNull(decl1.declarators().getFirst().initializer());

                Statement stmt2 = parseStmt("var y = 100;");
                VariableDeclarationStatement decl2 = assertInstanceOf(VariableDeclarationStatement.class, stmt2);
                assertEquals("var", decl2.type().simpleType().type().lexeme());
                assertEquals(1, decl2.declarators().size());
                assertEquals("y", decl2.declarators().getFirst().name().lexeme());
                assertNotNull(decl2.declarators().getFirst().initializer());
            }

            @Test
            @DisplayName("Parse multiple variable declarations in a single statement")
            void parseMultipleVariableDeclarations() throws Exception {
                Statement stmt = parseStmt("int x, y = 10, z;");
                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);
                assertEquals("int", decl.type().simpleType().type().lexeme());
                assertEquals(3, decl.declarators().size());

                assertEquals("x", decl.declarators().get(0).name().lexeme());
                assertNull(decl.declarators().get(0).initializer());

                assertEquals("y", decl.declarators().get(1).name().lexeme());
                assertNotNull(decl.declarators().get(1).initializer());

                assertEquals("z", decl.declarators().get(2).name().lexeme());
                assertNull(decl.declarators().get(2).initializer());
            }

            @Test
            @DisplayName("Throw syntax exception on malformed variable declaration")
            void parseInvalidVariableDeclaration() {
                assertThrows(SyntaxException.class, () -> parseStmt("int x = ;"));
                assertThrows(SyntaxException.class, () -> parseStmt("int x, ;"));
            }

            @Test
            @DisplayName("Parse variable declarations with pointers and arrays")
            void parsePointerAndArrayDeclarations() throws Exception {
                // Ponteiro simples
                Statement stmt1 = parseStmt("int* ptr;");
                VariableDeclarationStatement decl1 = assertInstanceOf(VariableDeclarationStatement.class, stmt1);
                assertInstanceOf(PointerType.class, decl1.type());

                // Ponteiro duplo (aninhado)
                Statement stmt2 = parseStmt("byte** buffer;");
                VariableDeclarationStatement decl2 = assertInstanceOf(VariableDeclarationStatement.class, stmt2);
                assertInstanceOf(PointerType.class, ((PointerType) decl2.type()).baseType());

                // Array unidimensional
                Statement stmt3 = parseStmt("int[] numbers;");
                VariableDeclarationStatement decl3 = assertInstanceOf(VariableDeclarationStatement.class, stmt3);
                assertInstanceOf(ArrayType.class, decl3.type());
            }

            @Test
            @DisplayName("Parse variable declarations with generic types")
            void parseGenericDeclarations() throws Exception {
                Statement stmt = parseStmt("List<int> items;");
                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);

                ParameterizedType pType = assertInstanceOf(ParameterizedType.class, decl.type());
                assertEquals(1, pType.parameterTypes().size());
                assertInstanceOf(SimpleType.class, pType.parameterTypes().getFirst());
            }

            @Test
            @DisplayName("Parse function type variable declarations with initializer")
            void parseFunctionTypeVariableDeclarations() throws Exception {
                Statement stmt = parseStmt("int(char, string) callback = myFunc;");
                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);

                FunctionType fType = assertInstanceOf(FunctionType.class, decl.type());
                assertEquals(2, fType.parameterTypes().size());

                assertEquals("callback", decl.declarators().getFirst().name().lexeme());
                assertNotNull(decl.declarators().getFirst().initializer());
            }

            @Test
            @DisplayName("Parse function type variable with void parameter list")
            void parseVoidFunctionVariable() throws Exception {
                Statement stmt = parseStmt("void() routine = job;");
                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);

                FunctionType fType = assertInstanceOf(FunctionType.class, decl.type());
                assertTrue(fType.parameterTypes().isEmpty());
            }

            @Test
            @DisplayName("Parse function prototype without body")
            void parseFunctionPrototype() throws Exception {
                Statement stmt = parseStmt("void systemCall(long id);");

                FunctionDeclarationStatement func = assertInstanceOf(FunctionDeclarationStatement.class, stmt);
                assertEquals("systemCall", func.name().lexeme());
                assertNull(func.body());
            }

            @Test
            @DisplayName("Parse constant variable declaration (const int x = 42)")
            void parseConstVariableDeclaration() throws Exception {
                Statement stmt = parseStmt("const int x = 42;");

                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);
                assertTrue(decl.modifiers().contains(TokenType.KW_CONST));
                assertEquals("int", decl.type().simpleType().type().lexeme());
                assertEquals(1, decl.declarators().size());
                assertEquals("x", decl.declarators().getFirst().name().lexeme());
                assertNotNull(decl.declarators().getFirst().initializer());
            }

            @Test
            @DisplayName("Parse multiple modifiers with pointer variable (extern static long* ptr)")
            void parseExternStaticPointerVariable() throws Exception {
                Statement stmt = parseStmt("extern static long* ptr;");

                VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, stmt);
                assertTrue(decl.modifiers().contains(TokenType.KW_EXTERN));
                assertTrue(decl.modifiers().contains(TokenType.KW_STATIC));

                assertInstanceOf(PointerType.class, decl.type());
                assertEquals("ptr", decl.declarators().getFirst().name().lexeme());
                assertNull(decl.declarators().getFirst().initializer());
            }

        }

        @Nested
        class FunctionDeclarations {

            @Test
            @DisplayName("Parse standard function declaration with parameters and body")
            void parseStandardFunction() throws Exception {
                Statement stmt = parseStmt("int sum(int a, int b) { return a + b; }");
                FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmt);

                assertEquals(TokenType.KW_INT, fn.returnType().simpleType().type().type());
                assertEquals("sum", fn.name().lexeme());
                assertEquals(2, fn.parameters().size());
                assertEquals(TokenType.KW_INT, fn.parameters().get(0).type().simpleType().type().type());
                assertEquals("a", fn.parameters().get(0).name().lexeme());
                assertEquals(TokenType.KW_INT, fn.parameters().get(1).type().simpleType().type().type());
                assertEquals("b", fn.parameters().get(1).name().lexeme());
                assertNotNull(fn.body(), "Function with body should not have a null body");
            }

            @Test
            @DisplayName("Parse function declaration with body and void parameter list")
            void parseVoidParamFunction() throws Exception {
                Statement stmt = parseStmt("void doSomething(void) { log(); }");
                FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmt);

                assertEquals(TokenType.KW_VOID, fn.returnType().simpleType().type().type());
                assertEquals("doSomething", fn.name().lexeme());
                assertTrue(fn.parameters().isEmpty(), "Parameters list should be empty for (void)");
                assertNotNull(fn.body());
            }

            @Test
            @DisplayName("Parse function declaration without body")
            void parseFunctionPrototype() throws Exception {
                Statement stmt = parseStmt("long compute(int value);");
                FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmt);

                assertEquals(TokenType.KW_LONG, fn.returnType().simpleType().type().type());
                assertEquals("compute", fn.name().lexeme());
                assertEquals(1, fn.parameters().size());
                assertEquals(TokenType.KW_INT, fn.parameters().getFirst().type().simpleType().type().type());
                assertEquals("value", fn.parameters().getFirst().name().lexeme());
                assertNull(fn.body(), "Function declaration should have a null body");
            }

            @Test
            @DisplayName("Parse function declaration with no parameters and no body")
            void parseFunctionVariableNoInit() throws Exception {
                Statement stmt = parseStmt("int foo();");
                FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmt);

                assertEquals(TokenType.KW_INT, fn.returnType().simpleType().type().type());
                assertEquals("foo", fn.name().lexeme());
                assertTrue(fn.parameters().isEmpty());
                assertNull(fn.body());
            }

            @Test
            @DisplayName("Parse function declarations using the new return-type function signature")
            void parseFunctionDeclarationsNewSyntax() throws Exception {
                Statement stmt = parseStmt("int(float) getProcessor(float factor) { return 0; }");

                FunctionDeclarationStatement func = assertInstanceOf(FunctionDeclarationStatement.class, stmt);
                assertInstanceOf(FunctionType.class, func.returnType());
                assertEquals("getProcessor", func.name().lexeme());
                assertEquals(1, func.parameters().size());
                assertEquals("factor", func.parameters().getFirst().name().lexeme());
                assertNotNull(func.body());
            }

            @Test
            @DisplayName("Parse function prototype with extern modifier")
            void parseExternFunctionPrototype() throws Exception {
                Statement stmt = parseStmt("extern void sys_write(long id, byte* buf);");

                FunctionDeclarationStatement func = assertInstanceOf(FunctionDeclarationStatement.class, stmt);
                assertTrue(func.modifiers().contains(TokenType.KW_EXTERN));
                assertEquals("sys_write", func.name().lexeme());
                assertEquals(2, func.parameters().size());
                assertNull(func.body());
            }

            @Test
            @DisplayName("Parse function declaration with const modifier and function return type")
            void parseConstFunctionDeclaration() throws Exception {
                Statement stmt = parseStmt("const int(float) getCalculator(float factor) { return 0; }");

                FunctionDeclarationStatement func = assertInstanceOf(FunctionDeclarationStatement.class, stmt);
                assertTrue(func.modifiers().contains(TokenType.KW_CONST));

                assertInstanceOf(FunctionType.class, func.returnType());
                assertEquals("getCalculator", func.name().lexeme());
                assertEquals(1, func.parameters().size());
                assertNotNull(func.body());
            }

        }

    }

    @Nested
    class Expressions {

        @Nested
        class PointerExpressionTests {

            @Test
            @DisplayName("Parse address-of operator (&x)")
            void testAddressOfExpression() throws Exception {
                Expression expr = parseExpr("&x");

                UnaryExpression unary = assertInstanceOf(UnaryExpression.class, expr);
                assertEquals("&", unary.operator().lexeme());

                IdentifierExpression operand = assertInstanceOf(IdentifierExpression.class, unary.operand());
                assertEquals("x", operand.token().lexeme());
            }

            @Test
            @DisplayName("Parse dereference operator (*ptr)")
            void testDereferenceExpression() throws Exception {
                Expression expr = parseExpr("*ptr");

                UnaryExpression unary = assertInstanceOf(UnaryExpression.class, expr);
                assertEquals("*", unary.operator().lexeme());

                IdentifierExpression operand = assertInstanceOf(IdentifierExpression.class, unary.operand());
                assertEquals("ptr", operand.token().lexeme());
            }

            @Test
            @DisplayName("Parse nested pointer operations (&*ptr)")
            void testNestedPointerExpression() throws Exception {
                Expression expr = parseExpr("&*ptr");

                UnaryExpression outer = assertInstanceOf(UnaryExpression.class, expr);
                assertEquals("&", outer.operator().lexeme());

                UnaryExpression inner = assertInstanceOf(UnaryExpression.class, outer.operand());
                assertEquals("*", inner.operator().lexeme());
            }

            @Test
            @DisplayName("Parse combined expression with bitwise AND and address-of (x & &y)")
            void testCombinedBitwiseAndAddressOf() throws Exception {
                Expression expr = parseExpr("x & &y");
                BinaryExpression bin = assertInstanceOf(BinaryExpression.class, expr);
                assertEquals("&", bin.operator().lexeme());

                UnaryExpression un = assertInstanceOf(UnaryExpression.class, bin.right());
                assertEquals("&", un.operator().lexeme());
                assertEquals("y", ((IdentifierExpression) un.operand()).token().lexeme());
            }

        }

        @Nested
        class SwapExpressionTests {

            @Test
            @DisplayName("Swap expression with block")
            void swapWithBlock() throws Exception {
                Expression expr = parseExpr("swap (executor) { doSomething(); }");
                Statements.ControlFlowStatementTests.SwapStatements.testSwap(expr, true);
            }

            @Test
            @DisplayName("Swap expression single line")
            void swapSingleLine() throws Exception {
                Expression expr = parseExpr("swap (executor) doSomething();");
                Statements.ControlFlowStatementTests.SwapStatements.testSwap(expr, false);
            }

        }

        @Nested
        class PipelineExpressionTests {

            @Test
            @DisplayName("Parse simple pipeline expression")
            void parseSimplePipeline() throws Exception {
                Expression expr = parseExpr("data |> process");
                assertInstanceOf(PipelineExpression.class, expr);
                PipelineExpression pipe = (PipelineExpression) expr;
                assertEquals("|>", pipe.operator().lexeme());

                assertInstanceOf(IdentifierExpression.class, pipe.left());
                assertEquals("data", ((IdentifierExpression) pipe.left()).token().lexeme());

                assertInstanceOf(IdentifierExpression.class, pipe.right());
            }

            @Test
            @DisplayName("Parse chained pipeline expressions with left associativity")
            void parseChainedPipeline() throws Exception {
                // Should parse as: (a |> b()) |> c()
                Expression expr = parseExpr("a |> b |> c");
                assertInstanceOf(PipelineExpression.class, expr);
                PipelineExpression outer = (PipelineExpression) expr;
                assertEquals("|>", outer.operator().lexeme());

                assertInstanceOf(PipelineExpression.class, outer.left());
                PipelineExpression inner = (PipelineExpression) outer.left();
                assertEquals("a", ((IdentifierExpression) inner.left()).token().lexeme());
            }

            @Test
            @DisplayName("Respect precedence between arithmetic and pipeline")
            void parsePipelinePrecedence() throws Exception {
                // Should parse as: (a + b) |> transform()
                Expression expr = parseExpr("a + b |> transform");
                assertInstanceOf(PipelineExpression.class, expr);
                PipelineExpression pipe = (PipelineExpression) expr;

                assertInstanceOf(BinaryExpression.class, pipe.left());
                assertEquals("+", ((BinaryExpression) pipe.left()).operator().lexeme());
            }

        }

        @Nested
        class NullHandlingExpressionTests {

            @Test
            @DisplayName("Parse null coalescing expression (??)")
            void parseNullCoalescing() throws Exception {
                Expression expr = parseExpr("x ?? defaultVal");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression bin = (BinaryExpression) expr;
                assertEquals("??", bin.operator().lexeme());
            }

            @Test
            @DisplayName("Parse null coalescing assignment expression (??=)")
            void parseNullCoalescingAssignment() throws Exception {
                Expression expr = parseExpr("config.port ??= 8080");
                assertInstanceOf(AssignmentExpression.class, expr);
                AssignmentExpression assign = (AssignmentExpression) expr;
                assertEquals("??=", assign.operator().lexeme());
            }

            @Test
            @DisplayName("Parse safe navigation member access (?.)")
            void parseSafeNavigation() throws Exception {
                Expression expr = parseExpr("user?.profile");
                assertInstanceOf(MemberAccessExpression.class, expr);
                MemberAccessExpression mem = (MemberAccessExpression) expr;
                assertTrue(mem.safe());
                assertEquals("profile", mem.identifier().lexeme());
            }

            @Test
            @DisplayName("Parse postfix null assertion (!), chained unwrap (!!), and prefix double logical NOT (!!flag)")
            void parseNullAssertion() throws Exception {
                Expression expr = parseExpr("value!");
                assertInstanceOf(NullAssertionExpression.class, expr);
                NullAssertionExpression assertion = (NullAssertionExpression) expr;
                assertEquals("!", assertion.operator().lexeme());

                assertInstanceOf(IdentifierExpression.class, assertion.expression());
                assertEquals("value", ((IdentifierExpression) assertion.expression()).token().lexeme());

                // Chained postfix unwrap on nested optionals (value!!) -> (value!)!
                Expression chained = parseExpr("value!!");
                assertInstanceOf(NullAssertionExpression.class, chained);
                NullAssertionExpression outer = (NullAssertionExpression) chained;
                assertEquals("!", outer.operator().lexeme());
                assertInstanceOf(NullAssertionExpression.class, outer.expression());

                // Double prefix logical NOT (!!flag) -> !(!flag)
                Expression dblNot = parseExpr("!!flag");
                assertInstanceOf(UnaryExpression.class, dblNot);
                UnaryExpression u1 = (UnaryExpression) dblNot;
                assertEquals("!", u1.operator().lexeme());
                assertInstanceOf(UnaryExpression.class, u1.operand());
                UnaryExpression u2 = (UnaryExpression) u1.operand();
                assertEquals("!", u2.operator().lexeme());
                assertInstanceOf(IdentifierExpression.class, u2.operand());
            }

        }

        @Nested
        class IndexExpressionTests {

            @Test
            @DisplayName("Parse simple array index expression")
            void parseSimpleIndex() throws Exception {
                Expression expr = parseExpr("arr[0]");
                assertInstanceOf(IndexExpression.class, expr);
                IndexExpression indexExpr = (IndexExpression) expr;

                assertInstanceOf(IdentifierExpression.class, indexExpr.target());
                assertEquals("arr", ((IdentifierExpression) indexExpr.target()).token().lexeme());

                assertInstanceOf(LiteralExpression.class, indexExpr.index());
                assertEquals("0", ((LiteralExpression) indexExpr.index()).token().lexeme());
            }

            @Test
            @DisplayName("Parse chained and nested index expressions")
            void parseChainedIndex() throws Exception {
                Expression expr = parseExpr("matrix[i][j + 1]");
                assertInstanceOf(IndexExpression.class, expr);
                IndexExpression outer = (IndexExpression) expr;

                // Outer target should be matrix[i]
                assertInstanceOf(IndexExpression.class, outer.target());

                // Outer index should be j + 1
                assertInstanceOf(BinaryExpression.class, outer.index());
                assertEquals("+", ((BinaryExpression) outer.index()).operator().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception when closing bracket is missing")
            void parseUnclosedIndex() {
                assertThrows(SyntaxException.class, () -> parseExpr("arr[0"));
            }

        }

        @Nested
        class AssignmentExpressionTests {

            @Test
            @DisplayName("Parse simple assignment expression")
            void parseSimpleAssignment() throws Exception {
                Expression expr = parseExpr("x = 42");
                assertInstanceOf(AssignmentExpression.class, expr);
                AssignmentExpression assign = (AssignmentExpression) expr;
                assertEquals("=", assign.operator().lexeme());

                assertInstanceOf(IdentifierExpression.class, assign.target());
                assertEquals("x", ((IdentifierExpression) assign.target()).token().lexeme());

                assertInstanceOf(LiteralExpression.class, assign.value());
                assertEquals("42", ((LiteralExpression) assign.value()).token().lexeme());
            }

            @Test
            @DisplayName("Parse compound assignment expressions (+=, *=, etc.)")
            void parseCompoundAssignments() throws Exception {
                Expression expr1 = parseExpr("count += 5");
                assertInstanceOf(AssignmentExpression.class, expr1);
                assertEquals("+=", ((AssignmentExpression) expr1).operator().lexeme());

                Expression expr2 = parseExpr("flags <<= 2");
                assertInstanceOf(AssignmentExpression.class, expr2);
                assertEquals("<<=", ((AssignmentExpression) expr2).operator().lexeme());
            }

            @Test
            @DisplayName("Parse right-associative chained assignments")
            void parseChainedAssignment() throws Exception {
                // Should parse as: a = (b = 10)
                Expression expr = parseExpr("a = b = 10");
                assertInstanceOf(AssignmentExpression.class, expr);
                AssignmentExpression outer = (AssignmentExpression) expr;
                assertEquals("=", outer.operator().lexeme());
                assertEquals("a", ((IdentifierExpression) outer.target()).token().lexeme());

                assertInstanceOf(AssignmentExpression.class, outer.value());
                AssignmentExpression inner = (AssignmentExpression) outer.value();
                assertEquals("=", inner.operator().lexeme());
                assertEquals("b", ((IdentifierExpression) inner.target()).token().lexeme());
                assertEquals("10", ((LiteralExpression) inner.value()).token().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception when assignment misses value")
            void parseAssignmentMissingValue() {
                assertThrows(SyntaxException.class, () -> parseExpr("x ="));
            }

        }

        @Nested
        class TernaryExpressionTests {

            @Test
            @DisplayName("Parse simple ternary conditional expression")
            void parseSimpleTernary() throws Exception {
                Expression expr = parseExpr("isActive ? 1 : 0");
                assertInstanceOf(TernaryExpression.class, expr);
                TernaryExpression ternary = (TernaryExpression) expr;

                assertInstanceOf(IdentifierExpression.class, ternary.condition());
                assertEquals("isActive", ((IdentifierExpression) ternary.condition()).token().lexeme());

                assertInstanceOf(LiteralExpression.class, ternary.thenBranch());
                assertEquals("1", ((LiteralExpression) ternary.thenBranch()).token().lexeme());

                assertInstanceOf(LiteralExpression.class, ternary.elseBranch());
                assertEquals("0", ((LiteralExpression) ternary.elseBranch()).token().lexeme());
            }

            @Test
            @DisplayName("Parse nested ternary expressions")
            void parseNestedTernary() throws Exception {
                Expression expr = parseExpr("a ? b : c ? d : e");
                assertInstanceOf(TernaryExpression.class, expr);
                TernaryExpression outer = (TernaryExpression) expr;

                assertEquals("a", ((IdentifierExpression) outer.condition()).token().lexeme());
                assertEquals("b", ((IdentifierExpression) outer.thenBranch()).token().lexeme());

                // Else branch should be another ternary: c ? d : e
                assertInstanceOf(TernaryExpression.class, outer.elseBranch());
                TernaryExpression inner = (TernaryExpression) outer.elseBranch();
                assertEquals("c", ((IdentifierExpression) inner.condition()).token().lexeme());
                assertEquals("d", ((IdentifierExpression) inner.thenBranch()).token().lexeme());
                assertEquals("e", ((IdentifierExpression) inner.elseBranch()).token().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception when colon is missing in ternary expression")
            void parseTernaryMissingColon() {
                assertThrows(SyntaxException.class, () -> parseExpr("true ? 1 0"));
            }

        }

        @Nested
        class PostfixExpressionTests {

            @Test
            @DisplayName("Parse simple member access expression")
            void parseMemberAccess() throws Exception {
                Expression expr = parseExpr("person.name");
                assertInstanceOf(MemberAccessExpression.class, expr);
                MemberAccessExpression mem = (MemberAccessExpression) expr;
                assertEquals("name", mem.identifier().lexeme());

                assertInstanceOf(IdentifierExpression.class, mem.object());
                assertEquals("person", ((IdentifierExpression) mem.object()).token().lexeme());
            }

            @Test
            @DisplayName("Parse function call with no arguments")
            void parseCallZeroArgs() throws Exception {
                Expression expr = parseExpr("compute()");
                assertInstanceOf(CallExpression.class, expr);
                CallExpression call = (CallExpression) expr;
                assertTrue(call.arguments().isEmpty());

                assertInstanceOf(IdentifierExpression.class, call.callee());
                assertEquals("compute", ((IdentifierExpression) call.callee()).token().lexeme());
            }

            @Test
            @DisplayName("Parse function call with multiple arguments")
            void parseCallMultipleArgs() throws Exception {
                Expression expr = parseExpr("add(10, 20 + 5)");
                assertInstanceOf(CallExpression.class, expr);
                CallExpression call = (CallExpression) expr;
                assertEquals(2, call.arguments().size());

                assertInstanceOf(LiteralExpression.class, call.arguments().get(0));
                assertInstanceOf(BinaryExpression.class, call.arguments().get(1));
            }

            @Test
            @DisplayName("Parse chained member access and method calls")
            void parseChainedPostfix() throws Exception {
                Expression expr = parseExpr("system.getModule().execute(42)");
                assertInstanceOf(CallExpression.class, expr);
                CallExpression call = (CallExpression) expr;
                assertEquals(1, call.arguments().size());

                // Callee should be MemberAccess: system.getModule().execute
                assertInstanceOf(MemberAccessExpression.class, call.callee());
                MemberAccessExpression mem = (MemberAccessExpression) call.callee();
                assertEquals("execute", mem.identifier().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception on invalid member access or unclosed call")
            void parseInvalidPostfix() {
                assertThrows(SyntaxException.class, () -> parseExpr("obj."));
                assertThrows(SyntaxException.class, () -> parseExpr("fn(1, 2"));
            }

        }

        @Nested
        class GroupingExpressionTests {

            @Test
            @DisplayName("Parse parenthesized expression overriding precedence")
            void parseParenthesizedPrecedence() throws Exception {
                // Should parse as: (2 + 3) * 4
                // Root operator should be '*' because parentheses override '+'
                Expression expr = parseExpr("(2 + 3) * 4");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression root = (BinaryExpression) expr;
                assertEquals("*", root.operator().lexeme());

                // Left child should be the addition binary expression
                assertInstanceOf(BinaryExpression.class, root.left());
                BinaryExpression leftChild = (BinaryExpression) root.left();
                assertEquals("+", leftChild.operator().lexeme());
                assertEquals("2", ((LiteralExpression) leftChild.left()).token().lexeme());
                assertEquals("3", ((LiteralExpression) leftChild.right()).token().lexeme());

                // Right child should be 4
                assertEquals("4", ((LiteralExpression) root.right()).token().lexeme());
            }

            @Test
            @DisplayName("Parse nested parentheses")
            void parseNestedParentheses() throws Exception {
                Expression expr = parseExpr("((42))");
                assertInstanceOf(LiteralExpression.class, expr);
                assertEquals("42", ((LiteralExpression) expr).token().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception when closing parenthesis is missing")
            void parseUnclosedParenthesis() {
                assertThrows(SyntaxException.class, () -> parseExpr("(2 + 3"));
            }

        }

        @Nested
        class BinaryExpressionTests {

            @Test
            @DisplayName("Parse simple additive binary expression")
            void parseSimpleAddition() throws Exception {
                Expression expr = parseExpr("10 + 20");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression bin = (BinaryExpression) expr;
                assertEquals("+", bin.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, bin.left());
                assertEquals("10", ((LiteralExpression) bin.left()).token().lexeme());

                assertInstanceOf(LiteralExpression.class, bin.right());
                assertEquals("20", ((LiteralExpression) bin.right()).token().lexeme());
            }

            @Test
            @DisplayName("Respect operator precedence between multiplication and addition")
            void parseOperatorPrecedence() throws Exception {
                // Should parse as: 2 + (3 * 4)
                Expression expr = parseExpr("2 + 3 * 4");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression root = (BinaryExpression) expr;
                assertEquals("+", root.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, root.left());
                assertEquals("2", ((LiteralExpression) root.left()).token().lexeme());

                assertInstanceOf(BinaryExpression.class, root.right());
                BinaryExpression rightChild = (BinaryExpression) root.right();
                assertEquals("*", rightChild.operator().lexeme());
                assertEquals("3", ((LiteralExpression) rightChild.left()).token().lexeme());
                assertEquals("4", ((LiteralExpression) rightChild.right()).token().lexeme());
            }

            @Test
            @DisplayName("Parse chained operations with left associativity")
            void parseLeftAssociativity() throws Exception {
                // Should parse as: (10 - 3) - 2
                Expression expr = parseExpr("10 - 3 - 2");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression root = (BinaryExpression) expr;
                assertEquals("-", root.operator().lexeme());

                assertInstanceOf(BinaryExpression.class, root.left());
                BinaryExpression leftChild = (BinaryExpression) root.left();
                assertEquals("-", leftChild.operator().lexeme());
                assertEquals("10", ((LiteralExpression) leftChild.left()).token().lexeme());
                assertEquals("3", ((LiteralExpression) leftChild.right()).token().lexeme());

                assertEquals("2", ((LiteralExpression) root.right()).token().lexeme());
            }

            @Test
            @DisplayName("Parse logical operators with correct precedence (AND binds tighter than OR)")
            void parseLogicalPrecedence() throws Exception {
                // Should parse as: a || (b && c)
                Expression expr = parseExpr("true || false && true");
                assertInstanceOf(BinaryExpression.class, expr);
                BinaryExpression root = (BinaryExpression) expr;
                assertEquals("||", root.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, root.left());
                assertEquals("true", ((LiteralExpression) root.left()).token().lexeme());

                assertInstanceOf(BinaryExpression.class, root.right());
                BinaryExpression rightChild = (BinaryExpression) root.right();
                assertEquals("&&", rightChild.operator().lexeme());
                assertEquals("false", ((LiteralExpression) rightChild.left()).token().lexeme());
                assertEquals("true", ((LiteralExpression) rightChild.right()).token().lexeme());
            }

            @Test
            @DisplayName("Parse equality and relational operators")
            void parseEqualityAndRelational() throws Exception {
                Expression exprEquality = parseExpr("x == 10");
                assertInstanceOf(BinaryExpression.class, exprEquality);
                assertEquals("==", ((BinaryExpression) exprEquality).operator().lexeme());

                Expression exprRelational = parseExpr("a < b");
                assertInstanceOf(BinaryExpression.class, exprRelational);
                assertEquals("<", ((BinaryExpression) exprRelational).operator().lexeme());
            }

            @Test
            @DisplayName("Parse custom type-check operators (is, has)")
            void parseTypeCheckOperators() throws Exception {
                Expression exprIs = parseExpr("obj is Type");
                assertInstanceOf(TypeCheckExpression.class, exprIs);
                assertEquals("is", ((TypeCheckExpression) exprIs).operator().lexeme());

                Expression exprHas = parseExpr("obj has field");
                assertInstanceOf(HasCheckExpression.class, exprHas);
                assertEquals("has", ((HasCheckExpression) exprHas).operator().lexeme());
            }

            @Test
            @DisplayName("Parse bitwise and shift operators")
            void parseBitwiseAndShifts() throws Exception {
                Expression exprShift = parseExpr("1 << 2");
                assertInstanceOf(BinaryExpression.class, exprShift);
                assertEquals("<<", ((BinaryExpression) exprShift).operator().lexeme());

                Expression exprBitwise = parseExpr("a & b | c");
                // Bitwise AND (&) has higher precedence than Bitwise OR (|)
                // Should parse as: (a & b) | c
                assertInstanceOf(BinaryExpression.class, exprBitwise);
                BinaryExpression root = (BinaryExpression) exprBitwise;
                assertEquals("|", root.operator().lexeme());
                assertEquals("&", ((BinaryExpression) root.left()).operator().lexeme());
            }

            @Test
            @DisplayName("Throw syntax exception when binary expression misses right-hand operand")
            void parseBinaryMissingRightOperand() {
                assertThrows(SyntaxException.class, () -> parseExpr("10 +"));
                assertThrows(SyntaxException.class, () -> parseExpr("5 * "));
                assertThrows(SyntaxException.class, () -> parseExpr("true &&"));
            }

        }

        @Nested
        class UnaryExpressionTests {

            @Test
            @DisplayName("Parse negative integer unary expression")
            void parseNegativeInteger() throws Exception {
                Expression expr = parseExpr("-42");
                assertInstanceOf(UnaryExpression.class, expr);
                UnaryExpression unary = (UnaryExpression) expr;
                assertEquals("-", unary.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, unary.operand());
                assertEquals("42", ((LiteralExpression) unary.operand()).token().lexeme());
            }

            @Test
            @DisplayName("Parse logical negation unary expression")
            void parseLogicalNot() throws Exception {
                Expression expr = parseExpr("!true");
                assertInstanceOf(UnaryExpression.class, expr);
                UnaryExpression unary = (UnaryExpression) expr;
                assertEquals("!", unary.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, unary.operand());
                assertEquals("true", ((LiteralExpression) unary.operand()).token().lexeme());
            }

            @Test
            @DisplayName("Parse bitwise not and positive unary expressions")
            void parseBitwiseNotAndPositive() throws Exception {
                Expression expr1 = parseExpr("~10");
                assertInstanceOf(UnaryExpression.class, expr1);
                assertEquals("~", ((UnaryExpression) expr1).operator().lexeme());

                Expression expr2 = parseExpr("+5");
                assertInstanceOf(UnaryExpression.class, expr2);
                assertEquals("+", ((UnaryExpression) expr2).operator().lexeme());
            }

            @Test
            @DisplayName("Parse nested/chained unary expressions")
            void parseNestedUnary() throws Exception {
                Expression expr = parseExpr("--!42");
                assertInstanceOf(UnaryExpression.class, expr);

                UnaryExpression first = (UnaryExpression) expr;
                assertEquals("--", first.operator().lexeme());

                UnaryExpression second = (UnaryExpression) first.operand();
                assertEquals("!", second.operator().lexeme());

                assertInstanceOf(LiteralExpression.class, second.operand());
            }

            @Test
            @DisplayName("Throw syntax exception when unary operator is missing an operand")
            void parseUnaryMissingOperand() {
                assertThrows(SyntaxException.class, () -> parseExpr("-"));
                assertThrows(SyntaxException.class, () -> parseExpr("!+"));
            }

        }

        @Nested
        class LiteralExpressions {

            void testLiteral(String literal) throws Exception {
                Expression expr = parseExpr(literal);
                assertInstanceOf(LiteralExpression.class, expr);
                LiteralExpression lit = (LiteralExpression) expr;
                assertEquals(literal, lit.token().lexeme());
            }

            @Test
            @DisplayName("Parse integer literal expression")
            void parseIntegerLiteral() throws Exception {
                testLiteral("123");
            }

            @Test
            @DisplayName("Parse float literal expression")
            void parseFloatLiteral() throws Exception {
                testLiteral("123.456");
            }

            @Test
            @DisplayName("Parse boolean literal expression")
            void parseBooleanLiteral() throws Exception {
                testLiteral("true");
            }

            @Test
            @DisplayName("Parse char literal expression")
            void parseCharLiteral() throws Exception {
                testLiteral("'a'");
            }

            @Test
            @DisplayName("Parse string literal expression")
            void parseStringLiteral() throws Exception {
                testLiteral("\"hello\"");
            }

        }

    }

    @Nested
    class NewSyntaxTests {

        @Test
        @DisplayName("Parse managed reference types (T^), nested generics (>>), and function type suffixes")
        void parseNewTypeForms() throws Exception {
            VariableDeclarationStatement arcRef = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("User^ u;"));
            assertInstanceOf(ManagedReferenceType.class, arcRef.type());

            VariableDeclarationStatement heapArr = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("int[]^ heapArr;"));
            ManagedReferenceType heapRef = assertInstanceOf(ManagedReferenceType.class, heapArr.type());
            assertInstanceOf(ArrayType.class, heapRef.baseType());

            VariableDeclarationStatement refSlice = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("User^[] users;"));
            ArrayType sliceType = assertInstanceOf(ArrayType.class, refSlice.type());
            assertInstanceOf(ManagedReferenceType.class, sliceType.baseType());

            VariableDeclarationStatement nestedGeneric = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("List<List<int>> matrix;"));
            ParameterizedType outer = assertInstanceOf(ParameterizedType.class, nestedGeneric.type());
            assertInstanceOf(ParameterizedType.class, outer.parameterTypes().getFirst());

            VariableDeclarationStatement fnArray = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("int(int, int)[] callbacks;"));
            assertInstanceOf(FunctionType.class, assertInstanceOf(ArrayType.class, fnArray.type()).baseType());

            VariableDeclarationStatement fnPtr = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("int(int, int)* fnPtr;"));
            assertInstanceOf(FunctionType.class, assertInstanceOf(PointerType.class, fnPtr.type()).baseType());
        }

        @Test
        @DisplayName("Reject dangling '>' in generic type positions")
        void rejectDanglingGenericClosingAngle() {
            assertThrows(SyntaxException.class, () -> parseExpr("sizeof(List<int>>)"));
            assertThrows(SyntaxException.class, () -> parseExpr("new List<int>>()"));
        }

        @Test
        @DisplayName("Parse variadic parameters and reject non-trailing variadics")
        void parseVariadicParameters() throws Exception {
            FunctionDeclarationStatement printf = assertInstanceOf(
                    FunctionDeclarationStatement.class,
                    parseStmt("extern int printf(byte* fmt, object... args);"));
            assertTrue(printf.modifiers().contains(TokenType.KW_EXTERN));
            assertEquals(2, printf.parameters().size());

            Parameter fmt = printf.parameters().get(0);
            Parameter args = printf.parameters().get(1);
            assertFalse(fmt.variadic());
            assertTrue(args.variadic());
            assertEquals("args", args.name().lexeme());

            assertThrows(SyntaxException.class, () -> parseStmt("void bad(int... a, int b) { }"));
        }

        @Test
        @DisplayName("Parse visibility modifiers and optional semicolon for block initializers")
        void parseVisibilityAndBlockInitializer() throws Exception {
            FunctionDeclarationStatement pubFn = assertInstanceOf(
                    FunctionDeclarationStatement.class, parseStmt("public void print(byte[] msg) { }"));
            assertTrue(pubFn.modifiers().contains(TokenType.KW_PUBLIC));

            VariableDeclarationStatement blockInit = assertInstanceOf(
                    VariableDeclarationStatement.class, parseStmt("int z = { yield 42; }"));
            assertInstanceOf(BlockExpression.class, blockInit.declarators().getFirst().initializer());

            // Inside for-loop header, ';' remains mandatory even with a block initializer
            assertThrows(SyntaxException.class,
                    () -> parseStmt("for (int x = { yield 0; } x < 10; x++) doSomething();"));
        }

        @Test
        @DisplayName("Parse 'new' object and array expressions")
        void parseNewExpressions() throws Exception {
            NewObjectExpression obj = assertInstanceOf(
                    NewObjectExpression.class, parseExpr("new User(\"Ana\")"));
            assertEquals("User", obj.targetType().simpleType().type().lexeme());
            assertEquals(1, obj.arguments().size());

            NewArrayExpression arr = assertInstanceOf(
                    NewArrayExpression.class, parseExpr("new int[10]"));
            assertEquals("int", arr.elementType().simpleType().type().lexeme());
            assertEquals("10", assertInstanceOf(LiteralExpression.class, arr.size()).token().lexeme());

            NewArrayExpression nestedArr = assertInstanceOf(
                    NewArrayExpression.class, parseExpr("new MyType[][5]"));
            assertInstanceOf(ArrayType.class, nestedArr.elementType());

            NewArrayExpression refArr = assertInstanceOf(
                    NewArrayExpression.class, parseExpr("new MyType^[5]"));
            assertInstanceOf(ManagedReferenceType.class, refArr.elementType());
        }

        @Test
        @DisplayName("Parse stack array allocations and defer simple identifier [size] to semantic analysis")
        void parseStackArrayAllocations() throws Exception {
            assertInstanceOf(StackArrayAllocationExpression.class, parseExpr("int[10]"));
            assertInstanceOf(StackArrayAllocationExpression.class, parseExpr("int*[10]"));
            assertInstanceOf(StackArrayAllocationExpression.class, parseExpr("MyType[][5]"));
            assertInstanceOf(StackArrayAllocationExpression.class, parseExpr("MyType^[5]"));
            assertInstanceOf(StackArrayAllocationExpression.class, parseExpr("List<int>[5]"));

            // Ambiguous identifier stays IndexExpression until Semantic Analysis
            assertInstanceOf(IndexExpression.class, parseExpr("MyType[5]"));
        }

        @Test
        @DisplayName("Parse slice expressions with explicit and omitted bounds")
        void parseSliceExpressions() throws Exception {
            SliceExpression slice = assertInstanceOf(SliceExpression.class, parseExpr("raw[0..2]"));
            assertEquals("raw", assertInstanceOf(IdentifierExpression.class, slice.target()).token().lexeme());
            assertEquals("0", assertInstanceOf(LiteralExpression.class, slice.start()).token().lexeme());
            assertEquals("..", slice.operator().lexeme());
            assertEquals("2", assertInstanceOf(LiteralExpression.class, slice.end()).token().lexeme());

            SliceExpression chained = assertInstanceOf(SliceExpression.class, parseExpr("matrix[0][1..3]"));
            assertInstanceOf(IndexExpression.class, chained.target());

            SliceExpression openEnd = assertInstanceOf(SliceExpression.class, parseExpr("arr[0..]"));
            assertEquals("0", assertInstanceOf(LiteralExpression.class, openEnd.start()).token().lexeme());
            assertNull(openEnd.end());

            SliceExpression openStart = assertInstanceOf(SliceExpression.class, parseExpr("arr[..5]"));
            assertNull(openStart.start());
            assertEquals("5", assertInstanceOf(LiteralExpression.class, openStart.end()).token().lexeme());

            SliceExpression full = assertInstanceOf(SliceExpression.class, parseExpr("arr[..]"));
            assertNull(full.start());
            assertNull(full.end());

            assertThrows(SyntaxException.class, () -> parseExpr("arr[0.."));
        }

        @Test
        @DisplayName("Parse casts without breaking binary expressions like (a) - b")
        void parseCastExpressions() throws Exception {
            CastExpression negCast = assertInstanceOf(CastExpression.class, parseExpr("(int) -1"));
            assertEquals("int", negCast.targetType().simpleType().type().lexeme());
            assertInstanceOf(UnaryExpression.class, negCast.expression());

            CastExpression sliceCast = assertInstanceOf(CastExpression.class, parseExpr("(int[]) slice"));
            assertInstanceOf(ArrayType.class, sliceCast.targetType());

            CastExpression idCast = assertInstanceOf(CastExpression.class, parseExpr("(MyType) x"));
            assertEquals("MyType", idCast.targetType().simpleType().type().lexeme());

            // Single identifier followed by binary '-', '*', '&' must remain BinaryExpression
            assertInstanceOf(BinaryExpression.class, parseExpr("(a) - b"));
            assertInstanceOf(BinaryExpression.class, parseExpr("(a) * b"));
            assertInstanceOf(BinaryExpression.class, parseExpr("(a) & b"));
        }

        @Test
        @DisplayName("Parse sizeof and null literal expressions")
        void parseSizeofAndNull() throws Exception {
            CallExpression call = assertInstanceOf(CallExpression.class, parseExpr("malloc(2 * sizeof(long))"));
            BinaryExpression mul = assertInstanceOf(BinaryExpression.class, call.arguments().getFirst());
            SizeofExpression sizeofExpr = assertInstanceOf(SizeofExpression.class, mul.right());
            assertEquals("long", sizeofExpr.targetType().simpleType().type().lexeme());

            LiteralExpression nullLit = assertInstanceOf(LiteralExpression.class, parseExpr("null"));
            assertEquals(TokenType.KW_NULL, nullLit.token().type());
        }

        @Test
        @DisplayName("Disambiguate binary '*'/'^' expressions from pointer/ARC declarations")
        void disambiguateBinaryFromDeclarations() throws Exception {
            assertInstanceOf(ExpressionStatement.class, parseStmt("a * b + c;"));
            assertInstanceOf(ExpressionStatement.class, parseStmt("a ^ b == 0;"));
            assertInstanceOf(ExpressionStatement.class, parseStmt("a ^ foo(1, 2);"));
        }

        @Test
        @DisplayName("Ensure pipeline operator binds looser than logical OR")
        void parsePipelineLooserThanOr() throws Exception {
            PipelineExpression pipe = assertInstanceOf(PipelineExpression.class, parseExpr("a || b |> transform"));
            BinaryExpression orExpr = assertInstanceOf(BinaryExpression.class, pipe.left());
            assertEquals("||", orExpr.operator().lexeme());
        }

    }

}
