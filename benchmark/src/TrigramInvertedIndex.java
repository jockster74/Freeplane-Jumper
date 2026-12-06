import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Locale;
import lilive.jumper.search.SearchOptions;

/**
 * Prototype 2: Trigram Inverted Index layered over FlatColumnarIndex.
 *
 * Maps 3-char lowercase trigrams to compact sorted int[] posting lists:
 * - corePostings: nodes whose core text contains the trigram
 * - fullPostings: nodes whose core/details/note/attributes contain the trigram
 *
 * Uses sorted posting-list intersection + Euler-tour subtree ranges (i..subtreeEnd[i])
 * for sub-millisecond plain-text search (both transversal and non-transversal) on huge maps.
 * Falls back cleanly to FlatColumnarIndex for regex, case-sensitive, or <3-char terms.
 */
public final class TrigramInvertedIndex {

    private static final int[] EMPTY = new int[0];

    private final FlatColumnarIndex flat;
    private final HashMap<Integer, int[]> corePostings;
    private final HashMap<Integer, int[]> fullPostings;

    private TrigramInvertedIndex(FlatColumnarIndex flat,
                                 HashMap<Integer, int[]> corePostings,
                                 HashMap<Integer, int[]> fullPostings) {
        this.flat = flat;
        this.corePostings = corePostings;
        this.fullPostings = fullPostings;
    }

    private static final class IntBuilder {
        int[] data = new int[4];
        int size = 0;

        void addUniqueSorted(int docId) {
            if (size > 0 && data[size - 1] == docId) return;
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = docId;
        }

