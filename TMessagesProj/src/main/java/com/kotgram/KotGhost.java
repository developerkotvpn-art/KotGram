package com.kotgram;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_stories;

// ghost mode. everything goes through ConnectionsManager.sendRequestInternal,
// so instead of patching every place that marks things read we just stop the requests there.
// note: once you send a message to a chat the server marks it read anyway, nothing to do about it
public final class KotGhost {

    public static final String READ = "ghost_read";
    public static final String TYPING = "ghost_typing";
    public static final String ONLINE = "ghost_online";
    public static final String STORIES = "ghost_stories";

    private KotGhost() {
    }

    public static boolean on(String key) {
        return KotProxy.prefs().getBoolean(key, false);
    }

    public static void set(String key, boolean value) {
        KotProxy.prefs().edit().putBoolean(key, value).apply();
    }

    public static boolean anyOn() {
        return on(READ) || on(TYPING) || on(ONLINE) || on(STORIES);
    }

    // true = don't send this request at all
    public static boolean drop(TLObject req) {
        if (req == null) return false;
        if (on(READ) && (req instanceof TLRPC.TL_messages_readHistory
                || req instanceof TLRPC.TL_channels_readHistory
                || req instanceof TLRPC.TL_messages_readEncryptedHistory
                || req instanceof TLRPC.TL_messages_readDiscussion
                || req instanceof TLRPC.TL_messages_readMessageContents
                || req instanceof TLRPC.TL_channels_readMessageContents)) {
            return true;
        }
        if (on(TYPING) && (req instanceof TLRPC.TL_messages_setTyping
                || req instanceof TLRPC.TL_messages_setEncryptedTyping)) {
            return true;
        }
        if (on(STORIES) && (req instanceof TL_stories.TL_stories_readStories
                || req instanceof TL_stories.TL_stories_incrementStoryViews)) {
            return true;
        }
        if (on(ONLINE) && req instanceof TL_account.updateStatus) {
            // telegram keeps asking to go online, we always say offline instead
            ((TL_account.updateStatus) req).offline = true;
        }
        return false;
    }
}
