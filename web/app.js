import { search, tokens, TOP_K } from "./search.js";

// ---------- small helpers ----------

const $ = (sel, root = document) => root.querySelector(sel);

function el(tag, attrs = {}, ...kids) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v == null || v === false) continue;
    if (k === "class") node.className = v;
    else if (k === "text") node.textContent = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid == null || kid === false) continue;
    node.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
  }
  return node;
}

const f2 = (v) => v.toFixed(2);
// coverage that rounds up to the gate it misses says so
const coverageText = (v, t) => (v < t && f2(v) === f2(t) ? `just under ${f2(v)}` : f2(v));
const seconds = (ms) => `${(ms / 1000).toFixed(1)} s`;
const norm = (s) => s.toLowerCase().replace(/\s+/g, " ").replace(/[?.!\s]+$/, "").trim();
const KIND = { "ca-element": "CA Baseline", "r4-element": "FHIR R4", "ca-page": "CA page" };
const RESOURCES = [
  "Medication", "MedicationRequest", "MedicationDispense", "MedicationStatement",
  "MedicationAdministration", "Patient", "Practitioner", "PractitionerRole",
];
const reducedMotion = matchMedia("(prefers-reduced-motion: reduce)");

/** Short label for a chunk: the element path (with slice) or the page id. */
function label(chunk) {
  if (chunk.kind === "r4-element") return chunk.id.slice("r4/".length);
  if (chunk.kind === "ca-element") return chunk.id.split("/").slice(2).join("/");
  return chunk.id.slice("ca-page/".length);
}

function badge(kind) {
  return el("span", { class: `badge k-${kind}`, text: KIND[kind] });
}

function bar(value, cls = "") {
  const b = el("span", { class: `bar ${cls}`, role: "img", "aria-label": `coverage ${f2(value)}` });
  b.style.setProperty("--v", value);
  return b;
}

/** Wrap the words of `text` whose tokens are in `terms` with <mark>. */
function highlight(text, terms) {
  const frag = document.createDocumentFragment();
  if (!terms.size) {
    frag.append(text);
    return frag;
  }
  for (const part of text.replaceAll("[x]", "\u0000x\u0001").split(/([A-Za-z0-9]+)/)) {
    if (!part) continue;
    const plain = part.replaceAll("\u0000", "[").replaceAll("\u0001", "]");
    if (/^[A-Za-z0-9]+$/.test(part) && tokens(part).some((t) => terms.has(t))) frag.append(el("mark", { text: plain }));
    else frag.append(plain);
  }
  return frag;
}

// ---------- state ----------

const state = {
  index: null,
  runs: [],
  meta: null,
  evalData: null,
  byId: new Map(),
  runByQuestion: new Map(),
  threshold: 0.5,
  shownRun: null,
  specResource: "MedicationRequest",
  listeners: [],
};

function setThreshold(t) {
  state.threshold = t;
  for (const fn of state.listeners) fn();
}
const onThreshold = (fn) => state.listeners.push(fn);

// ---------- gate rule (same as Java Grader.correctAt) ----------

function outcome(run, t) {
  const gateDeclines = run.coverage < t;
  const covered = run.expected.covered;
  const correct = covered ? !gateDeclines && run.grade.pass : gateDeclines || run.grade.pass;
  if (gateDeclines) return covered ? "blocked" : "declined";
  if (correct) return covered ? "answered" : "declined";
  return run.claude.status === "answered" ? "wrong" : "missed";
}

const OUTCOMES = {
  answered: "Shown, passed the grade",
  declined: "Rightly declined",
  blocked: "Answerable, blocked by the gate",
  missed: "Answerable, Claude declined",
  wrong: "Shown, failed the grade",
};

// ---------- shared meter (coverage against the gate) ----------

function drawMeter(root, coverage, t, fill = 1, showVerdict = true) {
  root.style.setProperty("--fill", coverage * fill);
  root.style.setProperty("--t", t);
  const passes = coverage > 0 && coverage >= t; // the service also declines when nothing matches
  root.classList.toggle("passes", passes);
  root.classList.toggle("fails", !passes);
  const text = $(".meter-text", root);
  if (!showVerdict) {
    text.textContent = `Best coverage ${f2(coverage * fill)}`;
    root.classList.remove("passes", "fails");
    return;
  }
  text.replaceChildren(
    `Best coverage ${coverageText(coverage, t)} against a gate of ${f2(t)}: `,
    el("strong", { text: passes ? "would ask Claude" : "declines, no model call" }),
  );
}

// ---------- headline finding ----------

