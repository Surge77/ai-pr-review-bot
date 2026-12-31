package com.aireviewer.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.model.DiffChunk;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PullRequestEvent;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.ReviewedFile;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Reviews one file: reuses feedback from an earlier attempt if there is any,
 * otherwise sends each chunk to the LLM, merges the answers, and stores the result
 * in the audit log and the cache.
 */
@Component
@RequiredArgsConstructor
public class FileReviewer {

    private final DiffParserService diffParserService;
    private final LLMReviewService llmReviewService;
    private final CacheCheckService cacheCheckService;
    private final AuditLogService auditLogService;

    /**
     * Reviews a single file.
     *
     * @param event the PR event
     * @param file  a reviewable file
     * @return the reviewed file, or empty if any part of it could not be reviewed
     */
    public Optional<ReviewedFile> review(PullRequestEvent event, FileDiff file) {
        Optional<ReviewFeedback> earlier = cacheCheckService.findFeedback(event, file);
        if (earlier.isPresent()) {
            return Optional.of(new ReviewedFile(file, earlier.get(), true));
        }

        List<ReviewFeedback> parts = new ArrayList<>();
        for (DiffChunk chunk : diffParserService.toChunks(file)) {
            Optional<ReviewFeedback> part = llmReviewService.review(chunk.filename(), chunk.content());
            if (part.isEmpty()) {
                return Optional.empty();
            }
            parts.add(part.get());
        }

        ReviewFeedback feedback = merge(parts);
        auditLogService.recordReviewed(event, file, feedback);
        cacheCheckService.storeFeedback(event, file, feedback);
        return Optional.of(new ReviewedFile(file, feedback));
    }

    private static ReviewFeedback merge(List<ReviewFeedback> parts) {
        if (parts.size() == 1) {
            return parts.getFirst();
        }
        String summary = parts.stream().map(ReviewFeedback::summary)
                .filter(text -> !text.isBlank()).distinct().collect(Collectors.joining(" "));
        List<ReviewIssue> issues = parts.stream().flatMap(part -> part.issues().stream()).distinct().toList();
        return new ReviewFeedback(summary, issues, parts.stream().allMatch(ReviewFeedback::approved));
    }
}
