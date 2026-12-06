package lilive.jumper.data

import org.freeplane.api.Node
import org.freeplane.core.util.HtmlUtils
import org.freeplane.plugin.script.ScriptContext
import org.freeplane.plugin.script.proxy.ProxyFactory
import lilive.jumper.Jumper
import lilive.jumper.index.MapIndex
import lilive.jumper.search.Interval
import lilive.jumper.display.components.Highlight

/**
 * Lightweight view model for a matched node in the Jumper results list.
 *
 * Backed by an immutable snapshot of (MapIndex, nodeIdx, QuerySpec) so:
 * - Zero SNode objects are created during scanning of 10,000+ nodes (only for <=200 results).
 * - Highlights and HTML strings are computed lazily on the EDT only for actually rendered cells.
 * - No mutable search state is shared between background worker threads and the EDT.
 */
class SNode {

    private final MapIndex index
    private final int nodeIdx
    private final MapIndex.QuerySpec querySpec
    private final ScriptContext scriptContext

    private Node cachedNode

    private String coreDisplay
    private String detailsDisplay
    private String noteDisplay
    private String attributesDisplay

    private Highlight textHighlight
    private Highlight detailsHighlight
    private Highlight noteHighlight
    private ArrayList<Highlight> namesHighlights
    private ArrayList<Highlight> valuesHighlights
    private boolean highlightReady = false

    private boolean coreDisplayInvalidated = true
    private boolean detailsDisplayInvalidated = true
    private boolean noteDisplayInvalidated = true
    private boolean attributesDisplayInvalidated = true

    SNode( MapIndex index, int nodeIdx, MapIndex.QuerySpec querySpec, ScriptContext scriptContext = null ){
        this.index = index
        this.nodeIdx = nodeIdx
        this.querySpec = querySpec
        this.scriptContext = scriptContext
    }

    public int getNodeIdx(){
        return nodeIdx
    }

    public Node getNode(){
        if( cachedNode != null ) return cachedNode
        if( index.apiNodes != null ){
            cachedNode = index.apiNodes[ nodeIdx ]
        } else if( index.nodeModels != null ){
            cachedNode = ProxyFactory.createNode( index.nodeModels[ nodeIdx ], scriptContext )
        }
        return cachedNode
    }

    public String getText(){
        return index.core[ nodeIdx ] ?: ""
    }

    public String getId(){
        return index.ids[ nodeIdx ] ?: ""
    }

    public int getLevel(){
        return index.levels[ nodeIdx ]
    }

    @Override
    public String toString(){
        return getText()
    }

    @Override
    public boolean equals( Object obj ){
        if( this.is( obj ) ) return true
        if( !( obj instanceof SNode ) ) return false
        SNode other = (SNode) obj
        return this.index.is( other.index ) && this.nodeIdx == other.nodeIdx
    }

    @Override
    public int hashCode(){
        return nodeIdx
    }

    public void invalidateDisplay( boolean recursive = false ){
        coreDisplayInvalidated = true
        detailsDisplayInvalidated = true
        noteDisplayInvalidated = true
        attributesDisplayInvalidated = true
    }

    public String getCoreDisplay(){
        if( ! highlightReady ) updateHighlight()
        if( coreDisplayInvalidated ) updateCoreDisplayText()
        return coreDisplay
    }

    public String getDetailsDisplay(){
        if( ! highlightReady ) updateHighlight()
        if( detailsDisplayInvalidated ) updateDetailsDisplayText()
        return detailsDisplay
    }

    public String getNoteDisplay(){
        if( ! highlightReady ) updateHighlight()
        if( noteDisplayInvalidated ) updateNoteDisplayText()
        return noteDisplay
    }

    public String getAttributesDisplay(){
        if( ! highlightReady ) updateHighlight()
        if( attributesDisplayInvalidated ) updateAttributesDisplayText()
        return attributesDisplay
    }

    // -------------------------------------------------------------------------
    // Lazy Highlighting & HTML Display Formatting (only runs for rendered cells)
    // -------------------------------------------------------------------------

