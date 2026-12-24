package wiki.storage.sqlite;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import wiki.core.model.OperationReceipt.CompletionStatus;
import wiki.core.proposal.ProposalContentHash;
import wiki.storage.sqlite.HumanPageRepository.PageView;
import wiki.storage.sqlite.HumanPageRepository.SaveCommand;
import wiki.storage.sqlite.HumanPageRepository.Scope;

/** Fixed-scope new-page batch, never a general import administrator or an overwrite operation. */
public final class HumanImportRepository {
    public static final String ROUTE = "human.import-pages/1";
    private final SqliteWikiStore store;
    private final Clock clock;
    HumanImportRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }
    public record ImportPage(String path, SaveCommand command) { }
    public record Batch(String commandId, List<ImportPage> pages, List<String> skippedPaths, String targetHash) {
        public Batch {
            if (commandId == null || !commandId.matches("[A-Za-z0-9_-]{8,80}") || pages == null || pages.isEmpty() || pages.size() > 100 || skippedPaths == null || skippedPaths.size() > 100) throw new IllegalArgumentException("invalid import batch");
            pages = List.copyOf(pages); skippedPaths = List.copyOf(skippedPaths);
        }
    }
    public record Receipt(String commandId, String status, List<PageView> pages, int skippedCount) { }

    public static String targetHash(Batch batch) {
        return ProposalContentHash.canonicalWireHash(Map.of("protocol", ROUTE, "commandId", batch.commandId(),
                "pages", batch.pages().stream().map(page -> Map.of("path", page.path(), "pageHash", HumanPageRepository.targetHash(page.command()))).toList(),
                "skippedPaths", batch.skippedPaths())).value();
    }

    public Set<String> visibleTitles(Scope scope) {
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try { HumanPageRepository.requireScope(c, scope); Set<String> titles = visibleTitles(c, scope); c.commit(); return titles; }
            catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
        } catch (SQLException failure) { throw new StoreNotReadyException("import preflight unavailable", failure); }
    }

    /** In-process preflight seam only: HTTP callers cannot submit an arbitrary hash as authority. */
    public PageAttachmentRepository.Attachment stageAttachment(Scope scope, String attachmentId, String itemId,
                                                                String fileName, String mediaType, byte[] bytes) {
        try (Connection c = store.serviceConnection()) {
            HumanPageRepository.requireScope(c, scope);
            return store.pageAttachments().stageForImport(attachmentId, itemId, fileName, mediaType, bytes);
        } catch (SQLException failure) { throw new StoreNotReadyException("import attachment staging unavailable", failure); }
    }

    public Receipt commit(Scope scope, Batch batch) {
        String hash = targetHash(batch);
        if (!hash.equals(batch.targetHash())) throw new HumanPageRepository.InvalidTargetHashException();
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                HumanPageRepository.requireScope(c, scope);
                Optional<Receipt> existing = receiptInside(c, scope, batch.commandId(), hash);
                if (existing.isPresent()) { c.commit(); return existing.get(); }
                var operation = new OperationRepository.OperationKey(scope.vaultId(), scope.principal(), ROUTE, batch.commandId());
                String requestHash = ProposalContentHash.canonicalWireHash(Map.of("targetHash", hash, "vaultId", scope.vaultId(), "namespaceId", scope.namespaceId())).value();
                if (!store.operations().claim(c, operation, requestHash).executionGranted()) throw new StoreNotReadyException("import result unresolved; query original command");
                Set<String> titles = new HashSet<>(visibleTitles(c, scope)); Set<String> ids = new HashSet<>();
                Set<String> paths = new HashSet<>(); Set<String> pageCommands = new HashSet<>(); long bytes = 0;
                for (ImportPage page : batch.pages()) {
                    SaveCommand command = page.command();
                    if (page.path() == null || !paths.add(page.path()) || !pageCommands.add(command.commandId())
                            || command.expectedHeadEtag() != null || !ids.add(command.itemId())
                            || !titles.add(normalizedTitle(command.title())) || itemExists(c, command.itemId())) throw new BatchConflictException();
                    bytes += command.body().getBytes(StandardCharsets.UTF_8).length;
                    for (var attachment : command.attachments()) bytes += attachment.byteLength();
                    if (bytes > 50L * 1024 * 1024) throw new IllegalArgumentException("import content bytes exceed 50MiB");
                }
                execute(c, "INSERT INTO human_import_commands(vault_id,namespace_id,principal,command_id,target_hash,page_count,skipped_count,created_at) VALUES(?,?,?,?,?,?,?,?)",
                        scope.vaultId(), scope.namespaceId(), scope.principal(), batch.commandId(), hash, batch.pages().size(), batch.skippedPaths().size(), SqliteWikiStore.now(clock));
                List<PageView> result = new ArrayList<>(); int ordinal = 0;
                for (ImportPage page : batch.pages()) {
                    var saved = store.humanPages().saveInTransaction(c, scope, page.command());
                    if (!"SAVED".equals(saved.status()) || saved.page() == null || saved.page().revision() != 1) throw new BatchConflictException();
                    result.add(saved.page());
                    execute(c, "INSERT INTO human_import_pages(vault_id,namespace_id,principal,command_id,ordinal,item_id,revision) VALUES(?,?,?,?,?,?,1)",
                            scope.vaultId(), scope.namespaceId(), scope.principal(), batch.commandId(), ordinal++, saved.page().itemId());
                }
                store.operations().complete(c, operation, requestHash,
                        HumanPageRepository.json(Map.of("commandId", batch.commandId(), "pageCount", result.size(), "status", "COMPLETED")), CompletionStatus.COMPLETED,
                        new OperationRepository.AuditDraft("human-import-audit-" + UUID.randomUUID(), batch.commandId(), batch.commandId(),
                                "human_import_publication", HumanPageRepository.json(Map.of("namespaceId", scope.namespaceId(), "pageCount", result.size())), "COMPLETED"));
                c.commit(); return new Receipt(batch.commandId(), "COMPLETED", List.copyOf(result), batch.skippedPaths().size());
            } catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("atomic import failed", failure); }
    }

    public Optional<Receipt> receipt(Scope scope, String commandId) {
        return receipt(scope, commandId, null);
    }
    public Optional<Receipt> receipt(Scope scope, String commandId, String expectedHash) {
        if (commandId == null || !commandId.matches("[A-Za-z0-9_-]{8,80}")) throw new IllegalArgumentException("invalid import command");
        try (Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try { HumanPageRepository.requireScope(c, scope); var result = receiptInside(c, scope, commandId, expectedHash); c.commit(); return result; }
            catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
        } catch (SQLException failure) { throw new StoreNotReadyException("import receipt unavailable", failure); }
    }
    private Optional<Receipt> receiptInside(Connection c, Scope scope, String id, String expectedHash) throws SQLException {
        int skipped;
        try (PreparedStatement s = c.prepareStatement("SELECT target_hash,skipped_count FROM human_import_commands WHERE vault_id=? AND namespace_id=? AND principal=? AND command_id=?")) {
            bind(s, scope.vaultId(), scope.namespaceId(), scope.principal(), id);
            try (ResultSet rows = s.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                if (expectedHash != null && !expectedHash.equals(rows.getString(1))) throw new HumanPageRepository.InvalidTargetHashException();
                skipped = rows.getInt(2);
            }
        }
        List<PageView> pages = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement("SELECT item_id,revision FROM human_import_pages WHERE vault_id=? AND namespace_id=? AND principal=? AND command_id=? ORDER BY ordinal")) {
            bind(s, scope.vaultId(), scope.namespaceId(), scope.principal(), id);
            try (ResultSet rows = s.executeQuery()) {
                while (rows.next()) pages.add(store.humanPages().readInside(c, scope, rows.getString(1), rows.getLong(2), null).orElseThrow(HumanPageRepository.PageUnavailableException::new));
            }
        }
        return Optional.of(new Receipt(id, "COMPLETED", List.copyOf(pages), skipped));
    }
    private static Set<String> visibleTitles(Connection c, Scope scope) throws SQLException {
        String sql = "SELECT json_extract(p.payload_json,'$.title') FROM heads h JOIN knowledge_items i ON i.item_id=h.item_id "
                + "JOIN revision_records r ON r.kind=h.revision_kind AND r.revision_id=h.revision_id AND r.revision=h.revision AND r.item_id=i.item_id AND r.content_hash=h.content_hash "
                + "JOIN page_revisions p ON p.kind=r.kind AND p.page_id=r.revision_id AND p.revision=r.revision "
                + "WHERE i.namespace_id=? AND r.namespace_id=? AND h.branch='main' AND h.valid_to_commit_seq IS NULL AND r.kind='PAGE' "
                + "AND r.lifecycle NOT IN ('RETRACTED','TOMBSTONED') "
                + "AND NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=r.kind AND rv.revision_id=r.revision_id AND rv.revision=r.revision) "
                + "AND NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind=r.kind AND rs.revision_id=r.revision_id AND rs.revision=r.revision)";
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setQueryTimeout(3); bind(s, scope.namespaceId(), scope.namespaceId()); Set<String> titles = new HashSet<>();
            try (ResultSet rows = s.executeQuery()) { while (rows.next()) if (rows.getString(1) != null) titles.add(normalizedTitle(rows.getString(1))); }
            return Set.copyOf(titles);
        }
    }
    public static String normalizedTitle(String title) { return Normalizer.normalize(title.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT); }
    private static boolean itemExists(Connection c, String itemId) throws SQLException { try (var s = c.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=?")) { s.setString(1, itemId); try (var r = s.executeQuery()) { return r.next(); } } }
    private static void execute(Connection c, String sql, Object... values) throws SQLException { try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, values); s.executeUpdate(); } }
    private static void bind(PreparedStatement s, Object... values) throws SQLException { for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]); }
    public static final class BatchConflictException extends RuntimeException { public BatchConflictException() { super("导入目标或同名页面已改变；未发布任何本批次页面，请重新预检"); } }
}
