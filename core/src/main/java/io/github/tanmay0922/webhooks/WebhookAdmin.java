package io.github.tanmay0922.webhooks;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Looks after endpoints and deliveries. These methods act on any owner's data, so check that the person
 * asking may see it before exposing them.
 */
public final class WebhookAdmin {
    public record EndpointInfo(UUID id, String owner, String url, List<String> eventTypes, String status,
                               int maxInFlight, long waiting, long dead, long deliveredLastDay, String lastError) {}

    public record DeliveryInfo(long id, String eventId, String type, UUID endpointId, String owner, String url,
                               String state, int attempts, Instant createdAt, Instant nextAttemptAt,
                               Instant finishedAt, String lastError) {}

    /** {@code outcome} is null when the app stopped before it could record a result. */
    public record AttemptInfo(int number, Instant startedAt, String outcome, Integer statusCode, Long durationMs,
                              String detail, String response) {}

    public record DeliveryDetail(DeliveryInfo delivery, String payload, List<AttemptInfo> history) {}

    private static final String DELIVERY = """
            SELECT d.id, d.event_id, v.type, d.endpoint_id, e.owner, e.url, d.state, d.attempts, v.created_at,
                   CASE WHEN d.state = 'pending' THEN d.due_at END AS next_attempt_at, d.finished_at, d.last_error
            FROM webhook_delivery d
            JOIN webhook_event v ON v.id = d.event_id
            JOIN webhook_endpoint e ON e.id = d.endpoint_id
            """;

    private final Store store;
    private final SecretCipher cipher;
    private final UrlPolicy urls;

    public WebhookAdmin(DataSource dataSource, SecretCipher cipher, UrlPolicy urls) {
        this.store = new Store(dataSource);
        this.cipher = cipher;
        this.urls = urls;
    }

    public List<EndpointInfo> endpoints() {
        return store.query("""
                SELECT e.id, e.owner, e.url, e.event_types, e.status, e.max_in_flight,
                       (SELECT count(*) FROM webhook_delivery d
                        WHERE d.endpoint_id = e.id AND d.state IN ('pending', 'sending')) AS waiting,
                       (SELECT count(*) FROM webhook_delivery d
                        WHERE d.endpoint_id = e.id AND d.state = 'dead') AS dead,
                       (SELECT count(*) FROM webhook_delivery d WHERE d.endpoint_id = e.id AND d.state = 'delivered'
                          AND d.finished_at > now() - interval '1 day') AS delivered,
                       (SELECT d.last_error FROM webhook_delivery d
                        WHERE d.endpoint_id = e.id AND d.state IN ('pending', 'dead') AND d.last_error IS NOT NULL
                        ORDER BY d.id DESC LIMIT 1) AS last_error
                FROM webhook_endpoint e WHERE e.status <> 'deleted' ORDER BY e.owner, e.created_at""",
                r -> new EndpointInfo(r.getObject("id", UUID.class), r.getString("owner"), r.getString("url"),
                        List.of((String[]) r.getArray("event_types").getArray()), r.getString("status"),
                        r.getInt("max_in_flight"), r.getLong("waiting"), r.getLong("dead"), r.getLong("delivered"),
                        r.getString("last_error")));
    }

    /**
     * Newest first.
     *
     * @param endpoint only this endpoint, or null for all
     * @param state    pending, sending, delivered or dead, or null for all
     * @param beforeId only ids below this one, to fetch the next page; null for the first page
     */
    public List<DeliveryInfo> deliveries(UUID endpoint, String state, Long beforeId, int limit) {
        return store.query(DELIVERY + """
                WHERE (?::uuid IS NULL OR d.endpoint_id = ?) AND (?::text IS NULL OR d.state = ?)
                  AND d.id < coalesce(?::bigint, 9223372036854775807)
                ORDER BY d.id DESC LIMIT ?""", WebhookAdmin::delivery, endpoint, endpoint, state, state, beforeId,
                Math.clamp(limit, 1, 200));
    }

