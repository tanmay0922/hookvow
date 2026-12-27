package io.github.tanmay0922.webhooks;

import java.net.URI;
import java.util.UUID;

/** A registered customer URL. Show {@code secret} to the customer once; it is stored encrypted. */
public record Endpoint(UUID id, String owner, URI url, String secret) {
    @Override
    public String toString() {
        return "Endpoint[id=" + id + ", owner=" + owner + ", url=" + url + ", secret=***]";
    }
}
