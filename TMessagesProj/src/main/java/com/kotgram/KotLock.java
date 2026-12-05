package com.kotgram;

import android.app.Activity;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.InputType;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// password on separate chats. one code for all locked chats, fingerprint works too.
// an opened chat stays open until the app spends more than 30 seconds in background
public final class KotLock {

    private static final String LOCKED = "lock_dialogs";
    private static final String HASH = "lock_hash";
    private static final String SALT = "lock_salt";
    public static final String USE_BIO = "lock_bio";

    // unlocked during this visit, see onAppPaused / onAppResumed
    private static final Set<String> unlocked = new HashSet<>();
    // one code dialog at a time, the chat screen and the opener could both ask otherwise
    private static boolean asking;

    private KotLock() {
    }

    private static String key(int account, long dialogId) {
        return account + ":" + dialogId;
    }

    public static boolean isLocked(int account, long dialogId) {
        if (dialogId == 0) return false;
        return KotProxy.prefs().getStringSet(LOCKED, new HashSet<>()).contains(key(account, dialogId));
    }

    public static boolean needsUnlock(int account, long dialogId) {
        return isLocked(account, dialogId) && !unlocked.contains(key(account, dialogId));
    }

    public static int lockedCount() {
        return KotProxy.prefs().getStringSet(LOCKED, new HashSet<>()).size();
    }

    public static boolean allLocked(int account, List<Long> dialogs) {
        if (dialogs.isEmpty()) return false;
        for (long d : dialogs) if (!isLocked(account, d)) return false;
        return true;
    }

    public static void markUnlocked(int account, long dialogId) {
        unlocked.add(key(account, dialogId));
    }

    private static long pausedAt;

    // short trips (camera, gallery, fingerprint dialog) keep chats open, a real leave locks them
    public static void onAppPaused() {
        pausedAt = android.os.SystemClock.elapsedRealtime();
    }

    public static void onAppResumed() {
        if (pausedAt != 0 && android.os.SystemClock.elapsedRealtime() - pausedAt > 30_000) {
            unlocked.clear();
        }
        pausedAt = 0;
    }

    private static void setLocked(int account, List<Long> dialogs, boolean lock) {
        Set<String> set = new HashSet<>(KotProxy.prefs().getStringSet(LOCKED, new HashSet<>()));
        for (long d : dialogs) {
            if (lock) set.add(key(account, d));
            else set.remove(key(account, d));
        }
        KotProxy.prefs().edit().putStringSet(LOCKED, set).apply();
        // redraw the chat list so the preview text hides/shows right away
        org.telegram.messenger.NotificationCenter.getInstance(account).postNotificationName(org.telegram.messenger.NotificationCenter.dialogsNeedReload);
    }

    public static boolean hasCode() {
        return KotProxy.prefs().contains(HASH);
    }

    private static String hash(String code, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            md.update(code.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(md.digest(), Base64.NO_WRAP);
        } catch (Exception e) {
            return code; // never happens, sha-256 is always there
        }
    }

    private static boolean check(String code) {
        String salt = KotProxy.prefs().getString(SALT, "");
        return hash(code, salt).equals(KotProxy.prefs().getString(HASH, null));
    }

    private static void saveCode(String code) {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        String salt = Base64.encodeToString(b, Base64.NO_WRAP);
        KotProxy.prefs().edit().putString(SALT, salt).putString(HASH, hash(code, salt)).apply();
    }

    /* ---------- menu action from the chat list ---------- */

    public static void toggle(BaseFragment fragment, List<Long> dialogs) {
        int account = fragment.getCurrentAccount();
        ArrayList<Long> list = new ArrayList<>(dialogs);
        if (allLocked(account, list)) {
            ask(fragment, "Снять пароль", null, () -> {
                setLocked(account, list, false);
                for (long d : list) unlocked.remove(key(account, d));
                BulletinFactory.of(fragment).createSimpleBulletin(org.telegram.messenger.R.raw.unlock_icon, list.size() == 1 ? "Пароль с чата снят" : "Пароль снят с " + list.size() + " чатов").show();
            }, null);
        } else if (!hasCode()) {
            createCode(fragment, () -> lock(fragment, account, list));
        } else {
            lock(fragment, account, list);
        }
    }

    private static void lock(BaseFragment fragment, int account, List<Long> list) {
        setLocked(account, list, true);
        BulletinFactory.of(fragment).createSimpleBulletin(org.telegram.messenger.R.raw.passcode_lock_close, list.size() == 1 ? "Чат закрыт паролем" : list.size() + " чатов закрыто паролем").show();
    }

    // asks for a new code twice
    public static void createCode(BaseFragment fragment, Runnable done) {
        Activity a = fragment.getParentActivity();
        if (a == null) return;
        EditText first = codeField(a);
        AlertDialog.Builder b = new AlertDialog.Builder(a);
        b.setTitle("Пароль для чатов");
        b.setView(wrap(a, "Придумай код из 4–8 цифр. Он будет общим для всех закрытых чатов.", first));
        b.setPositiveButton("Дальше", (d, w) -> {
            String code = first.getText().toString();
            if (code.length() < 4) {
                BulletinFactory.of(fragment).createErrorBulletin("Нужно минимум 4 цифры").show();
                return;
            }
            EditText second = codeField(a);
            AlertDialog.Builder b2 = new AlertDialog.Builder(a);
            b2.setTitle("Повтори код");
            b2.setView(wrap(a, null, second));
            b2.setPositiveButton("Готово", (d2, w2) -> {
                if (!code.equals(second.getText().toString())) {
                    BulletinFactory.of(fragment).createErrorBulletin("Коды не совпали, попробуй ещё раз").show();
                    return;
                }
                saveCode(code);
                if (done != null) done.run();
            });
            b2.setNegativeButton("Отмена", null);
            showWithKeyboard(fragment, b2.create(), second);
        });
        b.setNegativeButton("Отмена", null);
        showWithKeyboard(fragment, b.create(), first);
    }

