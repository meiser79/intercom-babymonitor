// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.util.LinkedHashMap;
import java.util.Map;

/** Flat JSON objects, enough for the plugin's small messages, without org.json. */
final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    /** Parses one object of strings, numbers, booleans and null. Nested values are refused. */
    static Map<String, Object> parse(String text) {
        Json p = new Json(text);
        Map<String, Object> out = new LinkedHashMap<>();
        p.skip();
        p.expect('{');
        p.skip();
        if (p.peek() == '}') { p.i++; return out; }
        while (true) {
            p.skip();
            String k = p.string();
            p.skip();
            p.expect(':');
            p.skip();
            out.put(k, p.value());
            p.skip();
            char c = p.next();
            if (c == '}') break;
            if (c != ',') throw new IllegalArgumentException("bad JSON");
        }
        p.skip();
        if (p.i != p.s.length()) throw new IllegalArgumentException("bad JSON");
        return out;
    }

    /** Writes an object from key, value pairs. */
    static String obj(Object... pairs) {
        StringBuilder b = new StringBuilder("{");
        for (int k = 0; k < pairs.length; k += 2) {
            if (k > 0) b.append(',');
            quote(b, String.valueOf(pairs[k]));
            b.append(':');
            Object v = pairs[k + 1];
            if (v == null) b.append("null");
            else if (v instanceof Boolean || v instanceof Integer || v instanceof Long) b.append(v);
            else if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                b.append(Double.isFinite(d) ? String.valueOf(Math.round(d * 10) / 10.0) : "null");
            } else quote(b, v.toString());
        }
        return b.append('}').toString();
    }

    private static void quote(StringBuilder b, String v) {
        b.append('"');
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        b.append('"');
    }

    private Object value() {
        char c = peek();
        if (c == '"') return string();
        if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
        if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
        if (s.startsWith("null", i)) { i += 4; return null; }
        int start = i;
        while (i < s.length() && "+-.0123456789eE".indexOf(s.charAt(i)) >= 0) i++;
        if (start == i) throw new IllegalArgumentException("bad JSON");
        String n = s.substring(start, i);
        if (n.indexOf('.') < 0 && n.indexOf('e') < 0 && n.indexOf('E') < 0) return Long.parseLong(n);
        return Double.parseDouble(n);
    }

    private String string() {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            char e = next();
            switch (e) {
                case 'n': b.append('\n'); break;
                case 't': b.append('\t'); break;
                case 'r': b.append('\r'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'u':
                    if (i + 4 > s.length()) throw new IllegalArgumentException("bad JSON");
                    b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                    break;
                default: b.append(e);
            }
        }
    }

    private void skip() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
    private char peek() { if (i >= s.length()) throw new IllegalArgumentException("bad JSON"); return s.charAt(i); }
    private char next() { char c = peek(); i++; return c; }
    private void expect(char c) { if (next() != c) throw new IllegalArgumentException("bad JSON"); }
}
