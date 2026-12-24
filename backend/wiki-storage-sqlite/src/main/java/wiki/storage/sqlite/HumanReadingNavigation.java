package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import wiki.storage.sqlite.HumanPageRepository.PageView;
import wiki.storage.sqlite.HumanPageRepository.Scope;

/** Read projections only. Source identity comes from service-owned bindings, not authored JSON. */
final class HumanReadingNavigation {
    private static final String MIRROR_JOIN = " LEFT JOIN source_mirrors m ON m.item_id=i.item_id AND m.namespace_id=i.namespace_id ";
    private static final String SOURCE_TAGS = ExplicitFrontmatterTags.projection("m.extraction_json", "m.source_hash");
    private static final String CURRENT_SOURCE_TAGS = "CASE WHEN m.head_etag=h.head_etag AND m.state='ACTIVE' AND m.extraction_status='MARKDOWN' THEN " + SOURCE_TAGS + " END";
    private static final String SOURCE_COLUMNS = "m.source_id,m.vault_key,m.relative_path,m.source_hash,m.state,m.extraction_status,m.head_etag,m.updated_at,m.source_updated_at,m.extraction_json," + SOURCE_TAGS;
    private HumanReadingNavigation() { }

    static Map<String, Object> overview(Connection c, Scope scope, String from, String readable, String bodySql,
                                        int offset, int limit, String vaultId, String pathPrefix, String tag) throws SQLException {
        optional(vaultId, 64); optional(pathPrefix, 1024); optional(tag, 80);
        if (pathPrefix != null && (pathPrefix.startsWith("/") || pathPrefix.contains("\\") || pathPrefix.contains(":")))
            throw new IllegalArgumentException("invalid source directory");
        String tail = " AND h.valid_to_commit_seq IS NULL";
        List<Object> parameters = new ArrayList<>(List.of(scope.vaultId(), scope.namespaceId(), scope.ownerSubject()));
        if (vaultId != null) { tail += " AND m.vault_key=?"; parameters.add(vaultId); }
        if (pathPrefix != null && !pathPrefix.isEmpty()) {
            tail += " AND (m.relative_path=? OR substr(m.relative_path,1,length(?)+1)=?||'/')";
            parameters.add(pathPrefix); parameters.add(pathPrefix); parameters.add(pathPrefix);
        }
        // Bound the projected text. Exact tag filtering happens before count/pagination, in this same read transaction.
        String sql = "SELECT i.item_id,r.revision_id,r.revision,r.content_hash,h.head_etag,"
                + "json_extract(p.payload_json,'$.title'),substr(" + bodySql + ",1,8192),r.created_at," + SOURCE_COLUMNS
                + from + MIRROR_JOIN + "WHERE " + readable + tail + " ORDER BY h.commit_seq DESC,i.item_id";
        List<Map<String, Object>> entries = new ArrayList<>();
        Map<String, Integer> tags = new TreeMap<>();
        Map<String, Map<String, Object>> projects = new TreeMap<>();
        long total = 0;
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            bind(statement, parameters); statement.setQueryTimeout(5);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Map<String,Object> bound = source(rows, 9, rows.getString(5));
                    List<String> explicitTags = tags(rows.getString(7), bound);
                    for (String value : explicitTags) tags.merge(value, 1, Integer::sum);
                    String sourceVault = rows.getString(10), path = rows.getString(11);
                    if (sourceVault != null && path != null && path.contains("/")) {
                        String directory = path.substring(0, path.indexOf('/'));
                        projects.putIfAbsent(sourceVault + "\n" + directory, Map.of("label", directory,
                                "vaultId", sourceVault, "pathPrefix", directory, "provenance", "SOURCE_DIRECTORY"));
                    }
                    if (tag != null && !explicitTags.contains(tag)) continue;
                    if (total++ < offset || entries.size() >= limit) continue;
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("itemId", rows.getString(1)); entry.put("title", rows.getString(6));
                    entry.put("revisionRef", Map.of("kind", "page", "id", rows.getString(2), "revision", rows.getLong(3), "contentHash", rows.getString(4)));
                    entry.put("headEtag", rows.getString(5)); entry.put("excerpt", excerpt(rows.getString(7), 240));
                    entry.put("updatedAt", rows.getString(8)); entry.put("tags", explicitTags);
                    entry.putAll(bound);
                    entries.add(entry);
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("entries", entries); result.put("total", total); result.put("offset", offset);
        result.put("nextOffset", offset + entries.size()); result.put("hasMore", offset + entries.size() < total);
        result.put("readCommitSeq", SqliteWikiStore.currentCommit(c)); result.put("consistency", "LIVE_PAGE_USE_EXACT_REFS");
        result.put("facets", Map.of("tags", tags.entrySet().stream().map(e -> Map.of("name", e.getKey(), "count", e.getValue(), "provenance", "EXPLICIT_FRONTMATTER")).toList(),
                "projects", new ArrayList<>(projects.values()), "scope", "VISIBLE_VAULT_AND_PATH_BEFORE_TAG_FILTER"));
        return result;
    }

