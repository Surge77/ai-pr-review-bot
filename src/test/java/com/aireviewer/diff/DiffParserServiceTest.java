package com.aireviewer.diff;

import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.aireviewer.config.ReviewProperties;
import com.aireviewer.model.DiffChunk;
import com.aireviewer.model.FileDiff;
import org.junit.jupiter.api.Test;

class DiffParserServiceTest {

    private static final int MAX_CHUNK_CHARS = 2_500;

    private final DiffParserService service = new DiffParserService(new DiffLineMapper(),
            new ReviewProperties(10, MAX_CHUNK_CHARS, Duration.ofMinutes(1)));

    @Test
    void small_patch_is_one_chunk_with_new_file_line_numbers() {
        FileDiff f = file("a.java", "modified", "@@ -10,3 +20,3 @@ class A\n context\n-old\n+new\n\\ No newline at end of file");

        List<DiffChunk> chunks = service.toChunks(f);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().filename()).isEqualTo("a.java");
        assertThat(chunks.getFirst().content()).isEqualTo("""
                @@ -10,3 +20,3 @@ class A
                    20 |  context
                       | -old
                    21 | +new
                       | \\ No newline at end of file
                """);
    }

    @Test
    void large_patch_is_split_between_rows_without_losing_any() {
        String added = IntStream.rangeClosed(1, 300).mapToObj(i -> "+line number " + i)
                .collect(Collectors.joining("\n"));
        FileDiff f = file("big.java", "added", "@@ -0,0 +1,300 @@\n" + added);

        List<DiffChunk> chunks = service.toChunks(f);

        assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(chunk -> {
            assertThat(chunk.content().length()).isLessThanOrEqualTo(MAX_CHUNK_CHARS);
            assertThat(chunk.content()).startsWith("@@ -0,0 +1,300 @@");
            assertThat(chunk.totalChunks()).isEqualTo(chunks.size());
        });
        List<String> rows = chunks.stream().flatMap(chunk -> chunk.content().lines())
                .filter(row -> !row.startsWith("@@")).toList();
        assertThat(rows).hasSize(300);
        assertThat(rows.getLast()).isEqualTo("   300 | +line number 300");
    }

    @Test
    void very_long_rows_are_truncated() {
        FileDiff minified = file("app.min.js", "modified", "@@ -1 +1 @@\n+" + "x".repeat(60_000));

        List<DiffChunk> chunks = service.toChunks(minified);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().content())
                .hasSizeLessThan(DiffParserService.MAX_ROW_CHARS + 100)
                .contains(DiffParserService.TRUNCATED);
    }

    @Test
    void binary_and_empty_patches_are_not_reviewable() {
        assertThat(service.isReviewable(new FileDiff("img.png", "added", null, "s", 0, 0))).isFalse();
        assertThat(service.isReviewable(file("blank.txt", "added", "   "))).isFalse();
        assertThat(service.isReviewable(file("ok.java"))).isTrue();
    }

    @Test
    void a_missing_patch_counts_as_omitted_only_when_lines_changed() {
        assertThat(service.isPatchOmitted(new FileDiff("huge.sql", "added", null, "s", 40_000, 0))).isTrue();
        assertThat(service.isPatchOmitted(new FileDiff("img.png", "added", null, "s", 0, 0))).isFalse();
        assertThat(service.isPatchOmitted(file("ok.java"))).isFalse();
    }
}
