package com.aireviewer.config;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import com.aireviewer.kafka.KafkaTopics;
import com.aireviewer.model.PullRequestEvent;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.util.backoff.FixedBackOff;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Kafka consumer wiring for the review pipeline. Review events are retried with
 * exponential backoff and then dead-lettered; dead-lettered events are retried in
 * place until they are recorded. Offsets are committed manually.
 */
@Configuration
@RequiredArgsConstructor
public class KafkaConsumerConfig {

    private static final String CONSUMER_GROUP = "pr-review-group";
    private static final double BACKOFF_MULTIPLIER = 4.0;
    /** Time a review may spend outside the LLM calls: GitHub calls, rate-limit waits, audit. */
    private static final Duration POLL_MARGIN = Duration.ofMinutes(10);

    private final KafkaConnectionDetails kafkaConnectionDetails;
    private final KafkaConsumerProperties properties;
    private final ReviewProperties reviewProperties;

    /**
     * Consumer factory deserializing keys as strings and values as
     * {@link PullRequestEvent} JSON, wrapped in an {@link ErrorHandlingDeserializer}
     * so a poison (unparseable) record is dead-lettered rather than looping.
     *
     * <p>Kafka expects the next poll within {@code max.poll.interval.ms} and
     * otherwise hands the partition to another consumer, which would review the same
     * PR again. The interval is therefore derived from the review time budget, and
     * each poll fetches a single event.
     *
     * @return the configured consumer factory
     */
    @Bean
    public ConsumerFactory<String, PullRequestEvent> reviewConsumerFactory() {
        long maxPollIntervalMs = reviewProperties.maxDuration().plus(POLL_MARGIN).toMillis();
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaConnectionDetails.getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, CONSUMER_GROUP);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        config.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, Math.toIntExact(maxPollIntervalMs));

        JsonDeserializer<PullRequestEvent> jsonDeserializer =
                new JsonDeserializer<>(PullRequestEvent.class);
        jsonDeserializer.addTrustedPackages("com.aireviewer.model");

        return new DefaultKafkaConsumerFactory<>(
                config,
                new StringDeserializer(),
                new ErrorHandlingDeserializer<>(jsonDeserializer));
    }

    /**
     * Listener container factory for review events. Failed records are retried with
     * exponential backoff, then routed to {@link KafkaTopics#REVIEW_FAILED} on the
     * same partition. Errors a retry cannot fix (bad token, deleted PR) are
     * dead-lettered at once.
     *
     * @param consumerFactory the review consumer factory
     * @param kafkaTemplate   template used to publish to the dead-letter topic
     * @return the configured listener container factory
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, PullRequestEvent> reviewListenerContainerFactory(
            ConsumerFactory<String, PullRequestEvent> consumerFactory,
            KafkaTemplate<String, Object> kafkaTemplate) {
        var recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(KafkaTopics.REVIEW_FAILED, record.partition()));
        var backOff = new ExponentialBackOffWithMaxRetries(properties.maxRetries());
        backOff.setInitialInterval(properties.retryInterval().toMillis());
        backOff.setMultiplier(BACKOFF_MULTIPLIER);

        var errorHandler = new DefaultErrorHandler(recoverer, backOff);
        errorHandler.addNotRetryableExceptions(
                HttpClientErrorException.Unauthorized.class, HttpClientErrorException.NotFound.class);

        var factory = manualAckFactory(consumerFactory, errorHandler);
        factory.setConcurrency(properties.concurrency());
        return factory;
    }

    /**
     * Listener container factory for the dead-letter topic. It must not publish back
     * to that topic, so a failure to record an event (database down) is retried in
     * place until it succeeds. Unparseable records are logged and dropped.
     *
     * @param consumerFactory the review consumer factory
     * @return the configured listener container factory
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, PullRequestEvent> deadLetterListenerContainerFactory(
            ConsumerFactory<String, PullRequestEvent> consumerFactory) {
        var backOff = new FixedBackOff(
                properties.deadLetterRetryInterval().toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS);
        return manualAckFactory(consumerFactory, new DefaultErrorHandler(backOff));
    }

    private static ConcurrentKafkaListenerContainerFactory<String, PullRequestEvent> manualAckFactory(
            ConsumerFactory<String, PullRequestEvent> consumerFactory, DefaultErrorHandler errorHandler) {
        // With manual acks, a recovered record's offset is only committed on request.
        // Without this, a restart would process dead-lettered events again.
        errorHandler.setCommitRecovered(true);
        var factory = new ConcurrentKafkaListenerContainerFactory<String, PullRequestEvent>();
        factory.setConsumerFactory(consumerFactory);
        factory.getContainerProperties().setAckMode(AckMode.MANUAL_IMMEDIATE);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }
}
