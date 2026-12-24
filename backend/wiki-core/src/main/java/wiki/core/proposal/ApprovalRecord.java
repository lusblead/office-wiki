package wiki.core.proposal;

import java.time.Instant;
import java.util.Objects;
import wiki.core.ids.ProposalId;

public record ApprovalRecord(String approvalId, ProposalId proposalId, Principal reviewer,
                             VerifiedProposalHash approvedProposalHash, VerifiedProposalHash diffHash, Instant approvedAt) {
    public ApprovalRecord {
        if (approvalId == null || approvalId.isBlank()) throw new IllegalArgumentException("approvalId must not be blank");
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(reviewer, "reviewer");
        Objects.requireNonNull(approvedProposalHash, "approvedProposalHash");
        Objects.requireNonNull(diffHash, "diffHash");
        Objects.requireNonNull(approvedAt, "approvedAt");
    }
}
