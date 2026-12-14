// Checks that web/search.js ranks every test question, plus a few odd-input probes, exactly like the Java service.
// Run: node scripts/parity.mjs   (after the Java --export step has written web/data)
import { readFileSync } from "node:fs";
import { search } from "../web/search.js";

const index = JSON.parse(readFileSync(new URL("../web/data/index.json", import.meta.url), "utf8"));
const java = [
  ...JSON.parse(readFileSync(new URL("../web/data/search-java.json", import.meta.url), "utf8")),
  ...JSON.parse(readFileSync(new URL("../web/data/search-java-probes.json", import.meta.url), "utf8")),
];
let bad = 0;
for (const q of java) {
  const js = search(index, q.question);
  const same =
    js.hits.length === q.hits.length &&
    js.hits.every((h, i) => h.chunk.id === q.hits[i].id && Math.abs(h.score - q.hits[i].score) < 1e-9) &&
    Math.abs(js.coverage - q.coverage) < 1e-9;
  if (!same) {
    bad++;
    console.log(`MISMATCH ${q.id}: java ${q.hits.map((h) => h.id).join(",")} js ${js.hits.map((h) => h.chunk.id).join(",")}`);
  }
}
console.log(`${java.length - bad} of ${java.length} queries (test questions and odd-input probes) rank the same in Java and JavaScript`);
process.exit(bad ? 1 : 0);
