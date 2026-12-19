package com.exchange.dmr.cn.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

public final class IpRules {
    static byte[] parse(String s) {
        try {
            if (s.contains(":")) {
                if (!s.matches("[0-9a-fA-F:.]+")) throw new IllegalArgumentException();
                return InetAddress.getByName(s).getAddress();
            }
            String[] p = s.split("\\.", -1);
            if (p.length != 4) throw new IllegalArgumentException();
            byte[] b = new byte[4];
            for (int i = 0; i < 4; i++) {
                if (!p[i].matches("0|[1-9][0-9]{0,2}")) throw new IllegalArgumentException();
                int n = Integer.parseInt(p[i]);
                if (n > 255) throw new IllegalArgumentException();
                b[i] = (byte) n;
            }
            return b;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid IP address: " + s);
        }
    }

    public static String canonical(String s) {
        try {
            return InetAddress.getByAddress(parse(s)).getHostAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    record Rule(byte[] ip, int bits) {
        boolean matches(byte[] other) {
            if (ip.length != other.length) return false;
            for (int i = 0; i < bits; i++) if (((ip[i / 8] ^ other[i / 8]) & (128 >> (i % 8))) != 0) return false;
            return true;
        }
    }

    static List<Rule> rules(String list) {
        List<Rule> out = new ArrayList<>();
        if (list.isBlank()) return out;
        for (String raw : list.trim().split("[\\s,;，；]+")) {
            String s = raw;
            int bits = -1;
            if (s.contains("*")) {
                String[] p = s.split("\\.", -1);
                if (p.length != 4) throw new IllegalArgumentException("Invalid IPv4 wildcard");
                boolean star = false;
                int fixed = 0;
                for (int i = 0; i < 4; i++) {
                    if (p[i].equals("*")) {
                        star = true;
                        p[i] = "0";
                    } else {
                        if (star) throw new IllegalArgumentException("Wildcards must be trailing");
                        fixed++;
                    }
                }
                s = String.join(".", p);
                bits = fixed * 8;
            } else if (s.contains("/")) {
                String[] p = s.split("/", -1);
                if (p.length != 2 || !p[1].matches("[0-9]{1,3}")) throw new IllegalArgumentException("Invalid CIDR");
                s = p[0];
                bits = Integer.parseInt(p[1]);
            }
            byte[] ip = parse(s);
            if (bits == -1) bits = ip.length * 8;
            if (bits > ip.length * 8) throw new IllegalArgumentException("Invalid CIDR range");
            out.add(new Rule(ip, bits));
            if (out.size() > 256) throw new IllegalArgumentException("Maximum 256 rules");
        }
        return out;
    }

    public static boolean allowed(String list, String ip) {
        List<Rule> rules = rules(list);
        byte[] b = parse(ip);
        return rules.isEmpty() || rules.stream().anyMatch(r -> r.matches(b));
    }
}
