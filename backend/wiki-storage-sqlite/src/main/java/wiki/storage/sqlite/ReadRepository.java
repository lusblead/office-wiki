package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import wiki.core.ids.SnapshotId;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.model.Snapshot;

/** S2 exact/as-of read operations only; no search, FTS, traversal, or Context Pack runtime. */
public final class ReadRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    ReadRepository(SqliteWikiStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Snapshot createSnapshot(String vaultId, SnapshotId snapshotId, Instant expiresAt) {
        return createSnapshot(vaultId, snapshotId, Snapshot.Consistency.EVENTUAL, "lexical-relational/1", expiresAt);
    }

    public Snapshot createSnapshot(String vaultId, SnapshotId snapshotId, Snapshot.Consistency consistency,
                                   String rankingProfile, Instant expiresAt) {
        if (rankingProfile == null || rankingProfile.isBlank()) throw new IllegalArgumentException("rankingProfile must not be blank");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            long commit = SqliteWikiStore.currentCommit(connection);
            long policyRevision = vaultPolicyRevision(connection, vaultId);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO snapshots(snapshot_id,vault_id,commit_seq,index_revision,policy_revision,ranking_profile,consistency,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?,?)")) {
                statement.setString(1, snapshotId.value());
                statement.setString(2, vaultId);
                statement.setLong(3, commit);
                statement.setLong(4, currentIndexRevision(connection));
                statement.setLong(5, policyRevision);
                statement.setString(6, rankingProfile);
                statement.setString(7, consistency.name());
                statement.setString(8, expiresAt.toString());
                statement.setString(9, SqliteWikiStore.now(clock));
                statement.executeUpdate();
            }
            return new Snapshot(snapshotId, commit, currentIndexRevision(connection), policyRevision, rankingProfile, consistency, expiresAt);
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot create snapshot", failure);
        }
    }

    /** Claim, snapshot insertion, receipt, and audit are committed as one canonical transaction. */
    public OperationRepository.AtomicResult<Snapshot> createSnapshotAtomically(
            OperationRepository.OperationKey operationKey, String requestHash, SnapshotId snapshotId,
            Snapshot.Consistency consistency, String rankingProfile, Instant expiresAt,
            OperationRepository.CompletionFactory<Snapshot> completionFactory) {
        if (rankingProfile == null || rankingProfile.isBlank()) throw new IllegalArgumentException("rankingProfile must not be blank");
        OperationRepository operations = new OperationRepository(store, clock);
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter();
             Connection connection = store.serviceConnection()) {
            connection.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = operations.claim(connection, operationKey, requestHash);
                if (!claim.executionGranted()) {
                    connection.commit();
                    return new OperationRepository.AtomicResult<>(claim.disposition(), null, claim.operation());
                }
                Snapshot snapshot = createSnapshot(connection, operationKey.vaultId(), snapshotId, consistency,
                        rankingProfile, expiresAt);
                OperationRepository.CompletionDraft completion = OperationRepository.requireCompleted(
                        completionFactory.apply(snapshot));
                OperationRepository.OperationRecord completed = operations.complete(connection, operationKey,
                        requestHash, completion.responseJson(), completion.status(), completion.audit());
                connection.commit();
                return new OperationRepository.AtomicResult<>(OperationRepository.ClaimDisposition.CLAIMED,
                        snapshot, completed);
            } catch (SQLException | RuntimeException failure) {
                OperationRepository.rollback(connection, failure);
                throw failure;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("atomic snapshot creation failed", failure);
        }
    }

    public Optional<Snapshot> findSnapshot(SnapshotId snapshotId) {
        return findSnapshotMetadata(snapshotId).map(SnapshotMetadata::snapshot);
    }

    public Optional<SnapshotMetadata> findSnapshotMetadata(SnapshotId snapshotId) {
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT vault_id,commit_seq,index_revision,policy_revision,ranking_profile,consistency,expires_at FROM snapshots WHERE snapshot_id=?")) {
            statement.setString(1, snapshotId.value());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                Snapshot snapshot = new Snapshot(snapshotId, result.getLong(2), result.getLong(3), result.getLong(4), result.getString(5),
                        Snapshot.Consistency.valueOf(result.getString(6)), Instant.parse(result.getString(7)));
                return Optional.of(new SnapshotMetadata(result.getString(1), snapshot));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot read snapshot", failure);
        }
    }

    /** Returns empty for both an absent snapshot and a snapshot outside every allowed namespace's vault. */
    public Optional<SnapshotMetadata> findVisibleSnapshotMetadata(
            SnapshotId snapshotId, Collection<String> allowedNamespaces) {
        Objects.requireNonNull(allowedNamespaces, "allowedNamespaces");
        if (allowedNamespaces.isEmpty()) return Optional.empty();
        String placeholders = String.join(",", java.util.Collections.nCopies(allowedNamespaces.size(), "?"));
        String sql = "SELECT s.vault_id,s.commit_seq,s.index_revision,s.policy_revision,s.ranking_profile,s.consistency,s.expires_at "
                + "FROM snapshots s WHERE s.snapshot_id=? AND EXISTS (SELECT 1 FROM namespaces n "
                + "WHERE n.vault_id=s.vault_id AND n.lifecycle='ACTIVE' AND n.namespace_id IN (" + placeholders + "))";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, snapshotId.value());
            int index = 2;
            for (String namespace : allowedNamespaces) statement.setString(index++, namespace);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                Snapshot snapshot = new Snapshot(snapshotId, result.getLong(2), result.getLong(3), result.getLong(4),
                        result.getString(5), Snapshot.Consistency.valueOf(result.getString(6)), Instant.parse(result.getString(7)));
                return Optional.of(new SnapshotMetadata(result.getString(1), snapshot));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot read visible snapshot", failure);
        }
    }

    public Snapshot requireSnapshotForResolution(SnapshotId snapshotId) {
        Snapshot snapshot = findSnapshot(snapshotId).orElseThrow(() -> new IllegalArgumentException("unknown snapshot"));
        if (!snapshot.expiresAt().isAfter(Instant.now(clock))) throw new IllegalStateException("SNAPSHOT_EXPIRED");
        return snapshot;
    }

    public Optional<RevisionRef> resolveItemHead(String itemId, String branch, SnapshotId snapshotId) {
        return resolveItemHeadMetadata(itemId, branch, snapshotId).map(ResolvedHead::ref);
    }

    public Optional<ResolvedHead> resolveItemHeadMetadata(String itemId, String branch, SnapshotId snapshotId) {
        Snapshot snapshot = requireSnapshotForResolution(snapshotId);
        String sql = "SELECT revision_kind,revision_id,revision,content_hash,head_etag,commit_seq FROM heads WHERE item_id=? AND branch=? AND valid_from_commit_seq<=? AND (valid_to_commit_seq IS NULL OR valid_to_commit_seq>?) ORDER BY valid_from_commit_seq DESC LIMIT 1";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, itemId);
            statement.setString(2, branch);
            statement.setLong(3, snapshot.commitSeq());
            statement.setLong(4, snapshot.commitSeq());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new ResolvedHead(
                        new RevisionRef(RevisionKind.valueOf(result.getString(1)), result.getString(2), result.getLong(3), result.getString(4)),
                        result.getString(5), result.getLong(6)));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot resolve head", failure);
        }
    }

    /** Loads only authorization metadata and current revocation projections; never selects payload. */
    public Optional<RevisionAuthorizationMetadata> loadRevisionAuthorizationMetadata(RevisionRef ref) {
        return findRevisionAuthorizationMetadata(ref.kind(), ref.id(), ref.revision())
                .filter(metadata -> metadata.ref().contentHash().equals(ref.contentHash()));
    }

    /** Resolves an opaque exact RevisionRef only after applying the caller's namespace selector. */
    public Optional<RevisionAuthorizationMetadata> loadVisibleRevisionAuthorizationMetadata(
            RevisionRef ref, Collection<String> allowedNamespaces) {
        return findVisibleRevisionAuthorizationMetadata(ref.kind(), ref.id(), ref.revision(), allowedNamespaces)
                .filter(metadata -> metadata.ref().contentHash().equals(ref.contentHash()));
    }

    /** Resolves the canonical content hash from kind/id/revision without loading the payload. */
    public Optional<RevisionAuthorizationMetadata> findRevisionAuthorizationMetadata(RevisionKind kind, String id, long revision) {
        String sql = revisionAuthorizationSelect();
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, kind.name());
            statement.setString(2, id);
            statement.setLong(3, revision);
            try (ResultSet result = statement.executeQuery()) {
                return mapRevisionAuthorization(result, kind, id, revision);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot load revision authorization metadata", failure);
        }
    }

    /** Payload lookup requires the opaque key returned by the metadata phase. */
    public Optional<StoredRevision> readExactRevision(RevisionReadKey key) {
        RevisionRef ref = key.ref;
        String payloadTable = switch (ref.kind()) {
            case CLAIM -> "claim_revisions";
            case PAGE -> "page_revisions";
            case RELATION -> "relation_revisions";
            case REPRESENTATION -> "representation_revisions";
            default -> throw new IllegalArgumentException("unsupported exact content kind: " + ref.kind());
        };
        String idColumn = switch (ref.kind()) {
            case CLAIM -> "claim_id";
            case PAGE -> "page_id";
            case RELATION -> "relation_id";
            case REPRESENTATION -> "representation_id";
            default -> throw new IllegalArgumentException("unsupported kind");
        };
        String sql = "SELECT p.payload_json FROM revision_records rr JOIN " + payloadTable + " p ON p.kind=rr.kind AND p." + idColumn + "=rr.revision_id AND p.revision=rr.revision " +
                "WHERE rr.kind=? AND rr.revision_id=? AND rr.revision=? AND rr.content_hash=? " +
                "AND NOT EXISTS(SELECT 1 FROM revision_revocations rv WHERE rv.revision_kind=rr.kind AND rv.revision_id=rr.revision_id AND rv.revision=rr.revision) " +
                "AND NOT EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind=rr.kind AND rs.revision_id=rr.revision_id AND rs.revision=rr.revision)";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bindRef(statement, ref);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new StoredRevision(ref, result.getString(1)));
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot read exact revision", failure);
        }
    }

    public PrincipalAuthorization loadPrincipalAuthorization(String agentAppId, String credentialId) {
        String sql = "SELECT c.status,c.credential_epoch,ar.status,ar.credential_epoch,p.policy_id,p.namespace_id,v.policy_revision " +
                "FROM credentials c JOIN agent_registrations ar ON ar.agent_app_id=c.agent_app_id " +
                "JOIN policies p ON p.agent_app_id=ar.agent_app_id AND p.status='ACTIVE' " +
                "JOIN namespaces n ON n.namespace_id=p.namespace_id JOIN vaults v ON v.vault_id=n.vault_id " +
                "WHERE c.credential_id=? AND ar.agent_app_id=? AND c.status='ACTIVE' ORDER BY p.namespace_id";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, credentialId);
            statement.setString(2, agentAppId);
            List<NamespaceAuthorization> namespaces = new ArrayList<>();
            String credentialStatus = null;
            long credentialEpoch = -1;
            String registrationStatus = null;
            long registrationCredentialEpoch = -1;
            long policyEpoch = 0;
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    credentialStatus = result.getString(1);
                    credentialEpoch = result.getLong(2);
                    registrationStatus = result.getString(3);
                    registrationCredentialEpoch = result.getLong(4);
                    String policyId = result.getString(5);
                    policyEpoch = Math.max(policyEpoch, result.getLong(7));
                    namespaces.add(new NamespaceAuthorization(result.getString(6), policyId,
                            policyValues(connection, "policy_scopes", "scope", policyId),
                            policyValues(connection, "policy_purposes", "purpose", policyId), result.getLong(7)));
                }
            }
            return new PrincipalAuthorization(credentialStatus, credentialEpoch, registrationStatus, registrationCredentialEpoch, policyEpoch, List.copyOf(namespaces));
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot load principal authorization", failure);
        }
    }

    /** Current ACTIVE credential + exactly one current ACTIVE namespace policy. */
    public Optional<AuthorizationMetadata> loadAuthorizationMetadata(String agentAppId, String credentialId, String namespaceId) {
        String sql = "SELECT c.status,c.credential_epoch,ar.status,ar.credential_epoch,p.policy_id,v.policy_revision " +
                "FROM credentials c JOIN agent_registrations ar ON ar.agent_app_id=c.agent_app_id " +
                "JOIN policies p ON p.agent_app_id=ar.agent_app_id AND p.namespace_id=? AND p.status='ACTIVE' " +
                "JOIN namespaces n ON n.namespace_id=p.namespace_id JOIN vaults v ON v.vault_id=n.vault_id " +
                "WHERE c.credential_id=? AND ar.agent_app_id=? AND c.status='ACTIVE'";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, namespaceId);
            statement.setString(2, credentialId);
            statement.setString(3, agentAppId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                AuthorizationMetadata metadata = new AuthorizationMetadata(result.getString(1), result.getLong(2), result.getString(3), result.getLong(4),
                        result.getString(5), result.getLong(6), policyValues(connection, "policy_scopes", "scope", result.getString(5)),
                        policyValues(connection, "policy_purposes", "purpose", result.getString(5)));
                if (result.next()) throw new StoreNotReadyException("multiple ACTIVE policies violate authorization uniqueness");
                return Optional.of(metadata);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot load authorization metadata", failure);
        }
    }

    public Optional<ItemRecord> findItem(String itemId) {
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT item_id,namespace_id,kind,canonical_key,locale FROM knowledge_items WHERE item_id=?")) {
            statement.setString(1, itemId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(new ItemRecord(result.getString(1), result.getString(2), result.getString(3), result.getString(4), result.getString(5))) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot read item", failure);
        }
    }

    /** Returns empty for both an absent item and an item outside the caller's namespace allowlist. */
    public Optional<ItemRecord> findVisibleItem(String itemId, Collection<String> allowedNamespaces) {
        Objects.requireNonNull(allowedNamespaces, "allowedNamespaces");
        if (allowedNamespaces.isEmpty()) return Optional.empty();
        String placeholders = String.join(",", java.util.Collections.nCopies(allowedNamespaces.size(), "?"));
        String sql = "SELECT item_id,namespace_id,kind,canonical_key,locale FROM knowledge_items WHERE item_id=? AND namespace_id IN (" + placeholders + ")";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, itemId);
            int index = 2;
            for (String namespace : allowedNamespaces) statement.setString(index++, namespace);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(new ItemRecord(result.getString(1), result.getString(2), result.getString(3), result.getString(4), result.getString(5))) : Optional.empty();
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot read visible item", failure);
        }
    }

    /** Returns empty for both an absent revision and one outside the caller's namespace allowlist. */
    public Optional<RevisionAuthorizationMetadata> findVisibleRevisionAuthorizationMetadata(
            RevisionKind kind, String id, long revision, Collection<String> allowedNamespaces) {
        Objects.requireNonNull(allowedNamespaces, "allowedNamespaces");
        if (allowedNamespaces.isEmpty()) return Optional.empty();
        String placeholders = String.join(",", java.util.Collections.nCopies(allowedNamespaces.size(), "?"));
        String sql = revisionAuthorizationSelect() + " AND rr.namespace_id IN (" + placeholders + ")";
        try (Connection connection = store.serviceConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, kind.name());
            statement.setString(2, id);
            statement.setLong(3, revision);
            int index = 4;
            for (String namespace : allowedNamespaces) statement.setString(index++, namespace);
            try (ResultSet result = statement.executeQuery()) {
                return mapRevisionAuthorization(result, kind, id, revision);
            }
        } catch (SQLException failure) {
            throw new StoreNotReadyException("cannot load visible revision authorization metadata", failure);
        }
    }

    private static long vaultPolicyRevision(Connection connection, String vaultId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT policy_revision FROM vaults WHERE vault_id=? AND lifecycle='ACTIVE'")) {
            statement.setString(1, vaultId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("unknown active vault");
                return result.getLong(1);
            }
        }
    }

    private Snapshot createSnapshot(Connection connection, String vaultId, SnapshotId snapshotId,
                                    Snapshot.Consistency consistency, String rankingProfile, Instant expiresAt) throws SQLException {
        long commit = SqliteWikiStore.currentCommit(connection);
        long policyRevision = vaultPolicyRevision(connection, vaultId);
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO snapshots(snapshot_id,vault_id,commit_seq,index_revision,policy_revision,ranking_profile,consistency,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?,?)")) {
            statement.setString(1, snapshotId.value());
            statement.setString(2, vaultId);
            statement.setLong(3, commit);
        statement.setLong(4, currentIndexRevision(connection));
            statement.setLong(5, policyRevision);
            statement.setString(6, rankingProfile);
            statement.setString(7, consistency.name());
            statement.setString(8, expiresAt.toString());
            statement.setString(9, SqliteWikiStore.now(clock));
            statement.executeUpdate();
        }
        return new Snapshot(snapshotId, commit, currentIndexRevision(connection), policyRevision, rankingProfile, consistency, expiresAt);
    }

    /** Index revision is part of a logical Snapshot and must be captured with its commit sequence. */
    private static long currentIndexRevision(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT state_value FROM search_index_state WHERE state_key='index_revision'" );
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) throw new StoreNotReadyException("search index state is unavailable");
            return result.getLong(1);
        }
    }

    private static String revisionAuthorizationSelect() {
        return "SELECT rr.content_hash,rr.item_id,rr.namespace_id,rr.valid_from_commit_seq,rr.valid_to_commit_seq,rr.created_at,rr.lifecycle,rr.review_status,rr.support_status," +
                "CASE WHEN rv.revision_id IS NULL THEN 0 ELSE 1 END AS revision_revoked," +
                "CASE WHEN EXISTS(SELECT 1 FROM revision_sources rs JOIN source_revocations sr ON sr.source_id=rs.source_id AND sr.revision=rs.source_revision WHERE rs.revision_kind=rr.kind AND rs.revision_id=rr.revision_id AND rs.revision=rr.revision) THEN 1 ELSE 0 END AS source_revoked " +
                "FROM revision_records rr LEFT JOIN revision_revocations rv ON rv.revision_kind=rr.kind AND rv.revision_id=rr.revision_id AND rv.revision=rr.revision " +
                "WHERE rr.kind=? AND rr.revision_id=? AND rr.revision=?";
    }

    private static Optional<RevisionAuthorizationMetadata> mapRevisionAuthorization(ResultSet result, RevisionKind kind,
                                                                                     String id, long revision) throws SQLException {
        if (!result.next()) return Optional.empty();
        RevisionRef ref = new RevisionRef(kind, id, revision, result.getString(1));
        return Optional.of(new RevisionAuthorizationMetadata(new RevisionReadKey(ref), ref, result.getString(2), result.getString(3),
                result.getLong(4), nullableLong(result, 5), Instant.parse(result.getString(6)), result.getString(7), result.getString(8),
                result.getString(9), result.getBoolean(10), result.getBoolean(11)));
    }

    private static List<String> policyValues(Connection connection, String table, String column, String policyId) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT " + column + " FROM " + table + " WHERE policy_id=? ORDER BY " + column)) {
            statement.setString(1, policyId);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) values.add(result.getString(1)); }
        }
        return List.copyOf(values);
    }

    private static Long nullableLong(ResultSet result, int index) throws SQLException {
        long value = result.getLong(index);
        return result.wasNull() ? null : value;
    }

    private static void bindRef(PreparedStatement statement, RevisionRef ref) throws SQLException {
        statement.setString(1, ref.kind().name());
        statement.setString(2, ref.id());
        statement.setLong(3, ref.revision());
        statement.setString(4, ref.contentHash());
    }

    public static final class RevisionReadKey {
        private final RevisionRef ref;
        private RevisionReadKey(RevisionRef ref) { this.ref = ref; }
        public RevisionRef ref() { return ref; }
    }

    public record RevisionAuthorizationMetadata(RevisionReadKey readKey, RevisionRef ref, String itemId, String namespaceId,
                                                long validFromCommitSeq, Long validToCommitSeq, Instant createdAt,
                                                String lifecycle, String reviewStatus, String supportStatus,
                                                boolean revisionRevoked, boolean sourceRevoked) {
        public boolean currentlyAvailable() { return !revisionRevoked && !sourceRevoked; }
        public boolean visibleAt(long commitSeq) {
            return validFromCommitSeq <= commitSeq && (validToCommitSeq == null || validToCommitSeq > commitSeq);
        }
    }

    public record StoredRevision(RevisionRef ref, String payloadJson) { }

    public record SnapshotMetadata(String vaultId, Snapshot snapshot) { }
    public record ResolvedHead(RevisionRef ref, String headEtag, long commitSeq) { }

    public record AuthorizationMetadata(String credentialStatus, long credentialEpoch, String registrationStatus,
                                        long registrationCredentialEpoch, String policyId, long policyEpoch,
                                        List<String> scopes, List<String> purposes) { }

    public record ItemRecord(String itemId, String namespaceId, String kind, String canonicalKey, String locale) { }
    public record NamespaceAuthorization(String namespaceId, String policyId, List<String> scopes,
                                         List<String> purposes, long policyEpoch) { }
    public record PrincipalAuthorization(String credentialStatus, long credentialEpoch, String registrationStatus,
                                         long registrationCredentialEpoch, long policyEpoch,
                                         List<NamespaceAuthorization> namespaces) {
        public boolean active() {
            return "ACTIVE".equals(credentialStatus) && "ACTIVE".equals(registrationStatus)
                    && credentialEpoch == registrationCredentialEpoch && !namespaces.isEmpty();
        }
    }
}
