package com.exchange.dmr.cn.agent.language.translation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Preserve non-prose literals as placeholders. Reject translations that lose, duplicate or invent a marker.
 */
public final class ProtectedText {
    private static final Pattern PART = Pattern.compile("(?s)```.*?```|`[^`\\r\\n]+`|https?://[^\\s<>]+|(?<![A-Za-z0-9_])[-+]?\\d+(?:[.,:/-]\\d+)*(?:%|[eE][-+]?\\d+)?(?![A-Za-z0-9_])");
    // A style rewrite must also keep visible receipt codes and unquoted registered technical identifiers.
    private static final Pattern STYLE_PART = Pattern.compile(PART.pattern() + "|(?<![A-Za-z0-9_])(?:PASS|FAIL|UNKNOWN|SKIPPED|NOT_TESTED|COMPLETE|BLOCKED|WAITING|CANCELLED|SUCCESS|FAILURE|RETURNED)(?![A-Za-z0-9_])|(?<![A-Za-z0-9_])(?:db|redis|es|amqp|mq|memory|knowledge|learning|repair|configuration|dictionary|connector|file)\\.[A-Za-z][A-Za-z0-9_.-]*|(?:chat|session)_[A-Za-z0-9_-]+");
    private static final Pattern MARKER = Pattern.compile("__DMR_LITERAL_[0-9]+__");
    private final String masked;
    private final List<String> originals;

    private ProtectedText(String masked, List<String> originals) {
        this.masked = masked;
        this.originals = List.copyOf(originals);
    }

    public String masked() {
        return masked;
    }

    public static ProtectedText of(String source) {
        return of(source, false);
    }

    public static ProtectedText of(String source, boolean style) {
        if (MARKER.matcher(source).find()) throw new IllegalArgumentException("Reserved translation marker");
        var values = new ArrayList<String>();
        var matcher = (style ? STYLE_PART : PART).matcher(source);
        var out = new StringBuilder();
        while (matcher.find()) {
            String marker = "__DMR_LITERAL_" + values.size() + "__";
            values.add(matcher.group());
            matcher.appendReplacement(out, Matcher.quoteReplacement(marker));
        }
        matcher.appendTail(out);
        return new ProtectedText(out.toString(), values);
    }

    public String restore(String translated) {
        var seen = new HashSet<Integer>();
        var m = MARKER.matcher(translated);
        var out = new StringBuilder();
        while (m.find()) {
            int i = Integer.parseInt(m.group().substring(14, m.group().length() - 2));
            if (i >= originals.size() || !seen.add(i)) throw new IllegalArgumentException("Invalid translation marker");
            m.appendReplacement(out, Matcher.quoteReplacement(originals.get(i)));
        }
        m.appendTail(out);
        if (seen.size() != originals.size()) throw new IllegalArgumentException("Missing protected literal");
        return out.toString();
    }
}
