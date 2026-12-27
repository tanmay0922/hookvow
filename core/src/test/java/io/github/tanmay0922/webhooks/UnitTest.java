package io.github.tanmay0922.webhooks;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UnitTest {
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "0.0.0.0",
            "100.64.0.1", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fc00::1", "fd12::1",
            "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::", "2001:0:1::"})
    void internalAddressesAreBlocked(String ip) throws Exception {
        assertTrue(UrlPolicy.isInternal(InetAddress.getByName(ip)), ip);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "1.1.1.1", "100.128.0.1", "172.32.0.1", "2606:4700:4700::1111"})
    void publicAddressesAreAllowed(String ip) throws Exception {
        assertFalse(UrlPolicy.isInternal(InetAddress.getByName(ip)), ip);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.com/x", "ftp://example.com", "https:///x", "https://user:pw@example.com/"})
    void unsafeUrlFormsAreRejected(String url) {
        assertThrows(IllegalArgumentException.class, () -> UrlPolicy.publicHttpsOnly().checkFormat(URI.create(url)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://169.254.169.254/latest", "https://[::1]/", "https://2130706433/", "https://localhost/"})
    void internalUrlsAreBlocked(String url) {
        URI uri = URI.create(url);
        // 2130706433 is 127.0.0.1 written as one number. Either rejection is fine; reaching it is not.
        if (uri.getHost() != null) {
            assertThrows(UrlPolicy.BlockedException.class, () -> UrlPolicy.publicHttpsOnly().resolve(uri));
        } else {
            assertThrows(IllegalArgumentException.class, () -> UrlPolicy.publicHttpsOnly().checkFormat(uri));
        }
    }

    @Test
    void secretsRoundTripAndAreBoundToTheirEndpoint() {
        UUID id = UUID.randomUUID();
        byte[] sealed = Db.CIPHER.encrypt("whsec_abc", id);
        assertEquals("whsec_abc", Db.CIPHER.decrypt(sealed, id));
        assertFalse(new String(sealed, java.nio.charset.StandardCharsets.ISO_8859_1).contains("whsec"));
        assertThrows(WebhookException.class, () -> Db.CIPHER.decrypt(sealed, UUID.randomUUID()));
    }

    @Test
    void retryWaitsFollowTheScheduleAndTheReceiver() {
        RetryPolicy p = RetryPolicy.standard();
        assertEquals(10, p.maxAttempts());
        Duration first = p.waitAfter(1, null);
        assertTrue(first.toMillis() >= 5_000 && first.toMillis() <= 6_000, first.toString());
        assertTrue(p.waitAfter(1, Duration.ofMinutes(2)).toSeconds() >= 120, "a longer Retry-After wins");
        assertTrue(p.waitAfter(2, Duration.ofSeconds(1)).toMinutes() >= 5, "a shorter one does not");
        assertTrue(p.waitAfter(1, Duration.ofDays(400)).toHours() <= 29, "an absurd one is capped");
        assertEquals(Duration.ofSeconds(7), HttpSender.parseRetryAfter("7"));
        assertNull(HttpSender.parseRetryAfter("soon"));
    }

    @Test
    void aLeaseShorterThanTheTimeoutIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new Dispatcher.Options(1, Duration.ofSeconds(15),
                Duration.ofSeconds(15), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofDays(1), RetryPolicy.standard()));
    }
}
