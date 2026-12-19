package com.exchange.dmr.cn.agent.security.data;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Model-facing copy only. Never mutates tool arguments, results or the raw journal.
 */
public final class AiDataGuard {
    public static final String MASK = "[REDACTED]", WITHHELD = "[WITHHELD: unverified or opaque data]";
    public static final int MAX_TEXT = 500_000;
    private static final Pattern LITERAL = Pattern.compile("(?i)(bearer\\s+[^\\s,;]+|sk-[a-z0-9_-]{8,}|BEGIN [A-Z ]*PRIVATE KEY|(?:jdbc:|postgres(?:ql)?://|redis://|amqps?://)[^\\s]+|eyJ[a-z0-9_-]+\\.[a-z0-9_-]+\\.[a-z0-9_-]+)");
    private static final Pattern ASSIGN = Pattern.compile("(?im)([\\p{L}\\p{N}_.:/-]{1,80}(?:[ _-][\\p{L}\\p{N}_-]{1,40})?)[\\\"']?\\s*[:=]|<([\\p{L}\\p{N}_.:-]{1,80})(?:\\s[^>]{0,200})?>");
    private static final Set<String> SELECTORS = Set.of("key", "name", "field", "column", "parameter", "configkey", "configname", "keyname", "fieldname", "propertyname", "paramname", "rowid", "k", "setting", "property", "path", "queue", "routing", "index", "table", "id");
    private static final Set<String> PAIR_VALUES = Set.of("value", "val", "v", "content", "body", "text", "data", "payload", "fact", "result", "snippet", "settingvalue", "configvalue", "fieldvalue", "paramvalue");
    private static final Set<String> OPAQUE = Set.of("bodybase64", "payloadbase64", "encodedtext", "base64", "binary", "bytes");

    @FunctionalInterface
    public interface Loader {
        RedactionRules.Snapshot load() throws Exception;
    }

    public static final class Denied extends Model.NotSent {
        public Denied() {
            super("AI_DATA_GUARD_DENIED: rule load or safe serialization failed; no model request sent");
        }
    }

    private final Loader loader;
    private final SensitiveDataRegistry registry = new SensitiveDataRegistry();

    public AiDataGuard(Loader loader) {
        this.loader = Objects.requireNonNull(loader);
    }

    public void configureAliasPersistence(SensitiveDataRegistry.Store store) throws Exception {
        registry.attach(store);
    }

    public Policy policy() throws Denied {
        try {
            return new Policy(Objects.requireNonNull(loader.load()), registry);
        } catch (Exception e) {
            throw new Denied();
        }
    }

    public String filter(String text) throws Denied {
        return policy().filter(text);
    }

    public Model.Request request(Model.Request r) throws Denied {
        Policy p = policy();
        if (registry.overflowed()) throw new Denied();
        if (r.redactionRevision() >= 0 && r.redactionRevision() != p.revision()) throw new Denied();
        String system = com.exchange.dmr.cn.agent.role.PromptResolver.isActionSystem(r.system()) ? r.system() : p.filter(r.system());
        if (!system.equals(r.system())) throw new Denied(); // do not rewrite trusted executable system protocol
        String context = p.filter(r.context());
        if (registry.overflowed()) throw new Denied();
        return new Model.Request(system, context, r.maxOutputTokens(), p.revision());
    }

    public static final class Policy {
        private final Set<String> keys = new HashSet<>();
        private final List<String> aliases = new ArrayList<>();
        private final long revision;
        private int nodes;
        private final SensitiveDataRegistry registry;

        public Policy(RedactionRules.Snapshot snapshot) {
            this(snapshot, new SensitiveDataRegistry());
        }

        private Policy(RedactionRules.Snapshot snapshot, SensitiveDataRegistry registry) {
            this.registry = registry;
            revision = snapshot.revision();
            for (String k : RedactionRules.BUILT_INS) keys.add(RedactionRules.normalize(k));
            for (String k : RedactionRules.validate(snapshot.keys())) keys.add(RedactionRules.normalize(k));
        }

        public long revision() {
            return revision;
        }

        public boolean matches(String key) {
            if (key == null || key.length() > 1000) return false;
            if (keys.contains(RedactionRules.normalize(key))) return true;
            for (String part : key.split("[.:/\\\\\\[\\]\\s]+"))
                if (keys.contains(RedactionRules.normalize(part))) return true;
            return false;
        }

        private boolean sensitiveText(String s) {
            if (detect(s)) return true;
            String decoded = unescapeForDetection(s);
            return !decoded.equals(s) && detect(decoded);
        }

        private boolean detect(String s) {
            if (LITERAL.matcher(s).find()) return true;
            var m = ASSIGN.matcher(s);
            while (m.find()) if (matches(m.group(1) != null ? m.group(1) : m.group(2))) return true;
            return false;
        }

