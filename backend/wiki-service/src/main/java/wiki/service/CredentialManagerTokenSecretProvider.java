package wiki.service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import wiki.http.application.port.TokenSecretProvider;
import wiki.windows.WindowsCredentialStore;

/** Keeps the service HMAC key in Credential Manager and returns a defensive copy. */
public final class CredentialManagerTokenSecretProvider implements TokenSecretProvider {
    private static final String APP_ID = "app.shared.wiki.service";
    private static final String CREDENTIAL_ID = "cred_token_signing";
    private final byte[] secret;

    public CredentialManagerTokenSecretProvider() {
        this("SharedKnowledgeWiki/");
    }

    public CredentialManagerTokenSecretProvider(String targetPrefix) {
        var store = WindowsCredentialStore.forAgentCredential(targetPrefix, APP_ID, CREDENTIAL_ID);
        byte[] loaded = store.read().orElseGet(() -> {
            byte[] generated = new byte[32];
            new SecureRandom().nextBytes(generated);
            store.write(generated);
            return generated;
        });
        if (loaded.length < 32) {
            WindowsCredentialStore.clear(loaded);
            throw new IllegalStateException("stored HMAC secret is invalid");
        }
        this.secret = loaded.clone();
        WindowsCredentialStore.clear(loaded);
    }

    @Override public byte[] currentHmacSecret() { return secret.clone(); }

    public void clear() { WindowsCredentialStore.clear(secret); }
}
