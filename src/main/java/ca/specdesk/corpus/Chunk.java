package ca.specdesk.corpus;

/**
 * One searchable passage. {@code text} is what the model reads and what a citation quote must match.
 *
 * @param kind ca-element, r4-element or ca-page
 * @param path the FHIR element path, or null for a page section
 */
public record Chunk(String id, String kind, String resource, String path, String title, String url, String text) {
}
