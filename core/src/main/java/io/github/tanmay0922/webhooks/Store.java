package io.github.tanmay0922.webhooks;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/** Every SQL statement in the library. Due times always come from the database clock. */
final class Store {
    /** One attempt that this copy of the app now owns until the claim expires. */
    record Claim(long deliveryId, int attempt, int roundAttempt, UUID token, UUID endpointId, URI url,
                 byte[] secret, byte[] previousSecret, String eventId, String type, Instant createdAt, String payload) {}

    // Step 1 locks endpoints and step 2 claims their deliveries. They must be two statements: step 2
    // needs a fresh snapshot taken after the lock, or it could count claims that are out of date and go
    // over max_in_flight. NO KEY UPDATE does not block publish(), whose foreign key takes KEY SHARE.
    private static final String LOCK_ENDPOINTS = """
            SELECT e.id FROM webhook_endpoint e
            WHERE e.status = 'active'
              AND EXISTS (SELECT 1 FROM webhook_delivery d
                          WHERE d.endpoint_id = e.id AND d.state IN ('pending', 'sending') AND d.due_at <= now())
              AND e.max_in_flight > (SELECT count(*) FROM webhook_delivery s
                                     WHERE s.endpoint_id = e.id AND s.state = 'sending' AND s.due_at > now())
            ORDER BY e.last_claimed_at NULLS FIRST
            LIMIT ?
            FOR NO KEY UPDATE OF e SKIP LOCKED""";

    private static final String CLAIM = """
            WITH picked AS (
                SELECT d.id FROM webhook_endpoint e
                CROSS JOIN LATERAL (
                    SELECT o.id, row_number() OVER (ORDER BY o.due_at, o.id) AS turn
                    FROM webhook_delivery o
                    WHERE o.endpoint_id = e.id AND o.state IN ('pending', 'sending') AND o.due_at <= now()
                    ORDER BY o.due_at, o.id
                    LIMIT greatest(0, e.max_in_flight - (
                        SELECT count(*) FROM webhook_delivery s
                        WHERE s.endpoint_id = e.id AND s.state = 'sending' AND s.due_at > now()))
                ) d
                WHERE e.id = ANY (?)
                ORDER BY d.turn
                LIMIT ?
            ), claimed AS (
                UPDATE webhook_delivery d
                SET state = 'sending', attempts = d.attempts + 1, claim_token = ?,
                    due_at = now() + ? * interval '1 millisecond'
                FROM picked WHERE d.id = picked.id
                RETURNING d.id, d.attempts, d.attempts - d.round_start AS round_attempt, d.endpoint_id, d.event_id
            ), logged AS (
                INSERT INTO webhook_attempt (delivery_id, number) SELECT id, attempts FROM claimed
            ), served AS (
                UPDATE webhook_endpoint SET last_claimed_at = clock_timestamp()
                WHERE id IN (SELECT endpoint_id FROM claimed)
            )
            SELECT c.id, c.attempts, c.round_attempt, e.id AS endpoint_id, e.url, e.secret,
                   CASE WHEN e.previous_secret_until > now() THEN e.previous_secret END AS previous_secret,
                   v.id AS event_id, v.type, v.created_at, v.payload::text AS payload
            FROM claimed c
            JOIN webhook_endpoint e ON e.id = c.endpoint_id
            JOIN webhook_event v ON v.id = c.event_id""";

    private final DataSource dataSource;

    Store(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T inTransaction(Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException rollbackFailed) {
                    e.addSuppressed(rollbackFailed);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new WebhookException("Webhook database call failed: " + e.getMessage(), e);
        }
    }