    private void updateHighlight(){
        if( querySpec == null || querySpec.isUnfiltered() ){
            highlightReady = true
            return
        }

        textHighlight = buildHighlight(
            MapIndex.findMatchSpans( index.core[ nodeIdx ], index.coreLower[ nodeIdx ], querySpec )
        )

        if( querySpec.useDetails && index.details[ nodeIdx ] != null ){
            detailsHighlight = buildHighlight(
                MapIndex.findMatchSpans( index.details[ nodeIdx ], index.detailsLower[ nodeIdx ], querySpec )
            )
        }

        if( querySpec.useNote && index.note[ nodeIdx ] != null ){
            noteHighlight = buildHighlight(
                MapIndex.findMatchSpans( index.note[ nodeIdx ], index.noteLower[ nodeIdx ], querySpec )
            )
        }

        String[] names = index.attrNames[ nodeIdx ]
        if( names != null ){
            if( querySpec.useAttributesName ){
                String[] namesLower = index.attrNamesLower[ nodeIdx ]
                namesHighlights = buildHighlightList( names, namesLower )
            }
            if( querySpec.useAttributesValue ){
                String[] vals = index.attrValues[ nodeIdx ]
                String[] valsLower = index.attrValuesLower[ nodeIdx ]
                valuesHighlights = buildHighlightList( vals, valsLower )
            }
        }

        highlightReady = true
    }

    private ArrayList<Highlight> buildHighlightList( String[] texts, String[] lowerTexts ){
        if( texts == null || texts.length == 0 ) return null
        int cnt = 0
        ArrayList<Highlight> hls = new ArrayList<Highlight>( texts.length )
        for( int i = 0; i < texts.length; i++ ){
            Highlight hl = buildHighlight( MapIndex.findMatchSpans( texts[ i ], lowerTexts[ i ], querySpec ) )
            if( hl != null ) cnt++
            hls.add( hl )
        }
        return cnt == 0 ? null : hls
    }

    private static Highlight buildHighlight( int[] spans ){
        if( spans == null || spans.length == 0 ) return null
        ArrayList<Interval> parts = new ArrayList<Interval>( spans.length >>> 1 )
        for( int i = 0; i < spans.length; i += 2 ){
            parts.add( new Interval( spans[ i ], spans[ i + 1 ] ) )
        }
        return new Highlight( parts ).sorted()
    }

    private void updateCoreDisplayText(){
        Jumper J = Jumper.get()
        String text = index.core[ nodeIdx ] ?: ""
        String body
        if( textHighlight != null ){
            body = getHighlightedText( text, textHighlight, J.gui.drs.nodeDisplayLength, true )
        } else {
            body = getTruncatedText( text, J.gui.drs.nodeDisplayLength, J.gui.drs.showNodesLevel )
        }
        coreDisplay = "<html><nobr>${getAncestorsDisplayText()}${body}</nobr></html>"
        coreDisplayInvalidated = false
    }

    private void updateDetailsDisplayText(){
        Jumper J = Jumper.get()
        if( detailsHighlight != null && index.details[ nodeIdx ] != null ){
            String h = getHighlightedText( index.details[ nodeIdx ], detailsHighlight, J.gui.drs.nodeDisplayLength, true )
            detailsDisplay = "<html><nobr>Details: ${h}</nobr></html>"
        } else {
            detailsDisplay = ""
        }
        detailsDisplayInvalidated = false
    }

    private void updateNoteDisplayText(){
        Jumper J = Jumper.get()
        if( noteHighlight != null && index.note[ nodeIdx ] != null ){
            String h = getHighlightedText( index.note[ nodeIdx ], noteHighlight, J.gui.drs.nodeDisplayLength, true )
            noteDisplay = "<html><nobr>Note: ${h}</nobr></html>"
        } else {
            noteDisplay = ""
        }
        noteDisplayInvalidated = false
    }

