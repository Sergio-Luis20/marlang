package com.mar.compiler.lsp;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.Assumptions;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Phase 2 warm LSP compilation ({@code mar/compileForRun} and {@code mar/buildFile}),
 * configurable {@code -OX} optimization levels on the warm JVM, LSP analysis reuse,
 * transitive IR caching, and source-manifest fast-path invalidation.
 */
class LspWarmCompileTest {

    private final ClangDriver clang = new ClangDriver();

    private static Path writeMar(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    @Test
    @DisplayName("BuildCache manifest + transitive IR cache hit on unchanged sources and invalidate on edit")
    void manifestAndIrCacheEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path src = tempDir.resolve("src");
        Path cacheDir = tempDir.resolve("cache");
        writeMar(src, "lib/arith.mar", """
                public int addMul(int a, int b) {
                    return (a + b) * 2;
                }
                """);
        Path entry = writeMar(src, "app/main.mar", """
                import lib.arith;
                int main() {
                    return addMul(3, 4);
                }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.BuildOptions runO0 = MarProjectCompiler.BuildOptions.forRun()
                .withCacheDir(cacheDir);

        // 1. Cold run: populates IR cache (for lib.arith), obj cache, exe cache, and manifest cache
        MarProjectCompiler.CompilationResult cold = compiler.compileForRun(entry, src, null, runO0);
        assertTrue(cold.succeeded(), () -> "Errors: " + cold.errors());
        assertNotNull(cold.timings());
        assertFalse(cold.timings().manifestCacheHit());
        assertEquals(0, cold.timings().irCacheHits());
        assertEquals(0, cold.timings().objectCacheHits());
        assertEquals(14, clang.runExecutable(cold.outputExecutable()).exitCode());

        // 2. Second identical run: manifest fast path skips parse, semantic, IR, obj emit, and link
        MarProjectCompiler.CompilationResult manifestHit = compiler.compileForRun(entry, src, null, runO0);
        assertTrue(manifestHit.succeeded(), () -> "Errors: " + manifestHit.errors());
        assertNotNull(manifestHit.timings());
        assertTrue(manifestHit.timings().manifestCacheHit(), "Expected manifest cache hit on unchanged sources");
        assertTrue(manifestHit.timings().executableCacheHit());
        assertEquals(0L, manifestHit.timings().discoveryAndParseNanos());
        assertEquals(0L, manifestHit.timings().semanticAnalysisNanos());
        assertEquals(0L, manifestHit.timings().irGenerationNanos());
        assertEquals(cold.outputExecutable(), manifestHit.outputExecutable());

        // 3. Edit only main.mar: manifest misses, but lib.arith hits BOTH IR cache and obj cache!
        writeMar(src, "app/main.mar", """
                import lib.arith;
                int main() {
                    return addMul(5, 6);
                }
                """);
        MarProjectCompiler.CompilationResult editedEntry = compiler.compileForRun(entry, src, null, runO0);
        assertTrue(editedEntry.succeeded(), () -> "Errors: " + editedEntry.errors());
        assertFalse(editedEntry.timings().manifestCacheHit());
        assertEquals(1, editedEntry.timings().irCacheHits(), "Unchanged dependency lib.arith should hit IR cache");
        assertEquals(1, editedEntry.timings().objectCacheHits(), "Unchanged dependency lib.arith should hit obj cache");
        assertEquals(22, clang.runExecutable(editedEntry.outputExecutable()).exitCode());

        // 4. Edit lib/arith.mar: manifest and lib.arith IR cache both invalidate cleanly
        writeMar(src, "lib/arith.mar", """
                public int addMul(int a, int b) {
                    return (a + b) * 3;
                }
                """);
        MarProjectCompiler.CompilationResult editedDep = compiler.compileForRun(entry, src, null, runO0);
        assertTrue(editedDep.succeeded(), () -> "Errors: " + editedDep.errors());
        assertFalse(editedDep.timings().manifestCacheHit());
        assertEquals(0, editedDep.timings().irCacheHits());
        assertEquals(33, clang.runExecutable(editedDep.outputExecutable()).exitCode());
    }

    @Test
    @DisplayName("LSP warm compile: mar/compileForRun (-O0 default & -O2 override), analysis reuse, and mar/buildFile")
    void lspWarmCompileAndBuildOverJsonRpc(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path src = tempDir.resolve("src");
        Path cacheDir = tempDir.resolve("lsp-cache");
        writeMar(src, "util/calc.mar", """
                public int doubleVal(int x) {
                    return x * 2;
                }
                """);
        String initialMain = """
                import util.calc;
                int main() {
                    return doubleVal(10);
                }
                """;
        Path mainFile = writeMar(src, "main.mar", initialMain);

        PipedOutputStream clientToServerOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServerOut, 65536);
        PipedOutputStream serverToClientOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClientOut, 65536);

        StdioLspTransport serverTransport = new StdioLspTransport(serverIn, serverToClientOut, true);
        StdioLspTransport clientTransport = new StdioLspTransport(clientIn, clientToServerOut, true);

        MarWorkspaceService workspace = new MarWorkspaceService(
                new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang),
                src
        );
        MarLspServer server = new MarLspServer(serverTransport, workspace);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<Integer> serverFuture = exec.submit(() -> {
            try {
                return server.run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        try {
            // 1. initialize -> check experimental capabilities
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "method", "initialize",
                    "params", JsonCodec.obj("rootUri", MarWorkspaceService.pathToUri(src))
            )));
            Map<String, Object> initResp = readResponseById(clientTransport, 1);
            Map<String, Object> caps = JsonCodec.asObject(JsonCodec.asObject(initResp.get("result")).get("capabilities"));
            Map<String, Object> exp = JsonCodec.asObject(caps.get("experimental"));
            assertNotNull(exp);
            assertTrue(JsonCodec.asBoolean(exp.get("marCompileForRun"), false));
            assertTrue(JsonCodec.asBoolean(exp.get("marBuildFile"), false));

            // 2. textDocument/didOpen -> warms up workspace analysis for main.mar
            String mainUri = MarWorkspaceService.pathToUri(mainFile);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "method", "textDocument/didOpen",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj(
                                    "uri", mainUri,
                                    "languageId", "mar",
                                    "version", 1,
                                    "text", initialMain
                            )
                    )
            )));

            // 3. mar/compileForRun with NO optLevel -> defaults to -O0 and reuses LSP analysis!
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 2,
                    "method", "mar/compileForRun",
                    "params", JsonCodec.obj(
                            "uri", mainUri,
                            "cacheDir", cacheDir.toString(),
                            "reportTimings", true
                    )
            )));
            Map<String, Object> runResp1 = readResponseById(clientTransport, 2);
            Map<String, Object> res1 = JsonCodec.asObject(runResp1.get("result"));
            assertTrue(JsonCodec.asBoolean(res1.get("succeeded"), false), () -> "Resp: " + res1);
            assertEquals("-O0", JsonCodec.asString(res1.get("optLevel")));
            Map<String, Object> timings1 = JsonCodec.asObject(res1.get("timings"));
            assertTrue(JsonCodec.asBoolean(timings1.get("reusedLspAnalysis"), false), "Expected LSP analysis reuse");
            Path exe1 = Path.of(JsonCodec.asString(res1.get("executable")));
            assertEquals(20, clang.runExecutable(exe1).exitCode());

            // 4. Repeat identical mar/compileForRun -> manifest fast path hit!
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 3,
                    "method", "mar/compileForRun",
                    "params", JsonCodec.obj(
                            "uri", mainUri,
                            "cacheDir", cacheDir.toString()
                    )
            )));
            Map<String, Object> runResp2 = readResponseById(clientTransport, 3);
            Map<String, Object> res2 = JsonCodec.asObject(runResp2.get("result"));
            assertTrue(JsonCodec.asBoolean(res2.get("succeeded"), false));
            Map<String, Object> timings2 = JsonCodec.asObject(res2.get("timings"));
            assertTrue(JsonCodec.asBoolean(timings2.get("manifestCacheHit"), false));
            assertEquals(exe1, Path.of(JsonCodec.asString(res2.get("executable"))));

            // 5. mar/compileForRun with explicit -O2 on the SAME warm JVM -> respects -O2
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 4,
                    "method", "mar/compileForRun",
                    "params", JsonCodec.obj(
                            "uri", mainUri,
                            "optLevel", "-O2",
                            "cacheDir", cacheDir.toString()
                    )
            )));
            Map<String, Object> runRespO2 = readResponseById(clientTransport, 4);
            Map<String, Object> resO2 = JsonCodec.asObject(runRespO2.get("result"));
            assertTrue(JsonCodec.asBoolean(resO2.get("succeeded"), false));
            assertEquals("-O2", JsonCodec.asString(resO2.get("optLevel")));
            Map<String, Object> timingsO2 = JsonCodec.asObject(resO2.get("timings"));
            assertTrue(JsonCodec.asBoolean(timingsO2.get("reusedLspAnalysis"), false));
            assertEquals(1, JsonCodec.asInt(timingsO2.get("irCacheHits"), -1));
            assertEquals(20, clang.runExecutable(Path.of(JsonCodec.asString(resO2.get("executable")))).exitCode());

            // 6. Edit in memory via didChange + compileForRun -> compiles updated buffer with 1/2 IR+obj hits
            String updatedMain = """
                    import util.calc;
                    int main() {
                        return doubleVal(21);
                    }
                    """;
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "method", "textDocument/didChange",
                    "params", JsonCodec.obj(
                            "textDocument", JsonCodec.obj("uri", mainUri, "version", 2),
                            "contentChanges", List.of(JsonCodec.obj("text", updatedMain))
                    )
            )));
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 5,
                    "method", "mar/compileForRun",
                    "params", JsonCodec.obj(
                            "uri", mainUri,
                            "cacheDir", cacheDir.toString()
                    )
            )));
            Map<String, Object> runRespUpdated = readResponseById(clientTransport, 5);
            Map<String, Object> resUpdated = JsonCodec.asObject(runRespUpdated.get("result"));
            assertTrue(JsonCodec.asBoolean(resUpdated.get("succeeded"), false));
            assertEquals(42, clang.runExecutable(Path.of(JsonCodec.asString(resUpdated.get("executable")))).exitCode());

            // 7. mar/buildFile -> defaults to -O2 and writes explicit output binary
            Path builtOut = tempDir.resolve("custom_built_bin");
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 6,
                    "method", "mar/buildFile",
                    "params", JsonCodec.obj(
                            "uri", mainUri,
                            "output", builtOut.toString(),
                            "cacheDir", cacheDir.toString()
                    )
            )));
            Map<String, Object> buildResp = readResponseById(clientTransport, 6);
            Map<String, Object> buildRes = JsonCodec.asObject(buildResp.get("result"));
            assertTrue(JsonCodec.asBoolean(buildRes.get("succeeded"), false));
            assertEquals("-O2", JsonCodec.asString(buildRes.get("optLevel")));
            Path builtExe = Path.of(JsonCodec.asString(buildRes.get("executable")));
            assertTrue(Files.isRegularFile(builtExe));
            assertEquals(42, clang.runExecutable(builtExe).exitCode());

            // 8. Invalid optLevel returns JSON-RPC -32602 error
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj(
                    "jsonrpc", "2.0",
                    "id", 7,
                    "method", "mar/compileForRun",
                    "params", JsonCodec.obj("uri", mainUri, "optLevel", "-O9")
            )));
            Map<String, Object> invalidOptResp = readResponseById(clientTransport, 7);
            assertNotNull(invalidOptResp.get("error"));
            assertEquals(-32602, JsonCodec.asInt(JsonCodec.asObject(invalidOptResp.get("error")).get("code"), 0));

            // Shutdown cleanly
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "id", 8, "method", "shutdown")));
            readResponseById(clientTransport, 8);
            clientTransport.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "method", "exit")));
            assertEquals(0, serverFuture.get(10, TimeUnit.SECONDS));
        } finally {
            clientTransport.close();
            serverTransport.close();
            exec.shutdownNow();
        }
    }


    @Test
    @DisplayName("BuildCache.clearCacheDirectoryBestEffort wipes cached artifacts and empty .mar parent while preserving sibling files")
    void clearCacheDirectoryRemovesArtifactsAndPreservesSiblingFiles(@TempDir Path tempDir) throws Exception {
        Path dotMar = tempDir.resolve(".mar");
        Path cacheDir = dotMar.resolve("cache");
        BuildCache cache = BuildCache.open(cacheDir).orElseThrow();
        Files.writeString(cache.objDir().resolve("a.obj"), "obj-bytes");
        Files.writeString(cache.exeDir().resolve("app.exe"), "exe-bytes");
        Files.writeString(cache.irDir().resolve("m.ll"), "ir-text");
        Files.writeString(cache.manifestDir().resolve("m.manifest"), "manifest");

        // Case 1: With a sibling file in .mar/, cache/ is removed but .mar/config.toml stays untouched
        Path siblingConfig = dotMar.resolve("config.toml");
        Files.writeString(siblingConfig, "keep = true\n");

        BuildCache.clearCacheDirectoryBestEffort(cacheDir);
        assertFalse(Files.exists(cacheDir), "cache directory must be deleted");
        assertTrue(Files.isRegularFile(siblingConfig), "sibling files in .mar/ must be preserved");

        // Case 2: Without sibling files, empty .mar/ parent is also cleaned up
        Files.delete(siblingConfig);
        BuildCache.open(cacheDir).orElseThrow();
        Files.writeString(cacheDir.resolve("obj").resolve("b.obj"), "obj-bytes");

        BuildCache.clearCacheDirectoryBestEffort(cacheDir);
        assertFalse(Files.exists(cacheDir), "cache directory must be deleted");
        assertFalse(Files.exists(dotMar), "empty .mar parent directory should also be removed");
    }

    @Test
    @DisplayName("MarLspServer cleans cache directory on LSP shutdown and on abrupt EOF")
    void lspServerCleansCacheOnShutdownAndAbruptEof(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Files.createDirectories(src);

        // 1. Standard LSP shutdown -> exit triggers cleanup before shutdown response returns
        Path cache1 = tempDir.resolve("home1").resolve(".mar").resolve("cache");
        BuildCache.open(cache1).orElseThrow();
        Files.writeString(cache1.resolve("obj").resolve("cached.obj"), "data");

        NioSocketLspTransport serverT1;
        NioSocketLspTransport clientT1;
        try (NioSocketLspTransport.Listener listener = new NioSocketLspTransport.Listener(0)) {
            int port = listener.boundPort();
            ExecutorService acceptExec = Executors.newSingleThreadExecutor();
            try {
                Future<NioSocketLspTransport> accepted = acceptExec.submit(listener::accept);
                clientT1 = NioSocketLspTransport.connect("127.0.0.1", port);
                serverT1 = accepted.get(5, TimeUnit.SECONDS);
            } finally {
                acceptExec.shutdownNow();
            }
        }
        MarWorkspaceService ws1 = new MarWorkspaceService(
                new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver()),
                src
        );
        MarLspServer server1 = new MarLspServer(serverT1, ws1, () -> BuildCache.clearCacheDirectoryBestEffort(cache1));
        ExecutorService exec1 = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> fut1 = exec1.submit(server1::run);
            clientT1.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "id", 1, "method", "shutdown")));
            readResponseById(clientT1, 1);
            assertFalse(Files.exists(cache1), "Cache must already be cleaned when shutdown response arrives");
            clientT1.writeMessage(JsonCodec.stringify(JsonCodec.obj("jsonrpc", "2.0", "method", "exit")));
            assertEquals(0, fut1.get(5, TimeUnit.SECONDS));
        } finally {
            clientT1.close();
            serverT1.close();
            exec1.shutdownNow();
        }

        // 2. Abrupt transport EOF (client disconnects without shutdown/exit) also cleans cache
        Path cache2 = tempDir.resolve("home2").resolve(".mar").resolve("cache");
        BuildCache.open(cache2).orElseThrow();
        Files.writeString(cache2.resolve("exe").resolve("prog.exe"), "bin");

        NioSocketLspTransport serverT2;
        NioSocketLspTransport clientT2;
        try (NioSocketLspTransport.Listener listener = new NioSocketLspTransport.Listener(0)) {
            int port = listener.boundPort();
            ExecutorService acceptExec = Executors.newSingleThreadExecutor();
            try {
                Future<NioSocketLspTransport> accepted = acceptExec.submit(listener::accept);
                clientT2 = NioSocketLspTransport.connect("127.0.0.1", port);
                serverT2 = accepted.get(5, TimeUnit.SECONDS);
            } finally {
                acceptExec.shutdownNow();
            }
        }
        MarLspServer server2 = new MarLspServer(serverT2, ws1, () -> BuildCache.clearCacheDirectoryBestEffort(cache2));
        ExecutorService exec2 = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> fut2 = exec2.submit(server2::run);
            clientT2.close(); // Abrupt EOF
            assertEquals(0, fut2.get(5, TimeUnit.SECONDS));
            assertFalse(Files.exists(cache2), "Cache must be cleaned on abrupt transport EOF");
        } finally {
            serverT2.close();
            exec2.shutdownNow();
        }
    }

    private static Map<String, Object> readResponseById(LspTransport client, int expectedId) throws Exception {
        for (int i = 0; i < 30; i++) {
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
}
