package com.exchange.dmr.cn.agent.runtime.history;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;

import java.nio.ByteBuffer;
import java.util.*;

/**
 * Preserve large raw results in bounded journal records, never replace them with a lossy summary.
 */
public final class ResultArchive {
    private static final int CHUNK = 8192;

    private ResultArchive() {
    }

    // Base64 of UTF-16 code units preserves even controls and surrogate boundaries in PostgreSQL JSONB.
    private static String encode(String s) {
        var buf = ByteBuffer.allocate(s.length() * 2);
        for (int i = 0; i < s.length(); i++) buf.putChar(s.charAt(i));
        return Base64.getEncoder().encodeToString(buf.array());
    }

    private static String decode(String s) {
        var b = ByteBuffer.wrap(Base64.getDecoder().decode(s));
        var out = new StringBuilder(b.remaining() / 2);
        while (b.hasRemaining()) out.append(b.getChar());
        return out.toString();
    }

    private static Map<String, Object> chunks(CheckpointJournal j, Map<String, Object> s, String text) throws Exception {
        int first = j.nextId(), count = 0;
        // Stage pages before the final pointer. Incomplete commits never re-run a sent request.
        for (int start = 0; start < text.length(); ) {
            int end = start + (int) Math.min(CHUNK, (long) text.length() - start);
            var page = new LinkedHashMap<>(s);
            page.put("phase", "RESULT_ARCHIVING");
            page.put("archiveChunk", encode(text.substring(start, end)));
            j.save(page);
            count++;
            start = end;
        }
        return Json.map("first", first, "count", count, "chars", text.length());
    }

    /**
     * Resolve only committed READ_RESULT actions in the current authorized frame. Never trust nested JSON as an alias.
     */
    public static String originalReference(CheckpointJournal j, Map<String, Object> s, String ref) throws Exception {
        for (int depth = 0; depth < 32; depth++) {
            ref = com.exchange.dmr.cn.agent.role.ContextIsolation.reference(s, "results", ref);
            int id = Integer.parseInt(ref);
            if (id < 1 || id >= j.nextId()) throw new IllegalArgumentException("Unknown evidence ID");
            var r = j.record(id);
            if (!(r.get("lastResultId") instanceof Number n) || n.intValue() != id || !"READY".equals(r.get("phase")))
                throw new IllegalArgumentException("Not a committed result");
            if (!"READ_RESULT".equals(r.get("lastKind"))) return ref;
            if (r.get("lastOutcome") instanceof Map<?, ?> outcome && !"RETURNED".equals(outcome.get("status")))
                throw new IllegalArgumentException("Read original result ID, not rejected page");
            Object next = r.get("sourceResultId");
            if (!(next instanceof Number)) {
                if (!(r.get("publicAction") instanceof Map<?, ?> a) || !"READ_RESULT".equals(a.get("kind")) || !(a.get("args") instanceof Map<?, ?> args) || !(args.get("id") instanceof String source))
                    throw new IllegalArgumentException("Read original result ID, not wrapper");
                next = Long.parseLong(source);
            }
            long source = ((Number) next).longValue();
            if (source < 1 || source >= id) throw new IllegalArgumentException("Invalid evidence alias");
            ref = Long.toString(source);
        }
        throw new IllegalArgumentException("Read original result ID; alias chain limit");
    }

