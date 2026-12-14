# Spec Desk

Live: https://venuiti-demo.vercel.app

A Java service that answers developer questions about the Canadian FHIR profiles with Claude, cites the exact passage, checks every quote against it word for word, and says so when the documents don't cover a question.

I built it from DevStaff Canada's "AI + Java Developer" posting, which asks for LLM features (RAG, prompt engineering, Anthropic and OpenAI APIs) inside a Java Spring Boot backend. Venuiti Healthcare's ePrescribing page says it is "Built on Canada Health Infoway national standards", so the documents here are the CA Baseline FHIR profiles from HL7 Canada and the FHIR R4 core spec they build on. Venuiti, DevStaff and Infoway aren't involved. No logos, no patient data: the corpus is specification text only.

Built by Abdallah Safi with AI agents (Claude Code) as the dev team.

## What it does

`POST /api/ask {"question": "..."}` runs four steps (`SpecAnswerService.java`):

1. **Retrieve.** BM25 over 361 passages picks the top 6. A passage is one element of a CA Baseline profile's differential (only what the Canadian profile changes), one element of an R4 resource's snapshot, or a section of a CA Baseline guidance page.
2. **Gate.** Coverage is the share of the question's words, weighted so rare words count more, that the best passage contains. Below 0.35 the service declines without calling a model.
3. **Answer.** Claude (`claude-sonnet-5-5`) gets the passages through Spring AI's `ChatClient` and returns structured output: `covered`, `answer`, and citations as passage id plus an exact quote. The system prompt tells it to decline instead of filling gaps from memory.
4. **Check.** `CitationChecker` marks a citation verified only if it names a passage Claude was given and the quote appears in that passage (case and spacing aside). An answer comes back as `answered` only if it has citations and every one checks out. One failed quote makes it `unsupported`, and it isn't shown as an answer.

Stack: Java 21, Spring Boot 4.2.0, Spring AI 2.1.0 (`spring-ai-starter-model-anthropic`), Jackson 3. No database: the corpus ships inside the jar.

The page (`web/`) is static. It replays the recorded runs, and the retrieval and gate run in your browser on whatever you type. `web/search.js` is a port of `Tokenizer.java` and `Bm25Index.java`; `scripts/parity.mjs` checks that it ranks all 33 test questions, plus 6 odd-input probes such as "constructor" and "__proto__", exactly like the Java code (39 of 39 match, same ids, same scores). Claude isn't called from the page because a public live call would need a paid API key.

## Results

Everything below is in `web/data/` and comes from the graders in `src/main/java/ca/specdesk/eval/`, not typed by hand.

