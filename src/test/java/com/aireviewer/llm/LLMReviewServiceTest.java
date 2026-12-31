package com.aireviewer.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.aireviewer.config.LlmProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.test.util.ReflectionTestUtils;

class LLMReviewServiceTest {

    private static final String CLEAN = "{\"summary\":\"ok\",\"issues\":[],\"approved\":true}";

    private ChatClient chatClient;
    private PromptTemplateLoader loader;
    private final MeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        loader = new PromptTemplateLoader();
        ReflectionTestUtils.invokeMethod(loader, "load");
    }

    private LLMReviewService service(int timeoutSeconds, int maxConcurrency) {
        LlmProperties properties = new LlmProperties(timeoutSeconds, maxConcurrency, 0);
        return new LLMReviewService(chatClient, loader, new ReviewFeedbackParser(new ObjectMapper()),
                properties, new ReviewMetrics(registry), new RequestPacer(properties));
    }

    private double failuresCounted(String reason) {
        return registry.get(ReviewMetrics.LLM_FAILURES).tag("reason", reason).counter().count();
    }

    private void modelAnswers(Answer<String> answer) {
        when(chatClient.prompt().user(anyString()).call().content()).thenAnswer(answer);
    }

    @Test
    void returns_parsed_feedback_for_a_valid_model_response() {
        modelAnswers(call -> CLEAN);

        assertThat(service(5, 1).review("Main.java", "diff"))
                .hasValueSatisfying(feedback -> assertThat(feedback.summary()).isEqualTo("ok"));
    }

    @Test
    void returns_empty_when_the_llm_call_fails() {
        modelAnswers(call -> {
            throw new IllegalStateException("provider unavailable");
        });

        assertThat(service(5, 1).review("Main.java", "diff")).isEmpty();
        assertThat(failuresCounted("error")).isEqualTo(1);
    }

    @Test
    void returns_empty_when_the_answer_is_not_a_review() {
        modelAnswers(call -> "Sorry, I cannot help with that.");

        assertThat(service(5, 1).review("Main.java", "diff")).isEmpty();
        assertThat(failuresCounted("unusable_answer")).isEqualTo(1);
    }

    @Test
    void returns_empty_when_the_model_takes_too_long() {
        modelAnswers(call -> {
            Thread.sleep(10_000);
            return CLEAN;
        });

        assertThat(service(1, 1).review("Main.java", "diff")).isEmpty();
        assertThat(failuresCounted("timeout")).isEqualTo(1);
    }

    @Test
    void never_exceeds_the_configured_number_of_parallel_calls() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        modelAnswers(call -> {
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            Thread.sleep(50);
            inFlight.decrementAndGet();
            return CLEAN;
        });
        LLMReviewService service = service(5, 2);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                executor.submit(() -> service.review("Main.java", "diff"));
            }
        }

        assertThat(peak).hasValue(2);
    }

    @Test
    void shutdown_aborts_the_review_instead_of_reporting_the_file_as_failed() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        modelAnswers(call -> {
            started.countDown();
            Thread.sleep(10_000);
            return CLEAN;
        });
        LLMReviewService service = service(30, 1);
        Thread.startVirtualThread(() -> {
            try {
                started.await();
                service.shutdown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertThatThrownBy(() -> service.review("Main.java", "diff"))
                .isInstanceOf(ReviewAbortedException.class);
    }
}