    public static void commit(CheckpointJournal j, Map<String, Object> s, String text, String kind, String name) throws Exception {
        s.remove("replanAdvice");
        s.remove("replanFingerprint");
        s.remove("archive");
        s.remove("archiveChunk");
        s.remove("response");
        s.remove("responseArchive");
        s.remove("answer");
        s.put("observation", "");
        if (text.length() > 4000 || text.indexOf(0) >= 0 || text.chars().anyMatch(c -> Character.isSurrogate((char) c))) {
            s.put("archive", chunks(j, s, text));
            s.put("observation", "RESULT_TOO_LARGE: use READ_RESULT with lastResultId, offset, limit. Total characters: " + text.length());
        } else s.put("observation", text);
        long id = j.nextId();
        if ("CALL_TOOL".equals(kind) && "calculator".equals(name)) try {
            var calculation = Json.obj(Json.parse(text));
            if ("calculator".equals(calculation.get("tool")) && calculation.containsKey("expressionHash")) {
                var proof = HistoryIndex.list(s, "calculations");
                proof.add(Json.map("ref", id, "value", calculation.get("value"), "exact", calculation.get("exact"), "hash", calculation.get("expressionHash")));
                while (proof.size() > 20) proof.removeFirst();
                s.put("calculations", proof);
            }
        } catch (Exception ignored) {
        }
        s.remove("resumeReads");
        if ("RUN_READ_WORKFLOW".equals(kind)) try {
            if (s.get("publicAction") instanceof Map<?, ?> action && action.get("args") instanceof Map<?, ?> args && args.get("plan") instanceof String plan && s.containsKey("projectRevision"))
                s.put("resumeReads", com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow.reuse(plan, text, String.valueOf(s.get("projectRevision")), String.valueOf(s.getOrDefault("activeTask", "root")), id));
            var safeRows = new ArrayList<Object>();
            for (var x : (List<?>) Json.obj(Json.parse(text)).get("nodes")) {
                var node = Json.obj(x);
                String tool = Json.str(node, "tool");
                if (com.exchange.dmr.cn.agent.runtime.chat.HealthSummary.IDS.contains(tool) && "RETURNED".equals(node.get("status")))
                    safeRows.add(com.exchange.dmr.cn.agent.runtime.chat.HealthSummary.check(tool, node.get("raw")));
            }
            s.put("verifiedHealth", safeRows);
        } catch (Exception omitted) {
            s.remove("verifiedHealth");
        }
        if (Boolean.TRUE.equals(s.remove("observeBuildResult")) && "CALL_TOOL".equals(kind) && s.get("publicAction") instanceof Map<?, ?> pa && pa.get("args") instanceof Map<?, ?> a)
            com.exchange.dmr.cn.agent.runtime.repair.BuildEvidence.observe(s, name, Json.obj(a), text, id);
        s.put("lastResultId", id);
        s.put("lastKind", kind);
        s.put("lastName", name);
        s.put("phase", "READY");
        var index = Json.map("id", id, "scope", s.getOrDefault("activeTask", "root"), "kind", kind, "name", name, "chars", text.length());
        if (s.get("lastOutcome") instanceof Map<?, ?> outcome) {
            index.put("status", outcome.get("status"));
            index.put("code", outcome.get("code"));
        }
        if (Set.of("RUN_READ_WORKFLOW", "RUN_WORKFLOW").contains(kind)) {
            try {
                var doc = Json.obj(Json.parse(text));
                if (doc.get("nodes") instanceof List<?> nodes && nodes.size() <= 8) {
                    var summary = new ArrayList<Map<String, Object>>();
                    for (Object v : nodes) {
                        var n = Json.obj(v);
                        summary.add(Json.map("id", n.get("id"), "tool", n.get("tool"), "status", n.get("status")));
                    }
                    index.put("workflow", summary);
                }
            } catch (RuntimeException ignored) {
            }
        }
        if ("READ_RESULT".equals(kind) && s.get("sourceResultId") instanceof Number source && s.get("lastOutcome") instanceof Map<?, ?> outcome && "RETURNED".equals(outcome.get("status")))
            index.put("sourceResultId", source);
        if (Boolean.TRUE.equals(s.get("managedProgress"))) {
            ExecutionProgress.record(s, index);
            EvidenceCoverage.record(s, index, text);
        }
        if ("PARALLEL_SUBTASKS".equals(kind) && s.get("parallelProgress") instanceof List<?> branches)
            index.put("parallel", branches);
        if ("RUN_WORKFLOW".equals(kind)) {
            try {
                var doc = Json.obj(Json.parse(text));
                if (doc.get("verifiedEpisodes") instanceof List<?> eps && eps.size() <= 8) {
                    var history = HistoryIndex.list(s, "verifiedWorkflowEpisodes");
                    for (Object item : eps) {
                        if (history.size() >= 64) break;
                        var e = new LinkedHashMap<>(Json.obj(item));
                        e.put("resultRef", id);
                        e.put("revision", s.getOrDefault("projectRevision", ""));
                        history.add(e);
                    }
                    s.put("verifiedWorkflowEpisodes", history);
                }
            } catch (RuntimeException invalid) {/* ordinary result receipt remains authoritative */}
        }
        com.exchange.dmr.cn.agent.runtime.repair.RepairEvidence.observe(s, index);
        HistoryIndex.append(s, "results", index);
        j.save(s);
        com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.info("ACTION_COMMITTED", "resultId=" + id + " kind=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.label(kind) + " targetRef=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.hash(name) + " resultChars=" + text.length() + " status=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.label(index.get("status")) + " code=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.label(index.get("code")));
    }

