package io.github.tanmay0922.webhooks.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.github.tanmay0922.webhooks.Dispatcher;
import io.github.tanmay0922.webhooks.Endpoint;
import io.github.tanmay0922.webhooks.RetryPolicy;
import io.github.tanmay0922.webhooks.SecretCipher;
import io.github.tanmay0922.webhooks.UrlPolicy;
import io.github.tanmay0922.webhooks.WebhookAdmin;
import io.github.tanmay0922.webhooks.Webhooks;
import io.github.tanmay0922.webhooks.admin.JdkAdminHandler;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A payment app, and one customer whose server you can break from the page. For local use only. */
public final class Demo {
    private static final int APP_PORT = 8080;
    private static final int CUSTOMER_PORT = 8081;

    private final HikariDataSource db = new HikariDataSource();
    private final AtomicInteger nextPayment = new AtomicInteger();
    private final Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicInteger repeats = new AtomicInteger();
    private volatile String mood = "working";
    private Webhooks webhooks;
    private Dispatcher dispatcher;

    public static void main(String[] args) throws Exception {
        new Demo().run();
    }

    private void run() throws Exception {
        db.setJdbcUrl(System.getenv("DEMO_DB_URL"));
        try (Connection c = db.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS webhook_attempt, webhook_delivery, webhook_event, webhook_endpoint, payment");
            s.execute("CREATE TABLE payment (id int PRIMARY KEY, amount int NOT NULL)");
        }
        // Both choices here are for a demo. A real app uses a secret random key and publicHttpsOnly().
        SecretCipher cipher = new SecretCipher("demo-key-demo-key-demo-key-demo!".getBytes(StandardCharsets.UTF_8));
        UrlPolicy urls = UrlPolicy.unsafeAllowAll();
        webhooks = new Webhooks(db, cipher, urls);
        webhooks.createSchema();
        Endpoint store = webhooks.registerEndpoint("Bluebird Books", URI.create("http://127.0.0.1:" + CUSTOMER_PORT + "/hooks"), Set.of());
        dispatcher = new Dispatcher(db, cipher, urls, Dispatcher.Options.defaults().withTimeout(Duration.ofSeconds(3))
                // Quick retries, so you do not have to wait hours to see one.
                .withRetries(new RetryPolicy(Collections.nCopies(7, Duration.ofSeconds(4)), Duration.ofMinutes(1))));
        dispatcher.start();
        Runtime.getRuntime().addShutdownHook(new Thread(dispatcher::close));

        HttpServer customer = server(CUSTOMER_PORT);
        customer.createContext("/hooks", this::customerReceives);
        customer.start();
        HttpServer app = server(APP_PORT);
        app.createContext("/", this::page);
        app.createContext("/pay", this::pay);
        app.createContext("/customer", this::changeMood);
        app.createContext("/status", this::status);
        // Only this computer can reach the demo, so everyone may enter.
        app.createContext("/webhooks/", new JdkAdminHandler(new WebhookAdmin(db, cipher, urls), x -> true));
        app.start();
        System.out.println("\nOpen http://localhost:" + APP_PORT + "   (Ctrl+C stops the demo)\nCustomer: " + store.owner() + "\n");
    }

    private static HttpServer server(int port) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 200);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        return s;
    }

    /** The part a real app would have: save the payment and publish the webhook in one transaction. */
    private void takePayment(boolean thenFail) throws SQLException {
        int id = nextPayment.incrementAndGet();
        try (Connection tx = db.getConnection()) {
            tx.setAutoCommit(false);
            try (var s = tx.prepareStatement("INSERT INTO payment VALUES (?, ?)")) {
                s.setInt(1, id);
                s.setInt(2, 499);
                s.executeUpdate();
            }
            webhooks.publish(tx, "Bluebird Books", "payment.succeeded",
                    "{\"payment\":" + id + ",\"amount\":499,\"currency\":\"INR\"}", "payment-" + id);
            if (thenFail) {
                tx.rollback();
                return;
            }
            tx.commit();
        }
        dispatcher.wakeUp();
    }

    private void customerReceives(HttpExchange x) throws IOException {
        try (x) {
            x.getRequestBody().readAllBytes();
            switch (mood) {
                case "down" -> reply(x, 503, "text/plain", "restarting");
                case "slow" -> {
                    Thread.sleep(10_000);
                    reply(x, 200, "text/plain", "ok");
                }
                default -> {
                    if (!seen.add(x.getRequestHeaders().getFirst("webhook-id"))) {
                        repeats.incrementAndGet();
                    }
                    reply(x, 200, "text/plain", "ok");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void pay(HttpExchange x) throws IOException {
        try (x) {
            if (!fromOurPage(x)) {
                return;
            }
            String how = String.valueOf(x.getRequestURI().getQuery());
            int times = how.equals("100") ? 100 : 1;
            for (int i = 0; i < times; i++) {
                takePayment(how.equals("fail"));
            }
            status(x);
        } catch (SQLException e) {
            reply(x, 500, "text/plain", String.valueOf(e.getMessage()));
        }
    }

    private void changeMood(HttpExchange x) throws IOException {
        try (x) {
            String wanted = String.valueOf(x.getRequestURI().getQuery());
            if (fromOurPage(x) && Set.of("working", "down", "slow").contains(wanted)) {
                mood = wanted;
                status(x);
            }
        }
    }

    private static boolean fromOurPage(HttpExchange x) throws IOException {
        if (x.getRequestMethod().equals("POST") && x.getRequestHeaders().containsKey("X-Demo")) {
            return true;
        }
        reply(x, 403, "text/plain", "Use the page");
        return false;
    }

    private void status(HttpExchange x) throws IOException {
        try (x; Connection c = db.getConnection(); var s = c.createStatement(); var r = s.executeQuery("""
                SELECT (SELECT count(*) FROM payment),
                       (SELECT count(*) FROM webhook_delivery WHERE state IN ('pending', 'sending')),
                       (SELECT count(*) FROM webhook_delivery WHERE state = 'dead')""")) {
            r.next();
            reply(x, 200, "application/json", ("{\"payments\":%d,\"waiting\":%d,\"dead\":%d,\"received\":%d,"
                    + "\"repeats\":%d,\"mood\":\"%s\"}").formatted(r.getInt(1), r.getInt(2), r.getInt(3), seen.size(),
                    repeats.get(), mood));
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    private void page(HttpExchange x) throws IOException {
        try (x; var in = Demo.class.getResourceAsStream("demo.html")) {
            if (x.getRequestURI().getPath().equals("/")) {
                reply(x, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } else {
                reply(x, 404, "text/plain", "Nothing here");
            }
        }
    }

    private static void reply(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(code, bytes.length);
        x.getResponseBody().write(bytes);
    }
}
