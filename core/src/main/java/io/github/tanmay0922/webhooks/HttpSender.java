package io.github.tanmay0922.webhooks;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/** Sends one signed POST and turns whatever happens into a {@link Result}. Never throws for a bad receiver. */
final class HttpSender {
    private static final int MAX_RESPONSE_BYTES = 2048;
    private final HttpClient client;
    private final UrlPolicy urls;
    private final Duration timeout;

    HttpSender(UrlPolicy urls, Duration timeout) {
        this.urls = urls;
        this.timeout = timeout;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)   // a redirect could lead to an internal address
                .connectTimeout(timeout)
                .build();
    }

    Result send(Store.Claim claim, String secret) throws InterruptedException {
        long start = System.nanoTime();
        CompletableFuture<HttpResponse<String>> call = null;
        try {
            String blocked = urls.blockedReason(claim.url());
            if (blocked != null) {
                return Result.failed(blocked, since(start));
            }
            String body = "{\"type\":\"" + claim.type() + "\",\"timestamp\":\"" + claim.createdAt()
                    + "\",\"data\":" + claim.payload() + "}";
            // Signed now, not at publish time, so a retry hours later still passes the receiver's age check.
            long timestamp = Instant.now().getEpochSecond();
            HttpRequest request = HttpRequest.newBuilder(claim.url())
                    .header("content-type", "application/json")
                    .header("webhook-id", claim.eventId())
                    .header("webhook-timestamp", Long.toString(timestamp))
                    .header("webhook-signature", Signer.sign(secret, claim.eventId(), timestamp, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            call = client.sendAsync(request, info -> new CappedBody());
            // The limit covers the whole exchange, including a body that trickles in forever.
            HttpResponse<String> response = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return fromResponse(response, since(start));
        } catch (TimeoutException e) {
            return Result.failed("No complete reply within " + timeout.toSeconds() + " seconds", since(start));
        } catch (ExecutionException e) {
            return Result.failed(explain(e.getCause(), claim), since(start));
        } catch (UnknownHostException e) {
            return Result.failed("The host " + claim.url().getHost() + " could not be found", since(start));
        } finally {
            if (call != null) {
                call.cancel(true);   // no effect once complete
            }
        }
    }

    private static Result fromResponse(HttpResponse<String> response, Duration took) {
        int code = response.statusCode();
        if (code >= 200 && code < 300) {
            return new Result(Result.Outcome.DELIVERED, code, took, null, response.body(), null);
        }
        if (code == 410) {
            return new Result(Result.Outcome.GONE, code, took,
                    "The receiver said this URL is gone (410), so the endpoint was disabled", response.body(), null);
        }
        String detail = code >= 300 && code < 400
                ? "The receiver redirected (" + code + "). Redirects are not followed; register the final URL"
                : "The receiver replied " + code;
        Duration retryAfter = response.headers().firstValue("retry-after").map(HttpSender::parseRetryAfter).orElse(null);
        return new Result(Result.Outcome.FAILED, code, took, detail, response.body(), retryAfter);
    }

    static Duration parseRetryAfter(String value) {
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value.trim())));
        } catch (NumberFormatException notSeconds) {
            try {
                Duration wait = Duration.between(Instant.now(),
                        ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME));
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeException | ArithmeticException invalid) {
                return null;
            }
        }
    }

    private static String explain(Throwable error, Store.Claim claim) {
        String host = claim.url().getHost();
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException) {
                return "The host " + host + " could not be found";
            }
            if (t instanceof CertificateException) {
                return "The certificate of " + host + " was not accepted: " + t.getMessage();
            }
        }
        if (error instanceof SSLException) {
            return "A secure connection to " + host + " failed: " + error.getMessage();
        }
        if (error instanceof ConnectException) {
            return "Could not connect to " + host;
        }
        return "The connection to " + host + " broke: " + error;
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    /** Keeps the first bytes of the reply and hangs up on the rest. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> done = new CompletableFuture<>();
        private final byte[] kept = new byte[MAX_RESPONSE_BYTES];
        private int size;
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<String> getBody() {
            return done;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer b : buffers) {
                int n = Math.min(b.remaining(), kept.length - size);
                b.get(kept, size, n);
                size += n;
            }
            if (size == kept.length) {
                subscription.cancel();
                finish();
            } else {
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable t) {
            done.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            finish();
        }

        private void finish() {
            // Postgres text cannot hold a NUL character.
            done.complete(new String(kept, 0, size, StandardCharsets.UTF_8).replace("\0", ""));
        }
    }
}
