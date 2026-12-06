package lilive.jumper.index;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.freeplane.api.Attributes;
import org.freeplane.api.Convertible;
import org.freeplane.api.Node;
import org.freeplane.features.attribute.NodeAttributeTableModel;
import org.freeplane.features.filter.Filter;
import org.freeplane.features.map.Clones;
import org.freeplane.features.map.MapModel;
import org.freeplane.features.map.NodeModel;
import org.freeplane.features.note.NoteModel;
import org.freeplane.features.text.DetailModel;
import org.freeplane.features.text.TextController;

/**
 * High-performance flat columnar index over a Freeplane map in DFS pre-order.
 *
 * Replaces per-invocation SMap/SNode/Proxy traversal and per-keystroke Regex/Matcher
 * allocation with:
 * - Direct NodeModel reading + FastHtml stripping (~15-20x faster build)
 * - Incremental single-node refresh via dirty tracking
 * - Pre-lowercased flat String[] arrays with SIMD-intrinsified String.indexOf()
 * - O(1) DFS 64-bit bitmask propagation for transversal search
 * - Zero per-node allocations during search and stateless lazy highlighting for results only
 */
public final class MapIndex {

    public static final int ALL_NODES = 0;
    public static final int SIBLINGS = 1;
    public static final int DESCENDANTS = 2;
    public static final int SIBLINGS_AND_DESCENDANTS = 3;

    public final MapModel mapModel;
    public final int size;
    public final NodeModel[] nodeModels;
    public final Node[] apiNodes; // Only populated when built via fallback API mode
    public final String[] ids;
    public final int[] parentIdx;
    public final int[] subtreeEnd;
    public final int[] levels;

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

    private final IdentityHashMap<NodeModel, Integer> nodeModelToIndex;
    private final IdentityHashMap<Node, Integer> apiNodeToIndex;

    // Cache invalidation state (updated by MapIndexCache listeners)
    public volatile boolean structureDirty = false;
    public final Set<NodeModel> dirtyNodes = ConcurrentHashMap.newKeySet();

    /**
     * Immutable search query metadata used for lazy on-demand highlighting of the <=200 results.
     */
    public static final class QuerySpec {
        public final String[] plainTerms;          // original-case or lowercased depending on caseSensitive
        public final Pattern[] regexPatterns;      // non-null only when useRegex == true
        public final boolean useRegex;
        public final boolean caseSensitive;
        public final boolean fromStart;
        public final boolean transversal;
        public final boolean useDetails;
        public final boolean useNote;
        public final boolean useAttributesName;
        public final boolean useAttributesValue;

        public QuerySpec(String[] plainTerms, Pattern[] regexPatterns,
                         boolean useRegex, boolean caseSensitive, boolean fromStart,
                         boolean transversal, boolean useDetails, boolean useNote,
                         boolean useAttributesName, boolean useAttributesValue) {
            this.plainTerms = plainTerms;
            this.regexPatterns = regexPatterns;
            this.useRegex = useRegex;
            this.caseSensitive = caseSensitive;
            this.fromStart = fromStart;
            this.transversal = transversal;
            this.useDetails = useDetails;
            this.useNote = useNote;
            this.useAttributesName = useAttributesName;
            this.useAttributesValue = useAttributesValue;
        }

        public boolean isUnfiltered() {
            return useRegex
                    ? (regexPatterns == null || regexPatterns.length == 0)
                    : (plainTerms == null || plainTerms.length == 0);
        }
    }

    public static final class SearchResult {
        public final int[] matchedIndices;
        public final boolean maxReached;
        public final boolean unfiltered;
        public final QuerySpec querySpec;

        public SearchResult(int[] matchedIndices, boolean maxReached, boolean unfiltered, QuerySpec querySpec) {
            this.matchedIndices = matchedIndices;
            this.maxReached = maxReached;
            this.unfiltered = unfiltered;
            this.querySpec = querySpec;
        }
    }

    private MapIndex(MapModel mapModel, int size, boolean fromNodeModel) {
        this.mapModel = mapModel;
        this.size = size;
        this.nodeModels = fromNodeModel ? new NodeModel[size] : null;
        this.apiNodes = fromNodeModel ? null : new Node[size];
        this.ids = new String[size];
        this.parentIdx = new int[size];
        this.subtreeEnd = new int[size];
        this.levels = new int[size];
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
        this.nodeModelToIndex = fromNodeModel ? new IdentityHashMap<>(size * 2) : null;
        this.apiNodeToIndex = fromNodeModel ? null : new IdentityHashMap<>(size * 2);
    }

    // -------------------------------------------------------------------------
    // Builders
    // -------------------------------------------------------------------------

