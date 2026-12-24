package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import wiki.core.context.ContextPack;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.ContextPackId;
import wiki.core.ids.ReuseManifestId;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.reuse.ContextReuseRequest;
import wiki.core.reuse.ReuseManifest;

/** Durable S3 Context Pack and ReuseManifest lifecycle. */
public final class ReuseRepository {
    private static final String UNAVAILABLE_REASON = "PRIOR_UNAVAILABLE";
    private final SqliteWikiStore store;
    private final Clock clock;

    ReuseRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }

    /** Compatibility bootstrap hook; HTTP creation must use an already durable Context Pack draft. */
    public ReuseManifest createDraft(ReuseManifest draft) {
        if (draft.status() != ReuseManifest.ManifestStatus.DRAFT) throw new IllegalArgumentException("draft status required");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                RegistrationRepository.execute(c,
                        "INSERT INTO reuse_manifests(manifest_id,task_fingerprint,agent_app_id,snapshot_id,status,created_at) VALUES(?,?,?,?, 'DRAFT',?)",
                        draft.manifestId().value(), draft.taskFingerprint(), draft.agentAppId().value(), draft.snapshotId().value(), SqliteWikiStore.now(clock));
                insertEntries(c, draft); c.commit(); return draft;
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("manifest draft failed", failure); }
    }

    /** Creates the draft selected by a durable Context Pack and binds its task fingerprint once. */
    public ReuseManifest bindContextPackDraft(String contextPackId, String taskFingerprint, String snapshotId, AgentAppId owner) {
        if (taskFingerprint == null || !taskFingerprint.matches("sha256:[0-9a-f]{64}")) throw new IllegalArgumentException("taskFingerprint must use sha256");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                ContextPackDraft draft = requireOwnedContextPack(c, contextPackId, snapshotId, owner);
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE reuse_manifests SET task_fingerprint=? WHERE manifest_id=? AND agent_app_id=? AND status='DRAFT'")) {
                    update.setString(1, taskFingerprint); update.setString(2, draft.manifestId()); update.setString(3, owner.value());
                    if (update.executeUpdate() != 1) throw new IllegalStateException("context pack draft is no longer editable");
                }
                c.commit();
                return manifest(c, draft.manifestId()).orElseThrow(() -> new SQLException("context pack draft disappeared"));
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("context pack draft binding failed", failure); }
    }

    /** Atomically binds a DB-only manifest mutation, its idempotency receipt, and audit record. */
    public OperationRepository.AtomicResult<ReuseManifest> bindContextPackDraftAtomically(
            String contextPackId, String taskFingerprint, String snapshotId, AgentAppId owner,
            OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ReuseManifest> completion) {
        return atomically(key, requestHash, completion, c -> bindContextPackDraft(c, contextPackId, taskFingerprint, snapshotId, owner));
    }

    public OperationRepository.AtomicResult<ReuseManifest> replaceDraftEntriesAtomically(
            ReuseManifest draft, List<String> allowedNamespaces, OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ReuseManifest> completion) {
        return atomically(key, requestHash, completion, c -> replaceDraftEntries(c, draft, allowedNamespaces));
    }

    public OperationRepository.AtomicResult<ReuseManifest> finalizeDraftAtomically(
            ReuseManifest manifest, OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ReuseManifest> completion) {
        return atomically(key, requestHash, completion, c -> finalizeDraft(c, manifest));
    }

    private OperationRepository.AtomicResult<ReuseManifest> atomically(
            OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ReuseManifest> completion, SqlAction<ReuseManifest> action) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = store.operations().claim(c, key, requestHash);
                if (!claim.executionGranted()) { c.commit(); return new OperationRepository.AtomicResult<>(claim.disposition(), null, claim.operation()); }
                ReuseManifest result = action.apply(c);
                OperationRepository.CompletionDraft receipt = completion.apply(result);
                OperationRepository.OperationRecord completed = store.operations().complete(c, key, requestHash,
                        receipt.responseJson(), receipt.status(), receipt.audit());
                c.commit();
                return new OperationRepository.AtomicResult<>(OperationRepository.ClaimDisposition.CLAIMED, result, completed, true);
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("atomic manifest mutation failed", failure); }
    }

    private ReuseManifest bindContextPackDraft(Connection c, String contextPackId, String taskFingerprint, String snapshotId, AgentAppId owner) throws SQLException {
        if (taskFingerprint == null || !taskFingerprint.matches("sha256:[0-9a-f]{64}")) throw new IllegalArgumentException("taskFingerprint must use sha256");
        ContextPackDraft draft = requireOwnedContextPack(c, contextPackId, snapshotId, owner);
        try (PreparedStatement update = c.prepareStatement("UPDATE reuse_manifests SET task_fingerprint=? WHERE manifest_id=? AND agent_app_id=? AND status='DRAFT'")) {
            update.setString(1, taskFingerprint); update.setString(2, draft.manifestId()); update.setString(3, owner.value());
            if (update.executeUpdate() != 1) throw new IllegalStateException("context pack draft is no longer editable");
        }
        return manifest(c, draft.manifestId()).orElseThrow(() -> new SQLException("context pack draft disappeared"));
    }

    private ReuseManifest replaceDraftEntries(Connection c, ReuseManifest draft, List<String> allowedNamespaces) throws SQLException {
        if (draft.status() != ReuseManifest.ManifestStatus.DRAFT) throw new IllegalArgumentException("draft status required");
        requireOwnedDraft(c, draft);
        for (ReuseManifest.Entry entry : draft.entries()) requireCurrentVisibleAtManifestSnapshot(c, entry.ref(), draft.snapshotId().value(), allowedNamespaces);
        RegistrationRepository.execute(c, "DELETE FROM reuse_manifest_entries WHERE manifest_id=?", draft.manifestId().value());
        insertEntries(c, draft); return draft;
    }

    private ReuseManifest finalizeDraft(Connection c, ReuseManifest manifest) throws SQLException {
        if (manifest.status() != ReuseManifest.ManifestStatus.FINALIZED) throw new IllegalArgumentException("finalized manifest required");
        try (PreparedStatement ps = c.prepareStatement("UPDATE reuse_manifests SET output_hash=?,status='FINALIZED',finalized_at=? WHERE manifest_id=? AND agent_app_id=? AND status='DRAFT'")) {
            ps.setString(1, manifest.outputHash()); ps.setString(2, SqliteWikiStore.now(clock)); ps.setString(3, manifest.manifestId().value()); ps.setString(4, manifest.agentAppId().value());
            if (ps.executeUpdate() != 1) throw new IllegalStateException("manifest absent or no longer draft");
            return manifest;
        }
    }

    public ReuseManifest replaceDraftEntries(ReuseManifest draft, List<String> allowedNamespaces) {
        if (draft.status() != ReuseManifest.ManifestStatus.DRAFT) throw new IllegalArgumentException("draft status required");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                requireOwnedDraft(c, draft);
                for (ReuseManifest.Entry entry : draft.entries()) requireCurrentVisibleAtManifestSnapshot(c, entry.ref(), draft.snapshotId().value(), allowedNamespaces);
                RegistrationRepository.execute(c, "DELETE FROM reuse_manifest_entries WHERE manifest_id=?", draft.manifestId().value());
                insertEntries(c, draft); c.commit(); return draft;
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("manifest entry replacement failed", failure); }
    }

    public ReuseManifest finalizeDraft(ReuseManifest manifest) {
        if (manifest.status() != ReuseManifest.ManifestStatus.FINALIZED) throw new IllegalArgumentException("finalized manifest required");
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE reuse_manifests SET output_hash=?,status='FINALIZED',finalized_at=? WHERE manifest_id=? AND agent_app_id=? AND status='DRAFT'")) {
            ps.setString(1, manifest.outputHash()); ps.setString(2, SqliteWikiStore.now(clock));
            ps.setString(3, manifest.manifestId().value()); ps.setString(4, manifest.agentAppId().value());
            if (ps.executeUpdate() != 1) throw new IllegalStateException("manifest absent or no longer draft");
            return manifest;
        } catch (SQLException failure) { throw new StoreNotReadyException("manifest finalization failed", failure); }
    }

    public Optional<ReuseManifest> findOwned(String manifestId, AgentAppId owner) {
        try (Connection c = store.serviceConnection()) {
            return manifest(c, manifestId).filter(value -> value.agentAppId().equals(owner));
        } catch (SQLException failure) { throw new StoreNotReadyException("manifest read failed", failure); }
    }

    /** Internal reads remain available to controlled bootstrap tests; HTTP must use findOwned. */
    public Optional<ReuseManifest> find(String manifestId) {
        try (Connection c = store.serviceConnection()) { return manifest(c, manifestId); }
        catch (SQLException failure) { throw new StoreNotReadyException("manifest read failed", failure); }
    }

    /**
     * Builds a durable, owner-bound Context Pack. A foreign manifest is rejected before any
     * RevisionRef is inspected, and an unavailable prior reference is deliberately omitted.
     */
    public ContextPack buildContextPack(ContextReuseRequest request, ContextPackId packId, ReuseManifestId manifestDraftId) {
        ContextPack result = planContextPack(request, packId, manifestDraftId);
        persistContextPackDraft(result, request.agentAppId());
        return result;
    }

    /** Persists the draft, operation receipt and audit event in the one transaction that makes a build observable. */
    public OperationRepository.AtomicResult<ContextPack> buildContextPackAtomically(
            Supplier<ContextReuseRequest> request, ContextPackId packId, ReuseManifestId manifestDraftId,
            OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ContextPack> completion) {
        return atomicallyContextPack(key, requestHash, completion, c -> {
            ContextReuseRequest input = request.get();
            ContextPack result = planContextPack(input, packId, manifestDraftId);
            persistContextPackDraft(c, result, input.agentAppId());
            crashAt("STAGED");
            return result;
        });
    }

    private ContextPack planContextPack(ContextReuseRequest request, ContextPackId packId, ReuseManifestId manifestDraftId) {
        var snapshot = store.reads().requireSnapshotForResolution(request.snapshotId());
        Map<ContextPack.Section, List<ContextPack.Entry>> sections = emptySections();
        LinkedHashSet<String> seenItems = new LinkedHashSet<>();
        boolean truncated = false;
        for (String manifestId : request.priorManifestIds()) {
            ReuseManifest manifest = findOwned(manifestId, request.agentAppId())
                    .orElseThrow(() -> new IllegalArgumentException("prior manifest is unavailable"));
            for (ReuseManifest.Entry entry : manifest.entries()) {
                if (!included(entry.ref(), request.include())) continue;
                Optional<ReadRepository.RevisionAuthorizationMetadata> metadata = store.reads()
                        .loadVisibleRevisionAuthorizationMetadata(entry.ref(), request.namespaceSelectors())
                        .filter(value -> value.visibleAt(snapshot.commitSeq()))
                        .filter(ReadRepository.RevisionAuthorizationMetadata::currentlyAvailable);
                if (metadata.isEmpty()) {
                    if (!addWithinBudget(sections, ContextPack.Section.UNAVAILABLE, entry(entry.ref(), UNAVAILABLE_REASON), request)) truncated = true;
                    continue;
                }
                ReadRepository.RevisionAuthorizationMetadata current = metadata.get();
                if (entry.usage() == ReuseManifest.Usage.CONTRADICTED) {
                    if (!addWithinBudget(sections, ContextPack.Section.CONFLICTING, entry(entry.ref(), "PRIOR_CONTRADICTED"), request)) truncated = true;
                    seenItems.add(current.itemId());
                    continue;
                }
                Optional<RevisionRef> head = store.reads().resolveItemHead(current.itemId(), "main", request.snapshotId());
                if (head.isEmpty()) {
                    if (!addWithinBudget(sections, ContextPack.Section.UNAVAILABLE, entry(entry.ref(), UNAVAILABLE_REASON), request)) truncated = true;
                    continue;
                }
                Optional<ReadRepository.RevisionAuthorizationMetadata> authorizedHead = store.reads()
                        .loadVisibleRevisionAuthorizationMetadata(head.get(), request.namespaceSelectors())
                        .filter(value -> value.visibleAt(snapshot.commitSeq()))
                        .filter(ReadRepository.RevisionAuthorizationMetadata::currentlyAvailable);
                if (authorizedHead.isEmpty()) {
                    if (!addWithinBudget(sections, ContextPack.Section.UNAVAILABLE, entry(entry.ref(), UNAVAILABLE_REASON), request)) truncated = true;
                    continue;
                }
                if (!included(head.get(), request.include())) continue;
                if (head.get().equals(entry.ref())) {
                    if (!addWithinBudget(sections, ContextPack.Section.REUSED_UNCHANGED, entry(entry.ref(), "PRIOR_EXACT"), request)) truncated = true;
                } else {
                    if (!addWithinBudget(sections, ContextPack.Section.REUSED_UPDATED, entry(head.get(), "PRIOR_HEAD_UPDATED"), request)) truncated = true;
                }
                seenItems.add(current.itemId());
            }
        }
        var results = store.search().search(new SearchRepository.SearchQuery(request.query(), request.snapshotId(),
                request.namespaceSelectors(), request.maxItems(), snapshot.consistency()));
        // Reaching a budget is not truncation by itself.  Mark the pack truncated only when a
        // candidate is actually omitted; otherwise an exactly fitting ASCII entry would be
        // reported as incomplete merely because its serialized size equals the byte budget.
        for (SearchRepository.SearchHit hit : results.hits()) {
            if (seenItems.contains(hit.itemId())) continue;
            if (!included(hit.ref(), request.include())) continue;
            ContextPack.Entry candidate = new ContextPack.Entry(hit.ref(), hit.matchReasons(), List.of(), List.of());
            if (!addWithinBudget(sections, ContextPack.Section.NEWLY_RETRIEVED, candidate, request)) { truncated = true; break; }
            seenItems.add(hit.itemId());
            if (addRelationNeighbors(sections, seenItems, hit, request)) truncated = true;
        }
        ContextPack result = new ContextPack(packId, request.snapshotId(), snapshot.rankingProfile(), sections, manifestDraftId, truncated);
        return result;
    }

    private void persistContextPackDraft(ContextPack pack, AgentAppId owner) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                persistContextPackDraft(c, pack, owner);
                c.commit();
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("context pack persistence failed", failure); }
    }

    private void persistContextPackDraft(Connection c, ContextPack pack, AgentAppId owner) throws SQLException {
        RegistrationRepository.execute(c,
                "INSERT INTO reuse_manifests(manifest_id,task_fingerprint,agent_app_id,snapshot_id,status,created_at) VALUES(?,?,?,?, 'DRAFT',?)",
                pack.manifestDraftId().value(), "sha256:" + "0".repeat(64), owner.value(), pack.snapshotId().value(), SqliteWikiStore.now(clock));
        RegistrationRepository.execute(c,
                "INSERT INTO context_packs(context_pack_id,manifest_id,agent_app_id,snapshot_id,ranking_profile,truncated,created_at) VALUES(?,?,?,?,?,?,?)",
                pack.contextPackId().value(), pack.manifestDraftId().value(), owner.value(), pack.snapshotId().value(),
                pack.rankingProfile(), pack.truncated() ? 1 : 0, SqliteWikiStore.now(clock));
    }

    private OperationRepository.AtomicResult<ContextPack> atomicallyContextPack(
            OperationRepository.OperationKey key, String requestHash,
            OperationRepository.CompletionFactory<ContextPack> completion, SqlAction<ContextPack> action) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false);
            try {
                OperationRepository.ClaimResult claim = store.operations().claim(c, key, requestHash);
                if (!claim.executionGranted()) { c.commit(); return new OperationRepository.AtomicResult<>(claim.disposition(), null, claim.operation()); }
                ContextPack result = action.apply(c);
                OperationRepository.CompletionDraft receipt = completion.apply(result);
                OperationRepository.OperationRecord completed = store.operations().complete(c, key, requestHash,
                        receipt.responseJson(), receipt.status(), receipt.audit());
                c.commit();
                return new OperationRepository.AtomicResult<>(OperationRepository.ClaimDisposition.CLAIMED, result, completed, true);
            } catch (SQLException | RuntimeException failure) { c.rollback(); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException failure) { throw new StoreNotReadyException("atomic context pack build failed", failure); }
    }

    private void requireOwnedDraft(Connection c, ReuseManifest draft) throws SQLException {
        try (PreparedStatement verify = c.prepareStatement("SELECT 1 FROM reuse_manifests WHERE manifest_id=? AND agent_app_id=? AND status='DRAFT'")) {
            verify.setString(1, draft.manifestId().value()); verify.setString(2, draft.agentAppId().value());
            try (ResultSet result = verify.executeQuery()) { if (!result.next()) throw new IllegalStateException("manifest absent or no longer draft"); }
        }
    }

    private ContextPackDraft requireOwnedContextPack(Connection c, String contextPackId, String snapshotId, AgentAppId owner) throws SQLException {
        try (PreparedStatement query = c.prepareStatement("SELECT manifest_id FROM context_packs WHERE context_pack_id=? AND snapshot_id=? AND agent_app_id=?")) {
            query.setString(1, contextPackId); query.setString(2, snapshotId); query.setString(3, owner.value());
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("context pack is unavailable");
                return new ContextPackDraft(contextPackId, result.getString(1));
            }
        }
    }

    private void requireCurrentVisibleAtManifestSnapshot(Connection c, RevisionRef ref, String snapshotId, List<String> namespaces) throws SQLException {
        var snapshot = store.reads().requireSnapshotForResolution(new wiki.core.ids.SnapshotId(snapshotId));
        Optional<ReadRepository.RevisionAuthorizationMetadata> metadata = store.reads()
                .loadVisibleRevisionAuthorizationMetadata(ref, namespaces)
                .filter(value -> value.visibleAt(snapshot.commitSeq()))
                .filter(ReadRepository.RevisionAuthorizationMetadata::currentlyAvailable);
        if (metadata.isEmpty()) throw new IllegalArgumentException("manifest entry is unavailable");
    }

    private static Map<ContextPack.Section, List<ContextPack.Entry>> emptySections() {
        Map<ContextPack.Section, List<ContextPack.Entry>> sections = new EnumMap<>(ContextPack.Section.class);
        for (ContextPack.Section section : ContextPack.Section.values()) sections.put(section, new ArrayList<>());
        return sections;
    }
    private static int totalEntries(Map<ContextPack.Section, List<ContextPack.Entry>> sections) {
        return sections.values().stream().mapToInt(List::size).sum();
    }
    private static int serializedBytes(Map<ContextPack.Section, List<ContextPack.Entry>> sections) {
        return sections.values().stream().flatMap(List::stream).mapToInt(ReuseRepository::serializedBytes).sum();
    }
    private static int serializedBytes(ContextPack.Entry entry) {
        String relationPath = entry.relationPath().stream()
                .map(step -> "{\"from\":" + quote(step.from()) + ",\"type\":" + quote(step.type()) + ",\"to\":" + quote(step.to()) + "}")
                .collect(java.util.stream.Collectors.joining(","));
        String evidence = entry.evidence().stream().map(ReuseRepository::refJson)
                .collect(java.util.stream.Collectors.joining(","));
        String reasons = entry.matchReasons().stream().map(ReuseRepository::quote)
                .collect(java.util.stream.Collectors.joining(","));
        String value = "{\"ref\":" + refJson(entry.ref()) + ",\"matchReasons\":[" + reasons
                + "],\"relationPath\":[" + relationPath + "],\"evidence\":[" + evidence + "]}";
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    /**
     * Context Packs include a bounded, deterministic two-hop neighborhood for each direct
     * retrieval candidate.  SearchRepository owns visibility, current-revocation and snapshot
     * filtering; this layer only turns its exact relation path into reuse provenance.
     */
    private boolean addRelationNeighbors(Map<ContextPack.Section, List<ContextPack.Entry>> sections,
                                         Set<String> seenItems, SearchRepository.SearchHit hit,
                                         ContextReuseRequest request) {
        SearchRepository.TraversalResult traversal = store.search().traverse(new SearchRepository.TraversalQuery(
                hit.ref(), request.snapshotId(), request.namespaceSelectors(), List.of(), 2, request.maxItems(), null,
                SearchRepository.Direction.BOTH));
        for (SearchRepository.RelationPath path : traversal.paths()) {
            if (seenItems.contains(path.targetItemId())) continue;
            RevisionRef target = targetRef(path);
            if (!included(target, request.include())) continue;
            List<ContextPack.RelationPathStep> relationPath = path.steps().stream()
                    .map(step -> new ContextPack.RelationPathStep(step.from(), step.type(), step.to())).toList();
            List<RevisionRef> evidence = path.steps().stream().map(SearchRepository.RelationStep::relationRef).toList();
            ContextPack.Entry neighbor = new ContextPack.Entry(target, List.of("RELATION_NEIGHBOR"), relationPath, evidence);
            if (!addWithinBudget(sections, ContextPack.Section.NEWLY_RETRIEVED, neighbor, request)) return true;
            seenItems.add(path.targetItemId());
        }
        return traversal.hasMore();
    }

    private static RevisionRef targetRef(SearchRepository.RelationPath path) {
        SearchRepository.RelationStep last = path.steps().get(path.steps().size() - 1);
        if (path.targetItemId().equals(last.from())) return last.fromRef();
        if (path.targetItemId().equals(last.to())) return last.toRef();
        throw new IllegalStateException("relation path target does not match its final edge");
    }

    private static String refJson(RevisionRef ref) {
        return "{\"kind\":" + quote(ref.kind().name()) + ",\"id\":" + quote(ref.id())
                + ",\"revision\":" + ref.revision() + ",\"contentHash\":" + quote(ref.contentHash()) + "}";
    }

    private static String quote(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) escaped.append(String.format("\\u%04x", (int) character));
                    else escaped.append(character);
                }
            }
        }
        return escaped.append('"').toString();
    }
    private static boolean addWithinBudget(Map<ContextPack.Section, List<ContextPack.Entry>> sections,
                                           ContextPack.Section section, ContextPack.Entry candidate,
                                           ContextReuseRequest request) {
        if (totalEntries(sections) >= request.maxItems()) return false;
        if (serializedBytes(sections) + serializedBytes(candidate) > request.maxUtf8Bytes()) return false;
        sections.get(section).add(candidate);
        return true;
    }
    private static boolean included(RevisionRef ref, List<String> include) {
        if (include.isEmpty()) return true;
        Set<String> normalized = include.stream().map(value -> value.toUpperCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        return switch (ref.kind()) {
            case CLAIM -> normalized.contains("CLAIMS");
            case PAGE -> normalized.contains("PAGES");
            case RELATION -> normalized.contains("RELATIONS");
            case REPRESENTATION -> normalized.contains("REPRESENTATION_METADATA");
            default -> false;
        };
    }
    private static ContextPack.Entry entry(RevisionRef ref, String reason) {
        return new ContextPack.Entry(ref, List.of(reason), List.of(), List.of());
    }
    private static void crashAt(String stage) {
        if (stage.equals(System.getProperty("shared-wiki.test.crash.context-pack.stage"))) Runtime.getRuntime().halt(75);
    }
    private void insertEntries(Connection c, ReuseManifest manifest) throws SQLException {
        int i = 0;
        for (ReuseManifest.Entry e : manifest.entries()) RegistrationRepository.execute(c,
                "INSERT INTO reuse_manifest_entries(manifest_id,ordinal,revision_kind,revision_id,revision,content_hash,usage,section_key,quoted) VALUES(?,?,?,?,?,?,?,?,?)",
                manifest.manifestId().value(), i++, e.ref().kind().name(), e.ref().id(), e.ref().revision(), e.ref().contentHash(),
                e.usage().name(), e.sectionKey(), e.quoted() ? 1 : 0);
    }
    private Optional<ReuseManifest> manifest(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT task_fingerprint,agent_app_id,snapshot_id,output_hash,status FROM reuse_manifests WHERE manifest_id=?")) {
            ps.setString(1, id); try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new ReuseManifest(new ReuseManifestId(id), rs.getString(1), new AgentAppId(rs.getString(2)),
                        new wiki.core.ids.SnapshotId(rs.getString(3)), entries(c, id), rs.getString(4), ReuseManifest.ManifestStatus.valueOf(rs.getString(5))));
            }
        }
    }
    private List<ReuseManifest.Entry> entries(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT revision_kind,revision_id,revision,content_hash,usage,section_key,quoted FROM reuse_manifest_entries WHERE manifest_id=? ORDER BY ordinal")) {
            ps.setString(1, id); try (ResultSet rs = ps.executeQuery()) {
                List<ReuseManifest.Entry> values = new ArrayList<>();
                while (rs.next()) values.add(new ReuseManifest.Entry(new RevisionRef(RevisionKind.valueOf(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getString(4)),
                        ReuseManifest.Usage.valueOf(rs.getString(5)), rs.getString(6), rs.getInt(7) == 1));
                return List.copyOf(values);
            }
        }
    }
    private record ContextPackDraft(String contextPackId, String manifestId) { }
    @FunctionalInterface private interface SqlAction<T> { T apply(Connection connection) throws SQLException; }
}
