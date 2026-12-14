// Port of Tokenizer.java and Bm25Index.java. scripts/parity.mjs checks it against the Java ranking
// (web/data/search-java.json) for every test question. Change both or neither.

const STOPWORDS = new Set([
  "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "does", "for", "from", "has", "have",
  "how", "i", "if", "in", "into", "is", "it", "its", "of", "on", "or", "should", "so", "that", "the",
  "their", "then", "there", "these", "this", "to", "was", "what", "when", "where", "which", "who",
  "why", "will", "with", "would", "you", "your", "we", "our", "my", "me", "any", "all", "about",
]);

export const TOP_K = 6;

function stem(t) {
  if (t.length <= 3) return t;
  if (t.endsWith("ies")) return t.slice(0, -3) + "y";
  if (t.endsWith("s") && !t.endsWith("ss") && !t.endsWith("us") && !t.endsWith("is")) return t.slice(0, -1);
  return t;
}

function humps(piece) {
  const parts = [];
  let start = 0;
  for (let i = 1; i < piece.length; i++) {
    const prev = piece[i - 1];
    const cur = piece[i];
    if (/[a-z0-9]/.test(prev) && /[A-Z]/.test(cur)) {
      parts.push(piece.slice(start, i));
      start = i;
    }
  }
  parts.push(piece.slice(start));
  return parts;
}

function add(token, out) {
  if (!STOPWORDS.has(token)) out.push(stem(token));
}

export function tokens(text) {
  const out = [];
  for (const piece of text.replaceAll("[x]", " ").split(/[^A-Za-z0-9]+/)) {
    if (!piece) continue;
    add(piece.toLowerCase(), out);
    const h = humps(piece);
    if (h.length > 1) for (const p of h) add(p.toLowerCase(), out);
  }
  return out;
}

/** index is the parsed web/data/index.json */
export function search(index, query, k = TOP_K) {
  const { chunks, df, meta } = index;
  const { k1, b, avgLen } = meta.bm25;
  const n = chunks.length;
  const idf = (d) => Math.log(1 + (n - d + 0.5) / (d + 0.5));
  const terms = [...new Set(tokens(query))];
  // Own-property lookups only: a query word like "constructor" must not find Object.prototype.constructor.
  const w = new Map(terms.map((t) => [t, idf(Object.hasOwn(df, t) ? df[t] : 0)]));
  const idfTotal = terms.reduce((s, t) => s + w.get(t), 0);
  const hits = [];
  for (const c of chunks) {
    let score = 0;
    let covered = 0;
    for (const t of terms) {
      const tf = Object.hasOwn(c.tf, t) ? c.tf[t] : 0;
      if (!tf) continue;
      covered += w.get(t);
      score += (w.get(t) * tf * (k1 + 1)) / (tf + k1 * (1 - b + (b * c.len) / avgLen));
    }
    if (score > 0) hits.push({ chunk: c, score, coverage: idfTotal === 0 ? 0 : covered / idfTotal });
  }
  hits.sort((x, y) => y.score - x.score || (x.chunk.id < y.chunk.id ? -1 : x.chunk.id > y.chunk.id ? 1 : 0));
  const top = hits.slice(0, k);
  return { hits: top, coverage: top.reduce((m, h) => Math.max(m, h.coverage), 0), terms };
}
