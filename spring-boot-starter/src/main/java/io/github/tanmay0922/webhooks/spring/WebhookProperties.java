package io.github.tanmay0922.webhooks.spring;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code webhooks.*}.
 *
 * @param encryptionKey      32 random bytes in Base64, from {@code openssl rand -base64 32}. Protects the
 *                           signing secrets in the database. Keep it out of the database and out of Git
 * @param createSchema       create missing tables at startup. Turn off when a migration tool owns them
 * @param sendingEnabled     whether this copy sends webhooks. It can publish either way
 * @param maxInFlight        most requests this copy sends at the same time
 * @param timeout            limit for one whole request
 * @param retention          how long finished deliveries are kept
 * @param allowInternalUrls  for local development only: allow http and internal addresses
 * @param adminPath          where the admin page lives, once a {@link WebhookAdminAccess} bean exists
 */
@ConfigurationProperties("webhooks")
public record WebhookProperties(
        String encryptionKey,
        @DefaultValue("true") boolean createSchema,
        @DefaultValue("true") boolean sendingEnabled,
        @DefaultValue("64") int maxInFlight,
        @DefaultValue("15s") Duration timeout,
        @DefaultValue("30d") Duration retention,
        @DefaultValue("false") boolean allowInternalUrls,
        @DefaultValue("/webhooks-admin") String adminPath) {

    @Override
    public String toString() {
        return "WebhookProperties[encryptionKey=***]";
    }
}
