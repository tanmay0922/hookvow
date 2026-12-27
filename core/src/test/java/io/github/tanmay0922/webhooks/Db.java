package io.github.tanmay0922.webhooks;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.function.BooleanSupplier;

/** Test access to the real Postgres that run-tests.sh starts. */
final class Db {
    static final String URL = System.getenv("TEST_DB_URL");
    static final SecretCipher CIPHER = new SecretCipher("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private Db() {}

    static HikariDataSource open(int size) {
        if (URL == null) {
            throw new IllegalStateException("TEST_DB_URL is not set. Use ./run-tests.sh");
        }
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl(URL);
        c.setMaximumPoolSize(size);
        c.setConnectionTimeout(2_000);
        return new HikariDataSource(c);
    }

    static void reset(HikariDataSource ds) throws SQLException {
        exec(ds, "DROP TABLE IF EXISTS webhook_attempt, webhook_delivery, webhook_event, webhook_endpoint, payment");
        new Webhooks(ds, CIPHER, UrlPolicy.unsafeAllowAll()).createSchema();
        exec(ds, "CREATE TABLE payment (id int PRIMARY KEY)");
    }

    static void exec(HikariDataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static String one(HikariDataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); var s = c.createStatement(); var r = s.executeQuery(sql)) {
            r.next();
            return r.getString(1);
        }
    }

    static int count(HikariDataSource ds, String fromWhere) throws SQLException {
        return Integer.parseInt(one(ds, "SELECT count(*) FROM " + fromWhere));
    }

    static void await(String what, Duration limit, BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }
}