        int[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    public static TrigramInvertedIndex build(FlatColumnarIndex flat) {
        HashMap<Integer, IntBuilder> coreMap = new HashMap<>(32768);
        HashMap<Integer, IntBuilder> fullMap = new HashMap<>(65536);

        for (int i = 0; i < flat.size; i++) {
            indexString(flat.coreLower[i], i, coreMap);
            indexString(flat.coreLower[i], i, fullMap);
            if (flat.detailsLower[i] != null) indexString(flat.detailsLower[i], i, fullMap);
            if (flat.noteLower[i] != null) indexString(flat.noteLower[i], i, fullMap);
            if (flat.attrNamesLower[i] != null) {
                for (String s : flat.attrNamesLower[i]) indexString(s, i, fullMap);
            }
            if (flat.attrValuesLower[i] != null) {
                for (String s : flat.attrValuesLower[i]) indexString(s, i, fullMap);
            }
        }

        HashMap<Integer, int[]> corePost = new HashMap<>(coreMap.size() * 2);
        for (HashMap.Entry<Integer, IntBuilder> e : coreMap.entrySet()) {
            corePost.put(e.getKey(), e.getValue().toArray());
        }
        HashMap<Integer, int[]> fullPost = new HashMap<>(fullMap.size() * 2);
        for (HashMap.Entry<Integer, IntBuilder> e : fullMap.entrySet()) {
            fullPost.put(e.getKey(), e.getValue().toArray());
        }
        return new TrigramInvertedIndex(flat, corePost, fullPost);
    }

    private static void indexString(String s, int docId, HashMap<Integer, IntBuilder> map) {
        if (s == null) return;
        int len = s.length();
        if (len < 3) return;
        for (int p = 0; p <= len - 3; p++) {
            int key = trigramKey(s.charAt(p), s.charAt(p + 1), s.charAt(p + 2));
            IntBuilder b = map.get(key);
            if (b == null) {
                b = new IntBuilder();
                map.put(key, b);
            }
            b.addUniqueSorted(docId);
        }
    }

    private static int trigramKey(char c0, char c1, char c2) {
        return ((c0 & 0x3FF) << 20) | ((c1 & 0x3FF) << 10) | (c2 & 0x3FF);
    }

    public int[] search(String pattern, SearchOptions options, int maxResults) {
        String[] rawTerms = FlatColumnarIndex.splitTerms(pattern, options);
        if (rawTerms.length == 0 || options.getUseRegex() || options.getCaseSensitive()) {
            return flat.search(pattern, options, maxResults);
        }
        // Require every term to be >= 3 chars for trigram index; otherwise fall back to flat scan
        String[] terms = new String[rawTerms.length];
        for (int t = 0; t < rawTerms.length; t++) {
            terms[t] = rawTerms[t].toLowerCase(Locale.ROOT);
            if (terms[t].length() < 3) {
                return flat.search(pattern, options, maxResults);
            }
        }

        final boolean fromStart = options.getFromStart();
        final boolean transversal = options.getTransversal();
        final boolean useDetails = options.getUseDetails();
        final boolean useNote = options.getUseNote();
        final boolean useAttrName = options.getUseAttributesName();
        final boolean useAttrVal = options.getUseAttributesValue();
        final boolean coreOnly = !useDetails && !useNote && !useAttrName && !useAttrVal;
        final HashMap<Integer, int[]> fieldIndex = coreOnly ? corePostings : fullPostings;

        // Single-term search (transversal behaves identically to non-transversal for 1 term)
        if (terms.length == 1) {
            int[] cands = lookupTermCandidates(terms[0], fieldIndex);
            int[] out = new int[Math.min(cands.length, maxResults)];
            int count = 0;
            for (int doc : cands) {
                if (flat.matchesNodeOtherOrCore(doc, terms[0], fromStart, useDetails, useNote, useAttrName, useAttrVal)) {
                    out[count++] = doc;
                    if (count == maxResults) break;
                }
            }
            return count == out.length ? out : Arrays.copyOf(out, count);
        }

        // Non-transversal multi-term: intersect candidate lists across all terms, then verify
        if (!transversal) {
            int[][] lists = new int[terms.length][];
            for (int t = 0; t < terms.length; t++) {
                lists[t] = lookupTermCandidates(terms[t], fieldIndex);
                if (lists[t].length == 0) return EMPTY;
            }
            int[] cands = intersectAll(lists);
            int[] out = new int[Math.min(cands.length, maxResults)];
            int count = 0;
            for (int doc : cands) {
                boolean ok = true;
                for (int t = 0; t < terms.length; t++) {
                    if (!flat.matchesNodeOtherOrCore(doc, terms[t], fromStart, useDetails, useNote, useAttrName, useAttrVal)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    out[count++] = doc;
                    if (count == maxResults) break;
                }
            }
            return count == out.length ? out : Arrays.copyOf(out, count);
        }

        // Transversal multi-term search:
        // For each term t:
        //   - selfHits[t] = nodes matching term t in any enabled field
        //   - coreHits[t] = non-root nodes matching term t in core (their subtrees inherit term t!)
        // A node v matches iff:
        //   (v is in union_t selfHits[t]) AND (for every t, v is in selfHits[t] OR inside subtree of some u in coreHits[t]).
        // Compute per-term bitset of covered nodes (self OR descendant of coreHit), intersect them,
        // and intersect with the union of selfHits!
        int numTerms = terms.length;
        BitSet anySelf = new BitSet(flat.size);
        BitSet[] covered = new BitSet[numTerms];

        for (int t = 0; t < numTerms; t++) {
            String term = terms[t];
            BitSet cov = new BitSet(flat.size);

            // 1. Self matches (all enabled fields)
            int[] selfCands = lookupTermCandidates(term, fieldIndex);
            for (int doc : selfCands) {
                if (flat.matchesNodeOtherOrCore(doc, term, fromStart, useDetails, useNote, useAttrName, useAttrVal)) {
                    anySelf.set(doc);
                    cov.set(doc);
                    // If it also matched core and isn't root, its entire subtree inherits this term
                    if (doc > 0 && flat.matchesNodeCoreLower(doc, term, fromStart)) {
                        int end = flat.subtreeEnd[doc];
                        if (end > doc) {
                            cov.set(doc + 1, end + 1);
                        }
                    }
                }
            }
            if (cov.isEmpty()) return EMPTY;
            covered[t] = cov;
        }

        // Intersect anySelf with every term's covered BitSet
        BitSet result = anySelf;
        for (int t = 0; t < numTerms; t++) {
            result.and(covered[t]);
            if (result.isEmpty()) return EMPTY;
        }

        int[] out = new int[Math.min(result.cardinality(), maxResults)];
        int count = 0;
        for (int doc = result.nextSetBit(0); doc >= 0; doc = result.nextSetBit(doc + 1)) {
            out[count++] = doc;
            if (count == maxResults) break;
        }
        return count == out.length ? out : Arrays.copyOf(out, count);
    }

    private int[] lookupTermCandidates(String term, HashMap<Integer, int[]> index) {
        int len = term.length();
        int numTrigrams = len - 2;
        int[][] lists = new int[numTrigrams][];
        for (int p = 0; p < numTrigrams; p++) {
            int key = trigramKey(term.charAt(p), term.charAt(p + 1), term.charAt(p + 2));
            int[] post = index.get(key);
            if (post == null || post.length == 0) return EMPTY;
            lists[p] = post;
        }
        return intersectAll(lists);
    }

    private static int[] intersectAll(int[][] lists) {
        if (lists.length == 1) return lists[0];
        // Sort by ascending length so we intersect smallest lists first
        Arrays.sort(lists, (a, b) -> Integer.compare(a.length, b.length));
        int[] cur = lists[0];
        for (int i = 1; i < lists.length; i++) {
            cur = intersectTwo(cur, lists[i]);
            if (cur.length == 0) return EMPTY;
        }
        return cur;
    }

    private static int[] intersectTwo(int[] a, int[] b) {
        // Ensure a is the smaller array
        if (a.length > b.length) {
            int[] tmp = a; a = b; b = tmp;
        }
        int[] out = new int[a.length];
        int k = 0;
        if (b.length > a.length * 8) {
            // Galloping / binary search when sizes are skewed
            int lo = 0;
            for (int v : a) {
                int pos = Arrays.binarySearch(b, lo, b.length, v);
                if (pos >= 0) {
                    out[k++] = v;
                    lo = pos + 1;
                } else {
                    lo = -(pos + 1);
                    if (lo >= b.length) break;
                }
            }
        } else {
            // Two-pointer linear merge
            int i = 0, j = 0;
            while (i < a.length && j < b.length) {
                int va = a[i], vb = b[j];
                if (va == vb) {
                    out[k++] = va;
                    i++; j++;
                } else if (va < vb) {
                    i++;
                } else {
                    j++;
                }
            }
        }
        return k == out.length ? out : Arrays.copyOf(out, k);
    }
}
