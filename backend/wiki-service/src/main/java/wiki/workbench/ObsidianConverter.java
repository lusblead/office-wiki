package wiki.workbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.commonmark.node.*;
import org.commonmark.parser.IncludeSourceSpans;
import wiki.storage.sqlite.MarkdownPageLinks;

/** Local, fileless conversion utility. No HTTP, DB, credential access or plugin execution.
 * Path-index algorithm independently implemented from the documented Obsidian Importer
 * exact/unique-folded approach; CommonMark 0.30.0 supplies structural exclusion spans.
 */
public final class ObsidianConverter {
    public static final String VERSION = "obsidian-owner-import/1";
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final int MAX_MESSAGE = 4 * 1024 * 1024;
    private ObsidianConverter() { }

    public record Entry(String vaultId, String vaultName, String path, String itemId, String kind) { }
    public record Loss(String code, String expression, int offset) { }
    public record Result(String body, List<Loss> losses, int resolvedLinks, List<String> explicitTags) { }
    private record Edit(int start, int end, String value) { }

    public static final class Index {
        private final Map<String, Entry> exact = new HashMap<>();
        private final Map<String, List<Entry>> folded = new HashMap<>();
        private final Map<String, List<Entry>> shortNames = new HashMap<>();
        private final Map<String, Set<String>> vaults = new HashMap<>();
        public Index(List<Entry> entries) {
            if (entries.isEmpty() || entries.size() > 10000) throw new IllegalArgumentException("INDEX_BOUNDS");
            for (Entry entry : entries) {
                if (entry.vaultId() == null || entry.vaultName() == null || entry.path() == null || entry.path().length() > 4096
                        || !entry.path().equals(normalize(entry.path())) || !entry.itemId().matches("[A-Za-z0-9_.:-]{1,160}")
                        || !Set.of("page", "attachment").contains(entry.kind())) throw new IllegalArgumentException("INVALID_INDEX_ENTRY");
                String key = key(entry.vaultId(), entry.path());
                if (exact.putIfAbsent(key, entry) != null) throw new IllegalArgumentException("DUPLICATE_SOURCE_PATH");
                folded.computeIfAbsent(fold(key), ignored -> new ArrayList<>()).add(entry);
                String basename = entry.path().substring(entry.path().lastIndexOf('/') + 1);
                shortNames.computeIfAbsent(fold(key(entry.vaultId(), basename)), ignored -> new ArrayList<>()).add(entry);
                vaults.computeIfAbsent(fold(entry.vaultName()), ignored -> new HashSet<>()).add(entry.vaultId());
            }
        }
        private List<Entry> candidates(String vault, String path) {
            if (path == null) return List.of();
            Entry precise = exact.get(key(vault, path));
            return precise == null ? folded.getOrDefault(fold(key(vault, path)), List.of()) : List.of(precise);
        }
        private List<Entry> withExtension(String vault, String path) {
            List<Entry> direct = candidates(vault, path);
            if (!direct.isEmpty() || path == null || path.toLowerCase(Locale.ROOT).endsWith(".md")) return direct;
            return candidates(vault, path + ".md");
        }
        Resolution resolve(String vault, String source, String raw, boolean wiki) {
            String target = raw;
            int anchor = target.indexOf('#');
            String fragment = anchor >= 0 ? target.substring(anchor + 1) : "";
            target = anchor >= 0 ? target.substring(0, anchor) : target;
            if (target.matches("(?i)^[a-z][a-z0-9+.-]*:.*") || target.startsWith("//")) return new Resolution(null, "EXTERNAL", fragment);
            if (!wiki && target.contains("?")) return new Resolution(null, "LOCAL_QUERY_UNSUPPORTED", fragment);
            try { target = URLDecoder.decode(target.replace("+", "%2B"), StandardCharsets.UTF_8); }
            catch (IllegalArgumentException failure) { return new Resolution(null, "INVALID_ENCODING", fragment); }
            if (target.isEmpty()) return choose(candidates(vault, source), fragment);
            target = target.replace('\\', '/');
            if (target.startsWith("/") || target.indexOf('\u0000') >= 0) return new Resolution(null, "ABSOLUTE_PATH_UNSUPPORTED", fragment);
            String directory = source.substring(0, source.lastIndexOf('/') + 1);
            List<Entry> local = withExtension(vault, normalize(directory + target));
            if (!local.isEmpty()) return choose(local, fragment);
            if (!target.startsWith(".")) {
                local = withExtension(vault, normalize(target));
                if (!local.isEmpty()) return choose(local, fragment);
            }
            int slash = target.indexOf('/');
            if (slash > 0 && wiki) {
                Set<String> named = vaults.getOrDefault(fold(target.substring(0, slash)), Set.of());
                if (named.size() == 1) {
                    local = withExtension(named.iterator().next(), normalize(target.substring(slash + 1)));
                    if (!local.isEmpty()) return choose(local, fragment);
                }
            }
            if (!target.contains("/")) {
                local = shortNames.getOrDefault(fold(key(vault, target)), List.of());
                if (local.isEmpty() && !target.toLowerCase(Locale.ROOT).endsWith(".md")) local = shortNames.getOrDefault(fold(key(vault, target + ".md")), List.of());
                if (!local.isEmpty()) return choose(local, fragment);
            }
            return new Resolution(null, "MISSING_SOURCE_TARGET", fragment);
        }
        private Resolution choose(List<Entry> values, String fragment) {
            return values.size() == 1 ? new Resolution(values.get(0), null, fragment)
                    : new Resolution(null, values.isEmpty() ? "MISSING_SOURCE_TARGET" : "AMBIGUOUS_SOURCE_TARGET", fragment);
        }
    }
    private record Resolution(Entry entry, String issue, String fragment) { }

