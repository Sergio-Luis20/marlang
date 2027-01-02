package com.mar.compiler.lsp;

import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.MarProjectCompiler.CompilationResult;
import com.mar.compiler.driver.MarProjectCompiler.CompilationTimings;
import com.mar.compiler.driver.MarProjectCompiler.FrontendIssue;
import com.mar.compiler.lsp.MarWorkspaceService.TargetLocation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Editor-agnostic Language Server Protocol (LSP) v1 server for the Mar language.
 * Communicates over any {@link LspTransport} (stdio or interruptible NIO TCP socket) using JSON-RPC 2.0.
 */
public final class MarLspServer {

    private final LspTransport transport;
    private final Object transportLock = new Object();
    private final MarWorkspaceService workspace;
    private final Runnable onShutdownOrExit;
    private final long debounceMs;
    private final ScheduledExecutorService debounceScheduler;
    private final ConcurrentHashMap<Path, ScheduledFuture<?>> pendingDiagnostics = new ConcurrentHashMap<>();
    private final AtomicBoolean cleanupExecuted = new AtomicBoolean(false);
    private boolean shutdownRequested = false;
    private boolean exited = false;

    public MarLspServer(LspTransport transport, MarWorkspaceService workspace) {
        this(transport, workspace, null, 0L);
    }

    public MarLspServer(LspTransport transport, MarWorkspaceService workspace, Runnable onShutdownOrExit) {
        this(transport, workspace, onShutdownOrExit, 0L);
    }

