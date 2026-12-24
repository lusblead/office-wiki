package wiki.core.proposal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import wiki.core.ids.NamespaceId;
import wiki.core.ids.ProposalId;
import wiki.core.ids.SnapshotId;

/** Transport-neutral proposed change. Arbitrary payloads remain opaque to the core. */
public record Proposal(
        ProposalId proposalId,
        SnapshotId baseSnapshotId,
        NamespaceId namespaceId,
        ProposalPurpose purpose,
        List<HeadExpectation> expectedHeads,
        List<Change> changes,
        ProposalStatus status,
        Map<String, Object> ordinaryFields) {
    public Proposal {
        Objects.requireNonNull(proposalId, "proposalId");
        Objects.requireNonNull(baseSnapshotId, "baseSnapshotId");
        Objects.requireNonNull(namespaceId, "namespaceId");
        Objects.requireNonNull(purpose, "purpose");
        expectedHeads = List.copyOf(Objects.requireNonNull(expectedHeads, "expectedHeads"));
        changes = List.copyOf(Objects.requireNonNull(changes, "changes"));
        if (changes.isEmpty()) throw new IllegalArgumentException("proposal requires at least one change");
        Set<String> expectedHeadKeys = new HashSet<>();
        for (HeadExpectation expectedHead : expectedHeads) {
            if (!expectedHeadKeys.add(expectedHead.itemId().value() + "\u0000" + expectedHead.effectiveBranch())) {
                throw new IllegalArgumentException("expectedHeads must be unique by itemId and effective branch");
            }
        }
        Set<String> movedHeadKeys = new HashSet<>();
        for (Change change : changes) if (change.operationPlan() instanceof CanonicalProposalOperation.MoveHead move) {
            String key = move.itemId() + "\u0000" + move.branch();
            if (!expectedHeadKeys.contains(key)) throw new IllegalArgumentException("MOVE_HEAD requires a matching expected head");
            if (!movedHeadKeys.add(key)) throw new IllegalArgumentException("at most one MOVE_HEAD may use an expected head");
        }
        Objects.requireNonNull(status, "status");
        ordinaryFields = immutableMap(Objects.requireNonNull(ordinaryFields, "ordinaryFields"));
    }

    public record Change(ProposalOperation operation, String clientChangeId, Map<String, Object> payload) {
        public Change {
            Objects.requireNonNull(operation, "operation");
            if (clientChangeId == null || clientChangeId.isBlank()) throw new IllegalArgumentException("clientChangeId must not be blank");
            payload = immutableMap(Objects.requireNonNull(payload, "payload"));
            CanonicalProposalOperation.parse(operation, payload);
        }

        public CanonicalProposalOperation operationPlan() { return CanonicalProposalOperation.parse(operation, payload); }
    }

    private static Map<String, Object> immutableMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(Objects.requireNonNull(key, "map key"), immutableValue(value)));
        return Collections.unmodifiableMap(copy);
    }

    private static List<Object> immutableList(List<?> source) {
        List<Object> copy = new ArrayList<>(source.size());
        for (Object value : source) copy.add(immutableValue(value));
        return Collections.unmodifiableList(copy);
    }

    @SuppressWarnings("unchecked")
    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> typed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("nested map keys must be strings");
                typed.put(key, immutableValue(entry.getValue()));
            }
            return Collections.unmodifiableMap(typed);
        }
        if (value instanceof List<?> list) return immutableList(list);
        return value;
    }
}
