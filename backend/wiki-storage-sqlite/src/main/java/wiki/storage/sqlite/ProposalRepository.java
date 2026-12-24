package wiki.storage.sqlite;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.AuditId;
import wiki.core.ids.CredentialId;
import wiki.core.ids.ItemId;
import wiki.core.ids.NamespaceId;
import wiki.core.ids.ProposalId;
import wiki.core.ids.SnapshotId;
import wiki.core.ids.WriteGrantId;
import wiki.core.model.Head;
import wiki.core.model.OperationReceipt.CompletionStatus;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;
import wiki.core.proposal.ApprovalRecord;
import wiki.core.proposal.CanonicalProposalOperation;
import wiki.core.proposal.CommitReceipt;
import wiki.core.proposal.GrantBindingPolicy;
import wiki.core.proposal.HeadExpectation;
import wiki.core.proposal.Principal;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalContentHash;
import wiki.core.proposal.ProposalDiff;
import wiki.core.proposal.ProposalOperation;
import wiki.core.proposal.ProposalRequests;
import wiki.core.proposal.ProposalStatus;
import wiki.core.proposal.ProposalTransition;
import wiki.core.proposal.ValidationIssue;
import wiki.core.proposal.ValidationReport;
import wiki.core.proposal.VerifiedProposalHash;
import wiki.core.proposal.WriteGrant;
import wiki.core.proposal.WriteGrantRevocationPolicy;
import wiki.core.proposal.WriteGrantRevocationRequest;

/**
 * S4 persistence boundary.  Every mutating operation claims and completes its
 * OperationReceipt in the same SQLite transaction as the proposal state it
 * changes.  No S4 route is allowed to leave a PENDING receipt behind.
 */
public final class ProposalRepository {
    private final SqliteWikiStore store;
    private final Clock clock;

    ProposalRepository(SqliteWikiStore store, Clock clock) { this.store = store; this.clock = clock; }

    /** Metadata derived from the authenticated request, never from proposal JSON. */
    public record MutationContext(OperationRepository.OperationKey operation, String requestHash, String requestId,
                                  Principal principal, long policyEpoch, String requiredScope, String auditId) {
        public MutationContext {
            Objects.requireNonNull(operation, "operation");
            if (requestHash == null || !requestHash.startsWith("sha256:")) throw new IllegalArgumentException("requestHash must use sha256:");
            if (requestId == null || requestId.isBlank() || requiredScope == null || requiredScope.isBlank() || auditId == null || auditId.isBlank()) throw new IllegalArgumentException("request metadata is required");
            Objects.requireNonNull(principal, "principal"); if (policyEpoch < 0) throw new IllegalArgumentException("policyEpoch must be non-negative");
        }
    }

    /** Persistence implementation used by the S4 service adapter. */
    public Proposal createProposal(Proposal proposal, MutationContext context) {
        Objects.requireNonNull(proposal, "proposal");
        return inTransaction(context, proposal.namespaceId(), "wiki.propose", connection -> {
            Optional<Proposal> existing = find(connection, proposal.proposalId());
            if (existing.isPresent()) {
                if (!ProposalContentHash.proposalHash(existing.get()).equals(ProposalContentHash.proposalHash(proposal))) throw new IllegalArgumentException("proposalId already has different content");
                return existing.get();
            }
            requireSnapshot(connection, proposal.baseSnapshotId(), proposal.namespaceId());
            insertProposal(connection, proposal, context.principal());
            return proposal;
        });
    }

    public Optional<Proposal> findProposal(ProposalId id) {
        try (Connection c = store.serviceConnection()) { return find(c, id); }
        catch (SQLException e) { throw new StoreNotReadyException("proposal read unavailable", e); }
    }
    public Proposal getProposal(ProposalId id) { return findProposal(id).orElseThrow(() -> new IllegalArgumentException("proposal not found")); }
    /** Service authorization helper; caller must still apply current namespace/purpose/policy checks. */
    public Principal getProposalCreator(ProposalId id) {
        try (Connection c = store.serviceConnection()) { return creator(c, id); }
        catch (SQLException e) { throw new StoreNotReadyException("proposal creator read unavailable", e); }
    }
    public ProposalDiff getProposalDiff(ProposalId id) { return diff(getProposal(id)); }
    public Optional<ValidationReport> getValidation(ProposalId id) {
        try (Connection c = store.serviceConnection(); PreparedStatement s = c.prepareStatement("SELECT validation_json FROM proposals WHERE proposal_id=?")) {
            s.setString(1, id.value()); try (ResultSet r=s.executeQuery()) { return r.next() && r.getString(1) != null ? Optional.of(decodeValidation(r.getString(1))) : Optional.empty(); }
        } catch (SQLException e) { throw new StoreNotReadyException("validation read unavailable", e); }
    }
    public Optional<ApprovalOutcome> getApproval(ProposalId id) {
        try (Connection c = store.serviceConnection()) {
            Proposal proposal = get(c, id);
            try (PreparedStatement s = c.prepareStatement("SELECT approval_id,reviewer_subject_sid_hash,reviewer_agent_app_id,reviewer_credential_id,approved_proposal_hash,approved_diff_hash,approved_at FROM proposal_approval_generations WHERE proposal_id=? AND approved_proposal_hash=?")) {
                s.setString(1,id.value()); s.setString(2,ProposalContentHash.proposalHash(proposal).value());
                try(ResultSet r=s.executeQuery()){if(!r.next())return Optional.empty(); ApprovalRecord approval=new ApprovalRecord(r.getString(1),id,new Principal(r.getString(2),new AgentAppId(r.getString(3)),new CredentialId(r.getString(4))),new VerifiedProposalHash(r.getString(5)),new VerifiedProposalHash(r.getString(6)),Instant.parse(r.getString(7)));return Optional.of(new ApprovalOutcome(proposal,approval,grant(c,proposal).orElseThrow()));}
            }
        } catch (SQLException e) { throw new StoreNotReadyException("approval read unavailable",e); }
    }
    public Optional<CommitReceipt> getCommitReceipt(ProposalId id) {
        try (Connection c = store.serviceConnection(); PreparedStatement s=c.prepareStatement("SELECT receipt_id,grant_id,proposal_hash,commit_seq,audit_id,created_at FROM proposal_commit_receipts_v2 WHERE proposal_id=? ORDER BY created_at DESC LIMIT 1")) {
            s.setString(1,id.value());try(ResultSet r=s.executeQuery()){if(!r.next())return Optional.empty();long commitSeq=r.getLong(4);Instant committedAt=Instant.parse(r.getString(6));return Optional.of(new CommitReceipt(r.getString(1),commitRevisions(c,r.getString(1)),commitHeads(c,r.getString(1),true,commitSeq),commitHeads(c,r.getString(1),false,commitSeq),commitSeq,new VerifiedProposalHash(r.getString(3)),new WriteGrantId(r.getString(2)),new AuditId(r.getString(5)),committedAt));}
        } catch (SQLException e) { throw new StoreNotReadyException("commit receipt read unavailable",e); }
    }

    public ValidationReport validate(ProposalRequests.Validate request, MutationContext context) {
        return inTransaction(context, null, "wiki.propose", c -> {
            Proposal p = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
            requireCurrentAuthorization(c, p.namespaceId(), context, "wiki.propose");
            requireProposalOwner(c, p.proposalId(), context.principal());
            ProposalTransition.requirePermitted(p.status(), ProposalStatus.VALIDATING);
            transition(c, p.proposalId(), p.status(), ProposalStatus.VALIDATING);
            List<ValidationIssue> issues = validateProposal(c, p);
            ValidationReport report = new ValidationReport(request.proposalHash(), issues);
            updateValidation(c, p.proposalId(), report, report.valid() ? ProposalStatus.VALIDATED : ProposalStatus.VALIDATION_FAILED);
            return report;
        });
    }

    public Proposal submit(ProposalRequests.Submit request, MutationContext context) {
        return inTransaction(context, null, "wiki.propose", c -> {
            Proposal p = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
            requireCurrentAuthorization(c, p.namespaceId(), context, "wiki.propose");
            requireProposalOwner(c, p.proposalId(), context.principal()); ProposalTransition.requirePermitted(p.status(), ProposalStatus.SUBMITTED);
            transition(c, p.proposalId(), p.status(), ProposalStatus.SUBMITTED); return get(c, p.proposalId());
        });
    }

    public ApprovalOutcome approve(ProposalRequests.Approve request, MutationContext context) {
        return inTransaction(context, null, "wiki.review", c -> {
            Proposal p = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
            requireCurrentAuthorization(c, p.namespaceId(), context, "wiki.review");
            if (samePrincipal(c, p.proposalId(), context.principal())) throw new IllegalArgumentException("proposal creator cannot review");
            ProposalDiff d = diff(p); if (!d.diffHash().equals(request.diffHash())) throw new IllegalArgumentException("stale diff hash");
            ProposalTransition.requirePermitted(p.status(), ProposalStatus.APPROVED);
            if (!request.grantExpiresAt().isAfter(Instant.now(clock))) throw new IllegalArgumentException("grant expiry must be future");
            String approvalId = opaque("apr"); String grantId = opaque("wgr");
            ApprovalRecord approval = new ApprovalRecord(approvalId, p.proposalId(), context.principal(), request.proposalHash(), request.diffHash(), Instant.now(clock));
            WriteGrant grant = new WriteGrant(new WriteGrantId(grantId), p.proposalId(), request.proposalHash(), p.baseSnapshotId(), ProposalContentHash.expectedHeadsHash(p),
                    creator(c, p.proposalId()), p.changes().stream().map(Proposal.Change::operation).collect(java.util.stream.Collectors.toUnmodifiableSet()), Set.of(p.namespaceId()),
                    currentPolicyEpoch(c, creator(c, p.proposalId()), p.namespaceId(), "wiki.commit.approved"), 1, request.grantExpiresAt(), WriteGrant.GrantStatus.ACTIVE);
            insertApproval(c, approval); insertGrant(c, grant); transition(c, p.proposalId(), p.status(), ProposalStatus.APPROVED);
            return new ApprovalOutcome(get(c, p.proposalId()), approval, grant);
        });
    }

