package com.exchange.dmr.cn.agent.runtime.guard;

import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;

/**
 * Persisted per-frame no-progress guard, including alternating A/B cycles.
 */
public final class LoopGuard {
    private LoopGuard() {
    }

    public static boolean observed(Map<String, Object> s, String fingerprint, String result) {
        String hash;
        try {
            var d = MessageDigest.getInstance("SHA-256");
            d.update(fingerprint.getBytes(StandardCharsets.UTF_8));
            d.update((byte) 0);
            hash = HexFormat.of().formatHex(d.digest(result.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        var samples = HistoryIndex.list(s, "progressSamples");
        samples.add(hash);
        while (samples.size() > 16) samples.removeFirst();
        s.put("progressSamples", samples);
        return Collections.frequency(samples, hash) >= 3;
    }
}
