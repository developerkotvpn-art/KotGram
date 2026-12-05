package com.kotgram;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;
import androidx.collection.LongSparseArray;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// deleted and edited messages, kept on the phone only. nothing of this goes anywhere.
//
// deleted: telegram would wipe the message from the local cache when the other side deletes it.
// we just don't let it and remember the id, so the bubble stays and gets a "удалено" mark.
// edited: right before the new text is written over the old one we copy the old one here.
public final class KotHistory {

    private static final int MAX_DELETED = 100_000;
    private static final int MAX_EDITS = 50_000;

    private static final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kot-history");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    // "account:channel:mid", channel is 0 for private chats and basic groups,
    // their message ids are unique per account anyway
    private static final Set<String> deleted = Collections.synchronizedSet(new HashSet<>());
    // "account:dialog:mid" of messages that have at least one old version saved
    private static final Set<String> edited = Collections.synchronizedSet(new HashSet<>());

    private static volatile boolean loaded;
    private static Db db;

    private KotHistory() {
    }

    /* ---------- settings ---------- */

    public static boolean keepDeleted() {
        return KotProxy.prefs().getBoolean("keep_deleted", true);
    }

    public static boolean keepEdits() {
        return KotProxy.prefs().getBoolean("keep_edits", true);
    }

    public static void setKeepDeleted(boolean on) {
        KotProxy.prefs().edit().putBoolean("keep_deleted", on).apply();
    }

    public static void setKeepEdits(boolean on) {
        KotProxy.prefs().edit().putBoolean("keep_edits", on).apply();
    }

    public static void init() {
        io.execute(KotHistory::load);
    }

    /* ---------- deleted ---------- */

