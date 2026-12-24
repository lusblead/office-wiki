package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;

/**
 * Narrow in-process canonical repository used by the S2 service adapter and controlled bootstrap.
 * It exposes domain operations only; callers cannot obtain JDBC handles or issue arbitrary SQL.
 */
public final class CanonicalRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    CanonicalRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /** Idempotent first-run bootstrap; an existing conflicting identity fails closed. */
    public void ensureVaultAndNamespace(String vaultId, String ownerSubject, String namespaceId,
                                        String canonicalName, String classification) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                ensureVault(connection, vaultId, ownerSubject);
                ensureNamespace(connection, namespaceId, vaultId, canonicalName, classification);
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("vault bootstrap failed", failure);
        }
    }

    public void initializeVault(String vaultId, String ownerSubject) {
        execute("INSERT INTO vaults(vault_id,owner_subject,policy_revision,lifecycle,created_at) VALUES(?,?,0,'ACTIVE',?)",
                vaultId, ownerSubject, SqliteWikiStore.now(clock));
    }

    public void createNamespace(String namespaceId, String vaultId, String canonicalName, String classification) {
        execute("INSERT INTO namespaces(namespace_id,vault_id,canonical_name,classification,lifecycle) VALUES(?,?,?,?, 'ACTIVE')",
                namespaceId, vaultId, canonicalName, classification);
    }

    public void createItem(String itemId, String namespaceId, String kind, String canonicalKey, String locale) {
        execute("INSERT INTO knowledge_items(item_id,namespace_id,kind,canonical_key,locale,created_at) VALUES(?,?,?,?,?,?)",
                itemId, namespaceId, kind, canonicalKey, locale, SqliteWikiStore.now(clock));
    }

    public void addSourceRevision(SourceDraft source) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                long commit = SqliteWikiStore.nextCommit(connection);
                RegistrationRepository.execute(connection,
                        "INSERT INTO source_artifacts(source_id,revision,content_hash,uri,fetched_at,availability,valid_from_commit_seq,created_by_principal) VALUES(?,?,?,?,?,?,?,?)",
                        source.sourceId(), source.revision(), source.contentHash(), source.uri(), source.fetchedAt().toString(), "AVAILABLE", commit, source.principal());
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("source revision write failed", failure);
        }
    }

    public void addRevision(RevisionDraft draft) {
        String payloadTable = switch (draft.ref().kind()) {
            case CLAIM -> "claim_revisions";
            case PAGE -> "page_revisions";
            case RELATION -> "relation_revisions";
            case REPRESENTATION -> "representation_revisions";
            default -> throw new IllegalArgumentException("unsupported S2 content revision kind: " + draft.ref().kind());
        };
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                requireItemNamespace(connection, draft.itemId(), draft.namespaceId());
                long commit = SqliteWikiStore.nextCommit(connection);
                RegistrationRepository.execute(connection,
                        "INSERT INTO revision_records(kind,revision_id,revision,item_id,namespace_id,content_hash,valid_from_commit_seq,created_at,created_by_principal,lifecycle,review_status,support_status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        draft.ref().kind().name(), draft.ref().id(), draft.ref().revision(), draft.itemId(), draft.namespaceId(), draft.ref().contentHash(), commit,
                        SqliteWikiStore.now(clock), draft.principal(), draft.lifecycle(), draft.reviewStatus(), draft.supportStatus());
                RegistrationRepository.execute(connection,
                        "INSERT INTO " + payloadTable + "(kind," + idColumn(draft.ref().kind()) + ",revision,payload_json) VALUES(?,?,?,?)",
                        draft.ref().kind().name(), draft.ref().id(), draft.ref().revision(), draft.payloadJson());
                for (SourceRef source : draft.sources()) {
                    RegistrationRepository.execute(connection,
                            "INSERT INTO revision_sources(revision_kind,revision_id,revision,source_id,source_revision) VALUES(?,?,?,?,?)",
                            draft.ref().kind().name(), draft.ref().id(), draft.ref().revision(), source.sourceId(), source.revision());
                }
                RegistrationRepository.execute(connection,
                        "INSERT INTO outbox_events(event_id,event_type,aggregate_kind,aggregate_id,aggregate_revision,payload_json,state,attempts,created_at) VALUES(?,?,?,?,?,?, 'PENDING',0,?)",
                        "reindex:" + draft.ref().kind().name() + ":" + draft.ref().id() + ":" + draft.ref().revision(),
                        "REINDEX_REVISION", draft.ref().kind().name(), draft.ref().id(), draft.ref().revision(), "{}", SqliteWikiStore.now(clock));
                crashAt("OUTBOX_WRITTEN_BEFORE_COMMIT");
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("immutable revision write failed", failure);
        }
    }

    public boolean compareAndSwapHead(String itemId, String branch, String expectedEtag, RevisionRef target, String nextEtag) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                requireRevisionBelongsToItem(connection, itemId, target);
                String actual = currentEtag(connection, itemId, branch);
                if (!Objects.equals(actual, expectedEtag)) {
                    connection.rollback();
                    return false;
                }
                long commit = SqliteWikiStore.nextCommit(connection);
                if (actual != null) {
                    RegistrationRepository.execute(connection,
                            "UPDATE heads SET valid_to_commit_seq=? WHERE item_id=? AND branch=? AND valid_to_commit_seq IS NULL",
                            commit, itemId, branch);
                }
                RegistrationRepository.execute(connection,
                        "INSERT INTO heads(item_id,branch,revision_kind,revision_id,revision,content_hash,head_etag,commit_seq,valid_from_commit_seq) VALUES(?,?,?,?,?,?,?,?,?)",
                        itemId, branch, target.kind().name(), target.id(), target.revision(), target.contentHash(), nextEtag, commit, commit);
                PageLinkRepository.projectHead(connection, itemId, branch);
                store.pageAttachments().projectHead(connection, itemId, branch);
                connection.commit();
                return true;
            } catch (SQLException failure) {
                connection.rollback();
                if (isConstraint(failure)) return false;
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("Head CAS failed", failure);
        }
    }

    public void revokeSource(String sourceId, long revision, String reason, String principal) {
        execute("INSERT INTO source_revocations(source_id,revision,reason,revoked_at,revoked_by_principal) VALUES(?,?,?,?,?)",
                sourceId, revision, reason, SqliteWikiStore.now(clock), principal);
    }

    public void revokeRevision(RevisionRef ref, String reason, String principal) {
        execute("INSERT INTO revision_revocations(revision_kind,revision_id,revision,reason,revoked_at,revoked_by_principal) VALUES(?,?,?,?,?,?)",
                ref.kind().name(), ref.id(), ref.revision(), reason, SqliteWikiStore.now(clock), principal);
    }

    /** Controlled bootstrap only.  S3 does not expose a public mutation endpoint. */
    public void addAlias(String alias, String aliasKind, String itemId, String namespaceId, String locale) {
        if (alias == null || alias.isBlank() || !("ALIAS".equals(aliasKind) || "IDENTIFIER".equals(aliasKind))) throw new IllegalArgumentException("invalid alias");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                requireItemNamespace(connection, itemId, namespaceId);
                long commit = SqliteWikiStore.nextCommit(connection);
                RegistrationRepository.execute(connection, "INSERT INTO aliases(alias,alias_kind,item_id,namespace_id,locale,valid_from_commit_seq) VALUES(?,?,?,?,?,?)", alias, aliasKind, itemId, namespaceId, locale, commit);
                connection.commit();
            } catch (SQLException failure) { connection.rollback(); throw failure; } finally { connection.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("alias bootstrap failed", failure); }
    }

    /** Controlled bootstrap only; relation content itself remains an immutable revision. */
    public void addRelationEdge(RevisionRef relation, String fromItemId, String relationType, String toItemId) {
        if (relation.kind() != RevisionKind.RELATION || relationType == null || relationType.isBlank()) throw new IllegalArgumentException("relation revision and type required");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                requireRevisionBelongsToItem(connection, fromItemId, relation);
                requireItem(connection, toItemId);
                long commit = SqliteWikiStore.nextCommit(connection);
                RegistrationRepository.execute(connection, "INSERT INTO relation_edges(relation_kind,relation_id,relation_revision,from_item_id,relation_type,to_item_id,valid_from_commit_seq) VALUES(?,?,?,?,?,?,?)", relation.kind().name(), relation.id(), relation.revision(), fromItemId, relationType, toItemId, commit);
                connection.commit();
            } catch (SQLException failure) { connection.rollback(); throw failure; } finally { connection.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("relation bootstrap failed", failure); }
    }

    private static void requireItem(Connection connection, String itemId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=?")) { statement.setString(1, itemId); try (ResultSet result=statement.executeQuery()) { if (!result.next()) throw new IllegalArgumentException("unknown relation endpoint"); } }
    }

    private void requireRevisionBelongsToItem(Connection connection, String itemId, RevisionRef target) throws SQLException {
        String sql = "SELECT 1 FROM revision_records WHERE kind=? AND revision_id=? AND revision=? AND content_hash=? AND item_id=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, target.kind().name());
            statement.setString(2, target.id());
            statement.setLong(3, target.revision());
            statement.setString(4, target.contentHash());
            statement.setString(5, itemId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("target revision is absent, mismatched, or belongs to another item");
            }
        }
    }

    private static void requireItemNamespace(Connection connection, String itemId, String namespaceId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=? AND namespace_id=?")) {
            statement.setString(1, itemId);
            statement.setString(2, namespaceId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("item and namespace do not match");
            }
        }
    }

    private void ensureVault(Connection connection, String vaultId, String ownerSubject) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT owner_subject,lifecycle FROM vaults WHERE vault_id=?")) {
            statement.setString(1, vaultId);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    if (!ownerSubject.equals(result.getString(1)) || !"ACTIVE".equals(result.getString(2))) {
                        throw new IllegalStateException("existing vault conflicts with first-run configuration");
                    }
                    return;
                }
            }
        }
        RegistrationRepository.execute(connection,
                "INSERT INTO vaults(vault_id,owner_subject,policy_revision,lifecycle,created_at) VALUES(?,?,0,'ACTIVE',?)",
                vaultId, ownerSubject, SqliteWikiStore.now(clock));
    }

    private void ensureNamespace(Connection connection, String namespaceId, String vaultId,
                                 String canonicalName, String classification) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT vault_id,canonical_name,classification,lifecycle FROM namespaces WHERE namespace_id=?")) {
            statement.setString(1, namespaceId);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    if (!vaultId.equals(result.getString(1)) || !canonicalName.equals(result.getString(2))
                            || !classification.equals(result.getString(3)) || !"ACTIVE".equals(result.getString(4))) {
                        throw new IllegalStateException("existing namespace conflicts with first-run configuration");
                    }
                    return;
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT namespace_id FROM namespaces WHERE canonical_name=?")) {
            statement.setString(1, canonicalName);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) throw new IllegalStateException("canonical namespace name belongs to another identity");
            }
        }
        RegistrationRepository.execute(connection,
                "INSERT INTO namespaces(namespace_id,vault_id,canonical_name,classification,lifecycle) VALUES(?,?,?,?,'ACTIVE')",
                namespaceId, vaultId, canonicalName, classification);
    }

    private String currentEtag(Connection connection, String itemId, String branch) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT head_etag FROM heads WHERE item_id=? AND branch=? AND valid_to_commit_seq IS NULL")) {
            statement.setString(1, itemId);
            statement.setString(2, branch);
            try (ResultSet result = statement.executeQuery()) { return result.next() ? result.getString(1) : null; }
        }
    }

    private static boolean isConstraint(SQLException failure) {
        return failure.getErrorCode() == 19;
    }

    private void execute(String sql, Object... values) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            RegistrationRepository.execute(connection, sql, values);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("canonical operation failed", failure);
        }
    }

    private static String idColumn(RevisionKind kind) {
        return switch (kind) {
            case CLAIM -> "claim_id";
            case PAGE -> "page_id";
            case RELATION -> "relation_id";
            case REPRESENTATION -> "representation_id";
            default -> throw new IllegalArgumentException("unsupported kind");
        };
    }

    /** Test-only subprocess fault injection after every revision write and before transaction commit. */
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.canonical-repository.stage"))) {
            Runtime.getRuntime().halt(78);
        }
    }

    public record SourceRef(String sourceId, long revision) { }
    public record SourceDraft(String sourceId, long revision, String contentHash, String uri, Instant fetchedAt, String principal) { }
    public record RevisionDraft(RevisionRef ref, String itemId, String namespaceId, String payloadJson,
                                String principal, String lifecycle, String reviewStatus, String supportStatus,
                                List<SourceRef> sources) {
        public RevisionDraft { sources = List.copyOf(sources); }
    }
}
