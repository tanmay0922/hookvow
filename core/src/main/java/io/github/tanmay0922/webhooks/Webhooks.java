package io.github.tanmay0922.webhooks;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** Registers customer URLs and publishes events. Sending is done by {@link Dispatcher}. */
public final class Webhooks {
    private static final Pattern TYPE = Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*");
    private final Store store;
    private final SecretCipher cipher;
    private final UrlPolicy urls;

    public Webhooks(DataSource dataSource, SecretCipher cipher, UrlPolicy urls) {
        this.store = new Store(dataSource);
        this.cipher = cipher;
        this.urls = urls;
    }

    /** Creates the tables if they are missing. Copy {@code schema.sql} into your migrations for production. */
    public void createSchema() {
        store.createSchema();
    }

    /** @param eventTypes the types to receive; empty means all of them */
    public Endpoint registerEndpoint(String owner, URI url, Set<String> eventTypes) {
        checkUrl(urls, url);
        eventTypes.forEach(Webhooks::checkType);
        Endpoint endpoint = new Endpoint(UUID.randomUUID(), owner, url, Signer.newSecret());
        store.insertEndpoint(endpoint, eventTypes, cipher.encrypt(endpoint.secret(), endpoint.id()));
        return endpoint;
    }

    /**
     * Saves an event in <em>your</em> transaction. It is sent only if that transaction commits.
     *
     * @param tx       the connection your own data is being saved on, with auto-commit off
     * @param json     the payload, as JSON text
     * @param dedupKey optional. Publishing twice with the same owner and key returns the first event
     * @return the id receivers see as {@code webhook-id}
     */
    public String publish(Connection tx, String owner, String type, String json, String dedupKey) {
        checkType(type);
        try {
            if (tx.getAutoCommit()) {
                throw new IllegalStateException("publish() must run inside a transaction. "
                        + "Outside one, your data and its webhook could be saved separately.");
            }
            return store.insertEvent(tx, owner, type, json, dedupKey);
        } catch (SQLException e) {
            throw new WebhookException("Could not save the webhook event", e);
        }
    }

    static void checkUrl(UrlPolicy urls, URI url) {
        urls.checkFormat(url);
        try {
            urls.resolve(url);
        } catch (UrlPolicy.BlockedException e) {
            throw new IllegalArgumentException(e.getMessage());
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("The host " + url.getHost() + " could not be found", e);
        }
    }

    private static void checkType(String type) {
        if (!TYPE.matcher(type).matches()) {
            throw new IllegalArgumentException("Event types look like payment.succeeded, got: " + type);
        }
    }
}
