package com.aireviewer.llm;

import static com.aireviewer.TestData.REVIEW_PROPERTIES;
import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.ReviewedFile;
import com.aireviewer.model.Severity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FileReviewerTest {

    private static final ReviewFeedback CLEAN = new ReviewFeedback("fine", List.of(), true);

    @Mock private LLMReviewService llmReviewService;
    @Mock private CacheCheckService cacheCheckService;
    @Mock private AuditLogService auditLogService;

    private FileReviewer reviewer;

    @BeforeEach
    void setUp() {
        reviewer = new FileReviewer(new DiffParserService(new DiffLineMapper(), REVIEW_PROPERTIES),
                llmReviewService, cacheCheckService, auditLogService);
    }

    /** About 20,000 characters, so two chunks at the 12,000-character limit. */
    private static FileDiff largeFile() {
        String rows = IntStream.rangeClosed(1, 1_000).mapToObj(i -> "+row " + i).collect(Collectors.joining("\n"));
        return file("Big.java", "added", "@@ -0,0 +1,1000 @@\n" + rows);
    }

    @Test
    void sends_the_numbered_diff_then_audits_and_caches_the_feedback() {
        FileDiff file = file("A.java");
        when(cacheCheckService.findFeedback(event(), file)).thenReturn(Optional.empty());
        when(llmReviewService.review(eq("A.java"), contains("     2 | +added"))).thenReturn(Optional.of(CLEAN));

        assertThat(reviewer.review(event(), file)).contains(new ReviewedFile(file, CLEAN));
        verify(auditLogService).recordReviewed(event(), file, CLEAN);
        verify(cacheCheckService).storeFeedback(event(), file, CLEAN);
    }

    @Test
    void reuses_feedback_from_an_earlier_attempt_without_calling_the_llm() {
        FileDiff file = file("A.java");
        when(cacheCheckService.findFeedback(event(), file)).thenReturn(Optional.of(CLEAN));

        assertThat(reviewer.review(event(), file)).contains(new ReviewedFile(file, CLEAN, true));
        verifyNoInteractions(llmReviewService, auditLogService);
    }

    @Test
    void a_failed_review_is_neither_audited_as_reviewed_nor_cached() {
        when(cacheCheckService.findFeedback(any(), any())).thenReturn(Optional.empty());
        when(llmReviewService.review(anyString(), anyString())).thenReturn(Optional.empty());

        assertThat(reviewer.review(event(), file("A.java"))).isEmpty();
        verifyNoInteractions(auditLogService);
        verify(cacheCheckService, never()).storeFeedback(any(), any(), any());
    }

    @Test
    void merges_the_feedback_of_all_chunks() {
        ReviewIssue first = new ReviewIssue(5, Severity.WARNING, "a");
        ReviewIssue second = new ReviewIssue(900, Severity.CRITICAL, "b");
        when(cacheCheckService.findFeedback(any(), any())).thenReturn(Optional.empty());
        when(llmReviewService.review(eq("Big.java"), anyString()))
                .thenReturn(Optional.of(new ReviewFeedback("Part one.", List.of(first), true)))
                .thenReturn(Optional.of(new ReviewFeedback("Part two.", List.of(second), false)));

        ReviewFeedback merged = reviewer.review(event(), largeFile()).orElseThrow().feedback();

        assertThat(merged).isEqualTo(new ReviewFeedback("Part one. Part two.", List.of(first, second), false));
    }

    @Test
    void a_file_fails_as_a_whole_when_one_chunk_fails() {
        when(cacheCheckService.findFeedback(any(), any())).thenReturn(Optional.empty());
        when(llmReviewService.review(eq("Big.java"), anyString()))
                .thenReturn(Optional.of(CLEAN)).thenReturn(Optional.empty());

        assertThat(reviewer.review(event(), largeFile())).isEmpty();
    }
}
