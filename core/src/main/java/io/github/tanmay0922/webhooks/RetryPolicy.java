package io.github.tanmay0922.webhooks;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** How long to wait after each failed attempt. There is one more attempt than there are waits. */
public record RetryPolicy(List<Duration> waits, Duration longestRetryAfter) {
    public RetryPolicy {
        waits = List.copyOf(waits);
    }

    /** The example schedule from the Standard Webhooks spec: 10 attempts over about 75 hours. */
    public static RetryPolicy standard() {
        return new RetryPolicy(
                List.of(Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2),
                        Duration.ofHours(5), Duration.ofHours(10), Duration.ofHours(14), Duration.ofHours(20),
                        Duration.ofHours(24)),
                Duration.ofHours(24));
    }

    int maxAttempts() {
        return waits.size() + 1;
    }

    /**
     * @param attempt    the attempt that just failed, starting at 1
     * @param retryAfter what the receiver asked for, or null
     */
    Duration waitAfter(int attempt, Duration retryAfter) {
        Duration base = waits.get(attempt - 1);
        if (retryAfter != null) {
            Duration asked = retryAfter.compareTo(longestRetryAfter) > 0 ? longestRetryAfter : retryAfter;
            base = asked.compareTo(base) > 0 ? asked : base;
        }
        // Up to 20% extra, never less: spreads out retries that all failed at the same moment.
        long spread = base.toMillis() / 5;
        return base.plusMillis(spread == 0 ? 0 : ThreadLocalRandom.current().nextLong(spread + 1));
    }
}
