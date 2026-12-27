package io.github.tanmay0922.webhooks.spring;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.github.tanmay0922.webhooks.Dispatcher;
import io.github.tanmay0922.webhooks.Webhooks;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.function.RouterFunction;

/** Starts a real Spring Boot application against a real Postgres. */
class WebhookStarterTest {
    private static final String KEY = "webhooks.encryption-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private final AtomicInteger received = new AtomicInteger();
    private HttpServer customer;

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @ImportAutoConfiguration(WebhookAutoConfiguration.class)
    static class App {
        @Bean
        DataSource dataSource() {
            HikariDataSource ds = new HikariDataSource();
            ds.setJdbcUrl(System.getenv("TEST_DB_URL"));
            return ds;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        JdbcTemplate jdbc(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        @Bean
        Payments payments(JdbcTemplate jdbc, WebhookPublisher webhooks) {
            return new Payments(jdbc, webhooks);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class WithAdmin {
        @Bean
        WebhookAdminAccess access() {
            return request -> "ada".equals(request.getHeader("user"));
        }
    }

    static class Payments {
        private final JdbcTemplate jdbc;
        private final WebhookPublisher webhooks;

        Payments(JdbcTemplate jdbc, WebhookPublisher webhooks) {
            this.jdbc = jdbc;
            this.webhooks = webhooks;
        }

        @Transactional
        public void pay(int id, boolean thenFail) {
            jdbc.update("INSERT INTO payment VALUES (?)", id);
            webhooks.publish("shop", "payment.succeeded", "{\"payment\":" + id + "}");
            if (thenFail) {
                throw new IllegalStateException("card declined");
            }
        }

        public void forgotTheAnnotation() {
            webhooks.publish("shop", "payment.succeeded", "{}");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        customer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 10);
        customer.createContext("/", x -> {
            received.incrementAndGet();
            x.sendResponseHeaders(204, -1);
            x.close();
        });
        customer.start();
        try (var c = java.sql.DriverManager.getConnection(System.getenv("TEST_DB_URL")); var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS webhook_attempt, webhook_delivery, webhook_event, webhook_endpoint, payment");
            s.execute("CREATE TABLE payment (id int PRIMARY KEY)");
        }
    }

    @AfterEach
    void tearDown() {
        customer.stop(0);
    }

    private static ConfigurableApplicationContext start(Class<?> extra, String... properties) {
        List<Class<?>> sources = new ArrayList<>(List.of(App.class));
        if (extra != null) {
            sources.add(extra);
        }
        List<String> all = new ArrayList<>(Arrays.asList(properties));
        all.add("spring.main.banner-mode=off");
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).web(WebApplicationType.NONE)
                .properties(all.toArray(String[]::new)).run();
    }

    @Test
    void aTransactionalMethodSendsOnlyWhenItCommits() throws Exception {
        try (var app = start(null, KEY, "webhooks.allow-internal-urls=true")) {
            app.getBean(Webhooks.class).registerEndpoint("shop",
                    URI.create("http://127.0.0.1:" + customer.getAddress().getPort() + "/"), Set.of());
            Payments payments = app.getBean(Payments.class);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);

            assertThrows(IllegalStateException.class, () -> payments.pay(1, true));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM webhook_event", Integer.class));

            IllegalStateException e = assertThrows(IllegalStateException.class, payments::forgotTheAnnotation);
            assertTrue(e.getMessage().contains("inside a transaction"));

            long start = System.nanoTime();
            payments.pay(2, false);
            while (received.get() == 0 && System.nanoTime() - start < 5_000_000_000L) {
                Thread.sleep(2);
            }
            assertEquals(1, received.get());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM payment", Integer.class));
            assertTrue(app.getBeansOfType(RouterFunction.class).isEmpty(), "no admin page unless the app asks for it");
        }
    }

    @Test
    void theAdminPageAsksTheAppWhoMayEnter() throws Exception {
        try (var app = start(WithAdmin.class, KEY, "webhooks.admin-path=/ops/hooks")) {
            MockMvc web = MockMvcBuilders.routerFunctions(app.getBean(RouterFunction.class)).build();
            assertEquals(403, web.perform(get("/ops/hooks/")).andReturn().getResponse().getStatus());
            var redirect = web.perform(get("/ops/hooks").header("user", "ada")).andReturn().getResponse();
            assertEquals("/ops/hooks/", redirect.getHeader("Location"));
            var page = web.perform(get("/ops/hooks/").header("user", "ada")).andReturn().getResponse();
            assertEquals(200, page.getStatus());
            assertTrue(page.getContentAsString().contains("<title>Webhooks</title>"));
            assertNotNull(page.getHeader("Content-Security-Policy"));
            assertEquals("[]", web.perform(get("/ops/hooks/api/deliveries?state=dead").header("user", "ada"))
                    .andReturn().getResponse().getContentAsString());
            assertEquals(403, web.perform(post("/ops/hooks/api/deliveries/1/replay").header("user", "ada"))
                    .andReturn().getResponse().getStatus(), "changes need the extra header");
        }
    }

    @Test
    void springBootFindsTheStarterByItself() {
        assertTrue(ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader()).getCandidates()
                .contains(WebhookAutoConfiguration.class.getName()));
    }

    @Test
    void sendingCanBeTurnedOff() {
        try (var app = start(null, KEY, "webhooks.sending-enabled=false")) {
            assertTrue(app.getBeansOfType(Dispatcher.class).isEmpty());
            assertNotNull(app.getBean(WebhookPublisher.class));
        }
    }

    @Test
    void aMissingKeyIsExplainedAtStartup() {
        Exception e = assertThrows(Exception.class, () -> start(null).close());
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertTrue(root.getMessage().contains("openssl rand -base64 32"), root.toString());
    }
}
