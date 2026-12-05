package com.kotgram;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// Kot-proxy, the switching part. Replaces telegram's rotation for our proxies.
//
// telegram waits 10 seconds of "connecting", then picks by pings that can be minutes old
// and never notices a proxy that is alive but slow. here:
//  - a stall of a few seconds is enough to switch, and we jump to a standby that answered
//    a moment ago; if none is fresh, the top few race and the first answer wins
//  - while the app is open the current proxy is pinged every 30s, slow twice in a row = switch
//  - 3 standbys are kept warm, so a switch never lands on a dead one
//  - a much faster proxy (twice as fast, 300ms+ better, twice in a row) takes over, but not
//    more often than every 3 minutes, so we don't flap between two similar ones
//  - new network (wifi <-> mobile) = old pings are worthless, everything is re-checked at once
//  - pool running dry = rescan the sources
// nothing runs in background, only while the app is on screen.
public final class KotWatch implements NotificationCenter.NotificationCenterDelegate {

    private static final long TICK_MS = 15_000;
    private static final long CURRENT_EVERY_MS = 30_000;
    private static final long STANDBY_FRESH_MS = 90_000;
    private static final long FAILOVER_MS = 3_500;
    // a fresh proxy needs a moment for its first handshake, don't judge it right away
    private static final long GRACE_MS = 8_000;
    private static final long LAG_MS = 2_500;
    private static final long SWITCH_COOLDOWN_MS = 3 * 60_000;
    private static final int STANDBYS = 3;
    private static final int RACE_SIZE = 6;
    private static final int MIN_HEALTHY = 6;

    private static final KotWatch INSTANCE = new KotWatch();

    private boolean started;
    private boolean foreground = true;
    private long lastSwitchAt;
    private long lastCurrentCheckAt;
    private int strikes;
    private int betterStreak;
    private int tickNo;
    private boolean failoverPending;
    private boolean racing;
    private String networkKey;
    private final List<Long> recentFailovers = new ArrayList<>();

    private final Runnable tick = this::tick;
    private final Runnable failover = () -> {
        failoverPending = false;
        failover("stall");
    };

    private KotWatch() {
    }

    public static void start() {
        INSTANCE.startInternal();
    }

    // telegram's own rotation steps aside while we're driving
    public static boolean handlesRotation() {
        return KotProxy.isEnabled() && SharedConfig.isProxyEnabled() && KotProxy.isOurs(SharedConfig.currentProxy);
    }

    public static void onForeground(boolean fg) {
        INSTANCE.foreground = fg;
        if (!INSTANCE.started) return;
        AndroidUtilities.cancelRunOnUIThread(INSTANCE.tick);
        if (fg) {
            // coming back after a while: the network may be different, check before the user notices
            INSTANCE.quickHealth();
            AndroidUtilities.runOnUIThread(INSTANCE.tick, TICK_MS);
        }
    }

