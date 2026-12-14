package ca.specdesk.answer;

import java.util.List;

/** What Claude returns, as structured output. */
public record AnswerDraft(boolean covered, String answer, List<Citation> citations) {

    public record Citation(String sourceId, String quote) {
    }

    public List<Citation> citations() {
        return citations == null ? List.of() : citations;
    }
}
