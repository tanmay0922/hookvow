package io.github.tanmay0922.webhooks.spring;

import io.github.tanmay0922.webhooks.WebhookAdmin;
import io.github.tanmay0922.webhooks.admin.AdminPages;
import java.net.URI;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** Connects the admin page to Spring MVC. */
final class WebhookAdminRoutes {
    private final AdminPages pages;
    private final WebhookAdminAccess access;
    private final String base;

    WebhookAdminRoutes(WebhookAdmin admin, WebhookAdminAccess access, String path) {
        if (!path.matches("/[A-Za-z0-9/_-]*[A-Za-z0-9_-]")) {
            throw new IllegalStateException("webhooks.admin-path must look like /webhooks-admin, got: " + path);
        }
        this.pages = new AdminPages(admin);
        this.access = access;
        this.base = path;
    }

    RouterFunction<ServerResponse> routes() {
        return RouterFunctions.route()
                .route(RequestPredicates.path(base).or(RequestPredicates.path(base + "/**")), this::handle)
                .build();
    }

    ServerResponse handle(ServerRequest request) {
        if (!access.isAllowed(request.servletRequest())) {
            return ServerResponse.status(403).build();
        }
        String path = request.requestPath().pathWithinApplication().value().substring(base.length());
        if (path.isEmpty()) {
            // Without the slash, the page's relative links would point at the wrong place.
            return ServerResponse.temporaryRedirect(URI.create(request.uri().getRawPath() + "/")).build();
        }
        AdminPages.Response r = pages.handle(request.method().name(), path, request.params().toSingleValueMap(),
                request.headers().firstHeader(AdminPages.REQUIRED_HEADER) != null);
        return ServerResponse.status(r.status())
                .headers(h -> AdminPages.Response.headers().forEach(h::set))
                .contentType(MediaType.parseMediaType(r.contentType()))
                .body(r.body());
    }
}
