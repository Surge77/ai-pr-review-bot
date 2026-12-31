package com.aireviewer.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Typed binding for {@code app.review.*}: bounds on how much work one PR can cause.
 *
 * @param maxFiles      most files sent to the LLM per review; the rest are listed
 *                      in the review as not covered and picked up on the next push
 * @param maxChunkChars size limit of one line-numbered diff chunk
 * @param maxDuration   time budget for all LLM calls of one review; the Kafka poll
 *                      interval is derived from it
 */
@ConfigurationProperties(prefix = "app.review")
public record ReviewProperties(
        @DefaultValue("300") int maxFiles,
        @DefaultValue("12000") int maxChunkChars,
        @DefaultValue("10m") Duration maxDuration) {

    private static final int MIN_CHUNK_CHARS = 2_500;

    public ReviewProperties {
        if (maxFiles <= 0) {
            throw new IllegalArgumentException("app.review.max-files must be positive");
        }
        if (maxChunkChars < MIN_CHUNK_CHARS) {
            throw new IllegalArgumentException("app.review.max-chunk-chars must be at least " + MIN_CHUNK_CHARS);
        }
        if (!maxDuration.isPositive()) {
            throw new IllegalArgumentException("app.review.max-duration must be positive");
        }
    }
}
