package wiki.core.ids;

public record AuditId(String value) { public AuditId { value = AgentAppId.requireOpaque(value, "auditId"); } }
