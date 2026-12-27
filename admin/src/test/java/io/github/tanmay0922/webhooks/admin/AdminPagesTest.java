package io.github.tanmay0922.webhooks.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.tanmay0922.webhooks.SecretCipher;
import io.github.tanmay0922.webhooks.UrlPolicy;
import io.github.tanmay0922.webhooks.WebhookAdmin;
import io.github.tanmay0922.webhooks.Webhooks;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

class AdminPagesTest {
    private WebhookAdmin admin;
    private AdminPages pages;
    private String endpoint;

    @BeforeEach
    void setUp() throws Exception {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv("TEST_DB_URL"));
        SecretCipher cipher = new SecretCipher(new byte[32]);
        Webhooks webhooks = new Webhooks(ds, cipher, UrlPolicy.unsafeAllowAll());
        try (Connection c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS webhook_attempt, webhook_delivery, webhook_event, webhook_endpoint");
            webhooks.createSchema();
            endpoint = webhooks.registerEndpoint("shop \"A\" <b>", URI.create("http://127.0.0.1:1/x"), Set.of()).id().toString();
            c.setAutoCommit(false);
            for (int i = 0; i < 51; i++) {
                webhooks.publish(c, "shop \"A\" <b>", "a.b", "{\"n\":\"line\\nbreak\"}", null);
            }
            s.execute("UPDATE webhook_delivery SET state = 'dead', last_error = E'tab\\there' WHERE id = 1");
            c.commit();
        }
        admin = new WebhookAdmin(ds, cipher, UrlPolicy.unsafeAllowAll());
        pages = new AdminPages(admin);
    }

    private String body(String method, String path, Map<String, String> query, int status) {
        AdminPages.Response r = pages.handle(method, path, query, true);
        String text = new String(r.body(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(status, r.status(), text);
        return text;
    }

    @Test
    void listsFiltersAndPages() {
        String endpoints = body("GET", "/api/endpoints", Map.of(), 200);
        assertTrue(endpoints.contains("\"owner\":\"shop \\\"A\\\" <b>\"") && endpoints.contains("\"dead\":1"), endpoints);
        assertFalse(endpoints.contains("whsec") || endpoints.contains("secret"), "secrets never leave through the page");
        assertEquals(50, body("GET", "/api/deliveries", Map.of(), 200).split("\"eventId\"").length - 1);
        assertEquals(1, body("GET", "/api/deliveries", Map.of("before", "2"), 200).split("\"eventId\"").length - 1);
        String dead = body("GET", "/api/deliveries", Map.of("state", "dead", "endpoint", endpoint), 200);
        assertTrue(dead.contains("tab\\u0009here"), dead);
        assertTrue(body("GET", "/api/deliveries/1", Map.of(), 200).contains("\\\\n"));
    }

    @Test
    void badRequestsGetPlainAnswers() {
        body("GET", "/api/deliveries", Map.of("state", "dead' OR 1=1"), 400);
        body("GET", "/api/deliveries", Map.of("endpoint", "nope"), 400);
        body("GET", "/api/deliveries/abc", Map.of(), 400);
        body("GET", "/api/deliveries/999", Map.of(), 404);
        body("GET", "/../schema.sql", Map.of(), 404);
        body("DELETE", "/api/endpoints", Map.of(), 405);
    }

    @Test
    void changesNeedTheHeaderAndReportConflicts() {
        String replay = "/api/deliveries/1/replay";
        assertEquals(403, pages.handle("POST", replay, Map.of(), false).status());
        assertEquals("dead", admin.delivery(1).orElseThrow().delivery().state());
        body("POST", replay, Map.of(), 200);
        body("POST", replay, Map.of(), 409);
        body("POST", "/api/endpoints/" + endpoint + "/pause", Map.of(), 200);
        body("POST", "/api/endpoints/" + endpoint + "/pause", Map.of(), 409);
        body("POST", "/api/endpoints/" + endpoint + "/resume", Map.of(), 200);
        assertTrue(body("POST", "/api/endpoints/" + endpoint + "/replay-dead", Map.of(), 200).contains("0 deliveries"));
    }

    @Test
    void theWebServerAdapterAsksForAccessFirst() throws Exception {
        assertThrows(NullPointerException.class, () -> new JdkAdminHandler(admin, null));
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 5);
        server.createContext("/hooks/", new JdkAdminHandler(admin, x -> "yes".equals(x.getRequestHeaders().getFirst("let-me-in"))));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest.Builder get = HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hooks/api/endpoints"));
            assertEquals(403, client.send(get.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            var ok = client.send(get.header("let-me-in", "yes").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertTrue(ok.headers().firstValue("content-security-policy").orElse("").contains("default-src 'self'"));
        } finally {
            server.stop(0);
        }
    }
}