    void createSchema() {
        String sql;
        try (InputStream in = Store.class.getResourceAsStream("schema.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new WebhookException("schema.sql could not be read", e);
        }
        inTransaction(c -> {
            try (Statement s = c.createStatement()) {
                // Two copies starting together would otherwise race on CREATE TABLE IF NOT EXISTS.
                s.execute("SELECT pg_advisory_xact_lock(7203118450219)");
                return s.execute(sql);
            }
        });
    }

    void insertEndpoint(Endpoint endpoint, Set<String> types, byte[] sealedSecret) {
        inTransaction(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO webhook_endpoint (id, owner, url, event_types, secret) VALUES (?, ?, ?, ?, ?)")) {
                s.setObject(1, endpoint.id());
                s.setString(2, endpoint.owner());
                s.setString(3, endpoint.url().toString());
                s.setArray(4, c.createArrayOf("text", types.toArray()));
                s.setBytes(5, sealedSecret);
                return s.executeUpdate();
            }
        });
    }

    String insertEvent(Connection tx, String owner, String type, String json, String dedupKey) throws SQLException {
        String id = "msg_" + UUID.randomUUID().toString().replace("-", "");
        try (PreparedStatement s = tx.prepareStatement("""
                INSERT INTO webhook_event (id, owner, type, payload, dedup_key) VALUES (?, ?, ?, ?::json, ?)
                ON CONFLICT (owner, dedup_key) DO NOTHING""")) {
            s.setString(1, id);
            s.setString(2, owner);
            s.setString(3, type);
            s.setString(4, json);
            s.setString(5, dedupKey);
            if (s.executeUpdate() == 0) {
                return existingEvent(tx, owner, dedupKey);
            }
        }
        try (PreparedStatement s = tx.prepareStatement("""
                INSERT INTO webhook_delivery (event_id, endpoint_id)
                SELECT ?, id FROM webhook_endpoint
                WHERE owner = ? AND status IN ('active', 'paused') AND (event_types = '{}' OR ? = ANY (event_types))""")) {
            s.setString(1, id);
            s.setString(2, owner);
            s.setString(3, type);
            s.executeUpdate();
        }
        return id;
    }

    private static String existingEvent(Connection tx, String owner, String dedupKey) throws SQLException {
        try (PreparedStatement s = tx.prepareStatement(
                "SELECT id FROM webhook_event WHERE owner = ? AND dedup_key = ?")) {
            s.setString(1, owner);
            s.setString(2, dedupKey);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    throw new SQLException("The earlier event with this dedup key is not visible to this transaction");
                }
                return r.getString(1);
            }
        }
    }

    List<Claim> claim(int limit, Duration lease) {
        return inTransaction(c -> {
            List<UUID> endpoints = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement(LOCK_ENDPOINTS)) {
                s.setInt(1, limit);
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        endpoints.add(r.getObject(1, UUID.class));
                    }
                }
            }
            List<Claim> claims = new ArrayList<>();
            if (endpoints.isEmpty()) {
                return claims;
            }
            UUID token = UUID.randomUUID();
            try (PreparedStatement s = c.prepareStatement(CLAIM)) {
                Array ids = c.createArrayOf("uuid", endpoints.toArray());
                s.setArray(1, ids);
                s.setInt(2, limit);
                s.setObject(3, token);
                s.setLong(4, lease.toMillis());
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) {
                        claims.add(new Claim(r.getLong("id"), r.getInt("attempts"), r.getInt("round_attempt"), token,
                                r.getObject("endpoint_id", UUID.class), URI.create(r.getString("url")),
                                r.getBytes("secret"), r.getBytes("previous_secret"), r.getString("event_id"),
                                r.getString("type"), r.getObject("created_at", OffsetDateTime.class).toInstant(),
                                r.getString("payload")));
                    }
                }
            }
            return claims;
        });
    }

    /**
     * Records the result of an attempt.
     *
     * @return false when this copy no longer owned the delivery, in which case its state was left alone
     */
    boolean finish(Claim claim, Result result, String newState, Duration wait) {
        return inTransaction(c -> {
            // The attempt really happened, so it is logged even when the claim was lost meanwhile.
            try (PreparedStatement s = c.prepareStatement("""
                    UPDATE webhook_attempt SET outcome = ?, status_code = ?, duration_ms = ?, detail = ?, response = ?
                    WHERE delivery_id = ? AND number = ?""")) {
                s.setString(1, result.outcome().name().toLowerCase(java.util.Locale.ROOT));
                s.setObject(2, result.statusCode());
                s.setLong(3, result.took().toMillis());
                s.setString(4, result.detail());
                s.setString(5, result.response());
                s.setLong(6, claim.deliveryId());
                s.setInt(7, claim.attempt());
                s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement("""
                    UPDATE webhook_delivery
                    SET state = ?, due_at = now() + ? * interval '1 millisecond', claim_token = NULL, last_error = ?,
                        finished_at = CASE WHEN ? THEN now() END
                    WHERE id = ? AND claim_token = ? AND state = 'sending'""")) {
                s.setString(1, newState);
                s.setLong(2, wait.toMillis());
                s.setString(3, result.detail());
                s.setBoolean(4, !newState.equals("pending"));
                s.setLong(5, claim.deliveryId());
                s.setObject(6, claim.token());
                if (s.executeUpdate() == 0) {
                    return false;
                }
            }
            if (result.outcome() == Result.Outcome.GONE) {
                try (PreparedStatement s = c.prepareStatement(
                        "UPDATE webhook_endpoint SET status = 'disabled' WHERE id = ? AND status <> 'deleted'")) {
                    s.setObject(1, claim.endpointId());
                    s.executeUpdate();
                }
            }
            return true;
        });
    }

    /**
     * Closes deliveries whose endpoint was deleted and removes finished history older than {@code retention}.
     * Safe to run in every copy at once.
     *
     * @return how many deliveries were removed
     */
    int maintain(Duration retention) {
        update("""
                UPDATE webhook_delivery d
                SET state = 'dead', finished_at = now(), claim_token = NULL, last_error = 'Endpoint deleted'
                FROM webhook_endpoint e
                WHERE e.id = d.endpoint_id AND e.status = 'deleted'
                  AND (d.state = 'pending' OR (d.state = 'sending' AND d.due_at <= now()))""");
        // Small batches: one huge delete would hold locks and bloat the table.
        int removed = inBatches("""
                DELETE FROM webhook_delivery WHERE id IN (
                    SELECT id FROM webhook_delivery
                    WHERE state IN ('delivered', 'dead') AND finished_at < now() - ? * interval '1 millisecond'
                    ORDER BY finished_at LIMIT 1000 FOR UPDATE SKIP LOCKED)""", retention);
        inBatches("""
                DELETE FROM webhook_event WHERE id IN (
                    SELECT id FROM webhook_event v
                    WHERE created_at < now() - ? * interval '1 millisecond'
                      AND NOT EXISTS (SELECT 1 FROM webhook_delivery d WHERE d.event_id = v.id)
                    LIMIT 1000 FOR UPDATE SKIP LOCKED)""", retention);
        return removed;
    }

    private int inBatches(String sql, Duration retention) {
        int total = 0;
        int last;
        do {
            last = update(sql, retention.toMillis());
            total += last;
        } while (last == 1000);
        return total;
    }

    /** Runs one statement in its own transaction and returns the number of rows changed. */
    int update(String sql, Object... values) {
        return inTransaction(c -> {
            try (PreparedStatement s = c.prepareStatement(sql)) {
                bind(s, values);
                return s.executeUpdate();
            }
        });
    }

    interface Row<T> {
        T read(ResultSet r) throws SQLException;
    }

    <T> List<T> query(String sql, Row<T> row, Object... values) {
        return inTransaction(c -> {
            try (PreparedStatement s = c.prepareStatement(sql)) {
                bind(s, values);
                try (ResultSet r = s.executeQuery()) {
                    List<T> rows = new ArrayList<>();
                    while (r.next()) {
                        rows.add(row.read(r));
                    }
                    return rows;
                }
            }
        });
    }

    private static void bind(PreparedStatement s, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            s.setObject(i + 1, values[i]);
        }
    }
}
