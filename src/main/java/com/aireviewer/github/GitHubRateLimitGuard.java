package com.aireviewer.github;

import java.time.Clock;
import java.util.OptionalLong;
import java.util.function.Supplier;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Runs GitHub calls within the API's rate limits. When the remaining quota is low
 * it waits before returning, and when GitHub rejects a call for rate limiting
 * (403 or 429) it waits as instructed and tries again. Waits longer than
 * {@value #MAX_WAIT_MS} ms are not worth blocking a consumer for: the call fails
 * and Kafka's retry and dead-letter handling takes over.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitHubRateLimitGuard {

    private static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    private static final String HEADER_RESET = "X-RateLimit-Reset";
    private static final String RATE_LIMIT_MESSAGE = "rate limit";
    private static final int LOW_QUOTA = 10;
    private static final int MAX_ATTEMPTS = 3;
    private static final long DEFAULT_WAIT_MS = 1_000L;
    private static final long MAX_WAIT_MS = 60_000L;

    private final Sleeper sleeper;
    private final Clock clock;

    /**
     * Executes a GitHub call, waiting out rate limits where that is quick enough.
     *
     * @param call the HTTP call
     * @param <T>  response body type
     * @return the successful response
     * @throws HttpClientErrorException if GitHub rejects the call for another
     *         reason, or the rate limit does not clear in time
     */
    public <T> ResponseEntity<T> execute(Supplier<ResponseEntity<T>> call) {
        for (int attempt = 1; ; attempt++) {
            try {
                ResponseEntity<T> response = call.get();
                waitIfQuotaIsLow(response.getHeaders());
                return response;
            } catch (HttpClientErrorException e) {
                long waitMs = isRateLimited(e) ? waitMillis(e.getResponseHeaders()) : Long.MAX_VALUE;
                if (attempt == MAX_ATTEMPTS || waitMs > MAX_WAIT_MS) {
                    throw e;
                }
                log.warn("GitHub rate limit hit (HTTP {}); retrying in {} ms", e.getStatusCode().value(), waitMs);
                sleeper.sleep(waitMs);
            }
        }
    }

    private boolean isRateLimited(HttpClientErrorException e) {
        int status = e.getStatusCode().value();
        if (status == 429) {
            return true;
        }
        HttpHeaders headers = e.getResponseHeaders();
        return status == 403 && headers != null
                && (headers.containsKey(HttpHeaders.RETRY_AFTER)
                || "0".equals(headers.getFirst(HEADER_REMAINING))
                || e.getResponseBodyAsString().toLowerCase().contains(RATE_LIMIT_MESSAGE));
    }

    private void waitIfQuotaIsLow(HttpHeaders headers) {
        OptionalLong remaining = longHeader(headers, HEADER_REMAINING);
        if (remaining.isEmpty() || remaining.getAsLong() >= LOW_QUOTA) {
            return;
        }
        long waitMs = Math.min(waitMillis(headers), MAX_WAIT_MS);
        log.warn("GitHub quota low (remaining={}); waiting {} ms", remaining.getAsLong(), waitMs);
        sleeper.sleep(waitMs);
    }

    /** Prefers {@code Retry-After}, then the quota reset time, then a short default. */
    private long waitMillis(HttpHeaders headers) {
        OptionalLong retryAfterSeconds = longHeader(headers, HttpHeaders.RETRY_AFTER);
        if (retryAfterSeconds.isPresent()) {
            return Math.max(0L, retryAfterSeconds.getAsLong() * 1_000L);
        }
        OptionalLong resetEpochSeconds = longHeader(headers, HEADER_RESET);
        if (resetEpochSeconds.isPresent()) {
            return Math.max(0L, resetEpochSeconds.getAsLong() * 1_000L - clock.millis());
        }
        return DEFAULT_WAIT_MS;
    }

    private static OptionalLong longHeader(HttpHeaders headers, String name) {
        String value = headers == null ? null : headers.getFirst(name);
        if (value == null) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }
}
