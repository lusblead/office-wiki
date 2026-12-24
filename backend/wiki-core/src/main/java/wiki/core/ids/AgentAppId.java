package wiki.core.ids;

import java.util.Objects;

/** Opaque application identity; callers must not infer meaning from its value. */
public record AgentAppId(String value) {
    public AgentAppId { value = requireOpaque(value, "agentAppId"); }
    static String requireOpaque(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
}
