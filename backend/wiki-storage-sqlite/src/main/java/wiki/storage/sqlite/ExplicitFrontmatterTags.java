package wiki.storage.sqlite;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bounded explicit YAML subset, shared by human navigation and the source converter. */
public final class ExplicitFrontmatterTags {
    public static final String EXTRACTOR = "obsidian-frontmatter-tags/1";
    private ExplicitFrontmatterTags() { }

    public static List<String> parse(String body) {
        if (body == null) return List.of();
        String header = body.substring(0, Math.min(body.length(), 8192)).replace("\r\n", "\n");
        if (header.startsWith("\ufeff")) header = header.substring(1);
        if (!header.startsWith("---\n")) return List.of();
        int end = header.indexOf("\n---", 4);
        if (end < 0 || (end + 4 < header.length() && header.charAt(end + 4) != '\n')) return List.of();
        Set<String> result = new LinkedHashSet<>(); boolean list = false;
        for (String line : header.substring(4, end).split("\n")) {
            if (line.startsWith("tags:")) {
                String value = line.substring(5).strip(); list = value.isEmpty();
                if (value.startsWith("[") && value.endsWith("]")) {
                    for (String item : value.substring(1, value.length() - 1).split(",")) add(result, item);
                } else if (!value.isEmpty()) add(result, value);
            } else if (list && line.stripLeading().startsWith("- ")) add(result, line.stripLeading().substring(2));
            else if (!line.isBlank()) list = false;
        }
        return List.copyOf(result);
    }

    private static void add(Set<String> tags, String raw) {
        String value = raw.strip();
        if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) value = value.substring(1, value.length() - 1);
        if (value.startsWith("#")) value = value.substring(1);
        if (tags.size() < 32 && valid(value)) tags.add(value);
    }

    private static boolean valid(String value) { return value.matches("[\\p{L}\\p{N}_/-]{1,80}"); }

    static List<String> validate(Object raw) {
        if (!(raw instanceof List<?> values) || values.size() > 32) throw new IllegalArgumentException("bounded explicit source tags required");
        Set<String> tags = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof String tag) || !valid(tag) || !tags.add(tag)) throw new IllegalArgumentException("invalid explicit source tag");
        }
        return List.copyOf(tags);
    }

    static Map<String,Object> metadata(Map<String,Object> value) {
        if (!value.keySet().equals(Set.of("extractor", "sourceHash", "explicitTags")) || !EXTRACTOR.equals(value.get("extractor")))
            throw new IllegalArgumentException("explicit source tag metadata schema required");
        return Map.of("extractor", EXTRACTOR, "sourceHash", value.get("sourceHash"), "explicitTags", validate(value.get("explicitTags")));
    }

    // Read within the existing page query, avoiding one database round-trip per page. Inputs are SQL expressions, never user text.
    static String projection(String json, String sourceHash) {
        return "CASE WHEN json_valid(" + json + ") THEN CASE WHEN json_extract(" + json + ",'$.extractor')='" + EXTRACTOR
                + "' AND json_extract(" + json + ",'$.sourceHash')=" + sourceHash + " AND json_type(" + json + ",'$.explicitTags')='array'"
                + " THEN (SELECT group_concat(value,char(10)) FROM json_each(" + json + ",'$.explicitTags')"
                + " HAVING count(*)<=32 AND count(*)=sum(CASE WHEN type='text' AND instr(value,char(10))=0 THEN 1 ELSE 0 END)) END END";
    }

    static List<String> projected(String encoded) {
        if (encoded == null) return List.of();
        try { return validate(List.of(encoded.split("\n", -1))); }
        catch (IllegalArgumentException invalid) { return List.of(); }
    }

    static List<String> combine(String body, List<String> sourceTags) {
        Set<String> tags = new LinkedHashSet<>(parse(body)); tags.addAll(sourceTags); return List.copyOf(tags);
    }
}
