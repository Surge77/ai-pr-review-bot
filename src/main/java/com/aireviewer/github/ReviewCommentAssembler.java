package com.aireviewer.github;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.PrReviewComment;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.ReviewOutcome;
import com.aireviewer.model.ReviewedFile;
import com.aireviewer.model.Severity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Turns a {@link ReviewOutcome} into a single {@link PrReview}: a Markdown summary
 * body plus inline comments. Issues whose line is part of the diff become inline
 * comments; the others are folded into the body so no feedback is lost.
 *
 * <p>Files that were not reviewed are always listed. The all-clear message appears
 * only when every file was reviewed and none has an issue.
 */
@Component
@RequiredArgsConstructor
public class ReviewCommentAssembler {

    private static final String HEADER = "## 🤖 AI Code Review\n\n";
    private static final int MAX_LISTED_FILES = 20;
    private static final Map<Severity, String> EMOJI = Map.of(
            Severity.CRITICAL, "🔴",
            Severity.WARNING, "🟡",
            Severity.SUGGESTION, "🔵");

    private final DiffLineMapper diffLineMapper;

    /**
     * Assembles a consolidated review.
     *
     * @param outcome what happened to each file
     * @param marker  invisible text identifying this review, placed first in the body
     * @return the review body and inline comments to post
     */
    public PrReview assemble(ReviewOutcome outcome, String marker) {
        List<PrReviewComment> inline = new ArrayList<>();
        StringBuilder general = new StringBuilder();
        for (ReviewedFile review : outcome.reviewed()) {
            placeIssues(review, inline, general);
        }

        StringBuilder body = new StringBuilder(marker).append('\n').append(HEADER);
        if (!outcome.reviewed().isEmpty()) {
            appendReviewed(body, outcome, inline.size(), general);
        }
        if (outcome.hasUnreviewed()) {
            appendUnreviewed(body, outcome);
        }
        return new PrReview(body.toString(), inline);
    }

    private void placeIssues(ReviewedFile review, List<PrReviewComment> inline, StringBuilder general) {
        String filename = review.file().filename();
        Set<Integer> commentable = diffLineMapper.commentableLines(review.file().patch());
        for (ReviewIssue issue : review.feedback().issues()) {
            String text = EMOJI.get(issue.severity()) + " **" + issue.severity() + "** — " + issue.comment();
            if (issue.line() != null && commentable.contains(issue.line())) {
                inline.add(new PrReviewComment(filename, issue.line(), text));
            } else {
                general.append("- `").append(filename).append("` ").append(text).append('\n');
            }
        }
    }

    private void appendReviewed(StringBuilder body, ReviewOutcome outcome, int inlineCount, StringBuilder general) {
        int fileCount = outcome.reviewed().size();
        if (inlineCount == 0 && general.isEmpty()) {
            body.append(outcome.hasUnreviewed()
                    ? "No issues in the " + fileCount + " file(s) that could be reviewed.\n"
                    : "✅ No issues found in " + fileCount + " file(s).\n");
            return;
        }
        body.append("Reviewed ").append(fileCount).append(" file(s); ")
                .append(inlineCount).append(" inline comment(s).\n\n");
        for (ReviewedFile review : outcome.reviewed()) {
            body.append("- **").append(review.file().filename()).append("**: ")
                    .append(review.feedback().summary()).append('\n');
        }
        if (!general.isEmpty()) {
            body.append("\n### General notes\n").append(general);
        }
    }

    private void appendUnreviewed(StringBuilder body, ReviewOutcome outcome) {
        body.append("\n### ⚠️ Not reviewed\n");
        appendFiles(body, outcome.failed(), "the AI review failed; it will be retried on the next push");
        appendFiles(body, outcome.tooLarge(), "the diff is too large for GitHub to provide");
        appendFiles(body, outcome.deferred(), "over the per-review file limit; covered on the next push");
    }

    private void appendFiles(StringBuilder body, List<FileDiff> files, String reason) {
        if (files.isEmpty()) {
            return;
        }
        body.append("- ").append(files.size()).append(" file(s): ").append(reason).append('\n');
        files.stream().limit(MAX_LISTED_FILES)
                .forEach(file -> body.append("  - `").append(file.filename()).append("`\n"));
        if (files.size() > MAX_LISTED_FILES) {
            body.append("  - …and ").append(files.size() - MAX_LISTED_FILES).append(" more\n");
        }
    }
}
