package ca.specdesk.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.ai.embedding.EmbeddingModel;

import ca.specdesk.corpus.Chunk;

/**
 * Embedding search over the same chunks, for the hybrid mode ({@code specdesk.retrieval=hybrid}). Vectors come from
 * a local ONNX model through Spring AI, so it needs no API key and costs nothing per call.
 */
public final class SemanticIndex {

    public record Scored(Chunk chunk, double similarity) {
    }

    private static final int MAX_CHARS = 1200;

    private final EmbeddingModel model;
    private final List<Chunk> chunks;
    private final List<float[]> vectors;

    public SemanticIndex(EmbeddingModel model, List<Chunk> chunks) {
        this.model = model;
        this.chunks = chunks;
        List<float[]> v = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i += 32) {
            List<String> batch = chunks.subList(i, Math.min(i + 32, chunks.size())).stream().map(SemanticIndex::text).toList();
            v.addAll(model.embed(batch));
        }
        this.vectors = List.copyOf(v);
    }

    static String text(Chunk c) {
        String t = c.title() + "\n" + c.text();
        return t.length() > MAX_CHARS ? t.substring(0, MAX_CHARS) : t;
    }

    public List<Scored> search(String query, int k) {
        float[] q = model.embed(query);
        List<Scored> out = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            out.add(new Scored(chunks.get(i), cosine(q, vectors.get(i))));
        }
        out.sort(Comparator.comparingDouble(Scored::similarity).reversed().thenComparing(s -> s.chunk().id()));
        return List.copyOf(out.subList(0, Math.min(k, out.size())));
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }
}
