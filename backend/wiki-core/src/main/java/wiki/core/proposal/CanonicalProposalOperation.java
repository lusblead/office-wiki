package wiki.core.proposal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import wiki.core.model.RevisionKind;
import wiki.core.model.RevisionRef;

/**
 * Closed S4 operation plan parsed from a Proposal change payload.  The raw
 * payload remains available for canonical wire hashing and storage codecs, but
 * no writer may infer an operation's identity from it.
 */
public sealed interface CanonicalProposalOperation permits CanonicalProposalOperation.AddSource,
        CanonicalProposalOperation.AddRevision, CanonicalProposalOperation.MoveHead,
        CanonicalProposalOperation.Tombstone {
    ProposalOperation operation();

    static CanonicalProposalOperation parse(ProposalOperation operation, Map<String, Object> payload) {
        Objects.requireNonNull(operation, "operation");
        Map<String, Object> value = copy(payload);
        return switch (operation) {
            case ADD_SOURCE_REVISION -> parseSource(value);
            case ADD_CLAIM_REVISION, ADD_PAGE_REVISION, ADD_RELATION_REVISION, ADD_REPRESENTATION_REVISION -> parseAdd(operation, value);
            case MOVE_HEAD -> parseMove(value);
            case TOMBSTONE_REVISION -> parseTombstone(value);
        };
    }

    private static AddSource parseSource(Map<String, Object> value) {
        requireOnly(value, Set.of("sourceRef", "uri", "fetchedAt", "availability", "artifactHash", "extension"));
        RevisionRef source = ref(value, "sourceRef", RevisionKind.SOURCE);
        String uri = text(value, "uri");
        String fetchedAt = text(value, "fetchedAt");
        String availability = text(value, "availability");
        if (!Set.of("AVAILABLE", "UNAVAILABLE").contains(availability)) throw new IllegalArgumentException("availability must be AVAILABLE or UNAVAILABLE");
        String artifactHash = optionalText(value, "artifactHash");
        if (("AVAILABLE".equals(availability)) != (artifactHash != null)) {
            throw new IllegalArgumentException("AVAILABLE source requires artifactHash; UNAVAILABLE source must omit it");
        }
        extension(value);
        return new AddSource(source, uri, fetchedAt, availability, artifactHash);
    }

    private static AddRevision parseAdd(ProposalOperation operation, Map<String, Object> value) {
        requireOnly(value, Set.of("item", "revisionRef", "content", "derivedFrom", "extension"));
        Map<String, Object> item = object(value, "item");
        requireOnly(item, Set.of("itemId", "kind", "canonicalKey", "locale"));
        String itemId = text(item, "itemId");
        String kind = text(item, "kind");
        String canonicalKey = text(item, "canonicalKey");
        String locale = text(item, "locale");
        RevisionKind revisionKind = switch (operation) {
            case ADD_CLAIM_REVISION -> RevisionKind.CLAIM;
            case ADD_PAGE_REVISION -> RevisionKind.PAGE;
            case ADD_RELATION_REVISION -> RevisionKind.RELATION;
            case ADD_REPRESENTATION_REVISION -> RevisionKind.REPRESENTATION;
            default -> throw new IllegalArgumentException("not an ADD content operation");
        };
        RevisionRef revisionRef = ref(value, "revisionRef", revisionKind);
        Map<String, Object> content = object(value, "content");
        if (content.isEmpty()) throw new IllegalArgumentException("content must not be empty");
        List<RevisionRef> derivedFrom = listOfRefs(value, "derivedFrom", RevisionKind.SOURCE);
        extension(value);
        return new AddRevision(operation, new ItemDescriptor(itemId, kind, canonicalKey, locale), revisionRef, content, derivedFrom);
    }

    private static MoveHead parseMove(Map<String, Object> value) {
        requireOnly(value, Set.of("itemId", "branch", "targetRef", "extension"));
        String itemId = text(value, "itemId");
        String branch = text(value, "branch");
        RevisionRef target = ref(value, "targetRef", null);
        if (target.kind() == RevisionKind.SOURCE || target.kind() == RevisionKind.ITEM) throw new IllegalArgumentException("MOVE_HEAD targetRef must be a content revision");
        extension(value);
        return new MoveHead(itemId, branch, target);
    }

    private static Tombstone parseTombstone(Map<String, Object> value) {
        requireOnly(value, Set.of("targetRef", "reason", "extension"));
        RevisionRef target = ref(value, "targetRef", null);
        if (target.kind() == RevisionKind.ITEM) throw new IllegalArgumentException("TOMBSTONE_REVISION cannot target an item");
        String reason = text(value, "reason");
        extension(value);
        return new Tombstone(target, reason);
    }

    private static void requireOnly(Map<String, Object> value, Set<String> allowed) {
        for (String key : value.keySet()) if (!allowed.contains(key)) throw new IllegalArgumentException("unknown canonical operation member: " + key);
    }
    private static Map<String, Object> copy(Map<String, Object> value) { return Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(value, "payload"))); }
    @SuppressWarnings("unchecked") private static Map<String, Object> object(Map<String, Object> value, String key) {
        Object raw = value.get(key);
        if (!(raw instanceof Map<?, ?> map)) throw new IllegalArgumentException(key + " must be an object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) { if (!(entry.getKey() instanceof String name)) throw new IllegalArgumentException(key + " keys must be strings"); result.put(name, entry.getValue()); }
        return Collections.unmodifiableMap(result);
    }
    private static String text(Map<String, Object> value, String key) { String result = optionalText(value, key); if (result == null) throw new IllegalArgumentException(key + " is required"); return result; }
    private static String optionalText(Map<String, Object> value, String key) { Object raw = value.get(key); if (raw == null) return null; if (!(raw instanceof String string) || string.isBlank()) throw new IllegalArgumentException(key + " must be a non-blank string"); return string; }
    private static RevisionRef ref(Map<String, Object> value, String key, RevisionKind expected) {
        Map<String, Object> ref = object(value, key); requireOnly(ref, Set.of("kind", "id", "revision", "contentHash"));
        Object revision = ref.get("revision"); if (!(revision instanceof Number number) || number.longValue() != number.doubleValue()) throw new IllegalArgumentException(key + ".revision must be an integer");
        RevisionKind kind; try { kind = RevisionKind.valueOf(text(ref, "kind").toUpperCase()); } catch (IllegalArgumentException bad) { throw new IllegalArgumentException(key + ".kind is invalid", bad); }
        if (expected != null && kind != expected) throw new IllegalArgumentException(key + ".kind must be " + expected.name().toLowerCase());
        return new RevisionRef(kind, text(ref, "id"), number.longValue(), text(ref, "contentHash"));
    }
    private static List<RevisionRef> listOfRefs(Map<String, Object> value, String key, RevisionKind expected) {
        Object raw = value.get(key); if (!(raw instanceof List<?> list)) throw new IllegalArgumentException(key + " must be an array");
        return list.stream().map(entry -> ref(Map.of("ref", entry), "ref", expected)).toList();
    }
    private static void extension(Map<String, Object> value) { if (value.containsKey("extension")) object(value, "extension"); }

    public record ItemDescriptor(String itemId, String kind, String canonicalKey, String locale) { }
    public record AddSource(RevisionRef sourceRef, String uri, String fetchedAt, String availability, String artifactHash) implements CanonicalProposalOperation { public ProposalOperation operation() { return ProposalOperation.ADD_SOURCE_REVISION; } }
    public record AddRevision(ProposalOperation operation, ItemDescriptor item, RevisionRef revisionRef, Map<String, Object> content, List<RevisionRef> derivedFrom) implements CanonicalProposalOperation { public AddRevision { content = Collections.unmodifiableMap(new LinkedHashMap<>(content)); derivedFrom = List.copyOf(derivedFrom); } }
    public record MoveHead(String itemId, String branch, RevisionRef targetRef) implements CanonicalProposalOperation { public ProposalOperation operation() { return ProposalOperation.MOVE_HEAD; } }
    public record Tombstone(RevisionRef targetRef, String reason) implements CanonicalProposalOperation { public ProposalOperation operation() { return ProposalOperation.TOMBSTONE_REVISION; } }
}
