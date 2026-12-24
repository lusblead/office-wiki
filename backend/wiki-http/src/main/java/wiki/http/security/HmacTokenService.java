package wiki.http.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import wiki.http.application.ApiException;
import wiki.http.application.port.SharedWikiS2Port.TokenPrincipal;
import wiki.http.application.port.TokenSecretProvider;

/** Compact HMAC token; authority is always revalidated against current storage metadata. */
public final class HmacTokenService {
    public static final String AUDIENCE = "shared-knowledge-wiki";
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private final ObjectMapper json;
    private final TokenSecretProvider secrets;
    private final Clock clock;

    public HmacTokenService(ObjectMapper json, TokenSecretProvider secrets) {
        this(json, secrets, Clock.systemUTC());
    }

    HmacTokenService(ObjectMapper json, TokenSecretProvider secrets, Clock clock) {
        this.json = json;
        this.secrets = secrets;
        this.clock = clock;
    }

    public String issue(TokenPrincipal principal) {
        validateClaims(principal, true);
        try {
            byte[] payload = json.writeValueAsBytes(Map.ofEntries(
                    Map.entry("sid", principal.subjectSidHash()),
                    Map.entry("app", principal.agentAppId()),
                    Map.entry("instance", principal.agentInstanceId()),
                    Map.entry("cred", principal.credentialId()),
                    Map.entry("purpose", principal.purpose()),
                    Map.entry("scopes", principal.scopes()),
                    Map.entry("namespaces", principal.namespaceSelectors()),
                    Map.entry("credentialEpoch", principal.credentialEpoch()),
                    Map.entry("policyEpoch", principal.policyEpoch()),
                    Map.entry("aud", principal.audience()),
                    Map.entry("jti", principal.tokenId()),
                    Map.entry("iat", principal.issuedAt().toString()),
                    Map.entry("exp", principal.expiresAt().toString())));
            String encoded = URL_ENCODER.encodeToString(payload);
            byte[] signature = sign(encoded.getBytes(StandardCharsets.US_ASCII));
            try {
                return encoded + "." + URL_ENCODER.encodeToString(signature);
            } finally {
                Arrays.fill(signature, (byte) 0);
            }
        } catch (ApiException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("cannot encode access token", failure);
        }
    }

    public TokenPrincipal verify(String token) {
        byte[] actualSignature = null;
        byte[] expectedSignature = null;
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) throw ApiException.authenticationRequired();
            actualSignature = URL_DECODER.decode(parts[1]);
            expectedSignature = sign(parts[0].getBytes(StandardCharsets.US_ASCII));
            if (!MessageDigest.isEqual(expectedSignature, actualSignature)) throw ApiException.authenticationRequired();
            Map<String, Object> values = json.readValue(URL_DECODER.decode(parts[0]), new TypeReference<>() { });
            TokenPrincipal principal = new TokenPrincipal(
                    required(values, "sid"),
                    required(values, "app"),
                    required(values, "instance"),
                    required(values, "cred"),
                    required(values, "purpose"),
                    requiredStrings(values, "scopes"),
                    requiredStrings(values, "namespaces"),
                    nonNegativeLong(values, "credentialEpoch"),
                    nonNegativeLong(values, "policyEpoch"),
                    required(values, "aud"),
                    required(values, "jti"),
                    Instant.parse(required(values, "iat")),
                    Instant.parse(required(values, "exp")));
            validateClaims(principal, false);
            return principal;
        } catch (ApiException failure) {
            throw failure;
        } catch (Exception failure) {
            throw ApiException.authenticationRequired();
        } finally {
            clear(actualSignature);
            clear(expectedSignature);
        }
    }

    private void validateClaims(TokenPrincipal principal, boolean issuing) {
        Instant now = Instant.now(clock);
        if (!AUDIENCE.equals(principal.audience())) throw ApiException.authenticationRequired();
        if (principal.issuedAt().isAfter(now)) throw ApiException.authenticationRequired();
        if (!principal.expiresAt().isAfter(now)) {
            throw ApiException.tokenExpired();
        }
        if (!issuing && principal.issuedAt().isBefore(now.minusSeconds(86_400))) {
            throw ApiException.authenticationRequired();
        }
    }

    private byte[] sign(byte[] input) throws Exception {
        byte[] secret = secrets.currentHmacSecret();
        try {
            if (secret == null || secret.length < 32) throw new IllegalStateException("HMAC secret must contain at least 256 bits");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(input);
        } finally {
            clear(secret);
        }
    }

    private static void clear(byte[] value) {
        if (value != null) Arrays.fill(value, (byte) 0);
    }

    private static String required(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof String text) || text.isBlank()) throw ApiException.authenticationRequired();
        return text;
    }

    private static long nonNegativeLong(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value instanceof Number number && number.longValue() >= 0 && number.doubleValue() == number.longValue()) {
            return number.longValue();
        }
        throw ApiException.authenticationRequired();
    }

    private static List<String> requiredStrings(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof List<?> list) || list.isEmpty()
                || list.stream().anyMatch(entry -> !(entry instanceof String text) || text.isBlank())) {
            throw ApiException.authenticationRequired();
        }
        return list.stream().map(String.class::cast).toList();
    }
}
