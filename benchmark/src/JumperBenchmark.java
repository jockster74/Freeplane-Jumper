import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import lilive.jumper.data.SMap;
import lilive.jumper.data.SNode;
import lilive.jumper.search.Filter;
import lilive.jumper.search.SearchOptions;
import org.freeplane.api.Node;

/**
 * Head-to-head benchmark comparing:
 *   1. Current Freeplane-Jumper (unmodified Groovy SMap / SNode / Filter)
 *   2. Pure Java Flat Columnar Index
 *   3. @CompileStatic Groovy Flat Columnar Index
 *   4. Pure Java Trigram Inverted Index
 *
 * Uses the real 10,000-node test/Big test map.mm (and a 5x = 50,000-node stress test).
 */
public final class JumperBenchmark {

    private static final int MAX_RESULTS = 200; // Matches SearchEngine.numResultsMax

    private static final class Scenario {
        final String name;
        final String query;
        final SearchOptions options;

        Scenario(String name, String query, SearchOptions options) {
            this.name = name;
            this.query = query;
            this.options = options;
        }
    }

    public static void main(String[] args) throws Exception {
        File mmFile = new File(args.length > 0 ? args[0] : "test/Big test map.mm");
        if (!mmFile.exists()) {
            throw new IllegalArgumentException("Map file not found: " + mmFile.getAbsolutePath());
        }

        System.out.println("====================================================================================");
        System.out.println(" Freeplane-Jumper Performance Benchmark");
        System.out.println(" JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        System.out.println(" Map: " + mmFile.getPath() + " (" + String.format(Locale.US, "%.2f", mmFile.length() / (1024.0 * 1024.0)) + " MB)");
        System.out.println("====================================================================================");

        long tLoad0 = System.nanoTime();
        MapLoader.RawNode rawRoot10k = MapLoader.load(mmFile);
        long tLoad1 = System.nanoTime();
        int n10k = MapLoader.countNodes(rawRoot10k);
        System.out.printf(Locale.US, "Parsed XML into RawNode tree: %d nodes in %.1f ms%n%n", n10k, ms(tLoad1 - tLoad0));

        // -------------------------------------------------------------------------
        // PART 1: 10,000-NODE REAL MAP
        // -------------------------------------------------------------------------
        runSuite("10,000 NODES (test/Big test map.mm)", rawRoot10k, 5, 25, 3, 7);

        // -------------------------------------------------------------------------
        // PART 2: 50,000-NODE STRESS TEST (5x replicated)
        // -------------------------------------------------------------------------
        System.out.println();
        MapLoader.RawNode rawRoot50k = MapLoader.replicate(rawRoot10k, 5);
        runSuite("50,000 NODES (5x replicated stress test)", rawRoot50k, 3, 15, 1, 3);
    }

    private static void runSuite(String title, MapLoader.RawNode rawRoot,
                                 int fastWarmup, int fastRuns,
                                 int jumperWarmup, int jumperRuns) {
        int nodeCount = MapLoader.countNodes(rawRoot);
        System.out.println("------------------------------------------------------------------------------------");
        System.out.println(" SUITE: " + title + " (" + nodeCount + " nodes)");
        System.out.println("------------------------------------------------------------------------------------");

        // --- 1. Index / Startup Build Times ---
        System.out.println("\n[1] Startup / Full Index Build Time (cold -> warm single pass):");

        // Current Jumper: SMap construction + SNode.init() on all nodes
        Node proxyRoot = MapLoader.wrapAsFreeplaneNode(rawRoot);
        long t0 = System.nanoTime();
        SMap sMap = new SMap(proxyRoot);
        long t1 = System.nanoTime();
        for (int i = 0; i < sMap.size(); i++) {
            sMap.get(i).init();
        }
        long t2 = System.nanoTime();
        double jumperSMapMs = ms(t1 - t0);
        double jumperInitMs = ms(t2 - t1);
        double jumperTotalMs = ms(t2 - t0);

        // Java Flat Index using Freeplane's HtmlUtils.htmlToPlain (exact same HTML parser as Jumper)
        long t3 = System.nanoTime();
        FlatColumnarIndex flatExact = FlatColumnarIndex.build(rawRoot, false);
        long t4 = System.nanoTime();
        double flatFreeplaneHtmlMs = ms(t4 - t3);

        // Java Flat Index using fast single-pass HTML stripper
        long t5 = System.nanoTime();
        FlatColumnarIndex flatFastHtml = FlatColumnarIndex.build(rawRoot, true);
        long t6 = System.nanoTime();
        double flatFastHtmlMs = ms(t6 - t5);

        // Trigram Inverted Index build (on top of Flat Index)
        long t7 = System.nanoTime();
        TrigramInvertedIndex trigramIndex = TrigramInvertedIndex.build(flatExact);
        long t8 = System.nanoTime();
        double trigramBuildMs = ms(t8 - t7);

        StaticGroovyFlatIndex groovyFlat = new StaticGroovyFlatIndex(flatExact);

        System.out.printf(Locale.US, "  Current Jumper (SMap build + SNode.init via Proxy/HtmlUtils): %8.1f ms  (SMap: %.1f ms, init: %.1f ms)%n",
                jumperTotalMs, jumperSMapMs, jumperInitMs);
        System.out.printf(Locale.US, "  Java Flat Index (direct NodeModel + Freeplane HtmlUtils)    : %8.1f ms  (%.1fx faster)%n",
                flatFreeplaneHtmlMs, jumperTotalMs / flatFreeplaneHtmlMs);
        System.out.printf(Locale.US, "  Java Flat Index (direct NodeModel + fast HTML stripper)     : %8.1f ms  (%.1fx faster)%n",
                flatFastHtmlMs, jumperTotalMs / flatFastHtmlMs);
        System.out.printf(Locale.US, "  Trigram Inverted Index (incremental build over Flat Index)  : %8.1f ms  (total w/ fast HTML: %.1f ms)%n",
                trigramBuildMs, flatFastHtmlMs + trigramBuildMs);

        // Pick realistic query terms directly from the loaded map
        List<Scenario> scenarios = buildScenarios(flatExact);

        // --- 2. Result Parity Verification ---
        System.out.println("\n[2] Result Parity Verification (unmodified Jumper vs Prototypes):");
        boolean allExact = true;
        for (Scenario sc : scenarios) {
            List<String> jumperIds = runJumperSearch(sMap, sc.query, sc.options, MAX_RESULTS);
            List<String> flatIds = flatExact.toIds(flatExact.search(sc.query, sc.options, MAX_RESULTS));
            List<String> groovyIds = sc.options.getUseRegex()
                    ? flatIds
                    : flatExact.toIds(groovyFlat.searchPlain(sc.query, sc.options, MAX_RESULTS));
            List<String> trigramIds = flatExact.toIds(trigramIndex.search(sc.query, sc.options, MAX_RESULTS));
            List<String> fastHtmlIds = flatFastHtml.toIds(flatFastHtml.search(sc.query, sc.options, MAX_RESULTS));

            boolean exactMatch = jumperIds.equals(flatIds)
                    && jumperIds.equals(groovyIds)
                    && jumperIds.equals(trigramIds);
            boolean fastHtmlSame = jumperIds.equals(fastHtmlIds);
            if (!exactMatch) allExact = false;

            System.out.printf(Locale.US, "  %-42s | hits=%3d | exact=%s | fastHtmlSame=%s%n",
                    sc.name, jumperIds.size(), exactMatch ? "OK" : "MISMATCH!", fastHtmlSame ? "OK" : "DIFF(" + fastHtmlIds.size() + ")");
            if (!exactMatch) {
                System.out.println("    Jumper : " + jumperIds.subList(0, Math.min(5, jumperIds.size())) + " (size " + jumperIds.size() + ")");
                System.out.println("    Flat   : " + flatIds.subList(0, Math.min(5, flatIds.size())) + " (size " + flatIds.size() + ")");
                System.out.println("    Trigram: " + trigramIds.subList(0, Math.min(5, trigramIds.size())) + " (size " + trigramIds.size() + ")");
            }
        }
        if (!allExact) {
            throw new AssertionError("Result parity check failed!");
        }

        // --- 3. Search Latency Comparison ---
        System.out.println("\n[3] Warm Search Latency (median ms per keystroke, maxResults=" + MAX_RESULTS + "):");
        System.out.println("  Scenario                                   |  Jumper (ms) | Java Flat (ms) | @CompileStatic | Trigram (ms) | Speedup (Flat / Tri)");
        System.out.println("  -------------------------------------------+--------------+----------------+----------------+--------------+---------------------");

        int blackhole = 0;
        for (Scenario sc : scenarios) {
            // Warmup & measure Jumper
            for (int w = 0; w < jumperWarmup; w++) {
                blackhole ^= runJumperSearchCount(sMap, sc.query, sc.options, MAX_RESULTS);
            }
            double[] jumperTimes = new double[jumperRuns];
            for (int r = 0; r < jumperRuns; r++) {
                long s = System.nanoTime();
                blackhole ^= runJumperSearchCount(sMap, sc.query, sc.options, MAX_RESULTS);
                jumperTimes[r] = ms(System.nanoTime() - s);
            }
            double jumperMed = median(jumperTimes);

            // Warmup & measure Java Flat
            for (int w = 0; w < fastWarmup; w++) {
                blackhole ^= flatExact.search(sc.query, sc.options, MAX_RESULTS).length;
            }
            double[] flatTimes = new double[fastRuns];
            for (int r = 0; r < fastRuns; r++) {
                long s = System.nanoTime();
                blackhole ^= flatExact.search(sc.query, sc.options, MAX_RESULTS).length;
                flatTimes[r] = ms(System.nanoTime() - s);
            }
            double flatMed = median(flatTimes);

            // Warmup & measure @CompileStatic Groovy Flat (skip for regex since it uses same regex helper)
            double groovyMed = -1.0;
            if (!sc.options.getUseRegex()) {
                for (int w = 0; w < fastWarmup; w++) {
                    blackhole ^= groovyFlat.searchPlain(sc.query, sc.options, MAX_RESULTS).length;
                }
                double[] groovyTimes = new double[fastRuns];
                for (int r = 0; r < fastRuns; r++) {
                    long s = System.nanoTime();
                    blackhole ^= groovyFlat.searchPlain(sc.query, sc.options, MAX_RESULTS).length;
                    groovyTimes[r] = ms(System.nanoTime() - s);
                }
                groovyMed = median(groovyTimes);
            }

            // Warmup & measure Trigram Index
            for (int w = 0; w < fastWarmup; w++) {
                blackhole ^= trigramIndex.search(sc.query, sc.options, MAX_RESULTS).length;
            }
            double[] trigramTimes = new double[fastRuns];
            for (int r = 0; r < fastRuns; r++) {
                long s = System.nanoTime();
                blackhole ^= trigramIndex.search(sc.query, sc.options, MAX_RESULTS).length;
                trigramTimes[r] = ms(System.nanoTime() - s);
            }
            double trigramMed = median(trigramTimes);

            String groovyCol = groovyMed < 0 ? "     (n/a)    " : String.format(Locale.US, "%11.3f ms", groovyMed);
            String triSpeedup = sc.options.getUseRegex()
                    ? String.format(Locale.US, "%6.1fx / (regex)", jumperMed / flatMed)
                    : String.format(Locale.US, "%6.1fx / %7.1fx", jumperMed / flatMed, jumperMed / trigramMed);

            System.out.printf(Locale.US, "  %-42s | %9.2f ms | %11.3f ms | %s | %9.3f ms | %s%n",
                    sc.name, jumperMed, flatMed, groovyCol, trigramMed, triSpeedup);
        }

        // Prevent dead-code elimination
        if (blackhole == Integer.MIN_VALUE) {
            System.out.println(blackhole);
        }
    }

    /**
     * Builds realistic query scenarios using actual words sampled from the map.
     */
    private static List<Scenario> buildScenarios(FlatColumnarIndex flat) {
        // Pick a deep node around 75% into the map so full-scan & transversal queries are realistic
        int deepNode = Math.min(flat.size - 1, (int) (flat.size * 0.75));
        // Walk up 2 levels to find a non-root ancestor with a good word
        int anc = flat.parentIdx[deepNode];
        if (anc > 0 && flat.parentIdx[anc] > 0) anc = flat.parentIdx[anc];

        String ancWord = pickWord(flat.coreLower[anc], 5, "abcde");
        String deepCoreWord = pickWord(flat.coreLower[deepNode], 5, "fghij");
        String deepDetailWord = pickWord(flat.detailsLower[deepNode], 6, "klmnop");
        String deepNoteWord = pickWord(flat.noteLower[deepNode], 6, "qrstuv");

        List<Scenario> list = new ArrayList<>();

        // Q1: Worst-case full scan (no matches, default options: transversal=true, all fields)
        list.add(new Scenario("Q1: No-match 1 term (full scan, all flds)", "zzzzq", defaultOptions()));

        // Q2: Rare 1-term match deep in map (full scan, all fields)
        list.add(new Scenario("Q2: Rare 1 term (full scan, all fields)", deepDetailWord, defaultOptions()));

        // Q3: Common 1-term match (stops at 200 hits, all fields)
        list.add(new Scenario("Q3: Common 1 term (stops @ 200 hits)", "d-a", defaultOptions()));

        // Q4: 3-word transversal query (ancestor core + self core + self details)
        list.add(new Scenario("Q4: 3-term transversal (branch search)",
                ancWord + " " + deepCoreWord + " " + deepDetailWord, defaultOptions()));

        // Q5: 3-word non-transversal query (same node: core + details + note)
        SearchOptions nonTrans = defaultOptions();
        nonTrans.setTransversal(false);
        list.add(new Scenario("Q5: 3-term non-transversal (all fields)",
                deepCoreWord + " " + deepDetailWord + " " + deepNoteWord, nonTrans));

        // Q6: Core-only 2-term transversal query (details/notes/attrs OFF)
        SearchOptions coreOnly = defaultOptions();
        coreOnly.setUseDetails(false);
        coreOnly.setUseNote(false);
        coreOnly.setUseAttributesName(false);
        coreOnly.setUseAttributesValue(false);
        list.add(new Scenario("Q6: 2-term transversal (core text only)",
                ancWord + " " + deepCoreWord, coreOnly));

        // Q7: Regex search (all fields, transversal=false)
        SearchOptions regexOpt = defaultOptions();
        regexOpt.setUseRegex(true);
        regexOpt.setTransversal(false);
        list.add(new Scenario("Q7: Regex search (all fields)", "t-[a-z]{11}\\s+[a-z]{10}", regexOpt));

        return list;
    }

    private static SearchOptions defaultOptions() {
        // Matches Jumper's default SearchOptions
        return new SearchOptions();
    }

    private static String pickWord(String text, int minLen, String fallback) {
        if (text == null) return fallback;
        for (String w : text.split("\\s+")) {
            // Strip prefix like "t-", "d-", "n-" if present for cleaner substring
            String clean = w;
            if (clean.length() >= minLen && !clean.contains("-")) {
                return clean;
            }
        }
        return fallback;
    }

    /**
     * Executes unmodified Jumper's exact SearchWorker.doInBackground() loop.
     */
    private static List<String> runJumperSearch(SMap sMap, String pattern, SearchOptions options, int maxResults) {
        Filter filter = new Filter(pattern, options);
        int n = sMap.size();
        for (int i = 0; i < n; i++) {
            sMap.get(i).clearPreviousSearch();
        }
        ArrayList<String> results = new ArrayList<>(Math.min(n, maxResults));
        for (int i = 0; i < n; i++) {
            SNode cand = sMap.get(i);
            if (filter.match(cand)) {
                results.add(cand.getId());
                if (results.size() == maxResults) break;
            }
        }
        return results;
    }

    private static int runJumperSearchCount(SMap sMap, String pattern, SearchOptions options, int maxResults) {
        Filter filter = new Filter(pattern, options);
        int n = sMap.size();
        for (int i = 0; i < n; i++) {
            sMap.get(i).clearPreviousSearch();
        }
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (filter.match(sMap.get(i))) {
                count++;
                if (count == maxResults) break;
            }
        }
        return count;
    }

    private static double median(double[] values) {
        double[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        int mid = copy.length / 2;
        if (copy.length % 2 == 1) return copy[mid];
        return (copy[mid - 1] + copy[mid]) / 2.0;
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }
}
