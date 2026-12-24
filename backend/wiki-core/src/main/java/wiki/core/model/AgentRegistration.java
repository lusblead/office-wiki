package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.AgentAppId;

public record AgentRegistration(AgentAppId agentAppId, String publisherName, String executableIdentity, long credentialEpoch) {
    public AgentRegistration { Objects.requireNonNull(agentAppId, "agentAppId"); if (publisherName == null || publisherName.isBlank() || executableIdentity == null || executableIdentity.isBlank()) throw new IllegalArgumentException("publisherName and executableIdentity must not be blank"); if (credentialEpoch < 0) throw new IllegalArgumentException("credentialEpoch must be non-negative"); }
}
