package wiki.core.proposal;

import java.util.Map;
import java.util.Set;

/** Pure, closed transition table. Persistence and actor authorization are later-stage concerns. */
public final class ProposalTransition {
    private static final Map<ProposalStatus, Set<ProposalStatus>> ALLOWED = Map.of(
            ProposalStatus.DRAFT, Set.of(ProposalStatus.VALIDATING, ProposalStatus.ABANDONED),
            ProposalStatus.VALIDATING, Set.of(ProposalStatus.VALIDATED, ProposalStatus.VALIDATION_FAILED),
            ProposalStatus.VALIDATED, Set.of(ProposalStatus.SUBMITTED),
            ProposalStatus.SUBMITTED, Set.of(ProposalStatus.APPROVED, ProposalStatus.REJECTED, ProposalStatus.NEEDS_CHANGES),
            ProposalStatus.NEEDS_CHANGES, Set.of(ProposalStatus.DRAFT),
            ProposalStatus.APPROVED, Set.of(ProposalStatus.COMMITTING),
            ProposalStatus.COMMITTING, Set.of(ProposalStatus.COMMITTED, ProposalStatus.CONFLICTED),
            ProposalStatus.CONFLICTED, Set.of(ProposalStatus.REBASED),
            ProposalStatus.REBASED, Set.of(ProposalStatus.VALIDATING));

    private ProposalTransition() { }

    public static boolean permits(ProposalStatus from, ProposalStatus to) {
        return ALLOWED.getOrDefault(from, Set.of()).contains(to);
    }

    public static ProposalStatus requirePermitted(ProposalStatus from, ProposalStatus to) {
        if (!permits(from, to)) throw new IllegalArgumentException("illegal proposal transition: " + from + " -> " + to);
        return to;
    }
}
