package com.aireviewer.github;

import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;

import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.PrReviewComment;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import com.aireviewer.model.Severity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReviewCommentAssemblerTest {

    private static final String MARKER = "<!-- marker -->";

    private final ReviewCommentAssembler assembler = new ReviewCommentAssembler(new DiffLineMapper());

    /** The file's patch covers new-file lines 1 and 2. */
    private static ReviewedFile reviewed(String name, String summary, ReviewIssue... issues) {
        return new ReviewedFile(file(name), new ReviewFeedback(summary, List.of(issues), false));
    }

    private PrReview assemble(ReviewedFile... files) {
        return assembler.assemble(new ReviewOutcome(List.of(files), List.of(), List.of(), List.of()), MARKER);
    }

    @Test
    @DisplayName("issue on an in-diff line becomes an inline comment")
    void in_diff_issue_is_inline() {
        PrReview review = assemble(reviewed("A.java", "does X", new ReviewIssue(2, Severity.WARNING, "nullable deref")));

        assertThat(review.comments())
                .containsExactly(new PrReviewComment("A.java", 2, "🟡 **WARNING** — nullable deref"));
    }

    @Test
    @DisplayName("line-less and out-of-diff issues fold into the body, not inline")
    void out_of_diff_issue_folds_into_body() {
        PrReview review = assemble(reviewed("B.java", "does Y",
                new ReviewIssue(null, Severity.CRITICAL, "missing auth check"),
                new ReviewIssue(999, Severity.SUGGESTION, "rename var")));

        assertThat(review.comments()).isEmpty();
        assertThat(review.body()).contains("General notes").contains("missing auth check").contains("rename var");
    }

    @Test
    @DisplayName("all files reviewed without issues yields the all-clear, after the marker")
    void no_issues_clean_body() {
        PrReview review = assemble(reviewed("C.java", "does Z"));

        assertThat(review.comments()).isEmpty();
        assertThat(review.body()).startsWith(MARKER).contains("✅ No issues found in 1 file(s)");
    }

    @Test
    @DisplayName("body includes per-file summary and file count")
    void body_lists_summaries() {
        PrReview review = assemble(reviewed("D.java", "adds a guard", new ReviewIssue(1, Severity.SUGGESTION, "tidy")));

        assertThat(review.body()).contains("Reviewed 1 file(s)").contains("**D.java**: adds a guard");
    }

    @Test
    @DisplayName("no all-clear when any file went unreviewed; every such file is named")
    void unreviewed_files_are_named_and_suppress_the_all_clear() {
        ReviewOutcome outcome = new ReviewOutcome(List.of(reviewed("Ok.java", "fine")),
                List.of(file("Failed.java")), List.of(file("Huge.sql")), List.of(file("Later.java")));

        PrReview review = assembler.assemble(outcome, MARKER);

        assertThat(review.body()).doesNotContain("✅")
                .contains("No issues in the 1 file(s) that could be reviewed")
                .contains("Not reviewed").contains("Failed.java").contains("Huge.sql").contains("Later.java");
    }

    @Test
    @DisplayName("nothing reviewed at all makes no claim about issues")
    void all_failed_makes_no_claim_about_issues() {
        PrReview review = assembler.assemble(
                new ReviewOutcome(List.of(), List.of(file("A.java")), List.of(), List.of()), MARKER);

        assertThat(review.body()).doesNotContain("No issues").contains("the AI review failed");
    }

    @Test
    @DisplayName("long file lists and oversized bodies are shortened visibly")
    void long_output_is_shortened() {
        List<FileDiff> many = IntStream.range(0, 25).mapToObj(i -> file("f" + i)).toList();
        ReviewIssue huge = new ReviewIssue(null, Severity.WARNING, "x".repeat(70_000));

        PrReview manyFiles = assembler.assemble(
                new ReviewOutcome(List.of(), many, List.of(), List.of()), MARKER);

        assertThat(manyFiles.body()).contains("25 file(s)").contains("…and 5 more");
        assertThat(assemble(reviewed("A.java", "s", huge)).body()).hasSizeLessThan(65_536).contains("shortened");
    }
}