function renderFinding() {
  const tbd = state.index.chunks.filter(
    (c) =>
      c.kind === "ca-element" &&
      c.text.includes("value set https://fhir.infoway-inforoute.ca/ValueSet/prescriptionmedicinalproduct") &&
      c.text.split("\n").some((l) => l.startsWith("Binding description: TBD. This is a placeholder")),
  );
  const src = tbd.find((c) => c.path === "MedicationRequest.medication[x]") ?? tbd[0];
  const p = $("#finding");
  if (!src) {
    p.textContent = "";
    return;
  }
  p.replaceChildren(
    `${tbd.length} medication elements, ${label(src)} among them, bind to the prescriptionmedicinalproduct value set, described as `,
    el("q", { text: "TBD. This is a placeholder" }),
    ". ",
    el("a", { href: src.url, text: "Source" }),
  );
}

// ---------- replay of recorded runs ----------

const REPLAY = [
  { id: "q04", name: "Drug value set" },
  { id: "q10", name: "Dispense subject" },
  { id: "q13", name: "Postal code" },
  { id: "n03", name: "Not in the specs" },
];

function makeReplay() {
  const root = $("#replay");
  const runs = REPLAY.map((r) => ({ ...r, run: state.runs.find((x) => x.id === r.id) })).filter((r) => r.run);
  if (!runs.length) {
    root.hidden = true;
    return;
  }
  const tabs = $("#replay-tabs");
  const toggle = $("#replay-toggle");
  const qEl = $("#rp-question");
  const hitsEl = $("#rp-hits");
  const meter = $("#rp-meter");
  const ansLabel = $("#rp-answer-label");
  const ansEl = $("#rp-answer");
  const chipsEl = $("#rp-chips");
  const metaEl = $("#rp-meta");

  let cur = 0;
  let t = 0;
  let playing = !reducedMotion.matches;
  let visible = true;
  let parts = null;

  const tabButtons = runs.map((r, i) =>
    el("button", { type: "button", class: "rp-tab", onclick: () => select(i, reducedMotion.matches || !playing) }, r.name),
  );
  tabs.replaceChildren(...tabButtons);

  function timeline(run) {
    const q = run.question.length * 28;
    const rows = run.retrieval.map((_, i) => q + 350 + i * 160);
    const g0 = rows.at(-1) + 350;
    const gDur = 800;
    const verdict = g0 + gDur + 150;
    const gatePasses = run.coverage >= state.threshold;
    const text = gatePasses ? run.claude.answer : "";
    const a0 = verdict + 600;
    const perChar = text ? Math.min(14, 4200 / text.length) : 0;
    const a1 = a0 + text.length * perChar;
    const cites = gatePasses ? run.claude.citations : [];
    const chips = cites.map((_, i) => a1 + 300 + i * 420);
    const flip = 500;
    const end = (chips.length ? chips.at(-1) + flip : gatePasses ? a1 : verdict + 600) + 4200;
    return { q, rows, g0, gDur, verdict, gatePasses, a0, a1, perChar, chips, flip, end };
  }

  function build(i) {
    const { run } = runs[i];
    tabButtons.forEach((b, j) => b.setAttribute("aria-current", j === i ? "true" : "false"));
    const tb = tabButtons[i];
    tabs.scrollLeft = tb.offsetLeft - tabs.offsetLeft - (tabs.clientWidth - tb.offsetWidth) / 2;
    const typed = el("span");
    const rest = el("span", { class: "ghost", "aria-hidden": "true" });
    qEl.replaceChildren(typed, rest);
    const rows = run.retrieval.map((h) => {
      const c = state.byId.get(h.id);
      const li = el(
        "li",
        { class: "rp-hit" },
        badge(c.kind),
        el("span", { class: "rp-path", title: c.title, text: label(c) }),
        bar(h.coverage),
        el("span", { class: "num", text: f2(h.coverage) }),
      );
      return li;
    });
    hitsEl.replaceChildren(...rows);
    const aTyped = el("span");
    const aRest = el("span", { class: "ghost", "aria-hidden": "true" });
    const aside = el("span", { class: "rp-aside" });
    ansEl.replaceChildren(aTyped, aRest);
    const chips = run.claude.citations.map((c) => {
      const chunk = state.byId.get(c.sourceId);
      return el(
        "li",
        { class: "chip" },
        el("span", { class: "chip-quote", text: `"${c.quote}"` }),
        el("span", { class: "chip-src", text: chunk ? `${KIND[chunk.kind]} ${label(chunk)}` : c.sourceId }),
        el("span", { class: "chip-state" }),
      );
    });
    chipsEl.replaceChildren(...chips);
    parts = { run, typed, rest, rows, aTyped, aRest, aside, chips };
  }

  function draw() {
    const { run, typed, rest, rows, aTyped, aRest, chips } = parts;
    const tl = timeline(run);
    const n = Math.min(run.question.length, Math.floor(t / 28));
    typed.textContent = run.question.slice(0, n);
    rest.textContent = run.question.slice(n);
    qEl.classList.toggle("typing", n < run.question.length);
    rows.forEach((r, i) => r.classList.toggle("on", t >= tl.rows[i]));
    const fill = Math.max(0, Math.min(1, (t - tl.g0) / tl.gDur));
    meter.classList.toggle("on", t >= tl.g0);
    const eased = 1 - Math.pow(1 - fill, 4);
    drawMeter(meter, run.coverage, state.threshold, eased, t >= tl.verdict);

    const answerOn = t >= tl.verdict;
    ansEl.parentElement.classList.toggle("on", answerOn);
    if (tl.gatePasses) {
      const declined = run.claude.status !== "answered";
      ansLabel.textContent = declined ? `Claude declined` : `Claude's answer`;
      const k = tl.perChar ? Math.max(0, Math.min(run.claude.answer.length, Math.floor((t - tl.a0) / tl.perChar))) : 0;
      aTyped.textContent = run.claude.answer.slice(0, k);
      aRest.textContent = run.claude.answer.slice(k);
      ansEl.classList.toggle("typing", t >= tl.a0 && k < run.claude.answer.length);
      chipsEl.hidden = false;
      chips.forEach((c, i) => {
        const cite = run.claude.citations[i];
        const shown = t >= tl.chips[i];
        const checked = t >= tl.chips[i] + tl.flip;
        c.classList.toggle("on", shown);
        c.classList.toggle("ok", checked && cite.verified);
        c.classList.toggle("bad", checked && !cite.verified);
        $(".chip-state", c).textContent = checked ? (cite.verified ? "quote found" : "not found") : "checking";
      });
    } else {
      ansLabel.textContent = "No model call";
      aTyped.textContent = "None of the passages covers enough of this question, so the service declines here. ";
      const said = run.claude.status === "answered" ? "Claude answered: " : "Claude declined too: ";
      aRest.textContent = "";
      ansEl.classList.remove("typing");
      ansEl.append(parts.aside);
      parts.aside.textContent = `With the gate off, ${said}"${run.claude.answer}"`;
      chipsEl.hidden = true;
    }
    if (tl.gatePasses && parts.aside.isConnected) parts.aside.remove();
    metaEl.textContent = tl.gatePasses
      ? `Recorded from the Java service with ${state.meta.model}, ${seconds(run.claude.latencyMs)} model call`
      : `Recorded with the gate off, so Claude's reply exists, but at this gate nothing is sent`;
    tabButtons[cur].style.setProperty("--p", Math.min(1, t / tl.end));
    return tl;
  }

  function select(i, finished) {
    cur = i;
    build(i);
    t = finished ? timeline(runs[i].run).end : 0;
    draw();
  }

  function setPlaying(p) {
    playing = p;
    toggle.textContent = p ? "Pause" : "Play";
    toggle.setAttribute("aria-pressed", String(!p));
    toggle.setAttribute("aria-label", p ? "Pause the replay" : "Play the replay");
    if (p) {
      const tl = timeline(runs[cur].run);
      if (t >= tl.end) select(cur, false);
    }
  }

  toggle.addEventListener("click", () => setPlaying(!playing));
  $("#rp-open").addEventListener("click", (e) => {
    e.preventDefault();
    loadQuestion(runs[cur].run.question, true);
  });

  // Hold the panel at its tallest run so nothing below it jumps between runs.
  function reserveHeight() {
    root.style.minHeight = "";
    const keep = [cur, t];
    let max = 0;
    for (let i = 0; i < runs.length; i++) {
      build(i);
      t = timeline(runs[i].run).end;
      draw();
      max = Math.max(max, root.offsetHeight);
    }
    root.style.minHeight = `${max}px`;
    [cur, t] = keep;
    build(cur);
    draw();
  }

  new IntersectionObserver((entries) => {
    visible = entries[0].isIntersecting;
  }).observe(root);

  let last = performance.now();
  function frame(now) {
    const dt = Math.min(100, now - last);
    last = now;
    if (playing && visible) {
      t += dt;
      const tl = draw();
      if (t >= tl.end) select((cur + 1) % runs.length, false);
    }
    requestAnimationFrame(frame);
  }

  select(0, !playing);
  reserveHeight();
  setPlaying(playing);
  let rz;
  addEventListener("resize", () => {
    clearTimeout(rz);
    rz = setTimeout(reserveHeight, 150);
  });
  onThreshold(() => draw());
  reducedMotion.addEventListener("change", () => {
    if (reducedMotion.matches) {
      setPlaying(false);
      select(cur, true);
    }
  });
  requestAnimationFrame(frame);
}

