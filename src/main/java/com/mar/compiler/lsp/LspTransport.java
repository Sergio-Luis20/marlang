package com.mar.compiler.lsp;

import java.io.IOException;

/**
 * Transport abstraction shared by stdio ({@link StdioLspTransport}) and interruptible NIO TCP socket
 * ({@link NioSocketLspTransport}) LSP endpoints.
 */
public interface LspTransport extends AutoCloseable {

    String readMessage() throws IOException;

    void writeMessage(String jsonPayload) throws IOException;

    @Override
    void close() throws IOException;
}
