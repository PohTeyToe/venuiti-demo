package ca.specdesk.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Word splitter shared with the page. {@code web/search.js} copies these rules and this stopword list exactly;
 * {@code ParityTest} and {@code scripts/parity.mjs} check they agree.
 */
public final class Tokenizer {

    public static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "does", "for", "from", "has", "have",
            "how", "i", "if", "in", "into", "is", "it", "its", "of", "on", "or", "should", "so", "that", "the",
            "their", "then", "there", "these", "this", "to", "was", "what", "when", "where", "which", "who",
            "why", "will", "with", "would", "you", "your", "we", "our", "my", "me", "any", "all", "about");

    private Tokenizer() {
    }

    public static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        String cleaned = text.replace("[x]", " ");
        StringBuilder piece = new StringBuilder();
        for (int i = 0; i <= cleaned.length(); i++) {
            char c = i < cleaned.length() ? cleaned.charAt(i) : ' ';
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                piece.append(c);
            } else if (!piece.isEmpty()) {
                emit(piece.toString(), out);
                piece.setLength(0);
            }
        }
        return out;
    }

    private static void emit(String piece, List<String> out) {
        add(piece.toLowerCase(), out);
        List<String> humps = humps(piece);
        if (humps.size() > 1) {
            for (String h : humps) {
                add(h.toLowerCase(), out);
            }
        }
    }

    /** Splits where a lowercase letter or digit is followed by an uppercase letter. */
    static List<String> humps(String piece) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 1; i < piece.length(); i++) {
            char prev = piece.charAt(i - 1);
            char cur = piece.charAt(i);
            boolean prevLowerOrDigit = (prev >= 'a' && prev <= 'z') || (prev >= '0' && prev <= '9');
            if (prevLowerOrDigit && cur >= 'A' && cur <= 'Z') {
                parts.add(piece.substring(start, i));
                start = i;
            }
        }
        parts.add(piece.substring(start));
        return parts;
    }

    private static void add(String token, List<String> out) {
        if (STOPWORDS.contains(token)) {
            return;
        }
        out.add(stem(token));
    }

    static String stem(String t) {
        if (t.length() <= 3) {
            return t;
        }
        if (t.endsWith("ies")) {
            return t.substring(0, t.length() - 3) + "y";
        }
        if (t.endsWith("s") && !t.endsWith("ss") && !t.endsWith("us") && !t.endsWith("is")) {
            return t.substring(0, t.length() - 1);
        }
        return t;
    }
}