    private void startInternal() {
        if (started) return;
        started = true;
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            NotificationCenter.getInstance(i).addObserver(this, NotificationCenter.didUpdateConnectionState);
        }
        listenNetwork();
        AndroidUtilities.runOnUIThread(tick, TICK_MS);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.didUpdateConnectionState || account != UserConfig.selectedAccount) return;
        if (!handlesRotation()) {
            cancelFailover();
            return;
        }
        int state = ConnectionsManager.getInstance(account).getConnectionState();
        if (state == ConnectionsManager.ConnectionStateConnectingToProxy || state == ConnectionsManager.ConnectionStateConnecting) {
            if (!failoverPending) {
                failoverPending = true;
                long sinceSwitch = SystemClock.elapsedRealtime() - lastSwitchAt;
                AndroidUtilities.runOnUIThread(failover, Math.max(FAILOVER_MS, GRACE_MS - sinceSwitch));
            }
        } else {
            // connected, updating, or no network at all (then switching won't help anyway)
            cancelFailover();
            if (state == ConnectionsManager.ConnectionStateConnected) strikes = 0;
        }
    }

    private void cancelFailover() {
        if (failoverPending) {
            AndroidUtilities.cancelRunOnUIThread(failover);
            failoverPending = false;
        }
    }

    /* ---------- the loop ---------- */

    private void tick() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        if (!foreground || !KotProxy.isEnabled()) return;
        try {
            tickNo++;
            if (handlesRotation()) {
                watchCurrent();
                warmStandbys();
                if (tickNo % 4 == 0) explore();
            }
            checkPoolHealth();
        } finally {
            AndroidUtilities.runOnUIThread(tick, TICK_MS);
        }
    }

    private void watchCurrent() {
        SharedConfig.ProxyInfo cur = SharedConfig.currentProxy;
        if (cur == null || KotProxy.isInFlight(cur)) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastCurrentCheckAt < CURRENT_EVERY_MS || now - lastSwitchAt < GRACE_MS) return;
        lastCurrentCheckAt = now;
        KotProxy.check(cur, ms -> {
            if (cur != SharedConfig.currentProxy) return; // switched meanwhile
            if (ms <= 0 || ms > LAG_MS) {
                strikes++;
                betterStreak = 0;
                if (strikes >= 2) failover(ms <= 0 ? "dead" : "slow");
            } else {
                strikes = 0;
                maybeUpgrade(ms);
            }
        });
    }

    // keep the best few checked recently, so a failover lands on something known to work
    private void warmStandbys() {
        int warm = 0;
        for (SharedConfig.ProxyInfo info : ranked(SharedConfig.currentProxy)) {
            if (warm >= STANDBYS) break;
            if (KotStats.fresh(KotProxy.key(info.settings), STANDBY_FRESH_MS)) {
                warm++;
                continue;
            }
            if (KotStats.quarantined(KotProxy.key(info.settings)) || KotProxy.isInFlight(info)) continue;
            KotProxy.check(info, null);
            return; // one per tick, it's enough and keeps the phone calm
        }
    }

    // once a minute look at a couple of the ones we haven't heard from in a while
    private void explore() {
        List<SharedConfig.ProxyInfo> list = KotProxy.ours();
        Collections.sort(list, (a, b) -> Long.compare(KotStats.get(KotProxy.key(a.settings)).checkedAt, KotStats.get(KotProxy.key(b.settings)).checkedAt));
        int n = 0;
        for (SharedConfig.ProxyInfo info : list) {
            if (n >= 2) break;
            if (info == SharedConfig.currentProxy || KotProxy.isInFlight(info) || KotStats.quarantined(KotProxy.key(info.settings))) continue;
            KotProxy.check(info, null);
            n++;
        }
    }

    private void checkPoolHealth() {
        int healthy = 0;
        for (SharedConfig.ProxyInfo info : KotProxy.ours()) {
            if (!KotStats.quarantined(KotProxy.key(info.settings))) healthy++;
        }
        if (healthy < MIN_HEALTHY && !KotProxy.isChecking()) KotProxy.recheckIfDry();
    }

    /* ---------- switching ---------- */

    private void maybeUpgrade(long curMs) {
        SharedConfig.ProxyInfo best = bestFresh(SharedConfig.currentProxy, STANDBY_FRESH_MS);
        if (best == null) {
            betterStreak = 0;
            return;
        }
        float bestPing = KotStats.get(KotProxy.key(best.settings)).ping;
        // our own proxy is worth a few ms, it shows our group in the chat list
        if (KotProxy.isOwn(SharedConfig.currentProxy)) curMs = Math.max(0, curMs - 150);
        if (bestPing < curMs * 0.5f && curMs - bestPing > 300) betterStreak++;
        else betterStreak = 0;
        if (betterStreak >= 2 && SystemClock.elapsedRealtime() - lastSwitchAt > SWITCH_COOLDOWN_MS) {
            switchTo(best);
        }
    }

    private void failover(String why) {
        if (!handlesRotation() || !ApplicationLoader.isNetworkOnline()) return;
        SharedConfig.ProxyInfo cur = SharedConfig.currentProxy;
        if (cur != null) KotStats.fail(KotProxy.key(cur.settings));
        noteFailover();

        SharedConfig.ProxyInfo next = bestFresh(cur, 2 * 60_000L);
        if (next != null) {
            switchTo(next);
            return;
        }
        race(cur);
    }

    // nobody is known-good right now: ask the top few at once, take whoever answers first
    private void race(SharedConfig.ProxyInfo exclude) {
        if (racing) return;
        List<SharedConfig.ProxyInfo> cands = ranked(exclude);
        if (cands.isEmpty()) {
            KotProxy.recheckIfDry();
            return;
        }
        if (cands.size() > RACE_SIZE) cands = cands.subList(0, RACE_SIZE);
        racing = true;
        final boolean[] won = new boolean[1];
        final int[] left = {cands.size()};
        for (SharedConfig.ProxyInfo info : cands) {
            KotProxy.check(info, ms -> {
                left[0]--;
                if (!won[0] && ms > 0) {
                    won[0] = true;
                    racing = false;
                    if (handlesRotation()) switchTo(info);
                }
                if (left[0] == 0 && !won[0]) {
                    // everyone lost: the pool is stale for this network
                    racing = false;
                    KotProxy.recheckIfDry();
                }
            });
        }
    }

    private void switchTo(SharedConfig.ProxyInfo info) {
        if (info == null || info == SharedConfig.currentProxy) return;
        lastSwitchAt = SystemClock.elapsedRealtime();
        lastCurrentCheckAt = lastSwitchAt;
        strikes = 0;
        betterStreak = 0;
        cancelFailover();
        KotProxy.enable(info);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxyChangedByRotation);
    }

    private void noteFailover() {
        long now = SystemClock.elapsedRealtime();
        recentFailovers.add(now);
        while (!recentFailovers.isEmpty() && now - recentFailovers.get(0) > 2 * 60_000L) recentFailovers.remove(0);
        // falling over again and again = the whole pool went bad here, get a new one
        if (recentFailovers.size() >= 4) KotProxy.recheckIfDry();
    }

    // our proxies by score, best first, without the given one and without quarantined ones
    private static List<SharedConfig.ProxyInfo> ranked(SharedConfig.ProxyInfo exclude) {
        List<SharedConfig.ProxyInfo> list = new ArrayList<>();
        for (SharedConfig.ProxyInfo info : KotProxy.ours()) {
            if (info == exclude || KotStats.quarantined(KotProxy.key(info.settings))) continue;
            list.add(info);
        }
        Collections.sort(list, (a, b) -> Float.compare(
                KotStats.score(KotProxy.key(a.settings), a.settings),
                KotStats.score(KotProxy.key(b.settings), b.settings)));
        return list;
    }

    private static SharedConfig.ProxyInfo bestFresh(SharedConfig.ProxyInfo exclude, long maxAgeMs) {
        for (SharedConfig.ProxyInfo info : ranked(exclude)) {
            if (KotStats.fresh(KotProxy.key(info.settings), maxAgeMs)) return info;
        }
        return null;
    }

    /* ---------- network changes ---------- */

    private void quickHealth() {
        if (!handlesRotation()) return;
        SharedConfig.ProxyInfo cur = SharedConfig.currentProxy;
        lastCurrentCheckAt = SystemClock.elapsedRealtime();
        if (cur != null && !KotProxy.isInFlight(cur)) {
            KotProxy.check(cur, ms -> {
                if (cur == SharedConfig.currentProxy && ms <= 0) failover("dead after resume");
            });
        }
        int n = 0;
        for (SharedConfig.ProxyInfo info : ranked(cur)) {
            if (n++ >= STANDBYS + 1) break;
            if (!KotProxy.isInFlight(info)) KotProxy.check(info, null);
        }
    }

    private void listenNetwork() {
        if (Build.VERSION.SDK_INT < 24) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    String key = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                            : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cell"
                            : caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "vpn" : "other";
                    AndroidUtilities.runOnUIThread(() -> onNetwork(key));
                }
            });
        } catch (Throwable ignore) {
            // some firmwares throw here, the loop still works without it
        }
    }

    private void onNetwork(String key) {
        if (key.equals(networkKey)) return;
        boolean first = networkKey == null;
        networkKey = key;
        if (first) return;
        KotStats.forgetFreshness();
        strikes = 0;
        betterStreak = 0;
        if (foreground) quickHealth();
    }
}
