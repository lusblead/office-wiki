package wiki.core.proposal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import wiki.core.ids.ProposalId;
import wiki.core.ids.SnapshotId;
import wiki.core.ids.WriteGrantId;

/** Typed service commands; HTTP idempotency/request IDs and authentication remain transport concerns. */
public final class ProposalRequests {
    private ProposalRequests() { }

    public record Validate(ProposalId proposalId, VerifiedProposalHash proposalHash) {
        public Validate { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); }
    }
    public record Submit(ProposalId proposalId, VerifiedProposalHash proposalHash, String message) {
        public Submit { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); if (message != null && message.length() > 4096) throw new IllegalArgumentException("message too long"); }
    }
    public record Approve(ProposalId proposalId, VerifiedProposalHash proposalHash, VerifiedProposalHash diffHash,
                          Instant grantExpiresAt, String reviewNote) {
        public Approve { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); Objects.requireNonNull(diffHash, "diffHash"); Objects.requireNonNull(grantExpiresAt, "grantExpiresAt"); if (reviewNote != null && reviewNote.length() > 4096) throw new IllegalArgumentException("reviewNote too long"); }
    }
    public record Reject(ProposalId proposalId, VerifiedProposalHash proposalHash, Decision decision, String reason) {
        public Reject { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); Objects.requireNonNull(decision, "decision"); if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason must not be blank"); }
        public enum Decision { REJECTED, NEEDS_CHANGES }
    }
    public record Commit(ProposalId proposalId, VerifiedProposalHash proposalHash, WriteGrantId grantId) {
        public Commit { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); Objects.requireNonNull(grantId, "grantId"); }
    }
    public record Rebase(ProposalId proposalId, VerifiedProposalHash proposalHash, SnapshotId ontoSnapshotId,
                         List<HeadExpectation> expectedHeads) {
        public Rebase { Objects.requireNonNull(proposalId, "proposalId"); Objects.requireNonNull(proposalHash, "proposalHash"); Objects.requireNonNull(ontoSnapshotId, "ontoSnapshotId"); expectedHeads = List.copyOf(Objects.requireNonNull(expectedHeads, "expectedHeads")); }
    }
}