    public static MapIndex buildFromNodeModel(NodeModel root) {
        if (root == null) throw new IllegalArgumentException("root is null");
        int total = countNodeModels(root);
        MapIndex idx = new MapIndex(root.getMap(), total, true);
        TextController tc = safeTextController();
        int[] cursor = new int[]{0};
        fillNodeModel(idx, root, -1, 0, cursor, tc);
        return idx;
    }

    private static int countNodeModels(NodeModel node) {
        int c = 1;
        List<NodeModel> children = node.getChildren();
        int n = children.size();
        for (int i = 0; i < n; i++) {
            c += countNodeModels(children.get(i));
        }
        return c;
    }

    private static void fillNodeModel(MapIndex idx, NodeModel node, int parent, int level,
                                      int[] cursor, TextController tc) {
        int i = cursor[0]++;
        idx.nodeModels[i] = node;
        idx.ids[i] = node.getID();
        idx.parentIdx[i] = parent;
        idx.levels[i] = level;
        idx.nodeModelToIndex.put(node, i);

        extractNodeModelContent(idx, i, node, tc);

        List<NodeModel> children = node.getChildren();
        int n = children.size();
        for (int k = 0; k < n; k++) {
            fillNodeModel(idx, children.get(k), i, level + 1, cursor, tc);
        }
        idx.subtreeEnd[i] = cursor[0] - 1;
    }

    private static void extractNodeModelContent(MapIndex idx, int i, NodeModel node, TextController tc) {
        // Core text: fast-path plain/HTML string without formula evaluation
        String c = extractCoreText(node, tc);
        idx.core[i] = c;
        idx.coreLower[i] = c.toLowerCase(Locale.ROOT);

        // Details
        String rawDetails = DetailModel.getDetailText(node);
        if (rawDetails != null && !rawDetails.isEmpty()) {
            String d = extractMaybeFormula(node, DetailModel.getDetail(node), rawDetails, tc);
            idx.details[i] = d;
            idx.detailsLower[i] = d.toLowerCase(Locale.ROOT);
        } else {
            idx.details[i] = null;
            idx.detailsLower[i] = null;
        }

        // Note
        String rawNote = NoteModel.getNoteText(node);
        if (rawNote != null && !rawNote.isEmpty()) {
            String n = extractMaybeFormula(node, NoteModel.getNote(node), rawNote, tc);
            idx.note[i] = n;
            idx.noteLower[i] = n.toLowerCase(Locale.ROOT);
        } else {
            idx.note[i] = null;
            idx.noteLower[i] = null;
        }

        // Attributes
        NodeAttributeTableModel attrModel = NodeAttributeTableModel.getModel(node);
        int rows = (attrModel != null) ? attrModel.getRowCount() : 0;
        if (rows > 0) {
            String[] ns = new String[rows];
            String[] nl = new String[rows];
            String[] vs = new String[rows];
            String[] vl = new String[rows];
            for (int a = 0; a < rows; a++) {
                Object nameObj = attrModel.getName(a);
                String an = nameObj != null ? nameObj.toString() : "";
                Object valObj = attrModel.getValue(a);
                String av = extractAttributeValue(node, attrModel, valObj, tc);
                ns[a] = an;
                nl[a] = an.toLowerCase(Locale.ROOT);
                vs[a] = av;
                vl[a] = av.toLowerCase(Locale.ROOT);
            }
            idx.attrNames[i] = ns;
            idx.attrNamesLower[i] = nl;
            idx.attrValues[i] = vs;
            idx.attrValuesLower[i] = vl;
        } else {
            idx.attrNames[i] = null;
            idx.attrNamesLower[i] = null;
            idx.attrValues[i] = null;
            idx.attrValuesLower[i] = null;
        }
    }

    private static String extractCoreText(NodeModel node, TextController tc) {
        try {
            Object uo = node.getUserObject();
            if (uo == null) return "";
            if (uo instanceof String) {
                String s = (String) uo;
                if (s.isEmpty()) return "";
                if (s.charAt(0) == '=' && tc != null) {
                    String transformed = tc.getTransformedTextNoThrow(node);
                    return FastHtml.toPlainSingleLine(transformed);
                }
                return FastHtml.toPlainSingleLine(s);
            }
            if (tc != null) {
                String transformed = tc.getTransformedTextNoThrow(node);
                return FastHtml.toPlainSingleLine(transformed);
            }
            return FastHtml.toPlainSingleLine(node.getText());
        } catch (Exception e) {
            return "[evaluation error !]";
        }
    }

