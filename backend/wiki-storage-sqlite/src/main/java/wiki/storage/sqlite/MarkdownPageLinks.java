package wiki.storage.sqlite;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.commonmark.internal.inline.AutolinkInlineParser;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListBlock;
import org.commonmark.node.ThematicBreak;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.commonmark.parser.beta.InlineContentParser;
import org.commonmark.parser.beta.InlineContentParserFactory;
import org.commonmark.parser.beta.ParsedInline;

/** Structural Markdown parsing only; no document or destination is fetched. */
public final class MarkdownPageLinks {
    private MarkdownPageLinks() { }

    /** Pinned commonmark 0.30 with HTML treated as text, matching workbench html:false. */
    public static Parser.Builder parserBuilder() {
        return Parser.builder().enabledBlockTypes(Set.of(BlockQuote.class, Heading.class, FencedCodeBlock.class,
                ThematicBreak.class, ListBlock.class, IndentedCodeBlock.class))
                // Preserve the pinned library's own angle-bracket URL/email parser before the HTML fallback.
                .customInlineContentParserFactory(new AutolinkInlineParser.Factory())
                .customInlineContentParserFactory(new HtmlAsTextFactory());
    }

    private static final class HtmlAsTextFactory implements InlineContentParserFactory {
        @Override public Set<Character> getTriggerCharacters() { return Set.of('<'); }
        @Override public InlineContentParser create() {
            return state -> {
                state.scanner().next();
                return ParsedInline.of(new Text("<"), state.scanner().position());
            };
        }
    }

    /** Ordinary links in authored order, deduplicated by stable identity; never image alt or code. */
    public static List<String> targets(String markdown) {
        if (markdown == null || markdown.isEmpty()) return List.of();
        var targets = new LinkedHashSet<String>();
        parserBuilder().build().parse(markdown).accept(new AbstractVisitor() {
            @Override public void visit(Link link) { target(link.getDestination()).ifPresent(targets::add); }
            @Override public void visit(Image image) { /* An image and its alternate-text subtree are not page links. */ }
        });
        return List.copyOf(targets);
    }

    /** The only supported stable routes; query, origin and second-decode lookalikes fail closed. */
    public static Optional<String> target(String destination) {
        if (destination == null || destination.length() > 2_048) return Optional.empty();
        try {
            URI uri = new URI(destination);
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawQuery() != null
                    || !("".equals(uri.getRawPath()) || "/ui/".equals(uri.getRawPath()))) return Optional.empty();
            String fragment = uri.getRawFragment();
            if (fragment == null || !fragment.startsWith("page/")) return Optional.empty();
            String encoded = fragment.substring("page/".length());
            if (encoded.isEmpty()) return Optional.empty();
            String itemId = decodeOnce(encoded);
            if (itemId.isBlank() || itemId.length() > 160) return Optional.empty();
            for (int i = 0; i < itemId.length(); i++) {
                char ch = itemId.charAt(i);
                if (Character.isISOControl(ch) || ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '%') {
                    return Optional.empty();
                }
            }
            return Optional.of(itemId);
        } catch (URISyntaxException | CharacterCodingException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    /** Percent decoding is not form decoding: a literal plus remains a plus. */
    private static String decodeOnce(String encoded) throws CharacterCodingException {
        var bytes = new ByteArrayOutputStream();
        for (int i = 0; i < encoded.length();) {
            if (encoded.charAt(i) == '%') {
                if (i + 2 >= encoded.length()) throw new IllegalArgumentException("incomplete percent sequence");
                int high = Character.digit(encoded.charAt(i + 1), 16), low = Character.digit(encoded.charAt(i + 2), 16);
                if (high < 0 || low < 0) throw new IllegalArgumentException("invalid percent sequence");
                bytes.write((high << 4) | low); i += 3;
            } else {
                int codePoint = encoded.codePointAt(i);
                if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                    throw new IllegalArgumentException("invalid Unicode scalar");
                }
                bytes.writeBytes(new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8));
                i += Character.charCount(codePoint);
            }
        }
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
    }
}
