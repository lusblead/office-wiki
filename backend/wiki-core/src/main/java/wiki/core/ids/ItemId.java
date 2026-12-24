package wiki.core.ids;

public record ItemId(String value) {
    public ItemId { value = AgentAppId.requireOpaque(value, "itemId"); }
}