        private static String unescapeForDetection(String text) {
            String s = text;
            for (int round = 0; round < 3; round++) {
                var b = new StringBuilder();
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c == '\\' && i + 1 < s.length()) {
                        char n = s.charAt(i + 1);
                        if (n == 'u' && i + 5 < s.length()) {
                            try {
                                b.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                                i += 5;
                                continue;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        if (n == '\\' || n == '"' || n == '/' || n == 'n' || n == 'r' || n == 't') {
                            b.append(n == 'n' || n == 'r' || n == 't' ? ' ' : n);
                            i++;
                            continue;
                        }
                    }
                    b.append(c);
                }
                String next = b.toString();
                if (next.equals(s)) break;
                s = next;
            }
            return s;
        }

        private boolean pair(Map<?, ?> m) {
            for (var e : m.entrySet())
                if (SELECTORS.contains(RedactionRules.normalize(String.valueOf(e.getKey()))) && e.getValue() instanceof String v && matches(v))
                    return true;
            return false;
        }

        private void bounded(int depth) {
            if (depth > 45 || ++nodes > 100_000) throw new IllegalArgumentException("Redaction bounds");
        }

        private void collectValue(Object o, int depth) {
            bounded(depth);
            if (o instanceof Map<?, ?> m) {
                for (Object v : m.values()) collectValue(v, depth + 1);
            } else if (o instanceof List<?> l) {
                for (Object v : l) collectValue(v, depth + 1);
            } else if (o != null) {
                String s = String.valueOf(o);
                if (s.equals(MASK) || s.equals(WITHHELD) || s.isEmpty()) return;
                if (s.length() > MAX_TEXT || aliases.size() >= 256 && !aliases.contains(s))
                    throw new IllegalArgumentException("Secret alias bounds");
                if (!aliases.contains(s)) {
                    aliases.add(s);
                    registry.remember(s);
                }
            }
        }

