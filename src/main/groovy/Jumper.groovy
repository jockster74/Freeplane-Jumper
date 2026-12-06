package lilive.jumper

import groovy.json.JsonOutput
import groovy.json.JsonGenerator
import groovy.json.JsonSlurper
import java.awt.Rectangle
import org.freeplane.api.Node
import org.freeplane.features.filter.FilterController
import org.freeplane.features.map.NodeModel
import org.freeplane.plugin.script.proxy.AbstractProxy
import org.freeplane.plugin.script.proxy.Proxy
import org.freeplane.plugin.script.proxy.ScriptUtils
import lilive.jumper.data.SMap
import lilive.jumper.data.SNode
import lilive.jumper.data.SNodes
import lilive.jumper.search.SearchOptions
import lilive.jumper.search.SearchEngine
import lilive.jumper.search.SearchResultsCollector
import lilive.jumper.settings.LoadedSettings
import lilive.jumper.settings.DisplayResultsSettings
import lilive.jumper.display.components.Color
import lilive.jumper.display.windows.Gui
import lilive.jumper.utils.LogUtils
import javax.swing.SwingUtilities
import org.freeplane.core.ui.components.UITools

/**
 * The main class that control the application.
 * Usage: Jumper.start() create an instance and
 * display the GUI. Nothing else to do.
 */
class Jumper implements SearchResultsCollector {
    
    private Proxy.Controller c
    private Node initialNode // Selected node in the map when Jumper starts
    
    // Backed by persistent flat columnar MapIndex:
    private SMap sMap                  // Persistent flat index of the Freeplane map
    private int initialNodeIdx = -1    // Index of initialNode inside sMap
    private int[] candidateIndices = new int[0] // Indices of nodes where to search
    private SNodes results             // The SNodes that match (<=200)

    SearchEngine searchEngine
    
    private Gui gui
    
    // The search pattern
    private String searchPattern
    // The previously jumped patterns:
    private ArrayList<String> history = []
    private int historyIdx = 0
    private final int historyMaxSize = 200

    // Define the search method (regex, case sensitive, etc)
    private SearchOptions searchOptions = new SearchOptions()

    // Control the nodes where to search:
    final int ALL_NODES = 0
    final int SIBLINGS = 1
    final int DESCENDANTS = 2
    final int SIBLINGS_AND_DESCENDANTS = 3
    private int candidatesType = ALL_NODES
    private boolean discardClones = false
    private boolean discardHiddenNodes = true

    // Settings loaded during initialization
    LoadedSettings loadedSettings
    
    // Used to select a node in the map as the user select one of the results:
    private Node mapSelectedNode // The node to select (and center) in the map
    private ArrayList<Boolean> ancestorsFolding // The folding state of its ancestors
    
    // Node where to jump when jumper close
    private Node jumpToNode

    // Class instance created by start()
    private static Jumper instance
    public static Jumper get(){ return instance }

    
    
    //////////////////////////////////////////////////////////////////
    // Main public functions /////////////////////////////////////////
    //////////////////////////////////////////////////////////////////

    /**
     * Start Jumper. Display the GUI. Nothing else to do to start Jumper.
     * Thread: FST (see CODE_OVERVIEW.md)
     */
    public static void start(){
        if( instance ) throw new Exception( "Jumper already started" )
        instance = new Jumper()
        instance.init()
    }

    // Jump to the user selected node (if any) and close the GUI
    public void end(){
        gui?.stopDebounceTimer()
        searchEngine.turnOff()
        saveSettings()
        gui.dispose()
        if( jumpToNode ) selectMapNode( jumpToNode )
        else selectMapNode( initialNode )
        instance = null
    }

    // Filter the candidates to find the pattern
    public void search(){
        searchEngine.startSearch()
    }

    // One step backward in patterns history. Update the GUI.
    public void selectPreviousPattern(){
        if( historyIdx <= 0 ) return
        historyIdx--
        gui.setPatternText( history[ historyIdx ] )
    }
    
    // One step forward in patterns history. Update the GUI.
    public void selectNextPattern(){
        if( historyIdx >= history.size() ) return
        historyIdx++
        if( historyIdx == history.size() ) gui.setPatternText( "" )
        else gui.setPatternText( history[ historyIdx ] )
    }
    
