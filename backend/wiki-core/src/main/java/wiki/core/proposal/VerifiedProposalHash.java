package wiki.core.proposal;

import java.util.Objects;
import java.util.regex.Pattern;

/** Syntax-validated SHA-256 digest used as a proposal identity; it does not prove a particular proposal matches it. */
public record VerifiedProposalHash(String value) {
    private static final Pattern SHA_256 = Pattern.compile("^sha256:[0-9a-f]{64}$");

    public VerifiedProposalHash {
        Objects.requireNonNull(value, "value");
        if (!SHA_256.matcher(value).matches()) throw new IllegalArgumentException("hash must be a lowercase sha256 digest");
    }
}
