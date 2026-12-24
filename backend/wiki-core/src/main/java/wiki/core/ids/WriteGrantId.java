package wiki.core.ids;

public record WriteGrantId(String value) {
    public WriteGrantId { value = AgentAppId.requireOpaque(value, "grantId"); }
}
