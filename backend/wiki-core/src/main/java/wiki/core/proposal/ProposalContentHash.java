package wiki.core.proposal;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Frozen {@code shared-wiki-canonical-json/1} representation of the wire Proposal.
 *
 * <p>The domain {@link ProposalStatus} is deliberately excluded: it is lifecycle state,
 * not a member of the transport Proposal document. All wire members, including unknown
 * ordinary members and every change payload member, are included in the complete-object
 * hash. This makes a grant's hash comparison depend on the Proposal it receives rather
 * than on caller-supplied digest text.</p>
 */
public final class ProposalContentHash {
    private static final long MIN_SAFE_INTEGER = -9_007_199_254_740_991L;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Comparator<String> CODE_POINT_ORDER = ProposalContentHash::compareCodePoints;

    private ProposalContentHash() { }

    public static VerifiedProposalHash proposalHash(Proposal proposal) {
        return hash(wireProposal(proposal));
    }

    public static VerifiedProposalHash expectedHeadsHash(Proposal proposal) {
        return hash(proposal.expectedHeads().stream().map(ProposalContentHash::wireHead).toList());
    }

    /** Hashes an already-defined canonical wire object without applying proposal-specific transforms. */
    public static VerifiedProposalHash canonicalWireHash(Object wireObject) {
        return hash(wireObject);
    }

    private static VerifiedProposalHash hash(Object value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalize(value).getBytes(StandardCharsets.UTF_8));
            return new VerifiedProposalHash("sha256:" + HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 must exist", impossible);
        }
    }

    private static Map<String, Object> wireProposal(Proposal proposal) {
        Map<String, Object> result = new LinkedHashMap<>(proposal.ordinaryFields());
        putWireMember(result, "protocol", "shared-wiki-proposal/1");
        putWireMember(result, "proposalId", proposal.proposalId().value());
        putWireMember(result, "baseSnapshotId", proposal.baseSnapshotId().value());
        putWireMember(result, "purpose", wirePurpose(proposal.purpose()));
        putWireMember(result, "namespaceId", proposal.namespaceId().value());
        putWireMember(result, "expectedHeads", proposal.expectedHeads().stream().map(ProposalContentHash::wireHead).toList());
        putWireMember(result, "changes", proposal.changes().stream().map(ProposalContentHash::wireChange).toList());
        return result;
    }

    private static void putWireMember(Map<String, Object> target, String key, Object value) {
        if (target.containsKey(key)) {
            throw new IllegalArgumentException("ordinaryFields must not shadow wire member: " + key);
        }
        target.put(key, value);
    }

    private static Map<String, Object> wireHead(HeadExpectation head) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("itemId", head.itemId().value());
        // Schema defaults are annotations, not canonicalization transforms. A
        // present wire member (including an explicit "main") must be preserved.
        if (head.branch() != null) result.put("branch", head.branch());
        if (head.expectedAbsent()) result.put("expectedAbsent", true);
        else result.put("headEtag", head.headEtag());
        return result;
    }

    private static Map<String, Object> wireChange(Proposal.Change change) {
        Map<String, Object> result = new LinkedHashMap<>(change.payload());
        putWireMember(result, "op", change.operation().name());
        putWireMember(result, "clientChangeId", change.clientChangeId());
        return result;
    }

    private static String wirePurpose(ProposalPurpose purpose) {
        return switch (purpose) {
            case KNOWLEDGE_PROMOTION -> "knowledge_promotion";
            case SOURCE_INGESTION -> "source_ingestion";
            case CORRECTION -> "correction";
            case RETIREMENT -> "retirement";
        };
    }

    private static String canonicalize(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean bool) return bool ? "true" : "false";
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return canonicalInteger(((Number) value).longValue());
        }
        if (value instanceof BigInteger integer) {
            if (integer.compareTo(BigInteger.valueOf(MIN_SAFE_INTEGER)) < 0 || integer.compareTo(BigInteger.valueOf(MAX_SAFE_INTEGER)) > 0) {
                throw new IllegalArgumentException("integer outside safe range");
            }
            return integer.toString();
        }
        if (value instanceof String string) return quote(normalizeString(string));
        if (value instanceof List<?> list) {
            StringBuilder result = new StringBuilder("[");
            for (int index = 0; index < list.size(); index++) {
                if (index > 0) result.append(',');
                result.append(canonicalize(list.get(index)));
            }
            return result.append(']').toString();
        }
        if (value instanceof Map<?, ?> map) return canonicalizeObject(map);
        throw new IllegalArgumentException("unsupported canonical value type: " + value.getClass().getName());
    }

    private static String canonicalizeObject(Map<?, ?> object) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : object.entrySet()) {
            if (!(entry.getKey() instanceof String rawKey)) throw new IllegalArgumentException("object keys must be strings");
            String key = normalizeString(rawKey);
            if (normalized.containsKey(key)) throw new IllegalArgumentException("duplicate object key after NFC normalization");
            normalized.put(key, entry.getValue());
        }
        return normalized.keySet().stream().sorted(CODE_POINT_ORDER)
                .map(key -> quote(key) + ":" + canonicalize(normalized.get(key)))
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    private static String canonicalInteger(long value) {
        if (value < MIN_SAFE_INTEGER || value > MAX_SAFE_INTEGER) throw new IllegalArgumentException("integer outside safe range");
        return Long.toString(value);
    }

    private static String normalizeString(String value) {
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (index + 1 == value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    throw new IllegalArgumentException("unpaired high surrogate");
                }
                index++;
            } else if (Character.isLowSurrogate(unit)) {
                throw new IllegalArgumentException("unpaired low surrogate");
            }
        }
        return Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    private static String quote(String value) {
        StringBuilder result = new StringBuilder("\"");
        value.codePoints().forEach(codePoint -> {
            if (codePoint == '\"') result.append("\\\"");
            else if (codePoint == '\\') result.append("\\\\");
            else if (codePoint <= 0x1F) result.append(String.format("\\u%04x", codePoint));
            else result.appendCodePoint(codePoint);
        });
        return result.append('"').toString();
    }

    private static int compareCodePoints(String left, String right) {
        var leftIterator = left.codePoints().iterator();
        var rightIterator = right.codePoints().iterator();
        while (leftIterator.hasNext() && rightIterator.hasNext()) {
            int comparison = Integer.compare(leftIterator.nextInt(), rightIterator.nextInt());
            if (comparison != 0) return comparison;
        }
        return Boolean.compare(leftIterator.hasNext(), rightIterator.hasNext());
    }
}
