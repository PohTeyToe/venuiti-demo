# Data files the page reads

The Java service writes these. The page in `web/` only reads them. Field names are fixed.

## `web/data/index.json`

The search index, exported by `java -jar app.jar --export`.

```json
{
  "meta": { "caBaselineCommit": "c3c630d...", "caBaselineVersion": "1.0.2", "fhirVersion": "4.0.1",
            "chunks": 812, "builtAt": "2026-12-14T06:00:00Z",
            "bm25": { "k1": 1.2, "b": 0.75, "avgLen": 41.3 } },
  "chunks": [
    { "id": "ca/medicationrequest/MedicationRequest.subject",
      "kind": "ca-element" | "r4-element" | "ca-page",
      "resource": "MedicationRequest",
      "path": "MedicationRequest.subject",      // null for pages
      "title": "CA Baseline MedicationRequest: MedicationRequest.subject",
      "url": "https://github.com/HL7-Canada/ca-baseline/blob/<sha>/input/resources/...",
      "text": "plain text shown to the model and on the page",
      "len": 37,                                 // document length in tokens
      "tf": { "subject": 3, "patient": 2 } }     // term counts after tokenizing title twice + text
  ],
  "df": { "subject": 14, "patient": 88 }         // documents containing each term
}
```

## Tokenizer (Java `Tokenizer.java` and `web/search.js` must match exactly)

1. Remove the literal `[x]`.
2. Split on every character that is not an ASCII letter or digit.
3. For each piece: emit it lowercased. If it has camelCase humps (a lowercase letter or digit followed by an uppercase letter), also emit each hump lowercased (`dispenseRequest` gives `dispenserequest`, `dispense`, `request`).
4. Drop stopwords (list in `Tokenizer.java`, copied into `search.js`).
5. Plural strip on each emitted token longer than 3 characters: ending `ies` becomes `y`; else ending `s` but not `ss`, `us` or `is` drops the `s`.

## Scoring

- BM25, `idf = ln(1 + (N - df + 0.5) / (df + 0.5))`, `score = sum idf * tf*(k1+1) / (tf + k1*(1 - b + b*len/avgLen))` over the query's unique terms.
- Coverage of a chunk: sum of idf of the query's unique terms that the chunk contains, divided by the sum of idf of all the query's unique terms that exist in `df`. Terms not in the index count in the denominator with idf `ln(1 + (N + 0.5) / 0.5)`.
- Gate: take the top 6 chunks by BM25 (ties broken by `id` ascending). `coverage` = the highest coverage among them. Claude is called only when `coverage >= threshold`.

## `web/data/runs.json`

One entry per test question, recorded from the real Spring Boot service calling Claude.

```json
{
  "meta": { "model": "claude-sonnet-5-5", "recordedAt": "...", "threshold": 0.5, "tuningRounds": 0,
            "note": "the gate was off while recording so every question has Claude's answer" },
  "runs": [
    { "id": "q01", "question": "...",
      "expected": { "covered": true, "sources": ["ca/medicationrequest/MedicationRequest.subject"], "facts": ["profile-patient"] },
      "retrieval": [ { "id": "...", "score": 7.12, "coverage": 0.83 } ],
      "coverage": 0.83,
      "claude": { "covered": true, "answer": "...",
                  "citations": [ { "sourceId": "...", "quote": "...", "verified": true } ],
                  "latencyMs": 4210 },
      "grade": { "pass": true, "checks": [ { "name": "cites an expected source", "pass": true, "detail": "..." } ] } }
  ]
}
```

## `web/data/eval.json`

Totals the page shows, computed by the Java grader, never typed by hand.
