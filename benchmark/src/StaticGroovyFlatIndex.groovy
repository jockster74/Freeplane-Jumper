import groovy.transform.CompileStatic
import java.util.LinkedHashSet
import java.util.Locale
import lilive.jumper.search.SearchOptions

/**
 * Prototype 3: @CompileStatic Groovy version of the Flat Columnar Index.
 * Demonstrates that keeping the codebase in Groovy with @CompileStatic + flat arrays
 * + plain indexOf + DFS bitmask propagation achieves near-Java performance.
 */
@CompileStatic
class StaticGroovyFlatIndex {

    final int size
    final String[] ids
    final int[] parentIdx
    final String[] core
    final String[] coreLower
    final String[] details
    final String[] detailsLower
    final String[] note
    final String[] noteLower
    final String[][] attrNames
    final String[][] attrNamesLower
    final String[][] attrValues
    final String[][] attrValuesLower
    private final long[] inheritedCoreMask

    StaticGroovyFlatIndex(FlatColumnarIndex src) {
        this.size = src.size
        this.ids = src.ids
        this.parentIdx = src.parentIdx
        this.core = src.core
        this.coreLower = src.coreLower
        this.details = src.details
        this.detailsLower = src.detailsLower
        this.note = src.note
        this.noteLower = src.noteLower
        this.attrNames = src.attrNames
        this.attrNamesLower = src.attrNamesLower
        this.attrValues = src.attrValues
        this.attrValuesLower = src.attrValuesLower
        this.inheritedCoreMask = new long[size]
    }

