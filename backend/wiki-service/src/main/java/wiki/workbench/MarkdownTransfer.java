package wiki.workbench;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.node.Link;
import org.commonmark.node.LinkReferenceDefinition;
import org.commonmark.node.Node;
import org.commonmark.node.SourceSpan;
import org.commonmark.parser.IncludeSourceSpans;
import wiki.storage.sqlite.MarkdownPageLinks;

/** Only rewrites structurally parsed link spans; code and unrelated Markdown stay byte-for-byte. */
public final class MarkdownTransfer {
    private MarkdownTransfer() { }
    public record Destination(String value, boolean image) { }
    public static List<Destination> destinations(String body) {
        if (body == null) throw new IllegalArgumentException("Markdown正文缺失");
        var result = new ArrayList<Destination>();
        MarkdownPageLinks.parserBuilder().build().parse(body).accept(new AbstractVisitor() {
            @Override public void visit(Link link) { result.add(new Destination(link.getDestination(), false)); visitChildren(link); }
            @Override public void visit(Image image) { result.add(new Destination(image.getDestination(), true)); }
        });
        return List.copyOf(result);
    }
    public static String rewrite(String body, Function<String, String> replacements) {
        if (body == null || replacements == null) throw new IllegalArgumentException("Markdown正文和映射缺失");
        Map<Integer, Edit> edits = new LinkedHashMap<>();
        Node document = MarkdownPageLinks.parserBuilder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build().parse(body);
        Map<String, LinkReferenceDefinition> definitions = new LinkedHashMap<>();
        document.accept(new AbstractVisitor() {
            @Override public void visit(LinkReferenceDefinition definition) { definitions.putIfAbsent(label(definition.getLabel()), definition); }
        });
        Map<String, String> resolved = new LinkedHashMap<>();
        document.accept(new AbstractVisitor() {
            @Override public void visit(Link link) { replace(link, link.getDestination(), false); visitChildren(link); }
            @Override public void visit(Image image) { replace(image, image.getDestination(), true); }
            private void replace(Node node, String before, boolean image) {
                if (!resolved.containsKey(before)) resolved.put(before, replacements.apply(before));
                String after = resolved.get(before);
                if (after == null || after.equals(before)) return;
                if (image) for (Node parent = node.getParent(); parent != null; parent = parent.getParent()) {
                    if (parent instanceof Link) throw new IllegalArgumentException("链接标签中的图片请先改为普通附件链接，避免生成嵌套链接");
                }
                if (image) node.accept(new AbstractVisitor() {
                    @Override public void visit(Link nested) { throw new IllegalArgumentException("含链接的复杂图片标签请先改为普通附件链接"); }
                    @Override public void visit(Image nested) {
                        if (nested != node) throw new IllegalArgumentException("含图片的复杂图片标签请先改为普通附件链接");
                        visitChildren(nested);
                    }
                });
                if (after.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("替换链接包含控制符");
                Slice source = slice(body, node);
                int opening = image ? 1 : 0;
                if ((image && !source.text.startsWith("![")) || source.text.charAt(opening) != '[') {
                    // A changed autolink cannot keep its old visible label with an angle-only replacement.
                    if (!image && source.text.startsWith("<") && source.text.endsWith(">")) {
                        edit(edits, new Edit(source.origin(0), source.origin(source.text.length() - 1) + 1,
                                "[" + escapeLabel(before) + "](" + destination(after, true) + ")"));
                        return;
                    }
                    throw new IllegalArgumentException("无法可靠定位Markdown链接");
                }
                int childEnd = opening + 1;
                for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
                    for (SourceSpan span : child.getSourceSpans()) childEnd = Math.max(childEnd, source.after(span.getInputIndex() + span.getLength()));
                }
                int close = closingBracket(source.text, childEnd);
                int suffix = close + 1;
                if (suffix < source.text.length() && source.text.charAt(suffix) == '(') {
                    rewriteDestination(edits, source, suffix + 1, after, true);
                } else {
                    String reference = source.text.substring(opening + 1, close);
                    if (suffix < source.text.length() && source.text.charAt(suffix) == '[') {
                        int end = closingBracket(source.text, suffix + 1);
                        if (end > suffix + 1) reference = source.text.substring(suffix + 1, end);
                    }
                    LinkReferenceDefinition definition = definitions.get(label(reference));
                    if (definition == null || !definition.getDestination().equals(before)) throw new IllegalArgumentException("引用式链接与定义不一致");
                    Slice definitionSource = slice(body, definition);
                    int bracket = definitionSource.text.indexOf('[');
                    int end = closingBracket(definitionSource.text, bracket + 1);
                    if (end + 1 >= definitionSource.text.length() || definitionSource.text.charAt(end + 1) != ':') throw new IllegalArgumentException("引用式链接定义位置无效");
                    rewriteDestination(edits, definitionSource, end + 2, after, false);
                }
                if (image) edit(edits, new Edit(source.origin(0), source.origin(0) + 1, ""));
            }
        });
        StringBuilder result = new StringBuilder(body);
        int lastStart = body.length();
        for (Edit edit : edits.values().stream().sorted(Comparator.comparingInt(Edit::start).reversed()).toList()) {
            if (edit.end() > lastStart) throw new IllegalArgumentException("重叠链接无法安全迁移");
            result.replace(edit.start(), edit.end(), edit.text()); lastStart = edit.start();
        }
        return result.toString();
    }
    private static void rewriteDestination(Map<Integer, Edit> edits, Slice source, int at, String after, boolean inline) {
        String text = source.text;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        int start = at, depth = 0;
        boolean angle = at < text.length() && text.charAt(at) == '<';
        if (angle) {
            at++;
            while (at < text.length()) {
                if (text.charAt(at) == '\\') { at += 2; continue; }
                if (text.charAt(at++) == '>') break;
            }
            if (at > text.length() || at == 0 || text.charAt(at - 1) != '>') throw new IllegalArgumentException("链接目标边界无效");
        } else {
            while (at < text.length()) {
                char ch = text.charAt(at);
                if (ch == '\\' && at + 1 < text.length()) { at += 2; continue; }
                if (Character.isWhitespace(ch) || (ch == ')' && depth == 0 && inline)) break;
                if (ch == '(') depth++;
                if (ch == ')') depth--;
                at++;
            }
        }
        int rawStart = source.origin(start), rawEnd = start == at ? rawStart : source.origin(at - 1) + 1;
        if (rawEnd - rawStart != at - start) throw new IllegalArgumentException("多行目标无法安全迁移");
        edit(edits, new Edit(rawStart, rawEnd, destination(after, angle)));
    }
    private static int closingBracket(String value, int from) {
        for (int at = from; at < value.length(); at++) {
            if (value.charAt(at) == '\\') { at++; continue; }
            if (value.charAt(at) == ']') return at;
        }
        throw new IllegalArgumentException("链接标签位置无效");
    }
    private static String label(String value) { return value.trim().toLowerCase(Locale.ROOT).toUpperCase(Locale.ROOT).replaceAll("[ \\t\\r\\n]+", " "); }
    private static String escapeLabel(String value) { return value.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]").replace("&", "\\&"); }
    private static String destination(String value, boolean angle) {
        boolean enclosed = angle || value.chars().anyMatch(Character::isWhitespace);
        String escaped = value.replace("\\", "\\\\").replace("&", "\\&").replace("<", "\\<").replace(">", "\\>");
        if (!enclosed) escaped = escaped.replace("(", "\\(").replace(")", "\\)");
        return enclosed ? "<" + escaped + ">" : escaped;
    }
    private static void edit(Map<Integer, Edit> edits, Edit edit) {
        Edit prior = edits.putIfAbsent(edit.start, edit);
        if (prior != null && !prior.equals(edit)) throw new IllegalArgumentException("同一引用有冲突的链接映射");
    }
    private static Slice slice(String body, Node node) {
        if (node.getSourceSpans().isEmpty()) throw new IllegalArgumentException("无法可靠定位Markdown源文本");
        StringBuilder text = new StringBuilder(); List<Integer> origins = new ArrayList<>(); int previous = -1;
        for (SourceSpan span : node.getSourceSpans()) {
            int start = span.getInputIndex(), end = start + span.getLength();
            if (start < previous || start < 0 || end > body.length()) throw new IllegalArgumentException("链接位置无效");
            if (previous >= 0 && start > previous) { text.append('\n'); origins.add(-1); }
            for (int at = start; at < end; at++) { text.append(body.charAt(at)); origins.add(at); }
            previous = end;
        }
        return new Slice(text.toString(), origins, previous);
    }
    private record Slice(String text, List<Integer> origins, int end) {
        int origin(int index) {
            if (index == origins.size()) return end;
            if (index < 0 || index >= origins.size() || origins.get(index) < 0) throw new IllegalArgumentException("链接目标跨越源文本边界");
            return origins.get(index);
        }
        int after(int inputEnd) {
            for (int at = 0; at < origins.size(); at++) if (origins.get(at) >= inputEnd) return at;
            return origins.size();
        }
    }
    private record Edit(int start, int end, String text) { }
}
