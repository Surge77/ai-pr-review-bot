package com.aireviewer.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.Severity;

/**
 * Scores reviews of {@link EvalCase}s. A bug counts as found if a CRITICAL or WARNING
 * finding is about it; whether that finding points at the right line is scored
 * separately. On harmless changes, every CRITICAL or WARNING is a false alarm. Extra
 * findings on buggy files are listed but not judged, because they may be right.
 */
class EvalReport {

    private final List<String> rows = new ArrayList<>();
    private int bugs;
    private int found;
    private int located;
    private int clean;
    private int cleanWithAlarm;
    private int unanswered;

    void add(EvalCase evalCase, Optional<ReviewFeedback> feedback) {
        String result;
        int others = 0;
        if (feedback.isEmpty()) {
            unanswered++;
            result = "no usable answer";
        } else if (evalCase.bug() == null) {
            long alarms = serious(feedback.get()).size();
            clean++;
            cleanWithAlarm += alarms > 0 ? 1 : 0;
            result = alarms > 0 ? "false alarm" : "correctly quiet";
            others = (int) alarms;
        } else {
            List<ReviewIssue> hits = feedback.get().issues().stream().filter(evalCase.bug()::isDescribedBy).toList();
            boolean rightLine = hits.stream().anyMatch(evalCase.bug()::isLocatedBy);
            bugs++;
            found += hits.isEmpty() ? 0 : 1;
            located += rightLine ? 1 : 0;
            result = hits.isEmpty() ? "missed" : rightLine ? "found" : "found, wrong line";
            others = serious(feedback.get()).size() - hits.size();
        }
        rows.add("| %s | %s | %s | %d |".formatted(evalCase.name(),
                evalCase.bug() == null ? "none" : evalCase.bug().description(), result, others));
    }

    String markdown(String model) {
        return """
                # Review quality: %s

                - Planted bugs found: %s
                - Found bugs with the right line: %s
                - Harmless changes with a false alarm: %s
                - Reviews without a usable answer: %d

                | Case | Planted bug | Result | Other critical or warning findings |
                |---|---|---|---|
                %s
                """.formatted(model, share(found, bugs), share(located, found), share(cleanWithAlarm, clean),
                unanswered, String.join("\n", rows));
    }

    private static List<ReviewIssue> serious(ReviewFeedback feedback) {
        return feedback.issues().stream().filter(issue -> issue.severity() != Severity.SUGGESTION).toList();
    }

    private static String share(int part, int whole) {
        return whole == 0 ? "n/a" : String.format(Locale.ROOT, "%d of %d (%d%%)", part, whole,
                Math.round(100.0 * part / whole));
    }
}
