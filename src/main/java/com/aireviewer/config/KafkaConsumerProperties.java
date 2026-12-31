package com.aireviewer.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Typed binding for {@code app.kafka.*}.
 *
 * @param concurrency             PRs reviewed at the same time by this instance; more
 *                                than the topic's partition count has no effect
 * @param maxRetries              retries before an event is dead-lettered
 * @param retryInterval           wait before the first retry; each further wait is four
 *                                times longer (1s, 4s, 16s by default)
 * @param deadLetterRetryInterval wait between attempts to record a dead-lettered event
 */
@ConfigurationProperties(prefix = "app.kafka")
public record KafkaConsumerProperties(
        @DefaultValue("3") int concurrency,
        @DefaultValue("3") int maxRetries,
        @DefaultValue("1s") Duration retryInterval,
        @DefaultValue("5s") Duration deadLetterRetryInterval) {
}
