package com.aireviewer.llm;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.config.ReviewProperties;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.github.GitHubApiClient;
import com.aireviewer.github.ReviewPublisher;
import com.aireviewer.kafka.ReviewProcessor;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import com.aireviewer.websocket.ReviewProgressPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Real {@link ReviewProcessor}: fetches a PR's changed files, skips those already
 * covered by a posted review, reviews the rest in parallel, and publishes one
 * consolidated review. Marked {@link Primary} so it supersedes the placeholder
 * processor.
 *
 * <p>An LLM failure affects only its own file, which the posted review lists as not
 * reviewed. Infrastructure failures (GitHub, database) propagate, so the consumer
 * retries the event; feedback that was already paid for is reused from the cache.
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class ReviewOrchestrator implements ReviewProcessor {

    private final GitHubApiClient gitHubApiClient;
    private final DiffParserService diffParserService;
    private final CacheCheckService cacheCheckService;
    private final FileReviewer fileReviewer;
    private final ReviewPublisher reviewPublisher;
    private final AuditLogService auditLogService;
    private final ReviewProgressPublisher progressPublisher;
    private final ReviewProperties properties;
    private final ReviewMetrics metrics;

    @Override
    public void process(PullRequestEvent event) {
        long start = System.nanoTime();
        List<FileDiff> files = gitHubApiClient.fetchChangedFiles(event);
        log.info("Reviewing {} changed file(s) for {}", files.size(), event.partitionKey());
        progressPublisher.started(event, files.size());
        Run run = new Run(event, files.size(), new AtomicInteger());

        List<FileDiff> pending = new ArrayList<>();
        List<FileDiff> tooLarge = new ArrayList<>();
        int skipped = 0;
        for (FileDiff file : files) {
            boolean patchOmitted = diffParserService.isPatchOmitted(file);
            if (!patchOmitted && !diffParserService.isReviewable(file)) {
                run.fileDone(); // binary, or renamed without changes: nothing to review
            } else if (cacheCheckService.isPosted(event, file)) {
                skipped++;
                auditLogService.recordSkipped(event, file);
                progressPublisher.fileSkipped(event, file.filename(), run.total(), run.fileDone());
            } else {
                (patchOmitted ? tooLarge : pending).add(file);
            }
        }

        int limit = Math.min(properties.maxFiles(), pending.size());
        List<FileDiff> deferred = pending.subList(limit, pending.size());
        ReviewOutcome outcome = reviewAll(run, pending.subList(0, limit), tooLarge, deferred);
        reviewPublisher.publish(event, outcome);
        metrics.reviewCompleted(outcome, skipped, Duration.ofNanos(System.nanoTime() - start));
        progressPublisher.completed(event, files.size(), files.size(),
                "Review complete — " + outcome.reviewed().size() + " file(s) reviewed");
    }

    private ReviewOutcome reviewAll(Run run, List<FileDiff> files, List<FileDiff> tooLarge, List<FileDiff> deferred) {
        List<Future<Optional<ReviewedFile>>> results = reviewInParallel(run, files);
        List<ReviewedFile> reviewed = new ArrayList<>();
        List<FileDiff> failed = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            Optional<ReviewedFile> result = resultOf(results.get(i), run);
            if (result.isPresent()) {
                reviewed.add(result.get());
            } else {
                FileDiff file = files.get(i);
                failed.add(file);
                auditLogService.recordFileFailure(run.event(), file);
                progressPublisher.fileFailed(run.event(), file.filename(), run.total(), run.fileDone());
            }
        }
        return new ReviewOutcome(reviewed, failed, tooLarge, deferred);
    }

    /** Returns one finished or cancelled future per file, in order, within the time budget. */
    private List<Future<Optional<ReviewedFile>>> reviewInParallel(Run run, List<FileDiff> files) {
        List<Callable<Optional<ReviewedFile>>> tasks = new ArrayList<>();
        for (FileDiff file : files) {
            tasks.add(() -> reviewOne(run, file));
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            return executor.invokeAll(tasks, properties.maxDuration().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReviewAbortedException("Review of " + run.event().partitionKey() + " interrupted", e);
        }
    }

    private Optional<ReviewedFile> reviewOne(Run run, FileDiff file) {
        Optional<ReviewedFile> result = fileReviewer.review(run.event(), file);
        if (result.isPresent()) {
            progressPublisher.fileReviewed(run.event(), file.filename(), run.total(), run.fileDone());
        }
        return result;
    }

    /** A file the time budget did not cover counts as failed; infrastructure errors propagate. */
    private static Optional<ReviewedFile> resultOf(Future<Optional<ReviewedFile>> future, Run run) {
        return switch (future.state()) {
            case SUCCESS -> future.resultNow();
            case CANCELLED -> Optional.empty();
            default -> throw new IllegalStateException(
                    "Review of " + run.event().partitionKey() + " failed", future.exceptionNow());
        };
    }

    /** One review run; counts files as they finish, from several threads. */
    private record Run(PullRequestEvent event, int total, AtomicInteger done) {

        int fileDone() {
            return done.incrementAndGet();
        }
    }
}