    public Proposal reject(ProposalRequests.Reject request, MutationContext context) {
        return inTransaction(context, null, "wiki.review", c -> {
            Proposal p = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
            requireCurrentAuthorization(c, p.namespaceId(), context, "wiki.review");
            if (samePrincipal(c, p.proposalId(), context.principal())) throw new IllegalArgumentException("proposal creator cannot review");
            ProposalStatus to = request.decision() == ProposalRequests.Reject.Decision.REJECTED ? ProposalStatus.REJECTED : ProposalStatus.NEEDS_CHANGES;
            ProposalTransition.requirePermitted(p.status(), to); transition(c, p.proposalId(), p.status(), to); return get(c, p.proposalId());
        });
    }

    public WriteGrant getWriteGrant(ProposalId id) {
        try (Connection c = store.serviceConnection()) { return grant(c, get(c, id)).orElseThrow(() -> new IllegalArgumentException("write grant not found")); }
        catch (SQLException e) { throw new StoreNotReadyException("grant read unavailable", e); }
    }

    public RebaseOutcome rebase(ProposalRequests.Rebase request, MutationContext context) {
        return inTransaction(context, null, "wiki.propose", c -> {
            Proposal old = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
            requireCurrentAuthorization(c, old.namespaceId(), context, "wiki.propose");
            requireProposalOwner(c, old.proposalId(), context.principal()); ProposalTransition.requirePermitted(old.status(), ProposalStatus.REBASED);
            requireSnapshot(c, request.ontoSnapshotId(), old.namespaceId());
            Proposal rebased = new Proposal(old.proposalId(), request.ontoSnapshotId(), old.namespaceId(), old.purpose(), request.expectedHeads(), old.changes(), ProposalStatus.REBASED, old.ordinaryFields());
            replaceProposalContent(c, rebased); transition(c, old.proposalId(), old.status(), ProposalStatus.REBASED);
            return new RebaseOutcome(get(c, old.proposalId()), request.proposalHash());
        });
    }

    public WriteGrant revoke(WriteGrantRevocationRequest request, MutationContext context) {
        return inTransaction(context, null, "wiki.review", c -> {
            Proposal proposal = get(c, request.proposalId());
            WriteGrant g = grant(c, proposal).orElseThrow(() -> new IllegalArgumentException("write grant not found"));
            requireCurrentAuthorization(c, proposal.namespaceId(), context, "wiki.review");
            WriteGrantRevocationPolicy.Decision decision = WriteGrantRevocationPolicy.evaluate(g, request);
            if (decision == WriteGrantRevocationPolicy.Decision.MISMATCH) throw new GrantMismatchException();
            if (decision == WriteGrantRevocationPolicy.Decision.NOT_ACTIVE) throw new GrantNotActiveException();
            if (decision == WriteGrantRevocationPolicy.Decision.REVOKED) {
                exec(c, "UPDATE write_grant_generations SET status='REVOKED',revoked_at=?,revoked_reason=? WHERE grant_id=? AND status='ACTIVE'", now(), request.reason(), g.grantId().value());
            }
            return grant(c, proposal).orElseThrow();
        });
    }

    /**
     * One real SQLite commit: grant/policy/approval/hash/head CAS/revisions/
     * receipt/audit/outbox.  A HEAD_CONFLICT is itself committed together with
     * invalidating the grant, so old approval can never be reused.
     */
    public CommitOutcome commit(ProposalRequests.Commit request, MutationContext context) {
        return inTransaction(context, null, "wiki.commit.approved", c -> commitInside(c, request, context));
    }

    private CommitOutcome commitInside(Connection c, ProposalRequests.Commit request, MutationContext context) throws SQLException {
        Proposal p = requireHash(find(c, request.proposalId()).orElseThrow(() -> new IllegalArgumentException("proposal not found")), request.proposalHash());
        WriteGrant g = grant(c, p).orElseThrow(() -> new GrantNotActiveException());
        if (!g.grantId().equals(request.grantId())) throw new GrantMismatchException();
        requireCurrentAuthorization(c, p.namespaceId(), context, "wiki.commit.approved");
        requireExactApproval(c, p, request.proposalHash(), diff(p).diffHash());
        GrantBindingPolicy.Decision decision = GrantBindingPolicy.evaluate(new GrantBindingPolicy.Binding(g, p,
                p.changes().stream().map(Proposal.Change::operation).collect(java.util.stream.Collectors.toUnmodifiableSet()), context.principal(), context.policyEpoch(), Instant.now(clock)));
        if (decision != GrantBindingPolicy.Decision.ALLOWED) throw new GrantNotActiveException();
        ProposalTransition.requirePermitted(p.status(), ProposalStatus.COMMITTING); transition(c, p.proposalId(), p.status(), ProposalStatus.COMMITTING);
        if (!headsMatch(c, p.expectedHeads())) {
            transition(c, p.proposalId(), ProposalStatus.COMMITTING, ProposalStatus.CONFLICTED);
            exec(c, "UPDATE write_grant_generations SET status='REVOKED',revoked_at=?,revoked_reason=? WHERE grant_id=? AND status='ACTIVE'", now(), "HEAD_CONFLICT", g.grantId().value());
            return CommitOutcome.headConflict(get(c, p.proposalId()));
        }
        // Keep the operation claim and COMMITTING lifecycle outside publication.
        // A late domain conflict must undo every canonical side effect, including
        // the commit counter, before durably recording conflict/revocation below.
        Savepoint publication = c.setSavepoint("proposal_publication");
        long seq = SqliteWikiStore.nextCommit(c);
        List<Head> before = headsBefore(c, p.expectedHeads());
        List<RevisionRef> written;
        try {
            written = writeCanonicalChanges(c, p, seq, context.principal());
        } catch (HeadConflictException conflict) {
            c.rollback(publication);
            c.releaseSavepoint(publication);
            return conflictAndRevoke(c, p, g, "HEAD_CONFLICT");
        } catch (RevisionConflictException conflict) {
            c.rollback(publication);
            c.releaseSavepoint(publication);
            return conflictAndRevoke(c, p, g, "REVISION_CONFLICT");
        }
        c.releaseSavepoint(publication);
        List<Head> after = headsAfter(c, p.expectedHeads());
        String audit = context.auditId();
        exec(c, "UPDATE write_grant_generations SET status='CONSUMED',consumed_at=? WHERE grant_id=? AND status='ACTIVE'", now(), g.grantId().value());
        transition(c, p.proposalId(), ProposalStatus.COMMITTING, ProposalStatus.COMMITTED);
        OperationRepository ops = new OperationRepository(store, clock);
        String receiptId = opaque("rcp");
        Instant committedAt = clock.instant();
        CommitReceipt receipt = new CommitReceipt(receiptId, written, before, after, seq, request.proposalHash(), g.grantId(), new AuditId(audit), committedAt);
        insertCommitReceipt(c, receipt, p.proposalId(), committedAt);
        // complete is invoked by inTransaction after serializing the semantic response; audit is appended there.
        return CommitOutcome.committed(receipt);
    }

    private CommitOutcome conflictAndRevoke(Connection c, Proposal p, WriteGrant grant, String code) throws SQLException {
        transition(c, p.proposalId(), ProposalStatus.COMMITTING, ProposalStatus.CONFLICTED);
        exec(c, "UPDATE write_grant_generations SET status='REVOKED',revoked_at=?,revoked_reason=? WHERE grant_id=? AND status='ACTIVE'", now(), code, grant.grantId().value());
        return CommitOutcome.conflicted(get(c, p.proposalId()), code);
    }

    private <T> T inTransaction(MutationContext context, NamespaceId namespace, String scope, SqlAction<T> action) {
        try (SqliteWikiStore.WriterPermit ignored = store.acquireWriter(); Connection c = store.serviceConnection()) {
            c.setAutoCommit(false); OperationRepository ops = new OperationRepository(store, clock);
            try {
                OperationRepository.ClaimResult claim = ops.claim(c, context.operation(), context.requestHash());
                if (!claim.executionGranted()) {
                    if (claim.disposition() == OperationRepository.ClaimDisposition.PENDING) throw new StoreNotReadyException("S4 operation receipt unexpectedly pending");
                    throw new ReplayRequiredException(claim.operation());
                }
                if (namespace != null) requireCurrentAuthorization(c, namespace, context, scope);
                T value = action.run(c);
                String response = semanticReceiptJson(value);
                ops.complete(c, context.operation(), context.requestHash(), response, CompletionStatus.COMPLETED,
                        new OperationRepository.AuditDraft(context.auditId(), context.requestId(), context.operation().idempotencyKey(), context.principal().purpose() == null ? "interactive_assistance" : context.principal().purpose().name().toLowerCase(), "[]", "COMPLETED"));
                crashAt("BEFORE_COMMIT"); c.commit(); return value;
            } catch (SQLException | RuntimeException failure) { OperationRepository.rollback(c, failure); throw failure; }
            finally { c.setAutoCommit(true); }
        } catch (SQLException e) { throw new StoreNotReadyException("proposal transaction failed", e); }
    }

