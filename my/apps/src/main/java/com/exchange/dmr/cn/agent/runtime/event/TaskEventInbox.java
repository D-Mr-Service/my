package com.exchange.dmr.cn.agent.runtime.event;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.*;

/**
 * Trusted event intake. Claim once; an ambiguous dispatch never replays automatically.
 */
public final class TaskEventInbox {
    public record Event(String id, String task, String payload, long due, long occurrence, boolean recurring,
                        String claimId) {
        public Event(String id, String task, String payload, long due, long occurrence, boolean recurring) {
            this(id, task, payload, due, occurrence, recurring, "");
        }

        public Event(String id, String task, String payload) {
            this(id, task, payload, 0, 0, false);
        }
    }

    private static long num(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.longValue() : 0L;
    }

    public static final long MIN_INTERVAL = 60000L, MAX_INTERVAL = 30L * 86400000;
    private final ManagedRecords records;

    public TaskEventInbox(ManagedRecords records) {
        this.records = records;
    }

    public String submit(String eventId, String task, String payload) throws Exception {
        return submitAt(eventId, task, payload, 0);
    }

    public String submitAt(String eventId, String task, String payload, long due) throws Exception {
        if (due < 0 || due > System.currentTimeMillis() + 366L * 86400000)
            throw new IllegalArgumentException("Event due time bounds");
        if (!eventId.matches("[a-zA-Z0-9_.-]{1,100}") || !task.matches("[a-zA-Z0-9_-]{1,80}") || payload.length() > 240000 || payload.indexOf(0) >= 0)
            throw new IllegalArgumentException("Event bounds");
        return records.locked(ManagedRecords.Kind.EVENT, s -> {
            var old = s.get(eventId);
            String hash = TranslationService.digest(payload);
            if (old != null) {
                if (!task.equals(old.get("task")) || !hash.equals(old.get("hash")) || due != num(old, old.containsKey("originalDue") ? "originalDue" : "due"))
                    throw new IllegalArgumentException("Conflicting duplicate event");
                return Json.str(old, "state");
            }
            s.put(eventId, Json.map("id", eventId, "task", task, "payload", payload, "hash", hash, "state", "READY", "due", due, "at", System.currentTimeMillis()));
            return "READY";
        });
    }

    /**
     * Fixed-delay schedule. A new independent task is created per occurrence; no catch-up burst.
     * Goal is already encrypted by the owning service; no model-supplied SQL.
     */
    public String recurring(String eventId, String task, String sealedGoal, String goalFingerprint, long first, long interval, int maxRuns) throws Exception {
        if (!eventId.matches("[a-zA-Z0-9_.-]{1,100}") || !task.matches("[a-zA-Z0-9_-]{1,80}") || sealedGoal.length() > 32000 || !goalFingerprint.matches("[a-f0-9]{64}") || first < 0 || first > System.currentTimeMillis() + 366L * 86400000 || interval < MIN_INTERVAL || interval > MAX_INTERVAL || maxRuns < 1 || maxRuns > 365)
            throw new IllegalArgumentException("Recurring event bounds");
        return records.locked(ManagedRecords.Kind.EVENT, s -> {
            var old = s.get(eventId);
            if (old != null) {
                if (!Boolean.TRUE.equals(old.get("recurring")) || !task.equals(old.get("task")) || !goalFingerprint.equals(old.get("hash")) || num(old, "first") != first || num(old, "interval") != interval || num(old, "maxRuns") != maxRuns)
                    throw new IllegalArgumentException("Conflicting recurring event");
                return Json.str(old, "state");
            }
            s.put(eventId, Json.map("id", eventId, "task", task, "payload", sealedGoal, "hash", goalFingerprint, "state", "READY", "first", first, "due", first, "interval", interval, "maxRuns", maxRuns, "occurrence", 1L, "recurring", true, "at", System.currentTimeMillis()));
            return "READY";
        });
    }

