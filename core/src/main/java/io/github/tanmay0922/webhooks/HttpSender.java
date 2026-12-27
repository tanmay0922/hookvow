package io.github.tanmay0922.webhooks;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;

/** Sends one signed POST and turns whatever happens into a {@link Result}. Never throws for a bad receiver. */
final class HttpSender implements AutoCloseable {
    private final UrlPolicy urls;
    private final Duration timeout;
    private final PinnedHttp http;
    // Name lookups block a real thread and have no time limit of their own, so they get separate threads.
    private final ExecutorService lookups = Executors.newFixedThreadPool(16,
            Thread.ofPlatform().name("webhook-dns-", 0).daemon().factory());

    HttpSender(UrlPolicy urls, Duration timeout) {
        this(urls, timeout, null);
    }

    HttpSender(UrlPolicy urls, Duration timeout, SSLContext tls) {
        this.urls = urls;
        this.timeout = timeout;
        this.http = new PinnedHttp(tls);
    }

    /** @param secrets the current secret, then the previous one while a changeover is running */
    Result send(Store.Claim claim, List<String> secrets) throws InterruptedException {
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        URI url = claim.url();
        Future<InetAddress[]> lookup = lookups.submit(() -> urls.resolve(url));
        InetAddress[] addresses;
        try {
            addresses = lookup.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            lookup.cancel(true);
            return Result.failed("Looking up " + url.getHost() + " took longer than " + seconds(), since(start));
        } catch (ExecutionException e) {
            String why = switch (e.getCause()) {
                case UrlPolicy.BlockedException blocked -> blocked.getMessage();
                case UnknownHostException unknown -> "The host " + url.getHost() + " could not be found";
                default -> "Looking up " + url.getHost() + " failed: " + e.getCause();
            };
            return Result.failed(why, since(start));
        }
        String body = "{\"type\":\"" + claim.type() + "\",\"timestamp\":\"" + claim.createdAt()
                + "\",\"data\":" + claim.payload() + "}";
        // Signed now, not at publish time, so a retry hours later still passes the receiver's age check.
        long timestamp = Instant.now().getEpochSecond();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("webhook-id", claim.eventId());
        headers.put("webhook-timestamp", Long.toString(timestamp));
        headers.put("webhook-signature", secrets.stream()
                .map(secret -> Signer.sign(secret, claim.eventId(), timestamp, body))
                .collect(Collectors.joining(" ")));
        try {
            return fromReply(http.post(url, addresses, headers, body, deadline), since(start));
        } catch (IOException e) {
            String why = System.nanoTime() >= deadline ? "No reply within " + seconds() : Explain.failure(e, url.getHost());
            return Result.failed(why, since(start));
        }
    }

    private static Result fromReply(PinnedHttp.Reply reply, Duration took) {
        int code = reply.status();
        if (code >= 200 && code < 300) {
            return new Result(Result.Outcome.DELIVERED, code, took, null, reply.body(), null);
        }
        Result.Outcome outcome = code == 410 ? Result.Outcome.GONE : Result.Outcome.FAILED;
        Duration retryAfter = reply.retryAfter() == null ? null : parseRetryAfter(reply.retryAfter());
        return new Result(outcome, code, took, Explain.status(code), reply.body(), retryAfter);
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

    private String seconds() {
        return timeout.toSeconds() == 1 ? "1 second" : timeout.toSeconds() + " seconds";
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    @Override
    public void close() {
        lookups.shutdownNow();
        http.close();
    }
}
