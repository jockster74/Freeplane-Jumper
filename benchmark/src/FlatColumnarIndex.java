import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import lilive.jumper.search.SearchOptions;

/**
 * Prototype 1: Pure Java Flat Columnar Index.
 *
 * Key optimizations over original Jumper:
 * - Parallel flat arrays in DFS pre-order (cache-friendly, no pointer chasing).
 * - Pre-lowercased strings for allocation-free SIMD-intrinsified String.indexOf().
 * - Zero per-node heap allocations during search (no CoreMatch/FullMatch/Matcher objects).
 * - Transversal search via 64-bit long bitmask propagation in DFS pre-order (O(1) per node).
 * - Aggressive short-circuiting: skips details/notes/attributes whenever core + ancestors suffice,
 *   and exits early on first missing term in non-transversal mode.
 * - Optional fast single-pass HTML stripper bypassing Freeplane's heavy HtmlUtils.htmlToPlain.
 */
public final class FlatColumnarIndex {

    public final int size;
    public final String[] ids;
    public final int[] parentIdx;
    public final int[] subtreeEnd; // Inclusive DFS end index of subtree rooted at i

    public final String[] core;
    public final String[] coreLower;

    public final String[] details;
    public final String[] detailsLower;

    public final String[] note;
    public final String[] noteLower;

    public final String[][] attrNames;
    public final String[][] attrNamesLower;
    public final String[][] attrValues;
    public final String[][] attrValuesLower;

    // Reusable scratch buffer for transversal search bitmasks (single-threaded per search)
    private final long[] inheritedCoreMask;

    private FlatColumnarIndex(int size) {
        this.size = size;
        this.ids = new String[size];
        this.parentIdx = new int[size];
        this.subtreeEnd = new int[size];
        this.core = new String[size];
        this.coreLower = new String[size];
        this.details = new String[size];
        this.detailsLower = new String[size];
        this.note = new String[size];
        this.noteLower = new String[size];
        this.attrNames = new String[size][];
        this.attrNamesLower = new String[size][];
        this.attrValues = new String[size][];
        this.attrValuesLower = new String[size][];
        this.inheritedCoreMask = new long[size];
    }

    public static FlatColumnarIndex build(MapLoader.RawNode root, boolean useFastHtml) {
        int total = MapLoader.countNodes(root);
        FlatColumnarIndex idx = new FlatColumnarIndex(total);
        int[] cursor = new int[]{0};
        fill(idx, root, -1, cursor, useFastHtml);
        return idx;
    }

    private static void fill(FlatColumnarIndex idx, MapLoader.RawNode node, int parent, int[] cursor, boolean useFastHtml) {
        int i = cursor[0]++;
        idx.ids[i] = node.id;
        idx.parentIdx[i] = parent;

        String c = normalize(node.rawText, useFastHtml);
        idx.core[i] = c;
        idx.coreLower[i] = c.toLowerCase(Locale.ROOT);

        if (node.rawDetails != null) {
            String d = normalize(node.rawDetails, useFastHtml);
            idx.details[i] = d;
            idx.detailsLower[i] = d.toLowerCase(Locale.ROOT);
        }
        if (node.rawNote != null) {
            String n = normalize(node.rawNote, useFastHtml);
            idx.note[i] = n;
            idx.noteLower[i] = n.toLowerCase(Locale.ROOT);
        }
        if (node.attrNames != null && !node.attrNames.isEmpty()) {
            int k = node.attrNames.size();
            String[] ns = new String[k];
            String[] nl = new String[k];
            String[] vs = new String[k];
            String[] vl = new String[k];
            for (int a = 0; a < k; a++) {
                String an = node.attrNames.get(a);
                String av = node.attrValues.get(a);
                if (av.indexOf('\n') >= 0) av = av.replace('\n', ' ');
                ns[a] = an;
                nl[a] = an.toLowerCase(Locale.ROOT);
                vs[a] = av;
                vl[a] = av.toLowerCase(Locale.ROOT);
            }
            idx.attrNames[i] = ns;
            idx.attrNamesLower[i] = nl;
            idx.attrValues[i] = vs;
            idx.attrValuesLower[i] = vl;
        }

        for (MapLoader.RawNode child : node.children) {
            fill(idx, child, i, cursor, useFastHtml);
        }
        idx.subtreeEnd[i] = cursor[0] - 1;
    }

