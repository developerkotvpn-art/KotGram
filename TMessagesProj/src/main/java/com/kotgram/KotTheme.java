package com.kotgram;

import android.app.Activity;
import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ChatThemeBottomSheet;

// KotGram's look out of the box: the 💎 theme from telegram's own theme row.
// those themes come from the server after login, so we wait for them and apply it once.
// after that the user picks whatever they like, we never touch it again
public final class KotTheme implements NotificationCenter.NotificationCenterDelegate {

    private static final String DIAMOND = "💎";
    private static final String DONE = "theme_default_done";

    private static final KotTheme INSTANCE = new KotTheme();
    private static boolean listening;

    private KotTheme() {
    }

    public static void init() {
        if (KotProxy.prefs().getBoolean(DONE, false)) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (!listening) {
                listening = true;
                NotificationCenter.getGlobalInstance().addObserver(INSTANCE, NotificationCenter.emojiPreviewThemesChanged);
            }
            // themes saved from an earlier session may already be there
            tryApply();
        }, 2000);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.emojiPreviewThemesChanged) tryApply();
    }

    private static void tryApply() {
        if (KotProxy.prefs().getBoolean(DONE, false)) return;
        int account = UserConfig.selectedAccount;
        if (!UserConfig.getInstance(account).isClientActivated()) return;
        for (ChatThemeBottomSheet.ChatThemeItem item : MediaDataController.getInstance(account).defaultEmojiThemes) {
            if (item.chatTheme == null || !DIAMOND.equals(item.chatTheme.getEmoticonOrSlug())) continue;
            try {
                apply(item, account);
                KotProxy.prefs().edit().putBoolean(DONE, true).apply();
                NotificationCenter.getGlobalInstance().removeObserver(INSTANCE, NotificationCenter.emojiPreviewThemesChanged);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            return;
        }
    }

    // the same steps as a tap on the theme in Settings > Chat settings
    private static void apply(ChatThemeBottomSheet.ChatThemeItem item, int account) {
        int themeIndex = Theme.isCurrentThemeDay() ? 0 : 2;
        Theme.ThemeInfo info = item.chatTheme.getThemeInfo(themeIndex);
        int accentId = -1;
        if (info == null) {
            TLRPC.TL_theme theme = item.chatTheme.getTlTheme(themeIndex);
            if (theme == null || theme.settings.isEmpty()) return;
            int settingsIndex = item.chatTheme.getSettingsIndex(themeIndex);
            TLRPC.ThemeSettings settings = theme.settings.get(Math.min(settingsIndex, theme.settings.size() - 1));
            info = Theme.getTheme(Theme.getBaseThemeKey(settings));
            if (info != null) {
                Theme.ThemeAccent accent = info.accentsByThemeId.get(theme.id);
                if (accent == null) accent = info.createNewAccent(theme, account);
                accentId = accent.id;
                info.setCurrentAccentId(accentId);
            }
        }
        if (info == null) return;
        Theme.switchThemeWithReveal(info, false, accentId, null);
        SharedPreferences.Editor editor = ApplicationLoader.applicationContext.getSharedPreferences("themeconfig", Activity.MODE_PRIVATE).edit();
        editor.putString(info.isDark() ? "lastDarkTheme" : "lastDayTheme", info.getKey());
        editor.commit();
    }
}
