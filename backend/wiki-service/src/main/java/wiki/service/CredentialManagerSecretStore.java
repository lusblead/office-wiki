package wiki.service;

import java.util.Optional;
import wiki.windows.WindowsCredentialStore;

/** Agent/SID isolated bootstrap secret boundary. */
public final class CredentialManagerSecretStore implements S2ServiceAdapter.BootstrapSecretStore {
    private final String targetPrefix;

    public CredentialManagerSecretStore() {
        this("SharedKnowledgeWiki/");
    }

    public CredentialManagerSecretStore(String targetPrefix) {
        this.targetPrefix = targetPrefix;
    }

    @Override
    public void write(String agentAppId, String credentialId, byte[] secret) {
        WindowsCredentialStore.forAgentCredential(targetPrefix, agentAppId, credentialId).write(secret);
    }

    @Override
    public Optional<byte[]> read(String agentAppId, String credentialId) {
        return WindowsCredentialStore.forAgentCredential(targetPrefix, agentAppId, credentialId).read();
    }

    @Override
    public boolean delete(String agentAppId, String credentialId) {
        return WindowsCredentialStore.forAgentCredential(targetPrefix, agentAppId, credentialId).delete();
    }
}
