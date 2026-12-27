package io.github.tanmay0922.webhooks.spring;

import io.github.tanmay0922.webhooks.Dispatcher;
import io.github.tanmay0922.webhooks.SecretCipher;
import io.github.tanmay0922.webhooks.UrlPolicy;
import io.github.tanmay0922.webhooks.WebhookAdmin;
import io.github.tanmay0922.webhooks.Webhooks;
import java.util.Base64;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/** Sets everything up once there is a {@link DataSource}. */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnSingleCandidate(DataSource.class)
@EnableConfigurationProperties(WebhookProperties.class)
public class WebhookAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    SecretCipher webhookSecretCipher(WebhookProperties properties) {
        String key = properties.encryptionKey();
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("Set webhooks.encryption-key to 32 random bytes in Base64. "
                    + "Create one with: openssl rand -base64 32");
        }
        try {
            return new SecretCipher(Base64.getDecoder().decode(key.trim()));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("webhooks.encryption-key must be 32 bytes in Base64: " + e.getMessage());
        }
    }

    @Bean
    @ConditionalOnMissingBean
    UrlPolicy webhookUrlPolicy(WebhookProperties properties) {
        return properties.allowInternalUrls() ? UrlPolicy.unsafeAllowAll() : UrlPolicy.publicHttpsOnly();
    }

    @Bean
    @ConditionalOnMissingBean
    Webhooks webhooks(DataSource dataSource, SecretCipher cipher, UrlPolicy urls, WebhookProperties properties) {
        Webhooks webhooks = new Webhooks(dataSource, cipher, urls);
        if (properties.createSchema()) {
            webhooks.createSchema();
        }
        return webhooks;
    }

    @Bean
    @ConditionalOnMissingBean
    WebhookAdmin webhookAdmin(DataSource dataSource, SecretCipher cipher, UrlPolicy urls) {
        return new WebhookAdmin(dataSource, cipher, urls);
    }

    // Takes Webhooks as a parameter so that the tables exist before the first claim.
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(name = "webhooks.sending-enabled", matchIfMissing = true)
    Dispatcher webhookDispatcher(DataSource dataSource, SecretCipher cipher, UrlPolicy urls,
            WebhookProperties properties, Webhooks webhooks) {
        return new Dispatcher(dataSource, cipher, urls, Dispatcher.Options.defaults()
                .withMaxInFlight(properties.maxInFlight())
                .withTimeout(properties.timeout())
                .withRetention(properties.retention()));
    }

    @Bean
    @ConditionalOnMissingBean
    WebhookPublisher webhookPublisher(Webhooks webhooks, DataSource dataSource, ObjectProvider<Dispatcher> dispatcher) {
        return new WebhookPublisher(webhooks, dataSource, () -> dispatcher.ifAvailable(Dispatcher::wakeUp));
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"jakarta.servlet.http.HttpServletRequest",
            "org.springframework.web.servlet.function.RouterFunction"})
    static class AdminPage {
        @Bean
        @ConditionalOnBean(WebhookAdminAccess.class)
        RouterFunction<ServerResponse> webhookAdminPage(WebhookAdmin admin, WebhookAdminAccess access,
                WebhookProperties properties) {
            return new WebhookAdminRoutes(admin, access, properties.adminPath()).routes();
        }
    }
}
