package io.github.tanmay0922.hookvow.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.tanmay0922.hookvow.Webhooks;
import io.github.tanmay0922.hookvow.spring.WebhookAdminAccess;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The admin page through a real Tomcat, below a context path, the way a deployed app serves it. */
class WebServerTest {
    @Configuration(proxyBeanMethods = false)
    static class Access {
        @Bean
        WebhookAdminAccess access() {
            return request -> "ada".equals(request.getHeader("user"));
        }
    }

    private final HttpClient client = HttpClient.newHttpClient();
    private String base;

    private HttpResponse<String> call(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            b.headers(headers);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theAdminPageWorksOnARealServer() throws Exception {
        try (var app = new SpringApplicationBuilder(JpaTest.App.class, Access.class).properties(
                "spring.datasource.url=" + System.getenv("TEST_DB_URL"), "server.port=0",
                "server.servlet.context-path=/shop", "spring.jpa.hibernate.ddl-auto=create-drop",
                "hookvow.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "hookvow.allow-internal-urls=true",
                "spring.main.banner-mode=off").run()) {
            base = "http://localhost:" + app.getEnvironment().getProperty("local.server.port") + "/shop";
            var endpoint = app.getBean(Webhooks.class).registerEndpoint("web-shop", URI.create("http://127.0.0.1:1/"), Set.of());

            assertEquals(403, call("GET", "/hookvow-admin/").statusCode());
            var redirect = call("GET", "/hookvow-admin", "user", "ada");
            assertEquals(307, redirect.statusCode());
            assertTrue(redirect.headers().firstValue("location").orElse("").endsWith("/shop/hookvow-admin/"));
            assertTrue(call("GET", "/hookvow-admin/", "user", "ada").body().contains("<title>Webhooks</title>"));
            var script = call("GET", "/hookvow-admin/page.js", "user", "ada");
            assertEquals(200, script.statusCode());
            assertTrue(script.headers().firstValue("content-type").orElse("").startsWith("text/javascript"));
            assertTrue(call("GET", "/hookvow-admin/api/endpoints", "user", "ada").body().contains("web-shop"));
            String pause = "/hookvow-admin/api/endpoints/" + endpoint.id() + "/pause";
            assertEquals(403, call("POST", pause, "user", "ada").statusCode());
            assertEquals(403, call("POST", pause, "X-Webhooks-Admin", "1").statusCode());
            assertEquals(200, call("POST", pause, "user", "ada", "X-Webhooks-Admin", "1").statusCode());
            assertEquals(404, call("GET", "/hookvow-admin/nope", "user", "ada").statusCode());
        }
    }
}
