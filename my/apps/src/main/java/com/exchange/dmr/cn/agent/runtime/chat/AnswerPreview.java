package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;
import com.exchange.dmr.cn.agent.model.network.LiveText;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Short-lived per-owner snapshots. A reconnect reads the latest snapshot without appending duplicates.
 */
public final class AnswerPreview {
    private final Map<String, String> drafts = new ConcurrentHashMap<>();

    public static final class Incomplete extends Exception {
        private final String partial;

        Incomplete(String partial, Exception error) {
            super("Incomplete user-facing reply", error);
            this.partial = partial;
        }

        public String partial() {
            return partial;
        }
    }

    private final Map<String, Thread> active = new ConcurrentHashMap<>();

    public interface Filter {
        String apply(String text) throws Exception;
    }

    private static final Pattern START = Pattern.compile("^\\s*\\{\\s*\"kind\"\\s*:\\s*\"(?:ANSWER|QUESTION)\"\\s*,\\s*\"answer\"\\s*:\\s*\"");

    public static String extract(String raw, boolean conversation) {
        String t = raw.stripLeading();
        if (t.startsWith("{")) {
            var m = START.matcher(raw);
            if (!conversation || !m.find()) return "";
            int i = m.end();
            for (; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '"') break;
                if (c == '\\') i++;
            }
            if (i > raw.length()) return "";
            try {
                t = (String) Json.parse("\"" + raw.substring(m.end(), i) + "\"");
            } catch (Exception bad) {
                return "";
            }
        } else if (conversation) return "";
        if (t.contains("__DMR_") || t.contains("<") || t.contains("agent_step") || t.stripLeading().startsWith("{") || t.contains("tool_calls"))
            return "";
        // Hold the last unfinished word to avoid exposing split credentials.
        int end = t.length();
        while (end > 0 && " ，。！？、；：\n\t,!?".indexOf(t.charAt(end - 1)) < 0 && !Character.isIdeographic(t.codePointBefore(end)))
            end--;
        return t.substring(0, end);
    }

    public <T> T run(String id, boolean conversation, Filter filter, Callable<T> work) throws Exception {
        var worker = Thread.currentThread();
        active.put(id, worker);
        long[] last = {0};
        try {
            return LiveText.preview(raw -> {
                long now = System.nanoTime();
                if (now - last[0] < 70_000_000L || active.get(id) != worker) return;
                last[0] = now;
                String t = extract(raw, conversation);
                try {
                    if (!t.isBlank() && SourcePolicy.safe(t)) {
                        var safe = filter.apply(t);
                        if (safe.equals(t) && active.get(id) == worker) drafts.put(id, safe);
                    }
                } catch (Exception ignored) {
                    drafts.remove(id);
                }
            }, work);
        } catch (Exception e) {
            var partial = drafts.get(id);
            if (conversation && partial != null && !partial.isBlank()) throw new Incomplete(partial, e);
            throw e;
        } finally {
            active.remove(id, worker);
            drafts.remove(id);
        }
    }

    public String get(String id) {
        return drafts.getOrDefault(id, "");
    }

    public void cancel(String id) {
        Thread t = active.remove(id);
        drafts.remove(id);
        if (t != null) t.interrupt();
    }
}
