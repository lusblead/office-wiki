package wiki.http.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import wiki.core.model.Head;
import wiki.core.model.KnowledgeItem;
import wiki.core.model.RevisionRef;
import wiki.core.model.Snapshot;
import wiki.core.proposal.Principal;
import wiki.core.context.ContextPack;
import wiki.core.reuse.ReuseManifest;

/** Typed S2 boundary. Implementations own storage and current credential metadata. */
public interface SharedWikiS2Port {
    BootstrapExchange exchangeBootstrap(
            CommandContext command,
            String agentAppId,
            String credentialId,
            String bootstrapCredential,
            String purpose);

    /** Revalidates credential epoch, policy epoch, purpose and the exact route scope. */
    AuthorizedPrincipal authorize(TokenPrincipal presented, String requiredScope);

    /** Non-secret lookup used only to locate the Agent-isolated Credential Manager target. */
    CredentialBinding credentialBinding(String credentialId);
    String currentSubjectSidHash();

    Capabilities capabilities(AuthorizedPrincipal principal);
    SnapshotResult createSnapshot(
            CommandContext command,
            AuthorizedPrincipal principal,
            String consistency,
            String rankingProfile,
            Integer ttlSeconds);
    SnapshotResult getSnapshot(AuthorizedPrincipal principal, String snapshotId);
    ItemRead getItem(AuthorizedPrincipal principal, String snapshotId, String itemId, String branch);
    RevisionRead getRevision(
            AuthorizedPrincipal principal,
            Optional<String> snapshotId,
            String kind,
            String id,
            long revision,
            boolean includeContent);
    SearchResult search(AuthorizedPrincipal principal, SearchRequest request);
    TraverseResult traverse(AuthorizedPrincipal principal, TraverseRequest request);
    BacklinksResult backlinks(AuthorizedPrincipal principal, BacklinksRequest request);
    ContextPack buildContextPack(CommandContext command, AuthorizedPrincipal principal, ContextPackRequest request);
    ReuseManifest createManifest(CommandContext command, AuthorizedPrincipal principal, ManifestDraft request);
    ReuseManifest replaceManifestEntries(CommandContext command, AuthorizedPrincipal principal, String manifestId,
                                         List<ReuseManifest.Entry> entries);
    ReuseManifest finalizeManifest(CommandContext command, AuthorizedPrincipal principal, String manifestId,
                                   String outputHash);
    ReuseManifest getManifest(AuthorizedPrincipal principal, String manifestId);
    IndexOperation rebuildIndex(CommandContext command, AuthorizedPrincipal principal, String mode, Long throughCommitSeq);
    BackupOperation createBackup(CommandContext command, AuthorizedPrincipal principal, BackupRequest request);
    Registration submitRegistration(CommandContext command, RegistrationDraft draft);
    RegistrationPage listRegistrations(
            AuthorizedPrincipal principal,
            String status,
            Integer pageSize,
            String cursor);
    RotatedCredential rotateCredential(
            CommandContext command,
            AuthorizedPrincipal principal,
            String credentialId,
            String reason);
    RevokedCredential revokeCredential(
            CommandContext command,
            AuthorizedPrincipal principal,
            String credentialId,
            String reason);
    ServiceHealth health();

    record CommandContext(String idempotencyKey, String requestId) {
        public CommandContext {
            idempotencyKey = bounded(idempotencyKey, "Idempotency-Key");
            requestId = bounded(requestId, "X-Request-Id");
        }
        private static String bounded(String value, String name) {
            if (value == null || value.isBlank() || value.length() > 512) {
                throw new IllegalArgumentException(name + " must contain 1..512 characters");
            }
            return value;
        }
    }

    /** All fields are signed. Server authorization still checks them against current metadata. */
    record TokenPrincipal(
            String subjectSidHash,
            String agentAppId,
            String agentInstanceId,
            String credentialId,
            String purpose,
            List<String> scopes,
            List<String> namespaceSelectors,
            long credentialEpoch,
            long policyEpoch,
            String audience,
            String tokenId,
            Instant issuedAt,
            Instant expiresAt) {
        public TokenPrincipal {
            subjectSidHash = required(subjectSidHash, "subjectSidHash");
            agentAppId = required(agentAppId, "agentAppId");
            agentInstanceId = required(agentInstanceId, "agentInstanceId");
            credentialId = required(credentialId, "credentialId");
            purpose = required(purpose, "purpose");
            scopes = requiredValues(scopes, "scopes");
            namespaceSelectors = requiredValues(namespaceSelectors, "namespaceSelectors");
            audience = required(audience, "audience");
            tokenId = required(tokenId, "tokenId");
            if (credentialEpoch < 0 || policyEpoch < 0) throw new IllegalArgumentException("epochs must be non-negative");
            Objects.requireNonNull(issuedAt, "issuedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (!expiresAt.isAfter(issuedAt)) throw new IllegalArgumentException("expiresAt must be after issuedAt");
        }
        private static String required(String value, String name) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
            return value;
        }
        private static List<String> requiredValues(List<String> values, String name) {
            if (values == null || values.isEmpty() || values.stream().anyMatch(value -> value == null || value.isBlank())) {
                throw new IllegalArgumentException(name + " must not be empty");
            }
            return List.copyOf(values);
        }
    }

