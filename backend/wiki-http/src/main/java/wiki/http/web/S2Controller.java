package wiki.http.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import wiki.http.application.ApiException;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.application.port.SharedWikiS4Port;
import wiki.http.security.HmacTokenService;
import wiki.http.security.PrincipalContext;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.reuse.ReuseManifest;
import wiki.core.ids.ItemId;
import wiki.core.ids.ProposalId;
import wiki.core.ids.SnapshotId;
import wiki.core.ids.WriteGrantId;
import wiki.core.ids.NamespaceId;
import wiki.core.proposal.HeadExpectation;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalOperation;
import wiki.core.proposal.ProposalPurpose;
import wiki.core.proposal.ProposalRequests;
import wiki.core.proposal.ProposalStatus;
import wiki.core.proposal.VerifiedProposalHash;
import wiki.core.proposal.WriteGrantRevocationRequest;

/** S2 only: authenticated metadata, snapshots and exact reads. No S3+ route is declared. */
@RestController
@RequestMapping("/api/wiki/v1")
public final class S2Controller {
    private final SharedWikiS2Port service;
    private final HmacTokenService tokens;
    private final JsonNode openApi;
    private final ServiceIdentity serviceIdentity;
    private final Clock clock;

    @Autowired
    public S2Controller(SharedWikiS2Port service, HmacTokenService tokens, JsonNode openApi, ServiceIdentity serviceIdentity) {
        this(service, tokens, openApi, serviceIdentity, Clock.systemUTC());
    }

    S2Controller(SharedWikiS2Port service, HmacTokenService tokens, JsonNode openApi, ServiceIdentity serviceIdentity, Clock clock) {
        this.service = service;
        this.tokens = tokens;
        this.openApi = openApi;
        this.serviceIdentity = serviceIdentity;
        this.clock = clock;
    }

    @PostMapping("/auth/token")
    public ApiDtos.AccessTokenResponse exchangeToken(
            HttpServletRequest servletRequest,
            @RequestHeader("X-Wiki-Bootstrap-Credential") String bootstrap,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ApiDtos.AccessTokenRequest request) {
        require(request.agentAppId(), "agentAppId");
        require(request.credentialId(), "credentialId");
        require(request.purpose(), "purpose");
        var exchange = service.exchangeBootstrap(
                command(servletRequest, idempotencyKey),
                request.agentAppId(),
                request.credentialId(),
                bootstrap,
                request.purpose());
        Instant issuedAt = Instant.now(clock);
        var principal = new SharedWikiS2Port.TokenPrincipal(
                exchange.subjectSidHash(),
                exchange.agentAppId(),
                exchange.agentInstanceId(),
                exchange.credentialId(),
                exchange.purpose(),
                exchange.scopes(),
                exchange.namespaceSelectors(),
                exchange.credentialEpoch(),
                exchange.policyEpoch(),
                HmacTokenService.AUDIENCE,
                "tok_" + UUID.randomUUID(),
                issuedAt,
                exchange.expiresAt());
        return new ApiDtos.AccessTokenResponse(
                "Bearer",
                tokens.issue(principal),
                principal.expiresAt(),
                exchange.scopes(),
                exchange.namespaceSelectors(),
                principal.purpose(),
                principal.policyEpoch());
    }

    @GetMapping("/meta")
    public ApiDtos.MetaResponse meta() {
        principalWithScope("wiki.meta");
        return new ApiDtos.MetaResponse("shared-knowledge-wiki", serviceIdentity.instanceId(), "v1", 1, 1, serviceIdentity.startedAt());
    }

    @GetMapping("/capabilities")
    public ApiDtos.CapabilitiesResponse capabilities() {
        var principal = principalWithScope("wiki.meta");
        var caps = service.capabilities(principal);
        return new ApiDtos.CapabilitiesResponse(
                principal(principal),
                caps.scopes(),
                caps.namespaceSelectors(),
                caps.purpose(),
                caps.policyEpoch(),
                limits(caps.limits()),
                Map.of(
                        "search", caps.scopes().contains("wiki.search"),
                        "traverse", caps.scopes().contains("wiki.read"),
                        "contextPacks", caps.scopes().contains("wiki.read"),
                        "proposals", caps.scopes().contains("wiki.propose"),
                        "review", caps.scopes().contains("wiki.review"),
                        "commit", caps.scopes().contains("wiki.commit.approved"),
                        "events", false), caps.sourceCatalog());
    }

