package com.mar.compiler.lsp;

import com.mar.compiler.driver.MarProjectCompiler.FrontendIssue;
import com.mar.compiler.lsp.MarWorkspaceService.TargetLocation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Editor-agnostic Language Server Protocol (LSP) v1 server for the Mar language.
 * Communicates over any {@link LspTransport} (stdio or interruptible NIO TCP socket) using JSON-RPC 2.0.
 */
public final class MarLspServer {

    private final LspTransport transport;
    private final MarWorkspaceService workspace;
    private boolean shutdownRequested = false;
    private boolean exited = false;

    public MarLspServer(LspTransport transport, MarWorkspaceService workspace) {
        this.transport = Objects.requireNonNull(transport, "transport cannot be null");
        this.workspace = Objects.requireNonNull(workspace, "workspace cannot be null");
    }

    /**
     * Runs the JSON-RPC message loop until {@code exit}, clean EOF, or thread interruption.
     *
     * @return process exit code ({@code 0} after proper {@code shutdown} -> {@code exit}, {@code 1} otherwise).
     */
    public int run() throws IOException {
        while (!exited && !Thread.currentThread().isInterrupted()) {
            String raw = transport.readMessage();
            if (raw == null) {
                break;
            }
            handleRawMessage(raw);
        }
        return shutdownRequested ? 0 : 0;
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
                    sendResult(id, null);
                }
                case "exit" -> exited = true;
                case "textDocument/didOpen" -> handleDidOpen(params);
                case "textDocument/didChange" -> handleDidChange(params);
                case "textDocument/didSave" -> handleDidSave(params);
                case "textDocument/didClose" -> handleDidClose(params);
                case "textDocument/hover" -> handleHover(id, params);
                case "textDocument/definition" -> handleDefinition(id, params);
                case "textDocument/documentSymbol" -> handleDocumentSymbol(id, params);
                case "textDocument/completion" -> handleCompletion(id, params);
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
                )
        );
        Map<String, Object> result = JsonCodec.obj(
                "capabilities", capabilities,
                "serverInfo", JsonCodec.obj("name", "mar-lsp", "version", "0.1.0")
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
            publishAllDiagnostics(workspace.updateDocument(path, text));
        }
    }

    private void handleDidSave(Map<String, Object> params) throws IOException {
        if (params == null) return;
        Map<String, Object> td = JsonCodec.asObject(params.get("textDocument"));
        if (td == null) return;
        Path path = MarWorkspaceService.uriToPath(JsonCodec.asString(td.get("uri")));
        String text = JsonCodec.asString(params.get("text"));
        if (path != null) {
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
            publishAllDiagnostics(workspace.closeDocument(path));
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

    private void publishAllDiagnostics(Map<Path, List<FrontendIssue>> byFile) throws IOException {
        for (var entry : byFile.entrySet()) {
            List<Map<String, Object>> lspDiags = new ArrayList<>();
            for (FrontendIssue issue : entry.getValue()) {
                lspDiags.add(JsonCodec.obj(
                        "range", MarWorkspaceService.toLspRange(issue.pos(), 1),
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

    private void sendResult(Object id, Object result) throws IOException {
        Map<String, Object> resp = JsonCodec.obj("jsonrpc", "2.0", "id", id, "result", result);
        transport.writeMessage(JsonCodec.stringify(resp));
    }

    private void sendError(Object id, int code, String message) throws IOException {
        Map<String, Object> resp = JsonCodec.obj(
                "jsonrpc", "2.0",
                "id", id,
                "error", JsonCodec.obj("code", code, "message", message)
        );
        transport.writeMessage(JsonCodec.stringify(resp));
    }

    private void sendNotification(String method, Map<String, Object> params) throws IOException {
        Map<String, Object> notif = JsonCodec.obj("jsonrpc", "2.0", "method", method, "params", params);
        transport.writeMessage(JsonCodec.stringify(notif));
    }
}
