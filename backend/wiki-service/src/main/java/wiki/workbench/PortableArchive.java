package wiki.workbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Bounded in-memory content package codec. Archive paths are never filesystem write targets. */
public final class PortableArchive {
    public static final int MAX_PAGES = 100;
    public static final int MAX_ENTRIES = 1000;
    public static final int MAX_TOTAL = 50 * 1024 * 1024;
    public static final int MAX_ARCHIVE = 52 * 1024 * 1024;
    public static final int MAX_ATTACHMENT = 32 * 1024 * 1024;
    public static final int MAX_MANIFEST = 2 * 1024 * 1024;
    public static final int MAX_WARNINGS = 1000;
    public static final String FORMAT = "shared-wiki-portable/1";
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private PortableArchive() { }
    public record Asset(String sourceId, String path, String fileName, String mediaType, byte[] bytes) {
        public Asset { if (bytes == null) throw invalid("附件字节缺失"); }
        @Override public byte[] bytes() { return bytes.clone(); }
        public String contentHash() { return hash(bytes); }
    }
    public record Page(String path, String sourceItemId, Long revision, String title, String body, List<Asset> assets) {
        public Page { assets = assets == null ? List.of() : List.copyOf(assets); }
        /** Ordinary Markdown has no claimed source version. Product ZIP export must supply one explicitly. */
        public Page(String path, String sourceItemId, String title, String body, List<Asset> assets) {
            this(path, sourceItemId, null, title, body, assets);
        }
    }
    public record Bundle(List<Page> pages, List<String> warnings, long totalBytes) {
        public Bundle { pages = List.copyOf(pages); warnings = List.copyOf(warnings); }
    }
    public record MarkdownFile(String name, String body) { }

    public static Bundle markdown(List<MarkdownFile> files) {
        if (files == null || files.isEmpty() || files.size() > MAX_PAGES) throw invalid("请选择1至100个Markdown文件");
        Map<String, byte[]> entries = new LinkedHashMap<>(); Set<String> names = new HashSet<>(); long total = 0;
        for (MarkdownFile file : files) {
            if (file == null) throw invalid("Markdown文件缺失");
            String name = safePath(file.name());
            if (!name.toLowerCase(Locale.ROOT).endsWith(".md")) throw invalid("仅支持UTF-8 Markdown文件");
            unique(names, name);
            if (file.body() == null) throw invalid("Markdown正文缺失");
            byte[] bytes = encode(file.body()); markdownBody(bytes); total += bytes.length;
            if (total > MAX_TOTAL) throw invalid("批次正文超过50MiB");
            entries.put(name, bytes);
        }
        return plain(entries, total);
    }

