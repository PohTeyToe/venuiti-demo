package ca.specdesk.answer;

import java.util.List;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import ca.specdesk.corpus.Chunk;
import ca.specdesk.search.Bm25Index;
import ca.specdesk.search.SemanticIndex;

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

    // Was 0.5 before the first run. Moved to 0.35 after one look at the 33 test questions, where 0.5 blocked six
    // answerable ones (q03, q05, q06, q08, q12, q14). eval/heldout.json was written after that change to test it fresh.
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

    /** {@code similarity} is the best embedding match, present only in hybrid mode. */
    public record AskResponse(String question, String status, double coverage, double threshold, List<Source> sources,
            String answer, List<CitationChecker.Checked> citations, String model, long latencyMs, Double similarity) {
    }

    /** What the gate and the model see for one question. */
    public record Retrieval(List<Chunk> chunks, List<Source> sources, double coverage, Double similarity) {
    }

    /** Reciprocal rank fusion constant, the usual default. */
    static final int RRF_K = 60;
    static final int CANDIDATES = 20;

    private final Bm25Index index;
    private final SemanticIndex semantic;
    private final double semanticThreshold;
    private final ChatClient chat;
    private final boolean modelEnabled;
    private final String model;

    public SpecAnswerService(Bm25Index index, ObjectProvider<SemanticIndex> semantic, ChatClient.Builder chat,
            @Value("${ANTHROPIC_API_KEY:}") String apiKey,
            @Value("${spring.ai.anthropic.chat.model}") String model,
            @Value("${specdesk.semantic-threshold:1.0}") double semanticThreshold) {
        this.index = index;
        this.semantic = semantic.getIfAvailable();
        this.semanticThreshold = semanticThreshold;
        this.chat = chat.defaultSystem(SYSTEM).build();
        this.modelEnabled = !apiKey.isBlank();
        this.model = model;
    }

    /**
     * Lexical mode: the BM25 top 6. Hybrid mode: the BM25 and embedding top 20 lists fused by reciprocal rank, top 6
     * kept. Coverage always comes from the BM25 top 6, so the lexical gate means the same thing in both modes.
     */
    public Retrieval retrieve(String question) {
        List<Bm25Index.Hit> lexical = index.search(question, CANDIDATES);
        List<Bm25Index.Hit> top = lexical.subList(0, Math.min(Bm25Index.TOP_K, lexical.size()));
        double coverage = Bm25Index.coverage(top);
        if (semantic == null) {
            List<Source> sources = top.stream().map(h -> new Source(h.chunk().id(), h.chunk().kind(), h.chunk().title(),
                    h.chunk().url(), round(h.score()), round(h.coverage()), h.chunk().text())).toList();
            return new Retrieval(top.stream().map(Bm25Index.Hit::chunk).toList(), sources, coverage, null);
        }
        List<SemanticIndex.Scored> sem = semantic.search(question, CANDIDATES);
        Map<String, Double> fused = new LinkedHashMap<>();
        Map<String, Chunk> byId = new LinkedHashMap<>();
        Map<String, Double> lexCoverage = new LinkedHashMap<>();
        for (int i = 0; i < lexical.size(); i++) {
            Chunk c = lexical.get(i).chunk();
            fused.merge(c.id(), 1.0 / (RRF_K + i + 1), Double::sum);
            byId.put(c.id(), c);
            lexCoverage.put(c.id(), lexical.get(i).coverage());
        }
        for (int i = 0; i < sem.size(); i++) {
            Chunk c = sem.get(i).chunk();
            fused.merge(c.id(), 1.0 / (RRF_K + i + 1), Double::sum);
            byId.put(c.id(), c);
        }
        List<String> ids = fused.keySet().stream()
                .sorted(Comparator.comparingDouble((String id) -> fused.get(id)).reversed().thenComparing(id -> id))
                .limit(Bm25Index.TOP_K).toList();
        List<Chunk> chunks = ids.stream().map(byId::get).toList();
        List<Source> sources = chunks.stream().map(c -> new Source(c.id(), c.kind(), c.title(), c.url(),
                round(fused.get(c.id())), round(lexCoverage.getOrDefault(c.id(), 0.0)), c.text())).toList();
        return new Retrieval(chunks, sources, coverage, sem.isEmpty() ? 0 : sem.getFirst().similarity());
    }

    public AskResponse ask(String question, double threshold) {
        Retrieval r = retrieve(question);
        double coverage = r.coverage();
        List<Source> sources = r.sources();
        Double similarity = r.similarity() == null ? null : round(r.similarity());
        boolean semanticPass = r.similarity() != null && r.similarity() >= semanticThreshold;
        if ((coverage < threshold && !semanticPass) || r.chunks().isEmpty()) {
            return new AskResponse(question, "declined-by-gate", coverage, threshold, sources,
                    "The spec passages don't cover enough of this question to answer it.", List.of(), null, 0, similarity);
        }
        if (!modelEnabled) {
            return new AskResponse(question, "retrieval-only", coverage, threshold, sources, null, List.of(),
                    null, 0, similarity);
        }
        List<Chunk> given = r.chunks();
        long start = System.nanoTime();
        AnswerDraft draft = chat.prompt()
                .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
                .user(userPrompt(question, given))
                .call()
                .entity(AnswerDraft.class);
        long ms = (System.nanoTime() - start) / 1_000_000;
        List<CitationChecker.Checked> checked = CitationChecker.check(draft.citations(), given);
        return new AskResponse(question, status(draft.covered(), checked), coverage, threshold, sources, draft.answer(), checked, model, ms,
                similarity);
    }

    /**
     * An answer is shown only when it has citations and every one of them checks out. One failed quote is enough to
     * mark the whole answer unsupported, since the claim it was meant to back is unbacked.
     */
    public static String status(boolean covered, List<CitationChecker.Checked> checked) {
        if (!covered) {
            return "declined-by-model";
        }
        if (checked.isEmpty() || !checked.stream().allMatch(CitationChecker.Checked::verified)) {
            return "unsupported";
        }
        return "answered";
    }

    static String userPrompt(String question, List<Chunk> given) {
        StringBuilder p = new StringBuilder("Passages:\n\n");
        for (Chunk c : given) {
            p.append('[').append(c.id()).append("] ").append(c.title()).append('\n').append(c.text()).append("\n\n");
        }
        p.append("Question: ").append(question);
        return p.toString();
    }

    public boolean hybrid() {
        return semantic != null;
    }

    public double semanticThreshold() {
        return semanticThreshold;
    }

    public boolean modelEnabled() {
        return modelEnabled;
    }

    static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
