package com.aireviewer;

import java.time.Duration;
import java.time.Instant;

import com.aireviewer.config.ReviewProperties;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;

/** Shared builders for the domain objects most tests need. */
public final class TestData {

    public static final String PATCH = "@@ -1 +1,2 @@\n context\n+added";
    public static final ReviewProperties REVIEW_PROPERTIES =
            new ReviewProperties(300, 12_000, Duration.ofMinutes(1));

    private TestData() {
    }

    public static PullRequestEvent event(String deliveryId) {
        return new PullRequestEvent(7, "octo/repo", "octo", "headsha", "basesha",
                "url", "opened", "octo", deliveryId, Instant.parse("2026-05-30T00:00:00Z"));
    }

    public static PullRequestEvent event() {
        return event("d-1");
    }

    public static FileDiff file(String name, String status, String patch) {
        return new FileDiff(name, status, patch, "sha-" + name, 1, 0);
    }

    public static FileDiff file(String name) {
        return file(name, "modified", PATCH);
    }
}
