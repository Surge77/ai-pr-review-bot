package com.aireviewer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A single issue raised by the LLM during review. Fields the model left out get
 * safe defaults, so one incomplete issue cannot break the whole review.
 *
 * @param line     1-based line number the issue refers to, or {@code null} if not
 *                 tied to a specific line (posted as a general comment)
 * @param severity issue severity ({@link Severity#SUGGESTION} when omitted)
 * @param comment  specific, actionable feedback
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReviewIssue(Integer line, Severity severity, String comment) {

    private static final String NO_COMMENT = "(the model gave no description)";

    public ReviewIssue {
        severity = severity == null ? Severity.SUGGESTION : severity;
        comment = comment == null || comment.isBlank() ? NO_COMMENT : comment;
    }
}
