package io.github.tanmay0922.webhooks.spring;

import io.github.tanmay0922.webhooks.Webhooks;
import java.sql.Connection;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Publishes webhooks as part of the current {@code @Transactional} method. */
public class WebhookPublisher {
    private final Webhooks webhooks;
    private final DataSource dataSource;
    private final Runnable afterCommit;

    WebhookPublisher(Webhooks webhooks, DataSource dataSource, Runnable afterCommit) {
        this.webhooks = webhooks;
        this.dataSource = dataSource;
        this.afterCommit = afterCommit;
    }

    /** @see #publish(String, String, String, String) */
    public String publish(String owner, String type, String json) {
        return publish(owner, type, json, null);
    }

    /**
     * Saves the event in the current transaction. It is sent only if that transaction commits.
     *
     * @param json     the payload, as JSON text
     * @param dedupKey optional. Publishing twice with the same owner and key returns the first event
     * @return the id receivers see as {@code webhook-id}
     * @throws IllegalStateException when there is no transaction on this data source
     */
    public String publish(String owner, String type, String json, String dedupKey) {
        // Joins the connection that JPA, JdbcTemplate and friends are already using. If the current transaction
        // belongs to another data source, this is a separate auto-commit connection and publish() refuses it.
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            String id = webhooks.publish(connection, owner, type, json, dedupKey);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        afterCommit.run();
                    }
                });
            }
            return id;
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }
}
