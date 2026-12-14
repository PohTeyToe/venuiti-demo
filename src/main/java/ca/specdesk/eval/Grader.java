package ca.specdesk.eval;

import java.util.ArrayList;
import java.util.List;

import ca.specdesk.answer.CitationChecker;
import ca.specdesk.answer.SpecAnswerService.AskResponse;

/**
 * Grades one recorded answer against the answer key written before the first run.
 *
 * <p>A question the specs cover passes only when Claude said it's covered, at least one citation is verified and
 * names an expected passage, no citation failed its check, and every key term appears in the answer. The key-term
 * check is a substring match, so a pass means "cites the right passage and names the right terms", not "true". A question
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
            // Only a real decline counts. A missing model, an error or any unknown status is not a pass.
            boolean declined = r.status().equals("declined-by-model") || r.status().equals("declined-by-gate");
            checks.add(new Check("declines", declined,
                    declined ? "said the specs don't cover it" : "status " + r.status() + " is not a decline"));
            return new Grade(declined, checks);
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
        // A keyword check, not a meaning check: it confirms the answer names the key terms. Whether the answer is
        // true is checked separately by reading it against its passages (see the README).
        checks.add(new Check("names the key terms", missing.isEmpty(),
                missing.isEmpty() ? "has " + String.join(", ", q.facts()) : "missing " + String.join(", ", missing)));
        return new Grade(checks.stream().allMatch(Check::pass), checks);
    }

    /** Whether the system's final behaviour on this question was right, given whether the gate declined it. */
    public static boolean correctAt(Question q, Grade g, boolean gateDeclines) {
        if (!q.covered()) {
            return gateDeclines || g.pass();
        }
        return !gateDeclines && g.pass();
    }
}