    public MarLspServer(LspTransport transport, MarWorkspaceService workspace, Runnable onShutdownOrExit, long debounceMs) {
        this.transport = Objects.requireNonNull(transport, "transport cannot be null");
        this.workspace = Objects.requireNonNull(workspace, "workspace cannot be null");
        this.onShutdownOrExit = onShutdownOrExit;
        this.debounceMs = Math.max(0L, debounceMs);
        this.debounceScheduler = this.debounceMs > 0L
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "mar-lsp-diagnostics");
                    t.setDaemon(true);
                    return t;
                })
                : null;
    }

    private void cancelPendingDiagnostic(Path path) {
        if (path == null) return;
        ScheduledFuture<?> prev = pendingDiagnostics.remove(path.toAbsolutePath().normalize());
        if (prev != null) {
            prev.cancel(false);
        }
    }

    private void runCleanupOnce() {
        if (debounceScheduler != null) {
            debounceScheduler.shutdownNow();
        }
        pendingDiagnostics.clear();
        if (onShutdownOrExit != null && cleanupExecuted.compareAndSet(false, true)) {
            try {
                onShutdownOrExit.run();
            } catch (Exception ignored) {
                // Best-effort cleanup must never break LSP shutdown
            }
        }
    }

    /**
     * Runs the JSON-RPC message loop until {@code exit}, clean EOF, or thread interruption.
     *
     * @return process exit code ({@code 0} after proper {@code shutdown} -> {@code exit}, {@code 1} otherwise).
     */
    public int run() throws IOException {
        try {
            while (!exited && !Thread.currentThread().isInterrupted()) {
                String raw = transport.readMessage();
                if (raw == null) {
                    break;
                }
                handleRawMessage(raw);
            }
            return shutdownRequested ? 0 : 0;
        } finally {
            runCleanupOnce();
        }
    }

    private void handleRawMessage(String raw) throws IOException {
        Map<String, Object> msg;
        try {
            msg = JsonCodec.parseObject(raw);
        } catch (IllegalArgumentException e) {
            sendError(null, -32700, "Parse error: " + e.getMessage());
            return;
        }

        Object id = msg.get("id");
        boolean isRequest = msg.containsKey("id");
        String method = JsonCodec.asString(msg.get("method"));
        Map<String, Object> params = JsonCodec.asObject(msg.get("params"));

        if (method == null) {
            return;
        }

        try {
            switch (method) {
                case "initialize" -> handleInitialize(id, params);
                case "initialized" -> {
                    // no-op notification
                }
                case "shutdown" -> {
                    shutdownRequested = true;
                    runCleanupOnce();
                    sendResult(id, null);
                }
                case "exit" -> exited = true;
                case "textDocument/didOpen" -> handleDidOpen(params);
                case "textDocument/didChange" -> handleDidChange(params);
                case "textDocument/didSave" -> handleDidSave(params);
                case "textDocument/didClose" -> handleDidClose(params);
                case "workspace/didChangeWatchedFiles" -> handleDidChangeWatchedFiles(params);
                case "textDocument/hover" -> handleHover(id, params);
                case "textDocument/definition" -> handleDefinition(id, params);
                case "textDocument/documentSymbol" -> handleDocumentSymbol(id, params);
                case "textDocument/completion" -> handleCompletion(id, params);
                case "mar/compileForRun" -> handleCompileForRun(id, params);
                case "mar/buildFile" -> handleBuildFile(id, params);
                default -> {
                    if (isRequest) {
                        sendError(id, -32601, "Method not found: " + method);
                    }
                }
            }
        } catch (Exception e) {
            if (isRequest) {
                sendError(id, -32603, "Internal error: " + e.getMessage());
            }
        }
    }

    private void handleInitialize(Object id, Map<String, Object> params) throws IOException {
        if (params != null && workspace.workspaceRoot() == null) {
            String rootUri = JsonCodec.asString(params.get("rootUri"));
            if (rootUri == null) {
                rootUri = JsonCodec.asString(params.get("rootPath"));
            }
            if (rootUri == null) {
                List<Object> folders = JsonCodec.asArray(params.get("workspaceFolders"));
                if (folders != null && !folders.isEmpty()) {
                    Map<String, Object> first = JsonCodec.asObject(folders.getFirst());
                    if (first != null) {
                        rootUri = JsonCodec.asString(first.get("uri"));
                    }
                }
            }
            Path root = MarWorkspaceService.uriToPath(rootUri);
            if (root != null) {
                workspace.setWorkspaceRoot(root);
            }
        }

        Map<String, Object> capabilities = JsonCodec.obj(
                "textDocumentSync", 1, // Full document sync
                "hoverProvider", true,
                "definitionProvider", true,
                "documentSymbolProvider", true,
                "completionProvider", JsonCodec.obj(
                        "triggerCharacters", List.of(".", "?")
                ),
                "experimental", JsonCodec.obj(
                        "marCompileForRun", true,
                        "marBuildFile", true
                )
        );
        Map<String, Object> result = JsonCodec.obj(
                "capabilities", capabilities,
                "serverInfo", JsonCodec.obj("name", "mar-lsp", "version", "0.2.0")
        );
        sendResult(id, result);
    }

    private void handleDidOpen(Map<String, Object> params) throws IOException {
        if (params == null) return;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        if (td == null) return;
        Path path = MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri")));
        String text = JsonCodec.asString(td.get("text"));
        if (path != null && text != null) {
            cancelPendingDiagnostic(path);
            publishAllDiagnostics(workspace.updateDocument(path, text));
        }
    }

    private void handleDidChange(Map<String, Object> params) throws IOException {
        if (params == null) return;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        List<Object> changes = JsonCodec.asArray(params.get("contentChanges"));
        if (td == null || changes == null || changes.isEmpty()) return;
        Path path = MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri")));
        Map<String, Object> lastChange = JsonCodec.asObject(changes.getLast());
        String text = lastChange != null ? JsonCodec.asString(lastChange.get("text")) : null;
        if (path != null && text != null) {
            if (debounceScheduler == null) {
                publishAllDiagnostics(workspace.updateDocument(path, text));
                return;
            }
            Path norm = path.toAbsolutePath().normalize();
            long version = workspace.recordDocumentChange(norm, text);
            cancelPendingDiagnostic(norm);
            ScheduledFuture<?> future = debounceScheduler.schedule(() -> {
                try {
                    if (exited || shutdownRequested) {
                        return;
                    }
                    Optional<Map<Path, List<FrontendIssue>>> diagsOpt = workspace.analyzeOpenDocumentIfCurrent(norm, version);
                    if (diagsOpt.isPresent()) {
                        publishAllDiagnostics(diagsOpt.get());
                    }
                } catch (Exception ignored) {
                    // Best-effort background diagnostics must never terminate scheduler thread
                } finally {
                    pendingDiagnostics.remove(norm);
                }
            }, debounceMs, TimeUnit.MILLISECONDS);
            pendingDiagnostics.put(norm, future);
        }
    }

    private void handleDidSave(Map<String, Object> params) throws IOException {
        if (params == null) return;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        if (td == null) return;
        Path path = MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri")));
        String text = JsonCodec.asString(params.get("text"));
        if (path != null) {
            cancelPendingDiagnostic(path);
            Map<Path, List<FrontendIssue>> diags = text != null
                    ? workspace.updateDocument(path, text)
                    : workspace.analyzeFile(path);
            publishAllDiagnostics(diags);
        }
    }

    private void handleDidClose(Map<String, Object> params) throws IOException {
        if (params == null) return;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        if (td == null) return;
        Path path = MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri")));
        if (path != null) {
            cancelPendingDiagnostic(path);
            publishAllDiagnostics(workspace.closeDocument(path));
        }
    }

    private void handleDidChangeWatchedFiles(Map<String, Object> params) throws IOException {
        if (params == null) return;
        List<Object> changes = JsonCodec.asArray(params.get("changes"));
        if (changes == null || changes.isEmpty()) return;
        List<Path> changedPaths = new ArrayList<>();
        for (Object item : changes) {
            Map<String, Object> ev = JsonCodec.asObject(item);
            if (ev != null) {
                Path p = MarWorkspaceService.uriToPath(JsonCodec.asString(ev.get("uri")));
                if (p != null) {
                    changedPaths.add(p);
                }
            }
        }
        if (!changedPaths.isEmpty()) {
            publishAllDiagnostics(workspace.onWatchedFilesChanged(changedPaths));
        }
    }

    private void handleHover(Object id, Map<String, Object> params) throws IOException {
        Path path = extractDocPath(params);
        Map<String, Object> pos = params != null ? JsonCodec.asObject(params.get("position")) : null;
        if (path == null || pos == null) {
            sendResult(id, null);
            return;
        }
        int line = JsonCodec.asInt(pos.get("line"), 0);
        int ch = JsonCodec.asInt(pos.get("character"), 0);
        Optional<String> md = workspace.hover(path, line, ch);
        if (md.isEmpty()) {
            sendResult(id, null);
            return;
        }
        sendResult(id, JsonCodec.obj(
                "contents", JsonCodec.obj("kind", "markdown", "value", md.get())
        ));
    }

    private void handleDefinition(Object id, Map<String, Object> params) throws IOException {
        Path path = extractDocPath(params);
        Map<String, Object> pos = params != null ? JsonCodec.asObject(params.get("position")) : null;
        if (path == null || pos == null) {
            sendResult(id, null);
            return;
        }
        int line = JsonCodec.asInt(pos.get("line"), 0);
        int ch = JsonCodec.asInt(pos.get("character"), 0);
        Optional<TargetLocation> loc = workspace.definition(path, line, ch);
        if (loc.isEmpty()) {
            sendResult(id, null);
            return;
        }
        TargetLocation tl = loc.get();
        sendResult(id, JsonCodec.obj(
                "uri", MarWorkspaceService.pathToUri(tl.file()),
                "range", MarWorkspaceService.toLspRange(tl.pos(), tl.length())
        ));
    }

    private void handleDocumentSymbol(Object id, Map<String, Object> params) throws IOException {
        Path path = extractDocPath(params);
        if (path == null) {
            sendResult(id, List.of());
            return;
        }
        sendResult(id, workspace.documentSymbols(path));
    }

    private void handleCompletion(Object id, Map<String, Object> params) throws IOException {
        Path path = extractDocPath(params);
        Map<String, Object> pos = params != null ? JsonCodec.asObject(params.get("position")) : null;
        if (path == null || pos == null) {
            sendResult(id, List.of());
            return;
        }
        int line = JsonCodec.asInt(pos.get("line"), 0);
        int ch = JsonCodec.asInt(pos.get("character"), 0);
        List<Map<String, Object>> items = workspace.completion(path, line, ch);
        sendResult(id, JsonCodec.obj("isIncomplete", false, "items", items));
    }

    private void handleCompileForRun(Object id, Map<String, Object> params) throws IOException {
        Path file = extractTargetPath(params);
        if (file == null) {
            sendError(id, -32602, "Missing 'uri' or 'file' parameter for mar/compileForRun.");
            return;
        }
        LlvmNativeBackend.OptLevel optLevel = LlvmNativeBackend.OptLevel.O0;
        String rawOpt = params != null ? JsonCodec.asString(params.get("optLevel")) : null;
        if (rawOpt != null && !rawOpt.isBlank()) {
            Optional<LlvmNativeBackend.OptLevel> parsed = LlvmNativeBackend.OptLevel.parse(rawOpt);
            if (parsed.isEmpty()) {
                sendError(id, -32602, "Invalid optLevel '" + rawOpt + "'. Expected -O0, -O1, -O2, or -O3.");
                return;
            }
            optLevel = parsed.get();
        }

        Path sourceRoot = extractOptionalPath(params, "sourceRoot");
        Path cacheDir = extractOptionalPath(params, "cacheDir");
        String entryModule = params != null ? JsonCodec.asString(params.get("entryModule")) : null;
        boolean useCache = params == null || JsonCodec.asBoolean(params.get("useCache"), true);
        boolean verifyIr = params != null && JsonCodec.asBoolean(params.get("verifyIr"), false);
        boolean useFastLinker = params == null || JsonCodec.asBoolean(params.get("useFastLinker"), true);
        boolean reportTimings = params != null && JsonCodec.asBoolean(params.get("reportTimings"), false);

        CompilationResult res = workspace.compileForRun(
                file, sourceRoot, entryModule, optLevel, useCache, verifyIr, useFastLinker, reportTimings, cacheDir
        );
        sendResult(id, serializeCompilationResult(res, optLevel));
    }

    private void handleBuildFile(Object id, Map<String, Object> params) throws IOException {
        Path file = extractTargetPath(params);
        if (file == null) {
            sendError(id, -32602, "Missing 'uri' or 'file' parameter for mar/buildFile.");
            return;
        }
        LlvmNativeBackend.OptLevel optLevel = LlvmNativeBackend.OptLevel.O2;
        String rawOpt = params != null ? JsonCodec.asString(params.get("optLevel")) : null;
        if (rawOpt != null && !rawOpt.isBlank()) {
            Optional<LlvmNativeBackend.OptLevel> parsed = LlvmNativeBackend.OptLevel.parse(rawOpt);
            if (parsed.isEmpty()) {
                sendError(id, -32602, "Invalid optLevel '" + rawOpt + "'. Expected -O0, -O1, -O2, or -O3.");
                return;
            }
            optLevel = parsed.get();
        }

        Path sourceRoot = extractOptionalPath(params, "sourceRoot");
        Path outputPath = extractOptionalPath(params, "output");
        Path cacheDir = extractOptionalPath(params, "cacheDir");
        String entryModule = params != null ? JsonCodec.asString(params.get("entryModule")) : null;
        boolean useCache = params == null || JsonCodec.asBoolean(params.get("useCache"), true);
        boolean verifyIr = params != null && JsonCodec.asBoolean(params.get("verifyIr"), false);
        boolean useFastLinker = params == null || JsonCodec.asBoolean(params.get("useFastLinker"), true);
        boolean reportTimings = params != null && JsonCodec.asBoolean(params.get("reportTimings"), false);

        CompilationResult res = workspace.buildFile(
                file, sourceRoot, outputPath, entryModule, optLevel, useCache, verifyIr, useFastLinker, reportTimings, cacheDir
        );
        sendResult(id, serializeCompilationResult(res, optLevel));
    }

    private static Map<String, Object> serializeCompilationResult(
            CompilationResult res,
            LlvmNativeBackend.OptLevel requestedOptLevel
    ) {
        Map<String, Object> timingsObj = null;
        CompilationTimings t = res.timings();
        if (t != null) {
            timingsObj = JsonCodec.obj(
                    "parseAndDiscoverMs", nanosToMs(t.discoveryAndParseNanos()),
                    "semanticAndFlowMs", nanosToMs(t.semanticAnalysisNanos()),
                    "irCodegenMs", nanosToMs(t.irGenerationNanos()),
                    "objEmitMs", nanosToMs(t.objectEmissionNanos()),
                    "linkMs", nanosToMs(t.linkNanos()),
                    "totalMs", nanosToMs(t.totalNanos()),
                    "totalModules", t.totalModules(),
                    "irCacheHits", t.irCacheHits(),
                    "objectCacheHits", t.objectCacheHits(),
                    "executableCacheHit", t.executableCacheHit(),
                    "manifestCacheHit", t.manifestCacheHit(),
                    "reusedLspAnalysis", t.reusedLspAnalysis(),
                    "linkerUsed", t.linkerUsed() != null ? t.linkerUsed() : "",
                    "optLevel", t.optLevel() != null ? t.optLevel().cliFlag() : requestedOptLevel.cliFlag(),
                    "summary", t.formatSummary(null, null)
            );
        }
        return JsonCodec.obj(
                "succeeded", res.succeeded(),
                "executable", res.outputExecutable() != null ? res.outputExecutable().toAbsolutePath().toString() : null,
                "optLevel", requestedOptLevel.cliFlag(),
                "errors", res.errors() != null ? res.errors() : List.of(),
                "timings", timingsObj
        );
    }

    private static double nanosToMs(long nanos) {
        return Math.round((nanos / 1_000_000.0) * 10.0) / 10.0;
    }

    private static Path extractTargetPath(Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        Path fromTd = extractDocPath(params);
        if (fromTd != null) {
            return fromTd;
        }
        String uri = JsonCodec.asString(params.get("uri"));
        if (uri != null && !uri.isBlank()) {
            return MarWorkspaceService.uriToPath(uri);
        }
        String file = JsonCodec.asString(params.get("file"));
        if (file != null && !file.isBlank()) {
            return MarWorkspaceService.uriToPath(file);
        }
        return null;
    }

    private static Path extractOptionalPath(Map<String, Object> params, String key) {
        if (params == null) {
            return null;
        }
        String raw = JsonCodec.asString(params.get(key));
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return MarWorkspaceService.uriToPath(raw);
    }

    private void publishAllDiagnostics(Map<Path, List<FrontendIssue>> byFile) throws IOException {
        for (var entry : byFile.entrySet()) {
            List<Map<String, Object>> lspDiags = new ArrayList<>();
            for (FrontendIssue issue : entry.getValue()) {
                lspDiags.add(JsonCodec.obj(
                        "range", MarWorkspaceService.toLspRange(issue.pos()),
                        "severity", issue.warning() ? 2 : 1, // 1=Error, 2=Warning
                        "code", issue.code(),
                        "source", "mar",
                        "message", issue.message()
                ));
            }
            sendNotification("textDocument/publishDiagnostics", JsonCodec.obj(
                    "uri", MarWorkspaceService.pathToUri(entry.getKey()),
                    "diagnostics", lspDiags
            ));
        }
    }

    private static Path extractDocPath(Map<String, Object> params) {
        if (params == null) return null;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        return td != null ? MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri"))) : null;
    }

    private void writeTransportMessage(String payload) throws IOException {
        synchronized (transportLock) {
            transport.writeMessage(payload);
        }
    }

    private void sendResult(Object id, Object result) throws IOException {
        Map<String, Object> resp = JsonCodec.obj("jsonrpc", "2.0", "id", id, "result", result);
        writeTransportMessage(JsonCodec.stringify(resp));
    }

    private void sendError(Object id, int code, String message) throws IOException {
        Map<String, Object> resp = JsonCodec.obj(
                "jsonrpc", "2.0",
                "id", id,
                "error", JsonCodec.obj("code", code, "message", message)
        );
        writeTransportMessage(JsonCodec.stringify(resp));
    }

    private void sendNotification(String method, Map<String, Object> params) throws IOException {
        Map<String, Object> notif = JsonCodec.obj("jsonrpc", "2.0", "method", method, "params", params);
        writeTransportMessage(JsonCodec.stringify(notif));
    }
}