    @PostMapping("/search")
    public ApiDtos.SearchResponse search(@RequestBody ApiDtos.SearchRequest request) {
        require(request.query(), "query"); require(request.snapshotId(), "snapshotId");
        if (request.namespaceSelectors() == null || request.namespaceSelectors().isEmpty()) throw ApiException.validation("namespaceSelectors are required");
        int size = request.pageSize() == null ? 20 : request.pageSize();
        return HttpMappers.search(service.search(principalWithScope("wiki.search"), new SharedWikiS2Port.SearchRequest(request.query(), request.snapshotId(), request.namespaceSelectors(), request.kinds(), request.reviewStatuses(), size, request.cursor(), request.mode(),
                request.keywords(),request.vaultId(),request.pathPrefix(),request.profile(),request.foldDuplicates())));
    }

    @PostMapping("/relations:traverse")
    public ApiDtos.TraverseResponse traverse(@RequestBody ApiDtos.TraverseRequest request) {
        if (request.startRefs() == null || request.startRefs().isEmpty()) throw ApiException.validation("startRefs are required");
        var result = service.traverse(principalWithScope("wiki.read"), new SharedWikiS2Port.TraverseRequest(request.snapshotId(), request.startRefs().stream().map(S2Controller::ref).toList(), request.direction(), request.relationTypes(), request.maxDepth() == null ? 1 : request.maxDepth(), request.maxEdges() == null ? 100 : request.maxEdges()));
        return new ApiDtos.TraverseResponse(result.snapshotId(), result.nodes().stream().map(HttpMappers::ref).toList(), result.edges().stream().map(HttpMappers::edge).toList(), result.truncated());
    }

    @PostMapping("/backlinks:query")
    public ApiDtos.BacklinksResponse backlinks(@RequestBody ApiDtos.BacklinksRequest request) {
        if (request.targetRef() == null) throw ApiException.validation("targetRef is required");
        var result = service.backlinks(principalWithScope("wiki.read"), new SharedWikiS2Port.BacklinksRequest(request.snapshotId(), ref(request.targetRef()), request.relationTypes(), request.pageSize() == null ? 20 : request.pageSize(), request.cursor()));
        return new ApiDtos.BacklinksResponse(result.snapshotId(), HttpMappers.ref(result.targetRef()), result.backlinks().stream().map(HttpMappers::edge).toList(), new ApiDtos.PageInfoResponse(result.hasMore(), result.nextCursor()));
    }

    @PostMapping("/context-packs:build")
    public ApiDtos.ContextPackResponse contextPack(HttpServletRequest servletRequest,
                                                   @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                   @RequestBody ApiDtos.BuildContextPackRequest request) {
        if (request.budget() == null) throw ApiException.validation("budget is required");
        return HttpMappers.contextPack(service.buildContextPack(command(servletRequest, idempotencyKey), principalWithScope("wiki.read"), new SharedWikiS2Port.ContextPackRequest(request.query(), request.snapshotId(), nullToEmpty(request.priorManifestIds()), request.namespaceSelectors(), request.budget().maxItems(), request.budget().maxUtf8Bytes(), request.include())));
    }

    @PostMapping("/reuse-manifests")
    public ResponseEntity<ApiDtos.ReuseManifestResponse> createManifest(HttpServletRequest servletRequest, @RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody ApiDtos.CreateManifestRequest request) {
        var value = service.createManifest(command(servletRequest, idempotencyKey), principalWithScope("wiki.read"), new SharedWikiS2Port.ManifestDraft(request.taskFingerprint(), request.snapshotId(), request.contextPackId()));
        return ResponseEntity.status(201).body(HttpMappers.manifest(value));
    }