// ---------- ask your own ----------

function snippet(chunk, terms) {
  const lines = chunk.text.split("\n").filter((l) => l.trim());
  const scored = lines.map((l, i) => ({ l, i, s: tokens(l).filter((t) => terms.has(t)).length }));
  const best = scored.filter((x) => x.s > 0).sort((a, b) => b.s - a.s || a.i - b.i).slice(0, 2).sort((a, b) => a.i - b.i);
  const pick = best.length ? best : scored.slice(0, 1);
  return pick.map(({ l }) => {
    let text = l;
    if (text.length > 240) {
      const words = text.split(/(\s+)/);
      let start = words.findIndex((w) => tokens(w).some((t) => terms.has(t)));
      start = Math.max(0, start - 8);
      text = (start > 0 ? "..." : "") + words.slice(start).join("").slice(0, 240).trimEnd().replace(/\.+$/, "") + "...";
    }
    return el("span", { class: "snip-line" }, highlight(text, terms));
  });
}

function renderHits(result) {
  const list = $("#hits");
  $("#hits-empty").hidden = result.hits.length > 0;
  if (!result.hits.length) $("#hits-empty").textContent = "No passage shares a word with that question, so the gate declines.";
  list.replaceChildren(
    ...result.hits.map((h, i) => {
      const c = h.chunk;
      const matched = new Set(result.terms.filter((t) => Object.hasOwn(c.tf, t)));
      return el(
        "li",
        { class: "hit" },
        el(
          "div",
          { class: "hit-head" },
          el("span", { class: "rank", text: String(i + 1) }),
          badge(c.kind),
          el("span", { class: "hit-path", text: label(c), title: c.title }),
          el("a", { class: "src", href: c.url, text: "Source" }),
        ),
        el(
          "div",
          { class: "hit-cov" },
          bar(h.coverage),
          el("span", { class: "num", text: `coverage ${f2(h.coverage)}` }),
          el("span", { class: "num muted", text: `BM25 ${h.score.toFixed(1)}` }),
        ),
        el("p", { class: "snip" }, snippet(c, matched)),
        el("details", { class: "full" }, el("summary", { text: "Whole passage" }), el("p", { class: "full-text" }, highlight(c.text, matched))),
      );
    }),
  );
}

