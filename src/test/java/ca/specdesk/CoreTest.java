package ca.specdesk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import ca.specdesk.answer.AnswerDraft;
import ca.specdesk.answer.CitationChecker;
import ca.specdesk.corpus.Chunk;
import ca.specdesk.corpus.CorpusLoader;
import ca.specdesk.search.Bm25Index;
import ca.specdesk.search.Tokenizer;

class CoreTest {

    static final List<Chunk> CHUNKS = new CorpusLoader().load();
    static final Bm25Index INDEX = new Bm25Index(CHUNKS);

    @Test
    void tokenizerSplitsCamelCaseDropsStopwordsAndPlurals() {
        assertEquals(List.of("dispenserequest", "dispense", "request", "medicationrequest", "medication", "request", "statuse"),
                Tokenizer.tokens("What is the dispenseRequest of a MedicationRequest[x]? statuses"));
        assertEquals(List.of("category", "class"), Tokenizer.tokens("categories class"));
    }

    @Test
    void corpusHasEveryResourceFromBothSources() {
        for (String type : List.of("Medication", "MedicationRequest", "MedicationDispense", "MedicationStatement",
                "MedicationAdministration", "Patient", "Practitioner", "PractitionerRole")) {
            assertTrue(CHUNKS.stream().anyMatch(c -> c.kind().equals("ca-element") && type.equals(c.resource())), type);
            assertTrue(CHUNKS.stream().anyMatch(c -> c.kind().equals("r4-element") && type.equals(c.resource())), type);
        }
        assertTrue(CHUNKS.stream().anyMatch(c -> c.kind().equals("ca-page")));
        assertEquals(CHUNKS.size(), CHUNKS.stream().map(Chunk::id).distinct().count(), "chunk ids are unique");
    }

    @Test
    void caElementChunkHoldsTheProfileTarget() {
        Chunk subject = CHUNKS.stream().filter(c -> c.id().equals("ca/medicationrequest/MedicationRequest.subject")).findFirst().orElseThrow();
        assertTrue(subject.text().contains("Reference(profile-patient)"), subject.text());
        assertTrue(subject.url().endsWith("structuredefinition-profile-medicationrequest.json#L113"), subject.url());
        Chunk r4 = CHUNKS.stream().filter(c -> c.id().equals("r4/MedicationRequest.medication[x]")).findFirst().orElseThrow();
        assertTrue(r4.url().endsWith("medicationrequest-definitions.html#MedicationRequest.medication_x_"), r4.url());
    }

    @Test
    void searchFindsTheElementAskedAbout() {
        List<Bm25Index.Hit> hits = INDEX.search("Which profile must MedicationRequest.subject reference in CA Baseline?", 6);
        assertTrue(hits.stream().anyMatch(h -> h.chunk().id().equals("ca/medicationrequest/MedicationRequest.subject")));
        assertTrue(Bm25Index.coverage(hits) > 0.5);
    }

    @Test
    void offTopicQuestionHasLowCoverage() {
        List<Bm25Index.Hit> hits = INDEX.search("What is the sales tax rate on hockey tickets in Manitoba?", 6);
        assertTrue(Bm25Index.coverage(hits) < 0.5, "coverage " + Bm25Index.coverage(hits));
    }

    @Test
    void citationMustQuoteAGivenPassageWordForWord() {
        Chunk c = new Chunk("x", "ca-page", null, null, "t", "u", "The subject   must be a Patient.");
        List<CitationChecker.Checked> r = CitationChecker.check(List.of(
                new AnswerDraft.Citation("x", "subject must be a patient"),
                new AnswerDraft.Citation("x", "subject should be a patient"),
                new AnswerDraft.Citation("y", "subject must be a patient")), List.of(c));
        assertTrue(r.get(0).verified());
        assertFalse(r.get(1).verified());
        assertFalse(r.get(2).verified());
    }
}
