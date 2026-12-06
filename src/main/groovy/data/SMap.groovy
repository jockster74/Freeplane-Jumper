package lilive.jumper.data

import org.freeplane.api.Node
import org.freeplane.features.map.NodeModel
import org.freeplane.plugin.script.ScriptContext
import org.freeplane.plugin.script.proxy.AbstractProxy
import lilive.jumper.index.MapIndex
import lilive.jumper.index.MapIndexCache

/**
 * Wrapper around the persistent, flat columnar MapIndex.
 * Reuses cached index across Jumper invocations whenever the map is open in Freeplane.
 */
class SMap {

    final MapIndex index
    final ScriptContext scriptContext

    public SMap( Node anyNode ){
        if( ! anyNode ) throw new IllegalArgumentException( "node is not defined" )
        if( anyNode instanceof AbstractProxy && ((AbstractProxy) anyNode).getDelegate() instanceof NodeModel ){
            AbstractProxy proxy = (AbstractProxy) anyNode
            this.scriptContext = proxy.getScriptContext()
            NodeModel nm = (NodeModel) proxy.getDelegate()
            if( nm?.getMap() != null ){
                this.index = MapIndexCache.getOrBuild( nm.getMap() )
            } else {
                this.index = MapIndex.buildFromNodeModel( nm )
            }
        } else {
            this.scriptContext = null
            this.index = MapIndex.buildFromApiNode( anyNode )
        }
    }

    public int size(){
        return index.size
    }

    public int indexOf( Node node ){
        if( ! node ) return -1
        if( node instanceof AbstractProxy && ((AbstractProxy) node).getDelegate() instanceof NodeModel ){
            return index.indexOf( (NodeModel) ((AbstractProxy) node).getDelegate() )
        }
        return index.indexOf( node )
    }

    public SNode createSNode( int nodeIdx, MapIndex.QuerySpec querySpec = null ){
        return new SNode( index, nodeIdx, querySpec, scriptContext )
    }
}
