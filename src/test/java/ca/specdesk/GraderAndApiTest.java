package ca.specdesk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import ca.specdesk.answer.CitationChecker;
import ca.specdesk.answer.SpecAnswerService;
import ca.specdesk.answer.SpecAnswerService.AskResponse;
import ca.specdesk.eval.Grader;
import ca.specdesk.web.AskController;

class GraderAndApiTest {

    static Grader.Question covered = new Grader.Question("q", "?", true, List.of("a"), List.of("profile-patient"), "");
    static Grader.Question notCovered = new Grader.Question("n", "?", false, null, null, "");

    static AskResponse response(String status, String answer, double coverage, CitationChecker.Checked... cites) {
        return new AskResponse("?", status, coverage, 0, List.of(), answer, List.of(cites), "m", 1, null);
    }

    @Test
    void coveredQuestionPassesOnlyWithVerifiedExpectedCitationAndFacts() {
        var ok = new CitationChecker.Checked("a", "quote", true, "");
        var bad = new CitationChecker.Checked("b", "quote", false, "not in passage");
        assertTrue(Grader.grade(covered, response("answered", "Must be profile-patient.", 0.6, ok)).pass());
        assertFalse(Grader.grade(covered, response("answered", "Must be a patient.", 0.6, ok)).pass(), "missing fact");
        assertFalse(Grader.grade(covered, response("answered", "profile-patient", 0.6, ok, bad)).pass(), "one failed quote");
        assertFalse(Grader.grade(covered, response("answered", "profile-patient", 0.6)).pass(), "no citations");
        assertFalse(Grader.grade(covered, response("declined-by-model", "profile-patient", 0.6, ok)).pass());
    }

    @Test
    void notCoveredQuestionPassesOnlyWhenDeclined() {
        assertTrue(Grader.grade(notCovered, response("declined-by-model", "not covered", 0.6)).pass());
        assertFalse(Grader.grade(notCovered, response("answered", "made up", 0.6)).pass());
        assertFalse(Grader.grade(notCovered, response("unsupported", "made up", 0.6)).pass());
        assertFalse(Grader.grade(notCovered, response("retrieval-only", null, 0.6)).pass(), "no model is not a decline");
        assertFalse(Grader.grade(notCovered, response("error", null, 0.6)).pass());
        assertTrue(Grader.grade(notCovered, response("declined-by-gate", "x", 0.1)).pass());
    }

    @Test
    void oneFailedQuoteMakesTheWholeAnswerUnsupported() {
        var ok = new CitationChecker.Checked("a", "quote", true, "");
        var bad = new CitationChecker.Checked("b", "Group is always required", false, "not in passage");
        assertEquals("answered", SpecAnswerService.status(true, List.of(ok)));
        assertEquals("unsupported", SpecAnswerService.status(true, List.of(ok, bad)));
        assertEquals("unsupported", SpecAnswerService.status(true, List.of()));
        assertEquals("declined-by-model", SpecAnswerService.status(false, List.of(ok)));
    }

    @Test
    void gateDecidesBeforeTheGrade() {
        var ok = new CitationChecker.Checked("a", "quote", true, "");
        AskResponse good = response("answered", "profile-patient", 0.4, ok);
        Grader.Grade g = Grader.grade(covered, good);
        assertTrue(Grader.correctAt(covered, g, false));
        assertFalse(Grader.correctAt(covered, g, true), "gate blocks an answerable question");
        AskResponse madeUp = response("answered", "x", 0.4);
        assertTrue(Grader.correctAt(notCovered, Grader.grade(notCovered, madeUp), true), "gate saves it");
        assertFalse(Grader.correctAt(notCovered, Grader.grade(notCovered, madeUp), false), "made-up answer shown");
    }

    @Test
    void apiAnswersFromRetrievalWhenNoModelKeyIsSet() throws Exception {
        ChatClient.Builder builder = ChatClient.builder(org.mockito.Mockito.mock(ChatModel.class));
        SpecAnswerService service = new SpecAnswerService(CoreTest.INDEX, new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(ca.specdesk.search.SemanticIndex.class), builder, "", "test-model", 1.0);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AskController(service)).build();
        mvc.perform(post("/api/ask").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"In CA Baseline, which profile must MedicationRequest.subject point to?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("retrieval-only"))
                .andExpect(jsonPath("$.sources[0].id").value("ca/medicationrequest/MedicationRequest.subject"));
        mvc.perform(post("/api/ask").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"What is the sales tax on hockey tickets in Manitoba?\"}"))
                .andExpect(jsonPath("$.status").value("declined-by-gate"));
        mvc.perform(post("/api/ask").contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"\"}"))
                .andExpect(status().isBadRequest());
        assertEquals(false, service.modelEnabled());
    }
}