    public static Result convert(Index index, String vault, String path, String body) {
        if (body == null || body.length() > 500000 || body.getBytes(StandardCharsets.UTF_8).length > 1048576) throw new IllegalArgumentException("BODY_BOUNDS");
        List<Loss> losses = new ArrayList<>(); int[] resolved = {0};
        int front = frontmatterEnd(body);
        String prefix = front == 0 ? "" : body.substring(0, front);
        String content = body.substring(front);
        boolean[] protectedChars = new boolean[content.length()];
        Node document = MarkdownPageLinks.parserBuilder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build().parse(content);
        document.accept(new AbstractVisitor() {
            void protect(Node node) {
                for (SourceSpan span : node.getSourceSpans()) java.util.Arrays.fill(protectedChars, span.getInputIndex(), span.getInputIndex() + span.getLength(), true);
            }
            @Override public void visit(Code node) { protect(node); }
            @Override public void visit(FencedCodeBlock node) {
                protect(node);
                if (node.getInfo().matches("(?i)^(dataview|dataviewjs|mermaid|query)(?:\\s.*)?$"))
                    losses.add(new Loss("PLUGIN_CODE_PRESERVED_NOT_EXECUTED", node.getInfo(), front + first(node)));
            }
            @Override public void visit(IndentedCodeBlock node) { protect(node); }
            @Override public void visit(HtmlBlock node) { protect(node); }
            @Override public void visit(HtmlInline node) { protect(node); }
            @Override public void visit(Link node) { protect(node); }
            @Override public void visit(Image node) { protect(node); }
            @Override public void visit(LinkReferenceDefinition node) { protect(node); }
        });
        List<Edit> edits = new ArrayList<>();
        for (int at = 0; at + 1 < content.length(); at++) {
            if (content.charAt(at) != '[' || content.charAt(at + 1) != '[' || escaped(content, at) || protectedChars[at]) continue;
            int end = content.indexOf("]]", at + 2);
            if (end < 0) break;
            String expression = content.substring(at + 2, end);
            if (expression.indexOf('\n') >= 0 || expression.indexOf('\r') >= 0 || expression.contains("[[")) continue;
            boolean protectedSpan = false;
            for (int p = at; p < end + 2; p++) protectedSpan |= protectedChars[p];
            if (protectedSpan) continue;
            boolean embed = at > 0 && content.charAt(at - 1) == '!' && !escaped(content, at - 1);
            int pipe = expression.indexOf('|');
            String target = (pipe < 0 ? expression : expression.substring(0, pipe)).strip();
            if (target.endsWith("\\")) target = target.substring(0, target.length() - 1);
            String label = pipe < 0 ? target : expression.substring(pipe + 1);
            Resolution result = index.resolve(vault, path, target, true);
            if (result.entry != null) {
                if (label.isBlank() || (embed && label.matches("\\d+(?:x\\d+)?"))) label = target;
                String replacement = "[" + escapeLabel(label) + "](#page/" + result.entry.itemId() + ")";
                edits.add(new Edit(embed ? at - 1 : at, end + 2, replacement));
                resolved[0]++;
                recordLosses(losses, result, content.substring(embed ? at - 1 : at, end + 2), front + at, embed);
            } else losses.add(new Loss(result.issue, content.substring(embed ? at - 1 : at, end + 2), front + at));
            at = end + 1;
        }
        StringBuilder converted = new StringBuilder(content);
        for (Edit edit : edits.stream().sorted(Comparator.comparingInt(Edit::start).reversed()).toList()) converted.replace(edit.start, edit.end, edit.value);
        String intermediate = converted.toString();
        int wikiResolved = resolved[0], wikiLossCount = losses.size();
        String rewritten;
        try {
            rewritten = MarkdownTransfer.rewrite(intermediate, href -> {
                if (MarkdownPageLinks.target(href).isPresent()) return null;
                Resolution result = index.resolve(vault, path, href, false);
                if (result.entry == null) {
                    if (!"EXTERNAL".equals(result.issue)) losses.add(new Loss(result.issue, href, -1));
                    return null;
                }
                resolved[0]++;
                recordLosses(losses, result, href, -1, false);
                return "#page/" + result.entry.itemId();
            });
        } catch (IllegalArgumentException unsupported) {
            // Preserve all original regular Markdown expressions if span rewriting cannot prove safe.
            rewritten = intermediate;
            resolved[0] = wikiResolved;
            losses.subList(wikiLossCount, losses.size()).clear();
            for (var destination : MarkdownTransfer.destinations(intermediate)) {
                if (MarkdownPageLinks.target(destination.value()).isEmpty()
                        && !"EXTERNAL".equals(index.resolve(vault, path, destination.value(), false).issue)) {
                    losses.add(new Loss("MARKDOWN_STRUCTURE_PRESERVED_REQUIRES_REVIEW", destination.value(), -1));
                }
            }
        }
        if (!prefix.isEmpty()) {
            String fence = "`".repeat(Math.max(3, longestTicks(prefix) + 1));
            rewritten = fence + "yaml\n" + prefix + (prefix.endsWith("\n") ? "" : "\n") + fence + "\n\n" + rewritten;
            losses.add(new Loss("FRONTMATTER_AS_LITERAL_YAML", "", 0));
        }
        return new Result(rewritten, List.copyOf(losses), resolved[0], wiki.storage.sqlite.ExplicitFrontmatterTags.parse(body));
    }

