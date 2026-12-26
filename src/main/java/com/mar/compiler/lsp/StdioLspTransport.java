package com.mar.compiler.lsp;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

/**
 * Standard LSP transport using {@code stdin}/{@code stdout} (or any {@link InputStream}/{@link OutputStream} pair)
 * with RFC-compliant {@code Content-Length} framing.
 */
public final class StdioLspTransport implements LspTransport {

    private final BufferedInputStream in;
    private final OutputStream out;
    private final boolean closeUnderlying;
    private final Object writeLock = new Object();
    private volatile boolean closed = false;

    public StdioLspTransport() {
        this(System.in, System.out, false);
    }

    public StdioLspTransport(InputStream in, OutputStream out, boolean closeUnderlying) {
        this.in = new BufferedInputStream(Objects.requireNonNull(in, "in cannot be null"));
        this.out = Objects.requireNonNull(out, "out cannot be null");
        this.closeUnderlying = closeUnderlying;
    }

    @Override
    public String readMessage() throws IOException {
        if (closed) {
            return null;
        }
        int contentLength = -1;
        while (true) {
            String line = readHeaderLine();
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                if ("content-length".equals(name)) {
                    try {
                        contentLength = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        throw new IOException("Invalid Content-Length header: " + value, e);
                    }
                }
            }
        }
        if (contentLength < 0) {
            throw new IOException("Missing Content-Length header in LSP message.");
        }
        byte[] body = new byte[contentLength];
        int offset = 0;
        while (offset < contentLength) {
            int n = in.read(body, offset, contentLength - offset);
            if (n < 0) {
                return null;
            }
            offset += n;
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    private String readHeaderLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        boolean sawAny = false;
        while ((b = in.read()) != -1) {
            sawAny = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
        }
        if (!sawAny) {
            return null;
        }
        return buf.toString(StandardCharsets.US_ASCII);
    }

    @Override
    public void writeMessage(String jsonPayload) throws IOException {
        if (closed) {
            return;
        }
        byte[] body = jsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            out.write(header);
            out.write(body);
            out.flush();
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        if (closeUnderlying) {
            try {
                in.close();
            } finally {
                out.close();
            }
        }
    }
}
