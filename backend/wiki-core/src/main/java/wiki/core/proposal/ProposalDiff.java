package wiki.core.proposal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import wiki.core.ids.NamespaceId;
import wiki.core.ids.ProposalId;
import wiki.core.model.RevisionRef;

/**
 * The exact reviewer-visible diff. Its hash covers every visible member other
 * than the derived diffHash itself, including affected heads/namespaces and
 * forward-compatible ordinary fields.
 */
public record ProposalDiff(
        ProposalId proposalId,
        VerifiedProposalHash proposalHash,
        List<Change> changes,
        List<HeadExpectation> affectedHeads,
        Set<NamespaceId> affectedNamespaces,
        Map<String, Object> ordinaryFields) {
    public ProposalDiff {
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(proposalHash, "proposalHash");
        changes = List.copyOf(Objects.requireNonNull(changes, "changes"));
        affectedHeads = List.copyOf(Objects.requireNonNull(affectedHeads, "affectedHeads"));
        affectedNamespaces = Set.copyOf(Objects.requireNonNull(affectedNamespaces, "affectedNamespaces"));
        if (affectedNamespaces.isEmpty()) throw new IllegalArgumentException("affectedNamespaces must not be empty");
        ordinaryFields = immutableMap(Objects.requireNonNull(ordinaryFields, "ordinaryFields"));
        for (String reserved : List.of("proposalId", "proposalHash", "diffHash", "changes", "affectedHeads", "affectedNamespaces")) {
            if (ordinaryFields.containsKey(reserved)) throw new IllegalArgumentException("ordinaryFields must not shadow wire member: " + reserved);
        }
    }

    public VerifiedProposalHash diffHash() { return ProposalContentHash.canonicalWireHash(wireObject()); }

    /** Exact canonical hash input; adapters must add the derived diffHash only after hashing this object. */
    public Map<String, Object> wireObject() {
        Map<String, Object> wire = new LinkedHashMap<>(ordinaryFields);
        put(wire, "proposalId", proposalId.value());
        put(wire, "proposalHash", proposalHash.value());
        put(wire, "changes", changes.stream().map(Change::wireObject).toList());
        put(wire, "affectedHeads", affectedHeads.stream().map(ProposalDiff::wireHead).toList());
        put(wire, "affectedNamespaces", affectedNamespaces.stream().map(NamespaceId::value).sorted().toList());
        return Collections.unmodifiableMap(wire);
    }

    /** Wire response object, with the derived hash added only after hashing the base response. */
    public Map<String, Object> responseWireObject() {
        Map<String, Object> response = new LinkedHashMap<>(wireObject());
        response.put("diffHash", diffHash().value());
        return Collections.unmodifiableMap(response);
    }

    public record Change(String clientChangeId, ProposalOperation operation, RevisionRef beforeRef,
                         VerifiedProposalHash afterHash, String summary, Map<String, Object> ordinaryFields) {
        public Change {
            if (clientChangeId == null || clientChangeId.isBlank()) throw new IllegalArgumentException("clientChangeId must not be blank");
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(afterHash, "afterHash");
            if (summary != null && summary.isBlank()) throw new IllegalArgumentException("summary must not be blank when present");
            ordinaryFields = immutableMap(Objects.requireNonNull(ordinaryFields, "ordinaryFields"));
        }
        private Map<String, Object> wireObject() {
            Map<String, Object> wire = new LinkedHashMap<>(ordinaryFields);
            put(wire, "clientChangeId", clientChangeId);
            put(wire, "op", operation.name());
            if (beforeRef != null) put(wire, "beforeRef", Map.of("kind", beforeRef.kind().name().toLowerCase(), "id", beforeRef.id(), "revision", beforeRef.revision(), "contentHash", beforeRef.contentHash()));
            put(wire, "afterHash", afterHash.value());
            if (summary != null) put(wire, "summary", summary);
            return wire;
        }
    }

    private static Map<String, Object> wireHead(HeadExpectation head) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("itemId", head.itemId().value());
        if (head.branch() != null) wire.put("branch", head.branch());
        if (head.expectedAbsent()) wire.put("expectedAbsent", true);
        else wire.put("headEtag", head.headEtag());
        return wire;
    }
    private static void put(Map<String, Object> target, String key, Object value) {
        if (target.containsKey(key)) throw new IllegalArgumentException("ordinaryFields must not shadow wire member: " + key);
        target.put(key, value);
    }
    private static Map<String, Object> immutableMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(Objects.requireNonNull(key, "map key"), immutableValue(value)));
        return Collections.unmodifiableMap(copy);
    }
    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> typed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("nested map keys must be strings");
                typed.put(key, immutableValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(typed);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object element : list) copy.add(immutableValue(element));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }
}
