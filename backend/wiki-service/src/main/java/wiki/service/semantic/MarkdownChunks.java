package wiki.service.semantic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.commonmark.node.Block;
import org.commonmark.node.Heading;
import org.commonmark.node.LinkReferenceDefinition;
import org.commonmark.node.Node;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

/** md-1. Offsets always refer to the immutable, unmodified Markdown revision. */
final class MarkdownChunks {
    record Chunk(int start, int end, String input, String hash) {}
    private static final Parser MARKDOWN = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private static final Pattern LINK = Pattern.compile("!?\\[([^\\[\\]\\r\\n]{0,1024})\\]\\([^\\r\\n)]{1,4096}\\)");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final int WINDOW = 380, OVERLAP = 40;
    // Bound a pathological page of tiny list items to 8 MiB of raw vectors.
    private static final int MAX_CHUNKS = 4096;

    static List<Chunk> split(SemanticIndex.Text page) {
        String title = clean(page.title());
        String body = page.body();
        String[] levels = new String[6];
        var result = new ArrayList<Chunk>();
        String prefix = head(title, 128) + "\n";
        Node doc = MARKDOWN.parse(body);
        // Leaf blocks preserve paragraphs, nested list entries and fenced code.
        for (Node node = doc.getFirstChild(); node != null; ) {
            if (node.getFirstChild() instanceof Block) {
                node = node.getFirstChild();
                continue;
            }
            var spans = node.getSourceSpans();
            if (!spans.isEmpty() && !(node instanceof ThematicBreak || node instanceof LinkReferenceDefinition)) {
                int start = spans.get(0).getInputIndex();
                var last = spans.get(spans.size() - 1);
                int end = last.getInputIndex() + last.getLength();
                if (node instanceof Heading heading) {
                    levels[heading.getLevel()-1] = clean(body.substring(start, start + spans.get(0).getLength())
                            .replaceFirst("^\\s*#+\\s*", ""));
                    Arrays.fill(levels, heading.getLevel(), levels.length, null);
                    String path = String.join(" / ", Arrays.stream(levels).filter(Objects::nonNull).toList());
                    prefix = head(title + "\n" + path, 128) + "\n";
                } else if (spans.size() > 1 && body.substring(start, start + spans.get(0).getLength()).contains("|")) {
                    for (var line : spans) {
                        int offset = line.getInputIndex();
                        add(result, prefix, body, offset, offset + line.getLength());
                    }
                } else {
                    add(result, prefix, body, start, end);
                }
            }
            while (node != doc && node.getNext() == null) node = node.getParent();
            node = node.getNext();
        }
        if (result.isEmpty()) {
            String only = prefix.strip();
            result.add(new Chunk(0, 0, only, hash(only)));
        }
        return result;
    }

    private static void add(List<Chunk> out, String prefix, String body, int start, int end) {
        // Replace link syntax and targets with spaces of the same UTF-16 length before windowing.
        String segment = LINK.matcher(body.substring(start, end)).replaceAll(m ->
                java.util.regex.Matcher.quoteReplacement(m.group(1) + " ".repeat(m.group().length() - m.group(1).length())));
        int room = WINDOW - prefix.codePointCount(0, prefix.length());
        for (int from = 0; from < segment.length();) {
            int to = from;
            for (int i = 0; i < room && to < segment.length(); i++)
                to += Character.charCount(segment.codePointAt(to));
            String content = clean(segment.substring(from, to));
            if (!content.isEmpty()) {
                if (out.size() >= MAX_CHUNKS) throw new IllegalArgumentException("TOO_MANY_CHUNKS");
                String input = prefix + content;
                out.add(new Chunk(start + from, start + to, input, hash(input)));
            }
            if (to == segment.length()) break;
            from = segment.offsetByCodePoints(to, -OVERLAP);
        }
    }

    private static String clean(String text) {
        return Normalizer.normalize(SPACE.matcher(LINK.matcher(text).replaceAll("$1")).replaceAll(" ").strip(),
                Normalizer.Form.NFC);
    }

    private static String head(String s, int count) {
        return s.substring(0, s.offsetByCodePoints(0, Math.min(s.codePointCount(0, s.length()), count)));
    }

    static String hash(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