    // Try to select the initial selected node in the GUI nodes list.
    public void selectDefaultResult(){
        if( ! results ) return
        int selectIdx = results.findIndexOf{ it.nodeIdx == initialNodeIdx }
        if( selectIdx < 0 ) selectIdx = 0
        gui.setSelectedResult( selectIdx, true )
    }

    // Select a node in the Freeplane map, and center the view around it.
    public void selectMapNode( Node node ){

        if( mapSelectedNode && node == mapSelectedNode ) return
        // Restore folding state of the branch of the previously selected node  
        restoreFolding()

        // Save folding state of the branch of the new selected node
        ancestorsFolding = new ArrayList<Boolean>()
        Node n = node
        while( n = n.parent )
            ancestorsFolding << n.isFolded()
        
        c.select( node )
        c.centerOnNode( node )
        mapSelectedNode = node
    }

    //////////////////////////////////////////////////////////////////
    // Accessors /////////////////////////////////////////////////////
    //////////////////////////////////////////////////////////////////

    public Gui getGui(){
        return gui
    }

    // Return the whole SMap
    public SMap getSMap(){
        return sMap
    }
    
    // Return the indices of nodes to search
    public int[] getCandidateIndices(){
        return candidateIndices
    }
    
    public String getSearchPattern(){
        return searchPattern
    }
    
    public void setSearchPattern( String pattern ){
        if( pattern.equals( searchPattern ) ) return
        searchPattern = pattern
        search()
    }
    
    public SearchOptions getSearchOptions(){
        return searchOptions
    }


    //////////////////////////////////////////////////////////////////
    // Search options accessors //////////////////////////////////////
    //////////////////////////////////////////////////////////////////

    // Define which nodes to search in
    // (all the map ? siblings of selected node ? etc)
    public void setCandidatesType( int type ){
        int previous = candidatesType
        candidatesType = type
        gui.updateOptions()
        if( previous != type ){
            updateCandidates()
            search()
        }
    }

    public int getCandidatesType(){
        return candidatesType
    }

