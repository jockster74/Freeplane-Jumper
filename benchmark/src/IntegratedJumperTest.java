import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import lilive.jumper.data.SMap;
import lilive.jumper.data.SNode;
import lilive.jumper.index.MapIndex;
import lilive.jumper.search.SearchEngine;
import lilive.jumper.search.SearchOptions;
import org.freeplane.api.Node;
import org.freeplane.features.attribute.Attribute;
import org.freeplane.features.attribute.NodeAttributeTableModel;
import org.freeplane.features.map.MapModel;
import org.freeplane.features.map.NodeModel;
import org.freeplane.features.note.NoteModel;
import org.freeplane.features.text.DetailModel;
import org.freeplane.plugin.script.proxy.ProxyFactory;

/**
 * End-to-end verification and performance check against the actual built lib/jumper.jar.
 */
public final class IntegratedJumperTest {

    private static final int MAX_RESULTS = SearchEngine.numResultsMax;

    public static void main(String[] args) throws Exception {
        File mmFile = new File(args.length > 0 ? args[0] : "test/Big test map.mm");
        MapLoader.RawNode rawRoot = MapLoader.load(mmFile);
        Node apiRoot = MapLoader.wrapAsFreeplaneNode(rawRoot);

        System.out.println("============================================================================");
        System.out.println(" Integrated lib/jumper.jar Verification & Performance Test");
        System.out.println("============================================================================");

        // 1. Build SMap (via API fallback path) and measure build time
        long t0 = System.nanoTime();
        SMap sMap = new SMap(apiRoot);
        long t1 = System.nanoTime();
        MapIndex idx = sMap.getIndex();
        System.out.printf(Locale.US, "[PASS] Built SMap/MapIndex for %d nodes in %.1f ms%n", idx.size, ms(t1 - t0));
        assertTrue(idx.size == 10000, "Expected 10000 nodes, got " + idx.size);

        // Reference flat index built with FastHtml for parity check
        FlatColumnarIndex ref = FlatColumnarIndex.build(rawRoot, true);

        // Pick realistic test terms from deep in the map
        int deepNode = 7500;
        int anc = idx.parentIdx[deepNode];
        if (anc > 0 && idx.parentIdx[anc] > 0) anc = idx.parentIdx[anc];

        String ancWord = pickWord(idx.coreLower[anc], 5, "abcde");
        String deepCoreWord = pickWord(idx.coreLower[deepNode], 5, "fghij");
        String deepDetailWord = pickWord(idx.detailsLower[deepNode], 6, "klmnop");
        String deepNoteWord = pickWord(idx.noteLower[deepNode], 6, "qrstuv");

        // 2. Test all 7 search modes and verify 100% parity against FlatColumnarIndex
        int[] allCands = idx.buildCandidates(MapIndex.ALL_NODES, 0, false, false, null, null, null);
        assertTrue(allCands.length == idx.size, "ALL_NODES length mismatch");

        verifyQuery("Q1: No-match 1 term", idx, ref, allCands, "zzzzq", new SearchOptions());
        verifyQuery("Q2: Rare 1 term", idx, ref, allCands, deepDetailWord, new SearchOptions());
        verifyQuery("Q3: Common 1 term (cap 200)", idx, ref, allCands, "d-a", new SearchOptions());
        verifyQuery("Q4: 3-term transversal", idx, ref, allCands, ancWord + " " + deepCoreWord + " " + deepDetailWord, new SearchOptions());

        SearchOptions nonTrans = new SearchOptions();
        nonTrans.setTransversal(false);
        verifyQuery("Q5: 3-term non-transversal", idx, ref, allCands, deepCoreWord + " " + deepDetailWord + " " + deepNoteWord, nonTrans);

        SearchOptions coreOnly = new SearchOptions();
        coreOnly.setUseDetails(false);
        coreOnly.setUseNote(false);
        coreOnly.setUseAttributesName(false);
        coreOnly.setUseAttributesValue(false);
        verifyQuery("Q6: 2-term core-only transversal", idx, ref, allCands, ancWord + " " + deepCoreWord, coreOnly);

        SearchOptions regexOpt = new SearchOptions();
        regexOpt.setUseRegex(true);
        regexOpt.setTransversal(false);
        verifyQuery("Q7: Regex search", idx, ref, allCands, "t-[a-z]{11}\\s+[a-z]{10}", regexOpt);

        // 3. Test fromStart & caseSensitive & unfiltered
        SearchOptions fromStartOpt = new SearchOptions();
        fromStartOpt.setFromStart(true);
        fromStartOpt.setTransversal(false);
        verifyQuery("Q8: fromStart=true", idx, ref, allCands, "t-", fromStartOpt);

        SearchOptions caseOpt = new SearchOptions();
        caseOpt.setCaseSensitive(true);
        caseOpt.setTransversal(false);
        verifyQuery("Q9: caseSensitive=true (lowercase miss)", idx, ref, allCands, deepCoreWord, caseOpt);
        verifyQuery("Q10: caseSensitive=true (UPPER hit)", idx, ref, allCands, deepCoreWord.toUpperCase(Locale.ROOT), caseOpt);

        MapIndex.QuerySpec emptyQ = compile(idx, "", new SearchOptions());
        MapIndex.SearchResult emptyRes = idx.search(allCands, emptyQ, MAX_RESULTS, null);
        assertTrue(emptyRes.unfiltered && emptyRes.matchedIndices.length == MAX_RESULTS && emptyRes.maxReached,
                "Unfiltered query should return first 200 nodes with maxReached=true");
        System.out.println("[PASS] Unfiltered empty query returns first 200 nodes with maxReached=true");

        // 4. Test subset candidate scopes (SIBLINGS, DESCENDANTS, SIBLINGS_AND_DESCENDANTS) + transversal search on subsets!
        int[] descCands = idx.buildCandidates(MapIndex.DESCENDANTS, anc, false, false, null, null, null);
        assertTrue(descCands.length > 1 && descCands[0] == anc, "DESCENDANTS should start at anchor");
        MapIndex.QuerySpec transQ = compile(idx, ancWord + " " + deepCoreWord + " " + deepDetailWord, new SearchOptions());
        MapIndex.SearchResult descRes = idx.search(descCands, transQ, MAX_RESULTS, null);
        assertTrue(containsInt(descRes.matchedIndices, deepNode),
                "Transversal search on DESCENDANTS subset must find deepNode via ancestor core match!");

        int[] sibCands = idx.buildCandidates(MapIndex.SIBLINGS, deepNode, false, false, null, null, null);
        assertTrue(containsInt(sibCands, deepNode), "SIBLINGS must contain initialNode");
        MapIndex.SearchResult sibRes = idx.search(sibCands, transQ, MAX_RESULTS, null);
        assertTrue(containsInt(sibRes.matchedIndices, deepNode),
                "Transversal search on SIBLINGS subset must lazily evaluate ancestors outside candidate set!");

        int[] sibDescCands = idx.buildCandidates(MapIndex.SIBLINGS_AND_DESCENDANTS, deepNode, false, false, null, null, null);
        assertTrue(sibDescCands.length >= sibCands.length && containsInt(sibDescCands, deepNode),
                "SIBLINGS_AND_DESCENDANTS must contain siblings and descendants");
        System.out.printf(Locale.US, "[PASS] Subset scopes + subset transversal search (SIBLINGS=%d, DESC=%d, SIB+DESC=%d)%n",
                sibCands.length, descCands.length, sibDescCands.length);

        // 5. Test lazy highlight span generation
        int[] coreSpans = MapIndex.findMatchSpans(idx.core[deepNode], idx.coreLower[deepNode], transQ);
        assertTrue(coreSpans != null && coreSpans.length >= 2, "Expected highlight spans in deepNode core text");
        int[] detailSpans = MapIndex.findMatchSpans(idx.details[deepNode], idx.detailsLower[deepNode], transQ);
        assertTrue(detailSpans != null && detailSpans.length >= 2, "Expected highlight spans in deepNode details text");
        SNode resultSNode = sMap.createSNode(deepNode, transQ);
        assertTrue(resultSNode.getId().equals(idx.ids[deepNode]), "SNode ID mismatch");
        assertTrue(resultSNode.getNodeIdx() == deepNode, "SNode nodeIdx mismatch");
        System.out.println("[PASS] Lazy highlight span computation & SNode view model");

        // 6. Test cancellation via AtomicBoolean
        AtomicBoolean cancelled = new AtomicBoolean(true);
        MapIndex.SearchResult cancelRes = idx.search(allCands, transQ, MAX_RESULTS, cancelled);
        assertTrue(cancelRes.matchedIndices.length == 0, "Cancelled search must return empty immediately");
        System.out.println("[PASS] Cooperative AtomicBoolean cancellation");

        // 7. Test SearchEngine thread cleanup (no thread leak!)
        int beforeThreads = countJumperThreads();
        SearchEngine engine = new SearchEngine();
        engine.turnOff(); // safe no-op when not started
        int afterThreads = countJumperThreads();
        assertTrue(afterThreads == beforeThreads, "Expected no leaked Jumper threads");
        System.out.println("[PASS] SearchEngine lifecycle (0 leaked threads)");

        // 8. Test REAL Freeplane NodeModel + DetailModel + NoteModel + NodeAttributeTableModel + ProxyFactory path!
        verifyRealNodeModelPath();

        // 9. Warm search performance summary on lib/jumper.jar (10k)
        System.out.println("\n--- Warm Search Latency on Integrated lib/jumper.jar (10,000 nodes) ---");
        benchIntegrated(idx, allCands, "Q1: No-match 1 term (full scan)", "zzzzq", new SearchOptions());
        benchIntegrated(idx, allCands, "Q4: 3-term transversal (full map)", ancWord + " " + deepCoreWord + " " + deepDetailWord, new SearchOptions());
        benchIntegrated(idx, allCands, "Q5: 3-term non-transversal", deepCoreWord + " " + deepDetailWord + " " + deepNoteWord, nonTrans);
        benchIntegrated(idx, allCands, "Q6: 2-term core-only transversal", ancWord + " " + deepCoreWord, coreOnly);
        benchIntegrated(idx, allCands, "Q7: Regex search", "t-[a-z]{11}\\s+[a-z]{10}", regexOpt);

        System.out.println("\nALL TESTS PASSED!");
    }