    /**
     * Persist model-visible payload and measured receipt even when the output is rejected.
     */
    public static void commitResponse(CheckpointJournal j, Map<String, Object> s, String text, boolean accepted) throws Exception {
        s.remove("response");
        s.remove("responseArchive");
        s.remove("archiveChunk");
        if (text != null) {
            if (!accepted && (text.length() > 32000 || text.indexOf(0) >= 0 || text.chars().anyMatch(c -> Character.isSurrogate((char) c))))
                s.put("responseArchive", chunks(j, s, text));
            else s.put("response", text);
        } else s.put("response", "");
        s.put("phase", accepted ? "RESPONSE" : "RESPONSE_REJECTED");
        long id = j.nextId();
        s.put("responseId", id);
        var index = Json.map("id", id, "scope", s.get("activeTask"), "finish", s.get("finishReason"), "input", s.get("inputTokens"), "output", s.get("outputTokens"), "usageEstimated", s.getOrDefault("usageEstimated", false), "accepted", accepted, "contentMissing", text == null);
        HistoryIndex.append(s, "responses", index);
        j.save(s);
    }

    public static String read(CheckpointJournal j, String id, String offset, String limit) throws Exception {
        int n = Integer.parseInt(id), start = Integer.parseInt(offset), len = Integer.parseInt(limit);
        if (n < 1 || n >= j.nextId() || start < 0 || len < 1 || len > 2000)
            throw new IllegalArgumentException("Invalid result page");
        var r = j.record(n);
        if (!"READY".equals(r.get("phase")) || !(r.get("lastResultId") instanceof Number x) || x.intValue() != n)
            throw new IllegalArgumentException("Not a result record");
        return readStored(j, r, n, start, len, "archive", "observation", "resultId");
    }

    public static String readResponse(CheckpointJournal j, String id, String offset, String limit) throws Exception {
        int n = Integer.parseInt(id), start = Integer.parseInt(offset), len = Integer.parseInt(limit);
        if (start < 0 || len < 1 || len > 2000) throw new IllegalArgumentException("Page bounds");
        var r = j.record(n);
        if (!Set.of("RESPONSE", "RESPONSE_REJECTED").contains(r.get("phase")))
            throw new IllegalArgumentException("Not a response record");
        return readStored(j, r, n, start, len, "responseArchive", "response", "responseId");
    }

