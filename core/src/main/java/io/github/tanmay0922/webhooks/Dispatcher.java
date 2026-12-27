package io.github.tanmay0922.webhooks;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/**
 * Claims due deliveries and sends them. Run one per copy of the app; copies share the work through the
 * database. Delivery is at least once: a receiver can see the same {@code webhook-id} twice.
 */
public final class Dispatcher implements AutoCloseable {
    /**
     * @param maxInFlight  most requests this copy sends at the same time
     * @param timeout      limit for one whole request
     * @param lease        how long a claim lasts; must be longer than the timeout
     * @param pollInterval how often to look for work when idle
     * @param drain        how long {@link #close()} waits for requests in progress
     */
    public record Options(int maxInFlight, Duration timeout, Duration lease, Duration pollInterval, Duration drain,
                          RetryPolicy retries) {
        public Options {
            if (lease.compareTo(timeout.plusSeconds(5)) < 0) {
                throw new IllegalArgumentException("lease must be at least 5 seconds longer than timeout, "
                        + "or another copy could send a delivery that is still in progress");
            }
        }

        public static Options defaults() {
            return new Options(64, Duration.ofSeconds(15), Duration.ofSeconds(60), Duration.ofMillis(500),
                    Duration.ofSeconds(20), RetryPolicy.standard());
        }
    }

    private static final Logger LOG = System.getLogger(Dispatcher.class.getName());
    private final Store store;
    private final SecretCipher cipher;
    private final HttpSender sender;
    private final Options options;
    private final Semaphore free;
    private final Semaphore wake = new Semaphore(0);
    private final ExecutorService sends = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean running = true;
    private Thread loop;

    public Dispatcher(DataSource dataSource, SecretCipher cipher, UrlPolicy urls, Options options) {
        this.store = new Store(dataSource);
        this.cipher = cipher;
        this.sender = new HttpSender(urls, options.timeout());
        this.options = options;
        this.free = new Semaphore(options.maxInFlight());
    }

    public synchronized void start() {
        if (loop != null) {
            throw new IllegalStateException("Already started");
        }
        loop = Thread.ofPlatform().name("webhook-dispatcher").daemon().start(this::run);
    }

    /** Optional hint that new work was committed. Saves waiting for the next poll. */
    public void wakeUp() {
        wake.release();
    }

    private void run() {
        long pause = options.pollInterval().toMillis();
        long errorPause = pause;
        while (running) {
            try {
                int claimed = claimAndSend();
                errorPause = pause;
                if (claimed == 0) {
                    waitForWork(pause);
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not claim webhooks, trying again in " + errorPause + " ms", e);
                try {
                    Thread.sleep(errorPause);
                } catch (InterruptedException stop) {
                    return;
                }
                errorPause = Math.min(errorPause * 2, 10_000);
            }
        }
    }

    private void waitForWork(long millis) throws InterruptedException {
        if (wake.tryAcquire(millis, TimeUnit.MILLISECONDS)) {
            wake.drainPermits();
        }
    }

    private int claimAndSend() throws InterruptedException {
        free.acquire();   // wait for at least one slot, then take every other free one
        int slots = 1 + free.drainPermits();
        List<Store.Claim> claims = List.of();
        try {
            claims = store.claim(slots, options.lease());
        } finally {
            free.release(slots - claims.size());
        }
        for (Store.Claim claim : claims) {
            sends.execute(() -> {
                try {
                    process(claim);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    // The claim expires by itself and the delivery is tried again.
                    LOG.log(Level.WARNING, "Webhook delivery " + claim.deliveryId() + " was left unfinished", e);
                } finally {
                    free.release();
                    wake.release();
                }
            });
        }
        return claims.size();
    }

    private void process(Store.Claim claim) throws InterruptedException {
        int max = options.retries().maxAttempts();
        Result result;
        if (claim.attempt() > max) {
            // Only reached when the last allowed attempt never reported back, for example after a crash.
            result = Result.failed("The last attempt never reported a result", Duration.ZERO);
        } else {
            result = attempt(claim);
        }
        String state;
        Duration wait = Duration.ZERO;
        if (result.outcome() == Result.Outcome.DELIVERED) {
            state = "delivered";
        } else if (result.outcome() == Result.Outcome.GONE || claim.attempt() >= max) {
            state = "dead";
        } else {
            state = "pending";
            wait = options.retries().waitAfter(claim.attempt(), result.retryAfter());
        }
        record(claim, result, state, wait);
    }

    private Result attempt(Store.Claim claim) throws InterruptedException {
        try {
            return sender.send(claim, cipher.decrypt(claim.secret(), claim.endpointId()));
        } catch (RuntimeException e) {
            return Result.failed("Could not prepare the request: " + e.getMessage(), Duration.ZERO);
        }
    }

    /** A short database outage must not turn a finished delivery into a duplicate, so keep trying for a while. */
    private void record(Store.Claim claim, Result result, String state, Duration wait) throws InterruptedException {
        long giveUp = System.nanoTime() + options.lease().minus(options.timeout()).toNanos();
        long pause = 100;
        while (true) {
            try {
                if (!store.finish(claim, result, state, wait)) {
                    LOG.log(Level.INFO, "Webhook delivery {0} was taken over by another copy; result ignored",
                            claim.deliveryId());
                }
                return;
            } catch (WebhookException e) {
                if (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pause) > giveUp) {
                    throw e;
                }
                Thread.sleep(pause);
                pause = Math.min(pause * 2, 2_000);
            }
        }
    }

    /** Stops claiming, then waits for requests in progress. Anything left is picked up after its claim expires. */
    @Override
    public void close() {
        running = false;
        wake.release();
        try {
            if (loop != null) {
                loop.join(options.drain());
            }
            sends.shutdown();
            if (!sends.awaitTermination(options.drain().toMillis(), TimeUnit.MILLISECONDS)) {
                sends.shutdownNow();
            }
        } catch (InterruptedException e) {
            sends.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