    public Optional<DeliveryDetail> delivery(long id) {
        List<DeliveryInfo> found = store.query(DELIVERY + "WHERE d.id = ?", WebhookAdmin::delivery, id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        String payload = store.query("SELECT payload::text FROM webhook_event WHERE id = ?", r -> r.getString(1),
                found.getFirst().eventId()).stream().findFirst().orElse(null);
        List<AttemptInfo> history = store.query("""
                SELECT number, started_at, outcome, status_code, duration_ms, detail, response
                FROM webhook_attempt WHERE delivery_id = ? ORDER BY number""",
                r -> new AttemptInfo(r.getInt("number"), instant(r, "started_at"), r.getString("outcome"),
                        r.getObject("status_code", Integer.class), r.getObject("duration_ms", Long.class),
                        r.getString("detail"), r.getString("response")), id);
        return Optional.of(new DeliveryDetail(found.getFirst(), payload, history));
    }

    /**
     * Sends a finished delivery again, with a full new set of retries and the same {@code webhook-id}. A receiver
     * that already handled it will skip it.
     *
     * @return false when it is still in progress, does not exist, or its endpoint was deleted
     */
    public boolean replay(long deliveryId) {
        return store.update(REPLAY + "AND d.id = ? AND d.state IN ('dead', 'delivered')", deliveryId) == 1;
    }

    /** Sends every dead delivery of one endpoint again. */
    public int replayDead(UUID endpoint) {
        return store.update(REPLAY + "AND d.endpoint_id = ? AND d.state = 'dead'", endpoint);
    }

    private static final String REPLAY = """
            UPDATE webhook_delivery d
            SET state = 'pending', due_at = now(), round_start = d.attempts, finished_at = NULL, last_error = NULL
            FROM webhook_endpoint e
            WHERE e.id = d.endpoint_id AND e.status <> 'deleted'
            """;

    /** Stops sending. New events still queue and go out after {@link #resume}. */
    public boolean pause(UUID endpoint) {
        return store.update("UPDATE webhook_endpoint SET status = 'paused' WHERE id = ? AND status = 'active'",
                endpoint) == 1;
    }

    /** Starts sending again after a pause, or after the receiver replied 410. */
    public boolean resume(UUID endpoint) {
        return store.update("UPDATE webhook_endpoint SET status = 'active' WHERE id = ? AND status IN ('paused', 'disabled')",
                endpoint) == 1;
    }

    /** Stops everything for this endpoint. Waiting deliveries become dead; the history stays until clean-up. */
    public boolean delete(UUID endpoint) {
        boolean deleted = store.update(
                "UPDATE webhook_endpoint SET status = 'deleted' WHERE id = ? AND status <> 'deleted'", endpoint) == 1;
        store.update("""
                UPDATE webhook_delivery SET state = 'dead', finished_at = now(), last_error = 'Endpoint deleted'
                WHERE endpoint_id = ? AND state = 'pending'""", endpoint);
        return deleted;
    }

    public boolean changeUrl(UUID endpoint, URI url) {
        Webhooks.checkUrl(urls, url);
        return store.update("UPDATE webhook_endpoint SET url = ? WHERE id = ? AND status <> 'deleted'",
                url.toString(), endpoint) == 1;
    }

    /** @param most how many requests may be open to this endpoint at once, across all copies of the app */
    public boolean changeMaxInFlight(UUID endpoint, int most) {
        return store.update("UPDATE webhook_endpoint SET max_in_flight = ? WHERE id = ?", most, endpoint) == 1;
    }

    /**
     * Creates a new signing secret. Until {@code overlap} has passed, webhooks carry a signature from both
     * secrets, so the receiver can switch without missing any. Use zero if the old secret leaked.
     *
     * @return the new secret, to show to the customer once
     */
    public String changeSecret(UUID endpoint, Duration overlap) {
        String secret = Signer.newSecret();
        int changed = store.update("""
                UPDATE webhook_endpoint
                SET previous_secret = secret, previous_secret_until = now() + ? * interval '1 millisecond', secret = ?
                WHERE id = ? AND status <> 'deleted'""", overlap.toMillis(), cipher.encrypt(secret, endpoint), endpoint);
        if (changed == 0) {
            throw new IllegalArgumentException("No such endpoint: " + endpoint);
        }
        return secret;
    }

    private static DeliveryInfo delivery(ResultSet r) throws SQLException {
        return new DeliveryInfo(r.getLong("id"), r.getString("event_id"), r.getString("type"),
                r.getObject("endpoint_id", UUID.class), r.getString("owner"), r.getString("url"), r.getString("state"),
                r.getInt("attempts"), instant(r, "created_at"), instant(r, "next_attempt_at"),
                instant(r, "finished_at"), r.getString("last_error"));
    }

    private static Instant instant(ResultSet r, String column) throws SQLException {
        OffsetDateTime t = r.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
