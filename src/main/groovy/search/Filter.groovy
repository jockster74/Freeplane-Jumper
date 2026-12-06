package lilive.jumper.search

import java.util.regex.PatternSyntaxException
import lilive.jumper.index.MapIndex

/**
 * Legacy helper retained for API compatibility; search execution now runs directly on MapIndex.
 */
class Filter implements Cloneable {

    private Set< Pattern > patterns
    private SearchOptions options

    public Filter( String pattern, SearchOptions options ){
        this.options = (SearchOptions) options.clone()
        Set<String> units = splitPattern( pattern, options )
        patterns = new LinkedHashSet<Pattern>()
        int i = 0
        units.each{ String exp ->
            if( ! options.useRegex ) exp = java.util.regex.Pattern.quote( exp )
            if( options.fromStart ) exp = "^$exp"
            if( ! options.caseSensitive ) exp = "(?i)$exp"
            try {
                patterns << new Pattern( exp, i++ )
            } catch ( PatternSyntaxException ignored ){}
        }
    }

    public String toString(){
        return "Filter " + patterns.collect{ it.toString() }.join( "," )
    }

    public boolean asBoolean(){
        return ! patterns.isEmpty()
    }

    private Set<String> splitPattern( String pattern, SearchOptions options ){
        String[] terms = MapIndex.splitTerms( pattern, options.splitPattern, options.fromStart, options.transversal )
        return new LinkedHashSet<String>( Arrays.asList( terms ) )
    }
}