    public static Bundle read(byte[] archive) {
        if (archive == null || archive.length > MAX_ARCHIVE) throw invalid("ZIP输入超过52MiB");
        Map<String, CentralEntry> central = validateCentralDirectory(archive);
        Map<String, byte[]> entries = new LinkedHashMap<>(); Set<String> observed = new HashSet<>(); long total = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = safePath(entry.getName()); unique(observed, name);
                if (observed.size() > MAX_ENTRIES) throw invalid("ZIP条目超过1000项");
                CentralEntry metadata = central.get(fold(name));
                if (metadata == null || !metadata.name.equals(name) || metadata.directory != entry.isDirectory()) throw invalid("ZIP目录与内容不一致");
                ByteArrayOutputStream content = new ByteArrayOutputStream(); byte[] buffer = new byte[8192];
                for (int count; (count = zip.read(buffer)) != -1;) {
                    total += count;
                    if (total > MAX_TOTAL) throw invalid("ZIP实际解压内容超过50MiB");
                    if (content.size() + count > (name.equals("manifest.json") ? MAX_MANIFEST : MAX_ATTACHMENT)) throw invalid(name.equals("manifest.json") ? "清单超过2MiB" : "单文件超过32MiB");
                    content.write(buffer, 0, count);
                }
                if (!entry.isDirectory()) entries.put(name, content.toByteArray());
                else if (content.size() != 0) throw invalid("ZIP目录包含异常内容");
                zip.closeEntry(); // Also verifies CRC against actual bytes.
                if (entry.getCrc() != metadata.crc || content.size() != metadata.expanded) throw invalid("ZIP中央目录CRC或长度与实际内容不一致");
            }
        } catch (IOException failure) { throw invalid("ZIP损坏、编码无效或CRC不匹配"); }
        if (!observed.equals(central.keySet())) throw invalid("ZIP目录存在重复或缺失内容");
        return entries.containsKey("manifest.json") ? portable(entries, total) : plain(entries, total);
    }

    private static Bundle portable(Map<String, byte[]> entries, long total) {
        try {
            JsonNode manifest = JSON.readTree(entries.get("manifest.json"));
            if (manifest == null || !manifest.isObject() || !FORMAT.equals(text(manifest, "format")) || !manifest.path("pages").isArray()) throw invalid("不支持该内容包格式");
            if (manifest.path("pages").isEmpty() || manifest.path("pages").size() > MAX_PAGES) throw invalid("批次必须包含1至100页");
            List<Page> pages = new ArrayList<>(); Set<String> pageIds = new HashSet<>(); Set<String> used = new HashSet<>();
            Set<String> pagePaths = new HashSet<>();
            for (JsonNode page : manifest.path("pages")) {
                String path = safePath(text(page, "path"));
                if (!path.toLowerCase(Locale.ROOT).endsWith(".md")) throw invalid("页面映射必须是Markdown路径");
                unique(pagePaths, path);
            }
            used.add("manifest.json");
            for (JsonNode page : manifest.path("pages")) {
                String path = safePath(text(page, "path")), id = text(page, "itemId"), title = title(text(page, "title"));
                JsonNode revision = page.path("revision");
                if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() <= 0) throw invalid("页面清单必须绑定正整数revision");
                if (!pageIds.add(id) || !used.add(path)) throw invalid("内容包页面ID或路径重复");
                byte[] body = requireEntry(entries, path);
                if (!hash(body).equals(text(page, "bodyHash"))) throw invalid("Markdown字节与清单hash不匹配");
                List<Asset> assets = new ArrayList<>(); Set<String> assetIds = new HashSet<>();
                if (!page.path("attachments").isArray()) throw invalid("缺少附件映射数组");
                for (JsonNode asset : page.path("attachments")) {
                    String assetPath = safePath(text(asset, "path")), assetId = text(asset, "id");
                    if (pagePaths.contains(fold(assetPath)) || fold(assetPath).equals("manifest.json")) throw invalid("附件与页面或清单路径冲突");
                    if (!assetIds.add(assetId)) throw invalid("页面附件ID重复");
                    byte[] bytes = requireEntry(entries, assetPath);
                    if (bytes.length > MAX_ATTACHMENT || !hash(bytes).equals(text(asset, "contentHash"))
                            || !asset.path("byteLength").isIntegralNumber() || !asset.path("byteLength").canConvertToLong() || asset.path("byteLength").asLong() != bytes.length) throw invalid("附件长度或hash与清单不匹配");
                    used.add(assetPath);
                    assets.add(new Asset(assetId, assetPath, fileName(text(asset, "fileName")), mediaType(text(asset, "mediaType")), bytes));
                }
                pages.add(new Page(path, id, revision.longValue(), title, markdownBody(body), assets));
            }
            requirePages(pages);
            if (!used.equals(entries.keySet())) throw invalid("内容包存在清单之外的文件");
            List<String> warnings = new ArrayList<>();
            if (manifest.has("warnings")) {
                if (!manifest.path("warnings").isArray()) throw invalid("清单warnings必须是文本数组");
                for (JsonNode warning : manifest.path("warnings")) {
                    if (!warning.isTextual()) throw invalid("清单warnings必须是文本数组");
                    warnings.add(warning.textValue());
                }
            }
            warnings = checkedWarnings(warnings);
            warnings.add("内容包仅包含选定版本，不保留全部ACL、作者或历史版本。");
            return new Bundle(pages, warnings, total);
        } catch (IOException failure) { throw invalid("内容包清单不是有效的唯一键JSON"); }
    }

    private static Bundle plain(Map<String, byte[]> entries, long total) {
        List<Page> pages = new ArrayList<>(); Set<String> used = new HashSet<>(); Set<String> warnings = new LinkedHashSet<>();
        for (var entry : entries.entrySet()) {
            if (!entry.getKey().toLowerCase(Locale.ROOT).endsWith(".md")) continue;
            String body = markdownBody(entry.getValue()); List<Asset> assets = new ArrayList<>(); Set<String> assetPaths = new HashSet<>();
            for (var link : MarkdownTransfer.destinations(body)) {
                String target = resolve(entry.getKey(), link.value());
                if (target == null) continue;
                if (target.toLowerCase(Locale.ROOT).endsWith(".md")) {
                    if (!entries.containsKey(target)) warning(warnings, entry.getKey() + "：未携带本地页面 " + target);
                    continue;
                }
                byte[] bytes = entries.get(target);
                if (bytes == null) { warning(warnings, entry.getKey() + "：未携带本地链接目标 " + target); continue; }
                if (bytes.length > MAX_ATTACHMENT) throw invalid("附件超过32MiB");
                if (assetPaths.add(target)) assets.add(new Asset(target, target, target.substring(target.lastIndexOf('/') + 1), "application/octet-stream", bytes));
                used.add(target);
                if (link.image()) warning(warnings, entry.getKey() + "：图片将转换为安全附件下载链接，不内嵌执行。");
            }
            String file = entry.getKey().substring(entry.getKey().lastIndexOf('/') + 1);
            pages.add(new Page(entry.getKey(), entry.getKey(), null, title(file.substring(0, file.length() - 3)), body, assets));
            used.add(entry.getKey());
        }
        requirePages(pages);
        long ignored = entries.keySet().stream().filter(path -> !used.contains(path)).count();
        if (ignored > 0) warning(warnings, "有" + ignored + "个未被Markdown引用的文件不导入。");
        warning(warnings, "只创建新页；不导入历史、ACL或原作者身份。");
        return new Bundle(pages, List.copyOf(warnings), total);
    }

    /** Exact body bytes and relative file mapping; the caller fixes authorized versions first. */
    public static byte[] write(List<Page> pages) {
        return write(pages, List.of());
    }
    public static byte[] write(List<Page> pages, List<String> warnings) {
        requirePages(pages);
        Map<String, byte[]> files = new LinkedHashMap<>(); List<Map<String, Object>> manifestPages = new ArrayList<>();
        Set<String> pageIds = new HashSet<>(), pagePaths = new HashSet<>();
        for (Page page : pages) {
            if (page == null || page.revision() == null || page.revision() <= 0) throw invalid("产品导出必须绑定页面的正整数revision");
            String path = safePath(page.path());
            if (!path.toLowerCase(Locale.ROOT).endsWith(".md")) throw invalid("页面映射必须是Markdown路径");
            unique(pagePaths, path);
            if (!pageIds.add(required(page.sourceItemId(), "页面ID"))) throw invalid("导出页面ID重复");
        }
        for (Page page : pages) {
            byte[] body = encode(page.body()); markdownBody(body); put(files, page.path(), body);
            List<Map<String, Object>> assets = new ArrayList<>();
            Set<String> assetIds = new HashSet<>();
            for (Asset asset : page.assets()) {
                String path = safePath(asset.path()); byte[] bytes = asset.bytes();
                if (pagePaths.contains(fold(path)) || fold(path).equals("manifest.json")) throw invalid("附件与页面或清单路径冲突");
                if (bytes.length > MAX_ATTACHMENT) throw invalid("附件超过32MiB");
                if (!assetIds.add(required(asset.sourceId(), "附件ID"))) throw invalid("页面附件ID重复");
                put(files, path, bytes);
                assets.add(Map.of("id", asset.sourceId(), "path", path, "fileName", fileName(asset.fileName()), "mediaType", mediaType(asset.mediaType()), "contentHash", hash(bytes), "byteLength", bytes.length));
            }
            manifestPages.add(Map.of("path", safePath(page.path()), "itemId", page.sourceItemId(), "revision", page.revision(), "title", title(page.title()), "bodyHash", hash(body), "attachments", assets));
        }
        try {
            byte[] manifest = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(Map.of("format", FORMAT, "pages", manifestPages, "warnings", checkedWarnings(warnings)));
            if (manifest.length > MAX_MANIFEST) throw invalid("清单超过2MiB");
            put(files, "manifest.json", manifest);
            if (files.size() > MAX_ENTRIES || files.values().stream().mapToLong(b -> b.length).sum() > MAX_TOTAL) throw invalid("导出内容超过批次上限");
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(result, StandardCharsets.UTF_8)) {
                for (var entry : files.entrySet()) { ZipEntry file = new ZipEntry(entry.getKey()); file.setTime(0); zip.putNextEntry(file); zip.write(entry.getValue()); zip.closeEntry(); }
            }
            if (result.size() > MAX_ARCHIVE) throw invalid("ZIP导出超过52MiB");
            return result.toByteArray();
        } catch (IOException failure) { throw new IllegalStateException("无法生成内容包", failure); }
    }

    public static String safePath(String value) {
        if (value == null || value.isBlank() || value.length() > 512 || value.startsWith("/") || value.startsWith("\\") || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0) throw invalid("不安全的ZIP路径");
        String path = Normalizer.normalize(value, Normalizer.Form.NFC);
        if (path.chars().anyMatch(ch -> Character.isISOControl(ch))) throw invalid("ZIP路径包含控制符");
        String withoutTrailing = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        for (String segment : withoutTrailing.split("/", -1)) if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.endsWith(".") || segment.endsWith(" ")) throw invalid("ZIP路径包含越界或歧义片段");
        return withoutTrailing;
    }
    public static String resolve(String pagePath, String href) {
        try {
            pagePath = safePath(pagePath);
            if (href == null || href.chars().anyMatch(Character::isISOControl)) return null;
            URI uri = new URI(href.replace(" ", "%20"));
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getQuery() != null || uri.getPath() == null || uri.getPath().isEmpty() || uri.getPath().startsWith("/")) return null;
            String joined = (pagePath.contains("/") ? pagePath.substring(0, pagePath.lastIndexOf('/') + 1) : "") + uri.getPath();
            List<String> segments = new ArrayList<>();
            for (String part : joined.split("/")) {
                if (part.isEmpty() || part.equals(".")) continue;
                if (part.equals("..")) { if (segments.isEmpty()) return null; segments.remove(segments.size() - 1); }
                else segments.add(part);
            }
            return safePath(String.join("/", segments));
        } catch (Exception ignored) { return null; }
    }
    public static String hash(byte[] bytes) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String markdownBody(byte[] bytes) {
        if (bytes.length > 1_048_576) throw invalid("单页Markdown超过1MiB");
        String body = utf8(bytes);
        if (body.length() > 500_000) throw invalid("单页Markdown超过500000字符");
        return body;
    }
    private static String utf8(byte[] bytes) {
        try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw invalid("文件必须是有效UTF-8"); }
    }
    private static byte[] encode(String body) {
        if (body == null) throw invalid("Markdown正文缺失");
        try {
            ByteBuffer buffer = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(body));
            byte[] bytes = new byte[buffer.remaining()]; buffer.get(bytes); return bytes;
        } catch (java.nio.charset.CharacterCodingException malformed) { throw invalid("Markdown包含无效Unicode字符"); }
    }
    private static String title(String title) { if (title == null || title.isBlank() || title.length() > 512) throw invalid("页面标题无效"); return title; }
    private static void requirePages(List<Page> pages) { if (pages == null || pages.isEmpty() || pages.size() > MAX_PAGES) throw invalid("批次必须包含1至100页"); }
    private static String text(JsonNode node, String field) { JsonNode value = node.path(field); if (!value.isTextual() || value.asText().isBlank()) throw invalid("清单字段无效：" + field); return value.asText(); }
    private static String required(String value, String field) { if (value == null || value.isBlank() || value.length() > 512 || value.chars().anyMatch(Character::isISOControl)) throw invalid(field + "无效"); return value; }
    private static String fileName(String value) { required(value, "附件文件名"); if (value.length() > 255 || value.contains("/") || value.contains("\\") || value.contains(":")) throw invalid("附件文件名无效"); return value; }
    private static String mediaType(String value) { required(value, "附件媒体类型"); if (!value.matches("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")) throw invalid("附件媒体类型无效"); return value; }
    private static List<String> checkedWarnings(List<String> warnings) {
        if (warnings == null || warnings.size() > MAX_WARNINGS) throw invalid("内容包warnings超过1000项");
        List<String> result = new ArrayList<>();
        for (String warning : warnings) {
            if (warning == null || warning.isBlank() || warning.length() > 1024) throw invalid("内容包warning必须是1至1024字符的文本");
            result.add(warning);
        }
        return result;
    }
    private static void warning(Set<String> warnings, String message) {
        if (warnings.add(message) && warnings.size() > MAX_WARNINGS) throw invalid("预检警告超过1000项，请缩小批次或修复悬空链接后重试");
    }
    private static byte[] requireEntry(Map<String, byte[]> entries, String path) { byte[] value = entries.get(path); if (value == null) throw invalid("清单文件缺失：" + path); return value; }
    private static String fold(String path) { return Normalizer.normalize(path, Normalizer.Form.NFC).toLowerCase(Locale.ROOT); }
    private static void unique(Set<String> names, String path) { if (!names.add(fold(path))) throw invalid("ZIP存在重复或规范化冲突条目"); }
    private static void put(Map<String, byte[]> files, String path, byte[] bytes) {
        path = safePath(path);
        for (String previous : files.keySet()) {
            if (fold(previous).equals(fold(path)) && !previous.equals(path)) throw invalid("导出路径存在规范化冲突");
            if (fold(previous).startsWith(fold(path) + "/") || fold(path).startsWith(fold(previous) + "/")) throw invalid("导出文件与目录路径冲突");
        }
        byte[] previous = files.putIfAbsent(path, bytes);
        if (previous != null && !Arrays.equals(previous, bytes)) throw invalid("导出路径冲突");
        if (files.size() > MAX_ENTRIES || files.values().stream().mapToLong(value -> value.length).sum() > MAX_TOTAL) throw invalid("导出内容超过批次上限");
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }

    /** JDK streams expose no Unix mode; inspect bounded central metadata before reading entries. ZIP64 is intentionally unsupported. */
    private static Map<String, CentralEntry> validateCentralDirectory(byte[] zip) {
        if (zip.length < 22) throw invalid("不是完整ZIP文件");
        int end = -1;
        for (int i = zip.length - 22; i >= Math.max(0, zip.length - 65_557); i--) if (u32(zip, i) == 0x06054b50L && i + 22 + u16(zip, i + 20) == zip.length) { end = i; break; }
        if (end < 0 || u16(zip, end + 4) != 0 || u16(zip, end + 6) != 0) throw invalid("不支持分卷或不完整ZIP");
        int count = u16(zip, end + 10);
        long size = u32(zip, end + 12), offset = u32(zip, end + 16);
        if (count < 1 || count > MAX_ENTRIES || count != u16(zip, end + 8) || size == 0xffffffffL || offset == 0xffffffffL || offset + size != end) throw invalid("ZIP目录数量或结构超限");
        Map<String, CentralEntry> entries = new LinkedHashMap<>(); int position = (int) offset;
        for (int index = 0; index < count; index++) {
            if (position + 46 > end || u32(zip, position) != 0x02014b50L) throw invalid("ZIP中央目录损坏");
            int flags = u16(zip, position + 8), method = u16(zip, position + 10), nameLength = u16(zip, position + 28), extra = u16(zip, position + 30), comment = u16(zip, position + 32);
            long attributes = u32(zip, position + 38), compressed = u32(zip, position + 20), expanded = u32(zip, position + 24), local = u32(zip, position + 42);
            long type = (attributes >>> 16) & 0170000;
            if ((flags & ~(0x800 | 0x8 | 0x6)) != 0 || (method != 0 && method != 8)
                    || (type != 0 && type != 0100000 && type != 0040000) || (attributes & 0x400) != 0 || u16(zip, position + 34) != 0) throw invalid("ZIP加密、符号链接、重解析属性或压缩方法不支持");
            if (compressed == 0xffffffffL || expanded == 0xffffffffL || local == 0xffffffffL) throw invalid("不支持ZIP64条目");
            int next = position + 46 + nameLength + extra + comment;
            if (next > end || nameLength < 1) throw invalid("ZIP条目边界损坏");
            String rawName = utf8(Arrays.copyOfRange(zip, position + 46, position + 46 + nameLength));
            String name = safePath(rawName); boolean directory = rawName.endsWith("/");
            if (!directory && (type == 0040000 || (attributes & 0x10) != 0)) throw invalid("ZIP目录属性与名称不一致");
            validateExtra(zip, position + 46 + nameLength, extra);
            CentralEntry entry = new CentralEntry(name, rawName, directory, flags, method, u32(zip, position + 16), compressed, expanded, local);
            if (entries.putIfAbsent(fold(name), entry) != null) throw invalid("ZIP存在重复或规范化冲突条目");
            position = next;
        }
        if (position != end) throw invalid("ZIP中央目录长度不匹配");
        List<CentralEntry> ordered = entries.values().stream().sorted(Comparator.comparingLong(CentralEntry::offset)).toList();
        long expectedOffset = 0;
        for (CentralEntry entry : ordered) {
            if (entry.offset != expectedOffset) throw invalid("ZIP本地条目位置重复或有未列出的内容");
            expectedOffset = validateLocal(zip, entry, (int) offset);
            String parent = entry.name;
            while (parent.contains("/")) {
                parent = parent.substring(0, parent.lastIndexOf('/'));
                CentralEntry ancestor = entries.get(fold(parent));
                if (ancestor != null && !ancestor.directory) throw invalid("ZIP文件与目录路径冲突");
            }
        }
        if (expectedOffset != offset) throw invalid("ZIP本地内容与中央目录边界不一致");
        return entries;
    }
    private static long validateLocal(byte[] zip, CentralEntry entry, int centralOffset) {
        if (entry.offset < 0 || entry.offset + 30 > centralOffset) throw invalid("ZIP本地条目边界损坏");
        int position = (int) entry.offset;
        if (u32(zip, position) != 0x04034b50L || u16(zip, position + 6) != entry.flags || u16(zip, position + 8) != entry.method) throw invalid("ZIP本地头与中央目录不一致");
        int name = u16(zip, position + 26), extra = u16(zip, position + 28);
        long data = entry.offset + 30 + name + extra, end = data + entry.compressed;
        if (end > centralOffset || name < 1) throw invalid("ZIP压缩内容越界");
        if (!entry.rawName.equals(utf8(Arrays.copyOfRange(zip, position + 30, position + 30 + name)))) throw invalid("ZIP本地名称与中央目录不一致");
        validateExtra(zip, position + 30 + name, extra);
        boolean descriptor = (entry.flags & 8) != 0;
        long crc = u32(zip, position + 14), compressed = u32(zip, position + 18), expanded = u32(zip, position + 22);
        if (descriptor ? (crc != 0 && crc != entry.crc) || (compressed != 0 && compressed != entry.compressed) || (expanded != 0 && expanded != entry.expanded)
                : crc != entry.crc || compressed != entry.compressed || expanded != entry.expanded) throw invalid("ZIP本地CRC或长度与中央目录不一致");
        if (descriptor) {
            if (end + 12 > centralOffset) throw invalid("ZIP数据描述符缺失");
            int descriptorAt = (int) end;
            if (u32(zip, descriptorAt) == 0x08074b50L) descriptorAt += 4;
            if (descriptorAt + 12 > centralOffset || u32(zip, descriptorAt) != entry.crc
                    || u32(zip, descriptorAt + 4) != entry.compressed || u32(zip, descriptorAt + 8) != entry.expanded) throw invalid("ZIP数据描述符与中央目录不一致");
            end = descriptorAt + 12L;
        }
        return end;
    }
    private static void validateExtra(byte[] bytes, int offset, int length) {
        int end = offset + length;
        for (int at = offset; at < end;) {
            if (at + 4 > end) throw invalid("ZIP扩展元数据损坏");
            int id = u16(bytes, at), size = u16(bytes, at + 2);
            if (id == 1 || id == 0x7075) throw invalid("不支持ZIP64或备用路径名称");
            at += 4 + size;
            if (at > end) throw invalid("ZIP扩展元数据越界");
        }
    }
    private record CentralEntry(String name, String rawName, boolean directory, int flags, int method, long crc,
                                long compressed, long expanded, long offset) { }
    private static int u16(byte[] bytes, int offset) { return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8); }
    private static long u32(byte[] bytes, int offset) { return Integer.toUnsignedLong(u16(bytes, offset) | (u16(bytes, offset + 2) << 16)); }
}
