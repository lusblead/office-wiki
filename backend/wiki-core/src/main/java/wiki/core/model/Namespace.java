package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.NamespaceId;

public record Namespace(NamespaceId namespaceId, String canonicalName, Classification classification) {
    public Namespace { Objects.requireNonNull(namespaceId, "namespaceId"); if (canonicalName == null || canonicalName.isBlank()) throw new IllegalArgumentException("canonicalName must not be blank"); Objects.requireNonNull(classification, "classification"); }
    public enum Classification { PUBLIC, PERSONAL, SENSITIVE, SECRET }
}
