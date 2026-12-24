package wiki.core.reuse;

import java.util.List;
import java.util.Objects;
import wiki.core.ids.AgentAppId;
import wiki.core.ids.ReuseManifestId;
import wiki.core.ids.SnapshotId;
import wiki.core.model.RevisionRef;

public record ReuseManifest(
        ReuseManifestId manifestId,
        String taskFingerprint,
        AgentAppId agentAppId,
        SnapshotId snapshotId,
        List<Entry> entries,
        String outputHash,
        ManifestStatus status) {
    public ReuseManifest {
        Objects.requireNonNull(manifestId, "manifestId");
        requireHash(taskFingerprint, "taskFingerprint");
        Objects.requireNonNull(agentAppId, "agentAppId");
        Objects.requireNonNull(snapshotId, "snapshotId");
        entries = List.copyOf(entries);
        if (outputHash != null) requireHash(outputHash, "outputHash");
        Objects.requireNonNull(status, "status");
        if (status == ManifestStatus.FINALIZED && outputHash == null) throw new IllegalArgumentException("finalized manifest requires outputHash");
    }

    private static void requireHash(String value, String name) {
        if (value == null || !value.startsWith("sha256:")) throw new IllegalArgumentException(name + " must use sha256:");
    }

    public record Entry(RevisionRef ref, Usage usage, String sectionKey, boolean quoted) {
        public Entry { Objects.requireNonNull(ref, "ref"); Objects.requireNonNull(usage, "usage"); }
    }
    public enum Usage { SUPPORTED_OUTPUT, BACKGROUND, CONTRADICTED, NOT_USED }
    public enum ManifestStatus { DRAFT, FINALIZED }
}
