package com.lx04.mic;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

/** Pure helpers shared by the service and the desktop self-test. */
final class Net {
    private Net() { }

    /**
     * Finds the non-loopback peer currently connected to the device's adb port 5555.
     * /proc/net/tcp stores IPv4 addresses in host (little-endian) order and port 5555 as 15B3.
     */
    static String adbPeer(String procNet) {
        if (procNet == null) return null;
        String peer = null;
        for (String line : procNet.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 4) continue;
            if (!"01".equals(f[3])) continue; // TCP_ESTABLISHED
            int lp = f[1].lastIndexOf(':');
            if (lp <= 0 || !"15B3".equalsIgnoreCase(f[1].substring(lp + 1))) continue;
            int rp = f[2].lastIndexOf(':');
            if (rp <= 0) continue;
            String ip = ipv4(f[2].substring(0, rp));
            if (!valid(ip)) continue;
            if (peer != null && !peer.equals(ip)) return null; // ambiguous: retain the saved PC
            peer = ip;
        }
        return peer;
    }

    private static String ipv4(String hex) {
        String h = hex.toUpperCase(Locale.ROOT);
        if (h.length() == 32 && h.startsWith("0000000000000000FFFF0000")) h = h.substring(24);
        if (!h.matches("[0-9A-F]{8}")) return null;
        try {
            long v = Long.parseLong(h, 16);
            return ((v >> 0) & 255) + "." + ((v >> 8) & 255) + "." + ((v >> 16) & 255) + "." + ((v >> 24) & 255);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean valid(String ip) {
        if (ip == null) return false;
        if (ip.indexOf(':') >= 0) {
            if (!ip.matches("[0-9a-fA-F:]+")) return false;
            try {
                InetAddress a = InetAddress.getByName(ip); // numeric IPv6 literals only
                return a.getAddress().length == 16 && !a.isLoopbackAddress()
                        && !a.isAnyLocalAddress() && !a.isMulticastAddress();
            } catch (UnknownHostException e) {
                return false;
            }
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts)
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        int first = Integer.parseInt(parts[0]);
        return first > 0 && first != 127 && first < 224;
    }

    /** Stage a complete replacement before switching INPUT. Never flush INPUT or remove its live guard first. */
    static String firewall(String ip, String previous) {
        if (!valid(ip)) return null;
        String table = ip.contains(":") ? "ip6tables" : "iptables";
        String old = valid(previous) ? previous : ip;
        String oldTable = old.contains(":") ? "ip6tables" : "iptables";
        return "ok=yes; port='-p tcp -m tcp --dport 5555'; "
                + "first() { $t -w -S INPUT | grep '^-A ' | head -n 1; }; "
                + "valid() { rules=$($t -w -S $1) || return 1; "
                + "[ \"$(echo \"$rules\" | grep -c '^-A ')\" = \"$count\" ] && "
                + "[ \"$(echo \"$rules\" | tail -n 1)\" = \"-A $1 -j DROP\" ] && "
                + "$t -w -C $1 -i lo -j ACCEPT && "
                + "{ [ \"$count\" = 2 ] || $t -w -C $1 -s " + ip + " -j ACCEPT; }; }; "
                + "install_guard() { count=2; [ \"$t\" = " + table + " ] && count=3; "
                + "input=$($t -w -S INPUT) || return 1; top=$(echo \"$input\" | grep '^-A ' | head -n 1); "
                + "a=LX04_ADB_A; b=LX04_ADB_B; "
                + "case \"$(echo \"$input\" | grep ' -j LX04_ADB_[AB]$' | head -n 1)\" in *' -j LX04_ADB_B') a=LX04_ADB_B; b=LX04_ADB_A;; esac; "
                + "if [ \"$top\" = \"-A INPUT $port -j $a\" ] && valid $a; then return 0; fi; "
                + "while $t -w -D INPUT $port -j $b 2>/dev/null; do :; done; "
                + "$t -w -N $b 2>/dev/null || $t -w -F $b || return 1; "
                + "$t -w -A $b -i lo -j ACCEPT || return 1; "
                + "if [ \"$count\" = 3 ]; then $t -w -A $b -s " + ip + " -j ACCEPT || return 1; fi; "
                + "$t -w -A $b -j DROP && valid $b && $t -w -I INPUT 1 $port -j $b || return 1; "
                + "[ \"$(first)\" = \"-A INPUT $port -j $b\" ] || return 1; "
                + "while $t -w -D INPUT $port -j $a 2>/dev/null; do :; done; "
                + "$t -w -F $a 2>/dev/null && $t -w -X $a 2>/dev/null; "
                + "if [ \"$t\" = " + oldTable + " ]; then "
                + "while $t -w -D INPUT -s " + old + " $port -j ACCEPT 2>/dev/null; do :; done; fi; "
                + "return 0; }; "
                + "for t in iptables ip6tables; do install_guard 2>/dev/null || ok=no; done; echo $ok";
    }
}
