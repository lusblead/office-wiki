package wiki.core.model;

import java.util.Objects;
import wiki.core.ids.VaultId;

public record Vault(VaultId vaultId, String ownerSubject, long policyRevision, LifecycleStatus lifecycle) {
    public Vault { Objects.requireNonNull(vaultId, "vaultId"); if (ownerSubject == null || ownerSubject.isBlank()) throw new IllegalArgumentException("ownerSubject must not be blank"); if (policyRevision < 0) throw new IllegalArgumentException("policyRevision must be non-negative"); Objects.requireNonNull(lifecycle, "lifecycle"); }
}