function renderTerms(result) {
  const best = result.hits.find((h) => h.coverage === result.coverage);
  const have = new Set(best ? result.terms.filter((t) => Object.hasOwn(best.chunk.tf, t)) : []);
  return el(
    "p",
    { class: "terms" },
    "Words that count: ",
    ...result.terms.map((t) => el("span", { class: have.has(t) ? "term in" : "term out", text: t, title: have.has(t) ? "in the best passage" : "not in the best passage" })),
  );
}

function renderAnswer(run, q) {
  const box = $("#answer");
  if (!q.trim()) {
    box.replaceChildren();
    return;
  }
  if (!run) {
    box.replaceChildren(
      el(
        "p",
        { class: "note side" },
        "Claude's answer isn't generated on this page because a live model call needs a paid API key. The retrieval and gate here are the real Java logic ported to JavaScript and checked against it on all ",
        String(state.runs.length),
        " recorded questions. The full path runs from the Java service with a key: ",
        el("code", { text: "ANTHROPIC_API_KEY=... java -jar target/spec-desk-0.1.0.jar" }),
      ),
    );
    return;
  }
  const c = run.claude;
  const gateBlocks = lastResult.coverage < state.threshold; // the typed wording, as the meter shows
  const statusText = { answered: "answered", "declined-by-model": "Claude declined", unsupported: "no checked quote" }[c.status] ?? c.status;
  box.replaceChildren(
    el(
      "article",
      { class: "recorded" },
      el(
        "header",
        { class: "rec-head" },
        el("span", { class: "rec-title", text: "Recorded answer" }),
        el("span", { class: `pill s-${c.status}`, text: statusText }),
        el("span", { class: "muted small", text: `${state.meta.model}, ${seconds(c.latencyMs)}` }),
      ),
      gateBlocks
        ? el("p", { class: "note", text: `At a gate of ${f2(state.threshold)} the service declines this one before calling Claude. This answer was recorded with the gate off.` })
        : null,
      el("p", { class: "rec-answer", text: c.answer }),
      c.citations.length
        ? el(
            "ul",
            { class: "cites" },
            c.citations.map((ct) => {
              const chunk = state.byId.get(ct.sourceId);
              return el(
                "li",
                { class: `cite ${ct.verified ? "ok" : "bad"}` },
                el("q", { text: ct.quote }),
                el(
                  "span",
                  { class: "cite-meta" },
                  chunk ? el("a", { href: chunk.url, text: label(chunk) }) : ct.sourceId,
                  el("span", { class: "cite-state", text: ct.verified ? "quote found" : `unverified: ${ct.reason}` }),
                ),
              );
            }),
          )
        : null,
      el(
        "div",
        { class: "grade" },
        el("p", { class: "grade-head" }, "Graded against the answer key: ", el("strong", { class: run.grade.pass ? "yes" : "no", text: run.grade.pass ? "pass" : "fail" })),
        el(
          "ul",
          { class: "checks" },
          run.grade.checks.map((k) =>
            el("li", { class: k.pass ? "yes" : "no" }, el("span", { class: "mark", "aria-label": k.pass ? "passed" : "failed", text: k.pass ? "✓" : "✗" }), el("span", { text: k.name }), el("span", { class: "muted", text: k.detail })),
          ),
        ),
      ),
    ),
  );
}