    static Map<String, Object> context(Connection c, Scope scope, String from, String readable, String bodySql, PageView exact) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("itemId", exact.itemId()); result.put("revision", exact.revision());
        Map<String, Object> boundSource = null;
        try (PreparedStatement statement = c.prepareStatement("SELECT " + SOURCE_COLUMNS
                + " FROM source_mirrors m WHERE m.namespace_id=? AND m.item_id=? AND m.head_etag=?"
                + " AND EXISTS(SELECT 1 FROM heads h WHERE h.item_id=m.item_id AND h.branch='main' AND h.valid_to_commit_seq IS NULL AND h.head_etag=m.head_etag)")) {
            bind(statement, List.of(scope.namespaceId(), exact.itemId(), exact.headEtag()));
            try (ResultSet rows = statement.executeQuery()) { if (rows.next()) boundSource = source(rows, 1, exact.headEtag()); }
        }
        boolean historical = false;
        if (boundSource == null) { boundSource = historicalSource(c, scope, exact); historical = boundSource != null; }
        List<String> selectedTags = tags(exact.body(), boundSource);
        result.put("tags", selectedTags);
        result.put("source", boundSource);
        result.put("sourceStatus", boundSource == null ? "NO_EXACT_REVISION_SOURCE_BINDING" : historical ? "EXACT_HISTORICAL_RECEIPT" : "EXACT_MIRROR_BINDING");
        String directory = boundSource == null ? null : parent((String) boundSource.get("relativePath"));
        Set<String> outgoing = new LinkedHashSet<>(MarkdownPageLinks.targets(exact.body()));
        Set<String> paragraphs = paragraphs(exact.body());
        Set<String> exactTags = new LinkedHashSet<>(selectedTags);
        List<Related> related = new ArrayList<>();
        String sql = "SELECT i.item_id,json_extract(p.payload_json,'$.title'),r.revision," + bodySql
                + ",m.vault_key,m.relative_path,EXISTS(SELECT 1 FROM page_links l WHERE l.source_item_id=i.item_id "
                + "AND l.source_revision_id=r.revision_id AND l.source_revision=r.revision AND l.source_content_hash=r.content_hash AND l.target_item_id=?)," + CURRENT_SOURCE_TAGS
                + from + MIRROR_JOIN + "WHERE " + readable + " AND h.valid_to_commit_seq IS NULL AND i.item_id<>? ORDER BY h.commit_seq DESC,i.item_id";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            bind(statement, List.of(exact.itemId(), scope.vaultId(), scope.namespaceId(), scope.ownerSubject(), exact.itemId()));
            statement.setQueryTimeout(5);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1), body = rows.getString(4), reason = null, evidence = null;
                    int rank = 5;
                    if (outgoing.contains(id) || rows.getBoolean(7)) {
                        reason = "EXPLICIT_LINK"; evidence = outgoing.contains(id) ? "选定修订正文中的页面链接" : "相关页当前修订链接到本页"; rank = 0;
                    } else if (!exact.body().isBlank() && exact.body().equals(body)) {
                        reason = "BODY_IDENTICAL"; evidence = "完整正文逐字符相同；未合并或删除"; rank = 1;
                    } else {
                        String sameParagraph = paragraphs(body).stream().filter(paragraphs::contains).findFirst().orElse(null);
                        if (sameParagraph != null) { reason = "PARAGRAPH_IDENTICAL"; evidence = excerpt(sameParagraph, 160); rank = 2; }
                        else {
                            List<String> sharedTags = ExplicitFrontmatterTags.combine(body, ExplicitFrontmatterTags.projected(rows.getString(8))).stream().filter(exactTags::contains).sorted().toList();
                            if (!sharedTags.isEmpty()) {
                                reason = "TOPIC_SIMILAR"; rank = 3;
                                evidence = "自动关联（共同显式标签，非正文重复）：" + String.join("、", sharedTags.stream().map(tag -> "#" + tag).toList());
                            } else if (directory != null && Objects.equals(boundSource.get("vaultId"), rows.getString(5)) && directory.equals(parent(rows.getString(6)))) {
                                reason = "SAME_DIRECTORY"; evidence = directory.isEmpty() ? "来源库根目录" : directory; rank = 4;
                            }
                        }
                    }
                    if (reason != null) {
                        related.add(new Related(id, rows.getString(2), rows.getLong(3), reason, evidence, rank));
                        related.sort(Comparator.comparingInt(Related::rank).thenComparing(Related::itemId));
                        if (related.size() > 12) related.remove(related.size() - 1);
                    }
                }
            }
        }
        result.put("related", related.stream().map(Related::wire).toList());
        result.put("relatedConsistency", "SELECTED_REVISION_VS_VISIBLE_CURRENT_PAGES");
        result.put("relatedLimit", 12); result.put("readCommitSeq", SqliteWikiStore.currentCommit(c));
        return result;
    }

    private static Map<String, Object> source(ResultSet rows, int first, String head) throws SQLException {
        Map<String, Object> source = new LinkedHashMap<>();
        String[] names = {"sourceId", "vaultId", "relativePath", "sourceHash", "sourceState", "extractionStatus", "mirrorHeadEtag", "lastSyncedAt"};
        for (int i = 0; i < names.length; i++) source.put(names[i], rows.getString(first + i));
        source.put("vaultName", rows.getString(first + 1)); // A stable source key, not a guessed display name.
        source.put("sourceUpdatedAt", rows.getString(first + 8));
        source.put("derivationJson", rows.getString(first + 9));
        source.put("mirrorState", rows.getString(first) == null ? "UNBOUND" : Objects.equals(head, rows.getString(first + 6)) ? "SYNCED" : "WIKI_HEAD_CHANGED");
        source.put("explicitTags", "SYNCED".equals(source.get("mirrorState")) && "ACTIVE".equals(source.get("sourceState")) && "MARKDOWN".equals(source.get("extractionStatus"))
                ? ExplicitFrontmatterTags.projected(rows.getString(first + 10)) : List.of());
        return source;
    }

    /** Authored source JSON alone is not evidence: require the successful source-publication receipt and exact immutable hash. */
    private static Map<String, Object> historicalSource(Connection c, Scope scope, PageView exact) throws SQLException {
        String sql = "SELECT m.source_id,m.vault_key,m.relative_path,json_extract(p.payload_json,'$.source.sourceHash'),"
                + "json_extract(p.payload_json,'$.source.state'),json_extract(p.payload_json,'$.source.extractionStatus'),h.head_etag,r.created_at,"
                + "json_extract(p.payload_json,'$.source.sourceUpdatedAt'),json_extract(p.payload_json,'$.source.derivation'),"
                + ExplicitFrontmatterTags.projection("json_extract(p.payload_json,'$.source.derivation')", "json_extract(p.payload_json,'$.source.sourceHash')")
                + " FROM heads h JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision AND r.content_hash=h.content_hash"
                + " JOIN page_revisions p ON p.kind=r.kind AND p.page_id=r.revision_id AND p.revision=r.revision"
                + " JOIN source_mirrors m ON m.item_id=r.item_id AND m.namespace_id=r.namespace_id"
                + " WHERE r.namespace_id=? AND h.item_id=? AND h.branch='main' AND h.head_etag=? AND r.kind='PAGE' AND r.revision=? AND r.content_hash=?"
                + " AND json_extract(p.payload_json,'$.source.sourceId')=m.source_id AND json_extract(p.payload_json,'$.source.vaultId')=m.vault_key"
                + " AND json_extract(p.payload_json,'$.source.relativePath')=m.relative_path"
                + " AND EXISTS(SELECT 1 FROM operations o WHERE o.vault_id=? AND o.route=? AND o.completion_status='COMPLETED'"
                + " AND json_extract(o.response_json,'$.status') IN ('SYNCED','SOURCE_REMOVED_HISTORY_RETAINED')"
                + " AND json_extract(o.response_json,'$.itemId')=h.item_id AND json_extract(o.response_json,'$.sourceId')=m.source_id"
                + " AND json_extract(o.response_json,'$.headEtag')=h.head_etag AND json_extract(o.response_json,'$.revisionRef.kind')='page'"
                + " AND json_extract(o.response_json,'$.revisionRef.id')=r.revision_id AND json_extract(o.response_json,'$.revisionRef.revision')=r.revision"
                + " AND json_extract(o.response_json,'$.revisionRef.contentHash')=r.content_hash) LIMIT 1";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setQueryTimeout(3);
            bind(statement, List.of(scope.namespaceId(), exact.itemId(), exact.headEtag(), exact.revision(), exact.contentHash(), scope.vaultId(), SourceMirrorRepository.ROUTE));
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                Map<String, Object> result = source(rows, 1, exact.headEtag()); result.put("mirrorState", "HISTORICAL_SYNC"); return result;
            }
        }
    }

    /** Conservative bounded YAML subset: only an explicit frontmatter tags scalar/list; never inferred prose tags. */
    static List<String> tags(String body) {
        return ExplicitFrontmatterTags.parse(body);
    }
    @SuppressWarnings("unchecked") private static List<String> tags(String body, Map<String,Object> source) {
        return ExplicitFrontmatterTags.combine(body, source == null ? List.of() : (List<String>) source.get("explicitTags"));
    }
    private static Set<String> paragraphs(String body) {
        Set<String> result = new LinkedHashSet<>();
        if (body == null) return result;
        for (String block : body.replace("\r\n", "\n").split("\n[ \\t]*\n")) {
            String value = block.strip();
            if (value.length() >= 80 && value.length() <= 8192 && result.size() < 128) result.add(value);
        }
        return result;
    }
    private static String parent(String path) { return path == null ? null : path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : ""; }
    private static String excerpt(String value, int max) {
        if (value == null) return "";
        int count = value.codePointCount(0, value.length());
        return value.substring(0, value.offsetByCodePoints(0, Math.min(max, count))).replaceAll("\\s+", " ").strip() + (count > max ? "…" : "");
    }
    private static void optional(String value, int max) { if (value != null && (value.length() > max || value.chars().anyMatch(Character::isISOControl))) throw new IllegalArgumentException("invalid navigation filter"); }
    private static void bind(PreparedStatement statement, List<?> values) throws SQLException { for (int i = 0; i < values.size(); i++) statement.setObject(i + 1, values.get(i)); }
    private record Related(String itemId, String title, long revision, String reason, String evidence, int rank) {
        Map<String, Object> wire() { return Map.of("itemId", itemId, "title", title, "revision", revision, "reason", reason, "evidence", evidence); }
    }
}
