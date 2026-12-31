package com.aireviewer.cache;

import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;
import org.junit.jupiter.api.Test;

class CacheKeyStrategyTest {

    private final CacheKeyStrategy strategy = new CacheKeyStrategy();

    @Test
    void builds_key_from_kind_pr_filename_and_patch_sha256() throws Exception {
        String patch = "@@ -1 +1 @@\n-old\n+new";
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(patch.getBytes(StandardCharsets.UTF_8));
        String suffix = "octo/repo#7:src/Main.java:" + HexFormat.of().formatHex(digest);
        FileDiff file = file("src/Main.java", "modified", patch);

        assertThat(strategy.postedKey(event(), file)).isEqualTo("review:posted:" + suffix);
        assertThat(strategy.feedbackKey(event(), file)).isEqualTo("review:feedback:" + suffix);
    }

    @Test
    void different_patches_produce_different_keys() {
        assertThat(strategy.postedKey(event(), file("f.java", "modified", "patch-A")))
                .isNotEqualTo(strategy.postedKey(event(), file("f.java", "modified", "patch-B")));
    }

    @Test
    void same_patch_in_another_pr_has_its_own_key() {
        PullRequestEvent otherPr = new PullRequestEvent(8, "octo/repo", "octo", "h", "b", "url",
                "opened", "octo", "d-2", Instant.EPOCH);

        assertThat(strategy.postedKey(otherPr, file("f.java")))
                .isNotEqualTo(strategy.postedKey(event(), file("f.java")));
    }

    @Test
    void files_without_a_patch_are_keyed_by_blob_sha() {
        FileDiff before = new FileDiff("big.json", "modified", null, "sha-1", 9_000, 0);
        FileDiff after = new FileDiff("big.json", "modified", null, "sha-2", 9_000, 0);

        assertThat(strategy.postedKey(event(), before)).isNotEqualTo(strategy.postedKey(event(), after));
    }
}