let lastResult = null;

function runQuery(q) {
  const meter = $("#ask-meter");
  const run = state.runByQuestion.get(norm(q)) ?? null;
  document.querySelectorAll("#picks button").forEach((b) => b.setAttribute("aria-current", String(run?.id === b.dataset.id)));
  setShownRun(run);
  if (!q.trim()) {
    lastResult = null;
    meter.hidden = true;
    $("#hits").replaceChildren();
    $("#hits-empty").hidden = false;
    $("#hits-empty").textContent = "Type a question to see which passages it pulls in.";
    $(".terms", meter.parentElement)?.remove();
    renderAnswer(null, q);
    return;
  }
  const result = search(state.index, q);
  lastResult = result;
  meter.hidden = false;
  drawMeter(meter, result.coverage, state.threshold);
  $(".terms", meter.parentElement)?.remove();
  meter.after(renderTerms(result));
  renderHits(result);
  renderAnswer(run, q);
}

function loadQuestion(q, scroll) {
  const input = $("#q");
  input.value = q;
  runQuery(q);
  if (scroll) $("#ask").scrollIntoView({ behavior: reducedMotion.matches ? "auto" : "smooth", block: "start" });
}

function makeAsk() {
  const input = $("#q");
  let timer;
  input.addEventListener("input", () => {
    clearTimeout(timer);
    timer = setTimeout(() => runQuery(input.value), 140);
  });
  const covered = state.runs.filter((r) => r.expected.covered).length;
  $("#picks-count").replaceChildren(
    `${state.runs.length}: `,
    el("span", { class: "pick-dot cov", "aria-hidden": "true" }),
    ` ${covered} the specs cover, `,
    el("span", { class: "pick-dot not", "aria-hidden": "true" }),
    ` ${state.runs.length - covered} they don't`,
  );
  $("#picks").replaceChildren(
    ...state.runs.map((r) =>
      el(
        "li",
        {},
        el(
          "button",
          { type: "button", class: "pick", "data-id": r.id, onclick: () => loadQuestion(r.question, false) },
          el("span", { class: `pick-dot ${r.expected.covered ? "cov" : "not"}`, "aria-hidden": "true" }),
          r.question,
        ),
      ),
    ),
  );
  onThreshold(() => {
    if (lastResult) drawMeter($("#ask-meter"), lastResult.coverage, state.threshold);
    if (state.shownRun) renderAnswer(state.shownRun, $("#q").value);
  });
  if (input.value.trim()) runQuery(input.value); // typed while the data was loading
}

// ---------- gate across all recorded questions ----------

