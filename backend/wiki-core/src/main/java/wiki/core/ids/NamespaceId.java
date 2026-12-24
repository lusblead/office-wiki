package wiki.core.ids;

public record NamespaceId(String value) {
    private static final String NAMESPACE_PATTERN = "^[a-z0-9]+(?:[._-][a-z0-9]+)*$";

    public NamespaceId {
        value = AgentAppId.requireOpaque(value, "namespaceId");
        if (!value.matches(NAMESPACE_PATTERN)) {
            throw new IllegalArgumentException("namespaceId must match " + NAMESPACE_PATTERN);
        }
    }
}
