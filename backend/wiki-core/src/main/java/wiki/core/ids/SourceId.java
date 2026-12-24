package wiki.core.ids;

public record SourceId(String value) { public SourceId { value = AgentAppId.requireOpaque(value, "sourceId"); } }
