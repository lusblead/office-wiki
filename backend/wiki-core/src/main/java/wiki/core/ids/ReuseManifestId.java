package wiki.core.ids;

public record ReuseManifestId(String value) {
    public ReuseManifestId { value = AgentAppId.requireOpaque(value, "manifestId"); }
}