    /**
     * A complete guarded view is created before pagination, never from a raw fragment.
     */
    public static String readProtected(CheckpointJournal j, String id, String offset, String limit, boolean response, com.exchange.dmr.cn.agent.security.data.AiDataGuard.Policy policy) throws Exception {
        int n = Integer.parseInt(id), start = Integer.parseInt(offset), len = Integer.parseInt(limit);
        if (n < 1 || n >= j.nextId() || start < 0 || len < 1 || len > 2000)
            throw new IllegalArgumentException("Invalid protected page");
        var r = j.record(n);
        if (response) {
            if (!Set.of("RESPONSE", "RESPONSE_REJECTED").contains(r.get("phase")))
                throw new IllegalArgumentException("Not a response record");
        } else if (!"READY".equals(r.get("phase")) || !(r.get("lastResultId") instanceof Number x) || x.intValue() != n)
            throw new IllegalArgumentException("Not a result record");
        String archive = response ? "responseArchive" : "archive", inline = response ? "response" : "observation";
        String complete;
        if (r.get(archive) instanceof Map<?, ?> raw) {
            var a = Json.obj(raw);
            int first = ((Number) a.get("first")).intValue(), total = ((Number) a.get("chars")).intValue(), count = ((Number) a.get("count")).intValue();
            if (total < 0 || total > com.exchange.dmr.cn.agent.security.data.AiDataGuard.MAX_TEXT || count < 0 || count != (total + CHUNK - 1) / CHUNK || first < 1 || (long) first + count > n)
                complete = com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD;
            else {
                var out = new StringBuilder(total);
                for (int k = 0; k < count; k++) {
                    String chunk = decode(Json.str(j.record(first + k), "archiveChunk"));
                    if (chunk.length() != Math.min(CHUNK, total - k * CHUNK))
                        throw new IllegalStateException("Archive corrupt");
                    out.append(chunk);
                }
                complete = out.toString();
            }
        } else complete = Json.str(r, inline);
        String safe = response ? policy.filter(complete) : protectObservation(r, complete, policy);
        if (start > safe.length())
            throw new IllegalArgumentException("Protected view offset; restart at zero after rule changes");
        int end = (int) Math.min(safe.length(), (long) start + len);
        if (start > 0 && start < safe.length() && Character.isLowSurrogate(safe.charAt(start)))
            throw new IllegalArgumentException("Unicode offset");
        if (end < safe.length() && end > start && Character.isHighSurrogate(safe.charAt(end - 1))) end--;
        if (end == start && start < safe.length()) throw new IllegalArgumentException("Page too small");
        return Json.write(Json.map(response ? "responseId" : "resultId", n, "offset", start, "nextOffset", end, "totalChars", safe.length(), "redactionRevision", policy.revision(), "text", safe.substring(start, end)));
    }

    /**
     * Internal small-source projection for evidence retention. Authenticated journal only; raw stays in Java.
     */
    static Map<String, Object> retainedSource(CheckpointJournal j, long id) throws Exception {
        if (id < 1 || id >= j.nextId()) throw new IllegalArgumentException("Unknown evidence ID");
        var row = j.record((int) id);
        if (!"READY".equals(row.get("phase")) || !(row.get("lastResultId") instanceof Number n) || n.longValue() != id)
            throw new IllegalArgumentException("Not committed evidence");
        String text = Json.str(row, "observation");
        if (row.get("archive") instanceof Map<?, ?> ar) {
            long size = ((Number) ar.get("chars")).longValue();
            if (size > 4000) throw new IllegalArgumentException("Large evidence needs explicit paging");
            var page = Json.obj(Json.parse(readStored(j, row, (int) id, 0, (int) size, "archive", "observation", "resultId")));
            if (!(page.get("text") instanceof String value))
                throw new IllegalArgumentException("Binary evidence needs explicit paging");
            text = value;
        }
        var result = Json.map("observation", text);
        for (String k : List.of("lastKind", "lastName", "lastOutcome", "failureDetail", "publicAction", "protectedPage"))
            if (row.containsKey(k)) result.put(k, row.get(k));
        return result;
    }

    public static String currentProtectedObservation(CheckpointJournal j, Map<String, Object> r, com.exchange.dmr.cn.agent.security.data.AiDataGuard.Policy policy) throws Exception {
        if (r.get("replanAdvice") instanceof Map<?, ?> && r.get("lastResultId") instanceof Number ref && ref.intValue() > 0 && ref.intValue() < j.nextId()) {
            var committed = j.record(ref.intValue());
            if ("READY".equals(committed.get("phase")) && Objects.equals(committed.get("lastResultId"), r.get("lastResultId")))
                r = committed;
        }
        String text = Json.str(r, "observation");
        if (Set.of("RUN_READ_WORKFLOW", "RUN_WORKFLOW").contains(String.valueOf(r.getOrDefault("lastKind", ""))) && r.get("archive") instanceof Map<?, ?> a && a.get("chars") instanceof Number n && n.longValue() > 4000 && n.longValue() <= 200000 && r.get("lastResultId") instanceof Number id) {
            try {
                var full = Json.obj(Json.parse(readStored(j, r, id.intValue(), 0, n.intValue(), "archive", "observation", "resultId")));
                text = Json.str(full, "text");
            } catch (RuntimeException invalid) {
                return com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD;
            }
        }
        return protectObservation(r, text, policy);
    }

