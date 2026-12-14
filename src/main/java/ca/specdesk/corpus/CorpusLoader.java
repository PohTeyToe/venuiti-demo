package ca.specdesk.corpus;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns the pinned spec files under {@code src/main/resources/corpus} into chunks.
 *
 * <ul>
 *   <li>CA Baseline profiles: one chunk per element in the profile's differential, so a chunk holds only what
 *       the Canadian profile changes.</li>
 *   <li>FHIR R4 core: one chunk per element in the resource's snapshot.</li>
 *   <li>CA Baseline pages: markdown split at headings, then into paragraphs of up to about 900 characters.</li>
 * </ul>
 *
 * Element chunks are rendered from the StructureDefinition fields that are present. Nothing is added that the
 * JSON doesn't hold.
 */
public final class CorpusLoader {

    public static final String CA_COMMIT = "c3c630dc1c94e5c0d002cd123d2e4afabb101ae6";
    public static final String CA_VERSION = "1.0.2";
    public static final String FHIR_VERSION = "4.0.1";

    public static final List<String> RESOURCES = List.of("medication", "medicationrequest", "medicationdispense",
            "medicationstatement", "medicationadministration", "patient", "practitioner", "practitionerrole");

    private static final List<String> PAGES = List.of("index", "general-guidance", "security", "about");
    private static final String CA_BLOB = "https://github.com/HL7-Canada/ca-baseline/blob/" + CA_COMMIT + "/input/";
    private static final Pattern LIQUID = Pattern.compile("\\{%.*?%}");
    private static final Pattern HTML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern MD_LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)]+)\\)");
    private static final Pattern LINK_DEFINITION = Pattern.compile("(?m)^\\[[^\\]]+]:.*$");
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final int PARAGRAPH_LIMIT = 900;

    private final JsonMapper json = JsonMapper.builder().build();

    public List<Chunk> load() {
        List<Chunk> chunks = new ArrayList<>();
        for (String r : RESOURCES) {
            chunks.addAll(caProfile(r));
            chunks.addAll(r4Resource(r));
            for (String part : List.of("intro", "notes")) {
                String file = "profile-" + r + "-" + part;
                String md = readOptional("corpus/ca-baseline/pages/" + file + ".md");
                if (md != null) {
                    chunks.addAll(page(file, md, CA_BLOB + "pagecontent/StructureDefinition-" + file + ".md", r));
                }
            }
        }
        for (String p : PAGES) {
            chunks.addAll(page(p, read("corpus/ca-baseline/pages/" + p + ".md"), CA_BLOB + "pagecontent/" + p + ".md", null));
        }
        // Some upstream files already hold U+FFFD where a registered sign used to be. Drop it so quotes stay checkable.
        return chunks.stream().map(c -> new Chunk(c.id(), c.kind(), c.resource(), c.path(),
                c.title().replace("\uFFFD", ""), c.url(), c.text().replace("\uFFFD", ""))).toList();
    }

    private List<Chunk> caProfile(String r) {
        String raw = read("corpus/ca-baseline/profiles/profile-" + r + ".json");
        JsonNode sd = json.readTree(raw);
        List<String> lines = raw.lines().toList();
        String type = sd.path("type").asString();
        String profile = "profile-" + r;
        String url = CA_BLOB + "resources/structuredefinition-profile-" + r + ".json";
        List<Chunk> out = new ArrayList<>();
        for (JsonNode e : sd.path("differential").path("element")) {
            String id = e.path("id").asString();
            StringBuilder t = new StringBuilder();
            t.append("CA Baseline ").append(profile).append(" (version ").append(CA_VERSION)
                    .append(") constrains ").append(id).append(".\n");
            if (id.equals(type)) {
                t.append("Profile description: ").append(sd.path("description").asString()).append('\n');
            }
            describeElement(e, t);
            out.add(new Chunk("ca/" + r + "/" + id, "ca-element", type, e.path("path").asString(),
                    "CA Baseline " + type + ": " + id, url + lineAnchor(lines, id), t.toString().strip()));
        }
        return out;
    }

    private List<Chunk> r4Resource(String r) {
        JsonNode sd = json.readTree(read("corpus/fhir-r4/" + r + ".profile.json"));
        String type = sd.path("type").asString();
        List<Chunk> out = new ArrayList<>();
        for (JsonNode e : sd.path("snapshot").path("element")) {
            String id = e.path("id").asString();
            // Inherited plumbing on every resource (id, meta, text, extension...) adds noise, not answers.
            if (isInheritedPlumbing(id, type)) {
                continue;
            }
            StringBuilder t = new StringBuilder();
            t.append("FHIR R4 (").append(FHIR_VERSION).append(") core ").append(type).append(" element ").append(id).append(".\n");
            describeElement(e, t);
            // hl7.org writes [x] as _x_ in its anchors
            String anchor = "https://hl7.org/fhir/R4/" + r + "-definitions.html#" + id.replace("[x]", "_x_");
            out.add(new Chunk("r4/" + id, "r4-element", type, e.path("path").asString(),
                    "FHIR R4 " + type + ": " + id, anchor, t.toString().strip()));
        }
        return out;
    }

    /** GitHub line anchor for the element's {@code "id"} line, so a source link opens at the element. */
    static String lineAnchor(List<String> lines, String id) {
        String needle = "\"id\": \"" + id + "\"";
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).strip().startsWith(needle)) {
                return "#L" + (i + 1);
            }
        }
        return "";
    }

    static boolean isInheritedPlumbing(String id, String type) {
        String rest = id.startsWith(type + ".") ? id.substring(type.length() + 1) : null;
        if (rest == null) {
            return false;
        }
        if (List.of("id", "meta", "implicitRules", "language", "text", "contained", "extension", "modifierExtension")
                .contains(rest)) {
            return true;
        }
        // Backbone element plumbing such as MedicationRequest.dispenseRequest.extension
        return rest.endsWith(".id") || rest.endsWith(".extension") || rest.endsWith(".modifierExtension");
    }

    private static void describeElement(JsonNode e, StringBuilder t) {
        boolean hasMin = e.has("min");
        boolean hasMax = e.has("max");
        if (hasMin && hasMax) {
            t.append("Cardinality: ").append(e.path("min").asInt()).append("..").append(e.path("max").asString()).append('\n');
        } else if (hasMin) {
            t.append("Minimum cardinality: ").append(e.path("min").asInt()).append('\n');
        } else if (hasMax) {
            t.append("Maximum cardinality: ").append(e.path("max").asString()).append('\n');
        }
        if (e.has("sliceName")) {
            t.append("Slice name: ").append(e.path("sliceName").asString()).append('\n');
        }
        if (e.has("slicing")) {
            JsonNode s = e.path("slicing");
            List<String> d = new ArrayList<>();
            for (JsonNode x : s.path("discriminator")) {
                d.add(x.path("type").asString() + " on " + x.path("path").asString());
            }
            t.append("Sliced by: ").append(String.join(", ", d));
            if (s.has("rules")) {
                t.append(" (rules: ").append(s.path("rules").asString()).append(')');
            }
            t.append('\n');
        }
        if (e.has("type")) {
            List<String> types = new ArrayList<>();
            for (JsonNode ty : e.path("type")) {
                String code = ty.path("code").asString();
                List<String> targets = new ArrayList<>();
                for (JsonNode tp : ty.path("targetProfile")) {
                    targets.add(shortProfile(tp.asString()));
                }
                types.add(targets.isEmpty() ? code : code + "(" + String.join(" | ", targets) + ")");
            }
            t.append("Type: ").append(String.join(", ", types)).append('\n');
        }
        if (e.path("mustSupport").asBoolean(false)) {
            t.append("Must support: true\n");
        }
        if (e.path("isModifier").asBoolean(false)) {
            t.append("Is modifier: true");
            if (e.has("isModifierReason")) {
                t.append(" (").append(e.path("isModifierReason").asString()).append(')');
            }
            t.append('\n');
        }
        if (e.path("isSummary").asBoolean(false)) {
            t.append("In summary view: true\n");
        }
        if (e.has("short")) {
            t.append("Short: ").append(e.path("short").asString()).append('\n');
        }
        if (e.has("definition")) {
            t.append("Definition: ").append(e.path("definition").asString()).append('\n');
        }
        if (e.has("comment")) {
            t.append("Comment: ").append(e.path("comment").asString()).append('\n');
        }
        if (e.has("binding")) {
            JsonNode b = e.path("binding");
            t.append("Binding: ").append(b.path("strength").asString());
            if (b.has("valueSet")) {
                t.append(" to value set ").append(b.path("valueSet").asString());
            }
            t.append('\n');
            if (b.has("description")) {
                t.append("Binding description: ").append(b.path("description").asString()).append('\n');
            }
        }
        for (Map.Entry<String, JsonNode> f : e.properties()) {
            if (f.getKey().startsWith("pattern") || f.getKey().startsWith("fixed")) {
                t.append(f.getKey()).append(": ").append(f.getValue().toString()).append('\n');
            }
        }
        if (e.has("condition")) {
            List<String> c = new ArrayList<>();
            for (JsonNode x : e.path("condition")) {
                c.add(x.asString());
            }
            t.append("Conditions: ").append(String.join(", ", c)).append('\n');
        }
        for (JsonNode c : e.path("constraint")) {
            String key = c.path("key").asString();
            if (key.startsWith("ele-") || key.startsWith("ext-")) {
                continue; // generic rules every element carries
            }
            t.append("Constraint ").append(key).append(" (").append(c.path("severity").asString()).append("): ")
                    .append(c.path("human").asString()).append('\n');
        }
    }

    /** {@code http://hl7.org/fhir/ca/baseline/StructureDefinition/profile-patient} becomes {@code profile-patient}. */
    static String shortProfile(String url) {
        String last = url.substring(url.lastIndexOf('/') + 1);
        return url.startsWith("http://hl7.org/fhir/StructureDefinition/") ? last + " (FHIR R4 core)" : last;
    }

    List<Chunk> page(String name, String markdown, String url, String resource) {
        String clean = HTML_COMMENT.matcher(markdown).replaceAll("");
        clean = LIQUID.matcher(clean).replaceAll("");
        clean = MD_LINK.matcher(clean).replaceAll("$1");
        clean = LINK_DEFINITION.matcher(clean).replaceAll("");
        clean = HTML_TAG.matcher(clean).replaceAll(" ");
        clean = clean.replaceAll("\\{\\{[^}]*}}", "");
        clean = clean.replace("\r\n", "\n");
        List<Chunk> out = new ArrayList<>();
        String heading = name;
        StringBuilder para = new StringBuilder();
        List<String[]> sections = new ArrayList<>(); // [heading, paragraph]
        for (String line : clean.split("\n")) {
            if (line.startsWith("#")) {
                flush(sections, heading, para);
                heading = line.replaceAll("^#+\\s*", "").strip();
                continue;
            }
            if (line.isBlank()) {
                if (para.length() > PARAGRAPH_LIMIT) {
                    flush(sections, heading, para);
                }
                para.append('\n');
                continue;
            }
            para.append(line.strip()).append('\n');
        }
        flush(sections, heading, para);
        int n = 0;
        for (String[] s : sections) {
            n++;
            out.add(new Chunk("ca-page/" + name + "#" + n, "ca-page", resource, null,
                    "CA Baseline page " + name + ": " + s[0], url, s[1]));
        }
        return out;
    }

    private static void flush(List<String[]> sections, String heading, StringBuilder para) {
        String text = para.toString().replaceAll("\n{3,}", "\n\n").strip();
        para.setLength(0);
        if (text.length() >= 40) {
            sections.add(new String[] {heading, text});
        }
    }

    private static String read(String path) {
        String s = readOptional(path);
        if (s == null) {
            throw new IllegalStateException("missing corpus file " + path);
        }
        return s;
    }

    /** Most files are UTF-8, a few are Windows-1252 (a bare 0xAE for the registered sign). */
    static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    private static String readOptional(String path) {
        try (InputStream in = CorpusLoader.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : decode(in.readAllBytes());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
