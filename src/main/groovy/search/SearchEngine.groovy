package lilive.jumper.search

import java.util.List
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingWorker
import org.freeplane.core.ui.components.UITools
import lilive.jumper.Jumper
import lilive.jumper.data.SMap
import lilive.jumper.data.SNode
import lilive.jumper.index.MapIndex
import lilive.jumper.utils.LogUtils

/**
 * Asynchronous search engine backed by MapIndex.
 *
 * Fixes from original version:
 * - Properly shuts down its daemon ExecutorService in turnOff() (eliminates thread leak).
 * - Checks cancellation + search generation sequence before touching EDT results (no stale results/flicker).
 * - Delivers all <=200 results in a single batch (eliminates O(R^2) Swing HTML JList relayout).
 * - Zero per-node mutations during search (eliminates background-thread vs EDT data races).
 */
class SearchEngine {

    static final public int numResultsMax = 200

    class SearchWorker extends SwingWorker< List<SNode>, Void > {

        private final long seq
        private final int[] candidates
        private final SMap sMap
        private final MapIndex.QuerySpec querySpec
        private final SearchResultsCollector collector
        private final AtomicBoolean cancelled = new AtomicBoolean( false )
        private volatile boolean maxReached = false

        SearchWorker(
            long seq,
            int[] candidates,
            SMap sMap,
            MapIndex.QuerySpec querySpec,
            SearchResultsCollector collector
        ){
            this.seq = seq
            this.candidates = candidates
            this.sMap = sMap
            this.querySpec = querySpec
            this.collector = collector
        }

        void abort(){
            cancelled.set( true )
            cancel( false )
        }

        @Override
        protected List<SNode> doInBackground(){
            if( cancelled.get() || isCancelled() ) return Collections.emptyList()
            try{
                MapIndex.SearchResult res = sMap.index.search(
                    candidates, querySpec, SearchEngine.numResultsMax, cancelled
                )
                if( cancelled.get() || isCancelled() ) return Collections.emptyList()
                maxReached = res.maxReached
                int[] matched = res.matchedIndices
                ArrayList<SNode> out = new ArrayList<SNode>( matched.length )
                for( int i = 0; i < matched.length; i++ ){
                    out.add( sMap.createSNode( matched[ i ], querySpec ) )
                }
                return out
            } catch( Exception e ){
                LogUtils.warn( "Search error: ${e}" )
                e.printStackTrace()
                return Collections.emptyList()
            }
        }

        @Override
        protected void done(){
            if( cancelled.get() || isCancelled() || seq != currentSeq.get() ) return
            try{
                List<SNode> matched = get()
                boolean unfiltered = querySpec.isUnfiltered()
                collector.onSearchStarted( unfiltered )
                if( ! matched.isEmpty() ){
                    collector.addResults( matched, unfiltered, true )
                }
                collector.onSearchCompleted( unfiltered, maxReached )
            } catch( Exception e ){
                if( ! cancelled.get() && ! isCancelled() ){
                    LogUtils.warn( "Search completion error: ${e}" )
                    e.printStackTrace()
                    UITools.informationMessage( "Sorry ! Jumper internal error." )
                }
            }
        }
    }

    private boolean isStarted = false
    private Jumper jumper
    private SearchWorker currentWorker
    private final AtomicLong currentSeq = new AtomicLong( 0L )
    private ExecutorService executor

    public SearchEngine(){
        executor = Executors.newSingleThreadExecutor( new ThreadFactory(){
            @Override
            public Thread newThread( Runnable r ){
                Thread t = new Thread( r, "Jumper-SearchWorker" )
                t.setDaemon( true )
                return t
            }
        })
    }

    public void turnOn( Jumper jumper ){
        if( isStarted ) return
        if( ! jumper.sMap ) throw new Exception( "Initialize Jumper SMap before turn on the engine." )
        isStarted = true
        this.jumper = jumper
    }

    public void turnOff(){
        if( ! isStarted ) return
        isStarted = false
        stopWork()
        if( executor != null ){
            executor.shutdownNow()
            executor = null
        }
    }

    public void startSearch(){
        if( ! isStarted ) throw new Exception( "Start Jumper search engine before calling startSearch()." )
        if( jumper.candidateIndices == null ) throw new Exception( "Initialize Jumper candidates before calling startSearch()." )

        stopWork()

        SearchOptions opts = jumper.searchOptions
        MapIndex.QuerySpec querySpec = MapIndex.compileQuery(
            jumper.searchPattern,
            opts.useRegex,
            opts.caseSensitive,
            opts.fromStart,
            opts.splitPattern,
            opts.transversal,
            opts.useDetails,
            opts.useNote,
            opts.useAttributesName,
            opts.useAttributesValue
        )

        long seq = currentSeq.incrementAndGet()
        SearchWorker worker = new SearchWorker(
            seq,
            jumper.candidateIndices,
            jumper.sMap,
            querySpec,
            jumper
        )
        currentWorker = worker
        executor.submit( worker )
    }

    private void stopWork(){
        currentSeq.incrementAndGet()
        if( currentWorker != null ){
            currentWorker.abort()
            currentWorker = null
        }
    }
}
