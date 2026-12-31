package com.aireviewer.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;

import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.Severity;
import org.junit.jupiter.api.Test;

/** Checks the benchmark's scoring without calling a model. */
class EvalReportTest {

    private static final EvalCase BUGGY = EvalCase.parse("sql", """
            # file: src/Dao.java
            # bug: 42 | Input in SQL | injection, parameter
            @@ -41,1 +41,2 @@
             class
            +query""");
    private static final EvalCase CLEAN = EvalCase.parse("rename", """
            # file: src/Queue.java
            @@ -1 +1 @@
            -q
            +queue""");

    private final EvalReport report = new EvalReport();

    private static Optional<ReviewFeedback> finding(Integer line, Severity severity, String comment) {
        return Optional.of(new ReviewFeedback("s", List.of(new ReviewIssue(line, severity, comment)), false));
    }

    private static Optional<ReviewFeedback> nothing() {
        return Optional.of(new ReviewFeedback("s", List.of(), true));
    }

    @Test
    void reads_the_bug_and_the_diff_from_a_case_file() {
        assertThat(BUGGY.file().filename()).isEqualTo("src/Dao.java");
        assertThat(BUGGY.file().patch()).startsWith("@@ -41").endsWith("+query");
        assertThat(BUGGY.bug()).isEqualTo(new EvalCase.Bug(42, "Input in SQL", List.of("injection", "parameter")));
        assertThat(CLEAN.bug()).isNull();
    }

    @Test
    void a_bug_is_found_only_by_a_serious_finding_about_it() {
        report.add(BUGGY, finding(43, Severity.CRITICAL, "SQL Injection"));
        report.add(BUGGY, finding(90, Severity.WARNING, "Use a parameter"));
        report.add(BUGGY, finding(42, Severity.CRITICAL, "Missing index"));
        report.add(BUGGY, finding(42, Severity.SUGGESTION, "injection"));

        assertThat(report.markdown("m"))
                .contains("Planted bugs found: 2 of 4 (50%)")
                .contains("Found bugs with the right line: 1 of 2 (50%)")
                .contains("| missed | 1 |");
    }

    @Test
    void serious_findings_on_harmless_changes_are_false_alarms() {
        report.add(CLEAN, nothing());
        report.add(CLEAN, finding(1, Severity.SUGGESTION, "Add a comment"));
        report.add(CLEAN, finding(1, Severity.WARNING, "Race condition"));

        assertThat(report.markdown("m")).contains("Harmless changes with a false alarm: 1 of 3 (33%)");
    }

    @Test
    void unusable_answers_count_neither_as_missed_nor_as_quiet() {
        report.add(BUGGY, Optional.empty());
        report.add(CLEAN, Optional.empty());

        assertThat(report.markdown("m")).contains("without a usable answer: 2").contains("found: n/a");
    }
}
