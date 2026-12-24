package wiki.core.ids;

public record ContextPackId(String value) {
    public ContextPackId { value = AgentAppId.requireOpaque(value, "contextPackId"); }
}
