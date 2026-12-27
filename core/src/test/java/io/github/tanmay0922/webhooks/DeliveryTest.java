package io.github.tanmay0922.webhooks;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeliveryTest {
    private static final Duration LIMIT = Duration.ofSeconds(20);
    private final List<AutoCloseable> open = new ArrayList<>();
    private HikariDataSource ds;
    private Webhooks webhooks;

    @BeforeEach
    void setUp() throws SQLException {
        ds = Db.open(20);
        Db.reset(ds);
        webhooks = new Webhooks(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : open.reversed()) {
            c.close();
        }
        ds.close();
    }

    private Receiver receiver(Receiver.Behaviour b) throws Exception {
        Receiver r = new Receiver(b);
        open.add(r);
        return r;
    }

    private Dispatcher dispatcher(Duration... waits) {
        Dispatcher d = new Dispatcher(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll(), new Dispatcher.Options(32,
                Duration.ofSeconds(1), Duration.ofSeconds(6), Duration.ofMillis(50), Duration.ofSeconds(3), Duration.ofDays(1),
                new RetryPolicy(List.of(waits), Duration.ofSeconds(3))));
        open.add(d);
        d.start();
        return d;
    }

    private String publish(String owner, String type, String json, String key) throws SQLException {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            String id = webhooks.publish(c, owner, type, json, key);
            c.commit();
            return id;
        }
    }

    private int inState(String state) {
        try {
            return Db.count(ds, "webhook_delivery WHERE state = '" + state + "'");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void deliversASignedEventOnlyToMatchingEndpoints() throws Exception {
        Receiver r = receiver(Receiver.status(204));
        Endpoint all = webhooks.registerEndpoint("shop", r.url("/all"), Set.of());
        webhooks.registerEndpoint("shop", r.url("/refunds"), Set.of("payment.refunded"));
        webhooks.registerEndpoint("other", r.url("/other"), Set.of());
        String id = publish("shop", "payment.succeeded", "{\"amount\": 1999, \"note\":\"₹ ok\"}", null);
        dispatcher();
        Db.await("delivery", LIMIT, () -> inState("delivered") == 1);
        assertEquals(1, r.requests.size());
        Receiver.Request got = r.requests.getFirst();
        assertEquals("/all", got.path());
        assertEquals(id, got.id());
        assertTrue(got.body().startsWith("{\"type\":\"payment.succeeded\",\"timestamp\":\""), got.body());
        assertTrue(got.body().endsWith("\"data\":{\"amount\": 1999, \"note\":\"₹ ok\"}}"), got.body());
        assertEquals(Signer.sign(all.secret(), id, Long.parseLong(got.timestamp()), got.body()), got.signature());
    }

    @Test
    void aRolledBackPaymentSendsNothing() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            c.createStatement().execute("INSERT INTO payment VALUES (1)");
            webhooks.publish(c, "shop", "payment.succeeded", "{}", null);
            c.rollback();
        }
        dispatcher();
        Thread.sleep(500);
        assertEquals(0, r.total.get());
        assertEquals(0, Db.count(ds, "webhook_event"));
        assertEquals(0, Db.count(ds, "payment"));
    }

    @Test
    void publishingOutsideATransactionOrWithBadJsonIsRefused() throws Exception {
        try (Connection c = ds.getConnection()) {
            assertThrows(IllegalStateException.class, () -> webhooks.publish(c, "shop", "a.b", "{}", null));
        }
        assertThrows(WebhookException.class, () -> publish("shop", "a.b", "{oops", null));
        assertThrows(WebhookException.class, () -> publish("shop", "a.b", "1},{\"x\":2", null));
        assertThrows(IllegalArgumentException.class, () -> publish("shop", "a\",\"b", "{}", null));
    }

    @Test
    void theSameDedupKeyCreatesOneEventEvenWhenRaced() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        Set<String> ids = java.util.concurrent.ConcurrentHashMap.newKeySet();
        inParallel(12, () -> ids.add(publish("shop", "payment.succeeded", "{}", "payment-1")));
        assertEquals(1, ids.size());
        assertEquals(1, Db.count(ds, "webhook_delivery"));
        assertNotEquals(ids.iterator().next(), publish("other", "payment.succeeded", "{}", "payment-1"));
    }

    @Test
    void retriesUntilTheReceiverRecovers() throws Exception {
        AtomicInteger n = new AtomicInteger();
        Receiver r = receiver((x, q) -> x.sendResponseHeaders(n.incrementAndGet() < 3 ? 500 : 200, -1));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        publish("shop", "a.b", "{}", null);
        dispatcher(Duration.ofMillis(300), Duration.ofMillis(300), Duration.ofMillis(300));
        Db.await("delivery", LIMIT, () -> inState("delivered") == 1);
        assertEquals(3, r.requests.size());
        assertEquals(1, r.countById.size(), "every retry keeps the same webhook-id");
        assertTrue(r.requests.get(1).atMillis() - r.requests.get(0).atMillis() >= 300);
        assertEquals("failed,failed,delivered",
                Db.one(ds, "SELECT string_agg(outcome, ',' ORDER BY number) FROM webhook_attempt"));
    }

    @Test
    void givesUpAfterTheLastAttempt() throws Exception {
        Receiver r = receiver(Receiver.status(500));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        publish("shop", "a.b", "{}", null);
        dispatcher(Duration.ofMillis(50), Duration.ofMillis(50));
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        assertEquals(3, r.total.get());
        assertEquals("The receiver replied 500. The receiver's own code failed while handling the event", Db.one(ds, "SELECT last_error FROM webhook_delivery"));
    }

    @Test
    void goneDisablesTheEndpoint() throws Exception {
        Receiver r = receiver(Receiver.status(410));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        publish("shop", "a.b", "{}", null);
        dispatcher(Duration.ofMillis(50));
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        assertEquals("disabled", Db.one(ds, "SELECT status FROM webhook_endpoint"));
        publish("shop", "a.b", "{}", null);
        assertEquals(1, Db.count(ds, "webhook_delivery"));
    }

    @Test
    void retryAfterIsRespected() throws Exception {
        AtomicInteger n = new AtomicInteger();
        Receiver r = receiver((x, q) -> {
            x.getResponseHeaders().add("Retry-After", "1");
            x.sendResponseHeaders(n.incrementAndGet() == 1 ? 429 : 200, -1);
        });
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        publish("shop", "a.b", "{}", null);
        dispatcher(Duration.ofMillis(50));
        Db.await("delivery", LIMIT, () -> inState("delivered") == 1);
        assertTrue(r.requests.get(1).atMillis() - r.requests.get(0).atMillis() >= 1_000);
    }

    @Test
    void redirectsAreNotFollowed() throws Exception {
        Receiver target = receiver(Receiver.status(200));
        Receiver r = receiver((x, q) -> {
            x.getResponseHeaders().add("Location", target.url("/internal").toString());
            x.sendResponseHeaders(307, -1);
        });
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        publish("shop", "a.b", "{}", null);
        dispatcher();
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        assertEquals(0, target.total.get());
    }

    @Test
    void endlessAndHugeRepliesDoNotHoldAWorker() throws Exception {
        Receiver trickle = receiver((x, q) -> {
            x.sendResponseHeaders(200, 0);
            for (int i = 0; i < 100; i++) {
                x.getResponseBody().write('.');
                x.getResponseBody().flush();
                Thread.sleep(100);
            }
        });
        Receiver huge = receiver((x, q) -> {
            x.sendResponseHeaders(200, 0);
            byte[] block = new byte[1 << 16];
            java.util.Arrays.fill(block, (byte) 'x');
            for (int i = 0; i < 16_000; i++) {   // 1 GB
                x.getResponseBody().write(block);
            }
        });
        webhooks.registerEndpoint("shop", trickle.url("/"), Set.of("t.x"));
        webhooks.registerEndpoint("shop", huge.url("/"), Set.of("h.x"));
        publish("shop", "t.x", "{}", null);
        publish("shop", "h.x", "{}", null);
        dispatcher();
        Db.await("both finished", LIMIT, () -> inState("dead") + inState("delivered") == 2);
        // Both said 200 before misbehaving, so both count as delivered and their replies are cut short.
        assertEquals(2, inState("delivered"));
        assertEquals("2048", Db.one(ds, "SELECT max(length(response)) FROM webhook_attempt"));
        assertTrue(Integer.parseInt(Db.one(ds, "SELECT max(duration_ms) FROM webhook_attempt")) < 1_500);
    }

    @Test
    void aBlockedAddressIsNeverContactedAtSendTime() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());   // stands in for a name that changed later
        publish("shop", "a.b", "{}", null);
        Dispatcher strict = new Dispatcher(ds, Db.CIPHER, UrlPolicy.publicHttpsOnly(), new Dispatcher.Options(4,
                Duration.ofSeconds(1), Duration.ofSeconds(6), Duration.ofMillis(50), Duration.ofSeconds(3), Duration.ofDays(1),
                new RetryPolicy(List.of(), Duration.ZERO)));
        open.add(strict);
        strict.start();
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        assertEquals(0, r.total.get());
    }

    @Test
    void aNameThatSwitchesToAnInternalAddressIsNeverFollowed() throws Exception {
        Receiver internal = receiver(Receiver.status(200));
        AtomicInteger lookups = new AtomicInteger();
        // 203.0.113.1 is reserved for documentation, so nothing answers there. The second answer is internal.
        UrlPolicy.Lookup flips = host -> new java.net.InetAddress[] {java.net.InetAddress.getByName(
                lookups.incrementAndGet() == 1 ? "203.0.113.1" : "127.0.0.1")};
        webhooks.registerEndpoint("shop", internal.url("/"), Set.of());
        Db.exec(ds, "UPDATE webhook_endpoint SET url = replace(url, '127.0.0.1', 'flips.example')");
        publish("shop", "a.b", "{}", null);
        Dispatcher strict = new Dispatcher(ds, Db.CIPHER, new UrlPolicy(false, flips), new Dispatcher.Options(4,
                Duration.ofSeconds(1), Duration.ofSeconds(6), Duration.ofMillis(50), Duration.ofSeconds(3),
                Duration.ofDays(1), new RetryPolicy(List.of(Duration.ofMillis(50)), Duration.ZERO)));
        open.add(strict);
        strict.start();
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        assertEquals(2, lookups.get(), "one lookup per attempt, so nothing can change after the check");
        assertEquals(0, internal.total.get());
        assertEquals("The URL points to an internal address (127.0.0.1)",
                Db.one(ds, "SELECT last_error FROM webhook_delivery"));
    }

    @Test
    void duringASecretChangeoverBothSecretsSign() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        Endpoint e = webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        WebhookAdmin admin = new WebhookAdmin(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
        String next = admin.changeSecret(e.id(), Duration.ofHours(1));
        String id = publish("shop", "a.b", "{}", null);
        dispatcher();
        Db.await("first", LIMIT, () -> inState("delivered") == 1);
        Receiver.Request q = r.requests.getFirst();
        long t = Long.parseLong(q.timestamp());
        assertEquals(Signer.sign(next, id, t, q.body()) + " " + Signer.sign(e.secret(), id, t, q.body()), q.signature());
        String last = admin.changeSecret(e.id(), Duration.ZERO);
        String id2 = publish("shop", "a.b", "{}", null);
        Db.await("second", LIMIT, () -> inState("delivered") == 2);
        q = r.requests.getLast();
        assertEquals(Signer.sign(last, id2, Long.parseLong(q.timestamp()), q.body()), q.signature());
    }

    @Test
    void replayGivesADeadDeliveryAFreshSetOfTries() throws Exception {
        AtomicInteger n = new AtomicInteger();
        Receiver r = receiver((x, q) -> x.sendResponseHeaders(n.incrementAndGet() <= 3 ? 500 : 200, -1));
        Endpoint e = webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        WebhookAdmin admin = new WebhookAdmin(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
        publish("shop", "a.b", "{\"n\":1}", null);
        dispatcher(Duration.ofMillis(30));
        Db.await("dead", LIMIT, () -> inState("dead") == 1);
        long id = admin.deliveries(null, "dead", null, 10).getFirst().id();
        assertTrue(admin.replay(id));
        Db.await("delivered", LIMIT, () -> inState("delivered") == 1);
        var detail = admin.delivery(id).orElseThrow();
        assertEquals(4, detail.history().size(), "2 tries, then 2 more after the replay");
        assertEquals("{\"n\":1}", detail.payload());
        assertEquals(1, r.countById.size());
        assertTrue(admin.delivery(-1).isEmpty());
        assertEquals(0, admin.replayDead(e.id()));
        assertEquals(1, admin.endpoints().getFirst().deliveredLastDay());
    }

    @Test
    void pausingQueuesAndDeletingStops() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        Endpoint e = webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        WebhookAdmin admin = new WebhookAdmin(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
        dispatcher();
        assertTrue(admin.pause(e.id()));
        publish("shop", "a.b", "{}", null);
        Thread.sleep(300);
        assertEquals(0, r.total.get());
        assertTrue(admin.resume(e.id()));
        Db.await("sent after resume", LIMIT, () -> inState("delivered") == 1);
        admin.pause(e.id());
        publish("shop", "a.b", "{}", null);
        assertTrue(admin.delete(e.id()));
        assertFalse(admin.resume(e.id()));
        assertEquals(1, inState("dead"));
        publish("shop", "a.b", "{}", null);
        assertEquals(2, Db.count(ds, "webhook_delivery"));
        assertFalse(admin.replay(admin.deliveries(e.id(), "dead", null, 1).getFirst().id()));
        assertThrows(IllegalArgumentException.class, () -> new WebhookAdmin(ds, Db.CIPHER,
                UrlPolicy.publicHttpsOnly()).changeUrl(e.id(), URI.create("https://10.0.0.1/")));
    }

    @Test
    void cleanUpRemovesOnlyOldFinishedHistory() throws Exception {
        Receiver r = receiver(Receiver.status(200));
        webhooks.registerEndpoint("shop", r.url("/"), Set.of("a.b"));
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            for (int i = 0; i < 2_504; i++) {
                webhooks.publish(c, "shop", "a.b", "{}", null);
            }
            webhooks.publish(c, "shop", "nobody.listens", "{}", null);
            c.commit();
        }
        Db.exec(ds, "UPDATE webhook_event SET created_at = now() - interval '40 days'");
        Db.exec(ds, "UPDATE webhook_delivery SET state = 'delivered', finished_at = now() - interval '40 days'");
        // Keep four: recently finished, still pending, still sending, and finished 10 days ago.
        Db.exec(ds, "UPDATE webhook_delivery SET finished_at = now() WHERE id = 1");
        Db.exec(ds, "UPDATE webhook_delivery SET state = 'pending', finished_at = NULL WHERE id = 2");
        Db.exec(ds, "UPDATE webhook_delivery SET state = 'sending', finished_at = NULL, due_at = now() + interval '1 hour' WHERE id = 3");
        Db.exec(ds, "UPDATE webhook_delivery SET finished_at = now() - interval '10 days' WHERE id = 4");
        Store store = new Store(ds);
        assertEquals(2_500, store.maintain(Duration.ofDays(30)));
        assertEquals(4, Db.count(ds, "webhook_delivery"));
        assertEquals(4, Db.count(ds, "webhook_event"));
        // An event published in a transaction that commits after the endpoint was deleted must not wait forever.
        Db.exec(ds, "UPDATE webhook_endpoint SET status = 'deleted'");
        store.maintain(Duration.ofDays(30));
        assertEquals("Endpoint deleted", Db.one(ds, "SELECT last_error FROM webhook_delivery WHERE id = 2"));
        assertEquals(1, inState("sending"), "a request in progress is left to finish");
    }

    @Test
    void tenWorkersRacingForOneDeliveryMakeOneClaim() throws Exception {
        webhooks.registerEndpoint("shop", URI.create("http://127.0.0.1:1/"), Set.of());
        Store store = new Store(ds);
        for (int round = 0; round < 50; round++) {
            publish("shop", "a.b", "{}", null);
            Db.exec(ds, "UPDATE webhook_endpoint SET max_in_flight = 1000");
            AtomicInteger claimed = new AtomicInteger();
            inParallel(10, () -> claimed.addAndGet(store.claim(5, Duration.ofMinutes(1)).size()));
            assertEquals(1, claimed.get(), "round " + round);
        }
    }

    @Test
    void aLateResultCannotOverwriteTheNewOwner() throws Exception {
        webhooks.registerEndpoint("shop", URI.create("http://127.0.0.1:1/"), Set.of());
        publish("shop", "a.b", "{}", null);
        Store store = new Store(ds);
        Store.Claim first = store.claim(1, Duration.ofMinutes(1)).getFirst();
        assertTrue(store.claim(1, Duration.ofMinutes(1)).isEmpty(), "a live claim is respected");
        Db.exec(ds, "UPDATE webhook_delivery SET due_at = now()");   // the first copy froze past its claim
        Store.Claim second = store.claim(1, Duration.ofMinutes(1)).getFirst();
        assertEquals(2, second.attempt());
        Result ok = new Result(Result.Outcome.DELIVERED, 200, Duration.ZERO, null, "", null);
        assertFalse(store.finish(first, Result.failed("late", Duration.ZERO), "dead", Duration.ZERO));
        assertEquals("sending", Db.one(ds, "SELECT state FROM webhook_delivery"));
        assertTrue(store.finish(second, ok, "delivered", Duration.ZERO));
        assertEquals("delivered", Db.one(ds, "SELECT state FROM webhook_delivery"));
    }

    @Test
    void theEndpointLimitHoldsAcrossCopies() throws Exception {
        Receiver r = receiver((x, q) -> {
            Thread.sleep(20);
            x.sendResponseHeaders(200, -1);
        });
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        Db.exec(ds, "UPDATE webhook_endpoint SET max_in_flight = 3");
        for (int i = 0; i < 150; i++) {
            publish("shop", "a.b", "{}", null);
        }
        dispatcher();
        dispatcher();
        dispatcher();
        Db.await("all delivered", LIMIT, () -> inState("delivered") == 150);
        assertEquals(3, r.peak.get());
        assertEquals(150, r.total.get());
    }

    @Test
    void aStuckEndpointDoesNotDelayOthers() throws Exception {
        Receiver stuck = receiver((x, q) -> Thread.sleep(5_000));
        Receiver fast = receiver(Receiver.status(200));
        webhooks.registerEndpoint("slow", stuck.url("/"), Set.of());
        webhooks.registerEndpoint("shop", fast.url("/"), Set.of());
        for (int i = 0; i < 300; i++) {
            publish("slow", "a.b", "{}", null);
        }
        dispatcher(Duration.ofSeconds(1));
        Db.await("the stuck endpoint is busy", LIMIT, () -> stuck.total.get() >= 4);
        List<Long> delays = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            int before = fast.total.get();
            long start = System.nanoTime();
            publish("shop", "a.b", "{}", null);
            Db.await("fast delivery", LIMIT, () -> fast.total.get() > before);
            delays.add((System.nanoTime() - start) / 1_000_000);
        }
        delays.sort(null);
        System.out.println("RESULT stuck neighbour: slowest of 40 deliveries to the healthy endpoint " + delays.getLast() + " ms");
        assertTrue(delays.getLast() < 1_000, delays.toString());
    }

    private static void inParallel(int n, Callable<?> work) throws Exception {
        try (var pool = Executors.newFixedThreadPool(n)) {
            var gate = new java.util.concurrent.CyclicBarrier(n);
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                all.add(pool.submit(() -> {
                    gate.await();
                    return work.call();
                }));
            }
            for (Future<?> f : all) {
                f.get();
            }
        }
    }
}
