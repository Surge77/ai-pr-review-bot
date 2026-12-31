package com.aireviewer.llm;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aireviewer.config.LlmProperties;
import com.aireviewer.llm.ReviewMetrics.LlmFailure;
import com.aireviewer.model.ReviewFeedback;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

/**
 * Runs an LLM code review for a single diff chunk via Spring AI.
 *
 * <p>Each call runs on a virtual thread and is bounded by a timeout. A semaphore
 * caps how many calls are in flight across all PRs, and a {@link RequestPacer} how
 * many start per minute, because the provider's rate limit, not our threads, is the
 * scarce resource. Provider failures (timeout,
 * transport, unusable answer) return an empty {@link Optional}, so the caller can
 * mark just that file as failed and carry on.
 */
@Slf4j
@Service
public class LLMReviewService {

    private final ChatClient chatClient;
    private final PromptTemplateLoader promptLoader;
    private final ReviewFeedbackParser feedbackParser;
    private final LlmProperties properties;
    private final ReviewMetrics metrics;
    private final RequestPacer pacer;
    private final Semaphore permits;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public LLMReviewService(ChatClient chatClient, PromptTemplateLoader promptLoader,
                            ReviewFeedbackParser feedbackParser, LlmProperties properties,
                            ReviewMetrics metrics, RequestPacer pacer) {
        this.chatClient = chatClient;
        this.promptLoader = promptLoader;
        this.feedbackParser = feedbackParser;
        this.properties = properties;
        this.metrics = metrics;
        this.pacer = pacer;
        this.permits = new Semaphore(properties.maxConcurrency());
    }

    /**
     * Reviews one line-numbered diff chunk, waiting for its turn first.
     *
     * @param filename the file under review
     * @param diff     the line-numbered diff
     * @return the feedback, or empty if the LLM failed, timed out, or gave an
     *         unusable answer
     * @throws ReviewAbortedException if interrupted or the application is stopping
     */
    public Optional<ReviewFeedback> review(String filename, String diff) {
        String prompt = promptLoader.render(filename, diff);
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            throw aborted(filename, e);
        }
        try {
            pacer.awaitTurn();
            return callModel(filename, prompt).flatMap(this::parse);
        } catch (InterruptedException e) {
            throw aborted(filename, e);
        } finally {
            permits.release();
        }
    }

    private Optional<ReviewFeedback> parse(String answer) {
        Optional<ReviewFeedback> feedback = feedbackParser.parse(answer);
        if (feedback.isEmpty()) {
            metrics.llmFailed(LlmFailure.UNUSABLE_ANSWER);
        }
        return feedback;
    }

    private Optional<String> callModel(String filename, String prompt) {
        Future<String> call = executor.submit(() -> chatClient.prompt().user(prompt).call().content());
        try {
            return Optional.of(Objects.requireNonNullElse(
                    call.get(properties.timeoutSeconds(), TimeUnit.SECONDS), ""));
        } catch (TimeoutException e) {
            call.cancel(true);
            metrics.llmFailed(LlmFailure.TIMEOUT);
            log.error("LLM review timed out after {}s for {}", properties.timeoutSeconds(), filename);
            return Optional.empty();
        } catch (InterruptedException e) {
            call.cancel(true);
            throw aborted(filename, e);
        } catch (ExecutionException e) {
            if (executor.isShutdown()) {
                throw new ReviewAbortedException("Application is stopping; review of " + filename + " aborted", e);
            }
            metrics.llmFailed(LlmFailure.ERROR);
            log.error("LLM review failed for {}: {}", filename, e.getCause().getMessage());
            return Optional.empty();
        }
    }

    private static ReviewAbortedException aborted(String filename, InterruptedException e) {
        Thread.currentThread().interrupt();
        return new ReviewAbortedException("Review of " + filename + " interrupted", e);
    }

    /** Shuts down the review executor when the bean is destroyed. */
    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