    private static String normalize(String raw, boolean useFastHtml) {
        if (raw == null || raw.isEmpty()) return "";
        if (useFastHtml) {
            return MapLoader.fastHtmlToPlain(raw);
        }
        String plain = MapLoader.freeplaneHtmlToPlain(raw);
        return plain.indexOf('\n') >= 0 ? plain.replace('\n', ' ') : plain;
    }

    /**
     * Split query identically to Jumper's Filter.splitPattern().
     */
    public static String[] splitTerms(String pattern, SearchOptions options) {
        if (pattern == null) return new String[0];
        String trimmed = pattern.trim();
        if (trimmed.isEmpty()) return new String[0];
        if ((options.getSplitPattern() && !options.getFromStart()) || options.getTransversal()) {
            String[] raw = trimmed.split("\\s+");
            LinkedHashSet<String> set = new LinkedHashSet<>(raw.length * 2);
            for (String s : raw) {
                if (!s.isEmpty()) set.add(s);
            }
            return set.toArray(new String[0]);
        }
        return new String[]{trimmed};
    }

    /**
     * Execute search matching exact Jumper semantics, returning matching node indices (up to maxResults).
     */
    public int[] search(String pattern, SearchOptions options, int maxResults) {
        String[] terms = splitTerms(pattern, options);
        if (terms.length == 0) {
            int n = Math.min(size, maxResults);
            int[] out = new int[n];
            for (int i = 0; i < n; i++) out[i] = i;
            return out;
        }
        if (options.getUseRegex() || terms.length > 63) {
            return searchRegex(terms, options, maxResults);
        }
        return searchPlain(terms, options, maxResults);
    }

