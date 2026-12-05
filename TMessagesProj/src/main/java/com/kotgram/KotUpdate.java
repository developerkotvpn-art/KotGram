package com.kotgram;

import android.content.pm.PackageInfo;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

// updates come from our group, not from telegram: telegram's own check would happily offer
// the official apk. a release is a post in the kotgram topic like
//
//   #update 1.1
//   what changed, any text
//   + the apk attached as a file
//
// only posts by the group owner count. android itself also refuses an apk signed with
// a different key, so a fake one can't replace the app even if it slips through
public final class KotUpdate {

    private static final long EVERY_MS = 6 * 60 * 60 * 1000L;
    private static final Pattern TAG = Pattern.compile("#update\\s+v?(\\d+(?:\\.\\d+){0,3})", Pattern.CASE_INSENSITIVE);

    private static boolean busy;

    private KotUpdate() {
    }

    /* ---------- versions ---------- */

    // a > b, "1.10" is newer than "1.9", missing parts count as 0
    public static boolean newer(String a, String b) {
        if (a == null) return false;
        if (b == null) return true;
        String[] pa = a.split("\\."), pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int x = i < pa.length ? parse(pa[i]) : 0;
            int y = i < pb.length ? parse(pb[i]) : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int parse(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    // the saved update is already installed (or older). telegram compares with its own version
    // name here, which tells nothing about ours
    public static boolean isStale(TLRPC.TL_help_appUpdate update) {
        return update == null || !newer(update.version, KotConfig.VERSION);
    }

    /* ---------- check ---------- */

    public static void check(LaunchActivity activity, int account, boolean force, Browser.Progress progress) {
        long last = KotProxy.prefs().getLong("update_check", 0);
        if (!force && Math.abs(System.currentTimeMillis() - last) < EVERY_MS) return;
        if (busy) {
            if (progress != null) progress.end();
            return;
        }
        busy = true;
        if (progress != null) progress.init();

        withGroup(account, chat -> {
            if (chat == null) {
                finish(activity, account, null, progress, true);
                return;
            }
            ConnectionsManager.getInstance(account).sendRequest(search(account, chat), (res, err) -> {
                if (!(res instanceof TLRPC.messages_Messages)) {
                    finish(activity, account, null, progress, true);
                    return;
                }
                TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) res;
                MessagesController.getInstance(account).putUsers(msgs.users, false);
                MessagesController.getInstance(account).putChats(msgs.chats, false);

                // the newest fitting post with a version above ours
                TLRPC.Message best = null;
                String bestVersion = KotConfig.VERSION;
                for (TLRPC.Message m : msgs.messages) {
                    String v = versionOf(m);
                    if (v != null && apkOf(m) != null && authorOf(m) != 0 && newer(v, bestVersion)) {
                        best = m;
                        bestVersion = v;
                    }
                }
                if (best == null) {
                    finish(activity, account, null, progress, false);
                    return;
                }
                final TLRPC.Message post = best;
                final String version = bestVersion;
                ownerCheck(account, chat, authorOf(post), isOwner -> {
                    if (!isOwner) {
                        finish(activity, account, null, progress, false);
                        return;
                    }
                    finish(activity, account, toUpdate(post, version), progress, false);
                });
            });
        });
    }

    private static void finish(LaunchActivity activity, int account, TLRPC.TL_help_appUpdate update, Browser.Progress progress, boolean failed) {
        AndroidUtilities.runOnUIThread(() -> {
            busy = false;
            if (!failed) {
                KotProxy.prefs().edit().putLong("update_check", System.currentTimeMillis()).apply();
            }
            if (progress != null) progress.end();

            if (update == null) {
                if (progress != null) {
                    toast(activity, failed ? "Не удалось проверить обновления" : "У вас последняя версия " + KotConfig.APP_NAME);
                }
                return;
            }
            TLRPC.TL_help_appUpdate pending = SharedConfig.pendingAppUpdate;
            boolean same = pending != null && update.version.equals(pending.version)
                    && pending.document != null && pending.document.id == update.document.id;
            SharedConfig.pendingAppUpdate = update; // fresh file reference even if it's the same release
            SharedConfig.pendingAppUpdateBuildVersion = currentBuild();
            SharedConfig.saveConfig();
            if (same && progress == null) return; // already offered, the button in the side menu stays

            if (activity != null && !activity.isFinishing()) {
                ApplicationLoader.applicationLoaderInstance.showUpdateAppPopup(activity, update, account);
            }
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        });
    }

    private static void toast(LaunchActivity activity, String text) {
        if (activity == null) return;
        BaseFragment fragment = LaunchActivity.getLastFragment();
        if (fragment != null) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.chats_infotip, text).show();
        }
    }

    /* ---------- the group ---------- */

    private interface ChatCallback {
        void run(TLRPC.Chat chat);
    }

    private static void withGroup(int account, ChatCallback done) {
        MessagesController mc = MessagesController.getInstance(account);
        TLObject known = mc.getUserOrChat(KotConfig.GROUP_USERNAME);
        if (known instanceof TLRPC.Chat) {
            done.run((TLRPC.Chat) known);
            return;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = KotConfig.GROUP_USERNAME;
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> {
            if (!(res instanceof TLRPC.TL_contacts_resolvedPeer)) {
                done.run(null);
                return;
            }
            TLRPC.TL_contacts_resolvedPeer peer = (TLRPC.TL_contacts_resolvedPeer) res;
            mc.putUsers(peer.users, false);
            mc.putChats(peer.chats, false);
            MessagesStorage.getInstance(account).putUsersAndChats(peer.users, peer.chats, false, true);
            done.run(peer.chats.isEmpty() ? null : peer.chats.get(0));
        });
    }

    private static TLRPC.TL_messages_search search(int account, TLRPC.Chat chat) {
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = MessagesController.getInputPeer(chat);
        req.q = "#update";
        req.filter = new TLRPC.TL_inputMessagesFilterDocument();
        req.top_msg_id = KotConfig.GROUP_TOPIC_ID;
        req.flags |= 2; // top_msg_id is not set by serialize itself
        req.limit = 10;
        return req;
    }

    // telegram asks for a fresh file reference when the download of an old one fails.
    // for our update that means searching the group again, not asking telegram's update server
    public static TLObject refreshRequest(int account) {
        TLObject known = MessagesController.getInstance(account).getUserOrChat(KotConfig.GROUP_USERNAME);
        return known instanceof TLRPC.Chat ? search(account, (TLRPC.Chat) known) : null;
    }

    private interface BoolCallback {
        void run(boolean value);
    }

    private static void ownerCheck(int account, TLRPC.Chat chat, long userId, BoolCallback done) {
        TLRPC.TL_channels_getParticipant req = new TLRPC.TL_channels_getParticipant();
        req.channel = MessagesController.getInputChannel(chat);
        req.participant = MessagesController.getInstance(account).getInputPeer(userId);
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> done.run(
                res instanceof TLRPC.TL_channels_channelParticipant
                        && ((TLRPC.TL_channels_channelParticipant) res).participant instanceof TLRPC.TL_channelParticipantCreator));
    }

    /* ---------- the post ---------- */

    private static String versionOf(TLRPC.Message m) {
        if (m == null || TextUtils.isEmpty(m.message)) return null;
        Matcher matcher = TAG.matcher(m.message);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static TLRPC.Document apkOf(TLRPC.Message m) {
        if (!(m.media instanceof TLRPC.TL_messageMediaDocument)) return null;
        TLRPC.Document doc = m.media.document;
        if (doc == null) return null;
        String name = FileLoader.getDocumentFileName(doc);
        boolean apk = "application/vnd.android.package-archive".equals(doc.mime_type)
                || (name != null && name.toLowerCase().endsWith(".apk"));
        return apk ? doc : null;
    }

    // posted by a real person, not "anonymous admin" or the channel itself
    private static long authorOf(TLRPC.Message m) {
        return m.from_id instanceof TLRPC.TL_peerUser ? m.from_id.user_id : 0;
    }

    private static TLRPC.TL_help_appUpdate toUpdate(TLRPC.Message post, String version) {
        TLRPC.TL_help_appUpdate u = new TLRPC.TL_help_appUpdate();
        u.id = post.id;
        u.version = version;
        // the changelog is the post without the tag line. entities are dropped, their offsets
        // would point to the wrong place after the cut
        String text = TAG.matcher(post.message).replaceFirst("").trim();
        u.text = text;
        u.document = apkOf(post);
        u.flags |= 2; // has document
        return u;
    }

    private static int currentBuild() {
        try {
            PackageInfo info = ApplicationLoader.applicationContext.getPackageManager()
                    .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
            return info.versionCode;
        } catch (Exception e) {
            return SharedConfig.buildVersion();
        }
    }
}
