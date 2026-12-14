package ca.specdesk;

import java.util.List;
import java.util.Map;

import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import ca.specdesk.corpus.Chunk;
import ca.specdesk.corpus.CorpusLoader;
import ca.specdesk.search.Bm25Index;
import ca.specdesk.search.SemanticIndex;

@SpringBootApplication
public class SpecDeskApplication {

    public static void main(String[] args) {
        SpringApplication.run(SpecDeskApplication.class, args);
    }

    @Bean
    List<Chunk> chunks() {
        return new CorpusLoader().load();
    }

    @Bean
    Bm25Index index(List<Chunk> chunks) {
        return new Bm25Index(chunks);
    }

    /** Hybrid mode only. all-MiniLM-L6-v2 runs locally through ONNX; the first start downloads it (about 90 MB). */
    @Bean
    @ConditionalOnProperty(name = "specdesk.retrieval", havingValue = "hybrid")
    SemanticIndex semanticIndex(List<Chunk> chunks) throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setResourceCacheDirectory(System.getProperty("user.home") + "/.cache/spec-desk-onnx");
        model.setTokenizerOptions(Map.of("padding", "true", "truncation", "true", "maxLength", "256"));
        model.afterPropertiesSet();
        return new SemanticIndex(model, chunks);
    }
}
