package io.github.tanmay0922.webhooks.spring;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Decides who may open the admin page. The page does not exist until the app defines this bean, for example:
 * <pre>{@code @Bean WebhookAdminAccess access() { return request -> request.isUserInRole("ADMIN"); }}</pre>
 */
@FunctionalInterface
public interface WebhookAdminAccess {
    boolean isAllowed(HttpServletRequest request);
}
