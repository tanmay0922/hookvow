package io.github.tanmay0922.webhooks;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Kills real processes and a real database while events are being sent. */
class CrashTest {
    private static final int EVENTS = 10_000;
    private static final int OWNERS = 10;

    private static Set<String> publishAll(HikariDataSource ds, Receiver r) throws SQLException {
        Webhooks webhooks = new Webhooks(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
        for (int o = 0; o < OWNERS; o++) {
            webhooks.registerEndpoint("shop" + o, r.url("/" + o), Set.of());
        }
        Db.exec(ds, "UPDATE webhook_endpoint SET max_in_flight = 16");
        Set<String> ids = new HashSet<>();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            for (int i = 0; i < EVENTS; i++) {
                ids.add(webhooks.publish(c, "shop" + i % OWNERS, "payment.succeeded", "{\"payment\":" + i + "}", null));
                if (i % 100 == 99) {
                    c.commit();
                }
            }
        }
        return ids;
    }

    private static void report(String name, Set<String> sent, Receiver r, HikariDataSource ds) throws SQLException {
        Set<String> lost = new HashSet<>(sent);
        lost.removeAll(r.countById.keySet());
        int duplicates = r.total.get() - r.countById.size();
        System.out.println("RESULT " + name + ": " + sent.size() + " events, " + lost.size() + " lost, "
                + duplicates + " duplicate requests");
        assertEquals(0, lost.size());
        assertEquals(EVENTS, Db.count(ds, "webhook_delivery WHERE state = 'delivered'"));
    }

    private static void awaitAllDelivered(HikariDataSource ds) throws InterruptedException {
        Db.await("every delivery finished", Duration.ofSeconds(120), () -> {
            try {
                return Db.count(ds, "webhook_delivery WHERE state IN ('pending', 'sending')") == 0;
            } catch (SQLException | RuntimeException databaseDown) {
                return false;
            }
        });
    }

    private static Receiver slowReceiver() throws Exception {
        Receiver r = new Receiver((x, q) -> {
            Thread.sleep(20);
            x.sendResponseHeaders(200, -1);
        });
        r.keepRequests = false;
        return r;
    }

    @Test
    void killingOneOfTwoCopiesLosesNothing() throws Exception {
        try (HikariDataSource ds = Db.open(4); Receiver r = slowReceiver()) {
            Db.reset(ds);
            Set<String> sent = publishAll(ds, r);
            Process a = WorkerProcess.start();
            Process b = WorkerProcess.start();
            try {
                Db.await("both copies working", Duration.ofSeconds(60), () -> r.total.get() > 3_000);
                a.destroyForcibly().waitFor();   // SIGKILL: no shutdown code runs
                System.out.println("RESULT kill: the receiver was handling " + r.current.get() + " requests from both copies");
                assertTrue(r.countById.size() < EVENTS, "killed too late to prove anything");
                int orphans = Db.count(ds, "webhook_attempt a JOIN webhook_delivery d ON d.id = a.delivery_id"
                        + " WHERE a.outcome IS NULL");
                System.out.println("RESULT kill: " + orphans + " attempts were open right after the kill");
                awaitAllDelivered(ds);
                int unknown = Db.count(ds, "webhook_attempt WHERE outcome IS NULL");
                System.out.println("RESULT kill: " + unknown + " attempts were cut off by the kill and taken over");
                assertTrue(unknown > 0, "the kill interrupted nothing, so the test proved nothing");
            } finally {
                a.destroyForcibly();
                b.destroyForcibly().waitFor();
            }
            report("kill one of two copies", sent, r, ds);
        }
    }

    @Test
    void aCrashAfterTheReceiverGotTheEventSendsItAgainWithTheSameId() throws Exception {
        var held = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (HikariDataSource ds = Db.open(4); Receiver r = new Receiver((x, q) -> {
            if (calls.incrementAndGet() == 1) {
                held.await();   // the first copy is killed while waiting for this reply
            }
            x.sendResponseHeaders(200, -1);
        })) {
            Db.reset(ds);
            Webhooks webhooks = new Webhooks(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
            webhooks.registerEndpoint("shop", r.url("/"), Set.of());
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                webhooks.publish(c, "shop", "payment.succeeded", "{}", null);
                c.commit();
            }
            Process a = WorkerProcess.start();
            Db.await("the receiver has the event", Duration.ofSeconds(30), () -> calls.get() == 1);
            a.destroyForcibly().waitFor();
            assertEquals("sending", Db.one(ds, "SELECT state FROM webhook_delivery"));
            Process b = WorkerProcess.start();
            try {
                awaitAllDelivered(ds);
            } finally {
                held.countDown();
                b.destroyForcibly().waitFor();
            }
            assertEquals(2, r.total.get());
            assertEquals(1, r.countById.size(), "same webhook-id, so the receiver can skip the repeat");
            assertEquals("unknown,delivered", Db.one(ds,
                    "SELECT string_agg(coalesce(outcome, 'unknown'), ',' ORDER BY number) FROM webhook_attempt"));
        }
    }

    @Test
    void restartingPostgresLosesNothing() throws Exception {
        try (HikariDataSource ds = Db.open(4); Receiver r = slowReceiver()) {
            Db.reset(ds);
            Set<String> sent = publishAll(ds, r);
            Process a = WorkerProcess.start();
            Process b = WorkerProcess.start();
            try {
                Db.await("both copies working", Duration.ofSeconds(60), () -> r.total.get() > 3_000);
                Process restart = new ProcessBuilder("sh", "-c", System.getenv("TEST_DB_RESTART"))
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                assertEquals(0, restart.waitFor(), "Postgres restart failed");
                assertTrue(r.countById.size() < EVENTS, "restarted too late to prove anything");
                awaitAllDelivered(ds);
                assertTrue(a.isAlive() && b.isAlive(), "both copies survive the restart");
            } finally {
                a.destroyForcibly().waitFor();
                b.destroyForcibly().waitFor();
            }
            report("restart Postgres (immediate shutdown)", sent, r, ds);
        }
    }
}
