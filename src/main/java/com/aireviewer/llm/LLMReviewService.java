package com.aireviewer.llm;

import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aireviewer.config.LlmProperties;
import com.aireviewer.model.ReviewFeedback;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

/**
 * Runs an LLM code review for a single diff chunk via Spring AI.
 *
 * <p>Each call runs on a virtual thread and is bounded by a timeout. A semaphore
 * caps how many calls are in flight across all PRs, because the provider's rate
 * limit, not our threads, is the scarce resource. Provider failures (timeout,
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
    private final Semaphore permits;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public LLMReviewService(ChatClient chatClient, PromptTemplateLoader promptLoader,
                            ReviewFeedbackParser feedbackParser, LlmProperties properties) {
        this.chatClient = chatClient;
        this.promptLoader = promptLoader;
        this.feedbackParser = feedbackParser;
        this.properties = properties;
        this.permits = new Semaphore(properties.maxConcurrency());
    }

    /**
     * Reviews one line-numbered diff chunk, waiting for a free slot first.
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
            return callModel(filename, prompt).flatMap(feedbackParser::parse);
        } finally {
            permits.release();
        }
    }

    private Optional<String> callModel(String filename, String prompt) {
        Future<String> call = executor.submit(() -> chatClient.prompt().user(prompt).call().content());
        try {
            return Optional.ofNullable(call.get(properties.timeoutSeconds(), TimeUnit.SECONDS));
        } catch (TimeoutException e) {
            call.cancel(true);
            log.error("LLM review timed out after {}s for {}", properties.timeoutSeconds(), filename);
            return Optional.empty();
        } catch (InterruptedException e) {
            call.cancel(true);
            throw aborted(filename, e);
        } catch (ExecutionException e) {
            if (executor.isShutdown()) {
                throw new ReviewAbortedException("Application is stopping; review of " + filename + " aborted", e);
            }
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
