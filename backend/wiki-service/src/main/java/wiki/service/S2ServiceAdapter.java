package wiki.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.CredentialId;
import wiki.core.ids.ItemId;
import wiki.core.ids.NamespaceId;
import wiki.core.ids.SnapshotId;
import wiki.core.ids.ContextPackId;
import wiki.core.ids.ReuseManifestId;
import wiki.core.model.Head;
import wiki.core.model.KnowledgeItem;
import wiki.core.model.ReviewStatus;
import wiki.core.model.OperationReceipt.CompletionStatus;
import wiki.core.model.RevisionKind;
import wiki.core.model.Snapshot;
import wiki.core.proposal.Principal;
import wiki.core.proposal.PrincipalPurpose;
import wiki.core.context.ContextPack;
import wiki.core.reuse.ContextReuseRequest;
import wiki.core.reuse.ReuseManifest;
import wiki.http.application.ApiException;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.http.application.port.SharedWikiS4Port;
import wiki.core.ids.ProposalId;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalContentHash;
import wiki.core.proposal.ProposalDiff;
import wiki.core.proposal.ProposalRequests;
import wiki.core.proposal.ValidationReport;
import wiki.core.proposal.WriteGrant;
import wiki.core.proposal.WriteGrantRevocationRequest;
import wiki.core.port.SharedWikiProposalPort;
import wiki.storage.sqlite.ProposalRepository;
import wiki.storage.sqlite.IdempotencyKeyReusedException;
import wiki.storage.sqlite.OperationRepository;
import wiki.storage.sqlite.ReadRepository;
import wiki.storage.sqlite.RegistrationRepository;
import wiki.storage.sqlite.SqliteWikiStore;
import wiki.storage.sqlite.StoreNotReadyException;
import wiki.storage.sqlite.SearchRepository;
import wiki.storage.sqlite.SearchIndexDegradedException;
import wiki.service.semantic.OfficeSearch;
import wiki.storage.sqlite.HybridCatalog;

/** Production S2 application adapter. It exposes no JDBC or filesystem handle to HTTP. */
public final class S2ServiceAdapter implements SharedWikiS4Port, wiki.http.application.port.SourceMirrorPort {
    public static final String VAULT_ID = "vlt_local";
    public static final String DEFAULT_NAMESPACE = "shared.local";
    private static final int DEFAULT_TTL_SECONDS = 900;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TOKEN_ROUTE = "POST /api/wiki/v1/auth/token";
    private static final String SNAPSHOT_ROUTE = "POST /api/wiki/v1/snapshots";
    private static final String REGISTRATION_ROUTE = "POST /api/wiki/v1/registration-requests";
    private static final String ROTATE_ROUTE = "POST /api/wiki/v1/admin/credentials:rotate";
    private static final String REVOKE_ROUTE = "POST /api/wiki/v1/admin/credentials:revoke";
    private static final String CONTEXT_PACK_ROUTE = "POST /api/wiki/v1/context-packs:build";
    private static final String CREATE_MANIFEST_ROUTE = "POST /api/wiki/v1/reuse-manifests";
    private static final String REPLACE_MANIFEST_ROUTE = "PUT /api/wiki/v1/reuse-manifests/{id}/entries";
    private static final String FINALIZE_MANIFEST_ROUTE = "POST /api/wiki/v1/reuse-manifests/{id}:finalize";
    private static final String REBUILD_INDEX_ROUTE = "POST /api/wiki/v1/admin/index:rebuild";
    private static final String BACKUP_ROUTE = "POST /api/wiki/v1/admin/backups";

    private final SqliteWikiStore store;
    private final ObjectMapper json;
    private final Clock clock;
    private final String subjectSidHash;
    private final BootstrapSecretStore secrets;
    private final IndexProgressAwaiter indexProgress;
    private OfficeSearch officeSearch;

    void setOfficeSearch(OfficeSearch search) { this.officeSearch = java.util.Objects.requireNonNull(search); }
    private final CredentialMutationBarrier credentialMutations = new CredentialMutationBarrier();
    @Override public Map<String,Object> syncSource(CommandContext command, AuthorizedPrincipal principal, Map<String,Object> body) {
        requireGrant(principal, DEFAULT_NAMESPACE, "wiki.source.sync");
        var required=java.util.Set.of("operation","sourceId","vaultKey","relativePath","itemId","expectedHeadEtag","sourceHash","title","body","extractionStatus");
        var actual=new java.util.HashSet<>(body.keySet());actual.remove("attachment");actual.remove("sourceUpdatedAt");actual.remove("derivation");
        if (!actual.equals(required)) throw ApiException.validation("exact source command fields are required");
        try {
            var draft = json.convertValue(body, wiki.storage.sqlite.SourceMirrorRepository.Command.class);
            String receipt = store.sourceMirrors().sync(sourceAccess(principal), command.idempotencyKey(), draft);
            return json.readValue(receipt, new TypeReference<Map<String,Object>>(){});
        } catch (wiki.storage.sqlite.SourceMirrorRepository.AccessDenied denied) { throw ApiException.scopeDenied(); }
        catch (IdempotencyKeyReusedException reused) { throw ApiException.idempotencyReused(); }
        catch (IllegalArgumentException invalid) { throw ApiException.validation("source command validation failed"); }
        catch (java.io.IOException invalid) { throw ApiException.serviceNotReady(); }
    }

    @Override public Map<String,Object> stageSourceAttachment(AuthorizedPrincipal principal,String vaultKey,String path,String itemId,String sourceHash,String mediaType,byte[] bytes) {
        requireGrant(principal,DEFAULT_NAMESPACE,"wiki.source.sync");
        try{return store.sourceMirrors().stageAttachment(sourceAccess(principal),vaultKey,path,itemId,sourceHash,mediaType,bytes).confirmationFields();}
        catch(wiki.storage.sqlite.SourceMirrorRepository.AccessDenied denied){throw ApiException.scopeDenied();}
        catch(IllegalArgumentException invalid){throw ApiException.validation("invalid source attachment");}
    }

    @Override public Map<String,Object> sourceOverview(AuthorizedPrincipal principal, int offset, int limit, String vaultId, String pathPrefix) {
        requireGrant(principal, DEFAULT_NAMESPACE, "wiki.read");
        try { return store.sourceMirrors().overview(sourceAccess(principal), offset, limit, vaultId, pathPrefix); }
        catch (wiki.storage.sqlite.SourceMirrorRepository.AccessDenied denied) { throw ApiException.scopeDenied(); }
        catch (IllegalArgumentException invalid) { throw ApiException.validation("invalid overview bounds"); }
    }

    private wiki.storage.sqlite.SourceMirrorRepository.Access sourceAccess(AuthorizedPrincipal p) {
        var identity = p.principal();
        return new wiki.storage.sqlite.SourceMirrorRepository.Access(VAULT_ID, DEFAULT_NAMESPACE,
                identity.subjectSidHash()+":"+identity.agentAppId().value()+":"+identity.credentialId().value(),
                identity.agentAppId().value(), identity.credentialId().value(), p.credentialEpoch(), p.policyEpoch(), purposeName(p));
    }

    public S2ServiceAdapter(SqliteWikiStore store, ObjectMapper json, Clock clock,
                            String subjectSidHash, BootstrapSecretStore secrets) {
        this(store, json, clock, subjectSidHash, secrets,
                new IndexProgressAwaiter(IndexProgressAwaiter.DEFAULT_STRONG_SEARCH_WAIT));
    }

    S2ServiceAdapter(SqliteWikiStore store, ObjectMapper json, Clock clock,
                     String subjectSidHash, BootstrapSecretStore secrets, IndexProgressAwaiter indexProgress) {
        this.store = store;
        this.json = json;
        this.clock = clock;
        this.subjectSidHash = subjectSidHash;
        this.secrets = secrets;
        this.indexProgress = indexProgress;
    }

    /** Reconciles every typed, durable pending operation before HTTP is allowed to bind. */
    public void recoverPendingCredentialOperations() {
        translate(() -> {
            List<RegistrationRepository.CredentialOperationPlan> plans =
                    store.registrations().listPendingCredentialOperationPlans();
            List<OperationRepository.OperationRecord> pending = store.operations().listPending();
            List<OperationRepository.OperationRecord> credentialPending = pending.stream()
                    .filter(operation -> credentialRoute(operation.key().route())).toList();
            var pendingKeys = pending.stream().map(OperationRepository.OperationRecord::key)
                    .collect(java.util.stream.Collectors.toSet());
            var planKeys = plans.stream().map(RegistrationRepository.CredentialOperationPlan::operationKey)
                    .collect(java.util.stream.Collectors.toSet());
            var credentialPendingKeys = credentialPending.stream().map(OperationRepository.OperationRecord::key)
                    .collect(java.util.stream.Collectors.toSet());
            if (credentialPendingKeys.size() != credentialPending.size() || planKeys.size() != plans.size()
                    || !credentialPendingKeys.equals(planKeys)) {
                throw new StoreNotReadyException("pending operation receipts do not match typed credential recovery plans");
            }
            for (RegistrationRepository.CredentialOperationPlan plan : plans) {
                recoverPendingCredentialOperation(plan);
            }
            for (OperationRepository.OperationRecord operation : store.operations().listPending()) {
                if (CONTEXT_PACK_ROUTE.equals(operation.key().route())) recoverPendingContextPackBuild(operation);
                else if (REBUILD_INDEX_ROUTE.equals(operation.key().route())) recoverPendingIndexRebuild(operation);
                else if (BACKUP_ROUTE.equals(operation.key().route())) recoverPendingBackup(operation);
                // S4 Proposal commit and WriteGrant revocation are single SQLite transactions:
                // a durable PENDING receipt for either proves an invariant violation, not work
                // that may be replayed outside that transaction after restart.
                else if (s4AtomicProposalRoute(operation.key().route())) {
                    throw new StoreNotReadyException("atomic S4 proposal operation cannot remain pending after restart");
                }
                else if (!credentialRoute(operation.key().route())) {
                    throw new StoreNotReadyException("pending operation lacks a supported typed recovery route");
                }
            }
            if (!store.operations().listPending().isEmpty()
                    || !store.registrations().listPendingCredentialOperationPlans().isEmpty()) {
                throw new StoreNotReadyException("typed operation recovery left pending operations");
            }
            return null;
        });
    }

    @Override public String currentSubjectSidHash() { return subjectSidHash; }

    @Override
    public CredentialBinding credentialBinding(String credentialId) {
        var credential = store.registrations().findCredential(credentialId).orElseThrow(ApiException::authenticationRequired);
        return new CredentialBinding(credential.agentAppId(), credential.credentialId());
    }

