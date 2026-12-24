package wiki.core.ids;

public record SnapshotId(String value) {
    public SnapshotId { value = AgentAppId.requireOpaque(value, "snapshotId"); }
}