    public static String protectObservation(Map<String, Object> r, String text, com.exchange.dmr.cn.agent.security.data.AiDataGuard.Policy policy) {
        if (policy == null) return text;
        String kind = String.valueOf(r.getOrDefault("lastKind", "")), name = String.valueOf(r.getOrDefault("lastName", ""));
        if (Set.of("READ_RESULT", "READ_RESPONSE").contains(kind))
            return r.get("protectedPage") instanceof Number rev && rev.longValue() == policy.revision() ? policy.filter(text) : com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD;
        if (Set.of("RUN_READ_WORKFLOW", "RUN_WORKFLOW").contains(kind) && r.get("lastOutcome") instanceof Map<?, ?> o && "ACTION_REJECTED".equals(o.get("code")) && r.get("failureDetail") instanceof Map<?, ?> detail)
            return policy.filter(Json.write(Json.map("code", "ACTION_REJECTED", "failure", detail)));
        if (Set.of("RUN_READ_WORKFLOW", "RUN_WORKFLOW").contains(kind)) {
            if (!(r.get("publicAction") instanceof Map<?, ?> action) || !(action.get("args") instanceof Map<?, ?> args) || !(args.get("plan") instanceof String plan))
                return com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD;
            return "RUN_WORKFLOW".equals(kind) ? com.exchange.dmr.cn.agent.runtime.workflow.TaskWorkflow.safeView(plan, text, policy) : com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow.safeView(plan, text, policy);
        }
        if ("CALL_TOOL".equals(kind)) {
            if (!(r.get("publicAction") instanceof Map<?, ?> action) || !(action.get("args") instanceof Map<?, ?> args) || !name.equals(action.get("name")))
                return com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD;
            return policy.tool(name, Json.obj(args), text);
        }
        return policy.filter(text);
    }

    private static String readStored(CheckpointJournal j, Map<String, Object> r, int id, int start, int len, String archive, String inline, String key) throws Exception {
        int total;
        String text;
        if (r.get(archive) instanceof Map<?, ?> raw) {
            var a = Json.obj(raw);
            int first = ((Number) a.get("first")).intValue();
            total = ((Number) a.get("chars")).intValue();
            if (start > total) throw new IllegalArgumentException("Offset");
            int end = (int) Math.min(total, (long) start + len);
            var out = new StringBuilder();
            for (int pos = start; pos < end; ) {
                var record = j.record(first + pos / CHUNK);
                String chunk = decode(Json.str(record, "archiveChunk"));
                int from = pos % CHUNK, k = Math.min(end - pos, chunk.length() - from);
                if (k <= 0) throw new IllegalStateException("Archive corrupt");
                out.append(chunk, from, from + k);
                pos += k;
            }
            text = out.toString();
        } else {
            String v = Json.str(r, inline);
            total = v.length();
            if (start > total) throw new IllegalArgumentException("Offset");
            text = v.substring(start, (int) Math.min(total, (long) start + len));
        }
        return page(id, start, total, text, key);
    }

    private static boolean validText(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 0) return false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(++i))) return false;
            } else if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }

    private static String page(int id, int start, int total, String text, String key) {
        int next = start + text.length();
        // For binary-like text or a split surrogate, preserve exact UTF-16 units as Base64.
        if (!validText(text))
            return Json.write(Json.map(key, id, "offset", start, "nextOffset", next, "totalChars", total, "encoding", "base64-utf16be", "encodedText", encode(text)));
        return Json.write(Json.map(key, id, "offset", start, "nextOffset", next, "totalChars", total, "text", text));
    }
}