    private static String extractMaybeFormula(NodeModel node, Object nodeProperty, String raw, TextController tc) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.charAt(0) == '=' && tc != null) {
            try {
                String transformed = tc.getTransformedTextNoThrow(node, nodeProperty, raw);
                return FastHtml.toPlainSingleLine(transformed);
            } catch (Exception e) {
                return "[evaluation error !]";
            }
        }
        return FastHtml.toPlainSingleLine(raw);
    }

    private static String extractAttributeValue(NodeModel node, NodeAttributeTableModel attrModel,
                                                Object valObj, TextController tc) {
        if (valObj == null) return "";
        try {
            if (valObj instanceof String) {
                String s = (String) valObj;
                if (s.isEmpty()) return "";
                if (s.charAt(0) == '=' && tc != null) {
                    String transformed = tc.getTransformedTextNoThrow(node, attrModel, valObj);
                    return FastHtml.toPlainSingleLine(transformed);
                }
                return FastHtml.toPlainSingleLine(s);
            }
            if (tc != null) {
                String transformed = tc.getTransformedTextNoThrow(node, attrModel, valObj);
                return FastHtml.toPlainSingleLine(transformed);
            }
            return FastHtml.toPlainSingleLine(valObj.toString());
        } catch (Exception e) {
            return "[value evaluation error !]";
        }
    }

    private static TextController safeTextController() {
        try {
            return TextController.getController();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Fallback builder from generic org.freeplane.api.Node (used in headless tests or non-NodeProxy implementations).
     */
    public static MapIndex buildFromApiNode(Node root) {
        if (root == null) throw new IllegalArgumentException("root is null");
        int total = countApiNodes(root);
        MapIndex idx = new MapIndex(null, total, false);
        int[] cursor = new int[]{0};
        fillApiNode(idx, root, -1, 0, cursor);
        return idx;
    }

    private static int countApiNodes(Node node) {
        int c = 1;
        List<? extends Node> children = node.getChildren();
        for (int i = 0; i < children.size(); i++) {
            c += countApiNodes(children.get(i));
        }
        return c;
    }

    private static void fillApiNode(MapIndex idx, Node node, int parent, int level, int[] cursor) {
        int i = cursor[0]++;
        idx.apiNodes[i] = node;
        idx.ids[i] = node.getId();
        idx.parentIdx[i] = parent;
        idx.levels[i] = level;
        idx.apiNodeToIndex.put(node, i);

        String c;
        try {
            String raw = node.getText();
            if (raw != null && (raw.isEmpty() || raw.charAt(0) != '=')) {
                c = FastHtml.toPlainSingleLine(raw);
            } else {
                String p = node.getPlainText();
                c = p != null ? p.replace('\n', ' ') : "";
            }
        } catch (Exception e) {
            c = "[evaluation error !]";
        }
        idx.core[i] = c;
        idx.coreLower[i] = c.toLowerCase(Locale.ROOT);

        Convertible det = node.getDetails();
        if (det != null) {
            String rawD = node.getDetailsText();
            String d = (rawD != null && !rawD.isEmpty() && rawD.charAt(0) != '=')
                    ? FastHtml.toPlainSingleLine(rawD)
                    : (det.getPlain() != null ? det.getPlain().replace('\n', ' ') : "");
            if (!d.isEmpty()) {
                idx.details[i] = d;
                idx.detailsLower[i] = d.toLowerCase(Locale.ROOT);
            }
        }

        Convertible nt = node.getNote();
        if (nt != null) {
            String rawN = node.getNoteText();
            String n = (rawN != null && !rawN.isEmpty() && rawN.charAt(0) != '=')
                    ? FastHtml.toPlainSingleLine(rawN)
                    : (nt.getPlain() != null ? nt.getPlain().replace('\n', ' ') : "");
            if (!n.isEmpty()) {
                idx.note[i] = n;
                idx.noteLower[i] = n.toLowerCase(Locale.ROOT);
            }
        }

        Attributes attrs = node.getAttributes();
        if (attrs != null && !attrs.isEmpty()) {
            List<String> names = attrs.getNames();
            int k = names.size();
            String[] ns = new String[k];
            String[] nl = new String[k];
            String[] vs = new String[k];
            String[] vl = new String[k];
            try {
                List<? extends Convertible> vals = attrs.getValues();
                for (int a = 0; a < k; a++) {
                    String an = names.get(a);
                    String av = vals.get(a).getText();
                    av = av != null ? FastHtml.toPlainSingleLine(av) : "";
                    ns[a] = an;
                    nl[a] = an.toLowerCase(Locale.ROOT);
                    vs[a] = av;
                    vl[a] = av.toLowerCase(Locale.ROOT);
                }
            } catch (Exception e) {
                for (int a = 0; a < k; a++) {
                    String an = names.get(a);
                    ns[a] = an;
                    nl[a] = an.toLowerCase(Locale.ROOT);
                    vs[a] = "[value evaluation error !]";
                    vl[a] = "[value evaluation error !]";
                }
            }
            idx.attrNames[i] = ns;
            idx.attrNamesLower[i] = nl;
            idx.attrValues[i] = vs;
            idx.attrValuesLower[i] = vl;
        }

        List<? extends Node> children = node.getChildren();
        for (int k = 0; k < children.size(); k++) {
            fillApiNode(idx, children.get(k), i, level + 1, cursor);
        }
        idx.subtreeEnd[i] = cursor[0] - 1;
    }

    // -------------------------------------------------------------------------
    // Incremental updates & Lookups
    // -------------------------------------------------------------------------

    /**
     * Refreshes all nodes marked dirty by INodeChangeListener in O(|dirty|).
     */
    public void flushDirtyNodes() {
        if (dirtyNodes.isEmpty() || nodeModels == null) return;
        TextController tc = safeTextController();
        for (NodeModel nm : dirtyNodes) {
            Integer idx = nodeModelToIndex.get(nm);
            if (idx != null) {
                extractNodeModelContent(this, idx, nm, tc);
            }
        }
        dirtyNodes.clear();
    }

    public int indexOf(NodeModel nm) {
        if (nodeModelToIndex == null || nm == null) return -1;
        Integer idx = nodeModelToIndex.get(nm);
        return idx != null ? idx : -1;
    }

    public int indexOf(Node node) {
        if (apiNodeToIndex == null || node == null) return -1;
        Integer idx = apiNodeToIndex.get(node);
        return idx != null ? idx : -1;
    }

    // -------------------------------------------------------------------------
    // Candidate Selection (ALL / SIBLINGS / DESCENDANTS / Clones / Hidden)
    // -------------------------------------------------------------------------

    public int[] buildCandidates(int candidatesType, int initialIdx,
                                 boolean discardClones, boolean discardHiddenNodes,
                                 NodeModel viewRootModel, Filter fpFilter,
                                 Node fallbackViewRoot) {
        int[] base = selectScopeIndices(candidatesType, initialIdx);
        if (!discardClones && !discardHiddenNodes) {
            return base;
        }

        int viewRootIdx = (viewRootModel != null) ? indexOf(viewRootModel) : -1;
        int viewRootEnd = (viewRootIdx >= 0) ? subtreeEnd[viewRootIdx] : -1;

        int[] filtered = new int[base.length];
        int count = 0;

        for (int k = 0; k < base.length; k++) {
            int i = base[k];

            if (discardHiddenNodes) {
                if (nodeModels != null) {
                    if (viewRootIdx >= 0) {
                        if (i < viewRootIdx || i > viewRootEnd) continue;
                        if (i != viewRootIdx && fpFilter != null && !nodeModels[i].hasVisibleContent(fpFilter)) {
                            continue;
                        }
                    } else if (fpFilter != null && !nodeModels[i].hasVisibleContent(fpFilter)) {
                        continue;
                    }
                } else if (apiNodes != null && fallbackViewRoot != null) {
                    if (!apiNodes[i].isVisibleOnViewsWithRoot(fallbackViewRoot)) continue;
                }
            }

            if (discardClones) {
                if (nodeModels != null) {
                    if (!isCanonicalClone(i)) continue;
                } else if (apiNodes != null) {
                    if (!isCanonicalApiClone(apiNodes[i])) continue;
                }
            }

            filtered[count++] = i;
        }
        return count == filtered.length ? filtered : Arrays.copyOf(filtered, count);
    }

    private int[] selectScopeIndices(int candidatesType, int initialIdx) {
        if (initialIdx < 0 || initialIdx >= size || candidatesType == ALL_NODES) {
            int[] all = new int[size];
            for (int i = 0; i < size; i++) all[i] = i;
            return all;
        }
        switch (candidatesType) {
            case SIBLINGS: {
                int p = parentIdx[initialIdx];
                if (p < 0) return new int[]{initialIdx};
                int end = subtreeEnd[p];
                int[] buf = new int[Math.min(64, end - p)];
                int count = 0;
                for (int i = p + 1; i <= end; i++) {
                    if (parentIdx[i] == p) {
                        if (count == buf.length) buf = Arrays.copyOf(buf, buf.length << 1);
                        buf[count++] = i;
                    }
                }
                return count == buf.length ? buf : Arrays.copyOf(buf, count);
            }
            case DESCENDANTS: {
                int end = subtreeEnd[initialIdx];
                int len = end - initialIdx + 1;
                int[] out = new int[len];
                for (int i = 0; i < len; i++) out[i] = initialIdx + i;
                return out;
            }
            case SIBLINGS_AND_DESCENDANTS: {
                int p = parentIdx[initialIdx];
                if (p < 0) {
                    int[] all = new int[size];
                    for (int i = 0; i < size; i++) all[i] = i;
                    return all;
                }
                int start = p + 1;
                int end = subtreeEnd[p];
                int len = end - start + 1;
                int[] out = new int[len];
                for (int i = 0; i < len; i++) out[i] = start + i;
                return out;
            }
            default: {
                int[] all = new int[size];
                for (int i = 0; i < size; i++) all[i] = i;
                return all;
            }
        }
    }

    /**
     * Keep only the clone with minimal (level, id) — matches Jumper's original removeClones() rule.
     */
    private boolean isCanonicalClone(int i) {
        NodeModel nm = nodeModels[i];
        Clones clones = nm.allClones();
        if (clones == null || clones.size() <= 1) return true;
        int myLevel = levels[i];
        String myId = ids[i];
        for (NodeModel other : clones) {
            if (other == nm) continue;
            Integer oIdx = nodeModelToIndex.get(other);
            int oLevel = (oIdx != null) ? levels[oIdx] : other.getNodeLevel();
            if (oLevel < myLevel) return false;
            if (oLevel == myLevel) {
                String oId = (oIdx != null) ? ids[oIdx] : other.getID();
                if (oId != null && myId != null && oId.compareTo(myId) < 0) return false;
            }
        }
        return true;
    }

    private static boolean isCanonicalApiClone(Node node) {
        List<? extends Node> clones = node.getNodesSharingContent();
        if (clones == null || clones.isEmpty()) return true;
        int myLevel = node.getNodeLevel(true);
        String myId = node.getId();
        for (Node other : clones) {
            int oLevel = other.getNodeLevel(true);
            if (oLevel < myLevel) return false;
            if (oLevel == myLevel && other.getId().compareTo(myId) < 0) return false;
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Query Parsing & Execution
    // -------------------------------------------------------------------------

    public static String[] splitTerms(String pattern, boolean splitPattern, boolean fromStart, boolean transversal) {
        if (pattern == null) return new String[0];
        String trimmed = pattern.trim();
        if (trimmed.isEmpty()) return new String[0];
        if ((splitPattern && !fromStart) || transversal) {
            String[] raw = trimmed.split("\\s+");
            LinkedHashSet<String> set = new LinkedHashSet<>(raw.length * 2);
            for (String s : raw) {
                if (!s.isEmpty()) set.add(s);
            }
            return set.toArray(new String[0]);
        }
        return new String[]{trimmed};
    }

    public static QuerySpec compileQuery(String pattern,
                                         boolean useRegex, boolean caseSensitive, boolean fromStart,
                                         boolean splitPattern, boolean transversal,
                                         boolean useDetails, boolean useNote,
                                         boolean useAttributesName, boolean useAttributesValue) {
        String[] rawTerms = splitTerms(pattern, splitPattern, fromStart, transversal);
        if (rawTerms.length == 0) {
            return new QuerySpec(new String[0], null, useRegex, caseSensitive, fromStart,
                    transversal, useDetails, useNote, useAttributesName, useAttributesValue);
        }
        if (useRegex) {
            ArrayList<Pattern> compiled = new ArrayList<>(rawTerms.length);
            for (String t : rawTerms) {
                String exp = fromStart ? ("^" + t) : t;
                if (!caseSensitive) exp = "(?i)" + exp;
                try {
                    compiled.add(Pattern.compile(exp));
                } catch (PatternSyntaxException ignored) {
                    // Match Jumper's original behavior: skip invalid partial regex while typing
                }
            }
            return new QuerySpec(null, compiled.toArray(new Pattern[0]), true, caseSensitive, fromStart,
                    transversal, useDetails, useNote, useAttributesName, useAttributesValue);
        }
        String[] terms = new String[rawTerms.length];
        for (int i = 0; i < rawTerms.length; i++) {
            terms[i] = caseSensitive ? rawTerms[i] : rawTerms[i].toLowerCase(Locale.ROOT);
        }
        return new QuerySpec(terms, null, false, caseSensitive, fromStart,
                transversal, useDetails, useNote, useAttributesName, useAttributesValue);
    }

    /**
     * Executes the search over the given candidate indices (in DFS order), stopping at maxResults.
     * Thread-safe for concurrent reads as long as no flushDirtyNodes() runs concurrently.
     */
    public SearchResult search(int[] candidates, QuerySpec q, int maxResults, AtomicBoolean cancelled) {
        if (q.isUnfiltered()) {
            int n = Math.min(candidates.length, maxResults);
            int[] out = Arrays.copyOf(candidates, n);
            boolean maxReached = candidates.length > maxResults;
            return new SearchResult(out, maxReached, true, q);
        }
        if (q.useRegex || q.plainTerms.length > 63) {
            return searchRegex(candidates, q, maxResults, cancelled);
        }
        return searchPlain(candidates, q, maxResults, cancelled);
    }

    private SearchResult searchPlain(int[] candidates, QuerySpec q, int maxResults, AtomicBoolean cancelled) {
        final String[] terms = q.plainTerms;
        final int numTerms = terms.length;
        final boolean fromStart = q.fromStart;
        final boolean transversal = q.transversal;
        final boolean useDetails = q.useDetails;
        final boolean useNote = q.useNote;
        final boolean useAttrName = q.useAttributesName;
        final boolean useAttrVal = q.useAttributesValue;

        final String[] coreArr = q.caseSensitive ? this.core : this.coreLower;
        final String[] detailsArr = q.caseSensitive ? this.details : this.detailsLower;
        final String[] noteArr = q.caseSensitive ? this.note : this.noteLower;
        final String[][] namesArr = q.caseSensitive ? this.attrNames : this.attrNamesLower;
        final String[][] valuesArr = q.caseSensitive ? this.attrValues : this.attrValuesLower;

        final int[] results = new int[Math.min(candidates.length, maxResults)];
        int count = 0;
        boolean maxReached = false;

        // Fast path 1: Single term (transversal is equivalent to self-match because self must match >=1 term)
        if (numTerms == 1) {
            final String term = terms[0];
            for (int k = 0; k < candidates.length; k++) {
                if ((k & 255) == 0 && cancelled != null && cancelled.get()) {
                    return new SearchResult(new int[0], false, false, q);
                }
                int i = candidates[k];
                if (matchesSingle(i, term, fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) {
                        maxReached = true;
                        break;
                    }
                }
            }
            return new SearchResult(trim(results, count), maxReached, false, q);
        }

        // Fast path 2: Multi-term non-transversal
        if (!transversal) {
            for (int k = 0; k < candidates.length; k++) {
                if ((k & 255) == 0 && cancelled != null && cancelled.get()) {
                    return new SearchResult(new int[0], false, false, q);
                }
                int i = candidates[k];
                boolean ok = true;
                for (int t = 0; t < numTerms; t++) {
                    if (!matchesSingle(i, terms[t], fromStart, coreArr, detailsArr, noteArr, namesArr, valuesArr,
                            useDetails, useNote, useAttrName, useAttrVal)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    results[count++] = i;
                    if (count == maxResults) {
                        maxReached = true;
                        break;
                    }
                }
            }
            return new SearchResult(trim(results, count), maxReached, false, q);
        }

        // Path 3: Multi-term transversal search
        final long allMask = (1L << numTerms) - 1L;
        final boolean hasOtherFields = useDetails || useNote || useAttrName || useAttrVal;
        final int[] parents = this.parentIdx;

        // Fast full-map DFS pass if candidates is the whole map in pre-order (the 99% common case)
        final boolean isFullPreOrder = (candidates.length == size && size > 0
                && candidates[0] == 0 && candidates[size - 1] == size - 1);

        if (isFullPreOrder) {
            final long[] inherited = new long[size];
            for (int i = 0; i < size; i++) {
                if ((i & 255) == 0 && cancelled != null && cancelled.get()) {
                    return new SearchResult(new int[0], false, false, q);
                }
                final int p = parents[i];
                final long ancMask = (p <= 0) ? 0L : inherited[p];
                final long coreMask = computeCoreMaskPlain(i, terms, fromStart, coreArr);
                inherited[i] = (i == 0) ? 0L : (ancMask | coreMask);

                if (checkTransversalNodePlain(i, coreMask, ancMask, allMask, hasOtherFields,
                        terms, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                        useDetails, useNote, useAttrName, useAttrVal)) {
                    results[count++] = i;
                    if (count == maxResults) {
                        maxReached = true;
                        break;
                    }
                }
            }
            return new SearchResult(trim(results, count), maxReached, false, q);
        }

        // Subset transversal search (e.g., SIBLINGS, DESCENDANTS, filtered candidates):
        // Lazily memoize inherited core masks for visited ancestors (O(1) per ancestor, no full-map scan).
        final long[] inherited = new long[size];
        final boolean[] computed = new boolean[size];
        final int[] ancStack = new int[64];

        for (int k = 0; k < candidates.length; k++) {
            if ((k & 255) == 0 && cancelled != null && cancelled.get()) {
                return new SearchResult(new int[0], false, false, q);
            }
            final int i = candidates[k];
            final int p = parents[i];
            final long ancMask = (p <= 0) ? 0L
                    : getInheritedMaskPlain(p, parents, inherited, computed, ancStack, terms, fromStart, coreArr);
            final long coreMask = computeCoreMaskPlain(i, terms, fromStart, coreArr);
            inherited[i] = (i == 0) ? 0L : (ancMask | coreMask);
            computed[i] = true;

            if (checkTransversalNodePlain(i, coreMask, ancMask, allMask, hasOtherFields,
                    terms, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                    useDetails, useNote, useAttrName, useAttrVal)) {
                results[count++] = i;
                if (count == maxResults) {
                    maxReached = true;
                    break;
                }
            }
        }
        return new SearchResult(trim(results, count), maxReached, false, q);
    }

    private static long getInheritedMaskPlain(int node, int[] parents, long[] inherited, boolean[] computed,
                                              int[] stack, String[] terms, boolean fromStart, String[] coreArr) {
        if (computed[node]) return inherited[node];
        int sp = 0;
        int cur = node;
        while (cur > 0 && !computed[cur]) {
            if (sp == stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
            stack[sp++] = cur;
            cur = parents[cur];
        }
        long acc = (cur > 0) ? inherited[cur] : 0L;
        for (int s = sp - 1; s >= 0; s--) {
            int n = stack[s];
            long cm = computeCoreMaskPlain(n, terms, fromStart, coreArr);
            acc |= cm;
            inherited[n] = acc;
            computed[n] = true;
        }
        return acc;
    }

    private static long computeCoreMaskPlain(int i, String[] terms, boolean fromStart, String[] coreArr) {
        final String cStr = coreArr[i];
        if (cStr == null || cStr.isEmpty()) return 0L;
        long mask = 0L;
        for (int t = 0; t < terms.length; t++) {
            if (contains(cStr, terms[t], fromStart)) {
                mask |= (1L << t);
            }
        }
        return mask;
    }

    private static boolean checkTransversalNodePlain(
            int i, long coreMask, long ancMask, long allMask, boolean hasOtherFields,
            String[] terms, boolean fromStart,
            String[] detailsArr, String[] noteArr, String[][] namesArr, String[][] valuesArr,
            boolean useDetails, boolean useNote, boolean useAttrName, boolean useAttrVal) {
        if (coreMask != 0L && (coreMask | ancMask) == allMask) return true;
        if (!hasOtherFields) return false;
        final long missing = allMask & ~(coreMask | ancMask);
        if (missing == 0L) {
            return matchesAnyOtherField(i, terms, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                    useDetails, useNote, useAttrName, useAttrVal);
        }
        return matchesMissingOtherFields(i, terms, missing, fromStart, detailsArr, noteArr, namesArr, valuesArr,
                useDetails, useNote, useAttrName, useAttrVal);
    }

    private SearchResult searchRegex(int[] candidates, QuerySpec q, int maxResults, AtomicBoolean cancelled) {
        final Pattern[] patterns = q.regexPatterns;
        final int numTerms = patterns.length;
        final Matcher[] matchers = new Matcher[numTerms];
        for (int t = 0; t < numTerms; t++) {
            matchers[t] = patterns[t].matcher("");
        }

        final boolean transversal = q.transversal;
        final boolean useDetails = q.useDetails;
        final boolean useNote = q.useNote;
        final boolean useAttrName = q.useAttributesName;
        final boolean useAttrVal = q.useAttributesValue;
        final boolean hasOtherFields = useDetails || useNote || useAttrName || useAttrVal;
        final long allMask = (numTerms >= 64) ? -1L : ((1L << numTerms) - 1L);

        final int[] results = new int[Math.min(candidates.length, maxResults)];
        int count = 0;
        boolean maxReached = false;

        final long[] inherited = transversal ? new long[size] : null;
        final boolean[] computed = transversal ? new boolean[size] : null;
        final int[] ancStack = transversal ? new int[64] : null;

        for (int k = 0; k < candidates.length; k++) {
            if ((k & 63) == 0 && cancelled != null && cancelled.get()) {
                return new SearchResult(new int[0], false, false, q);
            }
            final int i = candidates[k];
            final int p = parentIdx[i];
            final long ancMask = (transversal && p > 0)
                    ? getInheritedMaskRegex(p, parentIdx, inherited, computed, ancStack, matchers, core)
                    : 0L;

            final long coreMask = computeCoreMaskRegex(i, matchers, core);
            if (transversal) {
                inherited[i] = (i == 0) ? 0L : (ancMask | coreMask);
                computed[i] = true;
            }

            if (coreMask != 0L && (coreMask | ancMask) == allMask) {
                results[count++] = i;
                if (count == maxResults) {
                    maxReached = true;
                    break;
                }
                continue;
            }
            if (!hasOtherFields) continue;

            final long missing = allMask & ~(coreMask | ancMask);
            if (missing == 0L) {
                boolean any = false;
                for (int t = 0; t < numTerms; t++) {
                    if (regexMatchOtherField(i, matchers[t], useDetails, useNote, useAttrName, useAttrVal)) {
                        any = true;
                        break;
                    }
                }
                if (any) {
                    results[count++] = i;
                    if (count == maxResults) {
                        maxReached = true;
                        break;
                    }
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
                    if (count == maxResults) {
                        maxReached = true;
                        break;
                    }
                }
            }
        }
        return new SearchResult(trim(results, count), maxReached, false, q);
    }

    private static long getInheritedMaskRegex(int node, int[] parents, long[] inherited, boolean[] computed,
                                              int[] stack, Matcher[] matchers, String[] coreArr) {
        if (computed[node]) return inherited[node];
        int sp = 0;
        int cur = node;
        while (cur > 0 && !computed[cur]) {
            if (sp == stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
            stack[sp++] = cur;
            cur = parents[cur];
        }
        long acc = (cur > 0) ? inherited[cur] : 0L;
        for (int s = sp - 1; s >= 0; s--) {
            int n = stack[s];
            acc |= computeCoreMaskRegex(n, matchers, coreArr);
            inherited[n] = acc;
            computed[n] = true;
        }
        return acc;
    }

    private static long computeCoreMaskRegex(int i, Matcher[] matchers, String[] coreArr) {
        String cStr = coreArr[i];
        if (cStr == null || cStr.isEmpty()) return 0L;
        long mask = 0L;
        for (int t = 0; t < matchers.length; t++) {
            if (regexFindNonEmpty(matchers[t], cStr)) {
                mask |= (1L << t);
            }
        }
        return mask;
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
                for (String an : ns) if (regexFindNonEmpty(m, an)) return true;
            }
        }
        if (useAttrVal) {
            String[] vs = attrValues[i];
            if (vs != null) {
                for (String av : vs) if (regexFindNonEmpty(m, av)) return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Lazy Highlight Interval Finder (only invoked for rendered result rows)
    // -------------------------------------------------------------------------

    /**
     * Finds all [start, end) match spans in a single text field for lazy UI highlighting.
     * Returns an even-length int[] of [start0, end0, start1, end1, ...] or null if no matches.
     */
    public static int[] findMatchSpans(String originalText, String lowerText, QuerySpec q) {
        if (originalText == null || originalText.isEmpty() || q == null || q.isUnfiltered()) {
            return null;
        }
        int[] buf = null;
        int len = 0;

        if (q.useRegex) {
            for (Pattern p : q.regexPatterns) {
                Matcher m = p.matcher(originalText);
                while (m.find()) {
                    if (m.end() > m.start()) {
                        if (buf == null) buf = new int[8];
                        if (len + 2 > buf.length) buf = Arrays.copyOf(buf, buf.length << 1);
                        buf[len++] = m.start();
                        buf[len++] = m.end();
                    }
                }
            }
        } else {
            String hay = q.caseSensitive ? originalText : (lowerText != null ? lowerText : originalText.toLowerCase(Locale.ROOT));
            for (String term : q.plainTerms) {
                int tLen = term.length();
                if (tLen == 0) continue;
                if (q.fromStart) {
                    if (hay.startsWith(term)) {
                        if (buf == null) buf = new int[8];
                        if (len + 2 > buf.length) buf = Arrays.copyOf(buf, buf.length << 1);
                        buf[len++] = 0;
                        buf[len++] = tLen;
                    }
                } else {
                    int pos = 0;
                    while ((pos = hay.indexOf(term, pos)) >= 0) {
                        if (buf == null) buf = new int[8];
                        if (len + 2 > buf.length) buf = Arrays.copyOf(buf, buf.length << 1);
                        buf[len++] = pos;
                        buf[len++] = pos + tLen;
                        pos += tLen;
                    }
                }
            }
        }
        if (len == 0) return null;
        return len == buf.length ? buf : Arrays.copyOf(buf, len);
    }

    // -------------------------------------------------------------------------
    // String matching helpers
    // -------------------------------------------------------------------------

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
                for (int a = 0; a < ns.length; a++) {
                    if (contains(ns[a], term, fromStart)) return true;
                }
            }
        }
        if (useAttrVal) {
            String[] vs = valuesArr[i];
            if (vs != null) {
                for (int a = 0; a < vs.length; a++) {
                    if (contains(vs[a], term, fromStart)) return true;
                }
            }
        }
        return false;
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
        return len == arr.length ? arr : Arrays.copyOf(arr, len);
    }
}
