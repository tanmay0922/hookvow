package io.github.tanmay0922.webhooks;

import java.time.Duration;

/** What happened in one attempt. {@code detail} is written for a person, not a log parser. */
record Result(Outcome outcome, Integer statusCode, Duration took, String detail, String response,
              Duration retryAfter) {
    enum Outcome { DELIVERED, FAILED, GONE }

    static Result failed(String detail, Duration took) {
        return new Result(Outcome.FAILED, null, took, detail, null, null);
    }
}
