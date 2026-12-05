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
//  - connected but a standby answers clearly faster (a quarter lower and 150ms+ better, seen
//    twice; or way faster just once) = move to it. at most once a minute, so two similar
//    proxies don't keep swapping places and every swap costs a reconnect
//  - new network (wifi <-> mobile) = old pings are worthless, everything is re-checked at once
//  - pool running dry = rescan the sources
// nothing runs in background, only while the app is on screen.
public final class KotWatch implements NotificationCenter.NotificationCenterDelegate {

    private static final long TICK_MS = 15_000;
    private static final long CURRENT_EVERY_MS = 20_000;
    private static final long STANDBY_FRESH_MS = 90_000;
    // no connection this long = switch. a working proxy reconnects in a second or two
    private static final long FAILOVER_MS = 2_500;
    // a fresh proxy needs a moment for its first handshake, don't judge it right away
    private static final long GRACE_MS = 4_500;
    // while offline we look at the state every second, not only when it changes:
    // after a switch it can stay "connecting to proxy" without a single new event
    private static final long STALL_POLL_MS = 1_000;
    // our probe is connect + handshake + one request, roughly three round trips
    private static final long LAG_MS = 3_000;
    // with no proxy at all give the direct connection a little longer, it may just be slow
    private static final long DIRECT_GRACE_MS = 4_000;
    private static final long SWITCH_COOLDOWN_MS = 60_000;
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
    private long stuckSince;
    private boolean stallLoopOn;
    private boolean racing;
    private String networkKey;
    private final List<Long> recentFailovers = new ArrayList<>();

    private final Runnable tick = this::tick;
    private final Runnable stallLoop = this::stallLoop;

    private KotWatch() {
    }

    public static void start() {
        INSTANCE.startInternal();
    }

    // telegram's own rotation steps aside while we're driving
    public static boolean handlesRotation() {
        return KotProxy.isEnabled() && SharedConfig.isProxyEnabled() && KotProxy.isOurs(SharedConfig.currentProxy);
    }

    // we may pick a proxy: either one of ours is on, or none at all (fresh install, or telegram
    // can't get through directly). a proxy the user added by hand is left alone
    private static boolean canDrive() {
        return KotProxy.isEnabled() && !KotProxy.pausedForVpn()
                && (!SharedConfig.isProxyEnabled() || KotProxy.isOurs(SharedConfig.currentProxy));
    }

    private static boolean stuck() {
        int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        return state == ConnectionsManager.ConnectionStateConnectingToProxy || state == ConnectionsManager.ConnectionStateConnecting;
    }

    // any switch, ours or KotProxy.apply turning the first one on
    static void markSwitched() {
        INSTANCE.lastSwitchAt = SystemClock.elapsedRealtime();
        INSTANCE.lastCurrentCheckAt = INSTANCE.lastSwitchAt;
        INSTANCE.strikes = 0;
        INSTANCE.betterStreak = 0;
    }

    // the scan found working proxies. if we're still offline, don't wait for the stall timer
    static void onPoolUpdated() {
        if (!INSTANCE.started || !canDrive()) return;
        if (!stuck()) {
            // online already: the scan may have found something faster than what we sit on
            SharedConfig.ProxyInfo cur = SharedConfig.currentProxy;
            if (handlesRotation() && cur != null && KotStats.fresh(KotProxy.key(cur.settings), STANDBY_FRESH_MS)) {
                INSTANCE.maybeUpgrade((long) KotStats.get(KotProxy.key(cur.settings)).ping);
            }
            return;
        }
        long since = SystemClock.elapsedRealtime() - INSTANCE.lastSwitchAt;
        if (SharedConfig.isProxyEnabled() && since < GRACE_MS) return;
        INSTANCE.failover("pool updated");
    }

