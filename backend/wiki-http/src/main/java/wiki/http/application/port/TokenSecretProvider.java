package wiki.http.application.port;

/** Supplies only key material from the Windows credential boundary; never persist or log it. */
@FunctionalInterface
public interface TokenSecretProvider {
    byte[] currentHmacSecret();
}