    private static void verifyQuery(String name, MapIndex idx, FlatColumnarIndex ref, int[] cands,
                                    String query, SearchOptions opts) {
        MapIndex.QuerySpec q = compile(idx, query, opts);
        MapIndex.SearchResult res = idx.search(cands, q, MAX_RESULTS, null);
        int[] refRes = ref.search(query, opts, MAX_RESULTS);
        if (!Arrays.equals(res.matchedIndices, refRes)) {
            throw new AssertionError(name + " MISMATCH: MapIndex=" + res.matchedIndices.length
                    + " vs Ref=" + refRes.length);
        }
        System.out.printf(Locale.US, "[PASS] %-40s | hits=%3d | exact parity=OK%n", name, res.matchedIndices.length);
    }

    private static void benchIntegrated(MapIndex idx, int[] cands, String name, String query, SearchOptions opts) {
        MapIndex.QuerySpec q = compile(idx, query, opts);
        int bh = 0;
        for (int w = 0; w < 5; w++) bh ^= idx.search(cands, q, MAX_RESULTS, null).matchedIndices.length;
        double[] times = new double[25];
        for (int r = 0; r < 25; r++) {
            long s = System.nanoTime();
            bh ^= idx.search(cands, q, MAX_RESULTS, null).matchedIndices.length;
            times[r] = ms(System.nanoTime() - s);
        }
        Arrays.sort(times);
        System.out.printf(Locale.US, "  %-38s : %6.3f ms (median)%n", name, times[times.length / 2]);
        if (bh == Integer.MIN_VALUE) System.out.println(bh);
    }

