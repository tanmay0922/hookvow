package io.github.tanmay0922.webhooks.admin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.github.tanmay0922.webhooks.WebhookAdmin;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Serves the admin page from the JDK's built-in web server, for apps without a web framework. */
public final class JdkAdminHandler implements HttpHandler {
    private final AdminPages pages;
    private final Predicate<HttpExchange> access;

    /** @param access decides whether this request may see and change webhooks. There is no default on purpose */
    public JdkAdminHandler(WebhookAdmin admin, Predicate<HttpExchange> access) {
        this.pages = new AdminPages(admin);
        this.access = Objects.requireNonNull(access, "access");
    }

    @Override
    public void handle(HttpExchange x) throws IOException {
        try (x) {
            AdminPages.Response r;
            if (!access.test(x)) {
                r = new AdminPages.Response(403, "text/plain; charset=utf-8", "Not allowed".getBytes(StandardCharsets.UTF_8));
            } else {
                String base = x.getHttpContext().getPath();
                String path = x.getRequestURI().getPath().substring(base.length() - (base.endsWith("/") ? 1 : 0));
                r = pages.handle(x.getRequestMethod(), path, query(x.getRequestURI().getRawQuery()),
                        x.getRequestHeaders().containsKey(AdminPages.REQUIRED_HEADER));
            }
            AdminPages.Response.headers().forEach(x.getResponseHeaders()::set);
            x.getResponseHeaders().set("Content-Type", r.contentType());
            x.sendResponseHeaders(r.status(), r.body().length);
            x.getResponseBody().write(r.body());
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                String[] kv = pair.split("=", 2);
                out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                        kv.length == 1 ? "" : URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            }
        }
        return out;
    }
}
