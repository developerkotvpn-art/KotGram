package com.kotgram;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

// Kot-proxy, the pool part. We pull public mtproto lists, check them from the phone itself
// (what works on one provider is often blocked on another), keep the best ones and put them
// into telegram's normal proxy list. Switching between them lives in KotWatch.
public final class KotProxy {

    private static final int TCP_TIMEOUT = 2000;
    private static final int TCP_THREADS = 64;
    // how many of the best tcp answers go to the real mtproto check
    private static final int DEEP_CHECK = 90;
    // real checks at once, the native side doesn't like hundreds of parallel handshakes
    private static final int DEEP_BATCH = 30;
    // no full rescan more often than this, even if everything looks dead
    private static final long MIN_RESCAN_GAP = 10 * 60 * 1000L;

    private static boolean started;
    private static volatile boolean checking;
    private static long lastScanAt;
    private static final Set<String> inFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private KotProxy() {
    }

    public static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("kotgram", Context.MODE_PRIVATE);
    }

    public static boolean isEnabled() {
        return prefs().getBoolean("proxy_on", true);
    }

    public static boolean isChecking() {
        return checking;
    }

    public static void setEnabled(boolean on) {
        prefs().edit().putBoolean("proxy_on", on).apply();
        apply(on);
        // first time on, or the list is old: go look for fresh ones
        if (on && (pool().size() <= 1 || isStale())) recheck();
    }

    // called once from ApplicationLoader.postInitApplication
    public static void init() {
        if (started) return;
        started = true;
        AndroidUtilities.runOnUIThread(() -> {
            apply(false);
            KotWatch.start();
            if (isEnabled() && isStale()) recheck();
        });
    }

    private static boolean isStale() {
        long last = prefs().getLong("proxy_checked_at", 0);
        return Math.abs(System.currentTimeMillis() - last) > KotConfig.PROXY_RECHECK_MS;
    }

    // the watcher calls this when too few proxies are alive
    public static void recheckIfDry() {
        if (lastScanAt != 0 && SystemClock.elapsedRealtime() - lastScanAt < MIN_RESCAN_GAP) return;
        recheck();
    }

    // safe to call many times, a second call while checking does nothing
    public static void recheck() {
        if (checking) return;
        checking = true;
        lastScanAt = SystemClock.elapsedRealtime();
        notifyChanged();
        Utilities.globalQueue.postRunnable(() -> {
            List<ProxySettings> found = new ArrayList<>();
            try {
                found = discover();
                if (!found.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    List<String> keys = new ArrayList<>();
                    for (ProxySettings s : found) {
                        sb.append(s.getLink()).append('\n');
                        keys.add(key(s));
                    }
                    prefs().edit()
                            .putString("proxy_list", sb.toString())
                            .putLong("proxy_checked_at", System.currentTimeMillis())
                            .apply();
                    KotStats.save(keys);
                }
                // nothing found = probably no internet at all, keep the old pool
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final List<ProxySettings> forGeo = found.isEmpty() ? pool() : found;
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                apply(false);
                Utilities.globalQueue.postRunnable(() -> lookupCountries(forGeo));
            });
        });
    }

    /* ---------- discovery ---------- */

    // runs on a background thread, 20-60 seconds depending on the network
    private static List<ProxySettings> discover() throws InterruptedException {
        Map<String, ProxySettings> all = new LinkedHashMap<>();
        ProxySettings own = ownProxy();
        if (own != null) all.put(key(own), own);
        // the old pool goes in too, a known good proxy is worth re-testing
        for (ProxySettings s : pool()) all.put(key(s), s);

        // all lists at once, each from github or its cdn mirror
        Map<String, Integer> tiers = new ConcurrentHashMap<>();
        Map<String, ProxySettings> fromLists = new ConcurrentHashMap<>();
        ExecutorService net = Executors.newFixedThreadPool(KotConfig.PROXY_SOURCES.length);
        for (Object[] src : KotConfig.PROXY_SOURCES) {
            net.execute(() -> {
                String body = downloadSource((String) src[0]);
                if (body == null) return;
                int tier = (Integer) src[1];
                for (ProxySettings s : parse(body)) {
                    if (!looksSane(s)) continue;
                    String k = key(s);
                    fromLists.put(k, s);
                    Integer old = tiers.get(k);
                    if (old == null || tier < old) tiers.put(k, tier);
                }
            });
        }
        net.shutdown();
        net.awaitTermination(40, TimeUnit.SECONDS);
        all.putAll(fromLists);
        for (Map.Entry<String, Integer> e : tiers.entrySet()) KotStats.get(e.getKey()).tier = e.getValue();
        if (all.isEmpty()) return new ArrayList<>();

        // step 1: plain tcp connect, cheap and weeds out most of the dead ones
        Map<String, Long> tcp = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(TCP_THREADS);
        for (Map.Entry<String, ProxySettings> e : all.entrySet()) {
            pool.execute(() -> {
                long ms = tcpPing(e.getValue());
                if (ms >= 0) {
                    tcp.put(e.getKey(), ms);
                    KotStats.get(e.getKey()).tcpMs = ms;
                }
            });
        }
        pool.shutdown();
        pool.awaitTermination(60, TimeUnit.SECONDS);
        if (tcp.isEmpty()) return new ArrayList<>();

        // best candidates by score: tcp time plus what we know about the kind and the source
        List<String> alive = new ArrayList<>(tcp.keySet());
        Collections.sort(alive, (a, b) -> Float.compare(KotStats.score(a, all.get(a)), KotStats.score(b, all.get(b))));
        if (own != null && alive.remove(key(own))) alive.add(0, key(own));
        if (alive.size() > DEEP_CHECK) alive = alive.subList(0, DEEP_CHECK);

        // step 2: the same check telegram does in the proxy list, a real mtproto handshake
        int passed = 0;
        for (int from = 0; from < alive.size(); from += DEEP_BATCH) {
            List<String> batch = alive.subList(from, Math.min(alive.size(), from + DEEP_BATCH));
            CountDownLatch latch = new CountDownLatch(batch.size());
            for (String k : batch) {
                checkRaw(all.get(k), ms -> latch.countDown());
            }
            latch.await(12, TimeUnit.SECONDS);
            for (String k : batch) if (KotStats.fresh(k, 5 * 60_000L)) passed++;
            // enough good ones, no need to hammer the rest
            if (passed >= KotConfig.PROXY_POOL) break;
        }

        List<String> good = new ArrayList<>();
        for (String k : alive) if (KotStats.fresh(k, 5 * 60_000L)) good.add(k);
        // native check can stay silent right after install, then tcp is all we have
        if (good.isEmpty()) good = new ArrayList<>(alive.subList(0, Math.min(alive.size(), KotConfig.PROXY_VISIBLE)));

        Collections.sort(good, (a, b) -> Float.compare(KotStats.score(a, all.get(a)), KotStats.score(b, all.get(b))));
        List<ProxySettings> out = new ArrayList<>();
        if (own != null && good.remove(key(own))) out.add(own); // ours first, it shows our group
        for (String k : good) {
            if (out.size() >= KotConfig.PROXY_POOL) break;
            out.add(all.get(k));
        }
        return out;
    }

    // all-zero secrets, empty hosts and such are junk that only wastes a check
    private static boolean looksSane(ProxySettings s) {
        String secret = s.getSecret();
        if (TextUtils.isEmpty(secret) || secret.length() < 32) return false;
        if (secret.replace("0", "").isEmpty()) return false;
        return s.getPort() > 0 && s.getPort() < 65536 && !TextUtils.isEmpty(s.getAddress());
    }

    private static long tcpPing(ProxySettings s) {
        long start = SystemClock.elapsedRealtime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(s.getAddress(), s.getPort()), TCP_TIMEOUT);
            return SystemClock.elapsedRealtime() - start;
        } catch (Exception e) {
            return -1;
        }
    }

    /* ---------- real checks, shared with the watcher ---------- */

    // real mtproto check, result goes into KotStats. cb gets ms or -1, on any thread
    static void checkRaw(ProxySettings s, Utilities.Callback<Long> cb) {
        String k = key(s);
        if (!inFlight.add(k)) {
            cb.run(-1L);
            return;
        }
        try {
            ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(s, time -> {
                inFlight.remove(k);
                if (time > 0) KotStats.ok(k, time);
                else KotStats.fail(k);
                cb.run(time);
            });
        } catch (Throwable e) {
            inFlight.remove(k);
            KotStats.fail(k);
            cb.run(-1L);
        }
    }

    // same, but also updates the row in telegram's proxy list. cb on the ui thread
    static void check(SharedConfig.ProxyInfo info, Utilities.Callback<Long> cb) {
        if (inFlight.contains(key(info.settings))) {
            // someone is already asking this one, don't mark it dead for that
            if (cb != null) AndroidUtilities.runOnUIThread(() -> cb.run(-1L));
            return;
        }
        info.checking = true;
        checkRaw(info.settings, time -> AndroidUtilities.runOnUIThread(() -> {
            info.checking = false;
            info.availableCheckTime = SystemClock.elapsedRealtime();
            info.available = time > 0;
            info.ping = time > 0 ? time : 0;
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyCheckDone, info);
            if (cb != null) cb.run(time);
        }));
    }

    public static boolean isInFlight(SharedConfig.ProxyInfo info) {
        return info != null && inFlight.contains(key(info.settings));
    }

    /* ---------- pool and telegram's list ---------- */

    public static int count() {
        return isEnabled() ? ours().size() : 0;
    }

    public static boolean isOurs(SharedConfig.ProxyInfo info) {
        return info != null && prefs().getStringSet("proxy_keys", new HashSet<>()).contains(key(info.settings));
    }

    // our proxies currently sitting in telegram's list
    public static List<SharedConfig.ProxyInfo> ours() {
        List<SharedConfig.ProxyInfo> out = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : SharedConfig.proxyList) if (isOurs(info)) out.add(info);
        return out;
    }

    static ProxySettings ownProxy() {
        List<ProxySettings> l = parse(KotConfig.OWN_PROXY);
        return l.isEmpty() ? null : l.get(0);
    }

    static boolean isOwn(SharedConfig.ProxyInfo info) {
        ProxySettings own = ownProxy();
        return own != null && info != null && key(own).equals(key(info.settings));
    }

    private static List<ProxySettings> pool() {
        String cached = prefs().getString("proxy_list", null);
        if (cached != null) {
            List<ProxySettings> list = parse(cached);
            if (!list.isEmpty()) return list;
        }
        return parse(KotConfig.OWN_PROXY);
    }

    // what goes into telegram's list: the best of the pool right now
    private static List<ProxySettings> visible() {
        List<ProxySettings> list = new ArrayList<>(pool());
        Map<String, Float> score = new HashMap<>();
        for (ProxySettings s : list) score.put(key(s), KotStats.score(key(s), s));
        Collections.sort(list, (a, b) -> Float.compare(score.get(key(a)), score.get(key(b))));
        ProxySettings own = ownProxy();
        if (own != null) {
            for (int i = 0; i < list.size(); i++) {
                if (key(list.get(i)).equals(key(own))) {
                    // ours stays on top unless it's in quarantine
                    if (!KotStats.quarantined(key(own))) list.add(0, list.remove(i));
                    break;
                }
            }
        }
        return list.size() > KotConfig.PROXY_VISIBLE ? new ArrayList<>(list.subList(0, KotConfig.PROXY_VISIBLE)) : list;
    }

    static List<ProxySettings> parse(String text) {
        List<ProxySettings> out = new ArrayList<>();
        if (TextUtils.isEmpty(text)) return out;
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            try {
                ProxySettings s = ProxySettings.fromUri(Uri.parse(line));
                // only mtproto, socks lists need a login and web proxies have no port to ping
                if (s != null && s.isValid() && s.getType() == ProxySettings.Type.MTPROTO) out.add(s);
            } catch (Exception ignore) {
                // lists are full of junk lines, not worth logging each one
            }
        }
        return out;
    }

    static String key(ProxySettings s) {
        return s.getType() + "|" + s.getAddress() + "|" + s.getPort() + "|" + s.getSecret();
    }

    private static void notifyChanged() {
        AndroidUtilities.runOnUIThread(() ->
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged));
    }

    // force = user just turned it on, so switch even if telegram's proxy toggle was off
    static void apply(boolean force) {
        SharedConfig.loadProxyList();
        SharedPreferences p = prefs();
        Set<String> oldKeys = new HashSet<>(p.getStringSet("proxy_keys", new HashSet<>()));
        List<ProxySettings> fresh = isEnabled() ? visible() : new ArrayList<>();
        Set<String> newKeys = new HashSet<>();
        for (ProxySettings s : fresh) newKeys.add(key(s));

        // drop our old proxies that are not in the list anymore
        for (SharedConfig.ProxyInfo info : new ArrayList<>(SharedConfig.proxyList)) {
            String k = key(info.settings);
            if (oldKeys.contains(k) && !newKeys.contains(k)) {
                // never yank the proxy we're sitting on, it breaks whatever is in flight (login, uploads).
                // if it really died the watcher moves on, and the next refresh cleans it up
                if (info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled()) {
                    newKeys.add(k);
                    continue;
                }
                SharedConfig.deleteProxy(info);
            }
        }
        p.edit().putStringSet("proxy_keys", newKeys).apply();
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        if (fresh.isEmpty()) return;

        SharedConfig.ProxyInfo first = null;
        for (ProxySettings s : fresh) {
            SharedConfig.ProxyInfo info = SharedConfig.addProxy(new SharedConfig.ProxyInfo(s));
            if (first == null) first = info;
        }

        if (SharedConfig.isProxyEnabled()) return; // already on some proxy (ours or user's own), leave it
        // turn on by ourselves only once, after that it's the user's call
        if (!force && p.getBoolean("proxy_auto_done", false)) return;
        p.edit().putBoolean("proxy_auto_done", true).apply();
        enable(first);
    }

    static void enable(SharedConfig.ProxyInfo info) {
        SharedPreferences.Editor e = MessagesController.getGlobalMainSettings().edit();
        info.settings.toSharedPreferences(e);
        e.putBoolean("proxy_enabled", true);
        e.commit();
        SharedConfig.currentProxy = info;
        ConnectionsManager.setProxySettings(true, info.settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
    }

    /* ---------- country flags in the proxy list ---------- */

    // "DE|Германия" or null if we don't know yet
    private static String geo(String address) {
        return prefs().getString("geo_" + address, null);
    }

    // flag + address for the telegram proxy list cell, only for our proxies
    public static CharSequence decorate(SharedConfig.ProxyInfo info, CharSequence text) {
        if (info == null || !isOurs(info)) return text;
        String g = geo(info.settings.getAddress());
        if (g == null) return text;
        String[] p = g.split("\\|", 2);
        if (p.length < 2 || p[0].length() != 2) return text;
        return flag(p[0]) + "  " + text + "  ·  " + p[1];
    }

    private static String flag(String cc) {
        cc = cc.toUpperCase();
        int a = 0x1F1E6 + cc.charAt(0) - 'A';
        int b = 0x1F1E6 + cc.charAt(1) - 'A';
        return new String(Character.toChars(a)) + new String(Character.toChars(b));
    }

    // runs on a background thread. ipwho.is is free and needs no key; failing here just means no flag
    private static void lookupCountries(List<ProxySettings> list) {
        boolean changed = false;
        int n = 0;
        for (ProxySettings s : list) {
            if (n++ >= KotConfig.PROXY_VISIBLE) break;
            String addr = s.getAddress();
            if (geo(addr) != null) continue;
            try {
                String ip = java.net.InetAddress.getByName(addr).getHostAddress();
                String body = download("https://ipwho.is/" + ip + "?fields=success,country,country_code&lang=ru");
                if (body == null) continue;
                org.json.JSONObject j = new org.json.JSONObject(body);
                if (!j.optBoolean("success")) continue;
                String cc = j.optString("country_code"), name = j.optString("country");
                if (cc.length() != 2 || name.isEmpty()) continue;
                prefs().edit().putString("geo_" + addr, cc + "|" + name).apply();
                changed = true;
            } catch (Exception ignore) {
                // dns or network hiccup, try again next time
            }
        }
        if (changed) notifyChanged();
    }

    /* ---------- downloads ---------- */

    // "user/repo@branch/path": github raw first, jsdelivr if raw is blocked or down
    private static String downloadSource(String src) {
        int at = src.indexOf('@');
        int slash = src.indexOf('/', at);
        if (at < 0 || slash < 0) return null;
        String repo = src.substring(0, at), branch = src.substring(at + 1, slash), path = src.substring(slash + 1);
        String body = download("https://raw.githubusercontent.com/" + repo + "/" + branch + "/" + path);
        if (body == null) body = download("https://cdn.jsdelivr.net/gh/" + repo + "@" + branch + "/" + path);
        return body;
    }

    private static String download(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 1024 * 1024) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
