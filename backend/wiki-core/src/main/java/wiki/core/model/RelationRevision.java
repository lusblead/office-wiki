package wiki.core.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record RelationRevision(String relationId, long revision, RevisionRef from, String type, RevisionRef to, Map<String, Object> qualifiers, KnowledgeStatuses statuses) {
    public RelationRevision {
        if (relationId == null || relationId.isBlank() || revision < 1 || type == null || type.isBlank()) throw new IllegalArgumentException("invalid relation revision");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        qualifiers = immutableMap(qualifiers);
        Objects.requireNonNull(statuses, "statuses");
    }

    private static Map<String, Object> immutableMap(Map<?, ?> source) {
        Objects.requireNonNull(source, "qualifiers");
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("qualifier map keys must be strings");
            copy.put(key, immutableValue(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static List<Object> immutableList(List<?> source) {
        List<Object> copy = new ArrayList<>(source.size());
        for (Object value : source) copy.add(immutableValue(value));
        return Collections.unmodifiableList(copy);
    }

    private static Object immutableValue(Object value) {
        if (value instanceof Map<?, ?> map) return immutableMap(map);
        if (value instanceof List<?> list) return immutableList(list);
        return value;
    }
}
