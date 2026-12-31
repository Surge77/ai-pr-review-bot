package com.aireviewer.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.Severity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewFeedbackParserTest {

    private final ReviewFeedbackParser parser = new ReviewFeedbackParser(new ObjectMapper());

    @Test
    void parses_valid_feedback_json() {
        String json = """
                {
                  "summary": "Adds null check",
                  "issues": [
                    {"line": 12, "severity": "CRITICAL", "comment": "NPE risk"},
                    {"line": null, "severity": "SUGGESTION", "comment": "Rename var"}
                  ],
                  "approved": false
                }
                """;

        ReviewFeedback fb = parser.parse(json).orElseThrow();

        assertThat(fb.summary()).isEqualTo("Adds null check");
        assertThat(fb.approved()).isFalse();
        assertThat(fb.issueCount()).isEqualTo(2);
        assertThat(fb.hasCritical()).isTrue();
        assertThat(fb.issues().get(0).line()).isEqualTo(12);
        assertThat(fb.issues().get(0).severity()).isEqualTo(Severity.CRITICAL);
        assertThat(fb.issues().get(1).line()).isNull();
    }

    @Test
    void extracts_json_wrapped_in_markdown_fences_and_prose() {
        String raw = "Here is the review:\n```json\n{\"summary\":\"ok\",\"issues\":[],\"approved\":true}\n```\nThanks!";

        ReviewFeedback fb = parser.parse(raw).orElseThrow();

        assertThat(fb.summary()).isEqualTo("ok");
        assertThat(fb.approved()).isTrue();
        assertThat(fb.issueCount()).isZero();
    }

    @Test
    void unknown_or_missing_issue_fields_get_safe_defaults() {
        String json = "{\"summary\":\"s\",\"issues\":[{\"line\":1,\"severity\":\"BLOCKER\",\"comment\":\"c\"},{\"line\":2}]}";

        ReviewFeedback fb = parser.parse(json).orElseThrow();

        assertThat(fb.issues()).extracting(issue -> issue.severity())
                .containsExactly(Severity.SUGGESTION, Severity.SUGGESTION);
        assertThat(fb.issues().get(1).comment()).isNotBlank();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "Sorry, I cannot help with that.",
            "{\"summary\": \"cut off",
            "{}",
            "{\"error\": \"overloaded\"}",
            "{\"summary\":\"ok\",\"issues\":null,\"approved\":true}"})
    void output_without_an_issues_list_is_never_mistaken_for_a_clean_review(String raw) {
        assertThat(parser.parse(raw)).isEmpty();
    }
}
