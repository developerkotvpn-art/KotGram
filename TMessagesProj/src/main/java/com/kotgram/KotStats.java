package com.kotgram;

import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.utils.proxy.ProxySettings;

import java.util.HashMap;
import java.util.Map;

// what we know about each proxy: smoothed ping, how often it fails, when it's allowed back.
// the score is "how bad", lower wins. stability matters more than a few ms of ping
public final class KotStats {

    public static final class Stat {
        public float ping = -1;        // smoothed, ms, -1 = never answered
        public int ok;
        public int fail;
        public int streak;             // fails in a row
        public long quarantineUntil;   // wall clock
        public long checkedAt;         // elapsedRealtime of the last real check, 0 = not in this session
        public long tcpMs = -1;        // from the last discovery, a hint before the first real check
        public int tier = 2;           // source tier, see KotConfig.PROXY_SOURCES
    }

    private static final Map<String, Stat> stats = new HashMap<>();
    private static boolean loaded;

    private KotStats() {
    }

    public static synchronized Stat get(String key) {
        load();
        Stat s = stats.get(key);
        if (s == null) {
            s = new Stat();
            stats.put(key, s);
        }
        return s;
    }

    public static synchronized void ok(String key, long ms) {
        Stat s = get(key);
        // ewma: one slow answer moves the needle, but doesn't throw a good proxy away
        s.ping = s.ping < 0 ? ms : s.ping * 0.65f + ms * 0.35f;
        s.ok++;
        s.streak = 0;
        s.quarantineUntil = 0;
        s.checkedAt = SystemClock.elapsedRealtime();
    }

    public static synchronized void fail(String key) {
        Stat s = get(key);
        s.fail++;
        s.streak++;
        s.checkedAt = SystemClock.elapsedRealtime();
        // 1, 2, 4, 8 ... minutes, capped at an hour. a flaky one comes back later, a dead one stays out
        long minutes = Math.min(60, 1L << Math.min(6, s.streak - 1));
        s.quarantineUntil = System.currentTimeMillis() + minutes * 60_000L;
    }

    public static synchronized boolean quarantined(String key) {
        return get(key).quarantineUntil > System.currentTimeMillis();
    }

    // checked fine within the last maxAgeMs of this session
    public static synchronized boolean fresh(String key, long maxAgeMs) {
        Stat s = get(key);
        return s.checkedAt != 0 && s.streak == 0 && s.ping >= 0
                && SystemClock.elapsedRealtime() - s.checkedAt < maxAgeMs;
    }

    // network changed: old pings say nothing about the new one, keep only the long-term record
    public static synchronized void forgetFreshness() {
        for (Stat s : stats.values()) {
            s.checkedAt = 0;
            s.streak = 0;
            s.quarantineUntil = 0;
        }
    }

    public static synchronized float score(String key, ProxySettings p) {
        Stat s = get(key);
        if (s.quarantineUntil > System.currentTimeMillis()) return Float.MAX_VALUE;
        float base;
        if (s.ping >= 0) {
            base = s.ping;
        } else if (s.tcpMs >= 0) {
            base = s.tcpMs * 2 + 300;
        } else {
            base = 2000;
        }
        float failRate = (float) s.fail / (s.ok + s.fail + 1);
        base += 1500 * failRate;
        base += kindPenalty(p);
        if (s.tier == 0) base -= 150;
        else if (s.tier == 1) base -= 50;
        return Math.max(1, base);
    }

    // fake-tls (ee) looks like normal https to dpi, padded (dd) a bit worse, plain ones die first.
    // a fake-tls proxy pretending to be a russian site is the hardest to tell from real traffic here
    private static float kindPenalty(ProxySettings p) {
        String secret = p.getSecret();
        if (TextUtils.isEmpty(secret)) return 400;
        String s = secret.toLowerCase();
        if (s.startsWith("ee")) {
            String sni = sni(s);
            return sni != null && (sni.endsWith(".ru") || sni.endsWith(".su") || sni.endsWith(".xn--p1ai")) ? -100 : 0;
        }
        if (s.startsWith("dd")) return 150;
        return 400;
    }

    // domain baked into an ee secret: "ee" + 16 bytes of key + domain, all hex
    public static String sni(String secret) {
        if (secret == null || secret.length() <= 34) return null;
        try {
            String hex = secret.substring(34);
            byte[] b = new byte[hex.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            return new String(b, "UTF-8").toLowerCase();
        } catch (Exception e) {
            return null; // base64 secrets and other oddities
        }
    }

    /* ---------- persistence, only the long-term part ---------- */

    private static void load() {
        if (loaded) return;
        loaded = true;
        String raw = KotProxy.prefs().getString("proxy_stats", null);
        if (raw == null) return;
        for (String line : raw.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 6) continue;
            try {
                Stat s = new Stat();
                s.ping = Float.parseFloat(f[1]);
                s.ok = Integer.parseInt(f[2]);
                s.fail = Integer.parseInt(f[3]);
                s.quarantineUntil = Long.parseLong(f[4]);
                s.tier = Integer.parseInt(f[5]);
                stats.put(f[0], s);
            } catch (Exception ignore) {
                // old or broken line, skip
            }
        }
    }

    // keeps only the keys still in use so the prefs don't grow forever
    public static synchronized void save(Iterable<String> keep) {
        load();
        StringBuilder sb = new StringBuilder();
        for (String k : keep) {
            Stat s = stats.get(k);
            if (s == null) continue;
            // old counts fade, so a proxy that was bad last week gets a fair chance today
            int ok = Math.min(s.ok, 50), fail = Math.min(s.fail, 50);
            sb.append(k).append('\t').append(s.ping).append('\t').append(ok).append('\t').append(fail)
                    .append('\t').append(s.quarantineUntil).append('\t').append(s.tier).append('\n');
        }
        KotProxy.prefs().edit().putString("proxy_stats", sb.toString()).apply();
    }
}
