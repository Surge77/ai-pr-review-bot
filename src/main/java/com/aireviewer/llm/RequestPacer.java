package com.aireviewer.llm;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import com.aireviewer.config.LlmProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Keeps this instance below the provider's requests-per-minute limit. Requests go out
 * at once while the last minute has room, so small PRs are not slowed down; further
 * ones wait their turn. Without this, a large PR uses up the limit, all waiting files
 * retry at the same moments, and some of them run out of retries.
 */
@Component
public class RequestPacer {

    private static final long WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

    private final int requestsPerMinute;
    private final LongSupplier nanoClock;
    private final NanoSleeper sleeper;
    private final Deque<Long> sent = new ArrayDeque<>();
    private final ReentrantLock turn = new ReentrantLock(true);

    /** Pauses the current thread; replaced in tests. */
    interface NanoSleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    @Autowired
    public RequestPacer(LlmProperties properties) {
        this(properties.requestsPerMinute(), System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    RequestPacer(int requestsPerMinute, LongSupplier nanoClock, NanoSleeper sleeper) {
        this.requestsPerMinute = requestsPerMinute;
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
    }

    /**
     * Returns once another request may be sent, in order of arrival.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void awaitTurn() throws InterruptedException {
        if (requestsPerMinute == 0) {
            return;
        }
        turn.lockInterruptibly();
        try {
            if (sent.size() == requestsPerMinute) {
                long wait = sent.getFirst() + WINDOW_NANOS - nanoClock.getAsLong();
                if (wait > 0) {
                    sleeper.sleep(wait);
                }
                sent.removeFirst();
            }
            sent.addLast(nanoClock.getAsLong());
        } finally {
            turn.unlock();
        }
    }
}
