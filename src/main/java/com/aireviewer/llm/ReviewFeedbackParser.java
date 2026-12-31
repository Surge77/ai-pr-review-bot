package com.aireviewer.llm;

import java.util.Optional;

import com.aireviewer.model.ReviewFeedback;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Parses raw LLM output into {@link ReviewFeedback}. Tolerant of markdown fences and
 * surrounding prose, but never guesses: output without an {@code issues} list is
 * reported as unparseable, because "no answer" must not look like "no issues".
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewFeedbackParser {

    private final ObjectMapper objectMapper;

    /**
     * Parses raw model output into structured feedback.
     *
     * @param raw the model's response text
     * @return the feedback, or empty if the output is not a usable review
     */
    public Optional<ReviewFeedback> parse(String raw) {
        String json = extractJsonObject(raw);
        if (json == null) {
            log.warn("LLM response contained no JSON object");
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.path("issues").isArray()) {
                log.warn("LLM response has no issues list");
                return Optional.empty();
            }
            return Optional.of(objectMapper.treeToValue(root, ReviewFeedback.class));
        } catch (Exception e) {
            log.warn("Failed to parse LLM JSON ({})", e.getMessage());
            return Optional.empty();
        }
    }

    private String extractJsonObject(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return raw.substring(start, end + 1);
    }
}
