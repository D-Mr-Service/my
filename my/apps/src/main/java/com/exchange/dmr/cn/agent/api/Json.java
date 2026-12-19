package com.exchange.dmr.cn.agent.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small strict JSON codec, independent of the host framework.
 */
public final class Json {
    private Json() {
    }

    public static Object parse(String s) {
        if (s.length() > 2_000_000) throw new IllegalArgumentException("JSON too large");
        P p = new P(s);
        Object v = p.value(0);
        p.ws();
        if (p.i != s.length()) throw p.err();
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object o) {
        if (!(o instanceof Map<?, ?>)) throw new IllegalArgumentException("Expected object");
        return (Map<String, Object>) o;
    }

    public static String str(Map<String, Object> m, String k) {
        if (!(m.get(k) instanceof String s)) throw new IllegalArgumentException("Expected string: " + k);
        return s;
    }

    public static long num(Map<String, Object> m, String k) {
        if (!(m.get(k) instanceof Long n)) throw new IllegalArgumentException("Expected integer: " + k);
        return n;
    }

    public static Map<String, Object> map(Object... a) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < a.length; i += 2) m.put((String) a[i], a[i + 1]);
        return m;
    }

    public static String write(Object o) {
        StringBuilder b = new StringBuilder();
        emit(b, o);
        return b.toString();
    }

    private static void emit(StringBuilder b, Object o) {
        if (o == null) {
            b.append("null");
            return;
        }
        if (o instanceof String s) {
            b.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    case '\n' -> b.append("\\n");
                    case '\r' -> b.append("\\r");
                    case '\t' -> b.append("\\t");
                    default -> {
                        if (c < 32 || Character.isSurrogate(c)) b.append(String.format("\\u%04x", (int) c));
                        else b.append(c);
                    }
                }
            }
            b.append('"');
        } else if (o instanceof Number || o instanceof Boolean) b.append(o);
        else if (o instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (var e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                emit(b, e.getKey());
                b.append(':');
                emit(b, e.getValue());
            }
            b.append('}');
        } else if (o instanceof Iterable<?> a) {
            b.append('[');
            boolean first = true;
            for (Object x : a) {
                if (!first) b.append(',');
                first = false;
                emit(b, x);
            }
            b.append(']');
        } else throw new IllegalArgumentException("Unsupported JSON type");
    }

    private static final class P {
        final String s;
        int i;

        P(String s) {
            this.s = s;
        }

        IllegalArgumentException err() {
            return new IllegalArgumentException("Invalid JSON at " + i);
        }

        void ws() {
            while (i < s.length() && " \r\n\t".indexOf(s.charAt(i)) >= 0) i++;
        }

        boolean eat(char c) {
            ws();
            if (i < s.length() && s.charAt(i) == c) {
                i++;
                return true;
            }
            return false;
        }

        void need(char c) {
            if (!eat(c)) throw err();
        }

        Object value(int d) {
            ws();
            if (d > 40 || i >= s.length()) throw err();
            char c = s.charAt(i);
            if (c == '"') return string();
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                if (eat('}')) return m;
                do {
                    ws();
                    String k = string();
                    need(':');
                    if (m.containsKey(k)) throw err();
                    m.put(k, value(d + 1));
                } while (eat(','));
                need('}');
                return m;
            }
            if (c == '[') {
                i++;
                List<Object> a = new ArrayList<>();
                if (eat(']')) return a;
                do {
                    a.add(value(d + 1));
                } while (eat(','));
                need(']');
                return a;
            }
            for (String x : List.of("true", "false", "null"))
                if (s.startsWith(x, i)) {
                    i += x.length();
                    return x.equals("null") ? null : Boolean.valueOf(x);
                }
            int st = i;
            while (i < s.length() && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String n = s.substring(st, i);
            if (!n.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw err();
            try {
                if (n.matches("-?[0-9]+")) return Long.valueOf(n);
                return new java.math.BigDecimal(n);
            } catch (Exception e) {
                throw err();
            }
        }

        String string() {
            if (i >= s.length() || s.charAt(i++) != '"') throw err();
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c < 32) throw err();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                if (i >= s.length()) throw err();
                c = s.charAt(i++);
                switch (c) {
                    case '"', '\\', '/' -> b.append(c);
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw err();
                        try {
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (Exception e) {
                            throw err();
                        }
                        i += 4;
                    }
                    default -> throw err();
                }
            }
            throw err();
        }
    }
}