function makeGate() {
  const range = $("#threshold");
  const out = $("#threshold-out");
  const plot = $("#plot");
  const tip = $("#tip");
  const PAD = 10; // half the slider thumb, so dots and thumb share one axis
  const DOT = 16;

  range.value = state.threshold;
  range.addEventListener("input", () => setThreshold(Number(range.value)));

  const dots = new Map();
  for (const r of state.runs) {
    const lane = $(`.lane[data-lane="${r.expected.covered ? "covered" : "not"}"] .lane-dots`, plot);
    const b = el("button", {
      type: "button",
      class: "dot",
      onclick: () => loadQuestion(r.question, true),
      onpointerenter: () => showTip(r, b),
      onpointerleave: hideTip,
      onfocus: () => showTip(r, b),
      onblur: hideTip,
    });
    lane.append(b);
    dots.set(r.id, b);
  }

  function showTip(r, b) {
    tip.hidden = false;
    tip.replaceChildren(
      el("strong", { text: OUTCOMES[outcome(r, state.threshold)] }),
      el("span", { class: "muted", text: ` coverage ${coverageText(r.coverage, state.threshold)}` }),
      el("span", { class: "tip-q", text: r.question }),
    );
    const pr = plot.getBoundingClientRect();
    const br = b.getBoundingClientRect();
    const w = tip.offsetWidth;
    const x = Math.max(0, Math.min(pr.width - w, br.left - pr.left + br.width / 2 - w / 2));
    tip.style.left = `${x}px`;
    tip.style.top = `${br.top - pr.top - tip.offsetHeight - 8}px`;
  }
  function hideTip() {
    tip.hidden = true;
  }

  function layout() {
    for (const laneEl of plot.querySelectorAll(".lane-dots")) {
      const w = laneEl.clientWidth;
      const items = [...laneEl.children].map((b) => {
        const r = state.runs.find((x) => dots.get(x.id) === b);
        return { b, x: PAD + r.coverage * (w - 2 * PAD) };
      });
      items.sort((a, b) => a.x - b.x);
      const levels = [];
      for (const it of items) {
        let lv = levels.findIndex((lastX) => it.x - lastX >= DOT + 1);
        if (lv === -1) lv = levels.length;
        levels[lv] = it.x;
        it.b.style.left = `${it.x - DOT / 2}px`;
        it.b.style.bottom = `${4 + lv * (DOT + 1)}px`;
      }
      laneEl.style.height = `${8 + Math.max(1, levels.length) * (DOT + 1)}px`;
    }
  }

  const stats = $("#gate-stats");
  const legend = $("#legend");
  legend.replaceChildren(
    ...Object.entries(OUTCOMES).map(([k, v]) => el("li", { "data-o": k }, el("span", { class: `dot static o-${k}`, "aria-hidden": "true" }), v)),
  );

  function update() {
    const t = state.threshold;
    out.textContent = f2(t);
    plot.style.setProperty("--t", t);
    const counts = { answered: 0, declined: 0, blocked: 0, wrong: 0, missed: 0 };
    let skipped = 0;
    for (const r of state.runs) {
      const o = outcome(r, t);
      counts[o]++;
      if (r.coverage < t) skipped++;
      const b = dots.get(r.id);
      b.className = `dot o-${o}`;
      b.setAttribute("aria-label", `${r.question} Coverage ${coverageText(r.coverage, t)}. ${OUTCOMES[o]}. Load it in Ask your own.`);
    }
    for (const li of legend.children) li.lastChild.textContent = `${OUTCOMES[li.dataset.o]} (${counts[li.dataset.o]})`;
    const n = state.runs.length;
    stats.replaceChildren(
      ...[
        ["Passed the grade", `${counts.answered + counts.declined} of ${n}`, "o-answered"],
        ["Answerable questions the gate blocks", counts.blocked, "o-blocked"],
        ["Shown but failed the grade", counts.wrong, "o-wrong"],
        ["Model calls skipped", `${skipped} of ${n}`, ""],
      ].map(([k, v, cls]) => el("div", { class: `stat ${cls}` }, el("dt", { text: k }), el("dd", { text: String(v) }))),
    );
  }

  layout();
  update();
  onThreshold(update);
  // With the gate fully open every recorded answer is shown, so this is the most wrong answers any setting can show.
  const wrongAtZero = state.runs.filter((r) => outcome(r, 0) === "wrong").length;
  const declinedUncovered = state.runs.filter((r) => !r.expected.covered && r.claude.status !== "answered").length;
  const uncovered = state.runs.filter((r) => !r.expected.covered).length;
  $("#gate-note").textContent =
    wrongAtZero === 0
      ? `Claude declined ${declinedUncovered} of the ${uncovered} uncovered questions on its own and showed no answer that failed the grade, so on this set raising the gate only saves model calls and can only block answers.`
      : `With the gate fully open, ${wrongAtZero} answers that failed the grade would be shown.`;
  new ResizeObserver(layout).observe(plot);
}

// ---------- side-by-side spec view ----------

function specRows(resource) {
  const chunks = state.index.chunks;
  const rows = chunks.filter((c) => c.kind === "r4-element" && c.resource === resource).map((c) => ({ r4: c, ca: [] }));
  const byPath = new Map(rows.map((r) => [r.r4.path, r]));
  for (const c of chunks) {
    if (c.kind !== "ca-element" || c.resource !== resource) continue;
    let p = c.path;
    while (p && !byPath.has(p)) p = p.includes(".") ? p.slice(0, p.lastIndexOf(".")) : null;
    (byPath.get(p ?? resource) ?? rows[0])?.ca.push(c);
  }
  return rows;
}

function fieldLines(text, skipFirst) {
  const lines = text.split("\n").filter((l) => l.trim());
  return (skipFirst ? lines.slice(1) : lines).map((l) => {
    const m = l.match(/^([A-Z][A-Za-z ]{1,40}?|Constraint [^:]+): (.*)$/);
    return m ? { k: m[1], v: m[2] } : { k: "", v: l };
  });
}