    @PutMapping("/reuse-manifests/{id}/entries")
    public ApiDtos.ReuseManifestResponse replaceManifestEntries(HttpServletRequest servletRequest, @RequestHeader("Idempotency-Key") String idempotencyKey, @PathVariable("id") String id, @RequestBody ApiDtos.ReplaceManifestEntriesRequest request) {
        var entries = request.entries().stream().map(entry -> new ReuseManifest.Entry(ref(entry.ref()), ReuseManifest.Usage.valueOf(entry.usage()), entry.sectionKey(), entry.quoted())).toList();
        return HttpMappers.manifest(service.replaceManifestEntries(command(servletRequest, idempotencyKey), principalWithScope("wiki.read"), id, entries));
    }

    @PostMapping("/reuse-manifests/{id}:finalize")
    public ApiDtos.ReuseManifestResponse finalizeManifest(HttpServletRequest servletRequest, @RequestHeader("Idempotency-Key") String idempotencyKey, @PathVariable("id") String id, @RequestBody ApiDtos.FinalizeManifestRequest request) {
        return HttpMappers.manifest(service.finalizeManifest(command(servletRequest, idempotencyKey), principalWithScope("wiki.read"), id, request.outputHash()));
    }

    @GetMapping("/reuse-manifests/{id}")
    public ApiDtos.ReuseManifestResponse getManifest(@PathVariable("id") String id) { return HttpMappers.manifest(service.getManifest(principalWithScope("wiki.read"), id)); }

    @PostMapping("/admin/index:rebuild")
    public ResponseEntity<ApiDtos.RebuildIndexResponse> rebuildIndex(HttpServletRequest servletRequest, @RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody ApiDtos.RebuildIndexRequest request) {
        var value = service.rebuildIndex(command(servletRequest, idempotencyKey), principalWithScope("wiki.admin"), request.mode(), request.throughCommitSeq());
        return ResponseEntity.accepted().body(new ApiDtos.RebuildIndexResponse(value.operationId(), value.status(), value.requestedAt(), value.targetCommitSeq()));
    }

    @PostMapping("/admin/backups")
    public ResponseEntity<ApiDtos.CreateBackupResponse> createBackup(HttpServletRequest servletRequest, @RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody ApiDtos.CreateBackupRequest request) {
        var value = service.createBackup(command(servletRequest, idempotencyKey), principalWithScope("wiki.admin"), new SharedWikiS2Port.BackupRequest(request.kind(), request.encryption(), request.passphraseReference(), request.description()));
        return ResponseEntity.accepted().body(new ApiDtos.CreateBackupResponse(value.operationId(), value.backupId(), value.status(), value.requestedAt()));
    }

    @PostMapping("/snapshots")
    public ResponseEntity<ApiDtos.SnapshotResponse> createSnapshot(
            HttpServletRequest servletRequest,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ApiDtos.CreateSnapshotRequest request) {
        require(request.consistency(), "consistency");
        var result = service.createSnapshot(
                command(servletRequest, idempotencyKey),
                principalWithScope("wiki.read"),
                request.consistency(),
                request.rankingProfile(),
                request.ttlSeconds());
        return ResponseEntity.status(201)
                .headers(ResponseHeaders.from(result.metadata()))
                .body(HttpMappers.snapshot(result.snapshot()));
    }

    @GetMapping("/snapshots/{id}")
    public ResponseEntity<ApiDtos.SnapshotResponse> getSnapshot(@PathVariable("id") String id) {
        var result = service.getSnapshot(principalWithScope("wiki.read"), id);
        return ResponseEntity.ok().headers(ResponseHeaders.from(result.metadata())).body(HttpMappers.snapshot(result.snapshot()));
    }

    @GetMapping("/items/{id}")
    public ResponseEntity<ApiDtos.GetItemResponse> getItem(
            @PathVariable("id") String id,
            @RequestParam("snapshotId") String snapshotId,
            @RequestParam(name = "branch", defaultValue = "main") String branch) {
        var result = service.getItem(principalWithScope("wiki.read"), snapshotId, id, branch);
        return ResponseEntity.ok().headers(ResponseHeaders.from(result.metadata())).body(HttpMappers.item(snapshotId, result));
    }

    @GetMapping("/pages/{id}/revisions/{revision}")
    public ResponseEntity<ApiDtos.ReadRevisionResponse> page(
            @PathVariable("id") String id,
            @PathVariable("revision") long revision,
            @RequestParam(name = "snapshotId", required = false) String snapshotId,
            @RequestParam(name = "includeContent", defaultValue = "true") boolean includeContent) {
        return read("page", id, revision, snapshotId, includeContent);
    }

