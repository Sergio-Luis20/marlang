package com.mar.compiler.lsp;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.type.TargetLayout;
import com.mar.compiler.semantic.type.TargetPlatform;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for:
 * <ul>
 *   <li>Cross-target {@link TargetPlatform} IR emission (Windows vs Linux vs macOS independent of host OS);</li>
 *   <li>Shared {@link LspTransport} over both {@link StdioLspTransport} and interruptible {@link NioSocketLspTransport};</li>
 *   <li>LSP v1 features: diagnostics (syntax + semantic error/warning), hover, cross-module &amp; multifile
 *       go-to-definition, documentSymbol, and completion (member access, import paths, scope + keywords).</li>
 * </ul>
 */
class TargetPlatformAndLspTest {

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static Path writeMar(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    @Test
    @DisplayName("TargetPlatform: swap, synchronized, exceptions and COMDAT follow target triple instead of host os.name")
    void targetPlatformDrivesIrEmission() throws Exception {
        String source = """
                class InlineExec implements Executor {
                    public void execute(Runnable task) {
                        task.run();
                    }
                }
                int main() {
                    InlineExec exec = new InlineExec();
                    int x = 0;
                    synchronized (exec) {
                        x = swap (exec) {
                            yield 42;
                        };
                    }
                    try {
                        if (x == 0) throw new Exception("boom");
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    return x;
                }
                """;

        // 1. Windows target IR
        List<Statement> winAst = parse(source);
        SemanticModel winModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.WINDOWS_X86_64))
                .analyze(winAst);
        assertFalse(winModel.hasErrors());
        String winIr = new LlvmCodeGenerator(winModel).generate(winAst);
        assertTrue(winIr.contains("@CreateEventA"), "Windows target must emit CreateEventA for swap");
        assertTrue(winIr.contains("@SwitchToThread"), "Windows target must emit SwitchToThread for monitors");
        assertTrue(winIr.contains("@_write"), "Windows target must emit _write for stderr");
        assertTrue(winIr.contains("declare i32 @_setjmp(ptr, ptr)"), "Windows target must emit 2-arg _setjmp");
        assertTrue(winIr.contains("comdat any"), "Windows COFF target should emit comdat");

