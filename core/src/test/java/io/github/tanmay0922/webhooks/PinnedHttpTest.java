package io.github.tanmay0922.webhooks;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Talks to raw sockets and real certificates. No database needed. */
class PinnedHttpTest {
    @TempDir
    Path dir;

    /** Everything resolves to this machine, whatever the name. */
    private static final UrlPolicy LOCAL =
            new UrlPolicy(true, host -> new InetAddress[] {InetAddress.getLoopbackAddress()});

    private static Result send(String url, UrlPolicy policy, SSLContext tls, Duration timeout) throws Exception {
        try (HttpSender sender = new HttpSender(policy, timeout, tls)) {
            return sender.send(new Store.Claim(1, 1, 1, UUID.randomUUID(), UUID.randomUUID(), URI.create(url), null,
                    null, "msg_1", "a.b", Instant.now(), "{}"), List.of(Signer.newSecret()));
        }
    }

    private interface Script {
        void run(Socket socket) throws Exception;
    }

    /** Accepts one connection, reads the request, then follows the script. */
    private static Result against(Duration timeout, Script script) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    String seen = "";
                    while (!seen.endsWith("\"data\":{}}")) {
                        seen += (char) in.read();
                    }
                    script.run(s);
                } catch (Exception e) {
                    // The client hung up, which some tests want.
                }
            });
            return send("http://shop.test:" + server.getLocalPort() + "/hooks?x=1", LOCAL, null, timeout);
        }
    }

    private static Script text(String reply) {
        return s -> s.getOutputStream().write(reply.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void readsOrdinaryChunkedAndInterimReplies() throws Exception {
        Result r = against(SECOND, text("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nokEXTRA"));
        assertEquals("ok", r.response());
        r = against(SECOND, text("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 503\r\nRetry-After: 9\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2;x=y\r\nde\r\n0\r\n\r\n"));
        assertEquals(503, r.statusCode());
        assertEquals("abcde", r.response());
        assertEquals(Duration.ofSeconds(9), r.retryAfter());
        assertEquals("The receiver replied 503. The receiver's app is probably down or restarting", r.detail());
    }

    @Test
    void explainsBrokenReplies() throws Exception {
        assertEquals("shop.test closed the connection without replying", against(SECOND, s -> { }).detail());
        assertEquals("shop.test answered, but not with a valid HTTP reply", against(SECOND, text("SSH-2.0-x\r\n")).detail());
        assertEquals("shop.test answered, but not with a valid HTTP reply",
                against(SECOND, text("HTTP/1.1 200 OK\r\nX: " + "a".repeat(40_000))).detail());
        assertEquals("shop.test refused the connection. Its server is probably not running",
                send("http://shop.test:1/", LOCAL, null, SECOND).detail());
        UrlPolicy unknown = new UrlPolicy(true, h -> {
            throw new java.net.UnknownHostException(h);
        });
        assertEquals("The host shop.test could not be found", send("http://shop.test/", unknown, null, SECOND).detail());
    }

    @Test
    void headersThatTrickleInForeverHitTheTimeLimit() throws Exception {
        long start = System.nanoTime();
        Result r = against(SECOND, s -> {
            for (int i = 0; i < 200; i++) {
                s.getOutputStream().write('H');
                Thread.sleep(50);
            }
        });
        assertEquals("No reply within 1 second", r.detail());
        assertTrue(System.nanoTime() - start < Duration.ofMillis(1_500).toNanos());
    }

    @Test
    void aSlowNameLookupHitsTheTimeLimit() throws Exception {
        UrlPolicy slow = new UrlPolicy(true, h -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        Result r = send("http://shop.test/", slow, null, SECOND);
        assertEquals("Looking up shop.test took longer than 1 second", r.detail());
    }

    @Test
    void triesTheNextAddressWhenOneIsDown() throws Exception {
        try (Receiver r = new Receiver(Receiver.status(200))) {
            UrlPolicy two = new UrlPolicy(true, h -> new InetAddress[] {InetAddress.getByName("127.0.0.77"),
                    InetAddress.getLoopbackAddress()});
            assertEquals(Result.Outcome.DELIVERED,
                    send("http://shop.test:" + r.url("/").getPort() + "/", two, null, SECOND).outcome());
        }
    }

    @Test
    void certificatesAreCheckedAgainstTheHostName() throws Exception {
        Duration time = Duration.ofSeconds(5);
        KeyStore good = certificate("good", "shop.test", "-startdate", "-1d");
        assertEquals(Result.Outcome.DELIVERED, overTls(good, "shop.test", trust(good), time).outcome());
        assertEquals("The security certificate does not belong to other.test",
                overTls(good, "other.test", trust(good), time).detail());
        assertTrue(overTls(good, "shop.test", null, time).detail().contains("not from a trusted authority"));
        KeyStore old = certificate("old", "shop.test", "-startdate", "-400d");
        String detail = overTls(old, "shop.test", trust(old), time).detail();
        assertTrue(detail.startsWith("The security certificate of shop.test has expired (NotAfter:"), detail);
    }

    private static Result overTls(KeyStore server, String host, SSLContext client, Duration timeout) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(server, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        HttpsServer https = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 5);
        https.setHttpsConfigurator(new HttpsConfigurator(context));
        https.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        https.start();
        try {
            return send("https://" + host + ":" + https.getAddress().getPort() + "/", LOCAL, client, timeout);
        } finally {
            https.stop(0);
        }
    }

    private static SSLContext trust(KeyStore server) throws Exception {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("ca", server.getCertificate("ca"));
        TrustManagerFactory t = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        t.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, t.getTrustManagers(), null);
        return context;
    }

    private KeyStore certificate(String file, String host, String... extra) throws Exception {
        Path store = dir.resolve(file + ".p12");
        keytool(store, List.of("-alias", "ca", "-dname", "CN=Test CA", "-ext", "bc:c", "-validity", "3650",
                "-startdate", "-500d"));
        List<String> leaf = new java.util.ArrayList<>(List.of("-alias", "k", "-signer", "ca", "-dname", "CN=" + host,
                "-ext", "san=dns:" + host, "-validity", "90"));
        leaf.addAll(List.of(extra));
        keytool(store, leaf);
        KeyStore loaded = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            loaded.load(in, "changeit".toCharArray());
        }
        return loaded;
    }

    private static void keytool(Path store, List<String> options) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of(System.getProperty("java.home") + "/bin/keytool",
                "-genkeypair", "-keyalg", "EC", "-storetype", "PKCS12", "-storepass", "changeit",
                "-keystore", store.toString()));
        command.addAll(options);
        assertEquals(0, new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor());
    }
}
