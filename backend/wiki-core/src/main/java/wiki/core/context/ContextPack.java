package wiki.core.context;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import wiki.core.ids.ContextPackId;
import wiki.core.ids.ReuseManifestId;
import wiki.core.ids.SnapshotId;
import wiki.core.model.RevisionRef;

/** A deterministic, snapshot-bound grouping of exact knowledge references. */
public record ContextPack(
        ContextPackId contextPackId,
        SnapshotId snapshotId,
        String rankingProfile,
        Map<Section, List<Entry>> sections,
        ReuseManifestId manifestDraftId,
        boolean truncated) {
    public ContextPack {
        Objects.requireNonNull(contextPackId, "contextPackId");
        Objects.requireNonNull(snapshotId, "snapshotId");
        if (rankingProfile == null || rankingProfile.isBlank()) throw new IllegalArgumentException("rankingProfile must not be blank");
        sections = immutableSections(sections);
        Objects.requireNonNull(manifestDraftId, "manifestDraftId");
    }
    private static Map<Section, List<Entry>> immutableSections(Map<Section, List<Entry>> source) {
        Objects.requireNonNull(source, "sections");
        var copy = new java.util.EnumMap<Section, List<Entry>>(Section.class);
        for (Section section : Section.values()) {
            if (!source.containsKey(section)) throw new IllegalArgumentException("sections must contain " + section);
            copy.put(section, List.copyOf(Objects.requireNonNull(source.get(section), "entries")));
        }
        return Map.copyOf(copy);
    }
    public record Entry(RevisionRef ref, List<String> matchReasons, List<RelationPathStep> relationPath, List<RevisionRef> evidence) {
        public Entry {
            Objects.requireNonNull(ref, "ref");
            matchReasons = List.copyOf(Objects.requireNonNull(matchReasons, "matchReasons"));
            relationPath = List.copyOf(Objects.requireNonNull(relationPath, "relationPath"));
            evidence = List.copyOf(Objects.requireNonNull(evidence, "evidence"));
        }
    }
    /** One structured traversal edge, matching the wire form {from, type, to}. */
    public record RelationPathStep(String from, String type, String to) {
        public RelationPathStep {
            if (from == null || from.isBlank() || type == null || type.isBlank() || to == null || to.isBlank()) {
                throw new IllegalArgumentException("relation path fields must not be blank");
            }
        }
    }
    public enum Section { REUSED_UNCHANGED, REUSED_UPDATED, NEWLY_RETRIEVED, CONFLICTING, UNAVAILABLE }
}
