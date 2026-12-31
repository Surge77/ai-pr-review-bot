package com.aireviewer.model;

import java.util.List;

/**
 * What happened to every file that still needed attention in one PR review. Files
 * that were <em>not</em> reviewed are carried explicitly so the posted review can
 * say so, instead of implying that they are fine.
 *
 * @param reviewed files with LLM feedback
 * @param failed   files whose LLM review failed (retried on the next push)
 * @param tooLarge text files whose diff GitHub left out because of its size
 * @param deferred files beyond the per-review file limit
 */
public record ReviewOutcome(
        List<ReviewedFile> reviewed,
        List<FileDiff> failed,
        List<FileDiff> tooLarge,
        List<FileDiff> deferred) {

    public ReviewOutcome {
        reviewed = List.copyOf(reviewed);
        failed = List.copyOf(failed);
        tooLarge = List.copyOf(tooLarge);
        deferred = List.copyOf(deferred);
    }

    /**
     * Whether there is nothing to tell the PR author.
     *
     * @return true if no file was reviewed, failed, too large, or deferred
     */
    public boolean isEmpty() {
        return reviewed.isEmpty() && !hasUnreviewed();
    }

    /**
     * Whether at least one file was left without a review.
     *
     * @return true if any file failed, was too large, or was deferred
     */
    public boolean hasUnreviewed() {
        return !failed.isEmpty() || !tooLarge.isEmpty() || !deferred.isEmpty();
    }
}
