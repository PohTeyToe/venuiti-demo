package ca.specdesk.eval;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import ca.specdesk.answer.AnswerDraft;
import ca.specdesk.answer.CitationChecker;
import ca.specdesk.answer.SpecAnswerService;
import ca.specdesk.answer.SpecAnswerService.AskResponse;
import ca.specdesk.corpus.CorpusLoader;
import ca.specdesk.search.Bm25Index;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Offline jobs, run with the web server off:
 *
 * <pre>
 * java -jar app.jar --spring.main.web-application-type=none --export=web/data   # index.json + search.json
 * java -jar app.jar --spring.main.web-application-type=none --eval=web/data     # runs.json + eval.json (calls Claude)
 * java -jar app.jar --spring.main.web-application-type=none --regrade=web/data  # re-grade runs.json, no model calls
 * </pre>
 */
@Component
public class CommandLine implements ApplicationRunner {

    private final Bm25Index index;
    private final SpecAnswerService service;
    private final String model;
    private final JsonMapper json = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    public CommandLine(Bm25Index index, SpecAnswerService service, @Value("${spring.ai.anthropic.chat.model}") String model) {
        this.index = index;
        this.service = service;
        this.model = model;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("export")) {
            export(Path.of(args.getOptionValues("export").getFirst()));
        }
        if (args.containsOption("eval")) {
            if (!service.modelEnabled()) {
                throw new IllegalStateException("--eval needs ANTHROPIC_API_KEY");
            }
            eval(Path.of(args.getOptionValues("eval").getFirst()), set(args));
        }
        if (args.containsOption("regrade")) {
            regrade(Path.of(args.getOptionValues("regrade").getFirst()), set(args));
        }
        if (args.containsOption("embed-report")) {
            if (!service.hybrid()) {
                throw new IllegalStateException("--embed-report needs --specdesk.retrieval=hybrid");
            }
            embedReport(Path.of(args.getOptionValues("embed-report").getFirst()));
        }
    }

    /**
     * Retrieval-only comparison of the lexical and hybrid modes on all three question sets, no model calls.
     *
     * <p>The embedding threshold is picked by a rule fixed before this report first ran: on the 33 test questions
     * only, take the highest similarity any uncovered question reaches and add 0.01, so the embedding side lets none
     * of them through. The held-out and paraphrase sets then test that number.
     */
    void embedReport(Path dir) throws IOException {
        List<String> sets = List.of("questions", "heldout", "paraphrase");
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        double maxUncovered = 0;
        for (String set : sets) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Grader.Question q : questions(set)) {
                List<Bm25Index.Hit> lexical = index.search(q.question(), Bm25Index.TOP_K);
                SpecAnswerService.Retrieval hybrid = service.retrieve(q.question());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", q.id());
                m.put("covered", q.covered());
                m.put("coverage", Bm25Index.coverage(lexical));
                m.put("similarity", hybrid.similarity());
                m.put("lexicalRank", rank(lexical.stream().map(h -> h.chunk().id()).toList(), q.sources()));
                m.put("hybridRank", rank(hybrid.chunks().stream().map(c -> c.id()).toList(), q.sources()));
                list.add(m);
                if (set.equals("questions") && !q.covered()) {
                    maxUncovered = Math.max(maxUncovered, hybrid.similarity());
                }
            }
            rows.put(set, list);
        }
        double s = Math.ceil((maxUncovered + 0.01) * 100) / 100.0;
        double t = SpecAnswerService.DEFAULT_THRESHOLD;
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String set : sets) {
            int covered = 0;
            int lexTop6 = 0;
            int hybTop6 = 0;
            int lexBlocked = 0;
            int hybBlocked = 0;
            int lexLetThrough = 0;
            int hybLetThrough = 0;
            for (Map<String, Object> m : rows.get(set)) {
                boolean cov = (boolean) m.get("covered");
                boolean lexPass = (double) m.get("coverage") >= t;
                boolean hybPass = lexPass || (double) m.get("similarity") >= s;
                if (cov) {
                    covered++;
                    lexTop6 += m.get("lexicalRank") != null ? 1 : 0;
                    hybTop6 += m.get("hybridRank") != null ? 1 : 0;
                    lexBlocked += lexPass ? 0 : 1;
                    hybBlocked += hybPass ? 0 : 1;
                } else {
                    lexLetThrough += lexPass ? 1 : 0;
                    hybLetThrough += hybPass ? 1 : 0;
                }
            }
            summary.put(set, Map.of("questions", rows.get(set).size(), "covered", covered,
                    "expectedInTop6Lexical", lexTop6, "expectedInTop6Hybrid", hybTop6,
                    "answerableBlockedLexicalGate", lexBlocked, "answerableBlockedHybridGate", hybBlocked,
                    "uncoveredPassingLexicalGate", lexLetThrough, "uncoveredPassingHybridGate", hybLetThrough));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", "sentence-transformers/all-MiniLM-L6-v2 (ONNX, Spring AI TransformersEmbeddingModel)");
        out.put("lexicalThreshold", t);
        out.put("semanticThreshold", s);
        out.put("semanticThresholdRule", "highest similarity of an uncovered question in the 33 test questions, plus 0.01");
        out.put("summary", summary);
        out.put("questions", rows);
        Files.writeString(dir.resolve("embeddings.json"), json.writeValueAsString(out));
        System.out.println("semantic threshold " + s + " " + summary);
    }

    static Integer rank(List<String> ids, List<String> expected) {
        for (int i = 0; i < ids.size(); i++) {
            if (expected.contains(ids.get(i))) {
                return i + 1;
            }
        }
        return null;
    }

    /** {@code --set=heldout} uses eval/heldout.json and writes heldout-*.json; the default set is eval/questions.json. */
    static String set(ApplicationArguments args) {
        return args.containsOption("set") ? args.getOptionValues("set").getFirst() : "questions";
    }

    String file(String set, String name) {
        return (set.equals("questions") ? "" : set + "-") + (service.hybrid() ? "hybrid-" : "") + name;
    }

    void export(Path dir) throws IOException {
        Files.createDirectories(dir);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (Bm25Index.Doc d : index.docs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.chunk().id());
            m.put("kind", d.chunk().kind());
            m.put("resource", d.chunk().resource());
            m.put("path", d.chunk().path());
            m.put("title", d.chunk().title());
            m.put("url", d.chunk().url());
            m.put("text", d.chunk().text());
            m.put("len", d.len());
            m.put("tf", d.tf());
            chunks.add(m);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("caBaselineCommit", CorpusLoader.CA_COMMIT);
        meta.put("caBaselineVersion", CorpusLoader.CA_VERSION);
        meta.put("fhirVersion", CorpusLoader.FHIR_VERSION);
        meta.put("chunks", chunks.size());
        meta.put("builtAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        meta.put("bm25", Map.of("k1", Bm25Index.K1, "b", Bm25Index.B, "avgLen", index.avgLen(), "topK", Bm25Index.TOP_K));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", meta);
        out.put("chunks", chunks);
        out.put("df", index.df());
        Files.writeString(dir.resolve("index.json"),
                JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build().writeValueAsString(out));

        // Java's own ranking for every test question, so the page's JavaScript port can be checked against it.
        List<Map<String, Object>> parity = new ArrayList<>();
        for (Grader.Question q : questions("questions")) {
            List<Bm25Index.Hit> hits = index.search(q.question(), Bm25Index.TOP_K);
            parity.add(Map.of("id", q.id(), "question", q.question(), "coverage", Bm25Index.coverage(hits),
                    "hits", hits.stream().map(h -> Map.of("id", h.chunk().id(), "score", h.score(), "coverage", h.coverage())).toList()));
        }
        Files.writeString(dir.resolve("search-java.json"), json.writeValueAsString(parity));

        // Odd inputs for the parity check only: words that are also JavaScript object property names, symbols,
        // an empty-after-stopwords query and unknown words.
        List<Map<String, Object>> probes = new ArrayList<>();
        int n = 0;
        for (String probe : List.of("MedicationRequest.subject constructor", "__proto__ toString valueOf hasOwnProperty",
                "the of and what", "zzz qqq", "MedicationRequest[x] dispenseRequest.validityPeriod 1..1 0..*",
                "PractitionerRole identifier SHOULD support legacy")) {
            List<Bm25Index.Hit> hits = index.search(probe, Bm25Index.TOP_K);
            probes.add(Map.of("id", "probe" + (++n), "question", probe, "coverage", Bm25Index.coverage(hits),
                    "hits", hits.stream().map(h -> Map.of("id", h.chunk().id(), "score", h.score(), "coverage", h.coverage())).toList()));
        }
        Files.writeString(dir.resolve("search-java-probes.json"), json.writeValueAsString(probes));
        System.out.println("exported " + chunks.size() + " chunks and " + parity.size() + " rankings to " + dir);
    }

    void eval(Path dir, String set) throws IOException {
        List<Map<String, Object>> runs = new ArrayList<>();
        for (Grader.Question q : questions(set)) {
            AskResponse r = service.ask(q.question(), 0.0); // gate off while recording, so every question has an answer
            System.out.println(q.id() + " " + r.status() + " " + r.latencyMs() + "ms");
            runs.add(Map.of("question", q, "response", r));
        }
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(file(set, "raw-runs.json")), json.writeValueAsString(Map.of(
                "model", model, "recordedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), "runs", runs)));
        regrade(dir, set);
    }

    record RawRun(Grader.Question question, AskResponse response) {
    }

    record RawRuns(String model, String recordedAt, List<RawRun> runs) {
    }

    /** Grades raw-runs.json against the current answer key and writes runs.json and eval.json. */
    void regrade(Path dir, String set) throws IOException {
        RawRuns raw = json.readValue(Files.readString(dir.resolve(file(set, "raw-runs.json"))), RawRuns.class);
        Map<String, Grader.Question> key = new LinkedHashMap<>();
        for (Grader.Question q : questions(set)) {
            key.put(q.id(), q);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<Grader.Grade> grades = new ArrayList<>();
        List<AskResponse> responses = new ArrayList<>();
        List<Grader.Question> qs = new ArrayList<>();
        List<String> recordedIds = raw.runs().stream().map(r -> r.question().id()).toList();
        if (!recordedIds.equals(List.copyOf(key.keySet()))) {
            throw new IllegalStateException("recorded runs " + recordedIds + " don't match the answer key " + key.keySet()
                    + " one for one, in order");
        }
        for (RawRun saved : raw.runs()) {
            Grader.Question q = key.get(saved.question().id());
            if (!q.question().equals(saved.question().question())) {
                throw new IllegalStateException(q.id() + " question text changed since it was recorded");
            }
            AskResponse response = recheck(saved.response());
            Grader.Grade g = Grader.grade(q, response);
            grades.add(g);
            responses.add(response);
            qs.add(q);
            RawRun run = new RawRun(q, response);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", q.id());
            m.put("question", q.question());
            m.put("expected", Map.of("covered", q.covered(), "sources", q.sources(), "facts", q.facts(), "why", q.why()));
            m.put("coverage", run.response().coverage());
            m.put("retrieval", run.response().sources().stream()
                    .map(s -> Map.of("id", s.id(), "score", s.score(), "coverage", s.coverage())).toList());
            m.put("claude", Map.of("status", run.response().status(), "answer", String.valueOf(run.response().answer()),
                    "citations", run.response().citations(), "latencyMs", run.response().latencyMs()));
            m.put("grade", g);
            out.add(m);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("model", raw.model());
        meta.put("recordedAt", raw.recordedAt());
        meta.put("threshold", SpecAnswerService.DEFAULT_THRESHOLD);
        meta.put("retrieval", service.hybrid() ? "hybrid" : "lexical");
        if (service.hybrid()) {
            meta.put("semanticThreshold", service.semanticThreshold());
        }
        meta.put("thresholdBeforeTuning", 0.5);
        meta.put("tuningRounds", 1);
        meta.put("note", "Recorded from the Spring Boot service with the gate off, so every question has Claude's answer. "
                + "The gate is applied afterwards from each question's coverage.");
        Files.writeString(dir.resolve(file(set, "runs.json")), json.writeValueAsString(Map.of("meta", meta, "runs", out)));

        List<Map<String, Object>> sweep = new ArrayList<>();
        for (int i = 0; i <= 20; i++) {
            double t = i / 20.0;
            int correct = 0;
            int wrongShown = 0;
            int declined = 0;
            for (int j = 0; j < qs.size(); j++) {
                boolean gateDeclines = gateDeclines(responses.get(j), t);
                boolean ok = Grader.correctAt(qs.get(j), grades.get(j), gateDeclines);
                correct += ok ? 1 : 0;
                String st = responses.get(j).status();
                boolean shown = !gateDeclines && (st.equals("answered"));
                if (shown && !ok) {
                    wrongShown++;
                }
                if (gateDeclines || !st.equals("answered")) {
                    declined++;
                }
            }
            sweep.add(Map.of("threshold", t, "correct", correct, "wrongAnswersShown", wrongShown, "declined", declined));
        }
        long covered = qs.stream().filter(Grader.Question::covered).count();
        long gradedPass = grades.stream().filter(Grader.Grade::pass).count();
        long medianMs = responses.stream().mapToLong(AskResponse::latencyMs).sorted()
                .skip(responses.size() / 2).findFirst().orElse(0);
        Map<String, Object> eval = new LinkedHashMap<>();
        eval.put("questions", qs.size());
        eval.put("coveredQuestions", covered);
        eval.put("notCoveredQuestions", qs.size() - covered);
        eval.put("claudePassWithGateOff", gradedPass);
        eval.put("medianLatencyMs", medianMs);
        eval.put("defaultThreshold", SpecAnswerService.DEFAULT_THRESHOLD);
        eval.put("sweep", sweep);
        Files.writeString(dir.resolve(file(set, "eval.json")), json.writeValueAsString(eval));
        System.out.println("graded " + qs.size() + ": " + gradedPass + " pass with the gate off");
    }

    /**
     * Never trusts what was saved. The passages must still match the pinned corpus word for word, every quote is
     * checked again against them, the status is recomputed from those checks, and the coverage the gate reads is
     * recomputed at full precision (retrieval is deterministic, so it must match what was recorded).
     */
    AskResponse recheck(AskResponse r) {
        Map<String, String> corpus = new LinkedHashMap<>();
        for (Bm25Index.Doc d : index.docs()) {
            corpus.put(d.chunk().id(), d.chunk().text());
        }
        List<ca.specdesk.corpus.Chunk> given = new ArrayList<>();
        for (SpecAnswerService.Source s : r.sources()) {
            if (!s.text().equals(corpus.get(s.id()))) {
                throw new IllegalStateException(r.question() + ": passage " + s.id() + " no longer matches the corpus");
            }
            given.add(new ca.specdesk.corpus.Chunk(s.id(), s.kind(), null, null, s.title(), s.url(), s.text()));
        }
        List<CitationChecker.Checked> checked = CitationChecker.check(
                r.citations().stream().map(c -> new AnswerDraft.Citation(c.sourceId(), c.quote())).toList(), given);
        String status = r.status();
        if (status.equals("answered") || status.equals("unsupported")) {
            status = SpecAnswerService.status(true, checked);
        }
        double coverage = service.retrieve(r.question()).coverage();
        if (Math.abs(coverage - r.coverage()) > 0.0005) {
            throw new IllegalStateException(r.question() + ": coverage " + coverage + " differs from recorded " + r.coverage());
        }
        return new AskResponse(r.question(), status, coverage, r.threshold(), r.sources(), r.answer(), checked, r.model(),
                r.latencyMs(), r.similarity());
    }

    /** Lexical gate, plus the embedding side in hybrid mode. */
    boolean gateDeclines(AskResponse r, double t) {
        boolean semanticPass = r.similarity() != null && r.similarity() >= service.semanticThreshold();
        return r.coverage() < t && !semanticPass;
    }

    List<Grader.Question> questions(String set) {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval/" + set + ".json")) {
            return json.readValue(in, new TypeReference<List<Grader.Question>>() {
            });
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