    private static MapIndex.QuerySpec compile(MapIndex idx, String query, SearchOptions o) {
        return MapIndex.compileQuery(query, o.getUseRegex(), o.getCaseSensitive(), o.getFromStart(),
                o.getSplitPattern(), o.getTransversal(), o.getUseDetails(), o.getUseNote(),
                o.getUseAttributesName(), o.getUseAttributesValue());
    }

    private static String pickWord(String text, int minLen, String fallback) {
        if (text == null) return fallback;
        for (String w : text.split("\\s+")) {
            if (w.length() >= minLen && !w.contains("-")) return w;
        }
        return fallback;
    }

    private static boolean containsInt(int[] arr, int target) {
        for (int v : arr) if (v == target) return true;
        return false;
    }

    private static int countJumperThreads() {
        int c = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().contains("Jumper")) c++;
        }
        return c;
    }

    private static void verifyRealNodeModelPath() {
        NodeModel root = new NodeModel("Map Root", null);

        NodeModel branch = new NodeModel("<html><body><b>Stories</b> Archive</body></html>", null);
        root.insert(branch, 0);

        NodeModel leaf = new NodeModel("Dracula fears daylight", null);
        DetailModel.createDetailText(leaf).setText("<html><body>Transylvania&nbsp;<i>castle</i></body></html>");
        NoteModel.createNote(leaf).setText("Classic gothic novel\nby Bram Stoker");
        NodeAttributeTableModel attrs = new NodeAttributeTableModel();
        attrs.getAttributes().add(new Attribute("Author", "Bram Stoker"));
        leaf.addExtension(attrs);
        branch.insert(leaf, 0);

        // Wrap root with real Freeplane ProxyFactory (just like ScriptUtils.node() inside Freeplane)
        Node rootProxy = ProxyFactory.createNode(root, null);
        Node leafProxy = ProxyFactory.createNode(leaf, null);
        SMap realSMap = new SMap(rootProxy);
        MapIndex realIdx = realSMap.getIndex();
        assertTrue(realIdx.size == 3, "Expected 3 real NodeModels, got " + realIdx.size);
        assertTrue(realSMap.indexOf(leafProxy) == 2, "Expected leaf at DFS index 2");
        assertTrue("Stories Archive".equals(realIdx.core[1]), "FastHtml core mismatch: " + realIdx.core[1]);
        assertTrue("Transylvania castle".equals(realIdx.details[2]), "FastHtml detail mismatch: " + realIdx.details[2]);
        assertTrue("Classic gothic novel by Bram Stoker".equals(realIdx.note[2]), "Note mismatch: " + realIdx.note[2]);
        assertTrue("Author".equals(realIdx.attrNames[2][0]) && "Bram Stoker".equals(realIdx.attrValues[2][0]),
                "Attribute extraction mismatch");

        // Transversal search across branch core ("stories") + leaf detail ("castle") + leaf attr ("stoker")
        int[] cands = realIdx.buildCandidates(MapIndex.ALL_NODES, 2, false, false, null, null, null);
        MapIndex.QuerySpec q = compile(realIdx, "stories castle stoker", new SearchOptions());
        MapIndex.SearchResult res = realIdx.search(cands, q, MAX_RESULTS, null);
        assertTrue(res.matchedIndices.length == 1 && res.matchedIndices[0] == 2,
                "Expected transversal match on leaf via real NodeModel");

        // Verify lazy NodeProxy creation works without IllegalAccessError
        SNode matchedSNode = realSMap.createSNode(2, q);
        Node resolvedProxy = matchedSNode.getNode();
        assertTrue(resolvedProxy != null && "Dracula fears daylight".equals(resolvedProxy.getText()),
                "Lazy ProxyFactory.createNode failed");

        // Verify incremental dirty node refresh updates NodeModel in-place
        leaf.setText("Updated Vampire Text");
        realIdx.dirtyNodes.add(leaf);
        realIdx.flushDirtyNodes();
        assertTrue("Updated Vampire Text".equals(realIdx.core[2]),
                "flushDirtyNodes() should refresh edited NodeModel in-place");

        System.out.println("[PASS] Real Freeplane NodeModel + DetailModel + NoteModel + Attributes + ProxyFactory + flushDirtyNodes");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }
}
