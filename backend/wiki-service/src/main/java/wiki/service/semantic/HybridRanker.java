package wiki.service.semantic;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ObjIntConsumer;
import java.util.stream.Stream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import wiki.service.semantic.SemanticIndex.Key;
import wiki.service.semantic.SemanticIndex.Match;

/** Pure ranking over authorized, version-bound page projections. No access to storage or models. */
public final class HybridRanker {
    private HybridRanker() { }

    public record Page(Key key, String canonicalKey, String title, String body, List<String> reasons) { }
    public record Hit(Key key, long score, List<String> reasons, int start, int end) { }

    private static final int WINDOW = 40;
    private static final int MAX_TERMS = 64;
    private static final int K = 60;
    // Provisional BGE-small-zh-v1.5 gates, not calibrated probabilities.
    private static final double WITH_TERMS = 0.50;
    private static final double WITHOUT_TERMS = 0.52;
    private static final Pattern IDENTIFIER = Pattern.compile(
            "(?:[A-Za-z0-9_./:#@!+\\\\-]+|(?:MR|PR)\\s*[!#]?\\s*[0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LETTERS = Pattern.compile("[A-Za-z]+");
    private static final Pattern WORD = Pattern.compile("\\p{IsHan}++|[A-Za-z0-9]++(?:[._:/\\\\-][A-Za-z0-9]++)*+");
    private static final Comparator<Key> STABLE = Comparator.comparing(Key::itemId)
            .thenComparingLong(Key::revision).thenComparing(Key::revisionId)
            .thenComparing(Key::namespace).thenComparing(Key::contentHash);

    /** Use String.indexOf for uncased grams. Repeated regex scans dominate latency on long pages. */
    private record Term(String value, boolean identifier, boolean cased) {
        Term(String value, boolean identifier) {
            this(value, identifier, !value.toLowerCase(Locale.ROOT).equals(value.toUpperCase(Locale.ROOT)));
        }

        int firstIn(String text) {
            if (!cased && !identifier) return text.indexOf(value);
            char lower = Character.toLowerCase(value.charAt(0)), upper = Character.toUpperCase(value.charAt(0));
            for (int i = 0, last = text.length() - value.length(); i <= last; i++) {
                char c = text.charAt(i);
                if (c != lower && c != upper) continue;
                if (text.regionMatches(true, i, value, 0, value.length())
                        && (!identifier || complete(text, i, i + value.length()))) return i;
            }
            return -1;
        }

        // A sentence-final period is punctuation. A period followed by a key segment is not.
        private static boolean complete(String text, int start, int end) {
            if (start > 0 && (component(text.charAt(start - 1)) || text.charAt(start - 1) == '.')) return false;
            if (end == text.length()) return true;
            if (component(text.charAt(end))) return false;
            return text.charAt(end) != '.' || end + 1 == text.length() || !component(text.charAt(end + 1));
        }

        private static boolean component(char c) {
            return c < 128 && (Character.isLetterOrDigit(c) || "_-/\\".indexOf(c) >= 0);
        }
    }

    /** Generate only the query terms. Repeated mentions on one long page count once. */
    private static List<Term> terms(String query) {
        Set<String> unique = new LinkedHashSet<>();
        Matcher words = WORD.matcher(query);
        while (unique.size() < MAX_TERMS && words.find()) {
            String token = words.group();
            if (token.charAt(0) < 128) {
                unique.add(token.toLowerCase(Locale.ROOT));
                continue;
            }
            int[] cps = token.codePoints().toArray();
            for (int i = 0; i + 1 < cps.length && unique.size() < MAX_TERMS; i++) {
                unique.add(new String(cps, i, 2));
                if (i + 2 < cps.length && unique.size() < MAX_TERMS) unique.add(new String(cps, i, 3));
            }
        }
        return unique.stream().map(t -> new Term(t, t.charAt(0) < 128)).toList();
    }

    private static final class Candidate {
        final Key key;
        final int priority;
        final String anchor;
        final Map<Integer, Integer> overlaps = new LinkedHashMap<>();
        final Match vector;
        final int direct;
        double lexicalScore;
        int lexicalStart = -1, lexicalEnd = -1;
        int lexicalRank, denseRank;

        Candidate(Page page, Term exact, boolean literalOnly,
                  List<Term> terms, int[] frequencies, Match match) {
            key = page.key();
            var reasons = page.reasons();
            String query = exact.value();
            direct = exact.firstIn(page.body());
            boolean found = direct >= 0 || exact.firstIn(page.title()) >= 0;
            if (page.canonicalKey().equalsIgnoreCase(query) || reasons.contains("CANONICAL_KEY")
                    || reasons.contains("EXACT_CANONICAL_KEY")) {
                priority = 4; anchor = "CANONICAL_KEY";
            } else if (reasons.contains("ALIAS") || reasons.contains("EXACT_ALIAS_OR_IDENTIFIER")) {
                priority = 3; anchor = "ALIAS";
            } else if (page.title().strip().equalsIgnoreCase(query)) {
                priority = 2; anchor = "EXACT_TITLE";
            } else if (exact.identifier() && found) {
                priority = 1; anchor = "IDENTIFIER";
            } else {
                priority = 0; anchor = found ? "FULL_TEXT" : null;
            }

            if (direct >= 0) {
                lexicalStart = direct;
                lexicalEnd = direct + query.length();
            }
            for (int i = 0; i < terms.size(); i++) {
                int offset = terms.get(i).firstIn(page.body());
                if (offset >= 0 || terms.get(i).firstIn(page.title()) >= 0) {
                    overlaps.put(i, offset);
                    frequencies[i]++;
                }
            }
            double threshold = overlaps.isEmpty() ? WITHOUT_TERMS : WITH_TERMS;
            vector = !literalOnly && match != null && Double.isFinite(match.cosine())
                    && match.cosine() >= threshold && match.start() >= 0
                    && match.end() >= match.start() && match.end() <= page.body().length() ? match : null;
        }

        boolean lexical() {
            // A single incidental bigram is insufficient without semantic corroboration.
            return anchor != null || overlaps.size() >= 2 || (vector != null && !overlaps.isEmpty());
        }

        void weigh(int pages, int[] frequencies, List<Term> terms) {
            double best = -1;
            for (var overlap : overlaps.entrySet()) {
                int i = overlap.getKey();
                double idf = Math.log((1.0 + pages) / frequencies[i]);
                lexicalScore += idf;
                if (anchor == null && overlap.getValue() >= 0 && idf > best) {
                    best = idf;
                    lexicalStart = overlap.getValue();
                    lexicalEnd = lexicalStart + terms.get(i).value().length();
                }
            }
        }

        Hit hit() {
            var reasons = new ArrayList<String>();
            if (anchor != null) reasons.add(anchor);
            if (lexicalRank > 0 && !overlaps.isEmpty()) reasons.add("LEXICAL_TERMS");
            if (denseRank > 0) reasons.add("DENSE_PASSAGE");
            if (lexicalRank > 0 && denseRank > 0) reasons.add("RRF_K60");
            double rrf = (lexicalRank > 0 ? 1.0 / (K + lexicalRank) : 0)
                    + (denseRank > 0 ? 1.0 / (K + denseRank) : 0);
            long score = priority * 100_000_000L + Math.round(rrf * 1_000_000_000L);
            if (denseRank > 0 && direct < 0 && priority == 0) {
                return new Hit(key, score, List.copyOf(reasons), vector.start(), vector.end());
            }
            return new Hit(key, score, List.copyOf(reasons), lexicalStart, lexicalEnd);
        }
    }

    // Equal evidence gets equal credit. Otherwise arbitrary page UUIDs leak into the
    // reciprocal scores and can outweigh the difference between two dense matches.
    private static void rankLane(Stream<Candidate> lane, Comparator<Candidate> byEvidence,
                                 ObjIntConsumer<Candidate> assign) {
        var ordered = lane.sorted(byEvidence.thenComparing(c -> c.key, STABLE)).limit(WINDOW).toList();
        int rank = 0;
        for (int i = 0; i < ordered.size(); i++) {
            Candidate c = ordered.get(i);
            if (i == 0 || byEvidence.compare(c, ordered.get(i - 1)) != 0) rank = i + 1;
            assign.accept(c, rank);
        }
    }

    /** A standalone code or a short literal should never be expanded to similar-looking pages. */
    public static boolean literalOnly(String text) {
        String q = text.strip();
        return q.codePointCount(0, q.length()) <= 2 || IDENTIFIER.matcher(q).matches();
    }

    public static Hit literalHit(String text, Page page) {
        String q = text.strip();
        boolean identifier = IDENTIFIER.matcher(q).matches() && !LETTERS.matcher(q).matches();
        Term term = new Term(q, identifier);
        Candidate c = new Candidate(page,term,true,List.of(),new int[0],null);
        if (c.anchor == null) {
            if (!identifier && term.firstIn(page.canonicalKey()) >= 0)
                return new Hit(page.key(), 1L, List.of("CANONICAL_KEY_SUBSTRING"), -1, -1);
            return null;
        }
        c.lexicalRank = 1;
        return c.hit();
    }

    public static List<Hit> rank(String query, List<Page> pages, Map<Key, Match> scores) {
        String q = query.strip();
        if (q.isEmpty() || pages.isEmpty()) return List.of();
        boolean literalOnly = literalOnly(q);
        // Preserve substring lookup for ordinary words (Go in go.mod, HTTP in HTTP/1.1).
        boolean identifier = IDENTIFIER.matcher(q).matches() && !LETTERS.matcher(q).matches();
        Term exact = new Term(q, identifier);
        List<Term> terms = literalOnly ? List.of() : terms(q);
        int[] df = new int[terms.size()];
        var distinct = new HashMap<Key, Candidate>();
        for (var page : pages) {
            distinct.computeIfAbsent(page.key(), key ->
                    new Candidate(page, exact, literalOnly, terms, df, scores.get(key)));
        }
        for (Candidate c : distinct.values()) c.weigh(distinct.size(), df, terms);
        rankLane(distinct.values().stream().filter(Candidate::lexical),
                Comparator.comparingInt((Candidate c) -> c.priority).reversed()
                        .thenComparing(c -> c.anchor == null)
                        .thenComparing(Comparator.comparingDouble((Candidate c) -> c.lexicalScore).reversed()),
                (c, rank) -> c.lexicalRank = rank);
        rankLane(distinct.values().stream().filter(c -> c.vector != null),
                Comparator.comparingDouble((Candidate c) -> c.vector.cosine()).reversed(),
                (c, rank) -> c.denseRank = rank);
        return distinct.values().stream().filter(c -> c.lexicalRank > 0 || c.denseRank > 0)
                .map(Candidate::hit)
                .sorted(Comparator.comparingLong(Hit::score).reversed().thenComparing(Hit::key, STABLE))
                .toList();
    }
}