    @GetMapping("/claims/{id}/revisions/{revision}")
    public ResponseEntity<ApiDtos.ReadRevisionResponse> claim(
            @PathVariable("id") String id,
            @PathVariable("revision") long revision,
            @RequestParam(name = "snapshotId", required = false) String snapshotId,
            @RequestParam(name = "includeContent", defaultValue = "true") boolean includeContent) {
        return read("claim", id, revision, snapshotId, includeContent);
    }

    @GetMapping("/representations/{id}/revisions/{revision}")
    public ResponseEntity<ApiDtos.ReadRevisionResponse> representation(
            @PathVariable("id") String id,
            @PathVariable("revision") long revision,
            @RequestParam(name = "snapshotId", required = false) String snapshotId,
            @RequestParam(name = "includeContent", defaultValue = "true") boolean includeContent) {
        return read("representation", id, revision, snapshotId, includeContent);
    }

    @PostMapping("/registration-requests")
    public ResponseEntity<ApiDtos.RegistrationResponse> register(
            HttpServletRequest servletRequest,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ApiDtos.RegistrationRequest request) {
        validateRegistration(request);
        var result = service.submitRegistration(
                command(servletRequest, idempotencyKey),
                new SharedWikiS2Port.RegistrationDraft(
                        request.publisherName(),
                        request.agentAppId(),
                        request.executableIdentity(),
                        request.requestedScopes(),
                        request.namespaceSelectors(),
                        request.purposes(),
                        request.egress(),
                        request.manifest()));
        return ResponseEntity.accepted().body(HttpMappers.registration(result));
    }

