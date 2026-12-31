package com.aireviewer.diff;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Maps a unified-diff patch to line numbers in the file's new version. The same
 * mapping numbers the lines shown to the LLM and decides which lines can carry an
 * inline comment, so the two can never disagree.
 *
 * <p>GitHub only accepts comments on lines present in the diff's RIGHT (new-file)
 * side — added and context lines — so issues pointing elsewhere must be folded
 * into the review body instead.
 */
@Component
public class DiffLineMapper {

    private static final Pattern HUNK_HEADER =
            Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@");
    private static final int BEFORE_FIRST_HUNK = -1;

    /**
     * Splits a patch into rows, numbering those that exist in the new file.
     *
     * @param patch the unified diff for one file (GitHub {@code patch} field)
     * @return the rows in order; empty if the patch is blank
     */
    public List<DiffRow> rows(String patch) {
        List<DiffRow> rows = new ArrayList<>();
        if (!StringUtils.hasText(patch)) {
            return rows;
        }
        int nextLine = BEFORE_FIRST_HUNK;
        for (String text : patch.split("\n", -1)) {
            Matcher header = HUNK_HEADER.matcher(text);
            if (header.find()) {
                nextLine = Integer.parseInt(header.group(1));
                rows.add(new DiffRow(null, text));
            } else if (nextLine != BEFORE_FIRST_HUNK && isOnNewSide(text)) {
                rows.add(new DiffRow(nextLine++, text));
            } else {
                rows.add(new DiffRow(null, text));
            }
        }
        return rows;
    }

    /**
     * Computes the new-file line numbers that are part of the diff and therefore
     * valid targets for an inline comment.
     *
     * @param patch the unified diff for one file (GitHub {@code patch} field)
     * @return 1-based commentable line numbers; empty if the patch has no hunks
     */
    public Set<Integer> commentableLines(String patch) {
        return rows(patch).stream()
                .map(DiffRow::newLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /** Added and context rows; not removed rows or "\ No newline at end of file". */
    private boolean isOnNewSide(String text) {
        return text.isEmpty() || text.charAt(0) == ' ' || text.charAt(0) == '+';
    }
}
