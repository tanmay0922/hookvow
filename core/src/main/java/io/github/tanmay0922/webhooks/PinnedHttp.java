package io.github.tanmay0922.webhooks;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * A deliberately small HTTP/1.1 client that can only do one thing: POST to an address chosen by the caller.
 *
 * <p>The JDK's own client looks the name up again when it connects, which would undo the internal address
 * check. This one connects to exactly the address it is given, while still checking the certificate
 * against the host name. It never follows redirects and never reuses a connection.
 */
final class PinnedHttp implements AutoCloseable {
    record Reply(int status, String retryAfter, String body) {}

    private static final int MAX_HEAD_BYTES = 32 * 1024;
    private static final int MAX_BODY_BYTES = 2048;
    private static final long BODY_WAIT = TimeUnit.SECONDS.toNanos(1);
    private final SSLContext tls;
    private final ScheduledExecutorService alarm = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("webhook-timeouts").daemon().factory());

    PinnedHttp(SSLContext tls) {
        try {
            this.tls = tls != null ? tls : SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new WebhookException("This Java installation has no TLS support", e);
        }
    }

    /** @param deadline a {@link System#nanoTime()} value; covers connecting, TLS, sending and the reply */
    Reply post(URI url, InetAddress[] addresses, Map<String, String> headers, String body, long deadline)
            throws IOException {
        boolean secure = "https".equalsIgnoreCase(url.getScheme());
        int port = url.getPort() != -1 ? url.getPort() : secure ? 443 : 80;
        try (Socket raw = connect(addresses, port, deadline)) {
            // Socket timeouts only limit a single read. A receiver sending one byte at a time would never
            // hit them, so an alarm closes the connection when the whole request has taken too long.
            ScheduledFuture<?> tooLate = alarm.schedule(() -> closeQuietly(raw), deadline - System.nanoTime(),
                    TimeUnit.NANOSECONDS);
            try {
                Socket socket = secure ? startTls(raw, url.getHost(), port) : raw;
                IOException sendFailed = null;
                try {
                    send(socket.getOutputStream(), url, headers, body.getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    sendFailed = e;   // some servers reply early, for example 413, and stop reading
                }
                try {
                    return read(socket, deadline);
                } catch (IOException e) {
                    throw sendFailed != null ? sendFailed : e;
                }
            } finally {
                tooLate.cancel(false);
            }
        }
    }

    private static Socket connect(InetAddress[] addresses, int port, long deadline) throws IOException {
        IOException last = null;
        for (int i = 0; i < addresses.length; i++) {
            // Share the time that is left, so one dead address cannot use up all of it.
            long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()) / (addresses.length - i);
            if (millis <= 0) {
                break;
            }
            Socket socket = new Socket(Proxy.NO_PROXY);
            try {
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(addresses[i], port), (int) Math.min(millis, Integer.MAX_VALUE));
                return socket;
            } catch (IOException e) {
                closeQuietly(socket);
                last = e;
            }
        }
        throw last != null ? last : new java.net.SocketTimeoutException("connect timed out");
    }

    private SSLSocket startTls(Socket raw, String host, int port) throws IOException {
        String name = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(raw, name, port, true);
        SSLParameters p = socket.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");   // off by default on raw sockets
        socket.setSSLParameters(p);
        socket.startHandshake();
        return socket;
    }

    private static void send(OutputStream out, URI url, Map<String, String> headers, byte[] body) throws IOException {
        URI ascii = URI.create(url.toASCIIString());
        String path = ascii.getRawPath() == null || ascii.getRawPath().isEmpty() ? "/" : ascii.getRawPath();
        StringBuilder head = new StringBuilder("POST ").append(path);
        if (ascii.getRawQuery() != null) {
            head.append('?').append(ascii.getRawQuery());
        }
        head.append(" HTTP/1.1\r\nHost: ").append(ascii.getHost());
        if (ascii.getPort() != -1) {
            head.append(':').append(ascii.getPort());
        }
        head.append("\r\nContent-Type: application/json\r\nContent-Length: ").append(body.length)
                .append("\r\nUser-Agent: webhooks-java/0.1\r\nConnection: close\r\n");
        headers.forEach((k, v) -> head.append(k).append(": ").append(v).append("\r\n"));
        byte[] start = head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[start.length + body.length];
        System.arraycopy(start, 0, all, 0, start.length);
        System.arraycopy(body, 0, all, start.length, body.length);
        out.write(all);
        out.flush();
    }

    private static Reply read(Socket socket, long deadline) throws IOException {
        InputStream in = new java.io.BufferedInputStream(socket.getInputStream(), 4096);
        int[] budget = {MAX_HEAD_BYTES};
        int status;
        long length;
        boolean chunked;
        String retryAfter;
        do {   // skip "100 Continue" style replies that come before the real one
            status = parseStatus(line(in, budget));
            length = Long.MAX_VALUE;
            chunked = false;
            retryAfter = null;
            for (String h = line(in, budget); !h.isEmpty(); h = line(in, budget)) {
                int colon = h.indexOf(':');
                if (colon < 1) {
                    continue;
                }
                String value = h.substring(colon + 1).trim();
                switch (h.substring(0, colon).toLowerCase(java.util.Locale.ROOT)) {
                    case "retry-after" -> retryAfter = value;
                    case "transfer-encoding" -> chunked = value.toLowerCase(java.util.Locale.ROOT).contains("chunked");
                    case "content-length" -> length = value.matches("\\d{1,18}") ? Long.parseLong(value) : 0;
                    default -> { }
                }
            }
        } while (status < 200);
        if (status == 204 || status == 304) {
            length = 0;
        }
        return new Reply(status, retryAfter, body(socket, in, length, chunked, deadline));
    }

    private static int parseStatus(String line) throws IOException {
        if (!line.matches("HTTP/1\\.[01] [1-9]\\d\\d( .*)?")) {
            throw new NotHttpException();
        }
        return Integer.parseInt(line.substring(9, 12));
    }

    private static String line(InputStream in, int[] budget) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new EOFException();
            }
            if (--budget[0] < 0) {
                throw new NotHttpException();
            }
            if (b == '\n') {
                return out.toString(StandardCharsets.ISO_8859_1).stripTrailing();
            }
            out.write(b);
        }
    }

    /**
     * Keeps the start of the reply for people to read later. The status already decided the result, so a slow,
     * endless or broken body is simply cut short.
     */
    private static String body(Socket socket, InputStream in, long length, boolean chunked, long deadline) {
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        long stop = Math.min(deadline, System.nanoTime() + BODY_WAIT);
        byte[] buffer = new byte[1024];
        try {
            long left = chunked ? 0 : length;
            while (kept.size() < MAX_BODY_BYTES) {
                long millis = TimeUnit.NANOSECONDS.toMillis(stop - System.nanoTime());
                if (millis <= 0) {
                    break;
                }
                socket.setSoTimeout((int) millis);
                if (left == 0) {
                    if (!chunked) {
                        break;
                    }
                    String size = line(in, new int[] {200});
                    if (size.isEmpty()) {
                        size = line(in, new int[] {200});   // the line break that ends the previous chunk
                    }
                    left = Long.parseLong(size.split(";", 2)[0].trim(), 16);
                    if (left <= 0) {
                        break;
                    }
                }
                int n = in.read(buffer, 0, (int) Math.min(left, Math.min(buffer.length, MAX_BODY_BYTES - kept.size())));
                if (n == -1) {
                    break;
                }
                kept.write(buffer, 0, n);
                left -= n;
            }
        } catch (IOException | NumberFormatException cutShort) {
            // Keep what arrived.
        }
        return kept.toString(StandardCharsets.UTF_8).replace("\0", "");   // Postgres text cannot hold NUL
    }

    static final class NotHttpException extends IOException {
        private static final long serialVersionUID = 1;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing left to do.
        }
    }

    @Override
    public void close() {
        alarm.shutdownNow();
    }
}