    // called from MessagesController instead of wiping the messages. keys are the same as there:
    // 0 for private chats / basic groups, -channelId for channels
    public static void onRemoteDelete(int account, LongSparseArray<ArrayList<Integer>> byDialog) {
        long now = System.currentTimeMillis() / 1000;
        ArrayList<ContentValues> rows = new ArrayList<>();
        for (int i = 0; i < byDialog.size(); i++) {
            long channel = byDialog.keyAt(i) == 0 ? 0 : -byDialog.keyAt(i);
            ArrayList<Integer> ids = byDialog.valueAt(i);
            if (ids == null) continue;
            for (Integer mid : ids) {
                if (mid == null) continue;
                deleted.add(key(account, channel, mid));
                ContentValues v = new ContentValues();
                v.put("account", account);
                v.put("channel", channel);
                v.put("mid", mid);
                v.put("date", now);
                rows.add(v);
            }
        }
        if (rows.isEmpty()) return;
        io.execute(() -> {
            try {
                SQLiteDatabase w = db().getWritableDatabase();
                w.beginTransaction();
                try {
                    for (ContentValues v : rows) {
                        w.insertWithOnConflict("deleted", null, v, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    w.setTransactionSuccessful();
                } finally {
                    w.endTransaction();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
        // open chats redraw their rows on this and the cells pick up the mark
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account)
                .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_AVATAR));
    }

    public static boolean isDeleted(int account, MessageObject m) {
        if (m == null || m.messageOwner == null || deleted.isEmpty() || m.getId() <= 0) return false;
        TLRPC.Peer peer = m.messageOwner.peer_id;
        long channel = peer != null ? peer.channel_id : 0;
        return deleted.contains(key(account, channel, m.getId()));
    }

    /* ---------- edits ---------- */

    // called right before telegram writes the edited messages into its cache. the read goes
    // into the same storage queue, so it still sees the old version
    public static void beforeEdit(int account, LongSparseArray<ArrayList<MessageObject>> byDialog) {
        if (!keepEdits()) return;
        MessagesStorage storage = MessagesStorage.getInstance(account);
        for (int i = 0; i < byDialog.size(); i++) {
            long dialogId = byDialog.keyAt(i);
            ArrayList<MessageObject> list = byDialog.valueAt(i);
            if (list == null) continue;
            ArrayList<TLRPC.Message> fresh = new ArrayList<>();
            for (MessageObject o : list) {
                if (o != null && o.messageOwner != null) fresh.add(o.messageOwner);
            }
            storage.getStorageQueue().postRunnable(() -> {
                for (TLRPC.Message now : fresh) {
                    TLRPC.Message old;
                    try {
                        old = storage.kotGetMessage(dialogId, now.id);
                    } catch (Throwable e) {
                        continue;
                    }
                    if (old == null || TextUtils.isEmpty(old.message)) continue;
                    if (TextUtils.equals(old.message, now.message)) continue; // buttons, reactions, views
                    saveEdit(account, dialogId, now.id, old.edit_date != 0 ? old.edit_date : old.date, old.message);
                }
            });
        }
    }

    private static void saveEdit(int account, long dialogId, int mid, int date, String text) {
        edited.add(key(account, dialogId, mid));
        io.execute(() -> {
            try {
                ContentValues v = new ContentValues();
                v.put("account", account);
                v.put("dialog", dialogId);
                v.put("mid", mid);
                v.put("date", date);
                v.put("text", text);
                db().getWritableDatabase().insert("edits", null, v);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    public static boolean hasEdits(int account, MessageObject m) {
        return m != null && edited.contains(key(account, m.getDialogId(), m.getId()));
    }

    public static final class Version {
        public final int date;
        public final String text;

        Version(int date, String text) {
            this.date = date;
            this.text = text;
        }
    }

    // oldest first. small query, fine to run when the menu item is tapped
    public static ArrayList<Version> getEdits(int account, long dialogId, int mid) {
        ArrayList<Version> out = new ArrayList<>();
        try (Cursor c = db().getReadableDatabase().rawQuery(
                "SELECT date, text FROM edits WHERE account = ? AND dialog = ? AND mid = ? ORDER BY id",
                new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(mid)})) {
            while (c.moveToNext()) out.add(new Version(c.getInt(0), c.getString(1)));
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return out;
    }

    /* ---------- storage ---------- */

    private static String key(int account, long where, int mid) {
        return account + ":" + where + ":" + mid;
    }

    private static void load() {
        if (loaded) return;
        try {
            SQLiteDatabase w = db().getWritableDatabase();
            // keep it from growing forever, the oldest go first
            w.execSQL("DELETE FROM deleted WHERE rowid NOT IN (SELECT rowid FROM deleted ORDER BY date DESC LIMIT " + MAX_DELETED + ")");
            w.execSQL("DELETE FROM edits WHERE id NOT IN (SELECT id FROM edits ORDER BY id DESC LIMIT " + MAX_EDITS + ")");
            try (Cursor c = w.rawQuery("SELECT account, channel, mid FROM deleted", null)) {
                while (c.moveToNext()) deleted.add(key(c.getInt(0), c.getLong(1), c.getInt(2)));
            }
            try (Cursor c = w.rawQuery("SELECT DISTINCT account, dialog, mid FROM edits", null)) {
                while (c.moveToNext()) edited.add(key(c.getInt(0), c.getLong(1), c.getInt(2)));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        loaded = true;
    }

    private static synchronized Db db() {
        if (db == null) db = new Db();
        return db;
    }

    private static final class Db extends SQLiteOpenHelper {
        Db() {
            super(ApplicationLoader.applicationContext, "kotgram_history.db", null, 1);
        }

        @Override
        public void onCreate(SQLiteDatabase d) {
            d.execSQL("CREATE TABLE deleted (account INTEGER, channel INTEGER, mid INTEGER, date INTEGER, PRIMARY KEY (account, channel, mid))");
            d.execSQL("CREATE TABLE edits (id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER, dialog INTEGER, mid INTEGER, date INTEGER, text TEXT)");
            d.execSQL("CREATE INDEX edits_msg ON edits (account, dialog, mid)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase d, int from, int to) {
        }
    }
}
