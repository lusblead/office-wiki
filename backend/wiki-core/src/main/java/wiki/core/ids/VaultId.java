package wiki.core.ids;

public record VaultId(String value) { public VaultId { value = AgentAppId.requireOpaque(value, "vaultId"); } }
