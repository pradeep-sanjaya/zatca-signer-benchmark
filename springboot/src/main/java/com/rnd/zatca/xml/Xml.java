package com.rnd.zatca.xml;

/**
 * Minimal writer that emits elements directly in C14N form: attributes are passed already sorted,
 * empty elements are written as start+end tags, and escaping follows the C14N rules.
 */
final class Xml {
    private final StringBuilder sb;

    Xml(int capacity) {
        this.sb = new StringBuilder(capacity);
    }

    Xml open(String name) {
        sb.append('<').append(name).append('>');
        return this;
    }

    /** @param attrs name/value pairs, already sorted by name */
    Xml open(String name, String... attrs) {
        sb.append('<').append(name);
        for (int i = 0; i < attrs.length; i += 2) {
            sb.append(' ').append(attrs[i]).append("=\"");
            escapeAttr(sb, attrs[i + 1]);
            sb.append('"');
        }
        sb.append('>');
        return this;
    }

    Xml close(String name) {
        sb.append("</").append(name).append('>');
        return this;
    }

    Xml leaf(String name, String text) {
        open(name);
        escapeText(sb, text);
        return close(name);
    }

    Xml leaf(String name, String text, String... attrs) {
        open(name, attrs);
        escapeText(sb, text);
        return close(name);
    }

    Xml raw(String s) {
        sb.append(s);
        return this;
    }

    @Override
    public String toString() {
        return sb.toString();
    }

    static void escapeText(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '\r' -> sb.append("&#xD;");
                default -> sb.append(c);
            }
        }
    }

    static String escapeText(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        escapeText(sb, s);
        return sb.toString();
    }

    static void escapeAttr(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '"' -> sb.append("&quot;");
                case '\t' -> sb.append("&#x9;");
                case '\n' -> sb.append("&#xA;");
                case '\r' -> sb.append("&#xD;");
                default -> sb.append(c);
            }
        }
    }
}
