package com.aireviewer.llm;

import java.time.Duration;
import java.util.Locale;

import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Records how reviews turn out. Tokens and latency per LLM call are not counted here,
 * because Spring AI already reports them ({@code gen_ai.client.*}).
 */
@Component
@RequiredArgsConstructor
public class ReviewMetrics {

    static final String DURATION = "review.duration";
    static final String FILES = "review.files";
    static final String LLM_FAILURES = "review.llm.failures";

    private final MeterRegistry registry;

    /** Why an LLM call produced no feedback. */
    enum LlmFailure { TIMEOUT, ERROR, UNUSABLE_ANSWER }

    /**
     * Records a completed review: its duration and the fate of each file. The share of
     * {@code skipped} files is the cache hit rate.
     *
     * @param outcome  what happened to the files that needed attention
     * @param skipped  number of files a posted review already covered
     * @param duration time from picking up the event to the posted review
     */
    public void reviewCompleted(ReviewOutcome outcome, int skipped, Duration duration) {
        long reused = outcome.reviewed().stream().filter(ReviewedFile::fromCache).count();
        countFiles("reviewed", outcome.reviewed().size() - reused);
        countFiles("reused", reused);
        countFiles("skipped", skipped);
        countFiles("failed", outcome.failed().size());
        countFiles("too_large", outcome.tooLarge().size());
        countFiles("deferred", outcome.deferred().size());
        registry.timer(DURATION).record(duration);
    }

    /**
     * Counts an LLM call that produced no feedback.
     *
     * @param reason why
     */
    void llmFailed(LlmFailure reason) {
        registry.counter(LLM_FAILURES, "reason", reason.name().toLowerCase(Locale.ROOT)).increment();
    }

    private void countFiles(String outcome, long count) {
        registry.counter(FILES, "outcome", outcome).increment(count);
    }
}
