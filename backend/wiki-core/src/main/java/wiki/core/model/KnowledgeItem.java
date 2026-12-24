package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.ItemId;
import wiki.core.ids.NamespaceId;

public record KnowledgeItem(ItemId itemId, ItemKind kind, String canonicalKey, String locale, NamespaceId namespaceId) {
    public KnowledgeItem { Objects.requireNonNull(itemId, "itemId"); Objects.requireNonNull(kind, "kind"); if (canonicalKey == null || canonicalKey.isBlank() || locale == null || locale.isBlank()) throw new IllegalArgumentException("canonicalKey and locale must not be blank"); Objects.requireNonNull(namespaceId, "namespaceId"); }
    public enum ItemKind { CONCEPT, PROTOCOL, TOOL, PATTERN, DECISION, PROCEDURE, CAVEAT, QUESTION, PAGE }
}
