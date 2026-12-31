package com.aireviewer.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;
import org.springframework.stereotype.Component;

/**
 * Builds Redis cache keys for per-file review results.
 *
 * <p>Key format: {@code review:{kind}:{repo}#{pr}:{filename}:{sha256(diff)}}. The
 * diff hash means a key only matches when the file's diff is byte-for-byte
 * identical. The PR number is part of the key because comments live on one PR: the
 * same diff in another PR still needs its own review.
 */
@Component
public class CacheKeyStrategy {

    private static final String FEEDBACK_PREFIX = "review:feedback:";
    private static final String POSTED_PREFIX = "review:posted:";

    /**
     * Key holding the LLM feedback for a file's diff.
     *
     * @param event the PR event
     * @param file  the changed file
     * @return the fully-qualified Redis key
     */
    public String feedbackKey(PullRequestEvent event, FileDiff file) {
        return FEEDBACK_PREFIX + suffix(event, file);
    }

    /**
     * Key marking that a file's diff is covered by a review on the PR.
     *
     * @param event the PR event
     * @param file  the changed file
     * @return the fully-qualified Redis key
     */
    public String postedKey(PullRequestEvent event, FileDiff file) {
        return POSTED_PREFIX + suffix(event, file);
    }

    private String suffix(PullRequestEvent event, FileDiff file) {
        // Files without a patch are identified by their blob SHA instead.
        String content = file.patch() != null ? file.patch() : "blob:" + file.sha();
        return event.repoFullName() + "#" + event.prNumber() + ":" + file.filename() + ":" + sha256(content);
    }

    private String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform must provide SHA-256; absence is unrecoverable.
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
