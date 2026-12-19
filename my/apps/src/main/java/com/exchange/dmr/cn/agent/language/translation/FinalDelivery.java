package com.exchange.dmr.cn.agent.language.translation;

import com.exchange.dmr.cn.agent.api.Model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Presentation only: no registry, tool runner, task journal or action parser is reachable here.
 */
public final class FinalDelivery {
    private FinalDelivery() {
    }

    public static Map<String, Object> pending(Map<String, Object> raw) {
        var out = new LinkedHashMap<>(raw);
        if ("COMPLETE".equals(raw.get("status"))) {
            out.put("presentationState", "PENDING");
            out.putIfAbsent("sourceLocale", raw.getOrDefault("locale", "en"));
        }
        return out;
    }

    public static Map<String, Object> deliver(Map<String, Object> raw, String locale, Map<String, Object> prefs, TranslationService service, Model model, int window, int output, boolean alreadyLocalized) throws Exception {
        var out = new LinkedHashMap<>(raw);
        if (!"COMPLETE".equals(raw.get("status"))) return out;
        String source = String.valueOf(raw.getOrDefault("sourceAnswer", raw.getOrDefault("answer", "")));
        out.put("sourceAnswer", source);
        out.putIfAbsent("sourceLocale", raw.getOrDefault("locale", "en"));
        out.put("answer", source);
        out.put("locale", out.get("sourceLocale"));
        out.put("presentationState", "NOT_REQUIRED");
        out.remove("presentationTokens");
        var translated = alreadyLocalized ? new TranslationService.Result(source, locale, "MODEL_REQUESTED", 0) : service.translate(source, locale, model, window, output);
        out.put("translationState", translated.state());
        out.put("translationTokens", translated.tokens());
        if (!Set.of("READY", "MODEL_REQUESTED").contains(translated.state())) {
            out.put("presentationState", "TRANSLATION_" + translated.state());
            return out;
        }
        out.put("answer", translated.text());
        out.put("locale", locale);
        if (prefs.isEmpty()) return out;
        TranslationService.Result styled;
        try {
            styled = service.style(translated.text(), locale, prefs, model, window, output);
        } catch (Exception failure) {
            out.put("presentationState", "UNAVAILABLE");
            return out;
        }
        out.put("presentationState", styled.state().equals("PENDING") ? "UNKNOWN" : styled.state());
        out.put("presentationTokens", styled.tokens());
        if ("READY".equals(styled.state())) out.put("answer", styled.text());
        return out;
    }

    public static Map<String, Object> unavailable(Map<String, Object> raw) {
        var out = new LinkedHashMap<>(raw);
        out.put("presentationState", "UNAVAILABLE");
        return out;
    }
}
