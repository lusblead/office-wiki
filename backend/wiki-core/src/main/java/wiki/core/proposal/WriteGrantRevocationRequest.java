package wiki.core.proposal;

import java.util.Objects;
import wiki.core.ids.ProposalId;
import wiki.core.ids.WriteGrantId;

/** Exact reviewer request; authenticated principal and idempotency metadata stay outside the untrusted body. */
public record WriteGrantRevocationRequest(ProposalId proposalId, VerifiedProposalHash proposalHash,
                                          WriteGrantId grantId, String reason) {
    public WriteGrantRevocationRequest {
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(proposalHash, "proposalHash");
        Objects.requireNonNull(grantId, "grantId");
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason must not be blank");
    }
}
