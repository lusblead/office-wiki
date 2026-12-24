package wiki.core.proposal;

import java.util.Objects;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.CredentialId;

/** The exact principal binding used by a WriteGrant; grant IDs are never bearer authority. */
public record Principal(String subjectSidHash, AgentAppId agentAppId, CredentialId credentialId, PrincipalPurpose purpose) {
    public Principal {
        if (subjectSidHash == null || subjectSidHash.isBlank()) throw new IllegalArgumentException("subjectSidHash must not be blank");
        Objects.requireNonNull(agentAppId, "agentAppId");
        Objects.requireNonNull(credentialId, "credentialId");
    }

    /** Schema-compatible form for principals that do not declare an optional purpose. */
    public Principal(String subjectSidHash, AgentAppId agentAppId, CredentialId credentialId) {
        this(subjectSidHash, agentAppId, credentialId, null);
    }

    /**
     * Compares the durable subject binding used for grants and self-review checks.
     * Purpose is deliberately excluded: it is an authorization fact evaluated for
     * the current request, not a component of the subject's identity.
     */
    public boolean sameIdentity(Principal other) {
        return other != null
                && subjectSidHash.equals(other.subjectSidHash)
                && agentAppId.equals(other.agentAppId)
                && credentialId.equals(other.credentialId);
    }
}
