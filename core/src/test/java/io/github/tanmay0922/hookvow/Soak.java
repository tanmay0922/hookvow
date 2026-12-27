package io.github.tanmay0922.hookvow;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Everything going wrong at once, for a few minutes: copies are killed, Postgres restarts, receivers fail in
 * different ways, and some payments roll back, all while new events keep arriving.
 */
final class Soak {
    private static final int OWNERS = 20;

    private Soak() {}

    public static void main(String[] args) throws Exception {
        long seconds = Long.parseLong(System.getenv().getOrDefault("SOAK_SECONDS", "120"));
        long seed = Long.parseLong(System.getenv().getOrDefault("SOAK_SEED", String.valueOf(System.nanoTime())));
        System.out.println("RESULT soak: " + seconds + " seconds, seed " + seed);
        Random chaos = new Random(seed);
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        Receiver.Behaviour flaky = (x, q) -> {
            int dice = ThreadLocalRandom.current().nextInt(100);
            if (dice < 10) {
                x.sendResponseHeaders(500, -1);
            } else if (dice < 15) {
                throw new IOException("hang up without replying");
            } else if (dice < 18) {
                Thread.sleep(3_000);   // longer than the worker's time limit
            } else {
                Thread.sleep(ThreadLocalRandom.current().nextInt(40));
                accepted.add(q.id());
                x.sendResponseHeaders(200, -1);
            }
        };
        Set<String> committed = ConcurrentHashMap.newKeySet();
        Set<String> rolledBack = ConcurrentHashMap.newKeySet();
        AtomicInteger unclear = new AtomicInteger();
        List<Process> copies = new ArrayList<>();
        int kills = 0;
        int restarts = 0;
        try (HikariDataSource ds = Db.open(8); Receiver r = new Receiver(flaky)) {
            r.keepRequests = false;
            Db.reset(ds);
            Webhooks webhooks = new Webhooks(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
            for (int o = 0; o < OWNERS; o++) {
                webhooks.registerEndpoint("shop" + o, r.url("/" + o), Set.of());
            }
            Db.exec(ds, "UPDATE webhook_endpoint SET max_in_flight = 16");
            for (int i = 0; i < 3; i++) {
                copies.add(WorkerProcess.start());
            }
            long end = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
            List<Thread> publishers = new ArrayList<>();
            for (int p = 0; p < 2; p++) {
                publishers.add(Thread.ofPlatform().start(() -> {
                    while (System.nanoTime() < end) {
                        publishOne(ds, webhooks, committed, rolledBack, unclear);
                    }
                }));
            }
            long nextRestart = System.nanoTime() + Duration.ofSeconds(seconds / 3).toNanos();
            while (System.nanoTime() < end) {
                Thread.sleep(2_000 + chaos.nextInt(3_000));
                int victim = chaos.nextInt(copies.size());
                copies.get(victim).destroyForcibly().waitFor();
                kills++;
                copies.set(victim, WorkerProcess.start());
                if (System.nanoTime() > nextRestart && restarts < 2) {
                    int code = new ProcessBuilder("sh", "-c", System.getenv("TEST_DB_RESTART"))
                            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
                    if (code != 0) {
                        throw new AssertionError("Postgres restart failed");
                    }
                    restarts++;
                    nextRestart = System.nanoTime() + Duration.ofSeconds(seconds / 3).toNanos();
                }
            }
            for (Thread t : publishers) {
                t.join();
            }
            WebhookAdmin admin = new WebhookAdmin(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
            AtomicInteger resent = new AtomicInteger();
            Db.await("everything delivered", Duration.ofMinutes(4), () -> {
                try {
                    // Bad luck can use up all nine tries. That is what resending is for.
                    admin.endpoints().forEach(e -> resent.addAndGet(admin.replayDead(e.id())));
                    return Db.count(ds, "webhook_delivery WHERE state <> 'delivered'") == 0;
                } catch (SQLException | WebhookException justRestarted) {
                    return false;   // a pooled connection from before the restart; the next check gets a new one
                }
            });
            Set<String> lost = new HashSet<>(committed);
            lost.removeAll(accepted);
            Set<String> ghosts = new HashSet<>(rolledBack);
            ghosts.retainAll(r.countById.keySet());
            System.out.printf("RESULT soak: %d kills, %d Postgres restarts, %d requests%n", kills, restarts, r.total.get());
            System.out.printf("RESULT soak: %d committed, %d lost%n", committed.size(), lost.size());
            System.out.printf("RESULT soak: %d rolled back, %d sent anyway%n", rolledBack.size(), ghosts.size());
            System.out.printf("RESULT soak: %d ran out of tries and were resent, %d commits with an unknown result%n",
                    resent.get(), unclear.get());
            System.out.println("RESULT soak: attempts cut off by kills: " + Db.count(ds, "webhook_attempt WHERE outcome IS NULL"));
            if (!lost.isEmpty() || !ghosts.isEmpty() || committed.isEmpty() || rolledBack.isEmpty()) {
                throw new AssertionError("Soak failed: lost " + lost + ", sent after rollback " + ghosts);
            }
        } finally {
            copies.forEach(Process::destroyForcibly);
        }
    }

    private static void publishOne(HikariDataSource ds, Webhooks webhooks, Set<String> committed,
            Set<String> rolledBack, AtomicInteger unclear) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String id = null;
        boolean committing = false;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            id = webhooks.publish(c, "shop" + random.nextInt(OWNERS), "payment.succeeded", "{}", null);
            if (random.nextInt(5) == 0) {
                rolledBack.add(id);
                c.rollback();
            } else {
                committing = true;
                c.commit();
                committed.add(id);
            }
            Thread.sleep(8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SQLException | WebhookException databaseDown) {
            if (committing && !committed.contains(id)) {
                unclear.incrementAndGet();   // Postgres died during the commit, so either outcome is right
            }
        }
    }
}
