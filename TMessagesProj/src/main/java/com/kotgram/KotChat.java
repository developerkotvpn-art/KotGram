package com.kotgram;

import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;

// chat and media switches
public final class KotChat {

    public static final String PAGE_UP = "chat_page_up";
    public static final String FAST_DOWNLOADS = "fast_downloads";
    public static final String HIDE_STORIES = "hide_stories";

    private KotChat() {
    }

    public static boolean pageUpEnabled() {
        return KotProxy.prefs().getBoolean(PAGE_UP, true);
    }

    // bigger parts and more of them at once. telegram itself uses exactly these numbers
    // when the server turns on its experimental loader, so the servers are fine with it
    public static boolean fastDownloads() {
        return KotProxy.prefs().getBoolean(FAST_DOWNLOADS, true);
    }

    // the round avatars above the chat list
    public static boolean hideStories() {
        return KotProxy.prefs().getBoolean(HIDE_STORIES, false);
    }

    public static void set(String key, boolean value) {
        KotProxy.prefs().edit().putBoolean(key, value).apply();
    }

    // hd is telegram's own flag, the photo viewer also remembers the last choice in it
    public static boolean hdPhotos() {
        return SharedConfig.photoHighQualityDefault;
    }

    public static void setHdPhotos(boolean on) {
        SharedConfig.photoHighQualityDefault = on;
        MessagesController.getGlobalMainSettings().edit().putBoolean("photoHighQualityDefault", on).apply();
    }
}
