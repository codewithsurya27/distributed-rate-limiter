package dev.ratelimit.core.redis;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One TCP connection speaking RESP2, the Redis wire protocol. Not thread-safe: the pool hands each connection to
 * one caller at a time.
 *
 * <p>Replies map to Java types: simple strings and bulk strings to {@link String}, integers to {@link Long}, arrays
 * to {@link List}, nulls to {@code null}. An error inside an array is kept as a {@link RedisErrorException} value;
 * a top-level error is thrown.
 */
final class RespConnection implements AutoCloseable {

    private static final byte[] CRLF = {'\r', '\n'};

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream(64);

    RespConnection(String host, int port, int connectTimeoutMillis, int readTimeoutMillis) throws IOException {
        socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMillis);
            socket.setSoTimeout(readTimeoutMillis);
            in = new BufferedInputStream(socket.getInputStream(), 8192);
            out = new BufferedOutputStream(socket.getOutputStream(), 8192);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** Sends one command and reads its reply. */
    Object command(String... args) throws IOException {
        write(args);
        Object reply = read();
        if (reply instanceof RedisErrorException error) throw error;
        return reply;
    }

    private void write(String... args) throws IOException {
        out.write('*');
        out.write(Integer.toString(args.length).getBytes(StandardCharsets.US_ASCII));
        out.write(CRLF);
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            out.write('$');
            out.write(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
            out.write(CRLF);
            out.write(bytes);
            out.write(CRLF);
        }
        out.flush();
    }

    private Object read() throws IOException {
        int type = in.read();
        if (type == -1) throw new EOFException("Redis closed the connection");
        String line = readLine();
        return switch (type) {
            case '+' -> line;
            case '-' -> new RedisErrorException(line);
            case ':' -> Long.parseLong(line);
            case '$' -> readBulk(Integer.parseInt(line));
            case '*' -> readArray(Integer.parseInt(line));
            default -> throw new IOException("Unexpected reply type '" + (char) type + "'");
        };
    }

    private String readBulk(int length) throws IOException {
        if (length < 0) return null;
        byte[] data = in.readNBytes(length);
        if (data.length != length) throw new EOFException("Redis closed the connection mid-reply");
        if (in.read() != '\r' || in.read() != '\n') throw new IOException("Malformed bulk string");
        return new String(data, StandardCharsets.UTF_8);
    }

    private List<Object> readArray(int count) throws IOException {
        if (count < 0) return null;
        List<Object> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) items.add(read());
        return items;
    }

    private String readLine() throws IOException {
        lineBuffer.reset();
        while (true) {
            int b = in.read();
            if (b == -1) throw new EOFException("Redis closed the connection mid-reply");
            if (b == '\r') {
                if (in.read() != '\n') throw new IOException("Malformed line ending");
                return lineBuffer.toString(StandardCharsets.UTF_8);
            }
            lineBuffer.write(b);
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }
}