    @Override
    public BootstrapExchange exchangeBootstrap(CommandContext command, String agentAppId, String credentialId,
                                                String bootstrapCredential, String purpose) {
        return translate(() -> {
            var credential = store.registrations().findCredential(credentialId).orElseThrow(ApiException::authenticationRequired);
            if (!credential.agentAppId().equals(agentAppId) || !"ACTIVE".equals(credential.status())) {
                throw ApiException.authenticationRequired();
            }
            byte[] presented = bootstrapCredential.getBytes(StandardCharsets.UTF_8);
            byte[] storedSecret = secrets.read(agentAppId, credentialId).orElseThrow(ApiException::authenticationRequired);
            try {
                if (!MessageDigest.isEqual(storedSecret, presented)
                        || !sha256(storedSecret).equals(credential.secretHash())) throw ApiException.authenticationRequired();
            } finally {
                clear(presented); clear(storedSecret);
            }
            var authorization = store.reads().loadPrincipalAuthorization(agentAppId, credentialId);
            if (!authorization.active()) throw ApiException.authenticationRequired();
            var registration = store.registrations().findRegistrationByCredentialId(credentialId)
                    .orElseThrow(ApiException::authenticationRequired);
            if (!registration.agentAppId().equals(agentAppId)) throw ApiException.authenticationRequired();
            List<String> scopes = distinct(authorization.namespaces().stream().flatMap(value -> value.scopes().stream()).toList());
            List<String> purposes = distinct(authorization.namespaces().stream().flatMap(value -> value.purposes().stream()).toList());
            if (!purposes.contains(purpose)) throw ApiException.purposeDenied();
            BootstrapExchange exchange = new BootstrapExchange(subjectSidHash, agentAppId, agentInstanceId(registration.requestId()), credentialId, purpose,
                    authorization.credentialEpoch(), authorization.policyEpoch(), Instant.now(clock).plusSeconds(300),
                    scopes, authorization.namespaces().stream().map(ReadRepository.NamespaceAuthorization::namespaceId).toList());
            String requestHash = requestHash(Map.of(
                    "agentAppId", agentAppId,
                    "credentialId", credentialId,
                    "purpose", purpose));
            OperationRepository.AtomicResult<Void> receipt = store.operations().recordCompletedAtomically(
                    operation(command, TOKEN_ROUTE, agentAppId), requestHash,
                    completion(command, TOKEN_ROUTE, purpose,
                            Map.of("agentAppId", agentAppId, "credentialId", credentialId,
                                    "credentialEpoch", exchange.credentialEpoch(), "policyEpoch", exchange.policyEpoch()),
                            Map.of("authorized", true)));
            requireCompleted(receipt.disposition());
            return exchange;
        });
    }

    @Override
    public AuthorizedPrincipal authorize(TokenPrincipal presented, String requiredScope) {
        return translate(() -> {
            if (!subjectSidHash.equals(presented.subjectSidHash())) throw ApiException.authenticationRequired();
            var authorization = store.reads().loadPrincipalAuthorization(presented.agentAppId(), presented.credentialId());
            var registration = store.registrations().findRegistrationByCredentialId(presented.credentialId())
                    .orElseThrow(ApiException::authenticationRequired);
            if (!authorization.active()
                    || !registration.agentAppId().equals(presented.agentAppId())
                    || !agentInstanceId(registration.requestId()).equals(presented.agentInstanceId())
                    || authorization.credentialEpoch() != presented.credentialEpoch()
                    || authorization.policyEpoch() != presented.policyEpoch()) throw ApiException.policyChanged();
            List<String> scopes = distinct(authorization.namespaces().stream().flatMap(value -> value.scopes().stream()).toList());
            List<String> purposes = distinct(authorization.namespaces().stream().flatMap(value -> value.purposes().stream()).toList());
            List<String> namespaces = authorization.namespaces().stream()
                    .map(ReadRepository.NamespaceAuthorization::namespaceId).toList();
            if (!scopes.equals(presented.scopes()) || !namespaces.equals(presented.namespaceSelectors())) {
                throw ApiException.policyChanged();
            }
            if (!purposes.contains(presented.purpose())) throw ApiException.purposeDenied();
            if (!scopes.contains(requiredScope)) throw ApiException.scopeDenied();
            return new AuthorizedPrincipal(new Principal(subjectSidHash, new AgentAppId(presented.agentAppId()),
                    new CredentialId(presented.credentialId()), purpose(presented.purpose())),
                    presented.agentInstanceId(), presented.tokenId(), scopes,
                    namespaces,
                    authorization.credentialEpoch(), authorization.policyEpoch(),
                    authorization.namespaces().stream().map(value -> new NamespaceGrant(value.namespaceId(),
                            value.scopes(), value.purposes())).toList());
        });
    }

    @Override
    public Capabilities capabilities(AuthorizedPrincipal principal) {
        Map<String,Object> sources=Map.of();
        return new Capabilities(principal.scopes(), principal.namespaceSelectors(),
                principal.principal().purpose().name().toLowerCase(), principal.policyEpoch(),
                new Limits(1_048_576, 100, 2, 1000, 10_000_000),sources);
    }

