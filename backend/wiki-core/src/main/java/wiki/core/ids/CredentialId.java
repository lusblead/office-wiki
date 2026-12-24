package wiki.core.ids;

public record CredentialId(String value) {
    public CredentialId { value = AgentAppId.requireOpaque(value, "credentialId"); }
}