    int[] searchPlain(String pattern, SearchOptions options, int maxResults) {
        String[] rawTerms = FlatColumnarIndex.splitTerms(pattern, options)
        if (rawTerms.length == 0) {
            int n = Math.min(size, maxResults)
            int[] out = new int[n]
            for (int i = 0; i < n; i++) out[i] = i
            return out
        }

        final boolean caseSensitive = options.caseSensitive
        final boolean fromStart = options.fromStart
        final boolean transversal = options.transversal
        final boolean useDetails = options.useDetails
        final boolean useNote = options.useNote
        final boolean useAttrName = options.useAttributesName
        final boolean useAttrVal = options.useAttributesValue

        final int numTerms = rawTerms.length
        final String[] terms = new String[numTerms]
        for (int t = 0; t < numTerms; t++) {
            terms[t] = caseSensitive ? rawTerms[t] : rawTerms[t].toLowerCase(Locale.ROOT)
        }

        final String[] coreArr = caseSensitive ? this.core : this.coreLower
        final String[] detailsArr = caseSensitive ? this.details : this.detailsLower
        final String[] noteArr = caseSensitive ? this.note : this.noteLower
        final String[][] namesArr = caseSensitive ? this.attrNames : this.attrNamesLower
        final String[][] valuesArr = caseSensitive ? this.attrValues : this.attrValuesLower
        final int[] parents = this.parentIdx
        final long[] inherited = this.inheritedCoreMask

        final long allMask = (1L << numTerms) - 1L
        final int[] results = new int[maxResults]
        int count = 0

        if (numTerms == 1) {
            final String term = terms[0]
            for (int i = 0; i < size; i++) {
                if (matchesSingle(i, term, fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i
                    if (count == maxResults) break
                }
            }
            return trim(results, count)
        }

        if (!transversal) {
            for (int i = 0; i < size; i++) {
                boolean ok = true
                for (int t = 0; t < numTerms; t++) {
                    if (!matchesSingle(i, terms[t], fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                            useDetails, useNote, useAttrName, useAttrVal)) {
                        ok = false
                        break
                    }
                }
                if (ok) {
                    results[count++] = i
                    if (count == maxResults) break
                }
            }
            return trim(results, count)
        }

        final boolean hasOtherFields = useDetails || useNote || useAttrName || useAttrVal
        for (int i = 0; i < size; i++) {
            final int p = parents[i]
            final long ancMask = (p <= 0) ? 0L : inherited[p]

            final String cStr = coreArr[i]
            long coreMask = 0L
            if (cStr != null && !cStr.isEmpty()) {
                for (int t = 0; t < numTerms; t++) {
                    if (contains(cStr, terms[t], fromStart)) {
                        coreMask |= (1L << t)
                    }
                }
            }
            inherited[i] = (i == 0) ? 0L : (ancMask | coreMask)

            if (coreMask != 0L && (coreMask | ancMask) == allMask) {
                results[count++] = i
                if (count == maxResults) break
                continue
            }
            if (!hasOtherFields) continue

            final long missing = allMask & ~(coreMask | ancMask)
            if (missing == 0L) {
                if (matchesAnyOtherField(i, terms, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i
                    if (count == maxResults) break
                }
            } else {
                if (matchesMissingOtherFields(i, terms, missing, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i
                    if (count == maxResults) break
                }
            }
        }
        return trim(results, count)
    }

    private static boolean contains(String haystack, String needle, boolean fromStart) {
        return fromStart ? haystack.startsWith(needle) : haystack.indexOf(needle) >= 0
    }

    private static boolean matchesSingle(
            int i, String term, boolean fromStart,
            String[] coreArr, String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        String c = coreArr[i]
        if (c != null && contains(c, term, fromStart)) return true
        if (useDetails) {
            String d = detailsArr[i]
            if (d != null && contains(d, term, fromStart)) return true
        }
        if (useNote) {
            String n = noteArr[i]
            if (n != null && contains(n, term, fromStart)) return true
        }
        if (useAttrName) {
            String[] ns = namesArr[i]
            if (ns != null) {
                for (int a = 0; a < ns.length; a++) {
                    if (contains(ns[a], term, fromStart)) return true
                }
            }
        }
        if (useAttrVal) {
            String[] vs = valuesArr[i]
            if (vs != null) {
                for (int a = 0; a < vs.length; a++) {
                    if (contains(vs[a], term, fromStart)) return true
                }
            }
        }
        return false
    }

    private static boolean matchesAnyOtherField(
            int i, String[] terms, boolean fromStart,
            String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        if (useDetails) {
            String d = detailsArr[i]
            if (d != null) {
                for (int t = 0; t < terms.length; t++) if (contains(d, terms[t], fromStart)) return true
            }
        }
        if (useNote) {
            String n = noteArr[i]
            if (n != null) {
                for (int t = 0; t < terms.length; t++) if (contains(n, terms[t], fromStart)) return true
            }
        }
        if (useAttrName) {
            String[] ns = namesArr[i]
            if (ns != null) {
                for (int a = 0; a < ns.length; a++) {
                    for (int t = 0; t < terms.length; t++) if (contains(ns[a], terms[t], fromStart)) return true
                }
            }
        }
        if (useAttrVal) {
            String[] vs = valuesArr[i]
            if (vs != null) {
                for (int a = 0; a < vs.length; a++) {
                    for (int t = 0; t < terms.length; t++) if (contains(vs[a], terms[t], fromStart)) return true
                }
            }
        }
        return false
    }

    private static boolean matchesMissingOtherFields(
            int i, String[] terms, long missing, boolean fromStart,
            String[] detailsArr, String[] noteArr,
            String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        final String d = useDetails ? detailsArr[i] : null
        final String n = useNote ? noteArr[i] : null
        final String[] ns = useAttrName ? namesArr[i] : null
        final String[] vs = useAttrVal ? valuesArr[i] : null

        for (int t = 0; t < terms.length; t++) {
            if ((missing & (1L << t)) == 0L) continue
            final String term = terms[t]
            boolean found = false
            if (d != null && contains(d, term, fromStart)) {
                found = true
            } else if (n != null && contains(n, term, fromStart)) {
                found = true
            } else {
                if (ns != null) {
                    for (int a = 0; a < ns.length; a++) {
                        if (contains(ns[a], term, fromStart)) {
                            found = true
                            break
                        }
                    }
                }
                if (!found && vs != null) {
                    for (int a = 0; a < vs.length; a++) {
                        if (contains(vs[a], term, fromStart)) {
                            found = true
                            break
                        }
                    }
                }
            }
            if (!found) return false
        }
        return true
    }

    private static int[] trim(int[] arr, int len) {
        if (len == arr.length) return arr
        int[] out = new int[len]
        System.arraycopy(arr, 0, out, 0, len)
        return out
    }
}
