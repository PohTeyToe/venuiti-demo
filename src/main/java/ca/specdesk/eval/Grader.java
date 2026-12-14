package ca.specdesk.eval;

import java.util.ArrayList;
import java.util.List;

import ca.specdesk.answer.CitationChecker;
import ca.specdesk.answer.SpecAnswerService.AskResponse;

/**
 * Grades one recorded answer against the answer key written before the first run.
 *
 * <p>A question the specs cover passes only when Claude said it's covered, at least one citation is verified and
 * names an expected passage, no citation failed its check, and every key fact appears in the answer. A question
 * the specs don't cover passes only when Claude declined.
 */
public final class Grader {

    public record Question(String id, String question, boolean covered, List<String> sources, List<String> facts,
            String why) {
        public List<String> sources() {
            return sources == null ? List.of() : sources;
        }

        public List<String> facts() {
            return facts == null ? List.of() : facts;
        }
    }

    public record Check(String name, boolean pass, String detail) {
    }

    public record Grade(boolean pass, List<Check> checks) {
    }

    private Grader() {
    }

    public static Grade grade(Question q, AskResponse r) {
        List<Check> checks = new ArrayList<>();
        boolean saidCovered = r.status().equals("answered") || r.status().equals("unsupported");
        if (!q.covered()) {
            checks.add(new Check("declines", !saidCovered,
                    saidCovered ? "answered a question the specs don't cover" : "said the specs don't cover it"));
            return new Grade(!saidCovered, checks);
        }
        checks.add(new Check("says it's covered", saidCovered, "status " + r.status()));
        List<CitationChecker.Checked> cites = r.citations();
        boolean expectedCited = cites.stream().anyMatch(c -> c.verified() && q.sources().contains(c.sourceId()));
        checks.add(new Check("cites an expected passage", expectedCited,
                expectedCited ? "verified quote from " + String.join(" or ", q.sources())
                        : "no verified quote from " + String.join(" or ", q.sources())));
        List<String> failed = cites.stream().filter(c -> !c.verified()).map(c -> c.sourceId() + ": " + c.reason()).toList();
        checks.add(new Check("every quote checks out", failed.isEmpty() && !cites.isEmpty(),
                cites.isEmpty() ? "no citations" : failed.isEmpty() ? cites.size() + " of " + cites.size() + " found"
                        : String.join("; ", failed)));
        String answer = CitationChecker.normalize(r.answer());
        List<String> missing = q.facts().stream().filter(f -> !answer.contains(CitationChecker.normalize(f))).toList();
        checks.add(new Check("states the key facts", missing.isEmpty(),
                missing.isEmpty() ? "has " + String.join(", ", q.facts()) : "missing " + String.join(", ", missing)));
        return new Grade(checks.stream().allMatch(Check::pass), checks);
    }

    /** Whether the system's final behaviour on this question was right when the gate sits at {@code threshold}. */
    public static boolean correctAt(Question q, AskResponse r, Grade g, double threshold) {
        boolean gateDeclines = r.coverage() < threshold;
        if (!q.covered()) {
            return gateDeclines || g.pass();
        }
        return !gateDeclines && g.pass();
    }
}
