package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Offline hashed lexical features, not a neural semantic embedding. No remote API or tokens.
 */
public final class LocalFeatureEmbedding implements Model {
    public String identity() {
        return "local-feature-v1:512";
    }

    public Reply call(Request r) {
        return new Reply(Json.write(vector(r.context())), 0, 0, "stop", "");
    }

    public static List<Double> vector(String raw) {
        String s = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        double[] v = new double[512];
        var word = java.util.regex.Pattern.compile("[\\p{L}\\p{N}]+").matcher(s);
        while (word.find()) {
            String w = word.group();
            add(v, "w:" + w, 2);
            int[] cp = w.codePoints().toArray();
            for (int i = 0; i < cp.length; i++) {
                add(v, "c:" + new String(cp, i, 1), 0.5);
                if (i + 1 < cp.length) add(v, "b:" + new String(cp, i, 2), 1);
                if (i + 2 < cp.length) add(v, "t:" + new String(cp, i, 3), 1);
            }
        }
        double norm = 0;
        for (double x : v) norm += x * x;
        if (norm == 0) v[0] = 1;
        else {
            norm = Math.sqrt(norm);
            for (int i = 0; i < v.length; i++) v[i] /= norm;
        }
        return Arrays.stream(v).boxed().toList();
    }

    private static void add(double[] v, String s, double weight) {
        int h = s.hashCode();
        v[Math.floorMod(h, v.length)] += weight;
    }
}
