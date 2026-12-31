package com.aireviewer.github;

import java.util.List;
import java.util.stream.Stream;

import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.config.GitHubProperties;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.PullRequestEvent;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Posts the review of one PR event and only then marks its files as covered, so a
 * failed post is retried instead of being forgotten.
 *
 * <p>If an earlier attempt crashed (or timed out) between those two steps, its
 * review may already be on the PR. Every review therefore carries an invisible
 * marker with the delivery id, which is looked up before cached feedback is posted.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewPublisher {

    private final ReviewCommentAssembler assembler;
    private final GitHubApiClient gitHubApiClient;
    private final CacheCheckService cacheCheckService;
    private final GitHubProperties properties;

    /**
     * Posts the outcome as one consolidated review.
     *
     * @param event   the PR event
     * @param outcome what happened to each file
     * @throws org.springframework.web.client.RestClientException if GitHub did not
     *         accept the review
     */
    public void publish(PullRequestEvent event, ReviewOutcome outcome) {
        if (outcome.isEmpty()) {
            return;
        }
        if (!properties.postComments()) {
            log.info("Comment posting disabled (dry-run); not posting review for {}", event.partitionKey());
            return;
        }
        String marker = marker(event);
        ReviewOutcome pending = withoutAlreadyPosted(event, outcome, marker);
        if (pending.isEmpty()) {
            return;
        }
        PrReview review = assembler.assemble(pending, marker);
        gitHubApiClient.postReview(event, review);
        cacheCheckService.markPosted(event, coveredFiles(pending));
    }

    private ReviewOutcome withoutAlreadyPosted(PullRequestEvent event, ReviewOutcome outcome, String marker) {
        List<ReviewedFile> fromEarlierAttempt = outcome.reviewed().stream().filter(ReviewedFile::fromCache).toList();
        if (fromEarlierAttempt.isEmpty() || !gitHubApiClient.hasReviewContaining(event, marker)) {
            return outcome;
        }
        log.info("Delivery {} already posted its review on {}", event.deliveryId(), event.partitionKey());
        cacheCheckService.markPosted(event, fromEarlierAttempt.stream().map(ReviewedFile::file).toList());
        List<ReviewedFile> fresh = outcome.reviewed().stream().filter(file -> !file.fromCache()).toList();
        return new ReviewOutcome(fresh, List.of(), List.of(), List.of());
    }

    private static List<FileDiff> coveredFiles(ReviewOutcome outcome) {
        return Stream.concat(
                outcome.reviewed().stream().map(ReviewedFile::file),
                outcome.tooLarge().stream()).toList();
    }

    private static String marker(PullRequestEvent event) {
        String id = event.deliveryId() == null ? event.headSha() : event.deliveryId();
        return "<!-- ai-pr-review:" + id.replaceAll("[^A-Za-z0-9-]", "") + " -->";
    }
}