function caChange(c, cited) {
  const lines = fieldLines(c.text, true);
  return el(
    "div",
    { class: `ca-change${cited.has(c.id) ? " cited" : ""}` },
    el("div", { class: "ca-head" }, el("code", { text: label(c) }), el("a", { class: "src", href: c.url, text: "Source" })),
    el(
      "dl",
      { class: "kv" },
      lines.map(({ k, v }) => {
        const tbd = v.includes("TBD. This is a placeholder");
        const long = v.length > 180;
        const dd = el("dd", { class: `${long ? "clamp" : ""}${tbd ? " tbd" : ""}`, text: v });
        if (long) {
          dd.tabIndex = 0;
          dd.setAttribute("role", "button");
          dd.setAttribute("aria-expanded", "false");
          const flip = () => dd.setAttribute("aria-expanded", String(dd.classList.toggle("open")));
          dd.addEventListener("click", flip);
          dd.addEventListener("keydown", (e) => (e.key === "Enter" || e.key === " ") && (e.preventDefault(), flip()));
        }
        return [el("dt", { text: k }), dd];
      }),
    ),
  );
}

function renderSpec(scrollToCited) {
  const res = state.specResource;
  const onlyChanged = $("#spec-changed").checked;
  const cited = new Set(state.shownRun?.claude.citations.map((c) => c.sourceId) ?? []);
  document.querySelectorAll("#spec-res button").forEach((b) => b.setAttribute("aria-pressed", String(b.dataset.res === res)));
  const rows = specRows(res).filter((r) => !onlyChanged || r.ca.length);
  const table = $("#spec-table");
  const pick = (lines, key) => lines.find((l) => l.k === key)?.v;
  const body = rows.map(({ r4, ca }) => {
    const lines = fieldLines(r4.text, true);
    const isCited = cited.has(r4.id) || ca.some((c) => cited.has(c.id));
    const card = pick(lines, "Cardinality");
    const type = pick(lines, "Type");
    return el(
      "div",
      { class: `row${isCited ? " cited" : ""}${ca.length ? " changed" : ""}`, "data-id": r4.id },
      el(
        "div",
        { class: "cell r4" },
        el("div", { class: "r4-head" }, el("code", { class: "path", text: r4.path }), card ? el("span", { class: "card", text: card }) : null),
        type ? el("p", { class: "type", text: type }) : null,
        el("p", { class: "short", text: pick(lines, "Short") ?? "" }),
        el("a", { class: "src", href: r4.url, text: "R4 definition" }),
      ),
      el(
        "div",
        { class: "cell ca" },
        el("span", { class: "cell-tag", text: "CA Baseline" }),
        ca.length ? ca.map((c) => caChange(c, cited)) : el("p", { class: "same", text: "No change" }),
      ),
    );
  });
  const changed = rows.filter((r) => r.ca.length).length;
  table.replaceChildren(
    el("div", { class: "row head", "aria-hidden": "true" }, el("div", { class: "cell", text: `FHIR R4 ${state.index.meta.fhirVersion}` }), el("div", { class: "cell", text: `CA Baseline ${state.index.meta.caBaselineVersion}` })),
    ...body,
  );
  $("#spec-changed").parentElement.lastChild.textContent = ` Only rows CA Baseline changes (${changed})`;
  if (scrollToCited) {
    const first = $(".row.cited", table);
    table.scrollTop = first ? first.offsetTop - table.firstChild.offsetHeight - 8 : 0;
  } else {
    table.scrollTop = 0;
  }
}

function setShownRun(run) {
  const prev = state.shownRun;
  state.shownRun = run;
  if (run && run !== prev) {
    const cited = run.claude.citations.map((c) => state.byId.get(c.sourceId)).filter((c) => c && c.kind !== "ca-page");
    if (cited.length && RESOURCES.includes(cited[0].resource)) state.specResource = cited[0].resource;
    renderSpec(true);
  } else if (run !== prev) {
    renderSpec(false);
  }
}

function makeSpec() {
  $("#spec-res").replaceChildren(
    ...RESOURCES.map((r) =>
      el("button", { type: "button", "data-res": r, onclick: () => { state.specResource = r; renderSpec(true); } }, r),
    ),
  );
  $("#spec-changed").addEventListener("change", () => renderSpec(true));
  renderSpec(false);
}

// ---------- numbers and meta ----------

function parity(java) {
  let same = 0;
  for (const q of java) {
    const js = search(state.index, q.question);
    const ok =
      js.hits.length === q.hits.length &&
      js.hits.every((h, i) => h.chunk.id === q.hits[i].id && Math.abs(h.score - q.hits[i].score) < 1e-9) &&
      Math.abs(js.coverage - q.coverage) < 1e-9;
    if (ok) same++;
  }
  return { same, total: java.length };
}

