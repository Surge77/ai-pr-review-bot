package com.aireviewer.kafka;

import java.util.concurrent.TimeUnit;

import com.aireviewer.model.PullRequestEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Kafka-backed {@link PullRequestEventPublisher}. Sends events as JSON keyed by
 * {@link PullRequestEvent#partitionKey()} to {@link KafkaTopics#REVIEW_REQUESTED} and
 * waits for the broker's acknowledgment.
 *
 * <p>GitHub counts a delivery as failed after 10 seconds. The wait here and the
 * producer's {@code max.block.ms} together stay below that, so the caller can still
 * answer with an error that shows up in GitHub's delivery log.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KafkaPullRequestEventPublisher implements PullRequestEventPublisher {

    private static final long ACK_TIMEOUT_SECONDS = 4;

    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Override
    public void publish(PullRequestEvent event) {
        String key = event.partitionKey();
        try {
            kafkaTemplate.send(KafkaTopics.REVIEW_REQUESTED, key, event)
                    .get(ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventPublishException("Interrupted while publishing event " + key, e);
        } catch (Exception e) {
            throw new EventPublishException("Kafka did not confirm event " + key, e);
        }
        log.info("Published PR event key={} to {}", key, KafkaTopics.REVIEW_REQUESTED);
    }
}
