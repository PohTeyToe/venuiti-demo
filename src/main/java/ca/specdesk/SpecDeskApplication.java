package ca.specdesk;

import java.util.List;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import ca.specdesk.corpus.Chunk;
import ca.specdesk.corpus.CorpusLoader;
import ca.specdesk.search.Bm25Index;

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
}
