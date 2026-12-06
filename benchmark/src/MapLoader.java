import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import org.freeplane.api.Attributes;
import org.freeplane.api.Convertible;
import org.freeplane.api.Node;
import org.freeplane.core.util.HtmlUtils;

/**
 * Loads a Freeplane .mm file into an in-memory tree of RawNode records and
 * provides a faithful org.freeplane.api.Node proxy adapter (using Freeplane's
 * real HtmlUtils.htmlToPlain) so the unmodified Jumper classes can run directly
 * against test/Big test map.mm outside the Freeplane GUI.
 */
public final class MapLoader {

    public static final class RawNode {
        public final String id;
        public String rawText = "";
        public String rawDetails = null;
        public String rawNote = null;
        public ArrayList<String> attrNames = null;
        public ArrayList<String> attrValues = null;
        public final RawNode parent;
        public final ArrayList<RawNode> children = new ArrayList<>();
        public final int level;

        public RawNode(String id, RawNode parent, int level) {
            this.id = id != null ? id : "";
            this.parent = parent;
            this.level = level;
        }
    }

    public static RawNode load(File mmFile) throws Exception {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);

        try (InputStream in = new BufferedInputStream(new FileInputStream(mmFile), 65536)) {
            XMLStreamReader r = factory.createXMLStreamReader(in, "UTF-8");
            ArrayList<RawNode> stack = new ArrayList<>();
            RawNode root = null;
            String richType = null;
            StringBuilder richBuf = null;
            int richDepth = 0;

            while (r.hasNext()) {
                int ev = r.next();
                if (richType != null) {
                    if (ev == XMLStreamConstants.START_ELEMENT) {
                        richDepth++;
                        richBuf.append('<').append(r.getLocalName());
                        int ac = r.getAttributeCount();
                        for (int i = 0; i < ac; i++) {
                            richBuf.append(' ').append(r.getAttributeLocalName(i))
                                   .append("=\"").append(r.getAttributeValue(i)).append('"');
                        }
                        richBuf.append('>');
                    } else if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                        richBuf.append(r.getText());
                    } else if (ev == XMLStreamConstants.ENTITY_REFERENCE) {
                        richBuf.append('&').append(r.getLocalName()).append(';');
                    } else if (ev == XMLStreamConstants.END_ELEMENT) {
                        if (richDepth == 0 && "richcontent".equals(r.getLocalName())) {
                            RawNode cur = stack.get(stack.size() - 1);
                            String html = richBuf.toString().trim();
                            if ("NODE".equals(richType)) {
                                cur.rawText = html;
                            } else if ("DETAILS".equals(richType)) {
                                cur.rawDetails = html;
                            } else if ("NOTE".equals(richType)) {
                                cur.rawNote = html;
                            }
                            richType = null;
                            richBuf = null;
                        } else {
                            richDepth--;
                            richBuf.append("</").append(r.getLocalName()).append('>');
                        }
                    }
                    continue;
                }

                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String tag = r.getLocalName();
                    if ("node".equals(tag)) {
                        RawNode parent = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                        int level = stack.size();
                        String id = r.getAttributeValue(null, "ID");
                        String text = r.getAttributeValue(null, "TEXT");
                        RawNode node = new RawNode(id, parent, level);
                        if (text != null) {
                            node.rawText = text;
                        }
                        if (parent != null) {
                            parent.children.add(node);
                        } else {
                            root = node;
                        }
                        stack.add(node);
                    } else if ("richcontent".equals(tag) && !stack.isEmpty()) {
                        richType = r.getAttributeValue(null, "TYPE");
                        richBuf = new StringBuilder(256);
                        richDepth = 0;
                    } else if ("attribute".equals(tag) && !stack.isEmpty()) {
                        RawNode cur = stack.get(stack.size() - 1);
                        String name = r.getAttributeValue(null, "NAME");
                        String val = r.getAttributeValue(null, "VALUE");
                        // Skip the generator script attribute on root if present (keep realistic)
                        if (cur.attrNames == null) {
                            cur.attrNames = new ArrayList<>(4);
                            cur.attrValues = new ArrayList<>(4);
                        }
                        cur.attrNames.add(name != null ? name : "");
                        cur.attrValues.add(val != null ? val : "");
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    if ("node".equals(r.getLocalName()) && !stack.isEmpty()) {
                        stack.remove(stack.size() - 1);
                    }
                }
            }
            r.close();
            return root;
        }
    }

    /**
     * Replicate a tree N times under a synthetic root for larger-scale stress tests (e.g. 50,000 nodes).
     */
    public static RawNode replicate(RawNode originalRoot, int copies) {
        RawNode synthetic = new RawNode("ROOT_SYNTH", null, 0);
        synthetic.rawText = originalRoot.rawText;
        for (int c = 0; c < copies; c++) {
            String prefix = "C" + c + "_";
            RawNode cloned = cloneSubtree(originalRoot, synthetic, 1, prefix);
            synthetic.children.add(cloned);
        }
        return synthetic;
    }

    private static RawNode cloneSubtree(RawNode src, RawNode newParent, int level, String idPrefix) {
        RawNode dst = new RawNode(idPrefix + src.id, newParent, level);
        dst.rawText = src.rawText;
        dst.rawDetails = src.rawDetails;
        dst.rawNote = src.rawNote;
        dst.attrNames = src.attrNames;
        dst.attrValues = src.attrValues;
        for (RawNode ch : src.children) {
            dst.children.add(cloneSubtree(ch, dst, level + 1, idPrefix));
        }
        return dst;
    }

    public static int countNodes(RawNode root) {
        int c = 1;
        for (RawNode ch : root.children) {
            c += countNodes(ch);
        }
        return c;
    }

    /**
     * Fast single-pass HTML-to-plain-text stripper + newline-to-space normalizer.
     * Avoids Freeplane's heavy regex/Swing HTML parser for nodes without complex entities.
     */
    public static String fastHtmlToPlain(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int len = raw.length();
        // Fast path: plain text (no '<' or doesn't start with <html)
        if (raw.charAt(0) != '<' || !startsWithHtmlIgnoreCase(raw)) {
            return raw.indexOf('\n') >= 0 ? raw.replace('\n', ' ') : raw;
        }
        StringBuilder sb = new StringBuilder(len);
        boolean inTag = false;
        boolean inHead = false;
        boolean lastWasSpace = true;
        int i = 0;
        while (i < len) {
            char ch = raw.charAt(i);
            if (inTag) {
                if (ch == '>') {
                    inTag = false;
                }
                i++;
                continue;
            }
            if (ch == '<') {
                // Check for <head>, </head>, <p>, <br>, <div>, <li>
                if (i + 5 < len && (raw.charAt(i + 1) == 'h' || raw.charAt(i + 1) == 'H')
                        && raw.regionMatches(true, i + 1, "head", 0, 4)) {
                    inHead = true;
                } else if (i + 6 < len && raw.charAt(i + 1) == '/'
                        && raw.regionMatches(true, i + 2, "head", 0, 4)) {
                    inHead = false;
                } else if (!inHead && isBlockOrBreakTag(raw, i + 1)) {
                    if (!lastWasSpace && sb.length() > 0) {
                        sb.append(' ');
                        lastWasSpace = true;
                    }
                }
                inTag = true;
                i++;
                continue;
            }
            if (inHead) {
                i++;
                continue;
            }
            if (ch == '&') {
                int semi = raw.indexOf(';', i + 1);
                if (semi > i && semi - i <= 10) {
                    String ent = raw.substring(i + 1, semi);
                    char decoded = decodeEntity(ent);
                    if (decoded != 0) {
                        if (decoded == ' ' || decoded == '\u00a0') {
                            sb.append(' ');
                            lastWasSpace = true;
                        } else {
                            sb.append(decoded);
                            lastWasSpace = false;
                        }
                        i = semi + 1;
                        continue;
                    }
                }
            }
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ');
                    lastWasSpace = true;
                }
            } else {
                sb.append(ch);
                lastWasSpace = false;
            }
            i++;
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') end--;
        return end == sb.length() ? sb.toString() : sb.substring(0, end);
    }

    private static boolean startsWithHtmlIgnoreCase(String s) {
        return s.length() >= 5 && s.regionMatches(true, 0, "<html", 0, 5);
    }

    private static boolean isBlockOrBreakTag(String s, int pos) {
        int len = s.length();
        if (pos >= len) return false;
        char c = Character.toLowerCase(s.charAt(pos));
        if (c == '/') {
            pos++;
            if (pos >= len) return false;
            c = Character.toLowerCase(s.charAt(pos));
        }
        if (c == 'p' && (pos + 1 >= len || s.charAt(pos + 1) == '>' || s.charAt(pos + 1) == ' ')) return true;
        if (c == 'b' && pos + 1 < len && Character.toLowerCase(s.charAt(pos + 1)) == 'r') return true;
        if (c == 'd' && s.regionMatches(true, pos, "div", 0, 3)) return true;
        if (c == 'l' && s.regionMatches(true, pos, "li", 0, 2)) return true;
        return false;
    }

    private static char decodeEntity(String ent) {
        switch (ent) {
            case "nbsp": return '\u00a0';
            case "amp":  return '&';
            case "lt":   return '<';
            case "gt":   return '>';
            case "quot": return '"';
            case "apos": return '\'';
            default:
                if (ent.length() >= 2 && ent.charAt(0) == '#') {
                    try {
                        int code = (ent.charAt(1) == 'x' || ent.charAt(1) == 'X')
                                ? Integer.parseInt(ent.substring(2), 16)
                                : Integer.parseInt(ent.substring(1));
                        if (code > 0 && code < 65536) return (char) code;
                    } catch (NumberFormatException ignored) {}
                }
                return 0;
        }
    }

    /**
     * Exact Freeplane HtmlUtils.htmlToPlain conversion (matches NodeProxy.getPlainText()).
     */
    public static String freeplaneHtmlToPlain(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (HtmlUtils.isHtml(raw)) {
            return HtmlUtils.htmlToPlain(raw);
        }
        return raw;
    }

    /**
     * Wraps a RawNode tree into org.freeplane.api.Node proxies matching Freeplane's
     * Scripting API behavior (so unmodified Jumper SMap/SNode runs directly on it).
     */
    public static Node wrapAsFreeplaneNode(RawNode root) {
        return createNodeProxy(root, null);
    }

    private static Node createNodeProxy(RawNode raw, Node parentProxy) {
        final Node[] holder = new Node[1];
        InvocationHandler handler = new InvocationHandler() {
            private List<Node> childProxies = null;

            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                switch (name) {
                    case "getId":
                        return raw.id;
                    case "getParent":
                    case "getParentNode":
                        return parentProxy;
                    case "getChildren":
                        if (childProxies == null) {
                            if (raw.children.isEmpty()) {
                                childProxies = Collections.emptyList();
                            } else {
                                ArrayList<Node> list = new ArrayList<>(raw.children.size());
                                for (RawNode ch : raw.children) {
                                    list.add(createNodeProxy(ch, holder[0]));
                                }
                                childProxies = list;
                            }
                        }
                        return childProxies;
                    case "getPlainText":
                    case "getPlainTextContent":
                        return freeplaneHtmlToPlain(raw.rawText);
                    case "getText":
                        return raw.rawText;
                    case "getDetails":
                        return raw.rawDetails == null ? null : createConvertibleProxy(raw.rawDetails);
                    case "getDetailsText":
                        return raw.rawDetails;
                    case "getNote":
                        return raw.rawNote == null ? null : createConvertibleProxy(raw.rawNote);
                    case "getNoteText":
                        return raw.rawNote;
                    case "getAttributes":
                        if (raw.attrNames == null || raw.attrNames.isEmpty()) return null;
                        return createAttributesProxy(raw.attrNames, raw.attrValues);
                    case "getNodeLevel":
                        return raw.level;
                    case "equals":
                        return proxy == args[0];
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "toString":
                        return "MockNode[" + raw.id + "]";
                    default:
                        throw new UnsupportedOperationException("MockNode." + name);
                }
            }
        };
        holder[0] = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[]{Node.class},
                handler);
        return holder[0];
    }

    private static Convertible createConvertibleProxy(final String rawText) {
        return (Convertible) Proxy.newProxyInstance(
                Convertible.class.getClassLoader(),
                new Class<?>[]{Convertible.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPlain":
                            return freeplaneHtmlToPlain(rawText);
                        case "getText":
                            return rawText;
                        case "asBoolean":
                            return rawText != null && !rawText.isEmpty();
                        case "toString":
                            return rawText;
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        default:
                            throw new UnsupportedOperationException("MockConvertible." + method.getName());
                    }
                });
    }

    private static Attributes createAttributesProxy(final ArrayList<String> names, final ArrayList<String> values) {
        return (Attributes) Proxy.newProxyInstance(
                Attributes.class.getClassLoader(),
                new Class<?>[]{Attributes.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getNames":
                            return new ArrayList<>(names);
                        case "getValues": {
                            ArrayList<Convertible> list = new ArrayList<>(values.size());
                            for (String v : values) {
                                list.add(createConvertibleProxy(v));
                            }
                            return list;
                        }
                        case "size":
                            return names.size();
                        case "isEmpty":
                            return names.isEmpty();
                        case "asBoolean":
                            return !names.isEmpty();
                        case "toString":
                            return "MockAttributes[" + names.size() + "]";
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        default:
                            throw new UnsupportedOperationException("MockAttributes." + method.getName());
                    }
                });
    }
}