    @GetMapping("/admin/registration-requests")
    public ApiDtos.PageResponse registrations(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "pageSize", required = false) Integer pageSize,
            @RequestParam(name = "cursor", required = false) String cursor) {
        var page = service.listRegistrations(principalWithScope("wiki.admin"), status, pageSize, cursor);
        var values = page.requests().stream().map(HttpMappers::registration).toList();
        Map<String, Object> metadata = page.nextCursor() == null
                ? Map.of("hasMore", page.hasMore())
                : Map.of("hasMore", page.hasMore(), "nextCursor", page.nextCursor());
        return new ApiDtos.PageResponse(values, metadata);
    }

    @PostMapping("/admin/credentials:rotate")
    public ApiDtos.RotateCredentialResponse rotate(
            HttpServletRequest servletRequest,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ApiDtos.RotateCredentialRequest request) {
        require(request.credentialId(), "credentialId");
        require(request.reason(), "reason");
        var result = service.rotateCredential(
                command(servletRequest, idempotencyKey),
                principalWithScope("wiki.admin"),
                request.credentialId(),
                request.reason());
        return new ApiDtos.RotateCredentialResponse(
                result.operationId(), result.credentialId(), result.credentialEpoch(), result.rotatedAt(), result.bootstrapCredential());
    }

    @PostMapping("/admin/credentials:revoke")
    public ApiDtos.RevokeCredentialResponse revoke(
            HttpServletRequest servletRequest,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody ApiDtos.RevokeCredentialRequest request) {
        require(request.credentialId(), "credentialId");
        require(request.reason(), "reason");
        var result = service.revokeCredential(
                command(servletRequest, idempotencyKey),
                principalWithScope("wiki.admin"),
                request.credentialId(),
                request.reason());
        return new ApiDtos.RevokeCredentialResponse(
                result.operationId(), result.credentialId(), result.credentialEpoch(), result.policyEpoch(), result.revokedAt());
    }

    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public JsonNode openApi() { return openApi; }

    @PostMapping("/proposals")
    public ResponseEntity<ApiDtos.ProposalResponse> createProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @RequestBody ApiDtos.CreateProposalRequest body) {
        var value = s4().createProposal(command(request, key), principalWithScope("wiki.propose"), proposal(body));
        return ResponseEntity.status(201).body(HttpMappers.proposal(value));
    }
    @GetMapping("/proposals/{id}") public ApiDtos.ProposalResponse getProposal(@PathVariable("id") String id) { return HttpMappers.proposal(s4().getProposal(principalWithScope("wiki.propose.read"), id)); }
    @GetMapping("/proposals/{id}/diff") public ApiDtos.ProposalDiffResponse diff(@PathVariable("id") String id) { return HttpMappers.diff(s4().getProposalDiff(principalWithScope("wiki.propose.read"), id)); }
    @PostMapping("/proposals/{id}:validate") public ApiDtos.ValidationResponse validateProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.ProposalHashRequest body) { return HttpMappers.validation(s4().validateProposal(command(request,key),principalWithScope("wiki.propose"),new ProposalRequests.Validate(new ProposalId(id),hash(body.proposalHash())))); }
    @PostMapping("/proposals/{id}:submit") public ApiDtos.ProposalResponse submitProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.SubmitProposalRequest body) { return HttpMappers.proposal(s4().submitProposal(command(request,key),principalWithScope("wiki.propose"),new ProposalRequests.Submit(new ProposalId(id),hash(body.proposalHash()),body.message()))); }
    @PostMapping("/proposals/{id}:approve") public ApiDtos.ApproveProposalResponse approveProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.ApproveProposalRequest body) { var value=s4().approveProposal(command(request,key),principalWithScope("wiki.review"),new ProposalRequests.Approve(new ProposalId(id),hash(body.proposalHash()),hash(body.diffHash()),body.grantExpiresAt(),body.reviewNote())); return new ApiDtos.ApproveProposalResponse(HttpMappers.proposal(value.proposal()),HttpMappers.approval(value.approval()),HttpMappers.grant(value.writeGrant())); }
    @PostMapping("/proposals/{id}:reject") public ApiDtos.ProposalResponse rejectProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.RejectProposalRequest body) { return HttpMappers.proposal(s4().rejectProposal(command(request,key),principalWithScope("wiki.review"),new ProposalRequests.Reject(new ProposalId(id),hash(body.proposalHash()),ProposalRequests.Reject.Decision.valueOf(body.decision()),body.reason()))); }
    @GetMapping("/proposals/{id}/write-grant") public ApiDtos.WriteGrantResponse grant(@PathVariable("id") String id) { return HttpMappers.grant(s4().getWriteGrant(principalWithScope("wiki.commit.approved"),id)); }
    @PostMapping("/proposals/{id}:rebase") public ApiDtos.RebaseProposalResponse rebaseProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.RebaseProposalRequest body) { var value=s4().rebaseProposal(command(request,key),principalWithScope("wiki.propose"),new ProposalRequests.Rebase(new ProposalId(id),hash(body.proposalHash()),new SnapshotId(body.ontoSnapshotId()),heads(body.expectedHeads()))); return new ApiDtos.RebaseProposalResponse(HttpMappers.proposal(value.proposal()),value.previousProposalHash().value(),true,true); }
    @PostMapping("/proposals/{id}:commit") public ApiDtos.CommitProposalResponse commitProposal(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.CommitProposalRequest body) { var value=s4().commitProposal(command(request,key),principalWithScope("wiki.commit.approved"),new ProposalRequests.Commit(new ProposalId(id),hash(body.proposalHash()),new WriteGrantId(body.grantId()))); return HttpMappers.commit(value,id); }
    @PostMapping("/proposals/{id}/write-grant:revoke") public ApiDtos.WriteGrantResponse revokeWriteGrant(HttpServletRequest request, @RequestHeader("Idempotency-Key") String key, @PathVariable("id") String id, @RequestBody ApiDtos.RevokeWriteGrantRequest body) { return HttpMappers.grant(s4().revokeWriteGrant(command(request,key),principalWithScope("wiki.review"),new WriteGrantRevocationRequest(new ProposalId(id),hash(body.proposalHash()),new WriteGrantId(body.grantId()),body.reason()))); }

    private ResponseEntity<ApiDtos.ReadRevisionResponse> read(
            String kind,
            String id,
            long revision,
            String snapshotId,
            boolean includeContent) {
        var result = service.getRevision(
                principalWithScope("wiki.read"),
                Optional.ofNullable(snapshotId),
                kind,
                id,
                revision,
                includeContent);
        return ResponseEntity.ok().headers(ResponseHeaders.from(result.metadata())).body(HttpMappers.revision(result));
    }

    private SharedWikiS2Port.AuthorizedPrincipal principalWithScope(String scope) {
        var principal = PrincipalContext.require();
        if (!principal.scopes().contains(scope)) throw ApiException.scopeDenied();
        return principal;
    }
    private SharedWikiS4Port s4() { if (service instanceof SharedWikiS4Port value) return value; throw ApiException.serviceNotReady(); }
    private static VerifiedProposalHash hash(String value) { return new VerifiedProposalHash(value); }
    private static List<HeadExpectation> heads(List<ApiDtos.HeadExpectationRequest> values) {
        if (values == null) throw ApiException.validation("expectedHeads is required");
        return values.stream().map(value -> {
            boolean absent = Boolean.TRUE.equals(value.expectedAbsent());
            if (absent == (value.headEtag() != null)) throw ApiException.validation("exactly one of headEtag or expectedAbsent is required");
            ItemId itemId = new ItemId(value.itemId());
            if (absent) return value.branch() == null ? HeadExpectation.expectedAbsent(itemId) : HeadExpectation.expectedAbsent(itemId, value.branch());
            return value.branch() == null ? new HeadExpectation(itemId, value.headEtag()) : new HeadExpectation(itemId, value.branch(), value.headEtag());
        }).toList();
    }
    private static Proposal proposal(ApiDtos.CreateProposalRequest value) { if(value.changes()==null||value.changes().isEmpty()) throw ApiException.validation("changes is required"); return new Proposal(new ProposalId(value.proposalId()),new SnapshotId(value.baseSnapshotId()),new NamespaceId(value.namespaceId()),ProposalPurpose.valueOf(value.purpose().toUpperCase()),heads(value.expectedHeads()),value.changes().stream().map(change->new Proposal.Change(ProposalOperation.valueOf(change.op()),change.clientChangeId(),change.payload())).toList(),ProposalStatus.DRAFT,value.clientMetadata()==null?Map.of():value.clientMetadata()); }

    private SharedWikiS2Port.CommandContext command(HttpServletRequest request, String idempotencyKey) {
        Object requestId = request.getAttribute(RequestContext.REQUEST_ID_ATTRIBUTE);
        if (requestId == null) throw ApiException.validation("X-Request-Id is unavailable");
        try {
            return new SharedWikiS2Port.CommandContext(idempotencyKey, requestId.toString());
        } catch (IllegalArgumentException failure) {
            throw ApiException.validation(failure.getMessage());
        }
    }

    private static ApiDtos.PrincipalResponse principal(SharedWikiS2Port.AuthorizedPrincipal source) {
        var principal = source.principal();
        return new ApiDtos.PrincipalResponse(
                principal.subjectSidHash(),
                principal.agentAppId().value(),
                principal.credentialId().value(),
                principal.purpose() == null ? null : principal.purpose().name().toLowerCase());
    }

    private static ApiDtos.LimitsResponse limits(SharedWikiS2Port.Limits source) {
        return new ApiDtos.LimitsResponse(
                source.maxBodyBytes(),
                source.maxPageSize(),
                source.maxTraversalDepth(),
                source.maxContextItems(),
                source.maxContextUtf8Bytes());
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) throw ApiException.validation(name + " is required");
    }

    private static void validateRegistration(ApiDtos.RegistrationRequest request) {
        require(request.publisherName(), "publisherName");
        require(request.agentAppId(), "agentAppId");
        if (request.executableIdentity() == null || request.executableIdentity().isEmpty()
                || request.requestedScopes() == null || request.requestedScopes().isEmpty()
                || request.namespaceSelectors() == null || request.namespaceSelectors().isEmpty()
                || request.purposes() == null || request.purposes().isEmpty()) {
            throw ApiException.validation("registration request is incomplete");
        }
        require(request.egress(), "egress");
    }

    private static RevisionRef ref(ApiDtos.RevisionRefResponse value) {
        try { return new RevisionRef(RevisionKind.valueOf(value.kind().toUpperCase()), value.id(), value.revision(), value.contentHash()); }
        catch (RuntimeException failure) { throw ApiException.validation("invalid RevisionRef"); }
    }
    private static <T> java.util.List<T> nullToEmpty(java.util.List<T> values) { return values == null ? java.util.List.of() : values; }
}