    public static String occurrenceTask(Event event) {
        if (!event.recurring() || event.occurrence() < 1) throw new IllegalArgumentException("Not recurring");
        return "scheduled-" + TranslationService.digest(Json.write(List.of(event.id(), event.task(), event.occurrence()))).substring(0, 56);
    }

    public Map<String, Object> status(String id) throws Exception {
        var row = records.get(ManagedRecords.Kind.EVENT, id);
        if (row == null) return Map.of("state", "NOT_FOUND");
        var out = new LinkedHashMap<>(row);
        out.remove("payload");
        out.remove("hash");
        return out;
    }

    public String pause(String id, boolean pause) throws Exception {
        return records.locked(ManagedRecords.Kind.EVENT, s -> {
            var m = s.get(id);
            if (!pause && m != null && "DEFERRED".equals(m.get("state"))) {
                m.put("state", "READY");
                m.put("due", System.currentTimeMillis() + 1000);
                m.put("deferrals", 0L);
                s.put(id, m);
                return "READY";
            }
            if (m == null || !Boolean.TRUE.equals(m.get("recurring")) || !(pause ? "READY" : "PAUSED").equals(m.get("state")))
                throw new IllegalArgumentException("Schedule state");
            m.put("state", pause ? "PAUSED" : "READY");
            if (!pause) m.put("due", Math.max(System.currentTimeMillis() + 1000, num(m, "due")));
            s.put(id, m);
            return (String) m.get("state");
        });
    }

    public boolean cancelRecurring(String id) throws Exception {
        return records.locked(ManagedRecords.Kind.EVENT, s -> {
            var m = s.get(id);
            if (m == null || !Boolean.TRUE.equals(m.get("recurring")) || !Set.of("READY", "PAUSED", "DEFERRED").contains(m.get("state")))
                return false;
            m.put("state", "CANCELLED");
            s.put(id, m);
            return true;
        });
    }

    public Event claim() throws Exception {
        return records.locked(ManagedRecords.Kind.EVENT, s -> {
            var rows = s.dueEvents(System.currentTimeMillis(), 1);
            if (rows.isEmpty()) return null;
            var m = rows.getFirst();
            m.put("state", "CLAIMED");
            m.put("claimedAt", System.currentTimeMillis());
            m.put("claimId", UUID.randomUUID().toString());
            s.put(Json.str(m, "id"), m);
            return new Event(Json.str(m, "id"), Json.str(m, "task"), Json.str(m, "payload"), num(m, "due"), num(m, "occurrence"), Boolean.TRUE.equals(m.get("recurring")), Json.str(m, "claimId"));
        });
    }

    public void finish(Event event, String state) throws Exception {
        if (!Set.of("DONE", "REJECTED", "UNKNOWN", "READY").contains(state))
            throw new IllegalArgumentException("Event state");
        records.locked(ManagedRecords.Kind.EVENT, s -> {
            var m = s.get(event.id());
            if (m == null || !"CLAIMED".equals(m.get("state")) || !event.claimId().equals(m.get("claimId")) || !event.task().equals(m.get("task")) || event.occurrence() != num(m, "occurrence") || event.due() != num(m, "due"))
                throw new IllegalStateException("Event not claimed");
            if (state.equals("READY")) {
                long retry = num(m, "deferrals") + 1;
                m.put("deferrals", retry);
                m.put("originalDue", m.getOrDefault("originalDue", event.due()));
                m.put("state", retry >= 8 ? "DEFERRED" : "READY");
                m.put("due", System.currentTimeMillis() + Math.min(300000, 1000L << Math.min(8, retry)));
            } else if (event.recurring() && state.equals("DONE") && num(m, "occurrence") < num(m, "maxRuns")) {
                m.remove("deferrals");
                m.put("occurrence", Math.addExact(num(m, "occurrence"), 1));
                m.put("due", Math.addExact(System.currentTimeMillis(), num(m, "interval")));
                m.put("state", "READY");
            } else m.put("state", state);
            s.put(event.id(), m);
            return null;
        });
    }
}
