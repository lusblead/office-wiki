package wiki.core.proposal;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import wiki.core.ids.NamespaceId;
import wiki.core.ids.ProposalId;
import wiki.core.ids.SnapshotId;
import wiki.core.ids.WriteGrantId;

/** Immutable issue-time grant facts. Consumption must be enforced by a later persistent service. */
public record WriteGrant(
        WriteGrantId grantId,
        ProposalId proposalId,
        VerifiedProposalHash approvedProposalHash,
        SnapshotId baseSnapshotId,
        VerifiedProposalHash expectedHeadsHash,
        Principal grantee,
        Set<ProposalOperation> allowedOperations,
        Set<NamespaceId> namespaceSelectors,
        long policyEpoch,
        int maxUses,
        Instant expiresAt,
        GrantStatus status) {
    public WriteGrant {
        Objects.requireNonNull(grantId, "grantId");
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(approvedProposalHash, "approvedProposalHash");
        Objects.requireNonNull(baseSnapshotId, "baseSnapshotId");
        Objects.requireNonNull(expectedHeadsHash, "expectedHeadsHash");
        Objects.requireNonNull(grantee, "grantee");
        allowedOperations = Set.copyOf(allowedOperations);
        namespaceSelectors = Set.copyOf(namespaceSelectors);
        if (allowedOperations.isEmpty() || namespaceSelectors.size() != 1) throw new IllegalArgumentException("grant must bind non-empty operations and exactly one namespace");
        if (policyEpoch < 0 || maxUses != 1) throw new IllegalArgumentException("policyEpoch must be non-negative and maxUses must be exactly one");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(status, "status");
    }
    public enum GrantStatus { ACTIVE, CONSUMED, REVOKED, EXPIRED }
}