    private int[] searchPlain(String[] rawTerms, SearchOptions options, int maxResults) {
        final boolean caseSensitive = options.getCaseSensitive();
        final boolean fromStart = options.getFromStart();
        final boolean transversal = options.getTransversal();
        final boolean useDetails = options.getUseDetails();
        final boolean useNote = options.getUseNote();
        final boolean useAttrName = options.getUseAttributesName();
        final boolean useAttrVal = options.getUseAttributesValue();

        final int numTerms = rawTerms.length;
        final String[] terms = new String[numTerms];
        for (int t = 0; t < numTerms; t++) {
            terms[t] = caseSensitive ? rawTerms[t] : rawTerms[t].toLowerCase(Locale.ROOT);
        }

        final String[] coreArr = caseSensitive ? this.core : this.coreLower;
        final String[] detailsArr = caseSensitive ? this.details : this.detailsLower;
        final String[] noteArr = caseSensitive ? this.note : this.noteLower;
        final String[][] namesArr = caseSensitive ? this.attrNames : this.attrNamesLower;
        final String[][] valuesArr = caseSensitive ? this.attrValues : this.attrValuesLower;
        final int[] parents = this.parentIdx;
        final long[] inherited = this.inheritedCoreMask;

        final long allMask = (1L << numTerms) - 1L;
        final int[] results = new int[maxResults];
        int count = 0;

        // Fast specialized path for single-term plain search (no transversal needed because self must match >=1 term)
        if (numTerms == 1) {
            final String term = terms[0];
            for (int i = 0; i < size; i++) {
                if (matchesSingle(i, term, fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            }
            return trim(results, count);
        }

        if (!transversal) {
            for (int i = 0; i < size; i++) {
                if (matchesAllNonTransversal(i, terms, fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            }
            return trim(results, count);
        }

        // Transversal multi-term search with O(1) DFS bitmask propagation.
        // Matches Jumper's exact stackSearch rule:
        // - Non-root ancestors (p > 0) contribute ONLY their core matches.
        // - Candidate node i must match at least 1 term itself (selfMask != 0)
        //   AND (selfMask | ancMask) == allMask.
        final boolean hasOtherFields = useDetails || useNote || useAttrName || useAttrVal;

        for (int i = 0; i < size; i++) {
            final int p = parents[i];
            final long ancMask = (p <= 0) ? 0L : inherited[p];

            // Compute core matches for node i (always needed for descendants & self)
            final String cStr = coreArr[i];
            long coreMask = 0L;
            if (cStr != null && !cStr.isEmpty()) {
                for (int t = 0; t < numTerms; t++) {
                    if (contains(cStr, terms[t], fromStart)) {
                        coreMask |= (1L << t);
                    }
                }
            }
            inherited[i] = (i == 0) ? 0L : (ancMask | coreMask);

            // Fast check 1: core alone satisfies all missing terms (and self matched >= 1)
            if (coreMask != 0L && (coreMask | ancMask) == allMask) {
                results[count++] = i;
                if (count == maxResults) break;
                continue;
            }

            if (!hasOtherFields) {
                continue;
            }

            // Compute which terms are still missing (or if ancMask == allMask and coreMask == 0, we need ANY 1 self match)
            final long missing = allMask & ~(coreMask | ancMask);
            if (missing == 0L) {
                // ancMask already has all terms, coreMask == 0 -> need any single term in other fields
                if (matchesAnyOtherField(i, terms, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            } else {
                // Need every bit in 'missing' to match in other fields (short-circuit on first missing term)
                if (matchesMissingOtherFields(i, terms, missing, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            }
        }
        return trim(results, count);
    }

    private int[] searchRegex(String[] rawTerms, SearchOptions options, int maxResults) {
        final boolean caseSensitive = options.getCaseSensitive();
        final boolean fromStart = options.getFromStart();
        final boolean transversal = options.getTransversal();
        final boolean useDetails = options.getUseDetails();
        final boolean useNote = options.getUseNote();
        final boolean useAttrName = options.getUseAttributesName();
        final boolean useAttrVal = options.getUseAttributesValue();

        ArrayList<Pattern> compiled = new ArrayList<>(rawTerms.length);
        for (String term : rawTerms) {
            String exp = fromStart ? ("^" + term) : term;
            if (!caseSensitive) exp = "(?i)" + exp;
            try {
                compiled.add(Pattern.compile(exp));
            } catch (PatternSyntaxException ignored) {
            }
        }
        if (compiled.isEmpty()) {
            int n = Math.min(size, maxResults);
            int[] out = new int[n];
            for (int i = 0; i < n; i++) out[i] = i;
            return out;
        }

        final int numTerms = compiled.size();
        // Reuse a single Matcher per pattern via matcher.reset(str) -> ZERO Matcher allocations per node!
        final Matcher[] matchers = new Matcher[numTerms];
        for (int t = 0; t < numTerms; t++) {
            matchers[t] = compiled.get(t).matcher("");
        }

        final long allMask = (1L << numTerms) - 1L;
        final int[] results = new int[maxResults];
        int count = 0;
        final boolean hasOtherFields = useDetails || useNote || useAttrName || useAttrVal;

        for (int i = 0; i < size; i++) {
            final int p = parentIdx[i];
            final long ancMask = (transversal && p > 0) ? inheritedCoreMask[p] : 0L;

            long coreMask = 0L;
            String cStr = core[i];
            if (cStr != null && !cStr.isEmpty()) {
                for (int t = 0; t < numTerms; t++) {
                    if (regexFindNonEmpty(matchers[t], cStr)) {
                        coreMask |= (1L << t);
                    }
                }
            }
            if (transversal) {
                inheritedCoreMask[i] = (i == 0) ? 0L : (ancMask | coreMask);
            }

            if (coreMask != 0L && (coreMask | ancMask) == allMask) {
                results[count++] = i;
                if (count == maxResults) break;
                continue;
            }
            if (!hasOtherFields) continue;

            long missing = allMask & ~(coreMask | ancMask);
            if (missing == 0L) {
                // ancMask had all terms, coreMask == 0 -> need any match in other fields
                boolean any = false;
                for (int t = 0; t < numTerms; t++) {
                    if (regexMatchOtherField(i, matchers[t], useDetails, useNote, useAttrName, useAttrVal)) {
                        any = true;
                        break;
                    }
                }
                if (any) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            } else {
                boolean ok = true;
                for (int t = 0; t < numTerms; t++) {
                    if ((missing & (1L << t)) != 0L) {
                        if (!regexMatchOtherField(i, matchers[t], useDetails, useNote, useAttrName, useAttrVal)) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok) {
                    results[count++] = i;
                    if (count == maxResults) break;
                }
            }
        }
        return trim(results, count);
    }

    private static boolean regexFindNonEmpty(Matcher m, String text) {
        m.reset(text);
        return m.find() && m.end() > m.start();
    }

    private boolean regexMatchOtherField(int i, Matcher m, boolean useDetails, boolean useNote,
                                         boolean useAttrName, boolean useAttrVal) {
        if (useDetails) {
            String d = details[i];
            if (d != null && regexFindNonEmpty(m, d)) return true;
        }
        if (useNote) {
            String n = note[i];
            if (n != null && regexFindNonEmpty(m, n)) return true;
        }
        if (useAttrName) {
            String[] ns = attrNames[i];
            if (ns != null) {
                for (String an : ns) {
                    if (regexFindNonEmpty(m, an)) return true;
                }
            }
        }
        if (useAttrVal) {
            String[] vs = attrValues[i];
            if (vs != null) {
                for (String av : vs) {
                    if (regexFindNonEmpty(m, av)) return true;
                }
            }
        }
        return false;
    }

    public boolean matchesNodeOtherOrCore(int i, String termLower, boolean fromStart,
                                          boolean useDetails, boolean useNote,
                                          boolean useAttrName, boolean useAttrVal) {
        return matchesSingle(i, termLower, fromStart, coreLower, detailsLower, noteLower,
                attrNamesLower, attrValuesLower, useDetails, useNote, useAttrName, useAttrVal);
    }

    public boolean matchesNodeCoreLower(int i, String termLower, boolean fromStart) {
        String c = coreLower[i];
        return c != null && contains(c, termLower, fromStart);
    }

    private static boolean contains(String haystack, String needle, boolean fromStart) {
        return fromStart ? haystack.startsWith(needle) : haystack.indexOf(needle) >= 0;
    }

    private static boolean matchesSingle(
            int i, String term, boolean fromStart,
            String[] coreArr, String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        String c = coreArr[i];
        if (c != null && contains(c, term, fromStart)) return true;
        if (useDetails) {
            String d = detailsArr[i];
            if (d != null && contains(d, term, fromStart)) return true;
        }
        if (useNote) {
            String n = noteArr[i];
            if (n != null && contains(n, term, fromStart)) return true;
        }
        if (useAttrName) {
            String[] ns = namesArr[i];
            if (ns != null) {
                for (String an : ns) {
                    if (contains(an, term, fromStart)) return true;
                }
            }
        }
        if (useAttrVal) {
            String[] vs = valuesArr[i];
            if (vs != null) {
                for (String av : vs) {
                    if (contains(av, term, fromStart)) return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesAllNonTransversal(
            int i, String[] terms, boolean fromStart,
            String[] coreArr, String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        for (int t = 0; t < terms.length; t++) {
            if (!matchesSingle(i, terms[t], fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                    useDetails, useNote, useAttrName, useAttrVal)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAnyOtherField(
            int i, String[] terms, boolean fromStart,
            String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        if (useDetails) {
            String d = detailsArr[i];
            if (d != null) {
                for (String term : terms) if (contains(d, term, fromStart)) return true;
            }
        }
        if (useNote) {
            String n = noteArr[i];
            if (n != null) {
                for (String term : terms) if (contains(n, term, fromStart)) return true;
            }
        }
        if (useAttrName) {
            String[] ns = namesArr[i];
            if (ns != null) {
                for (String an : ns) {
                    for (String term : terms) if (contains(an, term, fromStart)) return true;
                }
            }
        }
        if (useAttrVal) {
            String[] vs = valuesArr[i];
            if (vs != null) {
                for (String av : vs) {
                    for (String term : terms) if (contains(av, term, fromStart)) return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesMissingOtherFields(
            int i, String[] terms, long missing, boolean fromStart,
            String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        final String d = useDetails ? detailsArr[i] : null;
        final String n = useNote ? noteArr[i] : null;
        final String[] ns = useAttrName ? namesArr[i] : null;
        final String[] vs = useAttrVal ? valuesArr[i] : null;

        for (int t = 0; t < terms.length; t++) {
            if ((missing & (1L << t)) == 0L) continue;
            final String term = terms[t];
            boolean found = false;
            if (d != null && contains(d, term, fromStart)) {
                found = true;
            } else if (n != null && contains(n, term, fromStart)) {
                found = true;
            } else {
                if (ns != null) {
                    for (String an : ns) {
                        if (contains(an, term, fromStart)) {
                            found = true;
                            break;
                        }
                    }
                }
                if (!found && vs != null) {
                    for (String av : vs) {
                        if (contains(av, term, fromStart)) {
                            found = true;
                            break;
                        }
                    }
                }
            }
            if (!found) return false;
        }
        return true;
    }

    private static int[] trim(int[] arr, int len) {
        if (len == arr.length) return arr;
        int[] out = new int[len];
        System.arraycopy(arr, 0, out, 0, len);
        return out;
    }

    public List<String> toIds(int[] indices) {
        ArrayList<String> out = new ArrayList<>(indices.length);
        for (int idx : indices) out.add(ids[idx]);
        return out;
    }
}