    private void updateAttributesDisplayText(){
        Jumper J = Jumper.get()
        String[] names = index.attrNames[ nodeIdx ]
        String[] values = index.attrValues[ nodeIdx ]
        if( ( namesHighlights != null || valuesHighlights != null ) && names != null ){
            StringBuilder sb = new StringBuilder( 128 )
            String markHex = J.gui.drs.attributesMarkColor.hex
            int nameMax = J.gui.drs.nameDisplayLength
            int valMax = J.gui.drs.valueDisplayLength
            for( int i = 0; i < names.length; i++ ){
                Highlight nameHL = namesHighlights != null ? namesHighlights.get( i ) : null
                Highlight valueHL = valuesHighlights != null ? valuesHighlights.get( i ) : null
                if( nameHL != null || valueHL != null ){
                    String n = nameHL != null
                        ? getHighlightedText( names[ i ], nameHL, nameMax, false )
                        : getTruncatedText( names[ i ], nameMax )
                    String v = valueHL != null
                        ? getHighlightedText( values[ i ], valueHL, valMax, true )
                        : getTruncatedText( values[ i ], valMax )
                    if( sb.length() > 0 ){
                        sb.append( " <font style='color:" ).append( markHex ).append( ";'>\u25cf</font> " )
                    }
                    sb.append( n ).append( " : <i>" ).append( v ).append( "</i>" )
                }
            }
            attributesDisplay = "<html><nobr>Attributes : ${sb.toString()}</nobr></html>"
        } else {
            attributesDisplay = ""
        }
        attributesDisplayInvalidated = false
    }

    private String getHighlightedText( String text, Highlight hl, int maxLength, boolean stripBeginning ){
        int start = 0
        if( stripBeginning ){
            int before = (int)( (float)maxLength / 5f )
            if( before > 15 ) before = 15
            start = hl.start - before
            if( start < 2 ) start = 0
        }

        int end = start + maxLength
        if( end > text.length() ) end = text.length()

        int length = end - start
        int m = Math.min( 100, maxLength )
        if( start > 0 && length < m ){
            start -= m - length
            if( start < 2 ) start = 0
        }

        Interval displayed = new Interval( start, end )
        int i = start
        String style = "style='background-color:${Jumper.get().gui.drs.highlightColor.hex};'"
        StringBuilder result = new StringBuilder( ( end - start ) + 64 )
        if( start > 0 ) result.append( '\u2026' )

        for( Interval part : hl.getParts() ){
            Interval itv = part.getIntersection( displayed )
            if( itv == null ) continue
            if( itv.start > i ){
                result.append( HtmlUtils.toHTMLEscapedText( text.substring( i, itv.start ) ) )
            }
            String t = HtmlUtils.toHTMLEscapedText( text.substring( itv.start, itv.end ) )
            result.append( "<font " ).append( style ).append( '>' ).append( t ).append( "</font>" )
            i = itv.end
        }
        if( i < end ){
            result.append( HtmlUtils.toHTMLEscapedText( text.substring( i, end ) ) )
        }
        if( end < text.length() ) result.append( '\u2026' )

        return result.toString()
    }

    private String getTruncatedText( String text, int maxLength, boolean addLevel = false ){
        if( ! text ) return ""
        String t = text
        if( t.length() > maxLength ) t = t.substring( 0, maxLength - 1 ) + "\u2026"
        t = HtmlUtils.toHTMLEscapedText( t )
        if( addLevel ){
            int lvl = getLevel()
            t = "<font style='color:${Jumper.get().gui.drs.levelMarkColor.hex};'><b>${'\u00bb' * lvl}</b></font> ${t}"
        }
        return t
    }

    private String getAncestorsDisplayText(){
        Jumper J = Jumper.get()
        int p = index.parentIdx[ nodeIdx ]
        if( p < 0 || !( J.searchOptions.transversal || J.gui.drs.showNodesLevel ) ){
            return ""
        }

        boolean transversal = J.searchOptions.transversal && querySpec != null && ! querySpec.isUnfiltered()
        String levelHex = J.gui.drs.levelMarkColor.hex
        int ancMaxLen = J.gui.drs.ancestorDisplayLength
        String s = ""
        int cnt = 0

        while( p > 0 ){
            Highlight ancHL = transversal
                ? buildHighlight( MapIndex.findMatchSpans( index.core[ p ], index.coreLower[ p ], querySpec ) )
                : null
            if( ancHL == null ){
                cnt++
            } else {
                String shortTxt = getHighlightedText( index.core[ p ], ancHL, ancMaxLen, false )
                String arrows = '\u00bb' * ( cnt + 1 )
                s = "${shortTxt} <font style='color:${levelHex};'><b>${arrows}</b></font> ${s}"
                cnt = 0
            }
            p = index.parentIdx[ p ]
        }
        if( cnt > 0 && J.gui.drs.showNodesLevel ){
            s = "<font style='color:${levelHex};'><b>${'\u00bb' * cnt}</b></font> ${s}"
        }
        return s
    }
}
