package com.mar.compiler.lsp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;

/**
 * Interruptible NIO TCP socket implementation of {@link LspTransport} backed by a non-blocking
 * {@link SocketChannel} and {@link Selector}.
 */
public final class NioSocketLspTransport implements LspTransport {

    private final SocketChannel channel;
    private final Selector readSelector;
    private final ByteBuffer readBuf = ByteBuffer.allocate(8192);
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(8192);
    private final Object writeLock = new Object();
    private volatile boolean closed = false;

    public NioSocketLspTransport(SocketChannel channel) throws IOException {
        this.channel = Objects.requireNonNull(channel, "channel cannot be null");
        this.channel.configureBlocking(false);
        this.readSelector = Selector.open();
        this.channel.register(this.readSelector, SelectionKey.OP_READ);
    }

    public static NioSocketLspTransport connect(String host, int port) throws IOException {
        SocketChannel ch = SocketChannel.open();
        ch.connect(new InetSocketAddress(host, port));
        return new NioSocketLspTransport(ch);
    }

    @Override
    public String readMessage() throws IOException {
        while (!closed && !Thread.currentThread().isInterrupted()) {
            String extracted = tryExtractFramedMessage();
            if (extracted != null) {
                return extracted;
            }
            try {
                readSelector.select(150);
            } catch (ClosedSelectorException e) {
                return null;
            }
            if (closed || Thread.currentThread().isInterrupted()) {
                return null;
            }
            if (!readSelector.selectedKeys().isEmpty()) {
                readSelector.selectedKeys().clear();
                readBuf.clear();
                int n;
                try {
                    n = channel.read(readBuf);
                } catch (ClosedChannelException e) {
                    return null;
                }
                if (n < 0) {
                    return null;
                }
                if (n > 0) {
                    pending.write(readBuf.array(), 0, n);
                }
            }
        }
        return null;
    }

    private String tryExtractFramedMessage() throws IOException {
        byte[] data = pending.toByteArray();
        int headerEnd = findHeaderEnd(data);
        if (headerEnd < 0) {
            return null;
        }
        String headers = new String(data, 0, headerEnd, StandardCharsets.US_ASCII);
        int contentLength = -1;
        for (String line : headers.split("\r?\n")) {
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
            throw new IOException("Missing Content-Length header in LSP socket message.");
        }
        int bodyStart = headerEnd + 4;
        if (data.length < bodyStart + contentLength) {
            return null;
        }
        String message = new String(data, bodyStart, contentLength, StandardCharsets.UTF_8);
        int remaining = data.length - (bodyStart + contentLength);
        pending.reset();
        if (remaining > 0) {
            pending.write(data, bodyStart + contentLength, remaining);
        }
        return message;
    }

    private static int findHeaderEnd(byte[] data) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void writeMessage(String jsonPayload) throws IOException {
        if (closed) {
            return;
        }
        byte[] body = jsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buf = ByteBuffer.allocate(header.length + body.length);
        buf.put(header);
        buf.put(body);
        buf.flip();
        synchronized (writeLock) {
            while (buf.hasRemaining() && !closed) {
                int written = channel.write(buf);
                if (written == 0) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        try {
            readSelector.wakeup();
            readSelector.close();
        } finally {
            channel.close();
        }
    }

    public static final class Listener implements AutoCloseable {
        private final ServerSocketChannel serverChannel;
        private final Selector acceptSelector;
        private volatile boolean closed = false;

        public Listener(int port) throws IOException {
            this.serverChannel = ServerSocketChannel.open();
            this.serverChannel.configureBlocking(false);
            this.serverChannel.bind(new InetSocketAddress("127.0.0.1", port));
            this.acceptSelector = Selector.open();
            this.serverChannel.register(this.acceptSelector, SelectionKey.OP_ACCEPT);
        }

        public int boundPort() throws IOException {
            return ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();
        }

        public NioSocketLspTransport accept() throws IOException {
            while (!closed && !Thread.currentThread().isInterrupted()) {
                try {
                    acceptSelector.select(150);
                } catch (ClosedSelectorException e) {
                    return null;
                }
                if (closed || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                if (!acceptSelector.selectedKeys().isEmpty()) {
                    acceptSelector.selectedKeys().clear();
                    SocketChannel client = serverChannel.accept();
                    if (client != null) {
                        return new NioSocketLspTransport(client);
                    }
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            try {
                acceptSelector.wakeup();
                acceptSelector.close();
            } finally {
                serverChannel.close();
            }
        }
    }
}
