package wiki.core.proposal;

/** Pure state/binding decision; persistent idempotency, authorization and mutation remain service/store concerns. */
public final class WriteGrantRevocationPolicy {
    private WriteGrantRevocationPolicy() { }
    public static Decision evaluate(WriteGrant grant, WriteGrantRevocationRequest request) {
        if (!grant.proposalId().equals(request.proposalId()) || !grant.grantId().equals(request.grantId())
                || !grant.approvedProposalHash().equals(request.proposalHash())) return Decision.MISMATCH;
        return switch (grant.status()) {
            case ACTIVE -> Decision.REVOKED;
            case REVOKED -> Decision.ALREADY_REVOKED;
            case CONSUMED, EXPIRED -> Decision.NOT_ACTIVE;
        };
    }
    public enum Decision { REVOKED, ALREADY_REVOKED, NOT_ACTIVE, MISMATCH }
}
