package com.aireviewer.github;

import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.config.GitHubProperties;
import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.ResourceAccessException;

@ExtendWith(MockitoExtension.class)
class ReviewPublisherTest {

    private static final FileDiff A = file("A.java");
    private static final FileDiff B = file("B.java");
    private static final FileDiff HUGE = new FileDiff("Huge.sql", "added", null, "s", 40_000, 0);
    private static final ReviewFeedback CLEAN = new ReviewFeedback("fine", List.of(), true);

    @Mock private GitHubApiClient gitHubApiClient;
    @Mock private CacheCheckService cacheCheckService;

    private ReviewPublisher publisher(boolean postComments) {
        return new ReviewPublisher(new ReviewCommentAssembler(new DiffLineMapper()), gitHubApiClient,
                cacheCheckService, new GitHubProperties("https://api.github.com", "tok", postComments));
    }

    private static ReviewOutcome outcome(List<ReviewedFile> reviewed, List<FileDiff> failed, List<FileDiff> tooLarge) {
        return new ReviewOutcome(reviewed, failed, tooLarge, List.of());
    }

    private String postedBody() {
        ArgumentCaptor<PrReview> review = ArgumentCaptor.forClass(PrReview.class);
        verify(gitHubApiClient).postReview(eq(event()), review.capture());
        return review.getValue().body();
    }

    @Test
    void marks_covered_files_only_after_github_accepted_the_review() {
        publisher(true).publish(event(), outcome(List.of(new ReviewedFile(A, CLEAN)), List.of(B), List.of(HUGE)));

        InOrder order = inOrder(gitHubApiClient, cacheCheckService);
        order.verify(gitHubApiClient).postReview(eq(event()), any());
        order.verify(cacheCheckService).markPosted(event(), List.of(A, HUGE)); // B failed: must be retried
    }

    @Test
    void a_failed_post_propagates_and_marks_nothing() {
        doThrow(new ResourceAccessException("timeout")).when(gitHubApiClient).postReview(any(), any());

        assertThatThrownBy(() -> publisher(true).publish(event(),
                outcome(List.of(new ReviewedFile(A, CLEAN)), List.of(), List.of())))
                .isInstanceOf(ResourceAccessException.class);
        verify(cacheCheckService, never()).markPosted(any(), any());
    }

    @Test
    void does_not_repost_a_review_that_an_earlier_attempt_already_posted() {
        when(gitHubApiClient.hasReviewContaining(eq(event()), contains("d-1"))).thenReturn(true);

        publisher(true).publish(event(), outcome(List.of(new ReviewedFile(A, CLEAN, true)), List.of(B), List.of()));

        verify(gitHubApiClient, never()).postReview(any(), any());
        verify(cacheCheckService).markPosted(event(), List.of(A));
    }

    @Test
    void posts_only_new_results_when_the_earlier_review_is_already_there() {
        when(gitHubApiClient.hasReviewContaining(eq(event()), contains("d-1"))).thenReturn(true);

        publisher(true).publish(event(), outcome(
                List.of(new ReviewedFile(A, CLEAN, true), new ReviewedFile(B, CLEAN)), List.of(), List.of()));

        assertThat(postedBody()).contains("No issues found in 1 file(s)");
        verify(cacheCheckService).markPosted(event(), List.of(B));
    }

    @Test
    void posts_cached_feedback_when_the_earlier_attempt_never_reached_github() {
        when(gitHubApiClient.hasReviewContaining(any(), any())).thenReturn(false);

        publisher(true).publish(event(), outcome(List.of(new ReviewedFile(A, CLEAN, true)), List.of(), List.of()));

        assertThat(postedBody()).startsWith("<!-- ai-pr-review:d-1 -->");
        verify(cacheCheckService).markPosted(event(), List.of(A));
    }

    @Test
    void tells_the_author_when_every_file_failed() {
        publisher(true).publish(event(), outcome(List.of(), List.of(A), List.of()));

        assertThat(postedBody()).contains("Not reviewed").contains("A.java");
    }

    @Test
    void posts_nothing_for_an_empty_outcome_or_in_dry_run() {
        publisher(true).publish(event(), outcome(List.of(), List.of(), List.of()));
        publisher(false).publish(event(), outcome(List.of(new ReviewedFile(A, CLEAN)), List.of(), List.of()));

        verifyNoInteractions(gitHubApiClient, cacheCheckService);
    }
}
