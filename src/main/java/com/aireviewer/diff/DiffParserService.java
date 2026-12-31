package com.aireviewer.diff;

import java.util.ArrayList;
import java.util.List;

import com.aireviewer.config.ReviewProperties;
import com.aireviewer.model.DiffChunk;
import com.aireviewer.model.FileDiff;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Turns a changed file into {@link DiffChunk}s for the LLM. Every row is prefixed
 * with its line number in the new file, so the model reads line numbers instead of
 * counting them. Large patches are split between rows, never inside one, and each
 * continuation repeats its hunk header.
 */
@Service
@RequiredArgsConstructor
public class DiffParserService {

    /** Rows longer than this (minified code, data blobs) are cut short. */
    static final int MAX_ROW_CHARS = 1_000;
    static final String TRUNCATED = " …[line truncated]";
    static final String CONTINUED = " (continued)";

    private final DiffLineMapper lineMapper;
    private final ReviewProperties properties;

    /**
     * Whether a file has a patch worth reviewing (non-binary, non-empty).
     *
     * @param file the changed file
     * @return {@code true} if the file has a usable patch
     */
    public boolean isReviewable(FileDiff file) {
        return file != null && StringUtils.hasText(file.patch());
    }

    /**
     * Whether GitHub left out the patch of a text file because the diff is too
     * large. Binary files also have no patch, but report zero changed lines.
     *
     * @param file the changed file
     * @return {@code true} if lines changed but no patch was returned
     */
    public boolean isPatchOmitted(FileDiff file) {
        return !isReviewable(file) && file.additions() + file.deletions() > 0;
    }

    /**
     * Splits a file's patch into line-numbered chunks that fit the LLM context.
     *
     * @param file a reviewable file
     * @return the chunks in order; a single chunk for small patches
     */
    public List<DiffChunk> toChunks(FileDiff file) {
        List<String> parts = split(lineMapper.rows(file.patch()));
        List<DiffChunk> chunks = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) {
            chunks.add(new DiffChunk(file.filename(), file.status(), file.sha(),
                    i, parts.size(), parts.get(i)));
        }
        return chunks;
    }

    private List<String> split(List<DiffRow> rows) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String hunkHeader = null;
        for (DiffRow row : rows) {
            String rendered = render(row);
            if (row.isHunkHeader()) {
                hunkHeader = rendered;
            }
            if (!current.isEmpty() && current.length() + rendered.length() >= properties.maxChunkChars()) {
                parts.add(current.toString());
                current.setLength(0);
                if (hunkHeader != null && !row.isHunkHeader()) {
                    current.append(hunkHeader).append(CONTINUED).append('\n');
                }
            }
            current.append(rendered).append('\n');
        }
        parts.add(current.toString());
        return parts;
    }

    private String render(DiffRow row) {
        String text = row.text().length() > MAX_ROW_CHARS
                ? row.text().substring(0, MAX_ROW_CHARS) + TRUNCATED
                : row.text();
        if (row.isHunkHeader()) {
            return text;
        }
        String number = row.newLine() == null ? "" : row.newLine().toString();
        return "%6s | %s".formatted(number, text);
    }
}
