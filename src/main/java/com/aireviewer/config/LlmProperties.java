package com.aireviewer.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Typed binding for {@code app.llm.*}.
 *
 * @param timeoutSeconds maximum seconds to wait for one LLM call, retries included
 * @param maxConcurrency most LLM calls in flight at once, across all PRs
 */
@ConfigurationProperties(prefix = "app.llm")
public record LlmProperties(
        @DefaultValue("60") int timeoutSeconds,
        @DefaultValue("4") int maxConcurrency) {

    public LlmProperties {
        if (timeoutSeconds <= 0) {
            throw new IllegalArgumentException("app.llm.timeout-seconds must be positive");
        }
        if (maxConcurrency <= 0) {
            throw new IllegalArgumentException("app.llm.max-concurrency must be positive");
        }
    }
}
