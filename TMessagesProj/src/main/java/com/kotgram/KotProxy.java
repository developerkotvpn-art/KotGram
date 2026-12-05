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

    // one probe = connect + handshake + telegram's answer. dead ones just time out
    private static final int PROBE_TIMEOUT = 5000;
    private static final int PROBE_THREADS = 48;
    // no point probing the whole internet, 600 gives plenty of good ones
    private static final int MAX_PROBES = 600;
    // no full rescan more often than this, even if everything looks dead
    private static final long MIN_RESCAN_GAP = 2 * 60 * 1000L;

    private static boolean started;
    private static volatile boolean checking;
    private static long lastScanAt;
    private static final Set<String> inFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    // the scan has its own threads, single checks (watcher, telegram's proxy list) their own,
    // so a failover never waits behind 600 queued scan probes
    private static final ExecutorService probes = Executors.newFixedThreadPool(PROBE_THREADS);
    private static final ExecutorService quick = Executors.newFixedThreadPool(12);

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
        if (on && (pool().size() < 3 || isStale())) recheck();
    }

    // called once from ApplicationLoader.postInitApplication
    public static void init() {
        if (started) return;
        started = true;
        AndroidUtilities.runOnUIThread(() -> {
            apply(false);
            KotWatch.start();
            // a thin pool (first start, or everything we had died) is as good as an old one
            if (isEnabled() && (isStale() || pool().size() < 3)) recheck();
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
                // nothing found = probably no internet at all, keep the old pool
                if (!found.isEmpty()) savePool(found, true);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final List<ProxySettings> forGeo = found.isEmpty() ? pool() : found;
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                apply(false);
                KotWatch.onPoolUpdated();
                Utilities.globalQueue.postRunnable(() -> lookupCountries(forGeo));
            });
        });
    }

    private static void savePool(List<ProxySettings> list, boolean full) {
        StringBuilder sb = new StringBuilder();
        List<String> keys = new ArrayList<>();
        for (ProxySettings s : list) {
            sb.append(s.getLink()).append('\n');
            keys.add(key(s));
        }
        SharedPreferences.Editor e = prefs().edit().putString("proxy_list", sb.toString());
        // a partial result is only good enough to get online, not to skip the next scan
        if (full) e.putLong("proxy_checked_at", System.currentTimeMillis());
        e.apply();
        KotStats.save(keys);
    }

    /* ---------- discovery ---------- */

    // runs on a background thread. the first working proxy usually shows up within a couple
    // of seconds and goes straight into telegram, the rest of the scan fills the pool behind it
    private static List<ProxySettings> discover() throws InterruptedException {
        Map<String, ProxySettings> all = new ConcurrentHashMap<>();
        final List<String> good = Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicInteger published = new java.util.concurrent.atomic.AtomicInteger();

        // the old pool is probed right away, while the lists are still downloading:
        // a proxy that worked yesterday is the best bet today
        List<String> old = new ArrayList<>();
        for (ProxySettings s : pool()) {
            all.put(key(s), s);
            old.add(key(s));
        }
        CountDownLatch oldDone = probeAll(old, all, good, published);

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
                    Integer was = tiers.get(k);
                    if (was == null || tier < was) tiers.put(k, tier);
                }
            });
        }
        net.shutdown();
        net.awaitTermination(40, TimeUnit.SECONDS);
        for (Map.Entry<String, Integer> e : tiers.entrySet()) KotStats.get(e.getKey()).tier = e.getValue();

        // the rest by promise: checked lists first, fake-tls before the other kinds
        List<String> order = new ArrayList<>();
        for (String k : fromLists.keySet()) {
            if (all.containsKey(k)) continue;
            all.put(k, fromLists.get(k));
            order.add(k);
        }
        final Map<String, Float> rank = new HashMap<>();
        for (String k : order) rank.put(k, KotStats.score(k, all.get(k)));
        Collections.sort(order, (a, b) -> Float.compare(rank.get(a), rank.get(b)));
        if (order.size() > MAX_PROBES) order = new ArrayList<>(order.subList(0, MAX_PROBES));

        CountDownLatch done = probeAll(order, all, good, published);
        oldDone.await(30, TimeUnit.SECONDS);
        done.await(90, TimeUnit.SECONDS);
        return snapshot(good, all);
    }

    private static CountDownLatch probeAll(List<String> keys, Map<String, ProxySettings> all,
                                           List<String> good, java.util.concurrent.atomic.AtomicInteger published) {
        CountDownLatch done = new CountDownLatch(keys.size());
        for (String k : keys) {
            probes.execute(() -> {
                try {
                    // enough found, the rest of the queue just drains
                    if (good.size() >= KotConfig.PROXY_POOL) return;
                    long ms = probeNow(all.get(k));
                    if (ms <= 0) return;
                    good.add(k);
                    // get the user online as soon as there is something, then once more with a
                    // better choice. the full list comes at the end
                    int n = good.size();
                    if ((n == 1 || n == 5) && published.getAndSet(Math.max(published.get(), n)) < n) {
                        publishEarly(snapshot(good, all));
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        return done;
    }

    private static List<ProxySettings> snapshot(List<String> good, Map<String, ProxySettings> all) {
        List<String> keys;
        synchronized (good) {
            keys = new ArrayList<>(good);
        }
        Collections.sort(keys, (a, b) -> Float.compare(KotStats.score(a, all.get(a)), KotStats.score(b, all.get(b))));
        List<ProxySettings> out = new ArrayList<>();
        for (String k : keys) {
            if (out.size() >= KotConfig.PROXY_POOL) break;
            out.add(all.get(k));
        }
        return out;
    }

    private static void publishEarly(List<ProxySettings> found) {
        if (found.isEmpty()) return;
        AndroidUtilities.runOnUIThread(() -> {
            // keep what the old pool had too, the scan isn't over yet
            Map<String, ProxySettings> merged = new LinkedHashMap<>();
            for (ProxySettings s : found) merged.put(key(s), s);
            for (ProxySettings s : pool()) {
                if (!KotStats.quarantined(key(s))) merged.put(key(s), s);
            }
            savePool(new ArrayList<>(merged.values()), false);
            apply(false);
            KotWatch.onPoolUpdated();
        });
    }

    // all-zero secrets, empty hosts and such are junk that only wastes a check
    private static boolean looksSane(ProxySettings s) {
        if (s.getType() == ProxySettings.Type.SOCKS5) {
            return s.getPort() > 0 && s.getPort() < 65536 && !TextUtils.isEmpty(s.getAddress());
        }
        String secret = s.getSecret();
        if (TextUtils.isEmpty(secret) || secret.length() < 32) return false;
        if (secret.replace("0", "").isEmpty()) return false;
        return s.getPort() > 0 && s.getPort() < 65536 && !TextUtils.isEmpty(s.getAddress());
    }

    /* ---------- real checks, shared with the watcher ---------- */

    // a real check on the calling thread, result goes into KotStats
    private static long probeNow(ProxySettings s) {
        String k = key(s);
        if (!inFlight.add(k)) return -1;
        try {
            long ms = probeAny(s);
            if (ms > 0) KotStats.ok(k, ms);
            else KotStats.fail(k);
            return ms;
        } finally {
            inFlight.remove(k);
        }
    }

    // same in the background. cb gets ms or -1, on any thread
    static void checkRaw(ProxySettings s, Utilities.Callback<Long> cb) {
        if (inFlight.contains(key(s))) {
            cb.run(-1L);
            return;
        }
        quick.execute(() -> cb.run(probeNow(s)));
    }

    private static long probeAny(ProxySettings s) {
        if (s.getType() == ProxySettings.Type.SOCKS5) {
            return KotProbe.probeSocks(s.getAddress(), s.getPort(), s.getUser(), s.getPassword(), PROBE_TIMEOUT);
        }
        return KotProbe.probe(s.getAddress(), s.getPort(), s.getSecret(), PROBE_TIMEOUT);
    }

    // telegram's own checkProxy lands here for mtproto proxies (proxy list, links, rotation).
    // the native one is stuck until the app has a session, which is exactly when we need it
    public static void checkForTelegram(ProxySettings s, org.telegram.tgnet.RequestTimeDelegate delegate) {
        quick.execute(() -> {
            long ms = probeAny(s);
            String k = key(s);
            if (ms > 0) KotStats.ok(k, ms);
            else KotStats.fail(k);
            delegate.run(ms > 0 ? ms : -1);
        });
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

    private static List<ProxySettings> pool() {
        String cached = prefs().getString("proxy_list", null);
        if (cached != null) {
            List<ProxySettings> list = parse(cached);
            if (!list.isEmpty()) return list;
        }
        return new ArrayList<>();
    }

    // what goes into telegram's list: the best of the pool right now
    private static List<ProxySettings> visible() {
        List<ProxySettings> list = new ArrayList<>();
        // the ones that just failed stay out of sight until their quarantine is over
        for (ProxySettings s : pool()) if (!KotStats.quarantined(key(s))) list.add(s);
        Map<String, Float> score = new HashMap<>();
        for (ProxySettings s : list) score.put(key(s), KotStats.score(key(s), s));
        Collections.sort(list, (a, b) -> Float.compare(score.get(key(a)), score.get(key(b))));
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
                // mtproto and socks5. web proxies (tg://webproxy) go through a web page in a
                // webview, there are no public lists of them anyway
                if (s != null && s.isValid() && (s.getType() == ProxySettings.Type.MTPROTO || s.getType() == ProxySettings.Type.SOCKS5)) out.add(s);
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
        if (pausedForVpn()) return;
        // turn on by ourselves only once, after that it's the user's call
        if (!force && p.getBoolean("proxy_auto_done", false)) return;
        p.edit().putBoolean("proxy_auto_done", true).apply();
        enable(first);
    }

    /* ---------- pause while a vpn is on ---------- */

    private static boolean vpnActive;

    public static boolean pausedForVpn() {
        return vpnActive && prefs().getBoolean("vpn_paused", false);
    }

    static void setVpnActive(boolean vpn) {
        vpnActive = vpn;
        SharedPreferences p = prefs();
        if (vpn) {
            // only our own proxy steps aside, one the user added by hand stays as it is
            if (!isEnabled() || !SharedConfig.isProxyEnabled() || !isOurs(SharedConfig.currentProxy)) return;
            p.edit().putBoolean("vpn_paused", true).apply();
            MessagesController.getGlobalMainSettings().edit().putBoolean("proxy_enabled", false).commit();
            ConnectionsManager.setProxySettings(false, SharedConfig.currentProxy.settings);
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        } else if (p.getBoolean("vpn_paused", false)) {
            p.edit().putBoolean("vpn_paused", false).apply();
            if (!isEnabled() || SharedConfig.isProxyEnabled()) return;
            // back to the proxy we had, the watcher moves on if it died meanwhile
            SharedConfig.ProxyInfo back = SharedConfig.currentProxy != null && isOurs(SharedConfig.currentProxy)
                    ? SharedConfig.currentProxy : (ours().isEmpty() ? null : ours().get(0));
            if (back != null) enable(back);
        }
    }

    static void enable(SharedConfig.ProxyInfo info) {
        SharedPreferences.Editor e = MessagesController.getGlobalMainSettings().edit();
        info.settings.toSharedPreferences(e);
        e.putBoolean("proxy_enabled", true);
        e.commit();
        SharedConfig.currentProxy = info;
        ConnectionsManager.setProxySettings(true, info.settings);
        KotWatch.markSwitched();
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
