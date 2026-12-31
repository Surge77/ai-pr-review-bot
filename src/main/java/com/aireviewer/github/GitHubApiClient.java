package com.aireviewer.github;

import java.util.ArrayList;
import java.util.List;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.PrReviewComment;
import com.aireviewer.model.PullRequestEvent;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Client for the GitHub REST API: reads a PR's changed files and posts reviews.
 * Authenticates via the configured PAT; rate limits are handled by
 * {@link GitHubRateLimitGuard}. Failures propagate, so the Kafka consumer can retry.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitHubApiClient {

    private static final String PULL_PATH = "/repos/{owner}/{repo}/pulls/{number}";
    private static final String FILES_PATH = PULL_PATH + "/files?per_page=100&page={page}";
    private static final String REVIEWS_PATH = PULL_PATH + "/reviews";
    private static final String REVIEWS_PAGE_PATH = REVIEWS_PATH + "?per_page=100&page={page}";
    private static final String NEXT_PAGE = "rel=\"next\"";
    /** GitHub lists at most 3000 files per PR, i.e. 30 pages of 100. */
    private static final int MAX_PAGES = 30;
    private static final String EVENT_COMMENT = "COMMENT";
    private static final String SIDE_RIGHT = "RIGHT";
    private static final int UNPROCESSABLE = 422;

    private final RestClient githubRestClient;
    private final GitHubRateLimitGuard rateLimitGuard;

    /**
     * Fetches all changed files (with patches) of a pull request, page by page.
     *
     * @param event the PR event
     * @return the changed files; empty if none
     */
    public List<FileDiff> fetchChangedFiles(PullRequestEvent event) {
        return fetchAllPages(FILES_PATH, event, FileDiff[].class);
    }

    /**
     * Whether some review on the pull request contains the given text. Used to find
     * out if an earlier attempt already posted its review.
     *
     * @param event the PR event
     * @param text  text to look for in review bodies
     * @return true if any review body contains the text
     */
    public boolean hasReviewContaining(PullRequestEvent event, String text) {
        return fetchAllPages(REVIEWS_PAGE_PATH, event, PostedReview[].class).stream()
                .anyMatch(review -> review.body() != null && review.body().contains(text));
    }

    /**
     * Posts a consolidated review (summary body + inline comments) anchored to the
     * event's head commit. If GitHub rejects the inline comments (422, typically
     * because the PR moved on meanwhile), their text is posted in the body instead.
     *
     * @param event  the PR event
     * @param review the assembled body and inline comments
     * @throws org.springframework.web.client.RestClientException if the review could
     *         not be posted
     */
    public void postReview(PullRequestEvent event, PrReview review) {
        List<CommentPayload> comments = review.comments().stream().map(GitHubApiClient::toComment).toList();
        try {
            post(event, new ReviewPayload(event.headSha(), review.body(), EVENT_COMMENT, comments));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() != UNPROCESSABLE) {
                throw e;
            }
            log.warn("GitHub rejected the inline comments for {} (422); posting them in the body",
                    event.partitionKey());
            post(event, new ReviewPayload(null, review.bodyWithComments(), EVENT_COMMENT, List.of()));
        }
    }

    private void post(PullRequestEvent event, ReviewPayload payload) {
        rateLimitGuard.execute(() -> githubRestClient.post()
                .uri(REVIEWS_PATH, event.repoOwner(), event.repoName(), event.prNumber())
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .toBodilessEntity());
        log.info("Posted review to {} ({} inline comment(s))", event.partitionKey(), payload.comments().size());
    }

    private <T> List<T> fetchAllPages(String path, PullRequestEvent event, Class<T[]> pageType) {
        List<T> items = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            int current = page;
            ResponseEntity<T[]> response = rateLimitGuard.execute(() -> githubRestClient.get()
                    .uri(path, event.repoOwner(), event.repoName(), event.prNumber(), current)
                    .retrieve()
                    .toEntity(pageType));
            if (response.getBody() != null) {
                items.addAll(List.of(response.getBody()));
            }
            if (!hasNextPage(response.getHeaders())) {
                break;
            }
        }
        return items;
    }

    private static boolean hasNextPage(HttpHeaders headers) {
        return headers.getOrEmpty(HttpHeaders.LINK).stream().anyMatch(link -> link.contains(NEXT_PAGE));
    }

    private static CommentPayload toComment(PrReviewComment comment) {
        return new CommentPayload(comment.path(), comment.line(), SIDE_RIGHT, comment.body());
    }

    /** Without a commit id, GitHub anchors the review to the PR's latest commit. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ReviewPayload(
            @JsonProperty("commit_id") String commitId,
            String body,
            String event,
            List<CommentPayload> comments) {
    }

    private record CommentPayload(String path, int line, String side, String body) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PostedReview(String body) {
    }
}
