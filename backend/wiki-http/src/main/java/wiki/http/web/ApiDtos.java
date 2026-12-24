package wiki.http.web;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ApiDtos {
    private ApiDtos() { }
    public record AccessTokenRequest(String agentAppId, String credentialId, String purpose) { }
    public record AccessTokenResponse(String tokenType, String accessToken, Instant expiresAt, List<String> scopes, List<String> namespaceSelectors, String purpose, long policyEpoch) { }
    public record CreateSnapshotRequest(String consistency, String rankingProfile, Integer ttlSeconds) { }
    public record SnapshotResponse(String snapshotId, long commitSeq, long indexRevision, long policyRevision, String rankingProfile, String consistency, Instant expiresAt) { }
    public record MetaResponse(String service, String instanceId, String apiVersion, int protocolMin, int protocolMax, Instant startedAt) { }
    public record PrincipalResponse(String subjectSidHash, String agentAppId, String credentialId, String purpose) { }
    public record LimitsResponse(long maxBodyBytes, int maxPageSize, int maxTraversalDepth, int maxContextItems, long maxContextUtf8Bytes) { }
    public record CapabilitiesResponse(PrincipalResponse principal, List<String> scopes, List<String> namespaceSelectors, String purpose, long policyEpoch, LimitsResponse limits, Map<String, Boolean> features, Map<String,Object> sourceCatalog) { }
    public record RevisionRefResponse(String kind, String id, long revision, String contentHash) { }
    public record ItemResponse(String itemId, String kind, String canonicalKey, String locale, String namespaceId, String lifecycle, String review, String support) { }
    public record HeadResponse(String branch, RevisionRefResponse revisionRef, String headEtag, long commitSeq) { }
    public record GetItemResponse(String snapshotId, ItemResponse item, HeadResponse head) { }
    public record ReadRevisionResponse(RevisionRefResponse ref, String namespaceId, String lifecycle, String review, String support, String sourceStatus, Instant createdAt, Map<String, Object> content, List<Map<String, Object>> references) { }
    public record SearchRequest(String query, String snapshotId, List<String> namespaceSelectors, List<String> kinds, List<String> reviewStatuses, Integer pageSize, String cursor, String mode,
                                List<String> keywords,String vaultId,String pathPrefix,String profile,Boolean foldDuplicates) { }
    public record SearchHitResponse(ItemResponse item, RevisionRefResponse ref, long score, List<String> matchReasons, String snippet, Map<String,Object> passage,
                                    Map<String,Object> source,List<Map<String,Object>> sources) { }
    public record PageInfoResponse(boolean hasMore, String nextCursor) { }
    public record SearchResponse(String snapshotId, String rankingProfile, List<SearchHitResponse> results, PageInfoResponse page, boolean degraded, long indexRevision, long indexLag, Map<String,Object> retrieval) { }
    public record TraverseRequest(String snapshotId, List<RevisionRefResponse> startRefs, String direction, List<String> relationTypes, Integer maxDepth, Integer maxEdges) { }
    public record RelationEdgeResponse(RevisionRefResponse relationRef, RevisionRefResponse from, String relationType, RevisionRefResponse to) { }
    public record TraverseResponse(String snapshotId, List<RevisionRefResponse> nodes, List<RelationEdgeResponse> edges, boolean truncated) { }
    public record BacklinksRequest(String snapshotId, RevisionRefResponse targetRef, List<String> relationTypes, Integer pageSize, String cursor) { }
    public record BacklinksResponse(String snapshotId, RevisionRefResponse targetRef, List<RelationEdgeResponse> backlinks, PageInfoResponse page) { }
    public record ContextBudget(Integer maxItems, Integer maxUtf8Bytes) { }
    public record BuildContextPackRequest(String query, String snapshotId, List<String> priorManifestIds, List<String> namespaceSelectors, ContextBudget budget, List<String> include) { }
    public record ContextPackEntryResponse(RevisionRefResponse ref, List<String> matchReasons, List<Map<String, String>> relationPath, List<RevisionRefResponse> evidence) { }
    public record ContextPackSectionsResponse(List<ContextPackEntryResponse> reusedUnchanged, List<ContextPackEntryResponse> reusedUpdated, List<ContextPackEntryResponse> newlyRetrieved, List<ContextPackEntryResponse> conflicting, List<ContextPackEntryResponse> unavailable) { }
    public record ContextPackResponse(String contextPackId, String snapshotId, String rankingProfile, ContextPackSectionsResponse sections, String manifestDraftId, boolean truncated) { }
    public record CreateManifestRequest(String taskFingerprint, String snapshotId, String contextPackId) { }
    public record ManifestEntryRequest(RevisionRefResponse ref, String usage, String sectionKey, boolean quoted) { }
    public record ReplaceManifestEntriesRequest(List<ManifestEntryRequest> entries) { }
    public record FinalizeManifestRequest(String outputHash) { }
    public record ReuseManifestResponse(String manifestId, String taskFingerprint, String agentAppId, String snapshotId, List<ManifestEntryRequest> entries, String outputHash, String status) { }
    public record RebuildIndexRequest(String index, String mode, Long throughCommitSeq) { }
    public record RebuildIndexResponse(String operationId, String status, Instant requestedAt, Long targetCommitSeq) { }
    public record CreateBackupRequest(String kind, String encryption, String passphraseReference, String description) { }
    public record CreateBackupResponse(String operationId, String backupId, String status, Instant requestedAt) { }
    public record RegistrationRequest(String publisherName, String agentAppId, Map<String, Object> executableIdentity, List<String> requestedScopes, List<String> namespaceSelectors, List<String> purposes, String egress, Map<String, Object> manifest) { }
    public record RegistrationResponse(String requestId, String publisherName, String agentAppId, Map<String, Object> executableIdentity, List<String> requestedScopes, List<String> namespaceSelectors, List<String> purposes, String egress, String status, Instant submittedAt, Instant decidedAt, String credentialId) { }
    public record PageResponse(List<RegistrationResponse> requests, Map<String, Object> page) { }
    public record RotateCredentialRequest(String credentialId, String reason) { }
    public record RotateCredentialResponse(String operationId, String credentialId, long credentialEpoch, Instant rotatedAt, String bootstrapCredential) { }
    public record RevokeCredentialRequest(String credentialId, String reason) { }
    public record RevokeCredentialResponse(String operationId, String credentialId, long credentialEpoch, long policyEpoch, Instant revokedAt) { }
    public record HeadExpectationRequest(String itemId, String branch, String headEtag, Boolean expectedAbsent) { }
    public record ProposalChangeRequest(String op, String clientChangeId, Map<String, Object> payload) { }
    public record CreateProposalRequest(String proposalId, String baseSnapshotId, String purpose, String namespaceId,
                                        List<HeadExpectationRequest> expectedHeads, List<ProposalChangeRequest> changes,
                                        Map<String, Object> clientMetadata) { }
    public record ProposalResponse(String proposalId, String baseSnapshotId, String purpose, String namespaceId,
                                   List<HeadExpectationRequest> expectedHeads, List<ProposalChangeRequest> changes,
                                   String proposalHash, String status, PrincipalResponse createdBy, Instant createdAt,
                                   Instant updatedAt, Map<String, Object> clientMetadata) { }
    public record ProposalDiffChangeResponse(String clientChangeId, String op, RevisionRefResponse beforeRef,
                                             String afterHash, String summary, Map<String, Object> extension) { }
    public record ProposalDiffResponse(String proposalId, String proposalHash, String diffHash,
                                      List<ProposalDiffChangeResponse> changes, List<HeadExpectationRequest> affectedHeads,
                                      List<String> affectedNamespaces, Map<String, Object> extension) { }
    public record ValidationIssueResponse(String severity, String code, String message, String instancePath, String clientChangeId) { }
    public record ValidationResponse(boolean valid, String proposalHash, List<ValidationIssueResponse> issues) { }
    public record ProposalHashRequest(String proposalHash) { }
    public record SubmitProposalRequest(String proposalHash, String message) { }
    public record ApproveProposalRequest(String proposalHash, String diffHash, Instant grantExpiresAt, String reviewNote) { }
    public record RejectProposalRequest(String proposalHash, String decision, String reason) { }
    public record CommitProposalRequest(String proposalHash, String grantId) { }
    public record RebaseProposalRequest(String proposalHash, String ontoSnapshotId, List<HeadExpectationRequest> expectedHeads) { }
    public record RevokeWriteGrantRequest(String proposalHash, String grantId, String reason) { }
    public record PrincipalGrantResponse(String subjectSidHash, String agentAppId, String credentialId) { }
    public record WriteGrantResponse(String grantId, String proposalId, String approvedProposalHash, String baseSnapshotId,
                                     String expectedHeadsHash, PrincipalGrantResponse grantee, List<String> allowedOperations,
                                     List<String> namespaceSelectors, long policyEpoch, int maxUses, Instant expiresAt, String status) { }
    public record ApprovalResponse(String approvalId, String proposalId, String reviewer, String approvedProposalHash,
                                   String diffHash, Instant approvedAt) { }
    public record ApproveProposalResponse(ProposalResponse proposal, ApprovalResponse approval, WriteGrantResponse writeGrant) { }
    public record HeadChangeResponse(String itemId, HeadResponse before, HeadResponse after) { }
    public record CommitProposalResponse(String receiptId, String proposalId, String proposalHash, String grantId, long commitSeq,
                                         List<RevisionRefResponse> revisions, List<HeadChangeResponse> headChanges, String auditId, Instant committedAt) { }
    public record RebaseProposalResponse(ProposalResponse proposal, String previousProposalHash, boolean requiresValidation, boolean requiresApproval) { }
    public record LiveResponse(boolean live) { }
    public record ReadyResponse(boolean ready, String status, String schemaVersion, String migrationState, List<String> degradedReasons) { }
    public record AdminHealthResponse(String status, String canonicalDb, String index, String artifacts, Map<String, Object> wal, long pendingOperations, long outboxBacklog, long diskFreeBytes, List<String> degradedReasons, Instant checkedAt) { }
    public record ProblemResponse(String type, String title, int status, String code, boolean retryable, String requestId, Map<String, Object> details) { }
}