        // 2. Linux target IR
        List<Statement> linuxAst = parse(source);
        SemanticModel linuxModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.LINUX_X86_64))
                .analyze(linuxAst);
        assertFalse(linuxModel.hasErrors());
        String linuxIr = new LlvmCodeGenerator(linuxModel).generate(linuxAst);
        assertTrue(linuxIr.contains("@sched_yield"), "Linux target must emit sched_yield");
        assertFalse(linuxIr.contains("@CreateEventA"), "Linux target must not emit Win32 CreateEventA");
        assertTrue(linuxIr.contains("declare i64 @write(i32, ptr, i64)"), "Linux target must emit POSIX write");
        assertTrue(linuxIr.contains("declare i32 @_setjmp(ptr) returns_twice"), "Linux target must emit 1-arg _setjmp");
        assertTrue(linuxIr.contains("comdat any"), "Linux ELF target should emit comdat");

        // 3. macOS target IR (Mach-O: no COMDAT, POSIX APIs)
        List<Statement> macAst = parse(source);
        SemanticModel macModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.MACOS_AARCH64))
                .analyze(macAst);
        assertFalse(macModel.hasErrors());
        String macIr = new LlvmCodeGenerator(macModel).generate(macAst);
        assertFalse(macIr.contains("comdat any"), "macOS Mach-O target must not emit comdat");
        assertTrue(macIr.contains("@sched_yield"), "macOS target must emit POSIX sched_yield");
    }

    @Test
    @DisplayName("LSP (stdio): diagnostics, hover, cross-module & multifile definition, documentSymbol, completion")
    void lspStdioSessionEndToEnd(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");

        Path mathFile = writeMar(src, "util/math.mar", """
                public class Calculator {
                    public int factor;
                    public Calculator(int factor) {
                        this.factor = factor;
                    }
                    public int scale(int v) {
                        return v * this.factor;
                    }
                }
                public int triple(int x) {
                    return x * 3;
                }
                """);

        // Multifile module (pkg.mar + pkg/helper.mar)
        writeMar(src, "pkg.mar", """
                import child pkg.helper;
                public int rootApi() {
                    return helperSecret();
                }
                """);
        Path helperFile = writeMar(src, "pkg/helper.mar", """
                import parent pkg;
                private int helperSecret() {
                    return 42;
                }
                """);

        String appCode = """
                import util.math;
                import pkg;

                int main() {
                    Calculator calc = new Calculator(2);
                    int a = calc.scale(21);
                    int b = triple(a);
                    int c = rootApi();
                    return b + c;
                }
                """;
        Path appFile = writeMar(src, "app.mar", appCode);

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientFromServer = new PipedInputStream(serverOut, 65536);

        StdioLspTransport serverTransport = new StdioLspTransport(serverIn, serverOut, true);
        StdioLspTransport clientTransport = new StdioLspTransport(clientFromServer, clientToServer, true);

        MarWorkspaceService workspace = new MarWorkspaceService(new MarProjectCompiler(), src);
        MarLspServer server = new MarLspServer(serverTransport, workspace);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<Integer> serverFuture = pool.submit(server::run);
        try {
            // 1. initialize
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 1, "method", "initialize",
                    "params", JsonCodec.obj("rootUri", MarWorkspaceService.pathToUri(src))
            )));
            Map<String, Object> initResp = readResponseById(clientTransport, 1);
            assertNotNull(JsonCodec.asObject(initResp.get("result")));

            // 2. didOpen app.mar -> clean diagnostics (0 errors)
            String appUri = MarWorkspaceService.pathToUri(appFile);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didOpen",
                    "params", JsonCodec.obj("textDocument", JsonCodec.obj(
                            "uri", appUri, "languageId", "mar", "version", 1, "text", appCode
                    ))
            )));
            Map<String, Object> diagNotif = readDiagnosticsFor(clientTransport, appUri);
            List<Object> diags = JsonCodec.asArray(JsonCodec.asObject(diagNotif.get("params")).get("diagnostics"));
            assertTrue(diags.isEmpty(), "Expected no diagnostics for valid app.mar: " + diags);

            // 3. hover on 'calc.scale(21)' (line 5, col 18 = 'scale')
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 2, "method", "textDocument/hover",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", appUri),
                            "position", JsonCodec.obj("line", 5, "character", 18)
                    )
            )));
            Map<String, Object> hoverResp = readResponseById(clientTransport, 2);
            String hoverText = JsonCodec.asString(
                    JsonCodec.asObject(JsonCodec.asObject(hoverResp.get("result")).get("contents")).get("value")
            );
            assertNotNull(hoverText);
            assertTrue(hoverText.contains("scale") && hoverText.contains("int"), "Unexpected hover: " + hoverText);

            // 4. go-to-definition on 'triple' (line 6, col 14) -> jumps to util/math.mar
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 3, "method", "textDocument/definition",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", appUri),
                            "position", JsonCodec.obj("line", 6, "character", 14)
                    )
            )));
            Map<String, Object> defResp = readResponseById(clientTransport, 3);
            Map<String, Object> defRes = JsonCodec.asObject(defResp.get("result"));
            assertNotNull(defRes, "Expected definition location for triple");
            assertEquals(MarWorkspaceService.pathToUri(mathFile), JsonCodec.asString(defRes.get("uri")));

            // 5. documentSymbol on util/math.mar
            String mathUri = MarWorkspaceService.pathToUri(mathFile);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 4, "method", "textDocument/documentSymbol",
                    "params", JsonCodec.obj("textDocument", JsonCodec.obj("uri", mathUri))
            )));
            Map<String, Object> symResp = readResponseById(clientTransport, 4);
            List<Object> symbols = JsonCodec.asArray(symResp.get("result"));
            assertTrue(symbols.size() >= 2, "Expected Calculator + triple in documentSymbol: " + symbols);

            // 6. completion while typing incomplete member access 'calc.s' (uses cached valid SemanticModel!)
            String typingCode = appCode.replace("int a = calc.scale(21);", "int a = calc.s");
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didChange",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", appUri, "version", 2),
                            "contentChanges", List.of(JsonCodec.obj("text", typingCode))
                    )
            )));
            Map<String, Object> errNotif = readDiagnosticsFor(clientTransport, appUri);
            List<Object> errDiags = JsonCodec.asArray(JsonCodec.asObject(errNotif.get("params")).get("diagnostics"));
            assertFalse(errDiags.isEmpty(), "Incomplete code should publish a syntax diagnostic");

            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 5, "method", "textDocument/completion",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", appUri),
                            "position", JsonCodec.obj("line", 5, "character", 18)
                    )
            )));
            Map<String, Object> compResp = readResponseById(clientTransport, 5);
            List<Object> compItems = JsonCodec.asArray(JsonCodec.asObject(compResp.get("result")).get("items"));
            assertTrue(
                    compItems.stream().anyMatch(o -> "scale".equals(JsonCodec.asString(JsonCodec.asObject(o).get("label")))),
                    "Expected 'scale' in completion items for 'calc.s': " + compItems
            );

            // 7. Opening child part file pkg/helper.mar redirects cleanly to parent pkg.mar without E2112!
            String helperUri = MarWorkspaceService.pathToUri(helperFile);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didOpen",
                    "params", JsonCodec.obj("textDocument", JsonCodec.obj(
                            "uri", helperUri, "languageId", "mar", "version", 1,
                            "text", Files.readString(helperFile, StandardCharsets.UTF_8)
                    ))
            )));
            Map<String, Object> helperNotif = readDiagnosticsFor(clientTransport, helperUri);
            List<Object> helperDiags = JsonCodec.asArray(JsonCodec.asObject(helperNotif.get("params")).get("diagnostics"));
            assertTrue(helperDiags.isEmpty(), "Child part file must analyze cleanly via parent redirect: " + helperDiags);

            // 8. Graceful shutdown + exit
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "id", 6, "method", "shutdown"
            )));
            readResponseById(clientTransport, 6);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "exit"
            )));
            assertEquals(0, serverFuture.get(5, TimeUnit.SECONDS));
        } finally {
            clientTransport.close();
            serverTransport.close();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("LSP (NIO socket): TCP JSON-RPC session and immediate thread interruption")
    void lspNioSocketSessionAndInterruption(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path file = writeMar(src, "demo.mar", """
                int add(int a, int b) {
                    return a + b;
                }
                int main() {
                    return add(20, 22);
                }
                """);

        try (NioSocketLspTransport.Listener listener = new NioSocketLspTransport.Listener(0)) {
            int port = listener.boundPort();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            Future<Integer> serverFuture = pool.submit(() -> {
                try (NioSocketLspTransport serverTransport = listener.accept()) {
                    if (serverTransport == null) return -1;
                    MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
                    return new MarLspServer(serverTransport, ws).run();
                }
            });

            try (NioSocketLspTransport client = NioSocketLspTransport.connect("127.0.0.1", port)) {
                client.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                        "jsonrpc", "2.0", "id", 1, "method", "initialize",
                        "params", JsonCodec.obj("rootUri", MarWorkspaceService.pathToUri(src))
                )));
                Map<String, Object> init = readResponseById(client, 1);
                assertNotNull(init.get("result"));

                String uri = MarWorkspaceService.pathToUri(file);
                client.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                        "jsonrpc", "2.0", "method", "textDocument/didOpen",
                        "params", JsonCodec.obj("textDocument", JsonCodec.obj(
                                "uri", uri, "languageId", "mar", "version", 1,
                                "text", Files.readString(file, StandardCharsets.UTF_8)
                        ))
                )));
                Map<String, Object> diags = readDiagnosticsFor(client, uri);
                assertTrue(JsonCodec.asArray(JsonCodec.asObject(diags.get("params")).get("diagnostics")).isEmpty());

                // Verify interruptible shutdown via Thread.interrupt() while server is idle in readMessage()!
                pool.shutdownNow();
                Integer code = serverFuture.get(3, TimeUnit.SECONDS);
                assertEquals(0, code);
            }
        }
    }

    @Test
    @DisplayName("LSP & DocumentationParser: full diagnostic spans, /** ... */ tags, /**module ... */ hover, W2013 conflicts, and multifile isolation")
    void spansDocCommentsModuleDocsAndConflicts(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path modRoot = writeMar(src, "mario.mar", """
                /**module
                 * Standard I/O module for Mar.
                 *
                 * Provides streams and helpers.
                 * @since 0.1.2
                 * @author Mar Team
                 */
                import child mario.child_part;

                /**
                 * Overwritten doc comment.
                 */
                /**
                 * Computes the doubled value.
                 *
                 * Second paragraph explaining behavior.
                 * @param value Input integer value.
                 * @return Twice the input value.
                 * @throws Exception Never actually throws.
                 * @apiNote Stable public API.
                 * @implNote Uses simple addition.
                 * @see mario
                 * @since 0.1.2
                 * @deprecated Use direct multiplication instead.
                 */
                public int twice(int value) {
                    return value + value;
                }
                """);
        Path childPart = writeMar(src, "mario/child_part.mar", """
                /**module
                 * Conflicting module doc in child part!
                 */
                import parent mario;

                private extern int puts(const byte* s);

                /** Not a module doc because there is a space after /** */
                public int helperVal() {
                    return 7;
                }
                """);
        Path app = writeMar(src, "app.mar", """
                import mario;

                int main() {
                    int a = mario.twice(21);
                    int bad = {
                        yield "wrong_type";
                    };
                    return a + bad;
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        Map<Path, List<MarProjectCompiler.FrontendIssue>> diags = ws.analyzeFile(app);

        // 1. Multi-line block span on diagnostic in app.mar
        List<MarProjectCompiler.FrontendIssue> appIssues = diags.getOrDefault(app.toAbsolutePath().normalize(), List.of());
        assertFalse(appIssues.isEmpty(), "Expected type mismatch diagnostic in app.mar");
        MarProjectCompiler.FrontendIssue mismatch = appIssues.stream()
                .filter(i -> !i.warning())
                .findFirst()
                .orElseThrow();
        Map<String, Object> range = MarWorkspaceService.toLspRange(mismatch.pos());
        Map<String, Object> start = JsonCodec.asObject(range.get("start"));
        Map<String, Object> end = JsonCodec.asObject(range.get("end"));
        int startLine = JsonCodec.asInt(start.get("line"), -1);
        int endLine = JsonCodec.asInt(end.get("line"), -1);
        int startChar = JsonCodec.asInt(start.get("character"), -1);
        int endChar = JsonCodec.asInt(end.get("character"), -1);
        assertTrue(endLine > startLine || endChar > startChar + 1,
                "Expected full diagnostic span, got range: " + range);

        // 2. Conflicting doc warnings (W2013) attributed to their exact physical files (root vs child)
        List<MarProjectCompiler.FrontendIssue> rootIssues = diags.getOrDefault(modRoot.toAbsolutePath().normalize(), List.of());
        assertTrue(rootIssues.stream().anyMatch(i -> i.warning() && "W2013".equals(i.code())),
                "Expected W2013 for duplicate symbol doc in mario.mar: " + rootIssues);
        List<MarProjectCompiler.FrontendIssue> childIssues = diags.getOrDefault(childPart.toAbsolutePath().normalize(), List.of());
        assertTrue(childIssues.stream().anyMatch(i -> i.warning() && "W2013".equals(i.code())),
                "Expected W2013 for duplicate /**module in mario/child_part.mar: " + childIssues);
        assertTrue(childIssues.stream().noneMatch(i -> !i.warning()),
                "private extern should compile cleanly without errors in child_part.mar: " + childIssues);

        // 3. Hover on 'import mario;' (line 0, char 8) shows /**module ... */ documentation
        String importHover = ws.hover(app, 0, 8).orElse("");
        assertTrue(importHover.contains("module mario"), "Expected module header in import hover: " + importHover);
        assertTrue(importHover.contains("Standard I/O module for Mar."), "Expected first paragraph in module hover: " + importHover);
        assertTrue(importHover.contains("Provides streams and helpers."), "Expected second paragraph in module hover: " + importHover);
        assertTrue(importHover.contains("Mar Team"), "Expected @author in module hover: " + importHover);

        // 4. Hover on 'mario' qualifier in 'mario.twice(21)' (line 3, char 14) shows module documentation
        String modAliasHover = ws.hover(app, 3, 14).orElse("");
        assertTrue(modAliasHover.contains("Standard I/O module for Mar."), "Expected module doc on qualified alias hover: " + modAliasHover);

        // 5. Hover on 'twice' in 'mario.twice(21)' (line 3, char 20) shows winning doc & all parsed tags (not overwritten doc)
        String fnHover = ws.hover(app, 3, 20).orElse("");
        assertTrue(fnHover.contains("Computes the doubled value."), "Expected winning doc summary: " + fnHover);
        assertFalse(fnHover.contains("Overwritten doc comment."), "Overwritten doc should not appear: " + fnHover);
        assertTrue(fnHover.contains("Second paragraph explaining behavior."), "Expected second paragraph: " + fnHover);
        assertTrue(fnHover.contains("`value`"), "Expected @param subject: " + fnHover);
        assertTrue(fnHover.contains("Twice the input value."), "Expected @return: " + fnHover);
        assertTrue(fnHover.contains("`Exception`"), "Expected @throws subject: " + fnHover);
        assertTrue(fnHover.contains("Stable public API."), "Expected @apiNote: " + fnHover);
        assertTrue(fnHover.contains("Uses simple addition."), "Expected @implNote: " + fnHover);
        assertTrue(fnHover.contains("Use direct multiplication instead."), "Expected @deprecated: " + fnHover);
    }

    private static Map<String, Object> readResponseById(LspTransport client, int expectedId) throws Exception {
        for (int i = 0; i < 20; i++) {
            String raw = client.readMessage();
            assertNotNull(raw, "Unexpected EOF waiting for response id=" + expectedId);
            Map<String, Object> msg = JsonCodec.parseObject(raw);
            if (msg.containsKey("id") && JsonCodec.asInt(msg.get("id"), -1) == expectedId) {
                return msg;
            }
        }
        fail("Did not receive response for id=" + expectedId);
        return Map.of();
    }

    private static Map<String, Object> readDiagnosticsFor(LspTransport client, String expectedUri) throws Exception {
        for (int i = 0; i < 20; i++) {
            String raw = client.readMessage();
            assertNotNull(raw, "Unexpected EOF waiting for publishDiagnostics of " + expectedUri);
            Map<String, Object> msg = JsonCodec.parseObject(raw);
            if ("textDocument/publishDiagnostics".equals(JsonCodec.asString(msg.get("method")))) {
                Map<String, Object> p = JsonCodec.asObject(msg.get("params"));
                if (expectedUri.equals(JsonCodec.asString(p.get("uri")))) {
                    return msg;
                }
            }
        }
        fail("Did not receive publishDiagnostics for " + expectedUri);
        return Map.of();
    }
}