    @Override public Proposal createProposal(CommandContext command, AuthorizedPrincipal principal, Proposal proposal) { return proposalMutation(command, principal, "POST /api/wiki/v1/proposals", "wiki.propose", proposal.namespaceId().value(), Map.of("proposalHash", ProposalContentHash.proposalHash(proposal).value()), context -> store.proposals().createProposal(proposal, context), store.proposals()::replayProposal); }
    @Override public Proposal getProposal(AuthorizedPrincipal principal, String id) { return translate(() -> { Proposal value=store.proposals().getProposal(new ProposalId(id)); requireProposalReadAccess(principal, value); return value; }); }
    @Override public ProposalDiff getProposalDiff(AuthorizedPrincipal principal, String id) { Proposal value=getProposal(principal,id); return store.proposals().getProposalDiff(value.proposalId()); }
    @Override public ValidationReport validateProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Validate request) { return proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:validate","wiki.propose",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value()),context->store.proposals().validate(request,context),store.proposals()::replayValidation); }
    @Override public Proposal submitProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Submit request) { return proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:submit","wiki.propose",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"message",String.valueOf(request.message())),context->store.proposals().submit(request,context),store.proposals()::replayProposal); }
    @Override public SharedWikiProposalPort.ApprovalResult approveProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Approve request) { return proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:approve","wiki.review",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"diffHash",request.diffHash().value(),"expiresAt",request.grantExpiresAt().toString(),"reviewNote",String.valueOf(request.reviewNote())),context->{var v=store.proposals().approve(request,context);return new SharedWikiProposalPort.ApprovalResult(v.proposal(),v.approval(),v.grant());}, replay -> { var value=store.proposals().replayApproval(replay); return new SharedWikiProposalPort.ApprovalResult(value.proposal(),value.approval(),value.grant()); }); }
    @Override public Proposal rejectProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Reject request) { return proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:reject","wiki.review",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"decision",request.decision().name(),"reason",request.reason()),context->store.proposals().reject(request,context),store.proposals()::replayProposal); }
    @Override public WriteGrant getWriteGrant(AuthorizedPrincipal principal, String id) { return translate(() -> { Proposal p=store.proposals().getProposal(new ProposalId(id)); requireGrant(principal,p.namespaceId().value(),"wiki.commit.approved"); WriteGrant grant=store.proposals().getWriteGrant(p.proposalId()); if (!grant.grantee().sameIdentity(principal.principal())) throw ApiException.writeGrantMismatch(); return grant; }); }
    @Override public wiki.core.proposal.CommitReceipt commitProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Commit request) { var outcome=proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:commit","wiki.commit.approved",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"grantId",request.grantId().value()),context->store.proposals().commit(request,context),store.proposals()::replayCommit); if(outcome.conflicted()){if("HEAD_CONFLICT".equals(outcome.conflictCode()))throw ApiException.headConflict();if("REVISION_CONFLICT".equals(outcome.conflictCode()))throw ApiException.revisionConflict();throw ApiException.serviceNotReady();}return outcome.receipt(); }
    @Override public SharedWikiProposalPort.RebaseResult rebaseProposal(CommandContext command, AuthorizedPrincipal principal, ProposalRequests.Rebase request) { var outcome=proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}:rebase","wiki.propose",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"snapshot",request.ontoSnapshotId().value(),"expectedHeads",request.expectedHeads().stream().map(S2ServiceAdapter::headExpectationRequest).toList()),context->store.proposals().rebase(request,context),store.proposals()::replayRebase); return new SharedWikiProposalPort.RebaseResult(outcome.proposal(),outcome.previousProposalHash()); }
    @Override public WriteGrant revokeWriteGrant(CommandContext command, AuthorizedPrincipal principal, WriteGrantRevocationRequest request) { return proposalMutation(command,principal,"POST /api/wiki/v1/proposals/{id}/write-grant:revoke","wiki.review",proposalNamespace(request.proposalId()),Map.of("proposalHash",request.proposalHash().value(),"grantId",request.grantId().value(),"reason",request.reason()),context->store.proposals().revoke(request,context),store.proposals()::replayGrant); }

    private String proposalNamespace(ProposalId id) { return store.proposals().getProposal(id).namespaceId().value(); }
    private static Map<String, Object> headExpectationRequest(wiki.core.proposal.HeadExpectation head) {
        Map<String, Object> value = new TreeMap<>();
        value.put("itemId", head.itemId().value());
        if (head.branch() != null) value.put("branch", head.branch());
        if (head.expectedAbsent()) value.put("expectedAbsent", true); else value.put("headEtag", head.headEtag());
        return Map.copyOf(value);
    }
    private void requireProposalReadAccess(AuthorizedPrincipal principal, Proposal proposal) {
        requireGrant(principal, proposal.namespaceId().value(), "wiki.propose.read");
        if (store.proposals().getProposalCreator(proposal.proposalId()).sameIdentity(principal.principal())) return;
        requireGrant(principal, proposal.namespaceId().value(), "wiki.review");
    }
    private <T> T proposalMutation(CommandContext command, AuthorizedPrincipal principal, String route, String scope, String namespace, Map<String,Object> body, java.util.function.Function<ProposalRepository.MutationContext,T> action, java.util.function.Function<ProposalRepository.ReplayRequiredException,T> replay) { return translate(() -> { requireGrant(principal,namespace,scope); var context=new ProposalRepository.MutationContext(operation(command,route,principalId(principal)),requestHash(body),command.requestId(),principal.principal(),principal.policyEpoch(),scope,opaque("aud")); try{return action.apply(context);}catch(ProposalRepository.ReplayRequiredException e){return replay.apply(e);}catch(ProposalRepository.GrantNotActiveException e){throw ApiException.writeGrantNotActive();}catch(ProposalRepository.GrantMismatchException e){throw ApiException.writeGrantMismatch();}catch(ProposalRepository.AuthorizationChangedException e){throw ApiException.policyChanged();}catch(IllegalArgumentException e){if("proposal creator cannot review".equals(e.getMessage()))throw ApiException.reviewRequired();throw e;} }); }

    @Override
    public SnapshotResult createSnapshot(CommandContext command, AuthorizedPrincipal principal, String consistency,
                                         String rankingProfile, Integer ttlSeconds) {
        return translate(() -> {
            requireGrant(principal, DEFAULT_NAMESPACE, "wiki.read");
            Snapshot.Consistency parsed;
            try { parsed = Snapshot.Consistency.valueOf(consistency); }
            catch (RuntimeException failure) { throw ApiException.validation("unsupported snapshot consistency"); }
            int ttl = ttlSeconds == null ? DEFAULT_TTL_SECONDS : ttlSeconds;
            if (ttl < 1 || ttl > 86_400) throw ApiException.validation("ttlSeconds must be 1..86400");
            String profile = rankingProfile == null ? "lexical-relational/1" : rankingProfile;
            if (!profile.equals("lexical-relational/1") && !profile.equals(OfficeSearch.PROFILE))
                throw ApiException.validation("Unsupported snapshot profile");
            Instant expiresAt = Instant.now(clock).plusSeconds(ttl);
            String requestHash = requestHash(Map.of(
                    "consistency", parsed.name(), "rankingProfile", profile, "ttlSeconds", ttl));
            OperationRepository.OperationKey operation = operation(command, SNAPSHOT_ROUTE, principalId(principal));
            OperationRepository.AtomicResult<Snapshot> created = store.reads().createSnapshotAtomically(
                    operation, requestHash, new SnapshotId(opaque("snp")), parsed, profile, expiresAt,
                    snapshot -> completion(command, SNAPSHOT_ROUTE, purposeName(principal),
                            Map.of("snapshotId", snapshot.snapshotId().value()), snapshotReceipt(snapshot)));
            if (created.disposition() == OperationRepository.ClaimDisposition.PENDING) throw ApiException.serviceNotReady();
            if (created.disposition() == OperationRepository.ClaimDisposition.FAILED) throw ApiException.serviceNotReady();
            Snapshot snapshot = created.value() != null ? created.value() : readSnapshotReceipt(created.operation());
            return new SnapshotResult(snapshot, metadata(snapshot, "snapshot-" + snapshot.commitSeq()));
        });
    }

    @Override
    public SnapshotResult getSnapshot(AuthorizedPrincipal principal, String snapshotId) {
        return translate(() -> {
            var metadata = store.reads().findVisibleSnapshotMetadata(new SnapshotId(snapshotId), allowedNamespaces(principal, "wiki.read"))
                    .filter(value -> VAULT_ID.equals(value.vaultId()))
                    .orElseThrow(ApiException::notFound);
            if (!metadata.snapshot().expiresAt().isAfter(Instant.now(clock))) throw ApiException.snapshotExpired();
            return new SnapshotResult(metadata.snapshot(), metadata(metadata.snapshot(), "snapshot-" + metadata.snapshot().commitSeq()));
        });
    }

    @Override
    public ItemRead getItem(AuthorizedPrincipal principal, String snapshotId, String itemId, String branch) {
        return translate(() -> {
            var item = store.reads().findVisibleItem(itemId, allowedNamespaces(principal, "wiki.read")).orElseThrow(ApiException::notFound);
            requireGrant(principal, item.namespaceId(), "wiki.read");
            Snapshot snapshot = requireSnapshot(principal, snapshotId);
            ReadRepository.ResolvedHead resolved;
            try { resolved = store.reads().resolveItemHeadMetadata(itemId, branch, snapshot.snapshotId()).orElseThrow(ApiException::notFound); }
            catch (IllegalStateException failure) {
                if ("SNAPSHOT_EXPIRED".equals(failure.getMessage())) throw ApiException.snapshotExpired();
                throw failure;
            }
            var revision = store.reads().loadVisibleRevisionAuthorizationMetadata(resolved.ref(), allowedNamespaces(principal, "wiki.read"))
                    .orElseThrow(ApiException::notFound);
            if (!item.namespaceId().equals(revision.namespaceId())) {
                throw new StoreNotReadyException("item and revision namespaces diverged");
            }
            requireVisible(principal, revision, snapshot.commitSeq());
            KnowledgeItem domainItem = new KnowledgeItem(new ItemId(item.itemId()), KnowledgeItem.ItemKind.valueOf(item.kind()),
                    item.canonicalKey(), item.locale(), new NamespaceId(item.namespaceId()));
            Head head = new Head(new ItemId(item.itemId()), branch, resolved.ref(), resolved.headEtag(), resolved.commitSeq());
            return new ItemRead(domainItem, head,
                    new ResponseMetadata(resolved.headEtag(), snapshotId, snapshot.commitSeq(), snapshot.policyRevision(), snapshot.indexRevision()));
        });
    }

    @Override
    public RevisionRead getRevision(AuthorizedPrincipal principal, Optional<String> snapshotId, String kind,
                                    String id, long revision, boolean includeContent) {
        return translate(() -> {
            RevisionKind revisionKind;
            try { revisionKind = RevisionKind.valueOf(kind.toUpperCase()); }
            catch (RuntimeException failure) { throw ApiException.validation("unsupported revision kind"); }
            var authorization = store.reads().findVisibleRevisionAuthorizationMetadata(
                    revisionKind, id, revision, allowedNamespaces(principal, "wiki.read")).orElseThrow(ApiException::notFound);
            long commit;
            Long policy;
            Long index;
            if (snapshotId.isPresent()) {
                Snapshot snapshot = requireSnapshotIncludingExpired(principal, snapshotId.get());
                commit = snapshot.commitSeq(); policy = snapshot.policyRevision(); index = snapshot.indexRevision();
                if (!authorization.visibleAt(commit)) throw ApiException.notFound();
            } else {
                commit = store.health().currentCommit(); policy = principal.policyEpoch(); index = 0L;
            }
            requireVisible(principal, authorization, commit);
            Map<String, Object> content = Map.of();
            if (includeContent) {
                var stored = store.reads().readExactRevision(authorization.readKey()).orElseThrow(() ->
                        authorization.revisionRevoked() ? ApiException.revisionRevoked() : ApiException.sourceUnavailable());
                try { content = json.readValue(stored.payloadJson(), new TypeReference<Map<String, Object>>() { }); }
                catch (Exception failure) { throw ApiException.serviceNotReady(); }
            }
            return new RevisionRead(authorization.ref(), authorization.namespaceId(), authorization.lifecycle(),
                    authorization.reviewStatus(), authorization.supportStatus(), authorization.sourceRevoked() ? "REVOKED" : "AVAILABLE",
                    authorization.createdAt(), content, List.of(),
                    new ResponseMetadata("rev-" + authorization.ref().contentHash().substring("sha256:".length()),
                            snapshotId.orElse(null), commit, policy, index));
        });
    }

    @Override
    public Registration submitRegistration(CommandContext command, RegistrationDraft draft) {
        return translate(() -> {
            for (String namespace : draft.namespaceSelectors()) if (!DEFAULT_NAMESPACE.equals(namespace)) throw ApiException.namespaceDenied();
            String requestId = opaque("reg");
            String credentialId = opaque("cred");
            String executable = writeJson(draft.executableIdentity());
            String manifest = writeJson(draft.manifest() == null ? Map.of() : draft.manifest());
            RegistrationRepository.RegistrationDraft storedDraft = new RegistrationRepository.RegistrationDraft(
                    requestId, draft.publisherName(), draft.agentAppId(), executable, draft.requestedScopes(),
                    draft.namespaceSelectors(), draft.purposes(), draft.egress(), manifest, credentialId);
            String requestHash = requestHash(Map.of(
                    "publisherName", draft.publisherName(), "agentAppId", draft.agentAppId(),
                    "executableIdentity", draft.executableIdentity(), "requestedScopes", draft.requestedScopes(),
                    "namespaceSelectors", draft.namespaceSelectors(), "purposes", draft.purposes(),
                    "egress", draft.egress(), "manifest", draft.manifest() == null ? Map.of() : draft.manifest()));
            OperationRepository.AtomicResult<RegistrationRepository.RegistrationRecord> created =
                    store.registrations().submitRegistrationAtomically(
                            operation(command, REGISTRATION_ROUTE, draft.agentAppId()), requestHash, storedDraft,
                            record -> completion(command, REGISTRATION_ROUTE, "registration",
                                    Map.of("requestId", record.requestId(), "agentAppId", record.agentAppId()),
                                    registrationReceipt(record)));
            if (created.disposition() == OperationRepository.ClaimDisposition.PENDING) throw ApiException.serviceNotReady();
            if (created.disposition() == OperationRepository.ClaimDisposition.FAILED) throw ApiException.serviceNotReady();
            var record = created.value() != null ? created.value() : readRegistrationReceipt(created.operation());
            return mapRegistration(record);
        });
    }

    @Override
    public RegistrationPage listRegistrations(AuthorizedPrincipal principal, String status, Integer pageSize, String cursor) {
        return translate(() -> {
            int size = pageSize == null ? 50 : pageSize;
            if (size < 1 || size > 100) throw ApiException.validation("pageSize must be 1..100");
            var page = store.registrations().listRegistrations(status, size, cursor);
            return new RegistrationPage(page.registrations().stream().map(this::mapRegistration).toList(),
                    page.nextCursor(), page.nextCursor() != null);
        });
    }

    @Override
    public RotatedCredential rotateCredential(CommandContext command, AuthorizedPrincipal principal,
                                               String credentialId, String reason) {
        return credentialMutation(() -> {
            var registration = store.registrations().findRegistrationByCredentialId(credentialId).orElseThrow(ApiException::notFound);
            OperationRepository.OperationKey operation = operation(command, ROTATE_ROUTE, principalId(principal));
            String requestHash = requestHash(Map.of("credentialId", credentialId, "reason", reason));
            Optional<byte[]> priorSecret = secrets.read(registration.agentAppId(), credentialId);
            byte[] secret = new byte[48]; RANDOM.nextBytes(secret);
            String bootstrap = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            byte[] bootstrapBytes = bootstrap.getBytes(StandardCharsets.UTF_8);
            try {
                List<RegistrationRepository.PolicyActivationDraft> initialPolicies = new ArrayList<>();
                if (store.reads().loadPrincipalAuthorization(registration.agentAppId(), credentialId).namespaces().isEmpty()) {
                    for (String namespace : registration.namespaces()) {
                        initialPolicies.add(new RegistrationRepository.PolicyActivationDraft(
                                opaque("pol"), namespace, registration.scopes(), registration.purposes()));
                    }
                }
                RegistrationRepository.CredentialOperationDraft draft = new RegistrationRepository.CredentialOperationDraft(
                        opaque("op"), command.requestId(), RegistrationRepository.CredentialAction.ROTATE,
                        credentialId, reason, sha256(bootstrapBytes), initialPolicies);
                RegistrationRepository.CredentialPlanResult prepared = store.registrations().prepareCredentialOperation(
                        operation, requestHash, draft);
                if (prepared.disposition() == OperationRepository.ClaimDisposition.COMPLETED) {
                    RotatedCredential replay = readRotatedReceipt(prepared.operation());
                    byte[] current = secrets.read(registration.agentAppId(), credentialId).orElseThrow(ApiException::serviceNotReady);
                    try {
                        if (!sha256(current).equals(prepared.plan().proposedSecretHash())) throw ApiException.serviceNotReady();
                        return new RotatedCredential(replay.operationId(), replay.credentialId(), replay.credentialEpoch(),
                                replay.rotatedAt(), new String(current, StandardCharsets.UTF_8));
                    } finally { clear(current); }
                }
                if (prepared.disposition() == OperationRepository.ClaimDisposition.PENDING
                        || prepared.disposition() == OperationRepository.ClaimDisposition.FAILED) {
                    throw ApiException.serviceNotReady();
                }
                try {
                    secrets.write(registration.agentAppId(), credentialId, bootstrapBytes);
                    RegistrationRepository.CredentialFinalizeResult finalized = store.registrations().finalizeCredentialOperation(
                            operation, requestHash, sha256(bootstrapBytes), outcome -> completion(
                                    command, ROTATE_ROUTE, purposeName(principal), Map.of("credentialId", credentialId),
                                    rotatedReceipt(outcome)));
                    if (!finalized.finalizedNow() || finalized.outcome() == null) throw ApiException.serviceNotReady();
                    return new RotatedCredential(finalized.outcome().operationId(), credentialId,
                            finalized.outcome().credential().credentialEpoch(), finalized.outcome().occurredAt(), bootstrap);
                } catch (RuntimeException failure) {
                    reconcileFailedCredentialMutation(prepared.plan(), requestHash, command,
                            ROTATE_ROUTE, purposeName(principal), priorSecret, failure);
                    throw failure;
                }
            } finally {
                clear(secret); clear(bootstrapBytes); priorSecret.ifPresent(S2ServiceAdapter::clear);
            }
        });
    }

    @Override
    public RevokedCredential revokeCredential(CommandContext command, AuthorizedPrincipal principal,
                                               String credentialId, String reason) {
        return credentialMutation(() -> {
            var binding = credentialBinding(credentialId);
            OperationRepository.OperationKey operation = operation(command, REVOKE_ROUTE, principalId(principal));
            String requestHash = requestHash(Map.of("credentialId", credentialId, "reason", reason));
            Optional<byte[]> priorSecret = secrets.read(binding.agentAppId(), credentialId);
            try {
                RegistrationRepository.CredentialOperationDraft draft = new RegistrationRepository.CredentialOperationDraft(
                        opaque("op"), command.requestId(), RegistrationRepository.CredentialAction.REVOKE,
                        credentialId, reason, null, List.of());
                RegistrationRepository.CredentialPlanResult prepared = store.registrations().prepareCredentialOperation(
                        operation, requestHash, draft);
                if (prepared.disposition() == OperationRepository.ClaimDisposition.COMPLETED) {
                    if (secrets.read(binding.agentAppId(), credentialId).isPresent()) throw ApiException.serviceNotReady();
                    return readRevokedReceipt(prepared.operation());
                }
                if (prepared.disposition() == OperationRepository.ClaimDisposition.PENDING
                        || prepared.disposition() == OperationRepository.ClaimDisposition.FAILED) {
                    throw ApiException.serviceNotReady();
                }
                try {
                    secrets.delete(binding.agentAppId(), credentialId);
                    RegistrationRepository.CredentialFinalizeResult finalized = store.registrations().finalizeCredentialOperation(
                            operation, requestHash, null, outcome -> completion(command, REVOKE_ROUTE,
                                    purposeName(principal), Map.of("credentialId", credentialId), revokedReceipt(outcome)));
                    if (!finalized.finalizedNow() || finalized.outcome() == null) throw ApiException.serviceNotReady();
                    var outcome = finalized.outcome();
                    return new RevokedCredential(outcome.operationId(), credentialId,
                            outcome.credential().credentialEpoch(), outcome.policyEpoch(), outcome.occurredAt());
                } catch (RuntimeException failure) {
                    reconcileFailedCredentialMutation(prepared.plan(), requestHash, command,
                            REVOKE_ROUTE, purposeName(principal), priorSecret, failure);
                    throw failure;
                }
            } finally { priorSecret.ifPresent(S2ServiceAdapter::clear); }
        });
    }

    @Override
    public ServiceHealth health() {
        return translate(() -> {
            var health = store.health().inspect();
            return new ServiceHealth(health.status(), health.canonicalDb(), health.schemaVersion(), health.migrationState(),
                    health.degradedReasons(), health.index(), health.artifacts(), health.pendingOperations(), health.outboxBacklog(),
                    diskFreeBytes(), health.checkedAt());
        });
    }

    @Override
    public SearchResult search(AuthorizedPrincipal principal, SearchRequest request) {
        return translate(() -> {
            Snapshot snapshot = requireSnapshotForNamespaces(principal, request.snapshotId(), request.namespaceSelectors(), "wiki.search");
            if (snapshot.consistency() == Snapshot.Consistency.STRONG
                    && !indexProgress.await(store.search(), snapshot.commitSeq())) {
                throw ApiException.indexBehind();
            }
            boolean hybrid = "hybrid".equalsIgnoreCase(request.mode());
            String expected = hybrid ? OfficeSearch.PROFILE : "lexical-relational/1";
            if ((!hybrid && request.mode() != null && !"lexical".equalsIgnoreCase(request.mode()))
                    || !expected.equals(snapshot.rankingProfile())
                    || (request.profile() != null && !expected.equals(request.profile()))
                    || request.keywords() != null || request.vaultId() != null || request.pathPrefix() != null
                    || request.foldDuplicates() != null)
                throw ApiException.validation("Search mode and snapshot profile must agree");
            if (hybrid) return hybridSearch(principal, request, snapshot);
            revalidateSearchPrincipal(principal);
            var response = store.search().search(new SearchRepository.SearchQuery(request.query(), snapshot.snapshotId(), request.namespaceSelectors(),
                    normalizedKinds(request.kinds()), normalizedReviewStatuses(request.reviewStatuses()),
                    request.pageSize(), request.cursor(), snapshot.consistency()));
            var hits = response.hits().stream().map(hit -> {
                return new SearchHit(new KnowledgeItem(new ItemId(hit.itemId()), KnowledgeItem.ItemKind.valueOf(hit.itemKind()),
                        hit.canonicalKey(), hit.locale(), new NamespaceId(hit.namespaceId())), hit.ref(), 3L - hit.rank(), normalizeReasons(hit.matchReasons()), null);
            }).toList();
            return new SearchResult(snapshot.snapshotId().value(), snapshot.rankingProfile(), hits, response.nextCursor(), response.hasMore(), false,
                    snapshot.indexRevision(), response.indexLag(), Map.of("effectiveMode", "lexical", "state", "LOCAL"));
        });
    }

    private SearchResult hybridSearch(AuthorizedPrincipal principal, SearchRequest request, Snapshot snapshot) {
        if (request.pageSize() < 1 || request.pageSize() > 50 || request.query().length() > 1000)
            throw ApiException.validation("Invalid hybrid query or page size");
        // Snippets require both grants in every requested namespace.
        for (String namespace : request.namespaceSelectors()) requireGrant(principal, namespace, "wiki.read");
        revalidateSearchPrincipal(principal);
        var query = new SearchRepository.SearchQuery(request.query(), snapshot.snapshotId(), request.namespaceSelectors(),
                normalizedKinds(request.kinds()), normalizedReviewStatuses(request.reviewStatuses()),
                Integer.MAX_VALUE, null, snapshot.consistency());
        var lexical = store.search().search(query);
        String identity = principalId(principal) + ":" + principal.credentialEpoch() + ":" + principal.policyEpoch();
        var result = officeSearch.agent(HybridCatalog.View.snapshot(VAULT_ID, query, snapshot.commitSeq()),
                identity, lexical.hits(), () -> {
                    revalidateSearchPrincipal(principal);
                    requireSnapshotForNamespaces(principal, request.snapshotId(), request.namespaceSelectors(), "wiki.search");
                }, request.pageSize(), request.cursor());
        var hits = result.entries().stream().map(entry -> {
            var row = entry.row();
            return new SearchHit(new KnowledgeItem(new ItemId(row.itemId()), KnowledgeItem.ItemKind.PAGE,
                    row.canonicalKey(),row.locale(),new NamespaceId(row.namespace())),
                    new wiki.core.model.RevisionRef(RevisionKind.PAGE,row.revisionId(),row.revision(),row.hash()),
                    entry.hit().score(),normalizeReasons(entry.hit().reasons()),entry.snippet(),entry.passage());
        }).toList();
        return new SearchResult(snapshot.snapshotId().value(), snapshot.rankingProfile(), hits, result.cursor(),
                result.cursor()!=null, result.degraded(), snapshot.indexRevision(), lexical.indexLag(), result.retrieval());
    }

    private void revalidateSearchPrincipal(AuthorizedPrincipal principal) {
        var current=store.reads().loadPrincipalAuthorization(principal.principal().agentAppId().value(),principal.principal().credentialId().value());
        if(!current.active()||current.credentialEpoch()!=principal.credentialEpoch()||current.policyEpoch()!=principal.policyEpoch())throw ApiException.policyChanged();
        var grants=current.namespaces().stream().map(value->new NamespaceGrant(value.namespaceId(),value.scopes(),value.purposes())).toList();
        if(!grants.equals(principal.namespaceGrants()))throw ApiException.policyChanged();
    }

    @Override
    public TraverseResult traverse(AuthorizedPrincipal principal, TraverseRequest request) {
        return translate(() -> traversal(principal, request.snapshotId(), request.startRefs(), request.direction(), request.relationTypes(),
                request.maxDepth(), request.maxEdges(), null, allowedNamespaces(principal, "wiki.read")));
    }

    @Override
    public BacklinksResult backlinks(AuthorizedPrincipal principal, BacklinksRequest request) {
        return translate(() -> {
            TraverseResult traversal = traversal(principal, request.snapshotId(), List.of(request.targetRef()), "INBOUND", request.relationTypes(),
                    1, request.pageSize(), request.cursor(), allowedNamespaces(principal, "wiki.read"));
            return new BacklinksResult(request.snapshotId(), request.targetRef(), traversal.edges(), traversal.nextCursor(), traversal.truncated());
        });
    }

    @Override
    public ContextPack buildContextPack(CommandContext command, AuthorizedPrincipal principal, ContextPackRequest request) {
        return translate(() -> {
            Snapshot snapshot = requireSnapshotForNamespaces(principal, request.snapshotId(), request.namespaceSelectors(), "wiki.read");
            for (String priorManifestId : request.priorManifestIds()) ownedManifest(principal, priorManifestId);
            var input = new ContextReuseRequest(request.query(), snapshot.snapshotId(), principal.principal().agentAppId(),
                    request.namespaceSelectors(), request.priorManifestIds(), request.include() == null ? List.of() : request.include(),
                    request.maxItems(), request.maxUtf8Bytes());
            String hash = requestHash(Map.of("query", request.query(), "snapshotId", request.snapshotId(),
                    "priorManifestIds", request.priorManifestIds(), "namespaceSelectors", request.namespaceSelectors(),
                    "maxItems", request.maxItems(), "maxUtf8Bytes", request.maxUtf8Bytes(), "include", request.include() == null ? List.of() : request.include()));
            OperationRepository.AtomicResult<ContextPack> result = store.reuse().buildContextPackAtomically(
                    () -> input, new ContextPackId(opaque("ctx")), new ReuseManifestId(opaque("rsm")),
                    operation(command, CONTEXT_PACK_ROUTE, principalId(principal)), hash,
                    contextPackCompletion(command, principal));
            return resolvedContextPack(result);
        });
    }

    @Override
    public ReuseManifest createManifest(CommandContext command, AuthorizedPrincipal principal, ManifestDraft request) {
        return translate(() -> {
            requireSnapshot(principal, request.snapshotId());
            String hash = requestHash(Map.of("taskFingerprint", request.taskFingerprint(), "snapshotId", request.snapshotId(), "contextPackId", request.contextPackId()));
            OperationRepository.AtomicResult<ReuseManifest> result = store.reuse().bindContextPackDraftAtomically(
                    request.contextPackId(), request.taskFingerprint(), request.snapshotId(), principal.principal().agentAppId(),
                    operation(command, CREATE_MANIFEST_ROUTE, principalId(principal)), hash,
                    manifestCompletion(command, principal));
            return resolvedManifest(result);
        });
    }

    @Override
    public ReuseManifest replaceManifestEntries(CommandContext command, AuthorizedPrincipal principal, String manifestId, List<ReuseManifest.Entry> entries) {
        return translate(() -> {
            ReuseManifest prior = ownedManifest(principal, manifestId);
            String hash = requestHash(Map.of("manifestId", manifestId, "entries", entries.stream().map(this::manifestEntryReceipt).toList()));
            OperationRepository.AtomicResult<ReuseManifest> result = store.reuse().replaceDraftEntriesAtomically(
                    new ReuseManifest(prior.manifestId(), prior.taskFingerprint(), prior.agentAppId(), prior.snapshotId(), entries, null,
                            ReuseManifest.ManifestStatus.DRAFT), allowedNamespaces(principal, "wiki.read"),
                    operation(command, REPLACE_MANIFEST_ROUTE, principalId(principal)), hash, manifestCompletion(command, principal));
            return resolvedManifest(result);
        });
    }

    @Override
    public ReuseManifest finalizeManifest(CommandContext command, AuthorizedPrincipal principal, String manifestId, String outputHash) {
        return translate(() -> {
            ReuseManifest prior = ownedManifest(principal, manifestId);
            String hash = requestHash(Map.of("manifestId", manifestId, "outputHash", outputHash));
            OperationRepository.AtomicResult<ReuseManifest> result = store.reuse().finalizeDraftAtomically(
                    new ReuseManifest(prior.manifestId(), prior.taskFingerprint(), prior.agentAppId(), prior.snapshotId(), prior.entries(), outputHash,
                            ReuseManifest.ManifestStatus.FINALIZED), operation(command, FINALIZE_MANIFEST_ROUTE, principalId(principal)), hash,
                    manifestCompletion(command, principal));
            return resolvedManifest(result);
        });
    }

    @Override public ReuseManifest getManifest(AuthorizedPrincipal principal, String manifestId) { return translate(() -> ownedManifest(principal, manifestId)); }

    @Override
    public IndexOperation rebuildIndex(CommandContext command, AuthorizedPrincipal principal, String mode, Long throughCommitSeq) {
        return translate(() -> {
            requireGrant(principal, DEFAULT_NAMESPACE, "wiki.admin");
            String requestHash = requestHash(Map.of("mode", mode, "throughCommitSeq", throughCommitSeq == null ? "" : throughCommitSeq));
            OperationRepository.OperationKey key = operation(command, REBUILD_INDEX_ROUTE, principalId(principal));
            IndexOperation planned = new IndexOperation(opaque("op"), "COMPLETED", Instant.now(clock),
                    throughCommitSeq == null ? store.health().currentCommit() : throughCommitSeq);
            OperationRepository.ClaimResult claimed = store.operations().claimWithPendingResponse(key, requestHash,
                    writeJson(indexPlan(planned, command)));
            if (claimed.disposition() == OperationRepository.ClaimDisposition.COMPLETED) return readIndexReceipt(claimed.operation());
            if (claimed.disposition() != OperationRepository.ClaimDisposition.CLAIMED) throw ApiException.serviceNotReady();
            return finishIndexRebuild(key, requestHash, command, planned);
        });
    }

    @Override
    public BackupOperation createBackup(CommandContext command, AuthorizedPrincipal principal, BackupRequest request) {
        return translate(() -> {
            requireGrant(principal, DEFAULT_NAMESPACE, "wiki.admin");
            if (!"CURRENT_USER_ACL".equals(request.encryption())) throw ApiException.validation("S3 supports CURRENT_USER_ACL backups only");
            String requestHash = requestHash(Map.of("kind", request.kind(), "encryption", request.encryption(),
                    "passphraseReference", request.passphraseReference() == null ? "" : request.passphraseReference(),
                    "description", request.description() == null ? "" : request.description()));
            OperationRepository.OperationKey key = operation(command, BACKUP_ROUTE, principalId(principal));
            BackupOperation planned = new BackupOperation(opaque("op"), opaque("bkp"), "COMPLETED", Instant.now(clock));
            OperationRepository.ClaimResult claimed = store.operations().claimWithPendingResponse(key, requestHash,
                    writeJson(backupPlan(planned, command)));
            if (claimed.disposition() == OperationRepository.ClaimDisposition.COMPLETED) return readBackupReceipt(claimed.operation());
            if (claimed.disposition() != OperationRepository.ClaimDisposition.CLAIMED) throw ApiException.serviceNotReady();
            return finishBackup(key, requestHash, command, planned);
        });
    }

    private IndexOperation finishIndexRebuild(OperationRepository.OperationKey key, String requestHash,
                                              CommandContext command, IndexOperation planned) {
        var state = store.search().rebuildFts();
        IndexOperation completed = new IndexOperation(planned.operationId(), "COMPLETED", planned.requestedAt(),
                state.indexedThroughCommitSeq());
        store.operations().complete(key, requestHash, writeJson(indexReceipt(completed)), CompletionStatus.COMPLETED,
                completion(command, REBUILD_INDEX_ROUTE, "administration",
                        Map.of("operationId", completed.operationId(), "kind", "INDEX_REBUILD"), indexReceipt(completed)).audit());
        return completed;
    }

    private BackupOperation finishBackup(OperationRepository.OperationKey key, String requestHash,
                                         CommandContext command, BackupOperation planned) {
        store.backups(store.databasePathForService().getParent().resolve("backups")).ensurePublished(planned.backupId());
        store.operations().complete(key, requestHash, writeJson(backupReceipt(planned)), CompletionStatus.COMPLETED,
                completion(command, BACKUP_ROUTE, "administration",
                        Map.of("operationId", planned.operationId(), "backupId", planned.backupId(), "kind", "BACKUP"),
                        backupReceipt(planned)).audit());
        return planned;
    }

    private void recoverPendingIndexRebuild(OperationRepository.OperationRecord pending) {
        IndexOperation planned = readIndexPlan(pending);
        finishIndexRebuild(pending.key(), pending.requestHash(),
                new CommandContext(pending.key().idempotencyKey(), string(pendingPlan(pending), "requestId")), planned);
    }

    private void recoverPendingBackup(OperationRepository.OperationRecord pending) {
        BackupOperation planned = readBackupPlan(pending);
        finishBackup(pending.key(), pending.requestHash(),
                new CommandContext(pending.key().idempotencyKey(), string(pendingPlan(pending), "requestId")), planned);
    }

    /** Context Pack build is DB-only and commits draft, receipt and audit together; a PENDING row is corrupt. */
    private void recoverPendingContextPackBuild(OperationRepository.OperationRecord pending) {
        throw new StoreNotReadyException("context pack build cannot remain pending after restart");
    }

    private static boolean credentialRoute(String route) {
        return ROTATE_ROUTE.equals(route) || REVOKE_ROUTE.equals(route);
    }

    private static boolean s4AtomicProposalRoute(String route) {
        return route.matches("POST /api/wiki/v1/proposals/[^/]+:(?:commit)")
                || route.matches("POST /api/wiki/v1/proposals/[^/]+/write-grant:revoke");
    }

    private Map<String, Object> indexPlan(IndexOperation planned, CommandContext command) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(indexReceipt(planned));
        result.put("type", "INDEX_REBUILD"); result.put("requestId", command.requestId());
        return result;
    }

    private Map<String, Object> backupPlan(BackupOperation planned, CommandContext command) {
        Map<String, Object> result = new java.util.LinkedHashMap<>(backupReceipt(planned));
        result.put("type", "BACKUP"); result.put("requestId", command.requestId());
        return result;
    }

    private Map<String, Object> indexReceipt(IndexOperation operation) {
        return Map.of("operationId", operation.operationId(), "status", operation.status(),
                "requestedAt", operation.requestedAt().toString(), "targetCommitSeq", operation.targetCommitSeq());
    }

    private Map<String, Object> backupReceipt(BackupOperation operation) {
        return Map.of("operationId", operation.operationId(), "backupId", operation.backupId(),
                "status", operation.status(), "requestedAt", operation.requestedAt().toString());
    }

    private IndexOperation readIndexReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new IndexOperation(string(value, "operationId"), string(value, "status"),
                Instant.parse(string(value, "requestedAt")), number(value, "targetCommitSeq"));
    }

    private BackupOperation readBackupReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new BackupOperation(string(value, "operationId"), string(value, "backupId"), string(value, "status"),
                Instant.parse(string(value, "requestedAt")));
    }

    private IndexOperation readIndexPlan(OperationRepository.OperationRecord pending) {
        Map<String, Object> value = pendingPlan(pending);
        if (!"INDEX_REBUILD".equals(string(value, "type"))) throw new StoreNotReadyException("pending index rebuild has an invalid typed plan");
        return new IndexOperation(string(value, "operationId"), string(value, "status"),
                Instant.parse(string(value, "requestedAt")), number(value, "targetCommitSeq"));
    }

    private BackupOperation readBackupPlan(OperationRepository.OperationRecord pending) {
        Map<String, Object> value = pendingPlan(pending);
        if (!"BACKUP".equals(string(value, "type"))) throw new StoreNotReadyException("pending backup has an invalid typed plan");
        return new BackupOperation(string(value, "operationId"), string(value, "backupId"), string(value, "status"),
                Instant.parse(string(value, "requestedAt")));
    }

    private Map<String, Object> pendingPlan(OperationRepository.OperationRecord pending) {
        if (!"PENDING".equals(pending.completionStatus())) throw new StoreNotReadyException("operation is not pending");
        try { return json.readValue(pending.responseJson(), new TypeReference<Map<String, Object>>() { }); }
        catch (Exception failure) { throw new StoreNotReadyException("pending operation plan is invalid", failure); }
    }

    private TraverseResult traversal(AuthorizedPrincipal principal, String snapshotId, List<wiki.core.model.RevisionRef> starts, String direction,
                                     List<String> relationTypes, int maxDepth, int maxEdges, String cursor, List<String> namespaces) {
        Snapshot snapshot = requireSnapshotForNamespaces(principal, snapshotId, namespaces, "wiki.read");
        SearchRepository.Direction parsed = switch (direction) { case "OUTBOUND" -> SearchRepository.Direction.FORWARD; case "INBOUND" -> SearchRepository.Direction.BACKLINKS; case "BOTH" -> SearchRepository.Direction.BOTH; default -> throw ApiException.validation("unsupported traversal direction"); };
        if (starts.size() != 1) throw ApiException.validation("exactly one traversal startRef is supported");
        var nodes = new LinkedHashSet<wiki.core.model.RevisionRef>(); var edges = new ArrayList<RelationEdge>(); boolean truncated = false;
        String nextCursor = null;
        for (var start : starts) {
            var result = store.search().traverse(new SearchRepository.TraversalQuery(start, snapshot.snapshotId(), namespaces,
                    relationTypes == null ? List.of() : relationTypes, maxDepth, maxEdges, cursor, parsed));
            nextCursor = result.nextCursor();
            nodes.add(start);
            for (var path : result.paths()) for (var step : path.steps()) {
                if (edges.size() >= maxEdges) { truncated = true; break; }
                nodes.add(step.fromRef()); nodes.add(step.toRef()); edges.add(new RelationEdge(step.relationRef(), step.fromRef(), step.type(), step.toRef()));
            }
        }
        return new TraverseResult(snapshotId, List.copyOf(nodes), List.copyOf(edges), truncated || nextCursor != null, nextCursor);
    }
    private Snapshot requireSnapshotForNamespaces(AuthorizedPrincipal principal, String id, List<String> requested, String scope) {
        if (requested == null || requested.isEmpty() || !allowedNamespaces(principal, scope).containsAll(requested)) throw ApiException.namespaceDenied();
        return requireSnapshot(principal, id);
    }
    private ReuseManifest ownedManifest(AuthorizedPrincipal principal, String id) {
        ReuseManifest value = store.reuse().findOwned(id, principal.principal().agentAppId()).orElseThrow(ApiException::notFound);
        if (!value.agentAppId().equals(principal.principal().agentAppId())) throw ApiException.notFound();
        requireSnapshotIncludingExpired(principal, value.snapshotId().value()); return value;
    }

    private OperationRepository.CompletionFactory<ReuseManifest> manifestCompletion(CommandContext command, AuthorizedPrincipal principal) {
        return result -> new OperationRepository.CompletionDraft(writeJson(manifestReceipt(result)), CompletionStatus.COMPLETED,
                new OperationRepository.AuditDraft(opaque("aud"), command.requestId(), opaque("op"), purposeName(principal),
                        writeJson(List.of(Map.of("manifestId", result.manifestId().value()))), "COMPLETED"));
    }

    private OperationRepository.CompletionFactory<ContextPack> contextPackCompletion(CommandContext command, AuthorizedPrincipal principal) {
        return result -> new OperationRepository.CompletionDraft(writeJson(contextPackReceipt(result)), CompletionStatus.COMPLETED,
                new OperationRepository.AuditDraft(opaque("aud"), command.requestId(), opaque("op"), purposeName(principal),
                        writeJson(List.of(Map.of("contextPackId", result.contextPackId().value(), "manifestId", result.manifestDraftId().value()))), "COMPLETED"));
    }

    private ReuseManifest resolvedManifest(OperationRepository.AtomicResult<ReuseManifest> result) {
        if (result.executed()) return result.value();
        if (result.disposition() == OperationRepository.ClaimDisposition.COMPLETED) return readManifestReceipt(result.operation());
        throw ApiException.serviceNotReady();
    }

    private ContextPack resolvedContextPack(OperationRepository.AtomicResult<ContextPack> result) {
        if (result.executed()) return result.value();
        if (result.disposition() == OperationRepository.ClaimDisposition.COMPLETED) return readContextPackReceipt(result.operation());
        throw ApiException.serviceNotReady();
    }

    private Map<String, Object> manifestReceipt(ReuseManifest value) {
        return Map.of("manifestId", value.manifestId().value(), "taskFingerprint", value.taskFingerprint(),
                "agentAppId", value.agentAppId().value(), "snapshotId", value.snapshotId().value(),
                "outputHash", value.outputHash() == null ? "" : value.outputHash(), "status", value.status().name(),
                "entries", value.entries().stream().map(this::manifestEntryReceipt).toList());
    }

    private Map<String, Object> contextPackReceipt(ContextPack value) {
        Map<String, Object> sections = new java.util.LinkedHashMap<>();
        for (ContextPack.Section section : ContextPack.Section.values()) {
            sections.put(section.name(), value.sections().get(section).stream().map(this::contextPackEntryReceipt).toList());
        }
        return Map.of("contextPackId", value.contextPackId().value(), "snapshotId", value.snapshotId().value(),
                "rankingProfile", value.rankingProfile(), "manifestDraftId", value.manifestDraftId().value(),
                "truncated", value.truncated(), "sections", sections);
    }

    private Map<String, Object> contextPackEntryReceipt(ContextPack.Entry entry) {
        return Map.of("kind", entry.ref().kind().name(), "id", entry.ref().id(), "revision", entry.ref().revision(),
                "contentHash", entry.ref().contentHash(), "matchReasons", entry.matchReasons(),
                "relationPath", entry.relationPath().stream().map(step -> Map.of(
                        "from", step.from(), "type", step.type(), "to", step.to())).toList(),
                "evidence", entry.evidence().stream().map(this::contextPackRefReceipt).toList());
    }

    private Map<String, Object> contextPackRefReceipt(wiki.core.model.RevisionRef ref) {
        return Map.of("kind", ref.kind().name(), "id", ref.id(), "revision", ref.revision(), "contentHash", ref.contentHash());
    }

    @SuppressWarnings("unchecked")
    private ContextPack readContextPackReceipt(OperationRepository.OperationRecord receipt) {
        try {
            return decodeContextPackReceipt(receipt);
        } catch (StoreNotReadyException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new StoreNotReadyException("context pack receipt is invalid", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private ContextPack decodeContextPackReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        Object rawSections = value.get("sections");
        if (!(rawSections instanceof Map<?, ?> map)) throw new StoreNotReadyException("context pack receipt sections are invalid");
        Map<ContextPack.Section, List<ContextPack.Entry>> sections = new java.util.EnumMap<>(ContextPack.Section.class);
        for (ContextPack.Section section : ContextPack.Section.values()) {
            Object rawEntries = map.get(section.name());
            if (!(rawEntries instanceof List<?> entries)) throw new StoreNotReadyException("context pack receipt section is invalid");
            List<ContextPack.Entry> decoded = new ArrayList<>();
            for (Object rawEntry : entries) {
                if (!(rawEntry instanceof Map<?, ?> entry)) throw new StoreNotReadyException("context pack receipt entry is invalid");
                Object revision = entry.get("revision");
                Object reasons = entry.get("matchReasons");
                if (!(reasons instanceof List<?> reasonList)
                        || reasonList.stream().anyMatch(reason -> !(reason instanceof String))) throw new StoreNotReadyException("context pack receipt entry is invalid");
                decoded.add(new ContextPack.Entry(new wiki.core.model.RevisionRef(wiki.core.model.RevisionKind.valueOf(string((Map<String, Object>) entry, "kind")),
                        string((Map<String, Object>) entry, "id"), exactPositiveLong(revision, "context pack receipt entry is invalid"),
                        string((Map<String, Object>) entry, "contentHash")), reasonList.stream().map(String.class::cast).toList(),
                        readContextPackRelationPath(entry), readContextPackEvidence(entry)));
            }
            sections.put(section, List.copyOf(decoded));
        }
        Object truncated = value.get("truncated");
        if (!(truncated instanceof Boolean booleanValue)) throw new StoreNotReadyException("context pack receipt truncated is invalid");
        return new ContextPack(new ContextPackId(string(value, "contextPackId")), new SnapshotId(string(value, "snapshotId")),
                string(value, "rankingProfile"), sections, new ReuseManifestId(string(value, "manifestDraftId")), booleanValue);
    }

    @SuppressWarnings("unchecked")
    private List<ContextPack.RelationPathStep> readContextPackRelationPath(Map<?, ?> entry) {
        if (!entry.containsKey("relationPath")) return List.of(); // Receipts written before S3 provenance fields remain replayable.
        Object raw = entry.get("relationPath");
        if (!(raw instanceof List<?> values)) throw new StoreNotReadyException("context pack receipt relation path is invalid");
        List<ContextPack.RelationPathStep> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> step)) throw new StoreNotReadyException("context pack receipt relation path is invalid");
            Map<String, Object> fields = (Map<String, Object>) step;
            result.add(new ContextPack.RelationPathStep(string(fields, "from"), string(fields, "type"), string(fields, "to")));
        }
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private List<wiki.core.model.RevisionRef> readContextPackEvidence(Map<?, ?> entry) {
        if (!entry.containsKey("evidence")) return List.of(); // Receipts written before S3 provenance fields remain replayable.
        Object raw = entry.get("evidence");
        if (!(raw instanceof List<?> values)) throw new StoreNotReadyException("context pack receipt evidence is invalid");
        List<wiki.core.model.RevisionRef> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> ref)) throw new StoreNotReadyException("context pack receipt evidence is invalid");
            Map<String, Object> fields = (Map<String, Object>) ref;
            result.add(new wiki.core.model.RevisionRef(wiki.core.model.RevisionKind.valueOf(string(fields, "kind")),
                    string(fields, "id"), exactPositiveLong(fields.get("revision"), "context pack receipt evidence is invalid"),
                    string(fields, "contentHash")));
        }
        return List.copyOf(result);
    }

    private static long exactPositiveLong(Object raw, String message) {
        if (!(raw instanceof Number number) || number.longValue() < 1 || number.doubleValue() != number.longValue()) {
            throw new StoreNotReadyException(message);
        }
        return number.longValue();
    }

    private Map<String, Object> manifestEntryReceipt(ReuseManifest.Entry entry) {
        return Map.of("kind", entry.ref().kind().name(), "id", entry.ref().id(), "revision", entry.ref().revision(),
                "contentHash", entry.ref().contentHash(), "usage", entry.usage().name(),
                "sectionKey", entry.sectionKey() == null ? "" : entry.sectionKey(), "quoted", entry.quoted());
    }
    private static List<String> normalizeReasons(List<String> reasons) { return reasons.stream().map(reason -> switch (reason) { case "EXACT_CANONICAL_KEY" -> "CANONICAL_KEY"; case "EXACT_ALIAS_OR_IDENTIFIER" -> "ALIAS"; case "FTS_CANDIDATE" -> "FULL_TEXT"; default -> reason; }).toList(); }

    private static List<String> normalizedKinds(List<String> values) {
        if (values == null) return List.of();
        return values.stream().map(value -> {
            try { return KnowledgeItem.ItemKind.valueOf(value.toUpperCase(Locale.ROOT)).name(); }
            catch (RuntimeException failure) { throw ApiException.validation("unsupported item kind"); }
        }).toList();
    }

    private static List<String> normalizedReviewStatuses(List<String> values) {
        if (values == null) return List.of();
        return values.stream().map(value -> {
            try { return ReviewStatus.valueOf(value.toUpperCase(Locale.ROOT)).name(); }
            catch (RuntimeException failure) { throw ApiException.validation("unsupported review status"); }
        }).toList();
    }

    private Snapshot requireSnapshot(AuthorizedPrincipal principal, String id) {
        var metadata = store.reads().findVisibleSnapshotMetadata(new SnapshotId(id), allowedNamespaces(principal, "wiki.read"))
                .filter(value -> VAULT_ID.equals(value.vaultId()))
                .orElseThrow(ApiException::notFound);
        if (!metadata.snapshot().expiresAt().isAfter(Instant.now(clock))) throw ApiException.snapshotExpired();
        return metadata.snapshot();
    }

    private void requireVisible(AuthorizedPrincipal principal, ReadRepository.RevisionAuthorizationMetadata metadata, long commit) {
        requireGrant(principal, metadata.namespaceId(), "wiki.read");
        if (!metadata.visibleAt(commit)) throw ApiException.notFound();
        if (metadata.revisionRevoked()) throw ApiException.revisionRevoked();
        if (metadata.sourceRevoked()) throw ApiException.sourceUnavailable();
    }

    private static List<String> allowedNamespaces(AuthorizedPrincipal principal, String scope) {
        String purpose = purposeName(principal);
        return principal.namespaceGrants().stream()
                .filter(grant -> grant.scopes().contains(scope) && grant.purposes().contains(purpose))
                .map(NamespaceGrant::namespaceId).toList();
    }

    private static void requireGrant(AuthorizedPrincipal principal, String namespace, String scope) {
        if (!allowedNamespaces(principal, scope).contains(namespace)) throw ApiException.namespaceDenied();
    }

    private Snapshot requireSnapshotIncludingExpired(AuthorizedPrincipal principal, String id) {
        var metadata = store.reads().findVisibleSnapshotMetadata(new SnapshotId(id), allowedNamespaces(principal, "wiki.read"))
                .filter(value -> VAULT_ID.equals(value.vaultId()))
                .orElseThrow(ApiException::notFound);
        return metadata.snapshot();
    }

    private static ResponseMetadata metadata(Snapshot snapshot, String etag) {
        return new ResponseMetadata(etag, snapshot.snapshotId().value(), snapshot.commitSeq(),
                snapshot.policyRevision(), snapshot.indexRevision());
    }

    private static PrincipalPurpose purpose(String value) {
        try { return PrincipalPurpose.valueOf(value.toUpperCase()); }
        catch (RuntimeException failure) { throw ApiException.purposeDenied(); }
    }

    private Registration mapRegistration(RegistrationRepository.RegistrationRecord source) {
        Map<String, Object> executable;
        try { executable = json.readValue(source.executableIdentityJson(), new TypeReference<Map<String, Object>>() { }); }
        catch (Exception failure) { throw new StoreNotReadyException("stored executable identity is invalid", failure); }
        return new Registration(source.requestId(), source.publisherName(), source.agentAppId(), executable,
                source.scopes(), source.namespaces(), source.purposes(), source.egress(), source.status(),
                source.submittedAt(), source.decidedAt(), source.credentialIdPlaceholder());
    }

    private OperationRepository.OperationKey operation(CommandContext command, String route, String principal) {
        return new OperationRepository.OperationKey(VAULT_ID, principal, route, command.idempotencyKey());
    }

    private OperationRepository.CompletionDraft completion(
            CommandContext command, String route, String purpose, Map<String, Object> objectRefs,
            Map<String, Object> response) {
        String operationId = response.get("operationId") instanceof String value ? value : opaque("op");
        return new OperationRepository.CompletionDraft(
                writeJson(response), CompletionStatus.COMPLETED,
                new OperationRepository.AuditDraft(opaque("aud"), command.requestId(), operationId,
                        purpose, writeJson(List.of(objectRefs)), "COMPLETED"));
    }

    private OperationRepository.CompletionDraft failedCompletion(
            CommandContext command, String route, String purpose, String credentialId, String operationId) {
        return new OperationRepository.CompletionDraft(
                writeJson(Map.of("code", "SERVICE_NOT_READY")), CompletionStatus.FAILED,
                new OperationRepository.AuditDraft(opaque("aud"), command.requestId(), operationId,
                        purpose, writeJson(List.of(Map.of("credentialId", credentialId, "route", route))), "FAILED"));
    }

    private static void requireCompleted(OperationRepository.ClaimDisposition disposition) {
        if (disposition == OperationRepository.ClaimDisposition.PENDING
                || disposition == OperationRepository.ClaimDisposition.FAILED) throw ApiException.serviceNotReady();
    }

    private String principalId(AuthorizedPrincipal principal) {
        Principal value = principal.principal();
        return operationPrincipal(value, principal.agentInstanceId());
    }

    static String operationPrincipal(Principal principal, String agentInstanceId) {
        String base = principal.subjectSidHash() + ":" + principal.agentAppId().value() + ":" + principal.credentialId().value();
        return agentInstanceId == null ? base : base + ":" + agentInstanceId;
    }

    private static String purposeName(AuthorizedPrincipal principal) {
        PrincipalPurpose purpose = principal.principal().purpose();
        return purpose == null ? "unspecified" : purpose.name().toLowerCase();
    }

    private String requestHash(Object value) {
        try {
            Object normalized = json.convertValue(value, Object.class);
            String canonical = canonicalJson(normalized);
            return sha256(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException failure) {
            throw ApiException.validation("request cannot be hashed");
        }
    }

    @SuppressWarnings("unchecked")
    private static String canonicalJson(Object value) {
        if (value == null) return "null";
        if (value instanceof String text) return quoteJson(text);
        if (value instanceof Boolean bool) return bool.toString();
        if (value instanceof Number number) {
            long exact = number.longValue();
            if (number.doubleValue() != exact || Math.abs(exact) > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("request numbers must be safe integers");
            }
            return Long.toString(exact);
        }
        if (value instanceof List<?> list) return list.stream().map(S2ServiceAdapter::canonicalJson)
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>(S2ServiceAdapter::compareCodePoints);
            map.forEach((key, item) -> {
                if (!(key instanceof String text)) throw new IllegalArgumentException("request object keys must be strings");
                sorted.put(java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC), item);
            });
            return sorted.entrySet().stream().map(entry -> quoteJson(entry.getKey()) + ":" + canonicalJson(entry.getValue()))
                    .collect(java.util.stream.Collectors.joining(",", "{", "}"));
        }
        throw new IllegalArgumentException("unsupported request value");
    }

    private static String quoteJson(String value) {
        String normalized = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC);
        StringBuilder result = new StringBuilder("\"");
        normalized.codePoints().forEach(codePoint -> {
            if (codePoint == '\"') result.append("\\\"");
            else if (codePoint == '\\') result.append("\\\\");
            else if (codePoint <= 0x1f) result.append(String.format("\\u%04x", codePoint));
            else result.appendCodePoint(codePoint);
        });
        return result.append('\"').toString();
    }

    private static int compareCodePoints(String left, String right) {
        var l = left.codePoints().iterator(); var r = right.codePoints().iterator();
        while (l.hasNext() && r.hasNext()) { int compared = Integer.compare(l.nextInt(), r.nextInt()); if (compared != 0) return compared; }
        return Boolean.compare(l.hasNext(), r.hasNext());
    }

    private Map<String, Object> snapshotReceipt(Snapshot snapshot) {
        return Map.of("snapshotId", snapshot.snapshotId().value(), "commitSeq", snapshot.commitSeq(),
                "indexRevision", snapshot.indexRevision(), "policyRevision", snapshot.policyRevision(),
                "rankingProfile", snapshot.rankingProfile(), "consistency", snapshot.consistency().name(),
                "expiresAt", snapshot.expiresAt().toString());
    }

    @SuppressWarnings("unchecked")
    private ReuseManifest readManifestReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        Object entriesValue = value.get("entries");
        if (!(entriesValue instanceof List<?> rawEntries)) throw new StoreNotReadyException("manifest receipt entries are invalid");
        List<ReuseManifest.Entry> entries = new ArrayList<>();
        for (Object raw : rawEntries) {
            if (!(raw instanceof Map<?, ?> map)) throw new StoreNotReadyException("manifest receipt entry is invalid");
            Object revision = map.get("revision"); Object quoted = map.get("quoted");
            if (!(revision instanceof Number number) || !(quoted instanceof Boolean flag)) throw new StoreNotReadyException("manifest receipt entry fields are invalid");
            String section = stringOrEmpty(map.get("sectionKey"));
            entries.add(new ReuseManifest.Entry(new wiki.core.model.RevisionRef(RevisionKind.valueOf(stringValue(map.get("kind"))),
                    stringValue(map.get("id")), number.longValue(), stringValue(map.get("contentHash"))),
                    ReuseManifest.Usage.valueOf(stringValue(map.get("usage"))), section.isEmpty() ? null : section, flag));
        }
        String output = stringOrEmpty(value.get("outputHash"));
        return new ReuseManifest(new ReuseManifestId(string(value, "manifestId")), string(value, "taskFingerprint"),
                new AgentAppId(string(value, "agentAppId")), new SnapshotId(string(value, "snapshotId")), entries,
                output.isEmpty() ? null : output, ReuseManifest.ManifestStatus.valueOf(string(value, "status")));
    }

    private static String stringValue(Object value) {
        if (!(value instanceof String text) || text.isBlank()) throw new StoreNotReadyException("manifest receipt field is invalid");
        return text;
    }
    private static String stringOrEmpty(Object value) {
        if (!(value instanceof String text)) throw new StoreNotReadyException("manifest receipt field is invalid");
        return text;
    }

    private Snapshot readSnapshotReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new Snapshot(new SnapshotId(string(value, "snapshotId")), number(value, "commitSeq"),
                number(value, "indexRevision"), number(value, "policyRevision"), string(value, "rankingProfile"),
                Snapshot.Consistency.valueOf(string(value, "consistency")), Instant.parse(string(value, "expiresAt")));
    }

    private Map<String, Object> registrationReceipt(RegistrationRepository.RegistrationRecord record) {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("requestId", record.requestId()); value.put("publisherName", record.publisherName());
        value.put("agentAppId", record.agentAppId()); value.put("executableIdentityJson", record.executableIdentityJson());
        value.put("scopes", record.scopes()); value.put("namespaces", record.namespaces()); value.put("purposes", record.purposes());
        value.put("egress", record.egress()); value.put("status", record.status()); value.put("submittedAt", record.submittedAt().toString());
        value.put("credentialId", record.credentialIdPlaceholder());
        return value;
    }

    private RegistrationRepository.RegistrationRecord readRegistrationReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new RegistrationRepository.RegistrationRecord(string(value, "requestId"), string(value, "publisherName"),
                string(value, "agentAppId"), string(value, "executableIdentityJson"), strings(value, "scopes"),
                strings(value, "namespaces"), strings(value, "purposes"), string(value, "egress"), string(value, "status"),
                Instant.parse(string(value, "submittedAt")), null, string(value, "credentialId"));
    }

    private Map<String, Object> rotatedReceipt(RegistrationRepository.CredentialOperationOutcome outcome) {
        return Map.of("operationId", outcome.operationId(), "credentialId", outcome.credential().credentialId(),
                "credentialEpoch", outcome.credential().credentialEpoch(), "rotatedAt", outcome.occurredAt().toString());
    }

    private RotatedCredential readRotatedReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new RotatedCredential(string(value, "operationId"), string(value, "credentialId"),
                number(value, "credentialEpoch"), Instant.parse(string(value, "rotatedAt")), "");
    }

    private Map<String, Object> revokedReceipt(RegistrationRepository.CredentialOperationOutcome outcome) {
        return Map.of("operationId", outcome.operationId(), "credentialId", outcome.credential().credentialId(),
                "credentialEpoch", outcome.credential().credentialEpoch(), "policyEpoch", outcome.policyEpoch(),
                "revokedAt", outcome.occurredAt().toString());
    }

    private RevokedCredential readRevokedReceipt(OperationRepository.OperationRecord receipt) {
        Map<String, Object> value = readReceipt(receipt);
        return new RevokedCredential(string(value, "operationId"), string(value, "credentialId"),
                number(value, "credentialEpoch"), number(value, "policyEpoch"), Instant.parse(string(value, "revokedAt")));
    }

    private Map<String, Object> readReceipt(OperationRepository.OperationRecord receipt) {
        if (!"COMPLETED".equals(receipt.completionStatus())) throw ApiException.serviceNotReady();
        try { return json.readValue(receipt.responseJson(), new TypeReference<Map<String, Object>>() { }); }
        catch (Exception failure) { throw new StoreNotReadyException("stored operation receipt is invalid", failure); }
    }

    private static String string(Map<String, Object> value, String key) {
        Object item = value.get(key); if (!(item instanceof String text) || text.isBlank()) throw new StoreNotReadyException("receipt field is invalid: " + key); return text;
    }
    private static long number(Map<String, Object> value, String key) {
        Object item = value.get(key); if (!(item instanceof Number number) || number.longValue() < 0 || number.doubleValue() != number.longValue()) throw new StoreNotReadyException("receipt field is invalid: " + key); return number.longValue();
    }
    private static List<String> strings(Map<String, Object> value, String key) {
        Object item = value.get(key); if (!(item instanceof List<?> list) || list.stream().anyMatch(entry -> !(entry instanceof String))) throw new StoreNotReadyException("receipt field is invalid: " + key); return list.stream().map(String.class::cast).toList();
    }

    private void recoverPendingCredentialOperation(RegistrationRepository.CredentialOperationPlan plan) {
        Optional<byte[]> observed = secrets.read(plan.agentAppId(), plan.credentialId());
        try {
            String observedHash = observed.map(S2ServiceAdapter::sha256).orElse(null);
            CommandContext command = new CommandContext(plan.operationKey().idempotencyKey(), plan.requestId());
            String route = plan.operationKey().route();
            if (plan.action() == RegistrationRepository.CredentialAction.ROTATE
                    && plan.proposedSecretHash().equals(observedHash)) {
                store.registrations().finalizeCredentialOperation(plan.operationKey(),
                        pendingRequestHash(plan), observedHash,
                        outcome -> completion(command, route, "recovery", Map.of("credentialId", plan.credentialId()),
                                rotatedReceipt(outcome)));
                return;
            }
            if (plan.action() == RegistrationRepository.CredentialAction.REVOKE && observed.isEmpty()) {
                store.registrations().finalizeCredentialOperation(plan.operationKey(),
                        pendingRequestHash(plan), null,
                        outcome -> completion(command, route, "recovery", Map.of("credentialId", plan.credentialId()),
                                revokedReceipt(outcome)));
                return;
            }
            if (externalMatchesPrior(plan, observedHash, observed.isEmpty())) {
                store.registrations().failCredentialOperationIfExternalUnchanged(
                        plan.operationKey(), pendingRequestHash(plan), observedHash, observed.isEmpty(),
                        failedCompletion(command, route, "recovery", plan.credentialId(), plan.operationId()));
                return;
            }
            throw new StoreNotReadyException("external credential state cannot be reconciled safely");
        } finally {
            observed.ifPresent(S2ServiceAdapter::clear);
        }
    }

    private String pendingRequestHash(RegistrationRepository.CredentialOperationPlan plan) {
        OperationRepository.OperationRecord operation = store.operations().find(plan.operationKey())
                .orElseThrow(() -> new StoreNotReadyException("credential recovery plan has no operation receipt"));
        if (!"PENDING".equals(operation.completionStatus())) {
            throw new StoreNotReadyException("credential recovery plan has no pending operation receipt");
        }
        return operation.requestHash();
    }

    private void reconcileFailedCredentialMutation(
            RegistrationRepository.CredentialOperationPlan plan, String requestHash, CommandContext command,
            String route, String purpose, Optional<byte[]> priorSecret, RuntimeException failure) {
        try {
            RegistrationRepository.CredentialOperationPlan current = store.registrations()
                    .findCredentialOperationPlan(plan.operationKey())
                    .orElseThrow(() -> new StoreNotReadyException("credential operation plan disappeared during compensation"));
            if ("COMPLETED".equals(current.phase())) {
                Optional<byte[]> completedExternal = secrets.read(current.agentAppId(), current.credentialId());
                try {
                    String completedHash = completedExternal.map(S2ServiceAdapter::sha256).orElse(null);
                    boolean desired = current.action() == RegistrationRepository.CredentialAction.ROTATE
                            ? current.proposedSecretHash().equals(completedHash)
                            : completedExternal.isEmpty();
                    if (!desired) {
                        throw new StoreNotReadyException("completed credential operation has divergent external state");
                    }
                    return;
                } finally {
                    completedExternal.ifPresent(S2ServiceAdapter::clear);
                }
            }
            if (!"PENDING".equals(current.phase())) {
                throw new StoreNotReadyException("failed credential mutation has an unexpected durable phase");
            }
            restorePriorSecret(plan.agentAppId(), plan.credentialId(), priorSecret);
            Optional<byte[]> restored = secrets.read(plan.agentAppId(), plan.credentialId());
            try {
                String restoredHash = restored.map(S2ServiceAdapter::sha256).orElse(null);
                if (!externalMatchesPrior(plan, restoredHash, restored.isEmpty())) {
                    throw new StoreNotReadyException("credential compensation could not prove the prior external state");
                }
                store.registrations().failCredentialOperationIfExternalUnchanged(
                        plan.operationKey(), requestHash, restoredHash, restored.isEmpty(),
                        failedCompletion(command, route, purpose, plan.credentialId(), plan.operationId()));
            } finally {
                restored.ifPresent(S2ServiceAdapter::clear);
            }
        } catch (RuntimeException compensationFailure) {
            failure.addSuppressed(compensationFailure);
        }
    }

    private void restorePriorSecret(String app, String credential, Optional<byte[]> prior) {
        if (prior.isPresent()) {
            secrets.write(app, credential, prior.get());
        } else {
            secrets.delete(app, credential);
        }
    }

    private static boolean externalMatchesPrior(
            RegistrationRepository.CredentialOperationPlan plan, String observedHash, boolean absent) {
        return plan.priorSecretHash() == null ? absent : plan.priorSecretHash().equals(observedHash);
    }

    private String writeJson(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception failure) { throw ApiException.validation("request JSON cannot be persisted"); }
    }

    private static String sha256(byte[] value) {
        try { return "sha256:" + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** Server-derived registration binding; it is stable across credential rotations and process restarts. */
    private static String agentInstanceId(String registrationRequestId) {
        return "inst_" + sha256(registrationRequestId.getBytes(StandardCharsets.UTF_8)).substring("sha256:".length());
    }

    private static String opaque(String prefix) { return prefix + "_" + UUID.randomUUID().toString().replace("-", ""); }
    private static <T> List<T> distinct(List<T> values) { return List.copyOf(new LinkedHashSet<>(values)); }
    private static void clear(byte[] value) { if (value != null) java.util.Arrays.fill(value, (byte) 0); }

    private static <T> T translate(Supplier<T> action) {
        try { return action.get(); }
        catch (ApiException failure) { throw failure; }
        catch (IdempotencyKeyReusedException failure) { throw ApiException.idempotencyReused(); }
        catch (IllegalArgumentException failure) { throw ApiException.validation(failure.getMessage()); }
        catch (SearchIndexDegradedException failure) { throw ApiException.indexBehind(); }
        catch (StoreNotReadyException failure) { throw ApiException.serviceNotReady(); }
    }

    private long diskFreeBytes() {
        try { return java.nio.file.Files.getFileStore(store.databasePathForService()).getUsableSpace(); }
        catch (java.io.IOException failure) { return 0L; }
    }

    /**
     * Prevents service shutdown from closing the store between a credential saga's
     * external Credential Manager step and its durable finalize or compensation.
     * This intentionally does not acquire the SQLite writer queue while waiting.
     */
    void closeCredentialMutationsAndAwait() {
        credentialMutations.closeAndAwait();
    }

    private <T> T credentialMutation(Supplier<T> action) {
        return translate(() -> {
            try (CredentialMutationBarrier.Permit ignored = credentialMutations.enter()) {
                return action.get();
            }
        });
    }

    private static final class CredentialMutationBarrier {
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Condition drained = lock.newCondition();
        private boolean closing;
        private int inFlight;

        Permit enter() {
            lock.lock();
            try {
                if (closing) {
                    throw new StoreNotReadyException("credential mutations are closing");
                }
                inFlight++;
                return new Permit(this);
            } finally {
                lock.unlock();
            }
        }

        void closeAndAwait() {
            boolean interrupted = false;
            lock.lock();
            try {
                closing = true;
                while (inFlight != 0) {
                    try {
                        drained.await();
                    } catch (InterruptedException interruption) {
                        interrupted = true;
                    }
                }
            } finally {
                lock.unlock();
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void leave() {
            lock.lock();
            try {
                if (inFlight <= 0) {
                    throw new IllegalStateException("credential mutation barrier underflow");
                }
                inFlight--;
                if (inFlight == 0) {
                    drained.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        static final class Permit implements AutoCloseable {
            private CredentialMutationBarrier owner;

            private Permit(CredentialMutationBarrier owner) {
                this.owner = owner;
            }

            @Override
            public void close() {
                if (owner != null) {
                    CredentialMutationBarrier current = owner;
                    owner = null;
                    current.leave();
                }
            }
        }
    }

    public interface BootstrapSecretStore {
        void write(String agentAppId, String credentialId, byte[] secret);
        Optional<byte[]> read(String agentAppId, String credentialId);
        boolean delete(String agentAppId, String credentialId);
    }
}
