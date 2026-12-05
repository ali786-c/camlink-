package org.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JVM stub for org.json.JSONObject, used ONLY by the verify harness
 * so the real ControlCommand.kt / StreamServer.kt can be compiled with
 * kotlinc on a plain JVM (no Android SDK). It implements the flat-object
 * API ControlCommand uses: JSONObject(String), optString/optBoolean/
 * optDouble/optInt, has, put, toString. It is a faithful-enough stand-in:
 * full JSON value parsing (objects, arrays, strings with escapes, numbers,
 * booleans, null) and org.json-style number rendering (Double 5.0 renders
 * as "5.0"). It is NOT the Android implementation and is never shipped in
 * the app.
 */
public class JSONObject {
    public static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "null";
        }
    };

    private final Map<String, Object> map;

    public JSONObject() {
        this.map = new LinkedHashMap<>();
    }

    public JSONObject(String json) {
        this.map = new LinkedHashMap<>();
        Parser parser = new Parser(json);
        parser.skipWs();
        if (parser.peek() != '{') {
            throw new JSONException("Expected '{' at position " + parser.pos);
        }
        parser.parseObjectInto(map);
        parser.skipWs();
        if (parser.pos != json.length()) {
            throw new JSONException("Trailing characters after JSON object");
        }
    }

    JSONObject(Map<String, Object> map) {
        this.map = map;
    }

    public boolean has(String key) {
        return map.containsKey(key);
    }

    public String optString(String key) {
        return optString(key, "");
    }

    public String optString(String key, String defaultValue) {
        Object v = map.get(key);
        if (v == null || v == NULL) return defaultValue;
        if (v instanceof String) return (String) v;
        return String.valueOf(v);
    }

    public boolean optBoolean(String key) {
        return optBoolean(key, false);
    }

    public boolean optBoolean(String key, boolean defaultValue) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return defaultValue;
    }

    public double optDouble(String key) {
        return optDouble(key, Double.NaN);
    }

    public double optDouble(String key, double defaultValue) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try {
                return Double.parseDouble((String) v);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    public int optInt(String key) {
        return optInt(key, 0);
    }

    public int optInt(String key, int defaultValue) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return Integer.parseInt((String) v);
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    public JSONObject put(String key, boolean value) {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, double value) {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, int value) {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, long value) {
        map.put(key, value);
        return this;
    }

    public JSONObject put(String key, String value) {
        map.put(key, value == null ? NULL : value);
        return this;
    }

    public JSONObject put(String key, Object value) {
        map.put(key, value == null ? NULL : value);
        return this;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append(quote(e.getKey())).append(":").append(valueToString(e.getValue()));
        }
        sb.append("}");
        return sb.toString();
    }

    static String valueToString(Object v) {
        if (v == null || v == NULL) return "null";
        if (v instanceof String) return quote((String) v);
        if (v instanceof Double) {
            double d = (Double) v;
            if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
            return Double.toString(d);
        }
        if (v instanceof Float) return Double.toString(((Float) v).doubleValue());
        if (v instanceof Number) return v.toString();
        if (v instanceof Boolean) return v.toString();
        if (v instanceof JSONObject) return v.toString();
        if (v instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : (List<?>) v) {
                if (!first) sb.append(",");
                first = false;
                sb.append(valueToString(item));
            }
            sb.append("]");
            return sb.toString();
        }
        return quote(String.valueOf(v));
    }

    static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append("\"");
        return sb.toString();
    }

    /** Small recursive-descent JSON parser (objects, arrays, strings, numbers, literals). */
    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s;
        }

        char peek() {
            return pos < s.length() ? s.charAt(pos) : '\0';
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        void parseObjectInto(Map<String, Object> out) {
            expect('{');
            skipWs();
            if (peek() == '}') {
                pos++;
                return;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object value = parseValue();
                out.put(key, value);
                skipWs();
                char c = peek();
                if (c == ',') {
                    pos++;
                } else if (c == '}') {
                    pos++;
                    return;
                } else {
                    throw new JSONException("Expected ',' or '}' at position " + pos);
                }
            }
        }

        Object parseValue() {
            skipWs();
            char c = peek();
            if (c == '{') {
                Map<String, Object> nested = new LinkedHashMap<>();
                parseObjectInto(nested);
                return new JSONObject(nested);
            }
            if (c == '[') {
                pos++;
                List<Object> list = new ArrayList<>();
                skipWs();
                if (peek() == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWs();
                    char d = peek();
                    if (d == ',') pos++;
                    else if (d == ']') {
                        pos++;
                        return list;
                    } else {
                        throw new JSONException("Expected ',' or ']' at position " + pos);
                    }
                }
            }
            if (c == '"') return parseString();
            if (c == 't') {
                expectLiteral("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                expectLiteral("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                expectLiteral("null");
                return NULL;
            }
            return parseNumber();
        }

        String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) break;
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new JSONException("Bad unicode escape");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw new JSONException("Bad escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new JSONException("Unterminated string");
        }

        Number parseNumber() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++;
                else break;
            }
            if (start == pos) throw new JSONException("Expected value at position " + pos);
            String num = s.substring(start, pos);
            try {
                if (num.contains(".") || num.contains("e") || num.contains("E")) {
                    return Double.parseDouble(num);
                }
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                throw new JSONException("Bad number: " + num, e);
            }
        }

        void expect(char c) {
            if (peek() != c) throw new JSONException("Expected '" + c + "' at position " + pos);
            pos++;
        }

        void expectLiteral(String lit) {
            if (!s.startsWith(lit, pos)) throw new JSONException("Expected '" + lit + "' at position " + pos);
            pos += lit.length();
        }
    }
}
