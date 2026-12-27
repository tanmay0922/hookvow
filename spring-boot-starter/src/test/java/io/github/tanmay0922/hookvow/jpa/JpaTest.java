package io.github.tanmay0922.hookvow.jpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.tanmay0922.hookvow.Webhooks;
import io.github.tanmay0922.hookvow.spring.WebhookPublisher;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Id;
import jakarta.persistence.PersistenceContext;
import java.net.URI;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** An ordinary Spring Boot app with Hibernate and nothing configured by hand. */
class JpaTest {
    @SpringBootApplication
    static class App {}

    @Entity(name = "jpa_payment")
    static class Payment {
        @Id
        Integer id;

        protected Payment() {}

        Payment(int id) {
            this.id = id;
        }
    }

    @Service
    static class Payments {
        @PersistenceContext
        private EntityManager entities;
        private final WebhookPublisher webhooks;

        Payments(WebhookPublisher webhooks) {
            this.webhooks = webhooks;
        }

        @Transactional
        public void pay(int id, boolean thenFail) {
            entities.persist(new Payment(id));
            webhooks.publish("jpa-shop", "payment.succeeded", "{\"payment\":" + id + "}");
            if (thenFail) {
                throw new IllegalStateException("card declined");
            }
        }

        /** The entity is only written at commit, so the duplicate id fails after publish() already succeeded. */
        @Transactional
        public void payTwiceWithTheSameId(int id) {
            pay(id, false);
        }
    }

    @Test
    void theEntityAndItsWebhookCommitTogetherOrNotAtAll() {
        try (var app = new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE).properties(
                "spring.datasource.url=" + System.getenv("TEST_DB_URL"), "spring.jpa.hibernate.ddl-auto=create-drop",
                "hookvow.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "hookvow.sending-enabled=false",
                "hookvow.allow-internal-urls=true", "spring.main.banner-mode=off").run()) {
            app.getBean(Webhooks.class).registerEndpoint("jpa-shop", URI.create("http://127.0.0.1:1/"), Set.of());
            Payments payments = app.getBean(Payments.class);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);

            payments.pay(1, false);
            assertThrows(IllegalStateException.class, () -> payments.pay(2, true));
            assertThrows(RuntimeException.class, () -> payments.payTwiceWithTheSameId(1));

            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM jpa_payment", Integer.class));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM webhook_event WHERE owner = 'jpa-shop'", Integer.class));
        }
    }
}
