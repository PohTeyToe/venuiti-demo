package ca.specdesk.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import ca.specdesk.corpus.Chunk;

/**
 * BM25 over the chunks, plus a coverage score: how much of the question's weighted vocabulary the passage
 * actually contains. Coverage is what the gate looks at before any model call.
 */
public final class Bm25Index {

    public static final double K1 = 1.2;
    public static final double B = 0.75;
    public static final int TOP_K = 6;

    public record Hit(Chunk chunk, double score, double coverage) {
    }

    public record Doc(Chunk chunk, Map<String, Integer> tf, int len) {
    }

    private final List<Doc> docs;
    private final Map<String, Integer> df;
    private final double avgLen;

    public Bm25Index(List<Chunk> chunks) {
        List<Doc> d = new ArrayList<>();
        Map<String, Integer> freq = new TreeMap<>();
        long total = 0;
        for (Chunk c : chunks) {
            List<String> toks = new ArrayList<>();
            // The title counts twice: it names the resource and element, which is what most questions ask about.
            toks.addAll(Tokenizer.tokens(c.title()));
            toks.addAll(Tokenizer.tokens(c.title()));
            toks.addAll(Tokenizer.tokens(c.text()));
            Map<String, Integer> tf = new TreeMap<>();
            for (String t : toks) {
                tf.merge(t, 1, Integer::sum);
            }
            for (String t : tf.keySet()) {
                freq.merge(t, 1, Integer::sum);
            }
            total += toks.size();
            d.add(new Doc(c, Map.copyOf(tf), toks.size()));
        }
        this.docs = List.copyOf(d);
        this.df = freq;
        this.avgLen = docs.isEmpty() ? 0 : (double) total / docs.size();
    }

    public List<Hit> search(String query, int k) {
        List<String> terms = new ArrayList<>(new LinkedHashSet<>(Tokenizer.tokens(query)));
        double idfTotal = 0;
        Map<String, Double> idf = new HashMap<>();
        for (String t : terms) {
            double w = idf(df.getOrDefault(t, 0));
            idf.put(t, w);
            idfTotal += w;
        }
        List<Hit> hits = new ArrayList<>();
        for (Doc doc : docs) {
            double score = 0;
            double covered = 0;
            for (String t : terms) {
                Integer tf = doc.tf().get(t);
                if (tf == null) {
                    continue;
                }
                double w = idf.get(t);
                covered += w;
                score += w * tf * (K1 + 1) / (tf + K1 * (1 - B + B * doc.len() / avgLen));
            }
            if (score > 0) {
                hits.add(new Hit(doc.chunk(), score, idfTotal == 0 ? 0 : covered / idfTotal));
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(h -> h.chunk().id()));
        return List.copyOf(hits.subList(0, Math.min(k, hits.size())));
    }

    /** Highest coverage among the given hits, or 0 when nothing matched. */
    public static double coverage(List<Hit> hits) {
        return hits.stream().mapToDouble(Hit::coverage).max().orElse(0);
    }

    double idf(int n) {
        return Math.log(1 + (docs.size() - n + 0.5) / (n + 0.5));
    }

    public List<Doc> docs() {
        return docs;
    }

    public Map<String, Integer> df() {
        return df;
    }

    public double avgLen() {
        return avgLen;
    }
}
