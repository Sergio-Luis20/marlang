package com.mar.compiler.lsp;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LspDefinitionAndStdlibArchiveTest {

    @Test
    @DisplayName("Go To Definition lands on the exact child file in multifile modules even when sibling files have tokens on the same row/col")
    void definitionResolvesExactChildFileDespiteSameLineCol(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path pkgDir = src.resolve("pkg");
        Files.createDirectories(pkgDir);

        Files.writeString(src.resolve("pkg.mar"), """
                import child pkg.alpha;
                import child pkg.beta;
                """, StandardCharsets.UTF_8);

        Path alpha = pkgDir.resolve("alpha.mar");
        Files.writeString(alpha, """
                import parent pkg;

                class Alpha {
                  int ping() { return 1; }
                }
                """, StandardCharsets.UTF_8);

        Path beta = pkgDir.resolve("beta.mar");
        Files.writeString(beta, """
                import parent pkg;

                class Beta {
                  int pong() { return 2; }
                }
                """, StandardCharsets.UTF_8);

        Path mainFile = src.resolve("main.mar");
        String mainSrc = """
                import pkg;

                int main() {
                  Beta b = new Beta();
                  return b.pong();
                }
                """;
        Files.writeString(mainFile, mainSrc, StandardCharsets.UTF_8);

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        ws.updateDocument(mainFile, mainSrc);

        Optional<MarWorkspaceService.TargetLocation> impLoc = ws.definition(mainFile, 0, 8);
        assertTrue(impLoc.isPresent(), "Expected definition on import pkg;");
        assertEquals(src.resolve("pkg.mar").toAbsolutePath().normalize(), impLoc.get().file());

        Optional<MarWorkspaceService.TargetLocation> betaTypeLoc = ws.definition(mainFile, 3, 3);
        assertTrue(betaTypeLoc.isPresent(), "Expected definition for Beta");
        assertEquals(beta.toAbsolutePath().normalize(), betaTypeLoc.get().file(),
                "Beta definition must resolve to beta.mar even though alpha.mar also has a class at row 3 col 7");
        assertEquals(3, betaTypeLoc.get().pos().row());

        Optional<MarWorkspaceService.TargetLocation> pongLoc = ws.definition(mainFile, 4, 12);
        assertTrue(pongLoc.isPresent(), "Expected definition for b.pong()");
        assertEquals(beta.toAbsolutePath().normalize(), pongLoc.get().file(),
                "b.pong() must resolve to beta.mar, not alpha.mar or main.mar");
        assertEquals(4, pongLoc.get().pos().row());
    }

    @Test
    @DisplayName("MarLspServer debounces rapid didChange bursts and publishes diagnostics once the burst settles")
    void lspServerDebouncesDidChange(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Files.createDirectories(src);
        Path mainFile = src.resolve("main.mar");
        Files.writeString(mainFile, "int main() { return 0; }\n", StandardCharsets.UTF_8);

        NioSocketLspTransport serverT;
        NioSocketLspTransport clientT;
        try (NioSocketLspTransport.Listener listener = new NioSocketLspTransport.Listener(0)) {
            int port = listener.boundPort();
            ExecutorService acc = Executors.newSingleThreadExecutor();
            Future<NioSocketLspTransport> f = acc.submit(listener::accept);
            clientT = NioSocketLspTransport.connect("127.0.0.1", port);
            serverT = f.get(5, TimeUnit.SECONDS);
            acc.shutdownNow();
        }

        MarWorkspaceService ws = new MarWorkspaceService(new MarProjectCompiler(), src);
        MarLspServer server = new MarLspServer(serverT, ws, null, 60L);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> fut = exec.submit(server::run);
            String uri = MarWorkspaceService.pathToUri(mainFile);

            clientT.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didOpen",
                    "params", JsonCodec.obj("textDocument", JsonCodec.obj("uri", uri, "text", "int main() { return 0; }\n"))
            )));
            assertNotNull(clientT.readMessage());

            clientT.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didChange",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", uri),
                            "contentChanges", List.of(JsonCodec.obj("text", "int main() { return bad_sym; }\n"))
                    )
            )));
            clientT.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0", "method", "textDocument/didChange",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", uri),
                            "contentChanges", List.of(JsonCodec.obj("text", "int main() { return 42; }\n"))
                    )
            )));

            String debouncedMsg = clientT.readMessage();
            assertNotNull(debouncedMsg);
            Map<String, Object> parsed = JsonCodec.parseObject(debouncedMsg);
            assertEquals("textDocument/publishDiagnostics", parsed.get("method"));
            Map<String, Object> params = JsonCodec.asObject(parsed.get("params"));
            List<Object> diags = JsonCodec.asArray(params.get("diagnostics"));
            assertTrue(diags.isEmpty(), "Coalesced final edit is valid so diagnostics must be empty, got: " + diags);

            clientT.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "id", 1, "method", "shutdown")));
            clientT.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "method", "exit")));
            assertEquals(0, fut.get(5, TimeUnit.SECONDS));
        } finally {
            clientT.close();
            serverT.close();
            exec.shutdownNow();
        }
    }

    @Test
    @DisplayName("BuildCache.clearTransientCacheBestEffort preserves stdlib/ precompiled archives while clearing obj/ir/exe")
    void transientCleanupPreservesPrecompiledStdlib(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve(".mar").resolve("cache");
        BuildCache cache = BuildCache.open(cacheDir).orElseThrow();
        Path objFile = cache.objDir().resolve("a.obj");
        Path stdlibArchive = cache.stdlibDir().resolve("marstdlib-test.marlib");
        Files.writeString(objFile, "obj");
        Files.writeString(stdlibArchive, "marlib");

        BuildCache.clearTransientCacheBestEffort(cacheDir);
        assertFalse(Files.exists(objFile), "Transient obj/ should be cleared");
        assertTrue(Files.isRegularFile(stdlibArchive), "Precompiled stdlib/ archive must be preserved");
    }

    @Test
    @DisplayName("--stdlib-lib explicitStdlibArchive works standalone without a raw stdlib source directory")
    void explicitStdlibArchiveReusesPrecompiledObjects(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path miniStdlib = tempDir.resolve("mini_stdlib");
        Files.createDirectories(miniStdlib);
        Files.writeString(miniStdlib.resolve("core.mar"), "// marker\n", StandardCharsets.UTF_8);
        Files.writeString(miniStdlib.resolve("mathx.mar"), """
                int triple(int x) {
                  return x * 3;
                }
                """, StandardCharsets.UTF_8);

        Path archivePath = tempDir.resolve("custom_marstdlib.marlib");
        MarProjectCompiler precomp = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang, miniStdlib);
        MarProjectCompiler.LibraryBuildResult libRes = precomp.precompileStdlib(
                miniStdlib, archivePath,
                MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0).withUseCache(false)
        );
        assertTrue(libRes.succeeded(), "Mini stdlib precompile failed: " + libRes.errors());
        assertTrue(Files.isRegularFile(archivePath));

        Path appDir = tempDir.resolve("app");
        Files.createDirectories(appDir);
        Path appMain = appDir.resolve("main.mar");
        Files.writeString(appMain, """
                import mathx;

                int main() {
                  return triple(14) == 42 ? 0 : 1;
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler consumer = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang, null)
                .setExplicitStdlibArchive(archivePath);
        MarProjectCompiler.CompilationResult build = consumer.buildExecutable(
                appMain, appDir, tempDir.resolve("app_bin"), null,
                MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O0).withUseCache(false)
        );
        assertTrue(build.succeeded(), "Build using explicitStdlibArchive failed: " + build.errors());
        ClangDriver.ProcessResult run = clang.runExecutable(build.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }
}
