package com.aireviewer.llm;

import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.config.ReviewProperties;
import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.github.GitHubApiClient;
import com.aireviewer.github.ReviewPublisher;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import com.aireviewer.websocket.ReviewProgressPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReviewOrchestratorTest {

    private static final FileDiff A = file("A.java");
    private static final FileDiff B = file("B.java");
    private static final ReviewFeedback CLEAN = new ReviewFeedback("ok", List.of(), true);

    @Mock private GitHubApiClient gitHubApiClient;
    @Mock private CacheCheckService cacheCheckService;
    @Mock private FileReviewer fileReviewer;
    @Mock private ReviewPublisher reviewPublisher;
    @Mock private AuditLogService auditLogService;
    @Mock private ReviewProgressPublisher progressPublisher;
    private final MeterRegistry registry = new SimpleMeterRegistry();

    private void process(int maxFiles, Duration maxDuration, FileDiff... files) {
        when(gitHubApiClient.fetchChangedFiles(event())).thenReturn(List.of(files));
        ReviewProperties properties = new ReviewProperties(maxFiles, 12_000, maxDuration);
        new ReviewOrchestrator(gitHubApiClient, new DiffParserService(new DiffLineMapper(), properties),
                cacheCheckService, fileReviewer, reviewPublisher, auditLogService, progressPublisher, properties,
                new ReviewMetrics(registry))
                .process(event());
    }

    private void process(FileDiff... files) {
        process(300, Duration.ofSeconds(30), files);
    }

    private double filesCounted(String outcome) {
        return registry.get(ReviewMetrics.FILES).tag("outcome", outcome).counter().count();
    }

    private void reviewSucceeds(FileDiff file) {
        when(fileReviewer.review(event(), file)).thenReturn(Optional.of(new ReviewedFile(file, CLEAN)));
    }

    private ReviewOutcome published() {
        ArgumentCaptor<ReviewOutcome> outcome = ArgumentCaptor.forClass(ReviewOutcome.class);
        verify(reviewPublisher).publish(eq(event()), outcome.capture());
        return outcome.getValue();
    }

    @Test
    void publishes_reviewed_files_in_order_and_streams_progress() {
        reviewSucceeds(A);
        reviewSucceeds(B);

        process(A, B);

        assertThat(published().reviewed()).extracting(ReviewedFile::file).containsExactly(A, B);
        verify(progressPublisher).started(event(), 2);
        verify(progressPublisher).fileReviewed(eq(event()), eq("A.java"), eq(2), anyInt());
        verify(progressPublisher).fileReviewed(eq(event()), eq("B.java"), eq(2), anyInt());
        verify(progressPublisher).completed(eq(event()), eq(2), eq(2), anyString());
    }

    @Test
    void files_already_covered_by_a_posted_review_are_skipped() {
        when(cacheCheckService.isPosted(event(), A)).thenReturn(true);

        process(A);

        verify(auditLogService).recordSkipped(event(), A);
        verifyNoInteractions(fileReviewer);
        assertThat(published().isEmpty()).isTrue();
        assertThat(filesCounted("skipped")).isEqualTo(1);
    }

    @Test
    void a_failed_file_is_audited_and_reported_without_stopping_the_others() {
        when(fileReviewer.review(event(), A)).thenReturn(Optional.empty());
        reviewSucceeds(B);

        process(A, B);

        ReviewOutcome outcome = published();
        assertThat(outcome.failed()).containsExactly(A);
        assertThat(outcome.reviewed()).extracting(ReviewedFile::file).containsExactly(B);
        assertThat(filesCounted("failed")).isEqualTo(1);
        assertThat(filesCounted("reviewed")).isEqualTo(1);
        verify(auditLogService).recordFileFailure(event(), A);
        verify(progressPublisher).fileFailed(eq(event()), eq("A.java"), eq(2), anyInt());
    }

    @Test
    void binary_files_are_ignored_but_omitted_patches_are_reported() {
        FileDiff binary = new FileDiff("img.png", "added", null, "s", 0, 0);
        FileDiff huge = new FileDiff("dump.sql", "added", null, "s", 40_000, 0);

        process(binary, huge);

        assertThat(published()).isEqualTo(new ReviewOutcome(List.of(), List.of(), List.of(huge), List.of()));
        verifyNoInteractions(fileReviewer, auditLogService);
    }

    @Test
    void files_over_the_limit_are_deferred() {
        reviewSucceeds(A);

        process(1, Duration.ofSeconds(30), A, B);

        assertThat(published().deferred()).containsExactly(B);
        verify(fileReviewer, never()).review(event(), B);
    }

    @Test
    void files_are_reviewed_in_parallel() {
        CountDownLatch bothRunning = new CountDownLatch(2);
        when(fileReviewer.review(eq(event()), any())).thenAnswer(call -> {
            bothRunning.countDown();
            return bothRunning.await(10, TimeUnit.SECONDS)
                    ? Optional.of(new ReviewedFile(call.getArgument(1), CLEAN)) : Optional.empty();
        });

        process(A, B);

        assertThat(published().reviewed()).hasSize(2);
    }

    @Test
    void files_unfinished_when_the_time_budget_ends_count_as_failed() {
        reviewSucceeds(A);
        when(fileReviewer.review(event(), B)).thenAnswer(call -> {
            Thread.sleep(20_000);
            return Optional.empty();
        });

        process(300, Duration.ofMillis(500), A, B);

        assertThat(published().failed()).containsExactly(B);
        assertThat(published().reviewed()).hasSize(1);
    }

    @Test
    void infrastructure_errors_propagate_so_the_event_is_retried() {
        when(fileReviewer.review(event(), A)).thenThrow(new IllegalStateException("database down"));

        assertThatThrownBy(() -> process(A)).hasRootCauseMessage("database down");
        verifyNoInteractions(reviewPublisher);
    }
}