- **Answer key first.** The 33 test questions (`src/main/resources/eval/questions.json`, 25 the documents answer and 8 they don't) and their expected passages and key terms were committed before the first model run (commit `6f7f665`).
- **Claude through the service, gate off** (`runs.json`): 32 of 33 pass, first run, no prompt changes. A covered question passes only if Claude says it's covered, at least one verified quote comes from an expected passage, no quote fails its check, and the answer names the key terms. That last check is a substring match, so a pass means "cites the right passage and names the right terms", not "true". Truth is checked separately below. An uncovered question passes only on a real decline; a missing model or an error doesn't count. Regrading never trusts saved flags: it checks every passage still matches the pinned corpus, checks every quote again, and fails if any question in the key is missing or repeated. The miss is q25: CA Baseline doesn't change `MedicationRequest.dosageInstruction`, so the R4 `0..*` applies, and Claude declined because no Canadian passage confirmed that. It declined all 8 uncovered questions. Every quote in every answer checked out.
- **The gate, one tuning round.** It was set to 0.5 before the run. At 0.5 it would have blocked 6 answerable questions (q03, q05, q06, q08, q12, q14), so I moved it to 0.35 after that one look. On the same 33 questions that gives 32 passing outcomes and skips the model call for 7 of the 8 uncovered ones. That number was tuned on these questions, so it's optimistic.
- **Held-out set** (`heldout-runs.json`): 13 new questions (9 covered, 4 not) written and committed after the threshold change, run once. Claude passed 13 of 13 with the gate off. With the gate at 0.35 it's 12 of 13: the gate blocked h02, "How do I write a request telling someone not to give a drug?", because its wording barely overlaps the spec's: the best passage covers 0.19 of it, and `MedicationRequest.doNotPerform` ranks fifth. Word matching misses paraphrases. Embeddings next to BM25 are the fix I'd try next.
- **Read against the sources.** A separate Codex (GPT-6.1 Sol) review read all 33 answers Claude gave across the test and held-out sets against the passages it was given, strictly: cardinalities, paths, profile names, bindings, and anything an answer says a passage leaves out. 33 of 33 were supported, none false. It also found no wrongful decline among the 13 declines. The agent that built this did the same read first and found nothing either. No person has checked them.
- **Latency:** median 2,390 ms per model call across all 33 test calls, 2,632 ms across the 24 that answered. The runs went through a local Anthropic-compatible proxy on my Claude subscription, so there was no API bill. With `ANTHROPIC_API_KEY` set and no base URL, the same code calls api.anthropic.com.

What the gate shows here: Claude declined every uncovered question on its own, so on these sets the gate saved model calls and caught nothing Claude didn't. Its real cost is the paraphrase miss.

### Embeddings experiment: tried, didn't help

The posting names embeddings, and h02 looked like the case for them. `--specdesk.retrieval=hybrid` adds a local embedding model (all-MiniLM-L6-v2 through Spring AI's `TransformersEmbeddingModel`, ONNX, no key) and fuses its top 20 with the BM25 top 20 by reciprocal rank. Before it first ran I fixed two things: a 10-question reworded set (`eval/paraphrase.json`, 7 covered, 3 not), and the rule for its gate threshold (the highest similarity any uncovered test question reaches, plus 0.01, which came out at 0.63).

- **Retrieval** (`embeddings.json`): the expected passage was in the top 6 for 25 of 25 covered test questions with BM25 alone and 23 of 25 hybrid; 9 of 9 both ways on the held-out set; 5 of 7 BM25 and 4 of 7 hybrid on the reworded set.
- **Gate:** the embedding side let nothing extra through on any set, h02 included. Uncovered questions reached 0.62 similarity while reworded covered ones sat between 0.39 and 0.56, so this model can't tell them apart.
- **Claude on the reworded set, gate off:** 8 of 10 with BM25 (`paraphrase-runs.json`), 7 of 10 hybrid (`paraphrase-hybrid-runs.json`). Hybrid found `Patient.deceased[x]` for p05 and lost `groupIdentifier` for p07. On p02 the hybrid passages had no `MedicationDispense.daysSupply`, so Claude answered with the prescription-side `expectedSupplyDuration`. That's true, but the key asked for `daysSupply`, so it counts as a miss. Every other miss was Claude saying the passages don't cover it, not a wrong answer.

So BM25 stays the default. A small general-purpose embedding model doesn't know that "not to give a drug" means `doNotPerform`. Next I'd try a larger embedding model, or a lower lexical gate that hands Claude more borderline questions, since Claude has declined every uncovered one so far.

## Run it

Java 21 and Maven 3.9. The jar is about 250 MB because the optional embedding mode bundles ONNX Runtime.

```bash
mvn package                                   # build and run the tests
java -jar target/spec-desk-0.1.0.jar          # API on :8080; with no key, /api/ask returns retrieval and gate only
ANTHROPIC_API_KEY=sk-ant-... java -jar target/spec-desk-0.1.0.jar   # full path with Claude

curl -s localhost:8080/api/ask -H 'content-type: application/json' \
  -d '{"question":"In CA Baseline, which profile must MedicationRequest.subject point to?"}'

J="java -jar target/spec-desk-0.1.0.jar --spring.main.web-application-type=none"
$J --export=web/data                     # index.json and the Java rankings for the parity check
node scripts/parity.mjs                  # JavaScript port vs Java
$J --eval=web/data                       # re-record the 33 runs (calls Claude), then grade
$J --eval=web/data --set=heldout         # the held-out 13
$J --regrade=web/data                    # grade the saved runs again, no model calls
$J --specdesk.retrieval=hybrid --embed-report=web/data     # BM25 vs hybrid retrieval, no model calls
$J --specdesk.retrieval=hybrid --specdesk.semantic-threshold=0.63 --eval=web/data --set=paraphrase
bash scripts/fetch-sources.sh            # re-download the pinned spec files
```

`ANTHROPIC_BASE_URL` points it at another Anthropic-compatible endpoint. `SPECDESK_MODEL` changes the model.

## Real vs not

- Every passage is text from the pinned public files in `src/main/resources/corpus/`: CA Baseline commit `c3c630d` (HL7 Canada, github.com/HL7-Canada/ca-baseline, version 1.0.2) and FHIR R4 4.0.1 (hl7.org/fhir/R4). Both are CC0. Element passages are rendered from the StructureDefinition fields that are present (cardinality, types, binding, short, definition, comment, constraints); nothing is added. Inherited plumbing elements (`id`, `meta`, `extension` and the like) are left out of the R4 side.
- The answers on the page are recorded real runs of this service, saved exactly as they came back. The page doesn't call Claude.
- The questions and answer keys are mine. CA Baseline is a baseline, not CA Core+ or PrescribeIT, and it is from 2026-09-04. A real ePrescribing build would answer from the specs a project is certified against.
