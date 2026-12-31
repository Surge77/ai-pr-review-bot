package com.aireviewer.diff;

/**
 * One row of a unified diff together with the line it occupies in the new file.
 *
 * @param newLine 1-based line in the file's new version, or {@code null} for rows
 *                that do not exist there (hunk headers, removed lines, markers)
 * @param text    the raw diff row, including its {@code +}/{@code -}/space prefix
 */
public record DiffRow(Integer newLine, String text) {

    /**
     * Whether this row opens a hunk.
     *
     * @return true for {@code @@ ... @@} rows
     */
    public boolean isHunkHeader() {
        return text.startsWith("@@");
    }
}
