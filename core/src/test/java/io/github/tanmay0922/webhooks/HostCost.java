package io.github.tanmay0922.webhooks;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Measures what the library costs the app around it: how long the app's own transaction takes, with and
 * without a webhook. Runs at a fixed rate, and counts waiting time, so a slow spell cannot hide itself.
 */
final class HostCost {
    private static final int RATE = 200;
    private static final int SECONDS = 15;

    private HostCost() {}

    public static void main(String[] args) throws Exception {
        try (HikariDataSource ds = Db.open(10); Receiver r = new Receiver(Receiver.status(200))) {
            r.keepRequests = false;
            run(ds, r, false, false);   // warm-up, not reported
            for (int round = 1; round <= 3; round++) {
                System.out.printf("round %d  payment only                 %s%n", round, run(ds, r, false, false));
                System.out.printf("round %d  payment + webhook            %s%n", round, run(ds, r, true, false));
                System.out.printf("round %d  payment + webhook, sending   %s%n", round, run(ds, r, true, true));
            }
        }
    }

    private static String run(HikariDataSource ds, Receiver r, boolean publish, boolean send) throws Exception {
        Db.reset(ds);
        Webhooks webhooks = new Webhooks(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll());
        webhooks.registerEndpoint("shop", r.url("/"), Set.of());
        Dispatcher d = new Dispatcher(ds, Db.CIPHER, UrlPolicy.unsafeAllowAll(), Dispatcher.Options.defaults());
        if (send) {
            Db.exec(ds, "UPDATE webhook_endpoint SET max_in_flight = 32");
            d.start();
        }
        List<Long> micros = Collections.synchronizedList(new ArrayList<>());
        long start = System.nanoTime() + 100_000_000;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < RATE * SECONDS; i++) {
                int id = i;
                long due = start + i * 1_000_000_000L / RATE;
                Thread.sleep(Duration.ofNanos(Math.max(0, due - System.nanoTime())));
                pool.submit(() -> {
                    try (Connection c = ds.getConnection()) {
                        c.setAutoCommit(false);
                        c.createStatement().execute("INSERT INTO payment VALUES (" + id + ")");
                        if (publish) {
                            webhooks.publish(c, "shop", "payment.succeeded", "{\"payment\":" + id + "}", null);
                        }
                        c.commit();
                    }
                    micros.add((System.nanoTime() - due) / 1_000);
                    return null;
                });
            }
        }
        d.close();
        if (micros.size() != RATE * SECONDS) {
            throw new AssertionError("Only " + micros.size() + " transactions succeeded");
        }
        Collections.sort(micros);
        return "median %.2f ms, 99%% under %.2f ms".formatted(micros.get(micros.size() / 2) / 1000.0,
                micros.get(micros.size() * 99 / 100) / 1000.0);
    }
}
