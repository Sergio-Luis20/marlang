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

        // 6. Cross-file cache invalidation & property/static-field/class/method hover across open files
        Path streamsFile = writeMar(src, "io/streams.mar", """
                public class Stream {
                    public static const int MAX_BUF = 1024;
                    private int _fd;
                    public int fd => _fd;
                    public Stream(int fd) { this._fd = fd; }
                    public void write(string s) {}
                }
                """);
        Path consumer = writeMar(src, "consumer.mar", """
                import io.streams;

                void run() {
                    Stream s = new Stream(1);
                    int m = Stream.MAX_BUF;
                    int f = s.fd;
                    s.write("hi");
                }
                """);
        MarWorkspaceService liveWs = new MarWorkspaceService(new MarProjectCompiler(), src);
        // Open consumer FIRST (before docs exist in streams.mar)
        liveWs.updateDocument(consumer, Files.readString(consumer, StandardCharsets.UTF_8));
        // Now edit streams.mar in memory to add doc comments WITHOUT touching consumer.mar
        liveWs.updateDocument(streamsFile, """
                /** Stream base class doc. */
                public class Stream {
                    /** Maximum buffer constant doc. */
                    public static const int MAX_BUF = 1024;
                    private int _fd;
                    /** File descriptor property doc. */
                    public int fd => _fd;
                    /** Stream constructor doc. */
                    public Stream(int fd) { this._fd = fd; }
                    /** Writes text to stream doc. */
                    public void write(string s) {}
                }
                """);
        // Hover in consumer.mar must see the fresh docs for class, static field, property, and method!
        assertTrue(liveWs.hover(consumer, 3, 6).orElse("").contains("Stream base class doc."),
                "Expected class doc in importing file");
        assertTrue(liveWs.hover(consumer, 4, 21).orElse("").contains("Maximum buffer constant doc."),
                "Expected static field doc in importing file");
        assertTrue(liveWs.hover(consumer, 5, 15).orElse("").contains("File descriptor property doc."),
                "Expected property doc in importing file");
        assertTrue(liveWs.hover(consumer, 6, 8).orElse("").contains("Writes text to stream doc."),
                "Expected method doc in importing file");
    }

    @Test
    @DisplayName("@Platform conditional compilation: top-level declarations, members, and multifile import child")
    void platformConditionalCompilation(@TempDir Path tempDir) throws Exception {
        String singleSrc = """
                @Expect public int platformId();
                @Expect public int familyId();
                @Expect public int archId();

                @Platform(os = "windows")
                @Actual public int platformId() { return 100; }

                @Platform(os = "linux")
                @Actual public int platformId() { return 200; }

                @Platform(os = "macos")
                @Actual public int platformId() { return 300; }

                @Platform(osFamily = "windows")
                @Actual public int familyId() { return 10; }

                @Platform(osFamily = "unix")
                @Actual public int familyId() { return 20; }

                @Platform(arch = "x86_64")
                @Actual public int archId() { return 64; }

                @Platform(arch = "aarch64")
                @Actual public int archId() { return 65; }

                int main() {
                    return platformId() + familyId() + archId();
                }
                """;

        List<Statement> winAst = parse(singleSrc);
        SemanticModel winModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.WINDOWS_X86_64)).analyze(winAst);
        assertFalse(winModel.hasErrors(), "Windows @Platform errors: " + winModel.diagnostics().errors());
        String winIr = new LlvmCodeGenerator(winModel).generate(winAst);
        assertTrue(winIr.contains("ret i32 100"), "Windows must emit platformId=100");
        assertTrue(winIr.contains("ret i32 10"), "Windows must emit familyId=10");
        assertTrue(winIr.contains("ret i32 64"), "Windows x86_64 must emit archId=64");
        assertFalse(winIr.contains("ret i32 200"), "Windows must not emit Linux branch");

        List<Statement> linuxAst = parse(singleSrc);
        SemanticModel linuxModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.LINUX_X86_64)).analyze(linuxAst);
        assertFalse(linuxModel.hasErrors(), "Linux @Platform errors: " + linuxModel.diagnostics().errors());
        String linuxIr = new LlvmCodeGenerator(linuxModel).generate(linuxAst);
        assertTrue(linuxIr.contains("ret i32 200"), "Linux must emit platformId=200");
        assertTrue(linuxIr.contains("ret i32 20"), "Linux must emit familyId=20");

        List<Statement> macAst = parse(singleSrc);
        SemanticModel macModel = new SemanticChecker(TargetLayout.forPlatform(TargetPlatform.MACOS_AARCH64)).analyze(macAst);
        assertFalse(macModel.hasErrors(), "macOS @Platform errors: " + macModel.diagnostics().errors());
        String macIr = new LlvmCodeGenerator(macModel).generate(macAst);
        assertTrue(macIr.contains("ret i32 300"), "macOS must emit platformId=300");
        assertTrue(macIr.contains("ret i32 20"), "macOS must emit familyId=20");
        assertTrue(macIr.contains("ret i32 65"), "macOS aarch64 must emit archId=65");

        // Multifile @Platform on 'import child'
        Path src = tempDir.resolve("src");
        writeMar(src, "sysio.mar", """
                @Platform(os = "windows")
                import child sysio.win_backend;

                @Platform(osFamily = "unix")
                import child sysio.unix_backend;

                public int apiCode() {
                    return backendCode();
                }
                """);
        writeMar(src, "sysio/win_backend.mar", """
                import parent sysio;
                internal int backendCode() { return 11; }
                """);
        writeMar(src, "sysio/unix_backend.mar", """
                import parent sysio;
                internal int backendCode() { return 22; }
                """);
        Path entry = writeMar(src, "main.mar", """
                import sysio;
                int main() { return apiCode(); }
                """);

        MarProjectCompiler winCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.WINDOWS_X86_64),
                new com.mar.compiler.codegen.llvm.LlvmNativeBackend(),
                new com.mar.compiler.codegen.llvm.ClangDriver()
        );
        MarProjectCompiler.CompilationResult winRes = winCompiler.emitIr(entry, src);
        assertTrue(winRes.succeeded(), "Windows multifile @Platform failed: " + winRes.errors());
        String winModIr = winRes.modules().stream().map(MarProjectCompiler.CompiledModule::llvmIr).reduce("", String::concat);
        assertTrue(winModIr.contains("ret i32 11"), "Windows multifile must pick win_backend");
        assertFalse(winModIr.contains("ret i32 22"), "Windows multifile must skip unix_backend");

        MarProjectCompiler linuxCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.LINUX_X86_64),
                new com.mar.compiler.codegen.llvm.LlvmNativeBackend(),
                new com.mar.compiler.codegen.llvm.ClangDriver()
        );
        MarProjectCompiler.CompilationResult linuxRes = linuxCompiler.emitIr(entry, src);
        assertTrue(linuxRes.succeeded(), "Linux multifile @Platform failed: " + linuxRes.errors());
        String linuxModIr = linuxRes.modules().stream().map(MarProjectCompiler.CompiledModule::llvmIr).reduce("", String::concat);
        assertTrue(linuxModIr.contains("ret i32 22"), "Linux multifile must pick unix_backend");
        assertFalse(linuxModIr.contains("ret i32 11"), "Linux multifile must skip win_backend");
    }

    @Test
    @DisplayName("Constructor delegation 'this(...)': class with super(...), struct delegation, and cycle detection (E3082)")
    void constructorThisDelegationAndCycles() throws Exception {
        String okSource = """
                class Base {
                    protected int fd;
                    public Base(int fd) {
                        this.fd = fd;
                    }
                }

                class Derived extends Base {
                    public int cap;
                    public Derived() {
                        int defaultCap = 32 * 2;
                        if (defaultCap <= 0) throw new IllegalArgumentException("bad");
                        this(defaultCap);
                    }
                    public Derived(int cap) {
                        if (cap <= 0) throw new IllegalArgumentException("cap");
                        this.cap = cap;
                        super(-1);
                    }
                    public int getFd() {
                        return fd;
                    }
                }

                struct Pair {
                    public int a;
                    public int b;
                    public Pair(int v) {
                        this(v, v * 2);
                    }
                    public Pair(int a, int b) {
                        this.a = a;
                        this.b = b;
                    }
                }

                int main() {
                    Derived d = new Derived();
                    Pair p = Pair(5);
                    return d.cap + p.a + p.b + d.getFd();
                }
                """;

        List<Statement> okAst = parse(okSource);
        SemanticModel okModel = new SemanticChecker().analyze(okAst);
        assertFalse(okModel.hasErrors(), "Valid this(...) delegation failed: " + okModel.diagnostics().errors());
        String okIr = new LlvmCodeGenerator(okModel).generate(okAst);
        assertTrue(okIr.contains("Derived"), "Expected Derived constructors in IR");

        String cycleSource = """
                class Loop {
                    public Loop() { this(1); }
                    public Loop(int x) { this(); }
                }
                """;
        List<Statement> cycleAst = parse(cycleSource);
        SemanticModel cycleModel = new SemanticChecker().analyze(cycleAst);
        assertTrue(cycleModel.diagnostics().errors().stream().anyMatch(e -> "E3082".equals(e.code())),
                "Expected E3082 for recursive this(...) cycle: " + cycleModel.diagnostics().errors());

        String misplacedSource = """
                class Bad {
                    public int x;
                    public Bad() {
                        x = 1;
                        this(2);
                    }
                    public Bad(int v) { this.x = v; }
                }
                """;
        List<Statement> misplacedAst = parse(misplacedSource);
        SemanticModel misplacedModel = new SemanticChecker().analyze(misplacedAst);
        assertTrue(misplacedModel.diagnostics().errors().stream().anyMatch(e -> "E3082".equals(e.code())),
                "Expected E3082 for misplaced this(...): " + misplacedModel.diagnostics().errors());
    }

    @Test
    @DisplayName("LSP multifile hover isolation: hovering inside a child file never leaks sibling file symbols")
    void multifileHoverNeverLeaksSiblingSymbols(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        writeMar(src, "pkg.mar", """
                import child pkg.alpha;
                import child pkg.beta;
                """);
        writeMar(src, "pkg/alpha.mar", """
                import parent pkg;
                public class Alpha {
                    public static const ulong ALPHA_CONST = 1ul;
                    protected int alphaField;
                }
                """);
        Path beta = writeMar(src, "pkg/beta.mar", """
                import parent pkg;
                /** Beta documentation comment. */
                public class Beta {
                    /** Beta constant documentation. */
                    public static const ulong BETA_CONST = 2ul;
                }
                """);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        ws.updateDocument(beta, Files.readString(beta, StandardCharsets.UTF_8));

        String betaClassHover = ws.hover(beta, 2, 15).orElse("");
        assertTrue(betaClassHover.contains("Beta") && betaClassHover.contains("Beta documentation comment."),
                "Expected Beta class hover, got: " + betaClassHover);
        assertFalse(betaClassHover.contains("ALPHA_CONST") || betaClassHover.contains("alphaField"),
                "Hover leaked sibling file symbol: " + betaClassHover);

        String betaConstHover = ws.hover(beta, 4, 35).orElse("");
        assertTrue(betaConstHover.contains("BETA_CONST") && betaConstHover.contains("Beta constant documentation."),
                "Expected BETA_CONST hover, got: " + betaConstHover);
        assertFalse(betaConstHover.contains("alphaField"),
                "Hover leaked sibling field: " + betaConstHover);
    }

    @Test
    @DisplayName("@file:Platform + wildcard 'import child *' + @Expect/@Actual contracts + platform isolation (E2073) + LSP target auto-switch")
    void filePlatformExpectActualIsolationAndLspAutoSwitch(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        writeMar(src, "io2.mar", """
                import child io2.*;
                """);
        writeMar(src, "io2/contract.mar", """
                import parent io2;

                @Expect
                internal const int OPEN_FLAG;

                @Expect
                internal int openNative();

                public int apiOpen() {
                    return openNative() + OPEN_FLAG;
                }
                """);
        writeMar(src, "io2/native_win.mar", """
                @file:Platform(os = "windows")
                import parent io2;

                internal const int WIN_ONLY_SECRET = 99;

                @Actual
                internal const int OPEN_FLAG = 10;

                @Actual
                internal int openNative() {
                    return 1 + WIN_ONLY_SECRET;
                }
                """);
        Path posixFile = writeMar(src, "io2/native_posix.mar", """
                @Platform(osFamily = "unix")
                import parent io2;

                internal const int POSIX_ONLY_SECRET = 77;

                @Actual
                internal const int OPEN_FLAG = 20;

                @Actual
                internal int openNative() {
                    return 2 + POSIX_ONLY_SECRET;
                }
                """);
        Path entry = writeMar(src, "main.mar", """
                import io2;
                int main() { return apiOpen(); }
                """);

        MarProjectCompiler winCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.WINDOWS_X86_64),
                new com.mar.compiler.codegen.llvm.LlvmNativeBackend(),
                new com.mar.compiler.codegen.llvm.ClangDriver()
        );
        MarProjectCompiler.CompilationResult winRes = winCompiler.emitIr(entry, src);
        assertTrue(winRes.succeeded(), "Windows @Expect/@Actual failed: " + winRes.errors());

        MarProjectCompiler linuxCompiler = new MarProjectCompiler(
                TargetLayout.forPlatform(TargetPlatform.LINUX_X86_64),
                new com.mar.compiler.codegen.llvm.LlvmNativeBackend(),
                new com.mar.compiler.codegen.llvm.ClangDriver()
        );
        MarProjectCompiler.CompilationResult linuxRes = linuxCompiler.emitIr(entry, src);
        assertTrue(linuxRes.succeeded(), "Linux @Expect/@Actual failed: " + linuxRes.errors());

        MarWorkspaceService ws = new MarWorkspaceService(winCompiler, src);
        Map<Path, List<MarProjectCompiler.FrontendIssue>> posixDiags =
                ws.updateDocument(posixFile, Files.readString(posixFile, StandardCharsets.UTF_8));
        List<MarProjectCompiler.FrontendIssue> posixErrors =
                posixDiags.getOrDefault(posixFile.toAbsolutePath().normalize(), List.of())
                        .stream().filter(i -> !i.warning()).toList();
        assertTrue(posixErrors.isEmpty(), "Opening POSIX child file on Windows LSP must have 0 errors: " + posixErrors);

        Path badSrc = tempDir.resolve("bad_src");
        writeMar(badSrc, "leak.mar", """
                @Platform(os = "windows")
                internal const int WIN_ONLY = 7;

                public int portableFn() {
                    return WIN_ONLY;
                }
                """);
        MarProjectCompiler.ProjectAnalysisResult leakRes =
                winCompiler.analyzeProject(badSrc.resolve("leak.mar"), badSrc, Map.of());
        assertTrue(leakRes.issuesByFile().values().stream().flatMap(List::stream)
                        .anyMatch(i -> "E2073".equals(i.code())),
                "Expected E2073 platform isolation error, got: " + leakRes.issuesByFile());

        writeMar(badSrc, "missing.mar", """
                @Expect
                internal int unimplementedFn();
                """);
        MarProjectCompiler.ProjectAnalysisResult missingRes =
                winCompiler.analyzeProject(badSrc.resolve("missing.mar"), badSrc, Map.of());
        assertTrue(missingRes.issuesByFile().values().stream().flatMap(List::stream)
                        .anyMatch(i -> "E2072".equals(i.code())),
                "Expected E2072 missing @Actual error, got: " + missingRes.issuesByFile());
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
