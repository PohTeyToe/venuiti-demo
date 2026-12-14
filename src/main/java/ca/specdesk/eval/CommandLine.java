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
    }

    /** {@code --set=heldout} uses eval/heldout.json and writes heldout-*.json; the default set is eval/questions.json. */
    static String set(ApplicationArguments args) {
        return args.containsOption("set") ? args.getOptionValues("set").getFirst() : "questions";
    }

    static String file(String set, String name) {
        return set.equals("questions") ? name : set + "-" + name;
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
        for (RawRun run : raw.runs()) {
            Grader.Question q = key.get(run.question().id());
            if (!q.question().equals(run.question().question())) {
                throw new IllegalStateException(q.id() + " question text changed since it was recorded");
            }
            Grader.Grade g = Grader.grade(q, run.response());
            grades.add(g);
            responses.add(run.response());
            qs.add(q);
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
                boolean ok = Grader.correctAt(qs.get(j), responses.get(j), grades.get(j), t);
                correct += ok ? 1 : 0;
                boolean gateDeclines = responses.get(j).coverage() < t;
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

    List<Grader.Question> questions(String set) {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("eval/" + set + ".json")) {
            return json.readValue(in, new TypeReference<List<Grader.Question>>() {
            });
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
