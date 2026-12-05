package com.kotgram;

import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

// when telegram has no sponsor/psa for us, our group takes that pinned slot in the chat list.
// a real proxy sponsor from the server always wins
public final class KotPromo {

    // channel id of our group once resolved, used for the "KotGram" label
    public static volatile long chatId;
    // the server answer we already tried to replace; handed back as is so we don't loop
    private static volatile TLObject giveUp;

    private KotPromo() {
    }

    public static boolean isOurs(long dialogId) {
        return chatId != 0 && dialogId == -chatId;
    }

    public static boolean wantsFallback(TLObject response) {
        if (response == null || response == giveUp) return false;
        if (response instanceof TLRPC.TL_help_promoDataEmpty) return true;
        return response instanceof TLRPC.TL_help_promoData && ((TLRPC.TL_help_promoData) response).peer == null;
    }

    public static void resolve(int account, TLObject original, Utilities.Callback<TLObject> done) {
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = KotConfig.GROUP_USERNAME;
        ConnectionsManager cm = ConnectionsManager.getInstance(account);
        cm.sendRequest(req, (response, error) -> {
            if (!(response instanceof TLRPC.TL_contacts_resolvedPeer)) {
                giveUp = original;
                done.run(original);
                return;
            }
            TLRPC.TL_contacts_resolvedPeer r = (TLRPC.TL_contacts_resolvedPeer) response;
            if (r.peer == null || r.peer.channel_id == 0) {
                giveUp = original;
                done.run(original);
                return;
            }
            TLRPC.TL_help_promoData d = new TLRPC.TL_help_promoData();
            d.peer = r.peer;
            d.chats = r.chats;
            d.users = r.users;
            if (original instanceof TLRPC.TL_help_promoData) {
                TLRPC.TL_help_promoData o = (TLRPC.TL_help_promoData) original;
                d.expires = o.expires;
                d.pending_suggestions = o.pending_suggestions;
                d.dismissed_suggestions = o.dismissed_suggestions;
                d.custom_pending_suggestion = o.custom_pending_suggestion;
            } else {
                d.expires = ((TLRPC.TL_help_promoDataEmpty) original).expires;
            }
            if (d.expires <= cm.getCurrentTime()) {
                d.expires = cm.getCurrentTime() + 60 * 60;
            }
            chatId = r.peer.channel_id;
            done.run(d);
        });
    }
}
