package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import wiki.core.model.KnowledgeStatuses;
import wiki.core.model.LifecycleStatus;
import wiki.core.model.OperationReceipt.CompletionStatus;
import wiki.core.model.PageRevision;
import wiki.core.model.ReviewStatus;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.model.SourceAvailability;
import wiki.core.model.SupportStatus;
import wiki.core.proposal.ProposalContentHash;

/**
 * A service-only owner command for the published main branch of Pages. Scope is
 * constructed from the authenticated local-human session, never request JSON.
 * Claim, immutable revision, CAS, receipt, audit and outbox share one connection
 * and one transaction. Browser preview/confirmation and session checks belong
 * to the HTTP boundary; neither an Agent bearer nor an arbitrary scope is accepted there.
 */
public final class HumanPageRepository {
    public static final String ROUTE = "human.save-page/1";
    private static final int MAX_BODY = 1_048_576;
    // Agent publications may carry markdown; project only, never rewrite their hash-bound payload.
    static final String BODY_SQL = "CASE WHEN json_type(p.payload_json,'$.body')='text' "
            + "THEN json_extract(p.payload_json,'$.body') WHEN json_type(p.payload_json,'$.markdown')='text' "
            + "THEN json_extract(p.payload_json,'$.markdown') END";
    private static final String COLUMNS = "i.item_id,i.canonical_key,json_extract(p.payload_json,'$.title') title,"
            + BODY_SQL + " body,r.revision,h.head_etag,r.content_hash,r.created_at,"
            + "r.revision_id,p.payload_json";
    static final String FROM = " FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id "
            + "JOIN namespaces n ON n.namespace_id=i.namespace_id JOIN vaults v ON v.vault_id=n.vault_id "
            + "JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision "
            + "AND r.item_id=i.item_id AND r.namespace_id=i.namespace_id AND r.content_hash=h.content_hash "
            + "JOIN page_revisions p ON p.kind=r.kind AND p.page_id=r.revision_id AND p.revision=r.revision ";
    static final String SCOPE = "v.vault_id=? AND n.namespace_id=? AND v.owner_subject=? "
            + "AND v.lifecycle='ACTIVE' AND n.lifecycle='ACTIVE' AND h.branch='main' AND r.kind='PAGE' AND " + visible("r");
    private final SqliteWikiStore store;
    private final Clock clock;

    HumanPageRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }

    /** Exact owner binding; this is not a claim that the service SID authenticates a browser. */
    public record Scope(String vaultId, String namespaceId, String principal, String ownerSubject) {
        public Scope {
            required(vaultId, "vaultId", 512); required(namespaceId, "namespaceId", 512);
            required(ownerSubject, "ownerSubject", 512);
            if (!("human:" + ownerSubject).equals(principal)) throw new ScopeDeniedException();
        }
    }
    public record PageView(String itemId, String key, String title, String body, long revision,
                           String headEtag, String contentHash, String updatedAt) { }
    public record SaveCommand(String commandId, String itemId, String expectedHeadEtag,
                              String title, String body, String targetHash, List<PageAttachmentRepository.Attachment> attachments) {
        public SaveCommand(String commandId, String itemId, String expectedHeadEtag, String title, String body, String targetHash) {
            this(commandId, itemId, expectedHeadEtag, title, body, targetHash, List.of());
        }
        public SaveCommand {
            attachments = List.copyOf(attachments);
            required(commandId, "commandId", 160); required(itemId, "itemId", 160);
            if (expectedHeadEtag != null) required(expectedHeadEtag, "expectedHeadEtag", 512);
            required(title, "title", 512);
            if (body == null || body.length() > MAX_BODY) throw new IllegalArgumentException("invalid body length");
        }
    }
    public record SaveReceipt(String commandId, String status, PageView page, String message) { }

    /** Hash of every confirmed command semantic, not the resulting Page content hash. */
    public static String targetHash(SaveCommand command) {
        Map<String, Object> semantic = new LinkedHashMap<>();
        semantic.put("protocol", ROUTE); semantic.put("commandId", command.commandId());
        semantic.put("itemId", command.itemId()); semantic.put("branch", "main");
        semantic.put("expectedHeadEtag", command.expectedHeadEtag());
        semantic.put("title", command.title()); semantic.put("body", command.body());
        if (!command.attachments().isEmpty()) semantic.put("attachments", command.attachments().stream()
                .map(PageAttachmentRepository.Attachment::confirmationFields).toList());
        return ProposalContentHash.canonicalWireHash(semantic).value();
    }

    public List<PageView> list(Scope scope, int offset, int limit) {
        bounds(offset, limit);
        return inRead(scope, c -> pages(c, scope, " AND h.valid_to_commit_seq IS NULL "
                + "ORDER BY h.commit_seq DESC,i.item_id LIMIT ? OFFSET ?", limit, offset));
    }

    /** Owner-only browsing; filtering, count and exact references share one authorized read. */
    public Map<String, Object> overview(Scope scope, int offset, int limit, String vaultId, String pathPrefix, String tag) {
        bounds(offset, limit);
        return inRead(scope, c -> HumanReadingNavigation.overview(c, scope, FROM, SCOPE, BODY_SQL,
                offset, limit, vaultId, pathPrefix, tag));
    }

    /** Context belongs to the selected immutable revision, never silently to the latest revision. */
    public Map<String, Object> context(Scope scope, String itemId, Long revision) {
        required(itemId, "itemId", 160);
        if (revision != null && revision < 1) throw new IllegalArgumentException("revision must be positive");
        return inRead(scope, c -> {
            PageView exact = readInside(c, scope, itemId, revision, null).orElseThrow(PageUnavailableException::new);
            return HumanReadingNavigation.context(c, scope, FROM, SCOPE, BODY_SQL, exact);
        });
    }

    public Optional<PageView> read(Scope scope, String itemId, Long revision) {
        required(itemId, "itemId", 160);
        if (revision != null && revision < 1) throw new IllegalArgumentException("revision must be positive");
        return inRead(scope, c -> readInside(c, scope, itemId, revision, null));
    }

    public List<PageLinkRepository.LinkView> backlinks(Scope scope, String itemId, int offset, int limit) {
        return store.pageLinks().backlinks(scope, itemId, offset, limit);
    }

    /** Published history only; an unpublished Agent revision is never a human-readable draft. */
    public List<PageView> versions(Scope scope, String itemId) {
        required(itemId, "itemId", 160);
        return inRead(scope, c -> {
            if (readInside(c, scope, itemId, null, null).isEmpty()) return List.of();
            return pages(c, scope, " AND i.item_id=? ORDER BY h.commit_seq DESC LIMIT 200", itemId);
        });
    }

    /**
     * Bounded canonical substring fallback. It handles one/two Chinese characters
     * and unindexed fresh publications without depending on an FTS tokenizer or
     * watermark. Existing Agent FTS ranking is not changed. LIKE wildcards are literal.
     */
    public List<PageView> search(Scope scope, String query, int offset, int limit) {
        bounds(offset, limit);
        if (query == null || query.isBlank() || query.length() > 128) throw new IllegalArgumentException("query must contain 1-128 characters");
        String pattern = pattern(query);
        return inRead(scope, c -> pages(c, scope, " AND h.valid_to_commit_seq IS NULL AND " + LITERAL
                + " ORDER BY h.commit_seq DESC,i.item_id LIMIT ? OFFSET ?", pattern, pattern, pattern, limit, offset));
    }

    static final String LITERAL = "(i.canonical_key LIKE ? ESCAPE '\\' OR json_extract(p.payload_json,'$.title') LIKE ? ESCAPE '\\' "
                + "OR (" + BODY_SQL + ") LIKE ? ESCAPE '\\')";
    static String pattern(String query) {
        return "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    public Optional<SaveReceipt> receipt(Scope scope, String commandId) {
        required(commandId, "commandId", 160);
        return inRead(scope, c -> receiptInside(c, scope, commandId));
    }

    public SaveReceipt save(Scope scope, SaveCommand command) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                SaveReceipt result = saveInTransaction(c, scope, command);
                c.commit(); return result;
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(c, failure); throw failure;
            } finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("human page transaction failed", failure); }
    }

    /** Batch import seam. The caller owns the writer permit and the outer commit or rollback. */
    SaveReceipt saveInTransaction(Connection c, Scope scope, SaveCommand command) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("human publication requires an outer transaction");
        Objects.requireNonNull(scope); Objects.requireNonNull(command);
        String confirmed = targetHash(command);
        if (!confirmed.equals(command.targetHash())) throw new InvalidTargetHashException();
        String requestHash = ProposalContentHash.canonicalWireHash(Map.of("targetHash", confirmed,
                "vaultId", scope.vaultId(), "namespaceId", scope.namespaceId(), "ownerSubject", scope.ownerSubject())).value();
        OperationRepository operations = store.operations();
        OperationRepository.OperationKey operation = operationKey(scope, command.commandId());
        requireScope(c, scope);
        OperationRepository.ClaimResult claim = operations.claim(c, operation, requestHash);
        if (!claim.executionGranted()) {
            SaveReceipt replay = receiptInside(c, scope, command.commandId()).orElseGet(() ->
                    new SaveReceipt(command.commandId(), "PENDING", null, "保存结果仍待核实，请沿原命令查询收据。"));
            return replay;
        }
        // A current hidden/revoked or differently-scoped item cannot be resurrected by saving.
        Existing existing = existing(c, scope, command.itemId());
        SaveReceipt result;
        Savepoint publication = c.setSavepoint("human_page_publication");
        try {
            if (!Objects.equals(existing == null ? null : existing.page().headEtag(), command.expectedHeadEtag())) throw new HeadConflict();
            result = publish(c, scope, command, existing);
            c.releaseSavepoint(publication);
        } catch (HeadConflict conflict) {
            c.rollback(publication); c.releaseSavepoint(publication);
            result = new SaveReceipt(command.commandId(), "CONFLICTED", null, "已发布版本发生变化；草稿未覆盖，请重新查看差异。" );
            insertReceipt(c, scope, command, result.status(), null, null, null, null);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("commandId", command.commandId()); response.put("status", result.status());
        response.put("itemId", command.itemId()); response.put("targetHash", confirmed);
        if (result.page() != null) { response.put("revision", result.page().revision()); response.put("contentHash", result.page().contentHash()); }
        operations.complete(c, operation, requestHash, json(response),
                "SAVED".equals(result.status()) ? CompletionStatus.COMPLETED : CompletionStatus.FAILED,
                new OperationRepository.AuditDraft("human-audit-" + UUID.randomUUID(), command.commandId(), command.commandId(),
                        "human_page_publication", json(List.of(Map.of("itemId", command.itemId(), "namespaceId", scope.namespaceId()))), result.status()));
        return result;
    }

    private SaveReceipt publish(Connection c, Scope scope, SaveCommand command, Existing existing) throws SQLException {
        String pageId = existing == null ? command.itemId() : existing.revisionId();
        long revision = nextRevision(c, pageId);
        String key = existing == null ? "page/" + command.itemId() : existing.page().key();
        KnowledgeStatuses statuses = existing == null ? new KnowledgeStatuses(LifecycleStatus.ACTIVE,
                ReviewStatus.APPROVED, SupportStatus.INSUFFICIENT, SourceAvailability.AVAILABLE) : existing.statuses();
        List<RevisionRef> references = existing == null ? List.of() : existing.references();
        PageRevision page = new PageRevision(pageId, revision, command.title(), command.body(), references, statuses);
        Map<String, Object> payload = pagePayload(page);
        String contentHash = ProposalContentHash.canonicalWireHash(payload).value();
        long seq = SqliteWikiStore.nextCommit(c);
        String now = SqliteWikiStore.now(clock);
        if (existing == null) exec(c, "INSERT INTO knowledge_items(item_id,namespace_id,kind,canonical_key,locale,created_at) VALUES(?,?,'PAGE',?,'zh-CN',?)",
                command.itemId(), scope.namespaceId(), key, now);
        exec(c, "INSERT INTO revision_records(kind,revision_id,revision,item_id,namespace_id,content_hash,valid_from_commit_seq,created_at,created_by_principal,lifecycle,review_status,support_status) VALUES('PAGE',?,?,?,?,?,?,?,?,?,?,?)",
                pageId, revision, command.itemId(), scope.namespaceId(), contentHash, seq, now, scope.principal(),
                statuses.lifecycle().name(), statuses.review().name(), statuses.support().name());
        exec(c, "INSERT INTO page_revisions(kind,page_id,revision,payload_json) VALUES('PAGE',?,?,?)", pageId, revision, json(payload));
        if (existing != null) exec(c, "INSERT INTO revision_sources(revision_kind,revision_id,revision,source_id,source_revision) "
                + "SELECT 'PAGE',?,?,source_id,source_revision FROM revision_sources WHERE revision_kind='PAGE' AND revision_id=? AND revision=?",
                pageId, revision, pageId, existing.page().revision());
        exec(c, "INSERT INTO outbox_events(event_id,event_type,aggregate_kind,aggregate_id,aggregate_revision,payload_json,state,attempts,created_at) "
                + "VALUES(?,'REINDEX_REVISION','PAGE',?,?,'{}','PENDING',0,?)", "reindex:PAGE:" + pageId + ":" + revision, pageId, revision, now);
        // This is intentionally after all revision writes: a late CAS must undo every publication side effect.
        if (existing != null) {
            if (exec(c, "UPDATE heads SET valid_to_commit_seq=? WHERE item_id=? AND branch='main' AND head_etag=? AND valid_to_commit_seq IS NULL",
                    seq, command.itemId(), command.expectedHeadEtag()) != 1) throw new HeadConflict();
        } else {
            try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM heads WHERE item_id=? AND branch='main' AND valid_to_commit_seq IS NULL")) {
                s.setString(1, command.itemId()); try (ResultSet r = s.executeQuery()) { if (r.next()) throw new HeadConflict(); }
            }
        }
        // Include revision and commit to avoid ABA even when a user republishes identical content.
        String etag = "human-head-" + seq + "-" + revision + "-" + contentHash.substring(7);
        exec(c, "INSERT INTO heads(item_id,branch,revision_kind,revision_id,revision,content_hash,head_etag,commit_seq,valid_from_commit_seq) "
                + "VALUES(?,'main','PAGE',?,?,?,?,?,?)", command.itemId(), pageId, revision, contentHash, etag, seq, seq);
        PageLinkRepository.projectHead(c, command.itemId(), "main");
        store.pageAttachments().publishReferences(c, command.itemId(), pageId, revision, command.body(), command.attachments());
        PageView view = new PageView(command.itemId(), key, page.title(), page.body(), revision, etag, contentHash, now);
        insertReceipt(c, scope, command, "SAVED", pageId, revision, seq, etag);
        return new SaveReceipt(command.commandId(), "SAVED", view, "已发布");
    }

    private void insertReceipt(Connection c, Scope scope, SaveCommand command, String status,
                               String pageId, Long revision, Long commit, String etag) throws SQLException {
        exec(c, "INSERT INTO human_page_commands(vault_id,principal,route,command_id,namespace_id,item_id,status,revision_kind,revision_id,revision,commit_seq,head_etag,created_at) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", scope.vaultId(), scope.principal(), ROUTE, command.commandId(), scope.namespaceId(), command.itemId(),
                status, pageId == null ? null : "PAGE", pageId, revision, commit, etag, SqliteWikiStore.now(clock));
    }

    private Optional<SaveReceipt> receiptInside(Connection c, Scope scope, String commandId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT status,item_id,revision,commit_seq FROM human_page_commands "
                + "WHERE vault_id=? AND namespace_id=? AND principal=? AND route=? AND command_id=?")) {
            bind(s, scope.vaultId(), scope.namespaceId(), scope.principal(), ROUTE, commandId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return Optional.empty();
                if ("CONFLICTED".equals(r.getString(1))) return Optional.of(new SaveReceipt(commandId, "CONFLICTED", null, "已发布版本发生变化；草稿未覆盖，请重新查看差异。"));
                PageView page = readInside(c, scope, r.getString(2), r.getLong(3), r.getLong(4)).orElseThrow(PageUnavailableException::new);
                return Optional.of(new SaveReceipt(commandId, "SAVED", page, "已发布"));
            }
        }
    }

    Optional<PageView> readInside(Connection c, Scope scope, String itemId, Long revision, Long commit) throws SQLException {
        if (revision != null && readInside(c, scope, itemId, null, null).isEmpty()) return Optional.empty();
        String tail = " AND i.item_id=?";
        List<Object> values = new ArrayList<>(); values.add(itemId);
        if (revision == null) tail += " AND h.valid_to_commit_seq IS NULL";
        else { tail += " AND r.revision=?"; values.add(revision); }
        if (commit != null) { tail += " AND h.commit_seq=?"; values.add(commit); }
        List<PageView> found = pages(c, scope, tail + " ORDER BY h.commit_seq DESC LIMIT 1", values.toArray());
        return found.stream().findFirst();
    }

    private Existing existing(Connection c, Scope scope, String itemId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT namespace_id FROM knowledge_items WHERE item_id=?")) {
            s.setString(1, itemId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                if (!scope.namespaceId().equals(r.getString(1))) throw new PageUnavailableException();
            }
        }
        String sql = "SELECT " + COLUMNS + ",r.lifecycle,r.review_status,r.support_status," 
                + "COALESCE(json_extract(p.payload_json,'$.statuses.source'),'AVAILABLE')" + FROM + "WHERE " + SCOPE
                + " AND h.valid_to_commit_seq IS NULL AND i.item_id=?";
        try (PreparedStatement s = c.prepareStatement(sql)) {
            bind(s, scope.vaultId(), scope.namespaceId(), scope.ownerSubject(), itemId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw new PageUnavailableException();
                PageView page = view(r);
                KnowledgeStatuses statuses = new KnowledgeStatuses(LifecycleStatus.valueOf(r.getString(11)),
                        ReviewStatus.valueOf(r.getString(12)), SupportStatus.valueOf(r.getString(13)), SourceAvailability.valueOf(r.getString(14)));
                return new Existing(page, r.getString(9), references(c, r.getString(10)), statuses);
            }
        }
    }

    private static List<RevisionRef> references(Connection c, String payload) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT json_extract(value,'$.kind'),json_extract(value,'$.id'),"
                + "json_extract(value,'$.revision'),json_extract(value,'$.contentHash') FROM json_each(?,'$.references')")) {
            s.setString(1, payload);
            try (ResultSet r = s.executeQuery()) {
                List<RevisionRef> refs = new ArrayList<>();
                while (r.next()) refs.add(new RevisionRef(RevisionKind.valueOf(r.getString(1).toUpperCase(java.util.Locale.ROOT)), r.getString(2), r.getLong(3), r.getString(4)));
                return List.copyOf(refs);
            }
        }
    }

    private List<PageView> pages(Connection c, Scope scope, String tail, Object... params) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + FROM + "WHERE " + SCOPE + tail)) {
            s.setQueryTimeout(3);
            s.setString(1, scope.vaultId()); s.setString(2, scope.namespaceId()); s.setString(3, scope.ownerSubject());
            for (int i = 0; i < params.length; i++) s.setObject(i + 4, params[i]);
            try (ResultSet r = s.executeQuery()) {
                List<PageView> pages = new ArrayList<>(); while (r.next()) pages.add(view(r)); return List.copyOf(pages);
            }
        }
    }
    private static PageView view(ResultSet r) throws SQLException {
        String title = r.getString(3), body = r.getString(4);
        if (title == null || title.isBlank() || body == null) throw new StoreNotReadyException("published Page payload is invalid");
        return new PageView(r.getString(1), r.getString(2), title, body, r.getLong(5), r.getString(6), r.getString(7), r.getString(8));
    }
    private static String visible(String alias) {
        return alias + ".lifecycle NOT IN ('RETRACTED','TOMBSTONED') AND "
                + "NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=" + alias + ".kind AND rv.revision_id=" + alias + ".revision_id AND rv.revision=" + alias + ".revision) AND "
                + "NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision "
                + "WHERE rs.revision_kind=" + alias + ".kind AND rs.revision_id=" + alias + ".revision_id AND rs.revision=" + alias + ".revision)";
    }
    static void requireScope(Connection c, Scope scope) throws SQLException {
        Objects.requireNonNull(scope);
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM namespaces n JOIN vaults v ON v.vault_id=n.vault_id "
                + "WHERE n.namespace_id=? AND v.vault_id=? AND v.owner_subject=? AND n.lifecycle='ACTIVE' AND v.lifecycle='ACTIVE'")) {
            bind(s, scope.namespaceId(), scope.vaultId(), scope.ownerSubject());
            try (ResultSet r = s.executeQuery()) { if (!r.next()) throw new ScopeDeniedException(); }
        }
    }
    private <T> T inRead(Scope scope, ReadWork<T> work) {
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try { requireScope(c, scope); T value = work.run(c); c.commit(); return value; }
            catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("human page read unavailable", failure); }
    }
    private static long nextRevision(Connection c, String pageId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT COALESCE(MAX(revision),0)+1 FROM revision_records WHERE kind='PAGE' AND revision_id=?")) {
            s.setString(1, pageId); try (ResultSet r = s.executeQuery()) { if (!r.next()) throw new SQLException("revision sequence unavailable"); return r.getLong(1); }
        }
    }
    private static Map<String, Object> pagePayload(PageRevision page) {
        return Map.of("pageId", page.pageId(), "revision", page.revision(), "title", page.title(), "body", page.body(),
                "references", page.references().stream().map(r -> Map.of("kind", r.kind().name(), "id", r.id(), "revision", r.revision(), "contentHash", r.contentHash())).toList(),
                "statuses", Map.of("lifecycle", page.statuses().lifecycle().name(), "review", page.statuses().review().name(),
                        "support", page.statuses().support().name(), "source", page.statuses().source().name()));
    }
    private static OperationRepository.OperationKey operationKey(Scope scope, String id) { return new OperationRepository.OperationKey(scope.vaultId(), scope.principal(), ROUTE, id); }
    private static int exec(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, values); return s.executeUpdate(); }
    }
    private static void bind(PreparedStatement s, Object... values) throws SQLException { for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]); }
    private static void required(String value, String name, int max) { if (value == null || value.isBlank() || value.length() > max) throw new IllegalArgumentException("invalid " + name); }
    private static void bounds(int offset, int limit) { if (offset < 0 || offset > 100_000 || limit < 1 || limit > 100) throw new IllegalArgumentException("invalid pagination"); }

    /** Standard JSON escaping for persistence; content hashing uses the shared canonical codec above. */
    static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof String s) {
            StringBuilder out = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '\\' || ch == '"') out.append('\\').append(ch);
                else if (ch < 0x20) out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) ch));
                else out.append(ch);
            }
            return out.append('"').toString();
        }
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof Map<?, ?> map) return map.entrySet().stream().map(e -> json(e.getKey().toString()) + ":" + json(e.getValue())).collect(java.util.stream.Collectors.joining(",", "{", "}"));
        if (value instanceof Iterable<?> list) { List<String> values = new ArrayList<>(); for (Object entry : list) values.add(json(entry)); return "[" + String.join(",", values) + "]"; }
        throw new IllegalArgumentException("unsupported JSON value");
    }
    private record Existing(PageView page, String revisionId, List<RevisionRef> references, KnowledgeStatuses statuses) { }
    @FunctionalInterface private interface ReadWork<T> { T run(Connection c) throws SQLException; }
    private static final class HeadConflict extends RuntimeException { }
    public static final class ScopeDeniedException extends RuntimeException { public ScopeDeniedException() { super("human scope is not currently authorized"); } }
    public static final class PageUnavailableException extends RuntimeException { public PageUnavailableException() { super("page is unavailable in the current scope"); } }
    public static final class InvalidTargetHashException extends RuntimeException { public InvalidTargetHashException() { super("confirmed command content has changed"); } }
}