    private static void recordLosses(List<Loss> losses, Resolution target, String expression, int offset, boolean embed) {
        if (!target.fragment.isEmpty()) losses.add(new Loss("ANCHOR_TO_EXACT_PAGE", expression, offset));
        if ("attachment".equals(target.entry.kind())) losses.add(new Loss("ATTACHMENT_TO_SAFE_DOWNLOAD_PAGE", expression, offset));
        else if (embed) losses.add(new Loss("PAGE_EMBED_TO_LINK", expression, offset));
    }
    private static int first(Node node) { return node.getSourceSpans().isEmpty() ? -1 : node.getSourceSpans().get(0).getInputIndex(); }
    private static boolean escaped(String text, int at) {
        int count = 0; for (int p = at - 1; p >= 0 && text.charAt(p) == '\\'; p--) count++;
        return count % 2 != 0;
    }
    private static String escapeLabel(String text) { return text.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]").replace("\n", " "); }
    private static int frontmatterEnd(String body) {
        int first = body.startsWith("\ufeff") ? 1 : 0;
        int newline = body.indexOf('\n', first);
        if (newline < 0 || !body.substring(first, newline).stripTrailing().equals("---")) return 0;
        for (int at = newline + 1; at < body.length();) {
            int next = body.indexOf('\n', at); int end = next < 0 ? body.length() : next;
            String line = body.substring(at, end).stripTrailing();
            if (line.equals("---") || line.equals("...")) return next < 0 ? end : next + 1;
            at = end + 1;
        }
        return 0;
    }
    private static int longestTicks(String text) { int result = 0, current = 0; for (char c : text.toCharArray()) { current = c == '`' ? current + 1 : 0; result = Math.max(result, current); } return result; }
    private static String key(String vault, String path) { return vault + "\n" + path; }
    private static String fold(String value) { return Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT); }
    private static String normalize(String value) {
        if (value.startsWith("/") || value.indexOf('\u0000') >= 0) return null;
        var parts = new ArrayList<String>();
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) { if (parts.isEmpty()) return null; parts.remove(parts.size() - 1); }
            else parts.add(part);
        }
        return String.join("/", parts);
    }

    /** Newline-delimited local IPC. The caller must keep requests/results in its private root. */
    public static void serve(InputStream input, OutputStream output) {
        Index index = null;
        try {
            for (byte[] line; (line = message(input)) != null;) {
                Map<String, Object> response;
                try {
                    JsonNode request = JSON.readTree(line);
                    if ("init".equals(request.path("op").asText())) {
                        if (index != null) throw new IllegalArgumentException("INDEX_ALREADY_FIXED");
                        List<Entry> entries = new ArrayList<>();
                        for (JsonNode entry : request.path("entries")) entries.add(new Entry(entry.path("vaultId").asText(), entry.path("vaultName").asText(), entry.path("path").asText(), entry.path("itemId").asText(), entry.path("kind").asText()));
                        index = new Index(entries);
                        response = Map.of("ok", true, "version", VERSION, "entries", entries.size());
                    } else {
                        if (index == null || !"convert".equals(request.path("op").asText()) || !request.path("body").isTextual()) throw new IllegalArgumentException("INVALID_CONVERSION_REQUEST");
                        Result result = convert(index, request.path("vaultId").asText(), request.path("path").asText(), request.path("body").asText());
                        response = Map.of("ok", true, "version", VERSION, "result", result);
                    }
                } catch (Exception failure) { response = Map.of("ok", false, "code", "CONVERSION_REJECTED"); }
                output.write(JSON.writeValueAsBytes(response)); output.write('\n'); output.flush();
            }
        } catch (java.io.IOException failure) { throw new IllegalStateException("CONVERTER_IO_FAILED"); }
    }
    private static byte[] message(InputStream input) throws java.io.IOException {
        var line = new ByteArrayOutputStream();
        for (int next; (next = input.read()) != -1;) {
            if (next == '\n') return line.toByteArray();
            if (line.size() >= MAX_MESSAGE) throw new java.io.IOException("CONVERTER_MESSAGE_TOO_LARGE");
            line.write(next);
        }
        return line.size() == 0 ? null : line.toByteArray();
    }
}