    public static void onForeground(boolean fg) {
        INSTANCE.foreground = fg;
        if (!INSTANCE.started) return;
        AndroidUtilities.cancelRunOnUIThread(INSTANCE.tick);
        if (fg) {
            // coming back after a while: the network may be different, check before the user notices
            INSTANCE.quickHealth();
            AndroidUtilities.runOnUIThread(INSTANCE.tick, TICK_MS);
            if (canDrive() && stuck()) INSTANCE.startStallLoop();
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
        if (!canDrive()) {
            cancelFailover();
            return;
        }
        if (stuck()) {
            if (stuckSince == 0) stuckSince = SystemClock.elapsedRealtime();
            startStallLoop();
        } else {
            // connected, updating, or no network at all (then switching won't help anyway)
            cancelFailover();
            if (ConnectionsManager.getInstance(account).getConnectionState() == ConnectionsManager.ConnectionStateConnected) strikes = 0;
        }
    }

    private void startStallLoop() {
        if (stallLoopOn) return;
        stallLoopOn = true;
        AndroidUtilities.runOnUIThread(stallLoop, STALL_POLL_MS);
    }

    private void stallLoop() {
        stallLoopOn = false;
        if (!foreground || !canDrive() || !stuck()) {
            stuckSince = 0;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (stuckSince == 0) stuckSince = now;
        long deadline = SharedConfig.isProxyEnabled()
                ? Math.max(stuckSince + FAILOVER_MS, lastSwitchAt + GRACE_MS)
                : stuckSince + DIRECT_GRACE_MS;
        if (now >= deadline && !racing) {
            stuckSince = now; // the next one only after another full wait
            failover("stall");
        }
        startStallLoop();
    }

    private void cancelFailover() {
        stuckSince = 0;
        if (stallLoopOn) {
            AndroidUtilities.cancelRunOnUIThread(stallLoop);
            stallLoopOn = false;
        }
    }

    /* ---------- the loop ---------- */

    private void tick() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        if (!foreground || !KotProxy.isEnabled()) return;
        try {
            tickNo++;
            // safety net, in case the connection state event never came
            if (canDrive() && stuck()) startStallLoop();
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

    // both numbers come from the same probe, so they compare fairly
    private void maybeUpgrade(long curMs) {
        SharedConfig.ProxyInfo best = fastestFresh(SharedConfig.currentProxy, STANDBY_FRESH_MS);
        if (best == null) {
            betterStreak = 0;
            return;
        }
        float bestPing = KotStats.get(KotProxy.key(best.settings)).ping;
        float gain = curMs - bestPing;
        boolean better = gain >= 150 && bestPing <= curMs * 0.75f;
        boolean muchBetter = gain >= 400 && bestPing <= curMs * 0.6f;
        betterStreak = better ? betterStreak + 1 : 0;
        if ((betterStreak >= 2 || muchBetter) && SystemClock.elapsedRealtime() - lastSwitchAt > SWITCH_COOLDOWN_MS) {
            switchTo(best);
        }
    }

    // lowest smoothed ping among the ones checked recently, not the overall score:
    // here we only care about speed, they all just proved they work
    private static SharedConfig.ProxyInfo fastestFresh(SharedConfig.ProxyInfo exclude, long maxAgeMs) {
        SharedConfig.ProxyInfo best = null;
        float bestPing = Float.MAX_VALUE;
        for (SharedConfig.ProxyInfo info : ranked(exclude)) {
            String k = KotProxy.key(info.settings);
            if (!KotStats.fresh(k, maxAgeMs)) continue;
            float ping = KotStats.get(k).ping;
            if (ping < bestPing) {
                bestPing = ping;
                best = info;
            }
        }
        return best;
    }

    private void failover(String why) {
        if (!canDrive() || !ApplicationLoader.isNetworkOnline()) return;
        SharedConfig.ProxyInfo cur = SharedConfig.isProxyEnabled() ? SharedConfig.currentProxy : null;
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
                    if (canDrive() && (stuck() || handlesRotation())) switchTo(info);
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
        if (info == null || (info == SharedConfig.currentProxy && SharedConfig.isProxyEnabled())) return;
        KotProxy.enable(info); // marks the switch time too
        stuckSince = 0;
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
        // a vpn (KOT VPN or any other) already takes telegram out of the country,
        // a proxy on top of it only adds a second hop and lag
        KotProxy.setVpnActive(key.equals("vpn"));
        boolean first = networkKey == null;
        networkKey = key;
        if (first) return;
        KotStats.forgetFreshness();
        strikes = 0;
        betterStreak = 0;
        if (foreground) quickHealth();
    }
}