function renderMeta(java) {
  const m = state.index.meta;
  const recorded = new Date(state.meta.recordedAt).toLocaleDateString("en-CA", { dateStyle: "medium", timeZone: "UTC" });
  const values = { ca: m.caBaselineVersion, r4: m.fhirVersion, model: state.meta.model, recorded };
  document.querySelectorAll("[data-meta]").forEach((n) => (n.textContent = values[n.dataset.meta] ?? ""));
  const nums = { chunks: state.index.chunks.length, topk: TOP_K };
  document.querySelectorAll("[data-n]").forEach((n) => (n.textContent = nums[n.dataset.n]));
  const commit = $("#ca-commit");
  commit.textContent = m.caBaselineCommit.slice(0, 7);
  commit.href = `https://github.com/HL7-Canada/ca-baseline/tree/${m.caBaselineCommit}`;

  const p = parity(java);
  const e = state.evalData;
  $("#parity-note").textContent = `Checked again in your browser just now: ${p.same} of ${p.total} recorded questions rank the same passages, with the same scores, as the Java service.`;
  $("#facts").replaceChildren(
    ...[
      ["Questions in the answer key", `${e.questions}`, `${e.coveredQuestions} the specs cover, ${e.notCoveredQuestions} they don't`],
      ["Claude passes, gate off", `${e.claudePassWithGateOff} of ${e.questions}`, "quotes the expected passage word for word and names the key terms. A separate Codex review read every answer against its passages and found nothing false."],
      ["Median model call", seconds(e.medianLatencyMs), `${state.meta.model}, through Spring AI`],
      ["Search parity with Java", `${p.same} of ${p.total}`, "same top passages and scores, computed on load"],
    ].map(([k, v, s]) => el("div", { class: "fact" }, el("dt", { text: k }), el("dd", {}, el("span", { class: "fact-v", text: v }), el("span", { class: "note", text: s })))),
  );
}

// Threshold tuning, the held-out set and the embeddings experiment, all read from the recorded files.
async function renderTuning() {
  const [held, emb] = await Promise.all([load("heldout-eval.json"), load("embeddings.json")]);
  const m = state.meta;
  const t = m.threshold;
  const blockedBefore = state.runs.filter((r) => r.expected.covered && r.coverage < m.thresholdBeforeTuning).length;
  const heldAtT = held.sweep.find((s) => Math.abs(s.threshold - t) < 1e-9);
  const test = emb.summary.questions;
  $("#tuning-note").textContent =
    `The gate threshold was ${m.thresholdBeforeTuning} before the first run. ${blockedBefore} answerable questions fell under it, ` +
    `so it moved to ${t} after that one look (${m.tuningRounds} tuning round), which makes the gate numbers on this page optimistic. ` +
    `A held-out set of ${held.questions} questions, written after the change and run once: Claude passed ${held.claudePassWithGateOff} ` +
    `with the gate off and ${heldAtT.correct} with the gate at ${t}. The miss is a reworded question the word match can't see. ` +
    `Embeddings didn't fix it: a local MiniLM model through Spring AI, fused with BM25, put the expected passage in the top ${TOP_K} ` +
    `for ${test.expectedInTop6Hybrid} of ${test.covered} test questions against ${test.expectedInTop6Lexical} for BM25 alone. Details in the README.`;
}

// ---------- boot ----------

async function load(name) {
  const res = await fetch(`data/${name}`);
  if (!res.ok) throw new Error(`${name}: HTTP ${res.status}`);
  return res.json();
}

async function boot() {
  try {
    const [index, runsFile, evalData, java] = await Promise.all([load("index.json"), load("runs.json"), load("eval.json"), load("search-java.json")]);
    state.index = index;
    state.runs = runsFile.runs;
    state.meta = runsFile.meta;
    state.evalData = evalData;
    state.threshold = runsFile.meta.threshold;
    for (const c of index.chunks) state.byId.set(c.id, c);
    for (const r of state.runs) state.runByQuestion.set(norm(r.question), r);

    renderFinding();
    renderMeta(java);
    renderTuning().catch((err) => console.error(err));
    makeSpec();
    makeAsk();
    makeGate();
    makeReplay();
  } catch (err) {
    console.error(err);
    $("#finding").textContent = "The data files didn't load. Reload the page to try again.";
  }

  document.querySelectorAll("[data-focus]").forEach((a) =>
    a.addEventListener("click", () => setTimeout(() => document.getElementById(a.dataset.focus)?.focus({ preventScroll: true }), 400)),
  );
}

boot();