    private void insertProposal(Connection c, Proposal p, Principal creator) throws SQLException {
        String hash = ProposalContentHash.proposalHash(p).value(); String heads = ProposalContentHash.expectedHeadsHash(p).value(); String time = now();
        String vault = vaultForNamespace(c, p.namespaceId());
        exec(c, "INSERT INTO proposals(proposal_id,vault_id,namespace_id,base_snapshot_id,creator_subject_sid_hash,creator_agent_app_id,creator_credential_id,purpose,proposal_json,proposal_hash,expected_heads_hash,validation_status,status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p.proposalId().value(), vault, p.namespaceId().value(), p.baseSnapshotId().value(), creator.subjectSidHash(), creator.agentAppId().value(), creator.credentialId().value(), p.purpose().name(), encodeProposal(p), hash, heads, "NOT_VALIDATED", p.status().name(), time, time);
        insertExpectedHeads(c, p); insertChanges(c, p);
    }
    private Optional<Proposal> find(Connection c, ProposalId id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT proposal_json,status FROM proposals WHERE proposal_id=?")) { s.setString(1,id.value()); try (ResultSet r=s.executeQuery()) { if(!r.next()) return Optional.empty(); Proposal p=decodeProposal(r.getString(1)); return Optional.of(new Proposal(p.proposalId(),p.baseSnapshotId(),p.namespaceId(),p.purpose(),p.expectedHeads(),p.changes(),ProposalStatus.valueOf(r.getString(2)),p.ordinaryFields())); } }
    }
    private Proposal get(Connection c, ProposalId id) throws SQLException { return find(c,id).orElseThrow(()->new IllegalArgumentException("proposal not found")); }
    private void insertExpectedHeads(Connection c, Proposal p) throws SQLException { int i=0; for(HeadExpectation h:p.expectedHeads()) exec(c,"INSERT INTO proposal_expected_heads(proposal_id,ordinal,item_id,branch,expected_head_etag,expected_absent) VALUES(?,?,?,?,?,?)",p.proposalId().value(),i++,h.itemId().value(),h.effectiveBranch(),h.headEtag(),h.expectedAbsent()?1:0); }
    private void insertChanges(Connection c, Proposal p) throws SQLException { int i=0; for(Proposal.Change x:p.changes()) exec(c,"INSERT INTO proposal_changes(proposal_id,ordinal,operation,client_change_id,payload_json) VALUES(?,?,?,?,?)",p.proposalId().value(),i++,x.operation().name(),x.clientChangeId(),Json.write(x.payload())); }
    private void replaceProposalContent(Connection c, Proposal p) throws SQLException { exec(c,"DELETE FROM proposal_expected_heads WHERE proposal_id=?",p.proposalId().value()); exec(c,"DELETE FROM proposal_changes WHERE proposal_id=?",p.proposalId().value()); exec(c,"UPDATE proposals SET base_snapshot_id=?,proposal_json=?,proposal_hash=?,expected_heads_hash=?,validation_json=NULL,diff_json=NULL,diff_hash=NULL,validation_status='NOT_VALIDATED',updated_at=? WHERE proposal_id=?",p.baseSnapshotId().value(),encodeProposal(p),ProposalContentHash.proposalHash(p).value(),ProposalContentHash.expectedHeadsHash(p).value(),now(),p.proposalId().value()); insertExpectedHeads(c,p); insertChanges(c,p); }
    private void transition(Connection c, ProposalId id, ProposalStatus from, ProposalStatus to) throws SQLException { ProposalTransition.requirePermitted(from,to); try(PreparedStatement s=c.prepareStatement("UPDATE proposals SET status=?,updated_at=? WHERE proposal_id=? AND status=?")){s.setString(1,to.name());s.setString(2,now());s.setString(3,id.value());s.setString(4,from.name());if(s.executeUpdate()!=1)throw new IllegalStateException("proposal transition lost");} }
    private void updateValidation(Connection c, ProposalId id, ValidationReport r, ProposalStatus to) throws SQLException { exec(c,"UPDATE proposals SET validation_json=?,validation_status=?,status=?,updated_at=? WHERE proposal_id=?",Json.write(validationMap(r)),r.valid()?"VALID":"INVALID",to.name(),now(),id.value()); }
    private static ValidationReport decodeValidation(String value) {
        Map<String,Object> stored = map(Json.read(value));
        List<ValidationIssue> issues = new ArrayList<>();
        if (stored.get("issues") instanceof List<?> list) for (Object entry : list) {
            Map<String,Object> issue = map(entry);
            issues.add(new ValidationIssue(ValidationIssue.Severity.valueOf(string(issue,"severity",null)),
                    string(issue,"code",null), string(issue,"message",null),
                    string(issue,"instancePath",null), string(issue,"clientChangeId",null)));
        }
        return new ValidationReport(new VerifiedProposalHash(string(stored,"proposalHash",null)),issues);
    }
    private List<ValidationIssue> validateProposal(Connection c, Proposal p) throws SQLException {
        List<ValidationIssue> result = new ArrayList<>();
        java.util.Set<String> plannedItems=p.changes().stream().map(Proposal.Change::operationPlan).filter(CanonicalProposalOperation.AddRevision.class::isInstance).map(CanonicalProposalOperation.AddRevision.class::cast).map(add->add.item().itemId()).collect(java.util.stream.Collectors.toSet());
        for (HeadExpectation h : p.expectedHeads()) if (!itemNamespace(c, h.itemId().value(), p.namespaceId().value()) && !plannedItems.contains(h.itemId().value())) {
            result.add(issue("EXPECTED_HEAD_ITEM_NOT_IN_NAMESPACE", "expected head item is not in proposal namespace", "/expectedHeads", null));
        }
        for (Proposal.Change change : p.changes()) {
            CanonicalProposalOperation plan = change.operationPlan();
            if (plan instanceof CanonicalProposalOperation.AddRevision add && !add.item().itemId().isBlank()) {
                // Item creation is allowed, but an existing item must remain in this namespace.
                if (itemExistsOutsideNamespace(c, add.item().itemId(), p.namespaceId().value())) result.add(issue("ITEM_NAMESPACE_CONFLICT", "revision item belongs to another namespace", "/changes", change.clientChangeId()));
            } else if (plan instanceof CanonicalProposalOperation.MoveHead move) {
                boolean matched=p.expectedHeads().stream().anyMatch(h->h.itemId().value().equals(move.itemId())&&h.effectiveBranch().equals(move.branch()));
                if(!matched) result.add(issue("HEAD_EXPECTATION_REQUIRED", "MOVE_HEAD requires matching expected head", "/changes",change.clientChangeId()));
            }
        }
        return List.copyOf(result);
    }
    private boolean itemExistsOutsideNamespace(Connection c,String item,String namespace)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=? AND namespace_id<>?")){s.setString(1,item);s.setString(2,namespace);try(ResultSet r=s.executeQuery()){return r.next();}}}
    private static void requireRevisionFields(List<ValidationIssue> result, Map<String,Object> payload, Proposal.Change change, String body) {
        requireFields(result, payload, change, body, "itemId", "revisionId", "contentHash");
    }
    private static void requireTargetAndSingleHead(List<ValidationIssue> result, Proposal p, Map<String,Object> payload, Proposal.Change change, String operation) {
        Object target = payload.get("targetRef");
        if (!(target instanceof Map<?,?> map) || !map(map).containsKey("kind") || !map(map).containsKey("id") || !map(map).containsKey("revision") || !map(map).containsKey("contentHash")) {
            result.add(issue("TARGET_REF_REQUIRED", operation + " requires a complete targetRef", "/changes", change.clientChangeId()));
        }
        if (p.expectedHeads().size() != 1) result.add(issue("HEAD_TARGET_AMBIGUOUS", operation + " requires exactly one expected head until the contract carries target item and branch", "/expectedHeads", change.clientChangeId()));
    }
    private static void requireFields(List<ValidationIssue> result, Map<String,Object> payload, Proposal.Change change, String body, String... fields) {
        if (!(payload.get(body) instanceof Map<?,?>)) result.add(issue("CHANGE_BODY_REQUIRED", "change must contain " + body + " object", "/changes", change.clientChangeId()));
        for (String field : fields) if (payload.get(field) == null || String.valueOf(payload.get(field)).isBlank()) {
            result.add(issue("CANONICAL_IDENTITY_REQUIRED", "change lacks required canonical field: " + field, "/changes", change.clientChangeId()));
        }
    }
    private static ValidationIssue issue(String code, String message, String path, String changeId) { return new ValidationIssue(ValidationIssue.Severity.ERROR, code, message, path, changeId); }
    private ProposalDiff diff(Proposal p) { VerifiedProposalHash hash=ProposalContentHash.proposalHash(p); List<ProposalDiff.Change> changes=new ArrayList<>(); for(Proposal.Change x:p.changes()) changes.add(new ProposalDiff.Change(x.clientChangeId(),x.operation(),null,ProposalContentHash.canonicalWireHash(x.payload()),null,Map.of())); return new ProposalDiff(p.proposalId(),hash,changes,p.expectedHeads(),Set.of(p.namespaceId()),Map.of()); }
    private void insertApproval(Connection c, ApprovalRecord a) throws SQLException { exec(c,"INSERT INTO proposal_approval_generations(approval_id,proposal_id,reviewer_subject_sid_hash,reviewer_agent_app_id,reviewer_credential_id,approved_proposal_hash,approved_diff_hash,approved_at) VALUES(?,?,?,?,?,?,?,?)",a.approvalId(),a.proposalId().value(),a.reviewer().subjectSidHash(),a.reviewer().agentAppId().value(),a.reviewer().credentialId().value(),a.approvedProposalHash().value(),a.diffHash().value(),a.approvedAt().toString()); }
    private void insertGrant(Connection c, WriteGrant g) throws SQLException { exec(c,"INSERT INTO write_grant_generations(grant_id,proposal_id,approved_proposal_hash,expected_heads_hash,namespace_id,grantee_subject_sid_hash,grantee_agent_app_id,grantee_credential_id,allowed_operations_json,policy_epoch,max_uses,expires_at,status,issued_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",g.grantId().value(),g.proposalId().value(),g.approvedProposalHash().value(),g.expectedHeadsHash().value(),g.namespaceSelectors().iterator().next().value(),g.grantee().subjectSidHash(),g.grantee().agentAppId().value(),g.grantee().credentialId().value(),Json.write(g.allowedOperations().stream().map(Enum::name).sorted().toList()),g.policyEpoch(),1,g.expiresAt().toString(),g.status().name(),now()); }
    private Optional<WriteGrant> grant(Connection c, Proposal proposal) throws SQLException { String hash=ProposalContentHash.proposalHash(proposal).value(); try(PreparedStatement s=c.prepareStatement("SELECT grant_id,approved_proposal_hash,expected_heads_hash,namespace_id,grantee_subject_sid_hash,grantee_agent_app_id,grantee_credential_id,allowed_operations_json,policy_epoch,max_uses,expires_at,status FROM write_grant_generations WHERE proposal_id=? AND approved_proposal_hash=?")){s.setString(1,proposal.proposalId().value());s.setString(2,hash);try(ResultSet r=s.executeQuery()){if(!r.next())return Optional.empty(); @SuppressWarnings("unchecked") List<Object> raw=(List<Object>)Json.read(r.getString(8)); Set<ProposalOperation> ops=raw.stream().map(Object::toString).map(ProposalOperation::valueOf).collect(java.util.stream.Collectors.toUnmodifiableSet()); return Optional.of(new WriteGrant(new WriteGrantId(r.getString(1)),proposal.proposalId(),new VerifiedProposalHash(r.getString(2)),proposal.baseSnapshotId(),new VerifiedProposalHash(r.getString(3)),new Principal(r.getString(5),new AgentAppId(r.getString(6)),new CredentialId(r.getString(7))),ops,Set.of(new NamespaceId(r.getString(4))),r.getLong(9),r.getInt(10),Instant.parse(r.getString(11)),WriteGrant.GrantStatus.valueOf(r.getString(12))));}} }
    private boolean headsMatch(Connection c,List<HeadExpectation> heads)throws SQLException{for(HeadExpectation h:heads){String actual=currentEtag(c,h.itemId().value(),h.effectiveBranch());if(h.expectedAbsent() ? actual != null : !Objects.equals(actual,h.headEtag()))return false;}return true;}
    private List<Head> headsBefore(Connection c,List<HeadExpectation> hs)throws SQLException{return heads(c,hs);}
    private List<Head> headsAfter(Connection c,List<HeadExpectation> hs)throws SQLException{return heads(c,hs);}
    private List<Head> heads(Connection c,List<HeadExpectation> hs)throws SQLException{List<Head> out=new ArrayList<>();for(HeadExpectation h:hs){try(PreparedStatement s=c.prepareStatement("SELECT revision_kind,revision_id,revision,content_hash,head_etag,commit_seq FROM heads WHERE item_id=? AND branch=? AND valid_to_commit_seq IS NULL")){s.setString(1,h.itemId().value());s.setString(2,h.effectiveBranch());try(ResultSet r=s.executeQuery()){if(r.next())out.add(new Head(h.itemId(),h.effectiveBranch(),new RevisionRef(RevisionKind.valueOf(r.getString(1)),r.getString(2),r.getLong(3),r.getString(4)),r.getString(5),r.getLong(6)));}}}return List.copyOf(out);}
    /** Applies only Core-parsed S4 plans. ADD writes immutable revisions only; only MOVE_HEAD changes Heads. */
    private List<RevisionRef> writeCanonicalChanges(Connection c, Proposal p, long seq, Principal actor) throws SQLException {
        List<RevisionRef> written = new ArrayList<>();
        for (Proposal.Change change : p.changes()) {
            CanonicalProposalOperation plan = change.operationPlan();
            if (plan instanceof CanonicalProposalOperation.AddSource source) {
                writeSource(c, source, seq, actor); written.add(source.sourceRef());
            } else if (plan instanceof CanonicalProposalOperation.AddRevision add) {
                writeRevision(c, p, add, seq, actor); written.add(add.revisionRef());
            } else if (plan instanceof CanonicalProposalOperation.MoveHead move) {
                moveHead(c, p, move, seq);
            } else if (plan instanceof CanonicalProposalOperation.Tombstone tombstone) {
                tombstone(c, tombstone, actor);
            } else throw new IllegalArgumentException("unknown canonical proposal operation");
        }
        return List.copyOf(written);
    }

    private void writeSource(Connection c, CanonicalProposalOperation.AddSource source, long seq, Principal actor) throws SQLException {
        RevisionRef ref = source.sourceRef();
        Map<String,Object> sourceContent=new LinkedHashMap<>(); sourceContent.put("uri",source.uri()); sourceContent.put("fetchedAt",source.fetchedAt()); sourceContent.put("availability",source.availability()); if(source.artifactHash()!=null)sourceContent.put("artifactHash",source.artifactHash());
        requireExactHash(ref, ProposalContentHash.canonicalWireHash(sourceContent));
        if ("AVAILABLE".equals(source.availability()) && !artifactExists(c, source.artifactHash())) throw new IllegalArgumentException("available source artifact is not reliably persisted");
        exec(c,"INSERT INTO source_artifacts(source_id,revision,content_hash,uri,fetched_at,availability,valid_from_commit_seq,created_by_principal) VALUES(?,?,?,?,?,?,?,?)",ref.id(),ref.revision(),ref.contentHash(),source.uri(),source.fetchedAt(),source.availability(),seq,actor.agentAppId().value());
        if (source.artifactHash()!=null) exec(c,"INSERT INTO source_artifact_blobs(source_id,source_revision,content_hash) VALUES(?,?,?)",ref.id(),ref.revision(),source.artifactHash());
    }

    private void writeRevision(Connection c, Proposal p, CanonicalProposalOperation.AddRevision add, long seq, Principal actor) throws SQLException {
        RevisionRef ref = add.revisionRef();
        requireExactHash(ref, ProposalContentHash.canonicalWireHash(add.content()));
        ensureItem(c, add.item(), p.namespaceId().value());
        if (revisionExists(c, ref)) throw new RevisionConflictException();
        if (!isNextRevision(c, ref)) throw new RevisionConflictException();
        exec(c,"INSERT INTO revision_records(kind,revision_id,revision,item_id,namespace_id,content_hash,valid_from_commit_seq,created_at,created_by_principal,lifecycle,review_status,support_status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",ref.kind().name(),ref.id(),ref.revision(),add.item().itemId(),p.namespaceId().value(),ref.contentHash(),seq,now(),actor.agentAppId().value(),"ACTIVE","APPROVED","INSUFFICIENT");
        exec(c,"INSERT INTO "+table(ref.kind())+"(kind,"+idColumn(ref.kind())+",revision,payload_json) VALUES(?,?,?,?)",ref.kind().name(),ref.id(),ref.revision(),Json.write(add.content()));
        for (RevisionRef source : add.derivedFrom()) { requireSource(c, source); exec(c,"INSERT INTO revision_sources(revision_kind,revision_id,revision,source_id,source_revision) VALUES(?,?,?,?,?)",ref.kind().name(),ref.id(),ref.revision(),source.id(),source.revision()); }
        exec(c,"INSERT INTO outbox_events(event_id,event_type,aggregate_kind,aggregate_id,aggregate_revision,payload_json,state,attempts,created_at) VALUES(?,?,?,?,?,?,'PENDING',0,?)","reindex:"+ref.kind()+":"+ref.id()+":"+ref.revision(),"REINDEX_REVISION",ref.kind().name(),ref.id(),ref.revision(),"{}",now());
    }

    private void moveHead(Connection c, Proposal p, CanonicalProposalOperation.MoveHead move, long seq) throws SQLException {
        HeadExpectation expectation = p.expectedHeads().stream().filter(h -> h.itemId().value().equals(move.itemId()) && h.effectiveBranch().equals(move.branch())).findFirst().orElseThrow(() -> new IllegalArgumentException("MOVE_HEAD lacks matching expected head"));
        requireContentRevisionForItem(c, move.targetRef(), move.itemId(), p.namespaceId().value());
        String actual = currentEtag(c, move.itemId(), move.branch());
        if (expectation.expectedAbsent() ? actual != null : !Objects.equals(actual, expectation.headEtag())) throw new HeadConflictException();
        if (actual != null) exec(c,"UPDATE heads SET valid_to_commit_seq=? WHERE item_id=? AND branch=? AND valid_to_commit_seq IS NULL",seq,move.itemId(),move.branch());
        String etag="head-"+move.targetRef().contentHash().substring("sha256:".length());
        exec(c,"INSERT INTO heads(item_id,branch,revision_kind,revision_id,revision,content_hash,head_etag,commit_seq,valid_from_commit_seq) VALUES(?,?,?,?,?,?,?,?,?)",move.itemId(),move.branch(),move.targetRef().kind().name(),move.targetRef().id(),move.targetRef().revision(),move.targetRef().contentHash(),etag,seq,seq);
        PageLinkRepository.projectHead(c, move.itemId(), move.branch());
        store.pageAttachments().projectHead(c, move.itemId(), move.branch());
    }

    private void tombstone(Connection c, CanonicalProposalOperation.Tombstone tombstone, Principal actor) throws SQLException {
        RevisionRef ref=tombstone.targetRef();
        if (ref.kind()==RevisionKind.SOURCE) { requireSource(c,ref); exec(c,"INSERT INTO source_revocations(source_id,revision,reason,revoked_at,revoked_by_principal) VALUES(?,?,?,?,?)",ref.id(),ref.revision(),tombstone.reason(),now(),actor.agentAppId().value()); }
        else { requireRevision(c,ref); exec(c,"INSERT INTO revision_revocations(revision_kind,revision_id,revision,reason,revoked_at,revoked_by_principal) VALUES(?,?,?,?,?,?)",ref.kind().name(),ref.id(),ref.revision(),tombstone.reason(),now(),actor.agentAppId().value()); }
    }
    private static void requireExactHash(RevisionRef ref, VerifiedProposalHash actual) { if (!ref.contentHash().equals(actual.value())) throw new RevisionConflictException(); }
    private boolean artifactExists(Connection c,String hash)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM artifact_records WHERE content_hash=?")){s.setString(1,hash);try(ResultSet r=s.executeQuery()){return r.next();}}}
    private void ensureItem(Connection c,CanonicalProposalOperation.ItemDescriptor item,String namespace)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT namespace_id,kind,canonical_key,locale FROM knowledge_items WHERE item_id=?")){s.setString(1,item.itemId());try(ResultSet r=s.executeQuery()){if(r.next()){if(!namespace.equals(r.getString(1))||!item.kind().equals(r.getString(2))||!item.canonicalKey().equals(r.getString(3))||!item.locale().equals(r.getString(4)))throw new RevisionConflictException();return;}}}exec(c,"INSERT INTO knowledge_items(item_id,namespace_id,kind,canonical_key,locale,created_at) VALUES(?,?,?,?,?,?)",item.itemId(),namespace,item.kind(),item.canonicalKey(),item.locale(),now());}
    private boolean revisionExists(Connection c,RevisionRef ref)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM revision_records WHERE kind=? AND revision_id=? AND revision=?")){s.setString(1,ref.kind().name());s.setString(2,ref.id());s.setLong(3,ref.revision());try(ResultSet r=s.executeQuery()){return r.next();}}}
    private boolean isNextRevision(Connection c,RevisionRef ref)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT COALESCE(MAX(revision),0)+1 FROM revision_records WHERE kind=? AND revision_id=?")){s.setString(1,ref.kind().name());s.setString(2,ref.id());try(ResultSet r=s.executeQuery()){r.next();return r.getLong(1)==ref.revision();}}}
    private void requireSource(Connection c,RevisionRef ref)throws SQLException{if(ref.kind()!=RevisionKind.SOURCE)throw new IllegalArgumentException("source reference required");try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM source_artifacts WHERE source_id=? AND revision=? AND content_hash=?")){s.setString(1,ref.id());s.setLong(2,ref.revision());s.setString(3,ref.contentHash());try(ResultSet r=s.executeQuery()){if(!r.next())throw new RevisionConflictException();}}}
    private void requireRevision(Connection c,RevisionRef ref)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM revision_records WHERE kind=? AND revision_id=? AND revision=? AND content_hash=?")){s.setString(1,ref.kind().name());s.setString(2,ref.id());s.setLong(3,ref.revision());s.setString(4,ref.contentHash());try(ResultSet r=s.executeQuery()){if(!r.next())throw new RevisionConflictException();}}}
    private void requireContentRevisionForItem(Connection c,RevisionRef ref,String item,String namespace)throws SQLException{if(ref.kind()==RevisionKind.SOURCE||ref.kind()==RevisionKind.ITEM)throw new RevisionConflictException();try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM revision_records WHERE kind=? AND revision_id=? AND revision=? AND content_hash=? AND item_id=? AND namespace_id=?")){s.setString(1,ref.kind().name());s.setString(2,ref.id());s.setLong(3,ref.revision());s.setString(4,ref.contentHash());s.setString(5,item);s.setString(6,namespace);try(ResultSet r=s.executeQuery()){if(!r.next())throw new RevisionConflictException();}}}
    private RevisionRef revisionFrom(Map<String,Object> m,Proposal.Change x,int n){Object ref=m.get("targetRef");if(ref instanceof Map<?,?> raw){Map<String,Object> v=map(raw);return new RevisionRef(RevisionKind.valueOf(String.valueOf(v.get("kind")).toUpperCase()),String.valueOf(v.get("id")),number(v.get("revision")),String.valueOf(v.get("contentHash")));} RevisionKind kind=switch(x.operation()){case ADD_CLAIM_REVISION->RevisionKind.CLAIM;case ADD_PAGE_REVISION->RevisionKind.PAGE;case ADD_RELATION_REVISION->RevisionKind.RELATION;case ADD_REPRESENTATION_REVISION->RevisionKind.REPRESENTATION;default->throw new IllegalArgumentException("S4 commit requires a concrete content revision");};String id=string(m,"revisionId",string(m,"id",pfx(kind)+"-"+x.clientChangeId()));String hash=string(m,"contentHash",ProposalContentHash.canonicalWireHash(m).value());return new RevisionRef(kind,id,1,hash);}
    private String itemFrom(Map<String,Object> m,Proposal p,Proposal.Change x){String item=string(m,"itemId",null);if(item==null){Object nested=m.get(switch(x.operation()){case ADD_CLAIM_REVISION->"claim";case ADD_PAGE_REVISION->"page";case ADD_RELATION_REVISION->"relation";case ADD_REPRESENTATION_REVISION->"representation";default->"targetRef";});if(nested instanceof Map<?,?> raw)item=string(map(raw),"itemId",null);}if(item==null&&!p.expectedHeads().isEmpty())item=p.expectedHeads().get(0).itemId().value();if(item==null)throw new IllegalArgumentException("commit change requires itemId");return item;}
    private String branchFor(Proposal p,String item){return p.expectedHeads().stream().filter(h->h.itemId().value().equals(item)).findFirst().map(HeadExpectation::effectiveBranch).orElse(HeadExpectation.DEFAULT_BRANCH);}
    private int nextRevision(Connection c,RevisionKind k,String id)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT COALESCE(MAX(revision),0)+1 FROM revision_records WHERE kind=? AND revision_id=?")){s.setString(1,k.name());s.setString(2,id);try(ResultSet r=s.executeQuery()){r.next();return r.getInt(1);}}}
    private void insertCommitReceipt(Connection c, CommitReceipt receipt, ProposalId proposal, Instant committedAt) throws SQLException {
        exec(c,"INSERT INTO proposal_commit_receipts_v2(receipt_id,proposal_id,grant_id,proposal_hash,commit_seq,audit_id,receipt_json,created_at) VALUES(?,?,?,?,?,?,?,?)",
                receipt.receiptId(),proposal.value(),receipt.grantId().value(),receipt.proposalHash().value(),receipt.commitSeq(),receipt.auditId().value(),
                Json.write(Map.of("receiptId",receipt.receiptId(),"commitSeq",receipt.commitSeq(),"committedAt",committedAt.toString())),committedAt.toString());
        int ordinal = 0;
        for (RevisionRef revision : receipt.writtenRevisions()) {
            if (revision.kind() == RevisionKind.SOURCE) {
                exec(c,"INSERT INTO proposal_commit_sources_v2(receipt_id,ordinal,source_id,revision,content_hash) VALUES(?,?,?,?,?)",
                        receipt.receiptId(),ordinal++,revision.id(),revision.revision(),revision.contentHash());
            } else {
                exec(c,"INSERT INTO proposal_commit_revisions_v2(receipt_id,ordinal,revision_kind,revision_id,revision,content_hash) VALUES(?,?,?,?,?,?)",
                        receipt.receiptId(),ordinal++,revision.kind().name(),revision.id(),revision.revision(),revision.contentHash());
            }
        }
        ordinal = 0;
        for (Head after : receipt.headsAfter()) {
            // An absent before-Head must not shift a different item's before value.
            Head before = receipt.headsBefore().stream()
                    .filter(head -> head.itemId().equals(after.itemId()) && head.branch().equals(after.branch())).findFirst().orElse(null);
            exec(c,"INSERT INTO proposal_commit_heads_v2(receipt_id,ordinal,item_id,branch,before_revision_kind,before_revision_id,before_revision,before_content_hash,before_head_etag,after_revision_kind,after_revision_id,after_revision,after_content_hash,after_head_etag,before_commit_seq,after_commit_seq) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    receipt.receiptId(),ordinal++,after.itemId().value(),after.branch(),
                    before==null?null:before.revision().kind().name(),before==null?null:before.revision().id(),before==null?null:before.revision().revision(),
                    before==null?null:before.revision().contentHash(),before==null?null:before.headEtag(),
                    after.revision().kind().name(),after.revision().id(),after.revision().revision(),after.revision().contentHash(),after.headEtag(),
                    before==null?null:before.commitSeq(),after.commitSeq());
        }
    }
    private List<RevisionRef> commitRevisions(Connection c, String receipt) throws SQLException {
        List<RevisionRef> revisions = new ArrayList<>();
        try (PreparedStatement statement = c.prepareStatement("SELECT revision_kind,revision_id,revision,content_hash,ordinal FROM proposal_commit_revisions_v2 WHERE receipt_id=? UNION ALL SELECT 'SOURCE',source_id,revision,content_hash,ordinal FROM proposal_commit_sources_v2 WHERE receipt_id=? ORDER BY ordinal")) {
            statement.setString(1,receipt); statement.setString(2,receipt);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) revisions.add(new RevisionRef(RevisionKind.valueOf(rows.getString(1)),rows.getString(2),rows.getLong(3),rows.getString(4)));
            }
        }
        return List.copyOf(revisions);
    }
    private List<Head> commitHeads(Connection c,String receipt,boolean before,long commitSeq)throws SQLException {
        String prefix=before?"before_":"after_";
        List<Head> heads=new ArrayList<>();
        try(PreparedStatement statement=c.prepareStatement("SELECT item_id,branch,"+prefix+"revision_kind,"+prefix+"revision_id,"+prefix+"revision,"+prefix+"content_hash,"+prefix+"head_etag,"+prefix+"commit_seq FROM proposal_commit_heads_v2 WHERE receipt_id=? ORDER BY ordinal")) {
            statement.setString(1,receipt);
            try(ResultSet rows=statement.executeQuery()) {
                while(rows.next()) {
                    if(rows.getString(3)==null)continue;
                    long headCommitSeq=rows.getObject(8)!=null?rows.getLong(8):commitSeq;
                    heads.add(new Head(new ItemId(rows.getString(1)),rows.getString(2),new RevisionRef(RevisionKind.valueOf(rows.getString(3)),rows.getString(4),rows.getLong(5),rows.getString(6)),rows.getString(7),headCommitSeq));
                }
            }
        }
        return List.copyOf(heads);
    }
    /** Same version domain as ReadRepository and the authenticated token, even with many policy rows. */
    private void requireCurrentAuthorization(Connection c, NamespaceId ns, MutationContext context, String scope) throws SQLException {
        if (!scope.equals(context.requiredScope())) throw new AuthorizationChangedException();
        if (context.policyEpoch() < 0) throw new IllegalArgumentException("invalid policy epoch");
        String sql = "SELECT 1 FROM credentials c JOIN policies p ON p.agent_app_id=c.agent_app_id "
                + "JOIN namespaces n ON n.namespace_id=p.namespace_id JOIN vaults v ON v.vault_id=n.vault_id "
                + "WHERE c.credential_id=? AND c.agent_app_id=? AND c.status='ACTIVE' AND p.namespace_id=? "
                + "AND p.status='ACTIVE' AND v.policy_revision=? "
                + "AND EXISTS(SELECT 1 FROM policy_scopes ps WHERE ps.policy_id=p.policy_id AND ps.scope=?)";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, context.principal().credentialId().value());
            statement.setString(2, context.principal().agentAppId().value());
            statement.setString(3, ns.value()); statement.setLong(4, context.policyEpoch()); statement.setString(5, scope);
            try (ResultSet rows = statement.executeQuery()) { if (!rows.next()) throw new AuthorizationChangedException(); }
        }
    }
    private long currentPolicyEpoch(Connection c, Principal principal, NamespaceId namespace, String scope) throws SQLException {
        String sql = "SELECT v.policy_revision FROM credentials c JOIN policies p ON p.agent_app_id=c.agent_app_id "
                + "JOIN namespaces n ON n.namespace_id=p.namespace_id JOIN vaults v ON v.vault_id=n.vault_id "
                + "WHERE c.credential_id=? AND c.agent_app_id=? AND c.status='ACTIVE' AND p.namespace_id=? "
                + "AND p.status='ACTIVE' AND EXISTS(SELECT 1 FROM policy_scopes ps WHERE ps.policy_id=p.policy_id AND ps.scope=?)";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, principal.credentialId().value()); statement.setString(2, principal.agentAppId().value());
            statement.setString(3, namespace.value()); statement.setString(4, scope);
            try (ResultSet rows = statement.executeQuery()) { if (!rows.next()) throw new AuthorizationChangedException(); return rows.getLong(1); }
        }
    }
    private void requireExactApproval(Connection c, Proposal p, VerifiedProposalHash proposalHash, VerifiedProposalHash diffHash) throws SQLException { try (PreparedStatement s=c.prepareStatement("SELECT 1 FROM proposal_approval_generations WHERE proposal_id=? AND approved_proposal_hash=? AND approved_diff_hash=?")) { s.setString(1,p.proposalId().value());s.setString(2,proposalHash.value());s.setString(3,diffHash.value());try(ResultSet r=s.executeQuery()){if(!r.next())throw new GrantMismatchException();}} }
    private void requireSnapshot(Connection c,SnapshotId id,NamespaceId ns)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM snapshots s JOIN namespaces n ON n.vault_id=s.vault_id WHERE s.snapshot_id=? AND n.namespace_id=?")){s.setString(1,id.value());s.setString(2,ns.value());try(ResultSet r=s.executeQuery()){if(!r.next())throw new IllegalArgumentException("base snapshot is absent or belongs to another vault");}}}
    private void requireProposalOwner(Connection c, ProposalId id, Principal caller) throws SQLException { if (!creator(c, id).sameIdentity(caller)) throw new AuthorizationChangedException(); }
    private boolean samePrincipal(Connection c, ProposalId id, Principal caller) throws SQLException { return creator(c, id).sameIdentity(caller); }
    private Principal creator(Connection c, ProposalId id) throws SQLException { try (PreparedStatement s=c.prepareStatement("SELECT creator_subject_sid_hash,creator_agent_app_id,creator_credential_id FROM proposals WHERE proposal_id=?")) { s.setString(1,id.value()); try (ResultSet r=s.executeQuery()) { if (!r.next()) throw new IllegalArgumentException("proposal not found"); return new Principal(r.getString(1),new AgentAppId(r.getString(2)),new CredentialId(r.getString(3))); } } }
    private Proposal requireHash(Proposal p,VerifiedProposalHash hash){if(!ProposalContentHash.proposalHash(p).equals(hash))throw new IllegalArgumentException("stale proposal hash");return p;}
    private String vaultForNamespace(Connection c,NamespaceId ns)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT vault_id FROM namespaces WHERE namespace_id=?")){s.setString(1,ns.value());try(ResultSet r=s.executeQuery()){if(!r.next())throw new IllegalArgumentException("namespace not found");return r.getString(1);}}}
    private boolean itemNamespace(Connection c,String item,String ns)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT 1 FROM knowledge_items WHERE item_id=? AND namespace_id=?")){s.setString(1,item);s.setString(2,ns);try(ResultSet r=s.executeQuery()){return r.next();}}}
    private void requireItemNamespace(Connection c,String item,String ns)throws SQLException{if(!itemNamespace(c,item,ns))throw new IllegalArgumentException("item does not belong to proposal namespace");}
    private String currentEtag(Connection c,String item,String branch)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT head_etag FROM heads WHERE item_id=? AND branch=? AND valid_to_commit_seq IS NULL")){s.setString(1,item);s.setString(2,branch);try(ResultSet r=s.executeQuery()){return r.next()?r.getString(1):null;}}}
    private static String table(RevisionKind k){return switch(k){case CLAIM->"claim_revisions";case PAGE->"page_revisions";case RELATION->"relation_revisions";case REPRESENTATION->"representation_revisions";default->throw new IllegalArgumentException("unsupported revision kind");};}
    private static String idColumn(RevisionKind k){return switch(k){case CLAIM->"claim_id";case PAGE->"page_id";case RELATION->"relation_id";case REPRESENTATION->"representation_id";default->throw new IllegalArgumentException("unsupported revision kind");};}
    private static String pfx(RevisionKind k){return switch(k){case CLAIM->"clm";case PAGE->"pg";case RELATION->"rel";case REPRESENTATION->"rep";default->"rev";};}
    private static Map<String,Object> validationMap(ValidationReport report) {
        return Map.of("proposalHash",report.proposalHash().value(),"valid",report.valid(),"issues",report.issues().stream().map(issue -> {
            Map<String,Object> value=new LinkedHashMap<>();
            value.put("severity",issue.severity().name()); value.put("code",issue.code()); value.put("message",issue.message());
            if(issue.instancePath()!=null)value.put("instancePath",issue.instancePath());
            if(issue.clientChangeId()!=null)value.put("clientChangeId",issue.clientChangeId());
            return value;
        }).toList());
    }
    /** Decodes the immutable first semantic response from a completed idempotency receipt. */
    public Proposal replayProposal(ReplayRequiredException replay) { return decodeReceiptProposal(replayMap(replay,"PROPOSAL")); }
    public ValidationReport replayValidation(ReplayRequiredException replay) { return decodeValidation(Json.write(replayMap(replay,"VALIDATION").get("validation"))); }
    public ApprovalOutcome replayApproval(ReplayRequiredException replay) { Map<String,Object> m=replayMap(replay,"APPROVAL"); Proposal p=decodeReceiptProposal(m); ApprovalRecord a=decodeApproval(map(m.get("approval")),p.proposalId()); return new ApprovalOutcome(p,a,decodeGrant(map(m.get("grant")),p)); }
    public RebaseOutcome replayRebase(ReplayRequiredException replay) { Map<String,Object> m=replayMap(replay,"REBASE"); return new RebaseOutcome(decodeReceiptProposal(m),new VerifiedProposalHash(string(m,"previousProposalHash",null))); }
    public WriteGrant replayGrant(ReplayRequiredException replay) { Map<String,Object> m=replayMap(replay,"GRANT"); Proposal p=decodeReceiptProposal(m); return decodeGrant(map(m.get("grant")),p); }
    public CommitOutcome replayCommit(ReplayRequiredException replay) { Map<String,Object> m=replayMap(replay,"COMMIT"); String conflict=string(m,"conflictCode",null); if(conflict!=null)return CommitOutcome.conflicted(decodeReceiptProposal(m),conflict); String receiptId=string(m,"receiptId",null); try(Connection c=store.serviceConnection()){return CommitOutcome.committed(receiptById(c,receiptId));}catch(SQLException e){throw new StoreNotReadyException("commit replay unavailable",e);} }
    private static Proposal decodeReceiptProposal(Map<String,Object> receipt) {
        Proposal proposal=decodeProposal(Json.write(receipt.get("proposal")));
        // Lifecycle is not a wire Proposal field and must not contaminate its hash.
        // V9 receipts omitted it; preserve their old DRAFT fallback without
        // pretending today's mutable state was the original semantic response.
        ProposalStatus status=ProposalStatus.valueOf(string(receipt,"proposalStatus",ProposalStatus.DRAFT.name()));
        return new Proposal(proposal.proposalId(),proposal.baseSnapshotId(),proposal.namespaceId(),proposal.purpose(),
                proposal.expectedHeads(),proposal.changes(),status,proposal.ordinaryFields());
    }
    private static Map<String,Object> replayMap(ReplayRequiredException replay,String expected){Map<String,Object> m=map(Json.read(replay.receipt().responseJson()));if(!expected.equals(m.get("kind")))throw new StoreNotReadyException("operation receipt has incompatible semantic response");return m;}
    private String semanticReceiptJson(Object value){
        if(value instanceof Proposal p)return Json.write(Map.of("kind","PROPOSAL","proposal",Json.read(encodeProposal(p)),"proposalStatus",p.status().name()));
        if(value instanceof ValidationReport v)return Json.write(Map.of("kind","VALIDATION","validation",validationMap(v)));
        if(value instanceof ApprovalOutcome a)return Json.write(Map.of("kind","APPROVAL","proposal",Json.read(encodeProposal(a.proposal())),"proposalStatus",a.proposal().status().name(),"approval",approvalMap(a.approval()),"grant",grantMap(a.grant())));
        if(value instanceof RebaseOutcome r)return Json.write(Map.of("kind","REBASE","proposal",Json.read(encodeProposal(r.proposal())),"proposalStatus",r.proposal().status().name(),"previousProposalHash",r.previousProposalHash().value()));
        if(value instanceof WriteGrant g){try(Connection c=store.serviceConnection()){Proposal p=get(c,g.proposalId());return Json.write(Map.of("kind","GRANT","proposal",Json.read(encodeProposal(p)),"proposalStatus",p.status().name(),"grant",grantMap(g)));}catch(SQLException e){throw new StoreNotReadyException("grant response encoding unavailable",e);}}
        if(value instanceof CommitOutcome o){Map<String,Object> m=new LinkedHashMap<>();m.put("kind","COMMIT");if(o.receipt()!=null)m.put("receiptId",o.receipt().receiptId());else {m.put("conflictCode",o.conflictCode());m.put("proposal",Json.read(encodeProposal(o.conflictedProposal())));m.put("proposalStatus",o.conflictedProposal().status().name());}return Json.write(m);}
        throw new IllegalArgumentException("unsupported S4 operation receipt type");
    }
    private static Map<String,Object> approvalMap(ApprovalRecord a){return Map.of("approvalId",a.approvalId(),"sid",a.reviewer().subjectSidHash(),"app",a.reviewer().agentAppId().value(),"credential",a.reviewer().credentialId().value(),"proposalHash",a.approvedProposalHash().value(),"diffHash",a.diffHash().value(),"approvedAt",a.approvedAt().toString());}
    private static ApprovalRecord decodeApproval(Map<String,Object> m,ProposalId id){return new ApprovalRecord(string(m,"approvalId",null),id,new Principal(string(m,"sid",null),new AgentAppId(string(m,"app",null)),new CredentialId(string(m,"credential",null))),new VerifiedProposalHash(string(m,"proposalHash",null)),new VerifiedProposalHash(string(m,"diffHash",null)),Instant.parse(string(m,"approvedAt",null)));}
    private static Map<String,Object> grantMap(WriteGrant g){Map<String,Object> m=new LinkedHashMap<>();m.put("grantId",g.grantId().value());m.put("proposalHash",g.approvedProposalHash().value());m.put("headsHash",g.expectedHeadsHash().value());m.put("sid",g.grantee().subjectSidHash());m.put("app",g.grantee().agentAppId().value());m.put("credential",g.grantee().credentialId().value());m.put("ops",g.allowedOperations().stream().map(Enum::name).sorted().toList());m.put("namespace",g.namespaceSelectors().iterator().next().value());m.put("policyEpoch",g.policyEpoch());m.put("expiresAt",g.expiresAt().toString());m.put("status",g.status().name());return Map.copyOf(m);}
    @SuppressWarnings("unchecked") private static WriteGrant decodeGrant(Map<String,Object> m,Proposal p){List<Object> raw=(List<Object>)m.get("ops");Set<ProposalOperation> ops=raw.stream().map(Object::toString).map(ProposalOperation::valueOf).collect(java.util.stream.Collectors.toUnmodifiableSet());return new WriteGrant(new WriteGrantId(string(m,"grantId",null)),p.proposalId(),new VerifiedProposalHash(string(m,"proposalHash",null)),p.baseSnapshotId(),new VerifiedProposalHash(string(m,"headsHash",null)),new Principal(string(m,"sid",null),new AgentAppId(string(m,"app",null)),new CredentialId(string(m,"credential",null))),ops,Set.of(new NamespaceId(string(m,"namespace",null))),number(m.get("policyEpoch")),1,Instant.parse(string(m,"expiresAt",null)),WriteGrant.GrantStatus.valueOf(string(m,"status",null)));}
    private CommitReceipt receiptById(Connection c,String receiptId)throws SQLException{try(PreparedStatement s=c.prepareStatement("SELECT receipt_id,grant_id,proposal_hash,commit_seq,audit_id,created_at FROM proposal_commit_receipts_v2 WHERE receipt_id=?")){s.setString(1,receiptId);try(ResultSet r=s.executeQuery()){if(!r.next())throw new StoreNotReadyException("commit receipt missing");long seq=r.getLong(4);return new CommitReceipt(r.getString(1),commitRevisions(c,r.getString(1)),commitHeads(c,r.getString(1),true,seq),commitHeads(c,r.getString(1),false,seq),seq,new VerifiedProposalHash(r.getString(3)),new WriteGrantId(r.getString(2)),new AuditId(r.getString(5)),Instant.parse(r.getString(6)));}}}
    private static String encodeProposal(Proposal p){Map<String,Object> m=new LinkedHashMap<>(p.ordinaryFields());m.put("proposalId",p.proposalId().value());m.put("baseSnapshotId",p.baseSnapshotId().value());m.put("namespaceId",p.namespaceId().value());m.put("purpose",p.purpose().name());List<Map<String,Object>> heads=new ArrayList<>();for(HeadExpectation h:p.expectedHeads()){Map<String,Object> value=new LinkedHashMap<>();value.put("itemId",h.itemId().value());if(h.branch()!=null)value.put("branch",h.branch());if(h.expectedAbsent())value.put("expectedAbsent",true);else value.put("headEtag",h.headEtag());heads.add(value);}m.put("expectedHeads",heads);m.put("changes",p.changes().stream().map(x->Map.of("op",x.operation().name(),"clientChangeId",x.clientChangeId(),"payload",x.payload())).toList());return Json.write(m);}
    @SuppressWarnings("unchecked") private static Proposal decodeProposal(String raw){Map<String,Object> m=map(Json.read(raw));Map<String,Object> ordinary=new LinkedHashMap<>(m);String id=String.valueOf(ordinary.remove("proposalId"));String snap=String.valueOf(ordinary.remove("baseSnapshotId"));String ns=String.valueOf(ordinary.remove("namespaceId"));String purpose=String.valueOf(ordinary.remove("purpose"));List<Object> hs=(List<Object>)ordinary.remove("expectedHeads");List<HeadExpectation> heads=new ArrayList<>();for(Object o:hs){Map<String,Object> h=map(o);boolean absent=Boolean.TRUE.equals(h.get("expectedAbsent"));String branch=h.get("branch")==null?null:String.valueOf(h.get("branch"));ItemId item=new ItemId(String.valueOf(h.get("itemId")));heads.add(absent?(branch==null?HeadExpectation.expectedAbsent(item):HeadExpectation.expectedAbsent(item,branch)):(branch==null?new HeadExpectation(item,String.valueOf(h.get("headEtag"))):new HeadExpectation(item,branch,String.valueOf(h.get("headEtag")))));}List<Object> cs=(List<Object>)ordinary.remove("changes");List<Proposal.Change> changes=new ArrayList<>();for(Object o:cs){Map<String,Object>x=map(o);changes.add(new Proposal.Change(ProposalOperation.valueOf(String.valueOf(x.get("op"))),String.valueOf(x.get("clientChangeId")),map(x.get("payload"))));}return new Proposal(new ProposalId(id),new SnapshotId(snap),new NamespaceId(ns),wiki.core.proposal.ProposalPurpose.valueOf(purpose),heads,changes,ProposalStatus.DRAFT,ordinary);}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object x){if(!(x instanceof Map<?,?> raw))throw new IllegalArgumentException("JSON value must be object");Map<String,Object> out=new LinkedHashMap<>();raw.forEach((k,v)->out.put(String.valueOf(k),v));return out;}
    private static long number(Object x){if(!(x instanceof Number n))throw new IllegalArgumentException("revision must be numeric");return n.longValue();}
    private static String string(Map<String,Object> m,String key,String fallback){Object x=m.get(key);return x==null?fallback:String.valueOf(x);}
    private static void exec(Connection c,String sql,Object...vs)throws SQLException{try(PreparedStatement s=c.prepareStatement(sql)){for(int i=0;i<vs.length;i++)s.setObject(i+1,vs[i]);s.executeUpdate();}}
    private String now(){return SqliteWikiStore.now(clock);} private static String opaque(String prefix){return prefix+"_"+UUID.randomUUID().toString().replace("-","");}
    private static void crashAt(String stage){if(stage.equals(System.getProperty("shared-wiki.test.crash.proposal.stage")))Runtime.getRuntime().halt(81);}
    @FunctionalInterface private interface SqlAction<T>{T run(Connection c)throws SQLException;}
    public record ApprovalOutcome(Proposal proposal, ApprovalRecord approval, WriteGrant grant) { }
    public record RebaseOutcome(Proposal proposal, VerifiedProposalHash previousProposalHash) { }
    public record CommitOutcome(CommitReceipt receipt, Proposal conflictedProposal, String conflictCode) { static CommitOutcome committed(CommitReceipt r){return new CommitOutcome(r,null,null);} static CommitOutcome headConflict(Proposal p){return conflicted(p,"HEAD_CONFLICT");} static CommitOutcome conflicted(Proposal p,String code){return new CommitOutcome(null,p,code);} public boolean conflicted(){return conflictedProposal!=null;} public boolean headConflict(){return "HEAD_CONFLICT".equals(conflictCode);} }
    public static final class ReplayRequiredException extends RuntimeException { private final OperationRepository.OperationRecord receipt; ReplayRequiredException(OperationRepository.OperationRecord r){super("completed operation must be replayed by service");receipt=r;} public OperationRepository.OperationRecord receipt(){return receipt;} }
    public static final class GrantNotActiveException extends RuntimeException { public GrantNotActiveException(){super("WRITE_GRANT_NOT_ACTIVE");} }
    public static final class GrantMismatchException extends RuntimeException { public GrantMismatchException(){super("WRITE_GRANT_MISMATCH");} }
    /** Identity, content hash, or planned revision sequence no longer matches the approved plan. */
    public static final class RevisionConflictException extends RuntimeException { public RevisionConflictException(){super("REVISION_CONFLICT");} }
    /** An exact MOVE_HEAD CAS failed after the plan was approved. */
    public static final class HeadConflictException extends RuntimeException { public HeadConflictException(){super("HEAD_CONFLICT");} }
    public static final class AuthorizationChangedException extends RuntimeException { public AuthorizationChangedException(){super("current authorization no longer permits operation");} }

    /** Small JSON codec for persisted opaque Proposal payloads; no additional dependency. */
    static final class Json {
        private Json() { }
        static String write(Object value) {
            if(value==null)return "null";
            if(value instanceof String text) {
                StringBuilder quoted=new StringBuilder("\"");
                for(int index=0;index<text.length();index++) {
                    char unit=text.charAt(index);
                    if(unit=='"')quoted.append("\\\"");
                    else if(unit=='\\')quoted.append("\\\\");
                    else if(unit<0x20)quoted.append(String.format("\\u%04x",(int)unit));
                    else quoted.append(unit);
                }
                return quoted.append('"').toString();
            }
            if(value instanceof Number||value instanceof Boolean)return value.toString();
            if(value instanceof Map<?,?> object) {
                List<String> entries=new ArrayList<>();
                for(var entry:object.entrySet())entries.add(write(String.valueOf(entry.getKey()))+":"+write(entry.getValue()));
                return "{"+String.join(",",entries)+"}";
            }
            if(value instanceof Iterable<?> values) {
                List<String> entries=new ArrayList<>();
                for(Object entry:values)entries.add(write(entry));
                return "["+String.join(",",entries)+"]";
            }
            throw new IllegalArgumentException("unsupported JSON value");
        }
        static Object read(String text) {
            Parser parser=new Parser(text);
            Object value=parser.value();
            parser.ws();
            if(parser.index!=text.length())throw new IllegalArgumentException("trailing JSON content");
            return value;
        }
        static final class Parser {
            final String text;
            int index;
            Parser(String text) { this.text=text; }
            Object value() {
                ws();
                if(index>=text.length())throw new IllegalArgumentException("missing JSON value");
                char unit=text.charAt(index);
                if(unit=='{')return object();
                if(unit=='[')return array();
                if(unit=='"')return string();
                if(text.startsWith("null",index)){index+=4;return null;}
                if(text.startsWith("true",index)){index+=4;return true;}
                if(text.startsWith("false",index)){index+=5;return false;}
                return number();
            }
            Map<String,Object> object() {
                Map<String,Object> result=new LinkedHashMap<>();
                take('{'); ws();
                if(consume('}'))return result;
                do {
                    ws(); String key=string(); ws(); take(':');
                    if(result.containsKey(key))throw new IllegalArgumentException("duplicate JSON key");
                    result.put(key,value()); ws();
                    if(consume('}'))return result;
                    take(',');
                } while(true);
            }
            List<Object> array() {
                List<Object> result=new ArrayList<>();
                take('['); ws();
                if(consume(']'))return result;
                do {
                    result.add(value()); ws();
                    if(consume(']'))return result;
                    take(',');
                } while(true);
            }
            String string() {
                take('"');
                StringBuilder result=new StringBuilder();
                while(index<text.length()) {
                    char unit=text.charAt(index++);
                    if(unit=='"')return result.toString();
                    if(unit=='\\') {
                        if(index>=text.length())throw new IllegalArgumentException("incomplete JSON escape");
                        char escape=text.charAt(index++);
                        switch(escape) {
                            case '"','\\','/' -> result.append(escape);
                            case 'b' -> result.append('\b');
                            case 'f' -> result.append('\f');
                            case 'n' -> result.append('\n');
                            case 'r' -> result.append('\r');
                            case 't' -> result.append('\t');
                            case 'u' -> {
                                if(index+4>text.length())throw new IllegalArgumentException("incomplete JSON unicode escape");
                                result.append((char)Integer.parseInt(text.substring(index,index+4),16)); index+=4;
                            }
                            default -> throw new IllegalArgumentException("invalid JSON escape");
                        }
                    } else {
                        // Older stored Proposal strings contained raw controls.
                        // Read them losslessly; all new writes escape them above.
                        result.append(unit);
                    }
                }
                throw new IllegalArgumentException("unterminated JSON string");
            }
            Number number() {
                int start=index;
                while(index<text.length()&&"-0123456789.eE+".indexOf(text.charAt(index))>=0)index++;
                String value=text.substring(start,index);
                if(!value.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?"))throw new IllegalArgumentException("invalid JSON number");
                if(value.indexOf('.')>=0||value.indexOf('e')>=0||value.indexOf('E')>=0)return Double.valueOf(value);
                return Long.valueOf(value);
            }
            boolean consume(char expected) {
                if(index<text.length()&&text.charAt(index)==expected){index++;return true;}
                return false;
            }
            void take(char expected) { if(!consume(expected))throw new IllegalArgumentException("unexpected JSON token"); }
            void ws() { while(index<text.length()&&Character.isWhitespace(text.charAt(index)))index++; }
        }
    }
}
