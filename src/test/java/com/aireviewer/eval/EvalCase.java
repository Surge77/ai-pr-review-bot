package com.aireviewer.eval;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.Severity;

/**
 * One benchmark diff. The file starts with {@code # file: <path>} and, if a bug was
 * planted, {@code # bug: <line> | <description> | <words, comma-separated>}; the
 * unified diff follows.
 *
 * @param name the case name
 * @param file the changed file as GitHub would report it
 * @param bug  the planted bug, or {@code null} for a harmless change
 */
record EvalCase(String name, FileDiff file, Bug bug) {

    /** A finding this many lines away from the bug still points at the right place. */
    private static final int LINE_TOLERANCE = 3;

    /**
     * A planted bug.
     *
     * @param line        its line in the new file
     * @param description what is wrong
     * @param words       a finding that is about this bug contains at least one of these
     */
    record Bug(int line, String description, List<String> words) {

        boolean isDescribedBy(ReviewIssue issue) {
            String comment = issue.comment().toLowerCase(Locale.ROOT);
            return issue.severity() != Severity.SUGGESTION && words.stream().anyMatch(comment::contains);
        }

        boolean isLocatedBy(ReviewIssue issue) {
            return issue.line() != null && Math.abs(issue.line() - line) <= LINE_TOLERANCE;
        }
    }

    static EvalCase parse(String name, String text) {
        List<String> lines = text.lines().toList();
        String path = header(lines, 0, "# file: ");
        String bugHeader = header(lines, 1, "# bug: ");
        String patch = String.join("\n", lines.subList(bugHeader == null ? 1 : 2, lines.size()));
        FileDiff file = new FileDiff(path, "modified", patch, name, 1, 0);
        return new EvalCase(name, file, bugHeader == null ? null : parseBug(bugHeader));
    }

    private static Bug parseBug(String header) {
        String[] parts = header.split(" \\| ");
        return new Bug(Integer.parseInt(parts[0]), parts[1], Arrays.asList(parts[2].split(", ")));
    }

    private static String header(List<String> lines, int index, String prefix) {
        String line = lines.get(index);
        return line.startsWith(prefix) ? line.substring(prefix.length()) : null;
    }
}
