package io.github.tanmay0922.webhooks.admin;

import io.github.tanmay0922.webhooks.WebhookAdmin;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The admin page and its API, independent of any web framework. It does not check who is asking: whatever
 * connects it to a web server must do that first.
 */
public final class AdminPages {
    /** Changes need this header. A form on another website cannot send it, which blocks cross-site requests. */
    public static final String REQUIRED_HEADER = "X-Webhooks-Admin";
    private static final Set<String> STATES = Set.of("pending", "sending", "delivered", "dead");
    private static final int PAGE = 50;

    public record Response(int status, String contentType, byte[] body) {
        /** Send these with every response. */
        public static Map<String, String> headers() {
            return Map.of("Content-Security-Policy", "default-src 'self'; img-src data:; frame-ancestors 'none'; form-action 'none'",
                    "X-Content-Type-Options", "nosniff", "Referrer-Policy", "no-referrer", "Cache-Control", "no-store");
        }
    }

    private record Message(String message) {}

    private final WebhookAdmin admin;

    public AdminPages(WebhookAdmin admin) {
        this.admin = admin;
    }

    /**
     * @param path              the part after the page's base path, starting with a slash
     * @param query             query parameters, decoded
     * @param hasRequiredHeader whether {@link #REQUIRED_HEADER} was present
     */
    public Response handle(String method, String path, Map<String, String> query, boolean hasRequiredHeader) {
        try {
            if (method.equals("GET")) {
                return get(path, query);
            }
            if (!method.equals("POST")) {
                return json(405, new Message("Only GET and POST are supported"));
            }
            if (!hasRequiredHeader) {
                return json(403, new Message("The " + REQUIRED_HEADER + " header is missing"));
            }
            return post(path);
        } catch (IllegalArgumentException e) {
            return json(400, new Message("That request was not understood: " + e.getMessage()));
        }
    }

    private Response get(String path, Map<String, String> query) {
        String[] p = path.split("/");
        switch (path) {
            case "/":
                return file("index.html", "text/html; charset=utf-8");
            case "/page.js":
                return file("page.js", "text/javascript; charset=utf-8");
            case "/page.css":
                return file("page.css", "text/css; charset=utf-8");
            case "/api/endpoints":
                return json(200, admin.endpoints());
            case "/api/deliveries":
                String state = blankToNull(query.get("state"));
                if (state != null && !STATES.contains(state)) {
                    throw new IllegalArgumentException("unknown state " + state);
                }
                String endpoint = blankToNull(query.get("endpoint"));
                String before = blankToNull(query.get("before"));
                return json(200, admin.deliveries(endpoint == null ? null : UUID.fromString(endpoint), state,
                        before == null ? null : Long.valueOf(before), PAGE));
            default:
                if (p.length == 4 && path.startsWith("/api/deliveries/")) {
                    return admin.delivery(Long.parseLong(p[3])).map(d -> json(200, d)).orElseGet(AdminPages::notFound);
                }
                return notFound();
        }
    }

    private Response post(String path) {
        String[] p = path.split("/");
        if (p.length != 5 || !p[1].equals("api")) {
            return notFound();
        }
        return switch (p[2] + "/" + p[4]) {
            case "deliveries/replay" -> done(admin.replay(Long.parseLong(p[3])),
                    "Queued to send again", "It is still in progress, or its endpoint was deleted");
            case "endpoints/pause" -> done(admin.pause(UUID.fromString(p[3])), "Paused. New events will wait",
                    "This endpoint is not active");
            case "endpoints/resume" -> done(admin.resume(UUID.fromString(p[3])), "Sending again",
                    "This endpoint is already active or was deleted");
            case "endpoints/replay-dead" -> {
                int n = admin.replayDead(UUID.fromString(p[3]));
                yield json(200, new Message(n + (n == 1 ? " delivery" : " deliveries") + " queued to send again"));
            }
            default -> notFound();
        };
    }

    private static Response done(boolean changed, String yes, String no) {
        return json(changed ? 200 : 409, new Message(changed ? yes : no));
    }

    private static Response notFound() {
        return json(404, new Message("Nothing here"));
    }

    private static Response json(int status, Object value) {
        return new Response(status, "application/json; charset=utf-8", Json.write(value).getBytes(StandardCharsets.UTF_8));
    }

    private static Response file(String name, String type) {
        try (InputStream in = AdminPages.class.getResourceAsStream(name)) {
            return new Response(200, type, in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException(name + " could not be read", e);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
