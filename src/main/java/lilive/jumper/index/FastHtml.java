package lilive.jumper.index;

/**
 * Fast single-pass HTML-to-plain-text stripper and newline normalizer.
 * Avoids Freeplane's heavy HtmlUtils.htmlToPlain() parser (~15-20x faster on large maps).
 */
public final class FastHtml {

    private FastHtml() {}

    /**
     * Converts raw node/detail/note text (either plain text or HTML) into single-line plain text.
     */
    public static String toPlainSingleLine(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int len = raw.length();
        // Fast path: non-HTML plain text (most nodes)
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
}
