package wiki.service;

import java.nio.file.Path;
import org.springframework.core.env.Environment;

/** Configuration-only guard, run before any lock, DB or Credential Manager access. */
final class PersonalRuntimePolicy {
    private PersonalRuntimePolicy() { }

    static void validate(Environment env, Path data, Path runtime, String prefix, boolean testAllowed) {
        String mode = env.getProperty("shared-wiki.environment", "default");
        if ("personal".equals(mode)) {
            String configured = env.getProperty("shared-wiki.personal-root", "");
            Path root = Path.of(configured);
            if (testAllowed || !root.isAbsolute() || !root.equals(root.normalize()) || root.getFileName() == null) {
                throw new IllegalStateException("personal runtime requires an absolute named root without test opt-in");
            }
            String name = root.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (!name.matches("[a-z][a-z0-9-]{2,59}")
                    || !prefix.equals("SharedKnowledgeWiki.Personal/" + name + "/")
                    || !data.equals(root.resolve("data")) || !runtime.equals(root.resolve("runtime"))
                    || !"shared-wiki.db".equals(env.getProperty("shared-wiki.database-file"))) {
                throw new IllegalStateException("personal root, credential namespace and data/runtime must match");
            }
            return;
        }
        if (!"default".equals(mode) || prefix.startsWith("SharedKnowledgeWiki.Personal/")) {
            throw new IllegalStateException("personal credentials require explicit personal mode and named root");
        }
        if (!"SharedKnowledgeWiki/".equals(prefix) && !testAllowed) {
            throw new IllegalStateException("a non-production Credential Manager target prefix requires explicit test opt-in");
        }
    }
}