    record AuthorizedPrincipal(
            Principal principal,
            String agentInstanceId,
            String tokenJti,
            List<String> scopes,
            List<String> namespaceSelectors,
            long credentialEpoch,
            long policyEpoch,
            List<NamespaceGrant> namespaceGrants) {
        public AuthorizedPrincipal {
            Objects.requireNonNull(principal, "principal");
            agentInstanceId = nullableRequired(agentInstanceId, "agentInstanceId");
            tokenJti = nullableRequired(tokenJti, "tokenJti");
            scopes = List.copyOf(scopes);
            namespaceSelectors = List.copyOf(namespaceSelectors);
            namespaceGrants = List.copyOf(namespaceGrants);
            if (credentialEpoch < 0 || policyEpoch < 0) throw new IllegalArgumentException("epochs must be non-negative");
        }

        /** Compatibility constructor for trusted in-process callers with one uniform grant set. */
        public AuthorizedPrincipal(Principal principal, List<String> scopes, List<String> namespaceSelectors,
                                   long credentialEpoch, long policyEpoch) {
            this(principal, null, null, scopes, namespaceSelectors, credentialEpoch, policyEpoch,
                    namespaceSelectors.stream().map(namespace -> new NamespaceGrant(namespace, scopes,
                            List.of(principal.purpose() == null ? "unspecified" : principal.purpose().name().toLowerCase()))).toList());
        }
        private static String nullableRequired(String value, String name) {
            if (value != null && value.isBlank()) throw new IllegalArgumentException(name + " must not be blank when provided");
            return value;
        }
    }
    record NamespaceGrant(String namespaceId, List<String> scopes, List<String> purposes) {
        public NamespaceGrant {
            if (namespaceId == null || namespaceId.isBlank()) throw new IllegalArgumentException("namespaceId must not be blank");
            scopes = List.copyOf(scopes);
            purposes = List.copyOf(purposes);
        }
    }
    record CredentialBinding(String agentAppId, String credentialId) { }

    /** The port supplies current identity/epoch facts; HTTP creates aud/jti/iat itself. */
    record BootstrapExchange(
            String subjectSidHash,
            String agentAppId,
            String agentInstanceId,
            String credentialId,
            String purpose,
            long credentialEpoch,
            long policyEpoch,
            Instant expiresAt,
            List<String> scopes,
            List<String> namespaceSelectors) {
        public BootstrapExchange {
            scopes = List.copyOf(scopes);
            namespaceSelectors = List.copyOf(namespaceSelectors);
        }
    }

