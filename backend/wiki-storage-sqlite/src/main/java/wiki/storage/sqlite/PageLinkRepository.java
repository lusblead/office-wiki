package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import wiki.storage.sqlite.HumanPageRepository.Scope;

/** Service-only current-head projection. It confers no Page or Relation write authority. */
public final class PageLinkRepository {
    private static final String PAGE_FROM = " FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id "
            + "JOIN namespaces n ON n.namespace_id=i.namespace_id JOIN vaults v ON v.vault_id=n.vault_id "
            + "JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision "
            + "AND r.item_id=i.item_id AND r.namespace_id=i.namespace_id AND r.content_hash=h.content_hash "
            + "JOIN page_revisions p ON p.kind=r.kind AND p.page_id=r.revision_id AND p.revision=r.revision ";
    private static final String READABLE = "v.vault_id=? AND n.namespace_id=? AND v.owner_subject=? "
            + "AND v.lifecycle='ACTIVE' AND n.lifecycle='ACTIVE' AND h.branch='main' AND r.kind='PAGE' "
            + "AND h.valid_to_commit_seq IS NULL AND " + visible("r");
    private final SqliteWikiStore store;

    PageLinkRepository(SqliteWikiStore store) { this.store = store; }

    public record LinkView(String itemId, String key, String title, long revision) { }

    /** Source metadata is filtered before LIMIT/OFFSET; there is no unfiltered count channel. */
    public List<LinkView> backlinks(Scope scope, String targetItemId, int offset, int limit) {
        Objects.requireNonNull(scope);
        if (targetItemId == null || targetItemId.isBlank() || targetItemId.length() > 160
                || offset < 0 || offset > 100_000 || limit < 1 || limit > 101) {
            throw new IllegalArgumentException("invalid backlink request");
        }
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                requireScope(c, scope);
                requireTarget(c, scope, targetItemId);
                String sql = "SELECT i.item_id,i.canonical_key,json_extract(p.payload_json,'$.title'),r.revision"
                        + PAGE_FROM + "JOIN page_links l ON l.source_item_id=i.item_id AND l.source_revision_id=r.revision_id "
                        + "AND l.source_revision=r.revision AND l.source_content_hash=r.content_hash "
                        + "WHERE " + READABLE + " AND l.target_item_id=? ORDER BY h.commit_seq DESC,i.item_id LIMIT ? OFFSET ?";
                List<LinkView> result = new ArrayList<>();
                try (PreparedStatement s = c.prepareStatement(sql)) {
                    s.setQueryTimeout(3);
                    bind(s, scope.vaultId(), scope.namespaceId(), scope.ownerSubject(), targetItemId, limit, offset);
                    try (ResultSet r = s.executeQuery()) {
                        while (r.next()) {
                            String title = r.getString(3);
                            if (title == null || title.isBlank()) throw new StoreNotReadyException("published Page payload is invalid");
                            result.add(new LinkView(r.getString(1), r.getString(2), title, r.getLong(4)));
                        }
                    }
                }
                c.commit();
                return List.copyOf(result);
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(c, failure); throw failure;
            } finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("page backlinks unavailable", failure); }
    }

    /**
     * Rebuild only derived rows, under the existing writer permit and one transaction.
     * Startup invokes this before returning a ready store; failure does not publish a partial rebuild.
     */
    public void rebuild() {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                List<String> sources = new ArrayList<>();
                try (PreparedStatement s = c.prepareStatement("SELECT item_id FROM heads WHERE branch='main' AND revision_kind='PAGE' AND valid_to_commit_seq IS NULL ORDER BY item_id")) {
                    s.setQueryTimeout(3);
                    try (ResultSet r = s.executeQuery()) { while (r.next()) sources.add(r.getString(1)); }
                }
                execute(c, "DELETE FROM page_links");
                for (String source : sources) projectHead(c, source, "main");
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(c, failure); throw failure;
            } finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("page link projection rebuild failed", failure); }
    }

    /** Existing publication transaction seam; never call it for an unpublished revision. */
    static void projectHead(Connection c, String sourceItemId, String branch) throws SQLException {
        if (!"main".equals(branch)) return;
        if (c.getAutoCommit()) throw new SQLException("page link projection requires the publication transaction");
        try {
            execute(c, "DELETE FROM page_links WHERE source_item_id=?", sourceItemId);
            String sql = "SELECT r.revision_id,r.revision,r.content_hash,CASE WHEN json_valid(p.payload_json) "
                    + "THEN CASE WHEN json_type(p.payload_json,'$.body')='text' THEN json_extract(p.payload_json,'$.body') "
                    + "WHEN json_type(p.payload_json,'$.markdown')='text' THEN json_extract(p.payload_json,'$.markdown') END END"
                    + PAGE_FROM + "WHERE i.item_id=? AND h.branch='main' AND h.valid_to_commit_seq IS NULL AND r.kind='PAGE'";
            String revisionId, hash, body;
            long revision;
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setQueryTimeout(3); s.setString(1, sourceItemId);
                try (ResultSet r = s.executeQuery()) {
                    if (!r.next()) return;
                    revisionId = r.getString(1); revision = r.getLong(2); hash = r.getString(3); body = r.getString(4);
                }
            }
            for (String target : MarkdownPageLinks.targets(body)) {
                execute(c, "INSERT INTO page_links(source_item_id,target_item_id,source_revision_id,source_revision,source_content_hash) VALUES(?,?,?,?,?)",
                        sourceItemId, target, revisionId, revision, hash);
            }
        } catch (RuntimeException failure) {
            // Canonical CAS predates this projection and rolls back SQLExceptions. Preserve that
            // transaction boundary even when a parser/runtime failure originates here.
            throw new SQLException("page link projection failed", failure);
        }
    }

    private static void requireScope(Connection c, Scope scope) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM namespaces n JOIN vaults v ON v.vault_id=n.vault_id "
                + "WHERE n.namespace_id=? AND v.vault_id=? AND v.owner_subject=? AND n.lifecycle='ACTIVE' AND v.lifecycle='ACTIVE'")) {
            bind(s, scope.namespaceId(), scope.vaultId(), scope.ownerSubject());
            try (ResultSet r = s.executeQuery()) { if (!r.next()) throw new HumanPageRepository.ScopeDeniedException(); }
        }
    }

    private static void requireTarget(Connection c, Scope scope, String targetItemId) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1" + PAGE_FROM + "WHERE " + READABLE + " AND i.item_id=?")) {
            s.setQueryTimeout(3); bind(s, scope.vaultId(), scope.namespaceId(), scope.ownerSubject(), targetItemId);
            try (ResultSet r = s.executeQuery()) { if (!r.next()) throw new HumanPageRepository.PageUnavailableException(); }
        }
    }

    private static String visible(String alias) {
        return alias + ".lifecycle NOT IN ('RETRACTED','TOMBSTONED') AND "
                + "NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=" + alias + ".kind AND rv.revision_id=" + alias + ".revision_id AND rv.revision=" + alias + ".revision) AND "
                + "NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision "
                + "WHERE rs.revision_kind=" + alias + ".kind AND rs.revision_id=" + alias + ".revision_id AND rs.revision=" + alias + ".revision)";
    }

    private static void execute(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, values); s.executeUpdate(); }
    }
    private static void bind(PreparedStatement s, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
    }
}
