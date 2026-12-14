package ca.specdesk.answer;

import java.util.List;

import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import ca.specdesk.corpus.Chunk;
import ca.specdesk.search.Bm25Index;

/**
 * Retrieve, gate, ask Claude, check the citations.
 *
 * <ol>
 *   <li>BM25 picks the top passages.</li>
 *   <li>If no passage covers enough of the question's vocabulary, the service declines without a model call.</li>
 *   <li>Claude answers from those passages only, as structured output, and may itself say they don't cover it.</li>
 *   <li>Every citation is checked against the passage it names. An answer with no checked citation is not
 *       shown as an answer.</li>
 * </ol>
 */
@Service
public class SpecAnswerService {

    // Was 0.5 before the first run. Moved to 0.35 after one look at the 33 test questions, where 0.5 blocked five
    // answerable ones (q03, q06, q08, q12, q14). eval/heldout.json was written after that change to test it fresh.
    public static final double DEFAULT_THRESHOLD = 0.35;

    static final String SYSTEM = """
            You answer questions from developers building Canadian e-prescribing and health data exchange software.
            Answer only from the numbered passages you are given. They come from the CA Baseline FHIR profiles
            (HL7 Canada, version 1.0.2) and the FHIR R4 core specification (4.0.1).

            Rules:
            - A CA Baseline element passage lists only what the Canadian profile changes. Anything it doesn't list keeps
              the FHIR R4 definition, so combine the two when a question asks what the Canadian profile requires.
            - If the passages don't answer the question, set covered to false, say in one sentence what is missing,
              and return no citations. Never fill a gap from memory.
            - Keep the answer under 90 words, plain and direct. Name element paths exactly as written.
            - Back every claim with a citation: sourceId is the passage id in square brackets, and quote is a short
              exact phrase copied character for character from that passage (5 to 25 words).
            """;

    public record Source(String id, String kind, String title, String url, double score, double coverage, String text) {
    }

    public record AskResponse(String question, String status, double coverage, double threshold, List<Source> sources,
            String answer, List<CitationChecker.Checked> citations, String model, long latencyMs) {
    }

    private final Bm25Index index;
    private final ChatClient chat;
    private final boolean modelEnabled;
    private final String model;

    public SpecAnswerService(Bm25Index index, ChatClient.Builder chat,
            @Value("${ANTHROPIC_API_KEY:}") String apiKey,
            @Value("${spring.ai.anthropic.chat.model}") String model) {
        this.index = index;
        this.chat = chat.defaultSystem(SYSTEM).build();
        this.modelEnabled = !apiKey.isBlank();
        this.model = model;
    }

    public List<Bm25Index.Hit> retrieve(String question) {
        return index.search(question, Bm25Index.TOP_K);
    }

    public AskResponse ask(String question, double threshold) {
        List<Bm25Index.Hit> hits = retrieve(question);
        double coverage = Bm25Index.coverage(hits);
        List<Source> sources = hits.stream().map(h -> new Source(h.chunk().id(), h.chunk().kind(), h.chunk().title(),
                h.chunk().url(), round(h.score()), round(h.coverage()), h.chunk().text())).toList();
        if (coverage < threshold || hits.isEmpty()) {
            return new AskResponse(question, "declined-by-gate", round(coverage), threshold, sources,
                    "The spec passages don't cover enough of this question to answer it.", List.of(), null, 0);
        }
        if (!modelEnabled) {
            return new AskResponse(question, "retrieval-only", round(coverage), threshold, sources, null, List.of(),
                    null, 0);
        }
        List<Chunk> given = hits.stream().map(Bm25Index.Hit::chunk).toList();
        long start = System.nanoTime();
        AnswerDraft draft = chat.prompt()
                .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
                .user(userPrompt(question, given))
                .call()
                .entity(AnswerDraft.class);
        long ms = (System.nanoTime() - start) / 1_000_000;
        List<CitationChecker.Checked> checked = CitationChecker.check(draft.citations(), given);
        String status;
        if (!draft.covered()) {
            status = "declined-by-model";
        } else if (checked.stream().noneMatch(CitationChecker.Checked::verified)) {
            status = "unsupported";
        } else {
            status = "answered";
        }
        return new AskResponse(question, status, round(coverage), threshold, sources, draft.answer(), checked, model, ms);
    }

    static String userPrompt(String question, List<Chunk> given) {
        StringBuilder p = new StringBuilder("Passages:\n\n");
        for (Chunk c : given) {
            p.append('[').append(c.id()).append("] ").append(c.title()).append('\n').append(c.text()).append("\n\n");
        }
        p.append("Question: ").append(question);
        return p.toString();
    }

    public boolean modelEnabled() {
        return modelEnabled;
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
