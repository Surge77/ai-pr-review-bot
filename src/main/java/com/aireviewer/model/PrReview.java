package com.aireviewer.model;

import java.util.List;

/**
 * An assembled pull-request review ready to post: a top-level body plus inline
 * comments anchored to specific diff lines. Text is kept below GitHub's limit of
 * 65,536 characters per body.
 *
 * @param body     the review summary body (Markdown)
 * @param comments inline comments anchored to diff lines (possibly empty)
 */
public record PrReview(String body, List<PrReviewComment> comments) {

    private static final int MAX_BODY_CHARS = 60_000;
    private static final String SHORTENED = "\n\n…(shortened: the review exceeds GitHub's comment size limit)";

    public PrReview {
        body = shorten(body);
        comments = comments == null ? List.of() : List.copyOf(comments);
    }

    /**
     * The body with every inline comment written out as a list, for when the
     * comments cannot be anchored to lines.
     *
     * @return the self-contained review text
     */
    public String bodyWithComments() {
        if (comments.isEmpty()) {
            return body;
        }
        StringBuilder text = new StringBuilder(body).append("\n\n### Line comments\n");
        for (PrReviewComment comment : comments) {
            text.append("- `").append(comment.path()).append(':').append(comment.line()).append("` ")
                    .append(comment.body()).append('\n');
        }
        return shorten(text.toString());
    }

    private static String shorten(String text) {
        return text.length() <= MAX_BODY_CHARS ? text : text.substring(0, MAX_BODY_CHARS) + SHORTENED;
    }
}
