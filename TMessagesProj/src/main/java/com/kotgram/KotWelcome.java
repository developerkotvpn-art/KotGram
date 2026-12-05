package com.kotgram;

import android.app.Activity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

// one-time invite to our group, shown after login. never auto-joins
public final class KotWelcome {

    private static boolean scheduled;

    private KotWelcome() {
    }

    public static void maybeShow(BaseFragment fragment) {
        if (scheduled || KotProxy.prefs().getBoolean("welcome_shown", false)) return;
        if (!UserConfig.getInstance(fragment.getCurrentAccount()).isClientActivated()) return;
        scheduled = true;
        AndroidUtilities.runOnUIThread(() -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null || fragment.isFinished) {
                scheduled = false;
                return;
            }
            KotProxy.prefs().edit().putBoolean("welcome_shown", true).apply();
            AlertDialog.Builder b = new AlertDialog.Builder(activity);
            b.setTitle("Добро пожаловать в " + KotConfig.APP_NAME);
            b.setMessage("Новости, обновления и поддержка KotGram в нашей группе. Заглянешь?");
            b.setPositiveButton("Вступить", (d, w) -> Browser.openUrl(activity, KotConfig.GROUP_LINK));
            b.setNegativeButton("Не сейчас", null);
            fragment.showDialog(b.create());
        }, 1500);
    }
}
