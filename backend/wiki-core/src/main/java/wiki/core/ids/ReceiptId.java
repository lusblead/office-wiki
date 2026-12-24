package wiki.core.ids;

public record ReceiptId(String value) { public ReceiptId { value = AgentAppId.requireOpaque(value, "receiptId"); } }