    /* ---------- gate in front of a locked chat ---------- */

    public static long dialogIdOf(ChatActivity chat) {
        Bundle args = chat.getArguments();
        if (args == null) return 0;
        long userId = args.getLong("user_id", 0);
        if (userId != 0) return userId;
        long chatId = args.getLong("chat_id", 0);
        if (chatId != 0) return -chatId;
        int encId = args.getInt("enc_id", 0);
        if (encId != 0) return org.telegram.messenger.DialogObject.makeEncryptedDialogId(encId);
        return 0;
    }

    // called from ActionBarLayout.presentFragment. true = we took over, open later after unlock
    public static boolean intercept(BaseFragment from, BaseFragment target, Runnable openAgain) {
        if (!(target instanceof ChatActivity) || from == null) return false;
        int account = target.getCurrentAccount();
        long dialogId = dialogIdOf((ChatActivity) target);
        if (!needsUnlock(account, dialogId)) return false;
        ask(from, "Чат закрыт паролем", dialogId, () -> {
            unlocked.add(key(account, dialogId));
            openAgain.run();
        }, null);
        return true;
    }

    // asks for the code (or a finger), runs ok on success, cancel on back/cancel
    public static void ask(BaseFragment fragment, String title, Long dialogId, Runnable ok, Runnable cancel) {
        Activity a = fragment.getParentActivity();
        if (a == null || asking) {
            if (a == null && cancel != null) cancel.run();
            return;
        }
        asking = true;
        EditText field = codeField(a);
        AlertDialog.Builder b = new AlertDialog.Builder(a);
        b.setTitle(title);
        b.setView(wrap(a, "Введи код KotGram", field));
        final AlertDialog[] dialog = new AlertDialog[1];
        final CancellationSignal bioCancel = new CancellationSignal();
        final boolean[] done = new boolean[1];
        b.setPositiveButton("Открыть", (d, w) -> {
            if (check(field.getText().toString())) {
                done[0] = true;
                bioCancel.cancel();
                ok.run();
            } else {
                BulletinFactory.of(fragment).createErrorBulletin("Неверный код").show();
                if (cancel != null) cancel.run();
            }
        });
        b.setNegativeButton("Отмена", (d, w) -> {
            bioCancel.cancel();
            if (cancel != null) cancel.run();
        });
        dialog[0] = b.create();
        dialog[0].setOnCancelListener(d -> {
            bioCancel.cancel();
            if (!done[0] && cancel != null) cancel.run();
        });
        showWithKeyboard(fragment, dialog[0], field, d -> asking = false);

        if (KotProxy.prefs().getBoolean(USE_BIO, true) && canUseBio(a)) {
            AndroidUtilities.runOnUIThread(() -> askBio(a, bioCancel, () -> {
                done[0] = true;
                if (dialog[0].isShowing()) dialog[0].dismiss();
                ok.run();
            }), 250);
        }
    }

    public static boolean canUseBio(Context c) {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            BiometricManager m = c.getSystemService(BiometricManager.class);
            return m != null && m.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void askBio(Activity a, CancellationSignal cancel, Runnable ok) {
        if (Build.VERSION.SDK_INT < 29 || cancel.isCanceled()) return;
        try {
            BiometricPrompt prompt = new BiometricPrompt.Builder(a)
                    .setTitle(KotConfig.APP_NAME)
                    .setSubtitle("Открыть закрытый чат")
                    .setNegativeButton("Ввести код", a.getMainExecutor(), (d, w) -> {})
                    .build();
            prompt.authenticate(cancel, a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    ok.run();
                }
            });
        } catch (Throwable ignore) {
            // no fingerprint, the code field is still there
        }
    }

    /* ---------- small ui bits ---------- */

    private static EditText codeField(Context c) {
        EditText e = new EditText(c);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        e.setGravity(Gravity.CENTER);
        e.setLetterSpacing(0.3f);
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        e.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        return e;
    }

    private static LinearLayout wrap(Context c, String hint, EditText field) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        if (hint != null) {
            TextView t = new TextView(c);
            t.setText(hint);
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            t.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
            l.addView(t, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 4, 24, 4));
        }
        l.addView(field, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 4, 24, 0));
        return l;
    }

    private static void showWithKeyboard(BaseFragment fragment, AlertDialog dialog, EditText field) {
        showWithKeyboard(fragment, dialog, field, null);
    }

    private static void showWithKeyboard(BaseFragment fragment, AlertDialog dialog, EditText field, android.content.DialogInterface.OnDismissListener onDismiss) {
        // the fragment refuses dialogs mid-animation, then we show it ourselves
        if (fragment.showDialog(dialog, true, onDismiss) == null) {
            dialog.setOnDismissListener(onDismiss);
            dialog.show();
        }
        field.requestFocus();
        AndroidUtilities.runOnUIThread(() -> AndroidUtilities.showKeyboard(field), 200);
    }
}
