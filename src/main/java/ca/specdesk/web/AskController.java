package ca.specdesk.web;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ca.specdesk.answer.SpecAnswerService;

@RestController
@RequestMapping("/api")
public class AskController {

    public record AskRequest(String question, Double threshold) {
    }

    private final SpecAnswerService service;

    public AskController(SpecAnswerService service) {
        this.service = service;
    }

    @PostMapping("/ask")
    public ResponseEntity<?> ask(@RequestBody AskRequest req) {
        String q = req.question() == null ? "" : req.question().strip();
        if (q.isEmpty() || q.length() > 400) {
            return ResponseEntity.badRequest().body(Map.of("error", "question must be 1 to 400 characters"));
        }
        double t = req.threshold() == null ? SpecAnswerService.DEFAULT_THRESHOLD : req.threshold();
        if (t < 0 || t > 1) {
            return ResponseEntity.badRequest().body(Map.of("error", "threshold must be between 0 and 1"));
        }
        return ResponseEntity.ok(service.ask(q, t));
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "modelEnabled", service.modelEnabled());
    }
}