    // Use regex search ?
    public void setRegexSearch( boolean value ){
        boolean previous = searchOptions.useRegex
        searchOptions.useRegex = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Use case sentitive search ?
    public void setCaseSensitiveSearch( boolean value ){
        boolean previous = searchOptions.caseSensitive
        searchOptions.caseSensitive = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search patterns only at the beginning of the texts ?
    public void setSearchFromStart( boolean value ){
        boolean previous = searchOptions.fromStart
        searchOptions.fromStart = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Break the search string into multiple units ?
    public void setSplitPattern( boolean value ){
        boolean previous = searchOptions.splitPattern
        searchOptions.splitPattern = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search pattern units across branches ?
    public void setTransversalSearch( boolean value ){
        boolean previous = searchOptions.transversal
        searchOptions.transversal = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search in nodes details ?
    public void setDetailsSearch( boolean value ){
        boolean previous = searchOptions.useDetails
        searchOptions.useDetails = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search in nodes notes ?
    public void setNoteSearch( boolean value ){
        boolean previous = searchOptions.useNote
        searchOptions.useNote = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search in nodes attributes names ?
    public void setAttributesNameSearch( boolean value ){
        boolean previous = searchOptions.useAttributesName
        searchOptions.useAttributesName = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search in nodes attributes values ?
    public void setAttributesValueSearch( boolean value ){
        boolean previous = searchOptions.useAttributesValue
        searchOptions.useAttributesValue = value
        gui.updateOptions()
        if( previous != value ) search()
    }

    // Search un all nodes details (details, notes, attributes) ?
    public void setAllDetailsSearch( boolean check ){
        searchOptions.with{
            if( check && allDetailsTrue() ) return
            if( ! check && allDetailsFalse() ) return
            useDetails         = check
            useNote            = check
            useAttributesName  = check
            useAttributesValue = check
            gui.updateOptions()
            search()
        }
    }

    // Search only once in clones.
    // (not such a good choice  with transversal search)
    public void setDiscardClones( boolean value ){
        boolean previous = discardClones
        discardClones = value
        gui.updateOptions()
        if( previous != value ){
            updateCandidates()
            search()
        }
    }

    public boolean getDiscardClones(){
        return discardClones
    }

    // Do not search the nodes hidden because of Freeplane filters
    public void setDiscardHiddenNodes( boolean value ){
        boolean previous = discardHiddenNodes
        discardHiddenNodes = value
        gui.updateOptions()
        if( previous != value ){
            updateCandidates()
            search()
        }
    }

    public boolean getDiscardHiddenNodes(){
        return discardHiddenNodes
    }


    
    //////////////////////////////////////////////////////////////////
    // SearchResultsCollector functions //////////////////////////////
    //////////////////////////////////////////////////////////////////

    public void onSearchStarted( boolean unfiltered ){
        results.clear()
        gui.clearResults()
    }

    public void addResults( List<SNode> newResults, boolean unfiltered, boolean done ){
        results.addAll( newResults )
        gui.addResults( newResults, candidateIndices.length, unfiltered, ! done )
    }

    public void onSearchCompleted( boolean unfiltered, boolean maxReached ){
        gui.onSearchCompleted( candidateIndices.length, unfiltered, maxReached )
        selectDefaultResult()
    }
    
    
    //////////////////////////////////////////////////////////////////
    // Private functions /////////////////////////////////////////////
    //////////////////////////////////////////////////////////////////

    // Private constructor. The unique instance is created by start()
    private Jumper(){}

    /**
     * Initialize and display the GUI.
     * Thread: FST
     */
    private void init(){

        LogUtils.init()

        /* Development only feature.
         Throw java.security.AccessControlException  when used in
         packaged addon. Probably because this is shared with
         Freeplane.
        Thread.setDefaultUncaughtExceptionHandler(
            new Thread.UncaughtExceptionHandler(){
                @Override
                public void uncaughtException( Thread t, Throwable e ){
                    LogUtils.warn( "Error: ${e}")
                    UITools.informationMessage( "Sorry ! Jumper internal error.")
                    end()
                }
            }
        )*/

        initialNode = ScriptUtils.node()
        c = ScriptUtils.c()

        sMap = new SMap( initialNode )
        initialNodeIdx = sMap.indexOf( initialNode )

        results = new SNodes()
        searchEngine = new SearchEngine()

        loadedSettings = loadSettings()

        updateCandidates()
        searchEngine.turnOn( this )
        gui = new Gui( loadedSettings, { onGUIReady() } )
    }

    /**
     * Called after GUI creation.
     * Thread: EDT
     */
    private void onGUIReady(){

        boolean showUnfilteredList = true
        if( gui.drs.recallLastPattern ){
            showUnfilteredList = ! recallLastPattern(
                loadedSettings.currentPattern,
                loadedSettings.saveTime,
                gui.drs.lastPatternDuration
            )
        }

        if( showUnfilteredList ) search()
        
        gui.show()
    }
    
    // Save all options and state for the new Jumper.start()
    private void saveSettings(){
        
        File file = getSettingsFile()
        
        DisplayResultsSettings drs = gui.drs
        
        Map data = [
            candidatesType     : candidatesType,
            discardClones      : discardClones,
            discardHiddenNodes : discardHiddenNodes,
            history            : history,
            currentPattern     : gui.getPatternText() ?: null,
            saveTime           : System.currentTimeMillis() / 1000,
            searchOptions      : searchOptions,
            gui                : gui.getSaveMap()
        ]

        try{ 
            JsonGenerator.Options options = new JsonGenerator.Options()
            options.addConverter( DisplayResultsSettings ){
                DisplayResultsSettings settings, String key ->
                settings.toMap()
            }
            options.addConverter( Color ){
                Color color, String key ->
                color.toString()
            }
            JsonGenerator generator = options.build()
            String json = generator.toJson( data )
            file.write( JsonOutput.prettyPrint( json ) )
        } catch( Exception e){
            LogUtils.warn( "Unable to save the settings : $e")
        }
    }

    // Load all options and states from the last Jumper
    private LoadedSettings loadSettings(){

        if( gui ) throw new Exception( "Load settings before gui creation" )
        
        LoadedSettings settings = new LoadedSettings()
        
        File file = getSettingsFile()
        if( ! file.exists() ) return settings

        settings.winBounds = new Rectangle()
        try{
            Map s = new JsonSlurper().parseText( file.text )
            candidatesType = s.candidatesType ?: candidatesType
            if( s.discardClones      != null ) discardClones            = s.discardClones
            if( s.discardHiddenNodes != null ) discardHiddenNodes       = s.discardHiddenNodes
            if( s.searchOptions      != null ) searchOptions            = new SearchOptions( s.searchOptions )
            if( s.currentPattern     != null ) settings.currentPattern  = s.currentPattern
            if( s.saveTime           != null ) settings.saveTime        = s.saveTime
            history = s.history ?: history
            if( s.gui ) s.gui.with{
                if( showOptions != null ) settings.showOptions = showOptions
                if( drs ) settings.drs = DisplayResultsSettings.fromMap( drs )
                settings.winBounds.x      = rect?.x      ?: 0
                settings.winBounds.y      = rect?.y      ?: 0
                settings.winBounds.width  = rect?.width  ?: 0
                settings.winBounds.height = rect?.height ?: 0
            }
        } catch( Exception e){
            LogUtils.warn( "Unable to load the settings : $e")
        }

        historyIdx = history.size()
        if( settings.winBounds.width <= 0 ) settings.winBounds = null

        return settings
    }

    // Return the file used to load and save the settings
    private File getSettingsFile(){
        File file = new File(
            c.getUserDirectory().toString()
            + File.separator
            + 'lilive_jumper.json'
        )
    }

    // Update the candidates, according to the selected options.
    private void updateCandidates(){
        if( sMap == null ) return

        Node viewRoot = null
        NodeModel viewRootModel = null
        org.freeplane.features.filter.Filter fpFilter = null

        if( discardHiddenNodes ){
            try{
                viewRoot = c?.viewRoot
                if( viewRoot instanceof AbstractProxy && ((AbstractProxy) viewRoot).getDelegate() instanceof NodeModel ){
                    viewRootModel = (NodeModel) ((AbstractProxy) viewRoot).getDelegate()
                }
            } catch( Throwable ignored ){}
            if( sMap.index.mapModel != null ){
                try{
                    fpFilter = FilterController.getFilter( sMap.index.mapModel )
                } catch( Throwable ignored ){}
            }
        }

        candidateIndices = sMap.index.buildCandidates(
            candidatesType,
            initialNodeIdx,
            discardClones,
            discardHiddenNodes,
            viewRootModel,
            fpFilter,
            viewRoot
        )
    }

    // Add a pattern to history. If already in, put it at most recent position.
    private void addToHistory( String pattern ){
        if( ! pattern ) return
        history.remove( pattern )
        history << pattern
        if( history.size() > historyMaxSize ) history = history[ (-historyMaxSize)..-1]
    }

    /**
     * Fill the pattern text field with its value when Jumper was
     * closed. Do nothing if too much time passed since Jumper was
     * closed.
     *
     * @param lastPattern     The text that was in the text field when
     *                        Jumper was closed.
     * @param patternTime     The time in seconds when Jumper was closed.
     * @param patternDuration Do not touch the text field if more than
     *                        this number of seconds has past since
     *                        Jumper was closed.
     * @return False if the last pattern was not recalled for some
     *         reason, true otherwise.    
     */
    private boolean recallLastPattern(
        String lastPattern,
        Integer patternTime,
        int patternDuration
    ){
        if( ! lastPattern ) return false
        if(
            patternTime != null
            && patternDuration != 0
            && System.currentTimeMillis() / 1000 > patternTime + patternDuration
        ){
            return false
        }
        if( history && history.last() == lastPattern ) selectPreviousPattern()
        else gui.setPatternText( lastPattern )
        return true
    }

    /**
     * Restore folding state of the branch of selected node in the
     * view, before it was selected by selectMapNode()
     */
    private void restoreFolding(){
        if( mapSelectedNode ){
            Node n = mapSelectedNode
            while( n = n.parent ) n.setFolded( ancestorsFolding.pop() )
        }
    }

    /**
     * Select jumpToNode, center the view around it, and close Jumper.
     */
    private void jumpToSelectedResult(){
        int idx = gui.getSelectedResult()
        if( idx >= 0 ){
            addToHistory( gui.getPatternText() )
            jumpToNode = results[ idx ].node
            end()
        }
    }
    
}
