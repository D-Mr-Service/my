package com.exchange.dmr.cn.agent.knowledge.embedding;

import java.util.ArrayList;
import java.util.List;

public final class VectorMath {
    private VectorMath() {
    }

    public static List<Double> parse(Object raw) {
        if (!(raw instanceof List<?> a) || a.size() < 2 || a.size() > 4096)
            throw new IllegalArgumentException("Vector dimensions");
        var out = new ArrayList<Double>();
        double norm = 0;
        for (Object x : a) {
            if (!(x instanceof Number n) || !Double.isFinite(n.doubleValue()) || Math.abs(n.doubleValue()) > 1e6)
                throw new IllegalArgumentException("Vector value");
            double v = n.doubleValue();
            norm += v * v;
            out.add(v);
        }
        if (norm <= 0 || !Double.isFinite(norm)) throw new IllegalArgumentException("Zero vector");
        return List.copyOf(out);
    }

    public static double cosine(List<Double> a, List<Double> b) {
        if (a.size() != b.size()) throw new IllegalArgumentException("Dimension mismatch");
        double d = 0, x = 0, y = 0;
        for (int i = 0; i < a.size(); i++) {
            d += a.get(i) * b.get(i);
            x += a.get(i) * a.get(i);
            y += b.get(i) * b.get(i);
        }
        return d / Math.sqrt(x * y);
    }
}
