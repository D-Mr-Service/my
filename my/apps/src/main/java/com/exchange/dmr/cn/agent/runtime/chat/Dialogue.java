package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Compact user corrections and previous clarification pairs, without intermediate tool data.
 */
public final class Dialogue {
    private static String normalized(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{P}\\s]+", "").replaceAll("请问|请告诉我|能否|麻烦|一下|您|你|具体|想要|可以|呢|吗|的", "")
                .replaceAll("哪一个|哪一份|哪份", "哪个");
    }

    public static boolean repeated(String a, String b) {
        String x = normalized(a), y = normalized(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        var ids = java.util.regex.Pattern.compile("[a-z0-9]+|删除|取消|保留|转入|转出|支付|退款|更新|查询");
        if (!ids.matcher(x).results().map(java.util.regex.MatchResult::group).toList().equals(ids.matcher(y).results().map(java.util.regex.MatchResult::group).toList()))
            return false;
        var left = pairs(x);
        var right = pairs(y);
        if (Math.min(left.size(), right.size()) < 4) return false;
        int total = left.size() + right.size();
        left.retainAll(right);
        return left.size() * 100 >= total * 40;
    }

    private static Set<String> pairs(String s) {
        Set<String> result = new HashSet<>();
        for (int i = 1; i < s.length(); i++) result.add(s.substring(i - 1, i + 1));
        return result;
    }

    public static List<Object> resolved(List<String> newest, String current) {
        var out = new ArrayList<Object>();
        String response = current;
        for (String line : newest) {
            var m = Json.obj(Json.parse(line));
            String answer = Json.str(m, "assistant").strip();
            if (answer.endsWith("?") || answer.endsWith("？")) {
                if (answer.length() <= 250 && response.length() <= 280)
                    out.addFirst(Json.map("asked", answer, "userReply", response));
                if (out.size() == 4) break;
            }
            response = Json.str(m, "user");
        }
        return out;
    }
}
