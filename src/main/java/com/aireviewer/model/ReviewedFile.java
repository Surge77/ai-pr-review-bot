package com.aireviewer.model;

/**
 * Pairs a reviewed file with its LLM feedback. Accumulated across a PR so all
 * feedback can be posted as one consolidated review.
 *
 * @param file      the reviewed file
 * @param feedback  the LLM feedback for that file
 * @param fromCache whether the feedback was produced by an earlier attempt whose
 *                  review never got confirmed as posted
 */
public record ReviewedFile(FileDiff file, ReviewFeedback feedback, boolean fromCache) {

    public ReviewedFile(FileDiff file, ReviewFeedback feedback) {
        this(file, feedback, false);
    }
}
