package com.aireviewer.kafka;

import static com.aireviewer.TestData.REVIEW_PROPERTIES;
import static com.aireviewer.TestData.event;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.config.KafkaConsumerConfig;
import com.aireviewer.config.KafkaConsumerProperties;
import com.aireviewer.config.ReviewProperties;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.web.client.HttpClientErrorException;

/** Retry, dead-letter, and offset behavior on an in-JVM broker (no Docker). */
class KafkaErrorHandlingTest {

    private static final TopicPartition REQUESTED = new TopicPartition(KafkaTopics.REVIEW_REQUESTED, 0);
    private static final TopicPartition FAILED = new TopicPartition(KafkaTopics.REVIEW_FAILED, 0);
    private static final int MAX_RETRIES = 2;
    private static final ReviewProcessor PROCESSOR = mock(ReviewProcessor.class);
    private static final AuditLogService AUDIT = mock(AuditLogService.class);

    private static EmbeddedKafkaKraftBroker broker;
    private static AnnotationConfigApplicationContext context;
    private static Admin admin;
    private long deadLettersBefore;

    @BeforeAll
    static void start() {
        broker = new EmbeddedKafkaKraftBroker(1, 1, KafkaTopics.REVIEW_REQUESTED, KafkaTopics.REVIEW_FAILED);
        broker.afterPropertiesSet();
        context = new AnnotationConfigApplicationContext(PipelineConfig.class);
        admin = Admin.create(Map.of("bootstrap.servers", broker.getBrokersAsString()));
    }

    @AfterAll
    static void stop() {
        admin.close();
        context.close();
        broker.destroy();
    }

    @BeforeEach
    void setUp() {
        reset(PROCESSOR, AUDIT);
        deadLettersBefore = endOffset(FAILED);
    }

    @Test
    void a_failing_event_is_retried_dead_lettered_recorded_and_committed() {
        doThrow(new IllegalStateException("github down")).when(PROCESSOR).process(any());

        publish("d-retry");

        awaitUntil(() -> verify(AUDIT).recordFailure(event("d-retry")));
        verify(PROCESSOR, times(1 + MAX_RETRIES)).process(event("d-retry"));
        awaitUntil(() -> assertThat(committedOffset()).isEqualTo(endOffset(REQUESTED)));
    }

    @Test
    void errors_a_retry_cannot_fix_are_dead_lettered_at_once() {
        doThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null))
                .when(PROCESSOR).process(any());

        publish("d-gone");

        awaitUntil(() -> verify(AUDIT).recordFailure(event("d-gone")));
        verify(PROCESSOR).process(event("d-gone"));
    }

    @Test
    void a_dead_letter_that_cannot_be_recorded_is_retried_in_place() {
        doThrow(new IllegalStateException("github down")).when(PROCESSOR).process(any());
        when(AUDIT.recordFailure(any()))
                .thenThrow(new IllegalStateException("database down"))
                .thenThrow(new IllegalStateException("database down"))
                .thenReturn(null);

        publish("d-db");

        awaitUntil(() -> verify(AUDIT, times(3)).recordFailure(event("d-db")));
        assertThat(endOffset(FAILED) - deadLettersBefore).isEqualTo(1);
    }

    @Test
    void an_unparseable_event_does_not_block_the_next_one() {
        var raw = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(
                Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()),
                new StringSerializer(), new StringSerializer()));
        raw.send(KafkaTopics.REVIEW_REQUESTED, "k", "{not json");
        raw.flush();
        raw.destroy();
        clearInvocations(PROCESSOR);

        publish("d-next");

        awaitUntil(() -> verify(PROCESSOR).process(event("d-next")));
        assertThat(endOffset(FAILED) - deadLettersBefore).isEqualTo(1);
    }

    @Test
    void the_poll_interval_always_exceeds_the_review_time_budget() {
        Map<String, Object> config = context.getBean(ConsumerFactory.class).getConfigurationProperties();

        assertThat((Integer) config.get(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG))
                .isGreaterThan((int) REVIEW_PROPERTIES.maxDuration().toMillis());
        assertThat(config).containsEntry(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
    }

    @SuppressWarnings("unchecked")
    private static void publish(String deliveryId) {
        context.getBean(KafkaTemplate.class).send(KafkaTopics.REVIEW_REQUESTED, "k", event(deliveryId));
    }

    private static void awaitUntil(org.awaitility.core.ThrowingRunnable assertion) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(assertion);
    }

    private static long endOffset(TopicPartition partition) {
        try {
            return admin.listOffsets(Map.of(partition, OffsetSpec.latest())).partitionResult(partition).get().offset();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long committedOffset() throws Exception {
        var offset = admin.listConsumerGroupOffsets("pr-review-group").partitionsToOffsetAndMetadata().get().get(REQUESTED);
        return offset == null ? -1 : offset.offset();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableKafka
    @Import({KafkaConsumerConfig.class, ReviewRequestConsumer.class, ReviewFailedConsumer.class})
    static class PipelineConfig {

        @Bean
        KafkaConnectionDetails kafkaConnectionDetails() {
            return () -> List.of(broker.getBrokersAsString());
        }

        @Bean
        KafkaConsumerProperties kafkaConsumerProperties() {
            return new KafkaConsumerProperties(1, MAX_RETRIES, Duration.ofMillis(50), Duration.ofMillis(50));
        }

        @Bean
        ReviewProperties reviewProperties() {
            return REVIEW_PROPERTIES;
        }

        @Bean
        KafkaTemplate<String, Object> kafkaTemplate() {
            return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(
                    Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()),
                    new StringSerializer(), new JsonSerializer<>()));
        }

        @Bean
        ReviewProcessor reviewProcessor() {
            return PROCESSOR;
        }

        @Bean
        AuditLogService auditLogService() {
            return AUDIT;
        }
    }
}