    record ResponseMetadata(
            String etag,
            String snapshotId,
            Long commitSeq,
            Long policyRevision,
            Long indexRevision) { }
    record SnapshotResult(Snapshot snapshot, ResponseMetadata metadata) { }
    record Capabilities(
            List<String> scopes,
            List<String> namespaceSelectors,
            String purpose,
            long policyEpoch,
            Limits limits, Map<String,Object> sourceCatalog) {
        public Capabilities(List<String> scopes,List<String> namespaceSelectors,String purpose,long policyEpoch,Limits limits) {
            this(scopes,namespaceSelectors,purpose,policyEpoch,limits,Map.of());
        }
    }
    record Limits(
            long maxBodyBytes,
            int maxPageSize,
            int maxTraversalDepth,
            int maxContextItems,
            long maxContextUtf8Bytes) { }
    record ItemRead(KnowledgeItem item, Head head, ResponseMetadata metadata) { }
    record RevisionRead(
            RevisionRef ref,
            String namespaceId,
            String lifecycle,
            String review,
            String support,
            String sourceStatus,
            Instant createdAt,
            Map<String, Object> content,
            List<Map<String, Object>> references,
            ResponseMetadata metadata) { }
    record SearchRequest(String query, String snapshotId, List<String> namespaceSelectors, List<String> kinds,
                         List<String> reviewStatuses, int pageSize, String cursor, String mode,
                         List<String> keywords,String vaultId,String pathPrefix,String profile,Boolean foldDuplicates) {
        public SearchRequest(String query,String snapshotId,List<String>namespaceSelectors,List<String>kinds,List<String>reviewStatuses,int pageSize,String cursor,String mode) {
            this(query,snapshotId,namespaceSelectors,kinds,reviewStatuses,pageSize,cursor,mode,null,null,null,null,null);
        }
        public SearchRequest(String query,String snapshotId,List<String>namespaceSelectors,List<String>kinds,List<String>reviewStatuses,int pageSize,String cursor) {
            this(query,snapshotId,namespaceSelectors,kinds,reviewStatuses,pageSize,cursor,null);
        }
    }
    record SearchHit(KnowledgeItem item, RevisionRef ref, long score, List<String> matchReasons, String snippet, Map<String,Object> passage,
                     Map<String,Object> source,List<Map<String,Object>> sources) {
        public SearchHit(KnowledgeItem item,RevisionRef ref,long score,List<String>matchReasons,String snippet,Map<String,Object> passage){this(item,ref,score,matchReasons,snippet,passage,Map.of(),List.of());}
        public SearchHit(KnowledgeItem item,RevisionRef ref,long score,List<String>matchReasons,String snippet){this(item,ref,score,matchReasons,snippet,null);}
    }
    record SearchResult(String snapshotId, String rankingProfile, List<SearchHit> results, String nextCursor,
                        boolean hasMore, boolean degraded, long indexRevision, long indexLag, Map<String,Object> retrieval) {
        public SearchResult(String snapshotId,String rankingProfile,List<SearchHit>results,String nextCursor,boolean hasMore,boolean degraded,long indexRevision,long indexLag){
            this(snapshotId,rankingProfile,results,nextCursor,hasMore,degraded,indexRevision,indexLag,Map.of());
        }
    }
    record TraverseRequest(String snapshotId, List<RevisionRef> startRefs, String direction,
                           List<String> relationTypes, int maxDepth, int maxEdges) { }
    record RelationEdge(RevisionRef relationRef, RevisionRef from, String relationType, RevisionRef to) { }
    record TraverseResult(String snapshotId, List<RevisionRef> nodes, List<RelationEdge> edges, boolean truncated,
                          String nextCursor) {
        public TraverseResult(String snapshotId, List<RevisionRef> nodes, List<RelationEdge> edges, boolean truncated) {
            this(snapshotId, nodes, edges, truncated, null);
        }
    }
    record BacklinksRequest(String snapshotId, RevisionRef targetRef, List<String> relationTypes,
                            int pageSize, String cursor) { }
    record BacklinksResult(String snapshotId, RevisionRef targetRef, List<RelationEdge> backlinks,
                           String nextCursor, boolean hasMore) { }
    record ContextPackRequest(String query, String snapshotId, List<String> priorManifestIds,
                              List<String> namespaceSelectors, int maxItems, int maxUtf8Bytes,
                              List<String> include) { }
    record ManifestDraft(String taskFingerprint, String snapshotId, String contextPackId) { }
    record IndexOperation(String operationId, String status, Instant requestedAt, Long targetCommitSeq) { }
    record BackupRequest(String kind, String encryption, String passphraseReference, String description) { }
    record BackupOperation(String operationId, String backupId, String status, Instant requestedAt) { }
    record RegistrationDraft(
            String publisherName,
            String agentAppId,
            Map<String, Object> executableIdentity,
            List<String> requestedScopes,
            List<String> namespaceSelectors,
            List<String> purposes,
            String egress,
            Map<String, Object> manifest) { }
    record Registration(
            String requestId,
            String publisherName,
            String agentAppId,
            Map<String, Object> executableIdentity,
            List<String> requestedScopes,
            List<String> namespaceSelectors,
            List<String> purposes,
            String egress,
            String status,
            Instant submittedAt,
            Instant decidedAt,
            String credentialIdPlaceholder) { }
    record RegistrationPage(List<Registration> requests, String nextCursor, boolean hasMore) {
        public RegistrationPage { requests = List.copyOf(requests); }
    }
    record RotatedCredential(
            String operationId,
            String credentialId,
            long credentialEpoch,
            Instant rotatedAt,
            String bootstrapCredential) { }
    record RevokedCredential(
            String operationId,
            String credentialId,
            long credentialEpoch,
            long policyEpoch,
            Instant revokedAt) { }
    record ServiceHealth(
            String status,
            String canonicalDb,
            String schemaVersion,
            String migrationState,
            List<String> degradedReasons,
            String index,
            String artifacts,
            long pendingOperations,
            long outboxBacklog,
            long diskFreeBytes,
            Instant checkedAt) { }
}
