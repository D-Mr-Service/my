package com.exchange.dmr.cn.agent.learning;

import java.util.regex.Pattern;

/**
 * Conservative filter, not a universal secret detector. Raw sensitive evidence stays in its original controlled journal.
 */
public final class SourcePolicy {
    private static final Pattern SECRET = Pattern.compile("(?i)(authorization|api[-_ ]?key|password|passwd|secret|access[-_ ]?token|private[-_ ]?key|credential|bearer\\s+|sk-[a-z0-9_-]{8,}|BEGIN [A-Z ]*PRIVATE KEY|jdbc:|postgres(?:ql)?://|redis://|amqps?://)");

    private SourcePolicy() {
    }

    public static boolean safe(String text) {
        return text != null && text.indexOf(0) < 0 && !SECRET.matcher(text).find();
    }

    public static String category(String source, String name) {
        if (source.equals("USER")) return "USER_INPUT";
        if (source.equals("MODEL")) return "MODEL_PROPOSAL";
        if (source.equals("TASK")) return "TASK_RESULT";
        if (source.equals("EVENT")) return "EXTERNAL_EVENT";
        if (source.equals("TOOL_INPUT")) return "TOOL_INPUT";
        if (name.startsWith("knowledge.")) return "KNOWLEDGE";
        if (name.startsWith("skill.")) return "SKILL";
        if (name.startsWith("db.") || name.startsWith("redis.") || name.startsWith("es.") || name.startsWith("amqp."))
            return "DATA";
        if (name.startsWith("generated.") || name.startsWith("mcp.")) return "EXTERNAL";
        return "TOOL_RESULT";
    }
}
