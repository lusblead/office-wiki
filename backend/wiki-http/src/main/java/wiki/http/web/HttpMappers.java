package wiki.http.web;

import java.util.List;
import java.util.Map;
import wiki.core.model.Head;
import wiki.core.model.KnowledgeItem;
import wiki.core.model.RevisionRef;
import wiki.core.model.Snapshot;
import wiki.http.application.port.SharedWikiS2Port;
import wiki.core.context.ContextPack;
import wiki.core.reuse.ReuseManifest;
import wiki.core.proposal.ApprovalRecord;
import wiki.core.proposal.CommitReceipt;
import wiki.core.proposal.Proposal;
import wiki.core.proposal.ProposalContentHash;
import wiki.core.proposal.ProposalDiff;
import wiki.core.proposal.ValidationReport;
import wiki.core.proposal.WriteGrant;

final class HttpMappers {
    private HttpMappers() { }
    static ApiDtos.SnapshotResponse snapshot(Snapshot source) { return new ApiDtos.SnapshotResponse(source.snapshotId().value(), source.commitSeq(), source.indexRevision(), source.policyRevision(), source.rankingProfile(), source.consistency().name(), source.expiresAt()); }
    static ApiDtos.RevisionRefResponse ref(RevisionRef source) { return new ApiDtos.RevisionRefResponse(source.kind().name().toLowerCase(), source.id(), source.revision(), source.contentHash()); }
    static ApiDtos.GetItemResponse item(String snapshotId, SharedWikiS2Port.ItemRead source) {
        KnowledgeItem item = source.item(); Head head = source.head();
        return new ApiDtos.GetItemResponse(snapshotId, new ApiDtos.ItemResponse(item.itemId().value(), item.kind().name().toLowerCase(), item.canonicalKey(), item.locale(), item.namespaceId().value(), "ACTIVE", null, null), new ApiDtos.HeadResponse(head.branch(), ref(head.revision()), head.headEtag(), head.commitSeq()));
    }
    static ApiDtos.ReadRevisionResponse revision(SharedWikiS2Port.RevisionRead source) { return new ApiDtos.ReadRevisionResponse(ref(source.ref()), source.namespaceId(), source.lifecycle(), source.review(), source.support(), source.sourceStatus(), source.createdAt(), source.content(), source.references()); }
    static ApiDtos.RegistrationResponse registration(SharedWikiS2Port.Registration source) { return new ApiDtos.RegistrationResponse(source.requestId(), source.publisherName(), source.agentAppId(), source.executableIdentity(), source.requestedScopes(), source.namespaceSelectors(), source.purposes(), source.egress(), source.status(), source.submittedAt(), source.decidedAt(), source.credentialIdPlaceholder()); }
    static ApiDtos.SearchResponse search(SharedWikiS2Port.SearchResult source) {
        return new ApiDtos.SearchResponse(source.snapshotId(), source.rankingProfile(), source.results().stream().map(hit ->
                new ApiDtos.SearchHitResponse(item(hit.item()), ref(hit.ref()), hit.score(), hit.matchReasons(), hit.snippet(), hit.passage(), hit.source(), hit.sources())).toList(),
                new ApiDtos.PageInfoResponse(source.hasMore(), source.nextCursor()), source.degraded(), source.indexRevision(), source.indexLag(), source.retrieval());
    }
    private static ApiDtos.ItemResponse item(KnowledgeItem item) { return new ApiDtos.ItemResponse(item.itemId().value(), item.kind().name().toLowerCase(), item.canonicalKey(), item.locale(), item.namespaceId().value(), "ACTIVE", null, null); }
    static ApiDtos.RelationEdgeResponse edge(SharedWikiS2Port.RelationEdge edge) { return new ApiDtos.RelationEdgeResponse(ref(edge.relationRef()), ref(edge.from()), edge.relationType(), ref(edge.to())); }
    static ApiDtos.ContextPackResponse contextPack(ContextPack source) {
        var s = source.sections();
        return new ApiDtos.ContextPackResponse(source.contextPackId().value(), source.snapshotId().value(), source.rankingProfile(),
                new ApiDtos.ContextPackSectionsResponse(entries(s.get(ContextPack.Section.REUSED_UNCHANGED)), entries(s.get(ContextPack.Section.REUSED_UPDATED)), entries(s.get(ContextPack.Section.NEWLY_RETRIEVED)), entries(s.get(ContextPack.Section.CONFLICTING)), entries(s.get(ContextPack.Section.UNAVAILABLE))),
                source.manifestDraftId().value(), source.truncated());
    }
    private static List<ApiDtos.ContextPackEntryResponse> entries(List<ContextPack.Entry> entries) { return entries.stream().map(entry -> new ApiDtos.ContextPackEntryResponse(ref(entry.ref()), entry.matchReasons(), entry.relationPath().stream().map(step -> Map.of("from", step.from(), "type", step.type(), "to", step.to())).toList(), entry.evidence().stream().map(HttpMappers::ref).toList())).toList(); }
    static ApiDtos.ReuseManifestResponse manifest(ReuseManifest source) { return new ApiDtos.ReuseManifestResponse(source.manifestId().value(), source.taskFingerprint(), source.agentAppId().value(), source.snapshotId().value(), source.entries().stream().map(entry -> new ApiDtos.ManifestEntryRequest(ref(entry.ref()), entry.usage().name(), entry.sectionKey(), entry.quoted())).toList(), source.outputHash(), source.status().name()); }
    static ApiDtos.ProposalResponse proposal(Proposal value) {
        return new ApiDtos.ProposalResponse(value.proposalId().value(), value.baseSnapshotId().value(), value.purpose().name().toLowerCase(), value.namespaceId().value(),
                value.expectedHeads().stream().map(HttpMappers::headExpectation).toList(), value.changes().stream().map(change -> new ApiDtos.ProposalChangeRequest(change.operation().name(), change.clientChangeId(), change.payload())).toList(),
                ProposalContentHash.proposalHash(value).value(), value.status().name(), null, null, null, value.ordinaryFields());
    }
    static ApiDtos.ProposalDiffResponse diff(ProposalDiff value) {
        return new ApiDtos.ProposalDiffResponse(value.proposalId().value(), value.proposalHash().value(), value.diffHash().value(), value.changes().stream().map(change -> new ApiDtos.ProposalDiffChangeResponse(change.clientChangeId(), change.operation().name(), change.beforeRef() == null ? null : ref(change.beforeRef()), change.afterHash().value(), change.summary(), change.ordinaryFields())).toList(), value.affectedHeads().stream().map(HttpMappers::headExpectation).toList(), value.affectedNamespaces().stream().map(namespace -> namespace.value()).sorted().toList(), value.ordinaryFields());
    }
    static ApiDtos.ValidationResponse validation(ValidationReport value) { return new ApiDtos.ValidationResponse(value.valid(), value.proposalHash().value(), value.issues().stream().map(issue -> new ApiDtos.ValidationIssueResponse(issue.severity().name(), issue.code(), issue.message(), issue.instancePath(), issue.clientChangeId())).toList()); }
    static ApiDtos.WriteGrantResponse grant(WriteGrant value) { return new ApiDtos.WriteGrantResponse(value.grantId().value(), value.proposalId().value(), value.approvedProposalHash().value(), value.baseSnapshotId().value(), value.expectedHeadsHash().value(), new ApiDtos.PrincipalGrantResponse(value.grantee().subjectSidHash(), value.grantee().agentAppId().value(), value.grantee().credentialId().value()), value.allowedOperations().stream().map(Enum::name).sorted().toList(), value.namespaceSelectors().stream().map(namespace -> namespace.value()).sorted().toList(), value.policyEpoch(), value.maxUses(), value.expiresAt(), value.status().name()); }
    static ApiDtos.ApprovalResponse approval(ApprovalRecord value) { return new ApiDtos.ApprovalResponse(value.approvalId(), value.proposalId().value(), value.reviewer().agentAppId().value(), value.approvedProposalHash().value(), value.diffHash().value(), value.approvedAt()); }
    static ApiDtos.CommitProposalResponse commit(CommitReceipt value, String proposalId) {
        Map<String, Head> before = value.headsBefore().stream().collect(java.util.stream.Collectors.toMap(HttpMappers::headKey, head -> head));
        Map<String, Head> after = value.headsAfter().stream().collect(java.util.stream.Collectors.toMap(HttpMappers::headKey, head -> head));
        var keys = new java.util.TreeSet<String>();
        keys.addAll(before.keySet());
        keys.addAll(after.keySet());
        List<ApiDtos.HeadChangeResponse> changes = keys.stream().map(key -> {
            Head prior = before.get(key);
            Head next = after.get(key);
            Head identity = next == null ? prior : next;
            return new ApiDtos.HeadChangeResponse(identity.itemId().value(), head(prior), head(next));
        }).toList();
        return new ApiDtos.CommitProposalResponse(value.receiptId(), proposalId, value.proposalHash().value(),
                value.grantId().value(), value.commitSeq(), value.writtenRevisions().stream().map(HttpMappers::ref).toList(),
                changes, value.auditId().value(), value.committedAt());
    }
    private static ApiDtos.HeadResponse head(Head value) { return value == null ? null : new ApiDtos.HeadResponse(value.branch(), ref(value.revision()), value.headEtag(), value.commitSeq()); }
    private static String headKey(Head value) { return value.itemId().value() + "\u0000" + value.branch(); }
    private static ApiDtos.HeadExpectationRequest headExpectation(wiki.core.proposal.HeadExpectation value) { return new ApiDtos.HeadExpectationRequest(value.itemId().value(), value.branch(), value.headEtag(), value.expectedAbsent() ? Boolean.TRUE : null); }
}
