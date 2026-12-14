package ca.specdesk.answer;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import ca.specdesk.corpus.Chunk;

/**
 * A citation counts only when it names a passage the model was actually given and its quote appears in that
 * passage word for word (case and runs of whitespace aside). Anything else is marked unverified, never passed.
 */
public final class CitationChecker {

    public record Checked(String sourceId, String quote, boolean verified, String reason) {
    }

    private CitationChecker() {
    }

    public static List<Checked> check(List<AnswerDraft.Citation> citations, List<Chunk> given) {
        Map<String, Chunk> byId = given.stream().collect(Collectors.toMap(Chunk::id, Function.identity(), (a, b) -> a));
        return citations.stream().map(c -> {
            Chunk chunk = byId.get(c.sourceId());
            if (chunk == null) {
                return new Checked(c.sourceId(), c.quote(), false, "not one of the passages the model was given");
            }
            String quote = normalize(c.quote());
            if (quote.length() < 8) {
                return new Checked(c.sourceId(), c.quote(), false, "quote too short to check");
            }
            if (!normalize(chunk.text()).contains(quote)) {
                return new Checked(c.sourceId(), c.quote(), false, "quote is not in that passage");
            }
            return new Checked(c.sourceId(), c.quote(), true, "quote found in the passage");
        }).toList();
    }

    public static String normalize(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("\\s+", " ").strip();
    }
}
