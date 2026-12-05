package com.kotgram;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;

// when the app falls over we write the stack trace to a file. on the next start the user
// is asked whether to send it to our group. nothing is sent without that tap
public final class KotCrash {

    private static final int MAX_TEXT = 3500;

    private KotCrash() {
    }

    public static void init() {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                save(thread, e);
            } catch (Throwable ignore) {
            }
            if (previous != null) previous.uncaughtException(thread, e);
        });
        // give the ui time to settle, the dialog needs a screen to sit on
        AndroidUtilities.runOnUIThread(KotCrash::offer, 6000);
    }

    private static File file() {
        return new File(ApplicationLoader.applicationContext.getFilesDir(), "kotgram_crash.txt");
    }

    private static void save(Thread thread, Throwable e) throws Exception {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("#crash " + KotConfig.APP_NAME + " " + KotConfig.VERSION
                + ", Android " + Build.VERSION.RELEASE + " (" + Build.VERSION.SDK_INT + "), " + Build.MANUFACTURER + " " + Build.MODEL);
        pw.println("thread: " + thread.getName());
        e.printStackTrace(pw);
        pw.flush();
        try (FileOutputStream out = new FileOutputStream(file())) {
            out.write(sw.toString().getBytes("UTF-8"));
        }
    }

    private static String read() {
        File f = file();
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 64 * 1024)];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, "UTF-8") : null;
        } catch (Throwable e) {
            return null;
        } finally {
            f.delete(); // asked once, whatever the answer
        }
    }

    private static void offer() {
        if (!file().exists()) return;
        BaseFragment fragment = LaunchActivity.getLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) {
            AndroidUtilities.runOnUIThread(KotCrash::offer, 5000);
            return;
        }
        String log = read();
        if (log == null) return;
        String text = log.length() > MAX_TEXT ? log.substring(0, MAX_TEXT) + "\n…" : log;

        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity());
        b.setTitle(KotConfig.APP_NAME + " вылетел");
        b.setMessage("В прошлый раз приложение закрылось с ошибкой. Отправить отчёт в группу KotGram? Там только техническая информация: версия, модель телефона и место ошибки в коде, без переписки.");
        b.setPositiveButton("Отправить", (d, w) -> send(fragment, text));
        b.setNegativeButton("Не надо", null);
        fragment.showDialog(b.create());
    }

    private static void send(BaseFragment fragment, String text) {
        int account = UserConfig.selectedAccount;
        KotUpdate.withGroup(account, chat -> {
            if (chat == null) {
                AndroidUtilities.runOnUIThread(() -> fallback(fragment, text));
                return;
            }
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = MessagesController.getInputPeer(chat);
            req.message = text;
            req.random_id = Utilities.random.nextLong();
            req.no_webpage = true;
            TLRPC.TL_inputReplyToMessage reply = new TLRPC.TL_inputReplyToMessage();
            reply.reply_to_msg_id = KotConfig.GROUP_TOPIC_ID;
            reply.top_msg_id = KotConfig.GROUP_TOPIC_ID;
            reply.flags |= 1;
            req.reply_to = reply;
            req.flags |= 1;
            ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> {
                if (res instanceof TLRPC.Updates) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) res, false);
                    AndroidUtilities.runOnUIThread(() -> BulletinFactory.of(fragment)
                            .createSimpleBulletin(org.telegram.messenger.R.raw.contact_check, "Отчёт отправлен, спасибо").show());
                } else {
                    // not a member of the group, or it refused: let the user post it by hand
                    AndroidUtilities.runOnUIThread(() -> fallback(fragment, text));
                }
            });
        });
    }

    private static void fallback(BaseFragment fragment, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) ApplicationLoader.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("KotGram crash", text));
            BulletinFactory.of(fragment).createSimpleBulletin(org.telegram.messenger.R.raw.copy, "Отчёт скопирован, вставь его в группу").show();
            if (fragment.getParentActivity() != null) Browser.openUrl(fragment.getParentActivity(), KotConfig.GROUP_LINK);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