        private Object parseNested(String s) {
            String t = s.stripLeading();
            if (t.startsWith("{") || t.startsWith("[")) {
                if (s.equals(MASK) || s.equals(WITHHELD)) return null;
                try {
                    return Json.parse(s);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
            return null;
        }

        private void collect(Object o, int depth) {
            bounded(depth);
            if (o instanceof Map<?, ?> m) {
                boolean pair = pair(m);
                for (var e : m.entrySet()) {
                    String k = String.valueOf(e.getKey());
                    if (matches(k) || pair && PAIR_VALUES.contains(RedactionRules.normalize(k)))
                        collectValue(e.getValue(), depth + 1);
                    else collect(e.getValue(), depth + 1);
                }
            } else if (o instanceof List<?> l) {
                for (int i = 0; i < l.size(); i++) {
                    Object v = l.get(i);
                    if (v instanceof String k && matches(k) && i + 1 < l.size()) collectValue(l.get(++i), depth + 1);
                    else collect(v, depth + 1);
                }
            } else if (o instanceof String s) {
                Object nested = parseNested(s);
                if (nested != null) collect(nested, depth + 1);
            }
        }

        private boolean alias(String s) {
            if (registry.matches(s)) return true;
            for (String a : aliases) if (s.equals(a) || a.length() >= 4 && s.contains(a)) return true;
            return false;
        }

        private boolean encodedAlias(String text) {
            if (text.indexOf('%') >= 0) {
                try {
                    String decoded = java.net.URLDecoder.decode(text, java.nio.charset.StandardCharsets.UTF_8);
                    if (alias(decoded) || sensitiveText(decoded)) return true;
                } catch (IllegalArgumentException ignored) {
                }
            }
            // Only decode complete bounded Base64-like values; arbitrary compressed/binary content is not certified safe.
            if (text.length() >= 8 && text.length() <= 65536 && text.matches("[A-Za-z0-9+/_=-]+")) {
                for (var decoder : List.of(Base64.getDecoder(), Base64.getUrlDecoder()))
                    try {
                        String decoded = new String(decoder.decode(text), java.nio.charset.StandardCharsets.UTF_8);
                        if (alias(decoded) || sensitiveText(decoded)) return true;
                    } catch (IllegalArgumentException ignored) {
                    }
            }
            return false;
        }

        private String plain(String s) {
            if (s.equals(MASK) || s.equals(WITHHELD)) return s;
            if (s.length() > MAX_TEXT || s.indexOf(0) >= 0 || s.codePoints().anyMatch(cp -> cp >= 0xd800 && cp <= 0xdfff))
                return WITHHELD;
            if (alias(s) || alias(unescapeForDetection(s)) || encodedAlias(s) || sensitiveText(s)) return MASK;
            return s;
        }

        private Object clean(Object o, int depth) {
            bounded(depth);
            if (o instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                boolean pair = pair(m);
                for (var e : m.entrySet()) {
                    String k = String.valueOf(e.getKey()), norm = RedactionRules.normalize(k);
                    if (alias(k)) return WITHHELD;
                    Object v = e.getValue();
                    if (matches(k) || pair && PAIR_VALUES.contains(norm) || OPAQUE.contains(norm) || norm.equals("payload") && "base64".equalsIgnoreCase(String.valueOf(m.get("payload_encoding"))))
                        out.put(k, MASK);
                    else out.put(k, clean(v, depth + 1));
                }
                return out;
            }
            if (o instanceof List<?> l) {
                var out = new ArrayList<Object>();
                for (int i = 0; i < l.size(); i++) {
                    Object v = l.get(i);
                    if (v instanceof String k && matches(k) && i + 1 < l.size()) {
                        out.add(clean(v, depth + 1));
                        out.add(MASK);
                        i++;
                    } else out.add(clean(v, depth + 1));
                }
                return out;
            }
            if (o instanceof String s) {
                Object nested = parseNested(s);
                if (nested != null) return Json.write(clean(nested, depth + 1));
                return plain(s);
            }
            if (o != null && alias(String.valueOf(o))) return MASK;
            return o;
        }

        /**
         * Two-pass alias masking within this payload; known aliases retained only in the bounded process-local registry.
         */
        public String filter(String text) {
            if (text == null) return "";
            if (text.length() > MAX_TEXT || registry.overflowed()) return WITHHELD;
            try {
                nodes = 0;
                aliases.clear();
                Object root;
                try {
                    root = Json.parse(text);
                } catch (IllegalArgumentException invalid) {
                    return plain(text);
                }
                collect(root, 0);
                if (registry.overflowed()) return WITHHELD;
                nodes = 0;
                return Json.write(clean(root, 0));
            } catch (RuntimeException unsafe) {
                return WITHHELD;
            } finally {
                aliases.clear();
            }
        }

        /**
         * Preserve provenance for scalar Redis reads, key/value hashes and named resources.
         */
        public String tool(String name, Map<String, Object> args, String raw) {
            if (raw == null) return "";
            for (var e : args.entrySet())
                if (SELECTORS.contains(RedactionRules.normalize(e.getKey())) && e.getValue() instanceof String s && matches(s)) {
                    if (Set.of("redis.get", "redis.hget", "redis.get_value").contains(name)) {
                        try {
                            nodes = 0;
                            aliases.clear();
                            collectValue(Json.parse(raw), 0);
                        } catch (RuntimeException ignored) {
                            registry.remember(raw);
                        } finally {
                            aliases.clear();
                        }
                    }
                    return MASK;
                }
            if (name.equals("redis.hscan")) {
                try {
                    var outer = (List<?>) Json.parse(raw);
                    var fields = (List<?>) outer.get(1);
                    if (outer.size() != 2 || fields.size() % 2 != 0) return WITHHELD;
                    var pairs = new LinkedHashMap<String, Object>();
                    for (int i = 0; i < fields.size(); i += 2) {
                        String k = (String) fields.get(i);
                        if (pairs.containsKey(k)) return WITHHELD;
                        pairs.put(k, fields.get(i + 1));
                    }
                    return filter(Json.write(Json.map("cursor", outer.get(0), "fields", pairs)));
                } catch (RuntimeException e) {
                    return WITHHELD;
                }
            }
            // A snippet may start after its sensitive key. Until its complete source is available, do not expose it.
            if (Set.of("knowledge.read", "knowledge.search", "knowledge.search_page", "knowledge.hybrid_search", "learning.read").contains(name))
                return filter(stripSnippets(raw));
            if (name.startsWith("amqp.") || name.startsWith("mq.")) {
                try {
                    return filter(Json.write(decodeMessages(Json.parse(raw))));
                } catch (RuntimeException ignored) {
                    return filter(raw);
                }
            }
            return filter(raw);
        }

        private static String decoded(String b64) {
            try {
                byte[] bytes = Base64.getDecoder().decode(b64);
                if (bytes.length > MAX_TEXT) return WITHHELD;
                return java.nio.charset.StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (Exception e) {
                return WITHHELD;
            }
        }

        private Object decodeMessages(Object o) {
            if (o instanceof List<?> l) return l.stream().map(this::decodeMessages).toList();
            if (o instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), decodeMessages(e.getValue()));
                if (m.get("bodyBase64") instanceof String body) {
                    out.put("bodyBase64", MASK);
                    out.put("decodedBody", decoded(body));
                }
                if (m.get("payload") instanceof String payload && m.get("payload_encoding") instanceof String encoding) {
                    String val = "base64".equalsIgnoreCase(encoding) ? decoded(payload) : "string".equalsIgnoreCase(encoding) ? payload : WITHHELD;
                    if (m.get("payload_bytes") instanceof Number bytes && bytes.longValue() > val.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                        val = WITHHELD;
                    out.put("payload", val);
                    out.put("payload_encoding", "guarded-text");
                }
                return out;
            }
            return o;
        }

        private String stripSnippets(String raw) {
            try {
                return Json.write(strip(Json.parse(raw)));
            } catch (RuntimeException e) {
                return WITHHELD;
            }
        }

        private Object strip(Object o) {
            if (o instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                for (var e : m.entrySet()) {
                    String k = String.valueOf(e.getKey());
                    out.put(k, Set.of("text", "snippet", "content", "body").contains(k) ? WITHHELD : strip(e.getValue()));
                }
                return out;
            }
            if (o instanceof List<?> l) return l.stream().map(this::strip).toList();
            return o;
        }
    }
}
