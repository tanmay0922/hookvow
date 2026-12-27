package io.github.tanmay0922.webhooks;

/** Any failure inside the library that the caller should see. */
public class WebhookException extends RuntimeException {
    private static final long serialVersionUID = 1;

    public WebhookException(String message) {
        super(message);
    }

    public WebhookException(String message, Throwable cause) {
        super(message, cause);
    }
}
