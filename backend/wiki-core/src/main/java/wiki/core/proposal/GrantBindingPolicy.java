package wiki.core.proposal;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Stateless authorization predicate. It intentionally does not consume a grant or commit a proposal;
 * the later persistence layer must atomically enforce consumption after this decision.
 */
public final class GrantBindingPolicy {
    private GrantBindingPolicy() { }

    public static Decision evaluate(Binding binding) {
        Objects.requireNonNull(binding, "binding");
        WriteGrant grant = binding.grant();
        Proposal proposal = binding.proposal();
        if (grant.status() != WriteGrant.GrantStatus.ACTIVE) return Decision.GRANT_NOT_ACTIVE;
        if (!binding.now().isBefore(grant.expiresAt())) return Decision.GRANT_EXPIRED;
        if (grant.maxUses() != 1) return Decision.GRANT_MAX_USES_INVALID;
        if (!grant.proposalId().equals(proposal.proposalId())) return Decision.PROPOSAL_ID_MISMATCH;
        if (!grant.baseSnapshotId().equals(proposal.baseSnapshotId())) return Decision.BASE_SNAPSHOT_MISMATCH;
        if (!grant.expectedHeadsHash().equals(ProposalContentHash.expectedHeadsHash(proposal))) return Decision.EXPECTED_HEADS_HASH_MISMATCH;
        if (grant.namespaceSelectors().size() != 1 || !grant.namespaceSelectors().iterator().next().equals(proposal.namespaceId())) return Decision.NAMESPACE_DENIED;
        if (!grant.allowedOperations().equals(binding.proposalOperations())) return Decision.OPERATION_DENIED;
        if (!grant.approvedProposalHash().equals(ProposalContentHash.proposalHash(proposal))) return Decision.PROPOSAL_HASH_MISMATCH;
        if (!grant.grantee().sameIdentity(binding.caller())) return Decision.GRANTEE_MISMATCH;
        if (grant.policyEpoch() != binding.currentPolicyEpoch()) return Decision.POLICY_EPOCH_MISMATCH;
        return Decision.ALLOWED;
    }

    public record Binding(
            WriteGrant grant,
            Proposal proposal,
            Set<ProposalOperation> requestedOperations,
            Principal caller,
            long currentPolicyEpoch,
            Instant now) {
        public Binding {
            Objects.requireNonNull(grant, "grant");
            Objects.requireNonNull(proposal, "proposal");
            requestedOperations = Set.copyOf(Objects.requireNonNull(requestedOperations, "requestedOperations"));
            Set<ProposalOperation> proposalOperations = proposal.changes().stream().map(Proposal.Change::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (!requestedOperations.equals(proposalOperations)) {
                throw new IllegalArgumentException("requestedOperations must exactly match proposal changes");
            }
            Objects.requireNonNull(caller, "caller");
            if (currentPolicyEpoch < 0) throw new IllegalArgumentException("currentPolicyEpoch must be non-negative");
            Objects.requireNonNull(now, "now");
        }

        public Set<ProposalOperation> proposalOperations() {
            return proposal.changes().stream().map(Proposal.Change::operation)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
    }

    public enum Decision {
        ALLOWED, GRANT_NOT_ACTIVE, GRANT_EXPIRED, GRANT_MAX_USES_INVALID,
        PROPOSAL_ID_MISMATCH, PROPOSAL_HASH_MISMATCH, BASE_SNAPSHOT_MISMATCH,
        EXPECTED_HEADS_HASH_MISMATCH, NAMESPACE_DENIED, OPERATION_DENIED,
        GRANTEE_MISMATCH, POLICY_EPOCH_MISMATCH
    }
}
