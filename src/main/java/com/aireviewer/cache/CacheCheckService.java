package com.aireviewer.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.Optional;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;
import com.aireviewer.model.ReviewFeedback;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Remembers, per PR and file diff, two separate facts: the LLM feedback, and
 * whether that feedback reached the PR.
 *
 * <p>Keeping them apart is what makes retries safe. A file is only skipped once its
 * review is on the PR; if posting failed, the stored feedback is posted again
 * without paying for another LLM call.
 *
 * <p>The cache is an optimization, not a source of truth, so it is
 * <strong>fail-open</strong>: if Redis is unavailable, the file is reviewed anyway
 * (a warning is logged).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CacheCheckService {

    private static final String MARKER_VALUE = "1";
    private static final Duration TTL = Duration.ofDays(7);

    private final StringRedisTemplate redisTemplate;
    private final CacheKeyStrategy keyStrategy;
    private final ObjectMapper objectMapper;

    /**
     * Whether a review covering this exact diff is already on the PR.
     *
     * @param event the PR event
     * @param file  the changed file
     * @return {@code true} only on a confirmed hit; {@code false} on a miss or when
     *         Redis is unavailable (fail-open)
     */
    public boolean isPosted(PullRequestEvent event, FileDiff file) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(keyStrategy.postedKey(event, file)));
        } catch (Exception e) {
            log.warn("Redis unavailable during cache check for {} ({}); reviewing anyway",
                    file.filename(), e.getMessage());
            return false;
        }
    }

    /**
     * Looks up feedback from an earlier attempt at this exact diff.
     *
     * @param event the PR event
     * @param file  the changed file
     * @return the stored feedback, or empty if there is none or it is unreadable
     */
    public Optional<ReviewFeedback> findFeedback(PullRequestEvent event, FileDiff file) {
        try {
            String json = redisTemplate.opsForValue().get(keyStrategy.feedbackKey(event, file));
            return json == null
                    ? Optional.empty()
                    : Optional.of(objectMapper.readValue(json, ReviewFeedback.class));
        } catch (Exception e) {
            log.warn("Could not read cached feedback for {} ({}); reviewing again",
                    file.filename(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Stores feedback so a retry can reuse it. No-op if Redis is unavailable.
     *
     * @param event    the PR event
     * @param file     the reviewed file
     * @param feedback the LLM feedback
     */
    public void storeFeedback(PullRequestEvent event, FileDiff file, ReviewFeedback feedback) {
        try {
            redisTemplate.opsForValue().set(keyStrategy.feedbackKey(event, file),
                    objectMapper.writeValueAsString(feedback), TTL);
        } catch (Exception e) {
            log.warn("Could not cache feedback for {} ({})", file.filename(), e.getMessage());
        }
    }

    /**
     * Records that these files are covered by a review on the PR. Call only after
     * GitHub accepted the review. No-op if Redis is unavailable.
     *
     * @param event the PR event
     * @param files the files the posted review covers
     */
    public void markPosted(PullRequestEvent event, Collection<FileDiff> files) {
        for (FileDiff file : files) {
            try {
                redisTemplate.opsForValue().set(keyStrategy.postedKey(event, file), MARKER_VALUE, TTL);
            } catch (Exception e) {
                log.warn("Could not mark {} as posted ({})", file.filename(), e.getMessage());
            }
        }
    }
}
