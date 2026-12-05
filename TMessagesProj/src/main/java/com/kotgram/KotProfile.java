package com.kotgram;

import android.text.SpannableString;
import android.text.Spanned;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.Components.TextStyleSpan;

import java.util.Calendar;

// small profile extras: ID, rough registration date, first message, hidden own phone
public final class KotProfile {

    public static final String SHOW_ID = "profile_id";
    public static final String SHOW_REG = "profile_reg";
    public static final String SHOW_FIRST = "profile_first";
    private static final String PHONE_HIDDEN = "phone_hidden";

    // known (user id, unix time) pairs, the rest is linear between them.
    // ids grow with time but not evenly, so it's a guess, hence "about" in the ui
    private static final long[][] ID_DATES = {
            {1_000_000L, 1380326400L},      // 2013-09
            {2_768_409L, 1383264000L},
            {7_679_610L, 1388448000L},
            {11_538_514L, 1391212000L},
            {15_835_244L, 1392940000L},
            {23_646_077L, 1393459000L},
            {38_015_510L, 1393632000L},
            {44_634_663L, 1399334000L},
            {46_145_305L, 1400198000L},
            {54_845_238L, 1411257000L},
            {63_263_518L, 1414454000L},
            {101_260_938L, 1425600000L},
            {109_393_468L, 1439078000L},
            {116_812_045L, 1444003000L},
            {124_872_445L, 1448755000L},
            {130_029_930L, 1452551000L},
            {136_817_688L, 1458392000L},
            {143_445_125L, 1462981000L},
            {152_079_341L, 1469570000L},
            {157_242_073L, 1473461000L},
            {171_295_414L, 1478464000L},
            {181_783_990L, 1482323000L},
            {222_021_233L, 1498324000L},
            {278_941_742L, 1516028000L},
            {294_851_037L, 1521125000L},
            {328_594_461L, 1529068000L},
            {352_940_995L, 1533081000L},
            {400_169_472L, 1539108000L},
            {805_158_066L, 1555286000L},
            {1_974_255_900L, 1580517000L},
            {2_147_483_647L, 1630454400L},  // 2021-09, end of 32-bit ids
            {5_000_000_000L, 1635724800L},  // 2021-11, 64-bit ids start here
            {5_500_000_000L, 1654041600L},
            {6_000_000_000L, 1672531200L},
            {6_500_000_000L, 1693526400L},
            {7_000_000_000L, 1709251200L},
            {7_500_000_000L, 1725148800L},
            {8_000_000_000L, 1743465600L},
            {8_500_000_000L, 1764547200L},
    };

    private KotProfile() {
    }

    public static boolean on(String key) {
        return KotProxy.prefs().getBoolean(key, true);
    }

    public static void set(String key, boolean value) {
        KotProxy.prefs().edit().putBoolean(key, value).apply();
    }

    /* ---------- ID ---------- */

    // users as is, channels and supergroups in the -100... form everyone knows from bots
    public static String idText(long userId, TLRPC.Chat chat) {
        if (userId != 0) return String.valueOf(userId);
        if (chat == null) return "";
        if (chat instanceof TLRPC.TL_chat || chat instanceof TLRPC.TL_chatForbidden) return "-" + chat.id;
        return "-100" + chat.id;
    }

    /* ---------- registration date ---------- */

    public static String regText(long userId) {
        if (userId <= 0) return null;
        long t;
        long[] first = ID_DATES[0];
        long[] last = ID_DATES[ID_DATES.length - 1];
        if (userId <= first[0]) {
            t = first[1];
        } else if (userId >= last[0]) {
            return "после " + monthYear(last[1]);
        } else {
            t = first[1];
            for (int i = 1; i < ID_DATES.length; i++) {
                long[] a = ID_DATES[i - 1], b = ID_DATES[i];
                if (userId <= b[0]) {
                    double k = (double) (userId - a[0]) / (b[0] - a[0]);
                    t = a[1] + (long) (k * (b[1] - a[1]));
                    break;
                }
            }
        }
        return "≈ " + monthYear(t);
    }

    private static String monthYear(long unix) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(unix * 1000L);
        String[] months = {"январь", "февраль", "март", "апрель", "май", "июнь",
                "июль", "август", "сентябрь", "октябрь", "ноябрь", "декабрь"};
        return months[c.get(Calendar.MONTH)] + " " + c.get(Calendar.YEAR);
    }

    /* ---------- first message ---------- */

    public interface FirstCallback {
        void onFirst(int msgId, int date);
    }

    // offset_id=1 with add_offset=-1 asks for the messages right after id 1, i.e. the oldest one
    public static void loadFirst(int account, long dialogId, FirstCallback cb) {
        TLRPC.InputPeer peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        if (peer == null) return;
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = 1;
        req.add_offset = -1;
        req.limit = 1;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (!(response instanceof TLRPC.messages_Messages)) return;
            TLRPC.Message best = null;
            for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
                if (m == null || m.id <= 0) continue;
                if (best == null || m.id < best.id) best = m;
            }
            if (best == null) return;
            final int id = best.id, date = best.date;
            AndroidUtilities.runOnUIThread(() -> cb.onFirst(id, date));
        });
    }

    public static String firstText(int date) {
        return LocaleController.getInstance().getChatFullDate().format(date * 1000L);
    }

    /* ---------- hidden phone ---------- */

    public static boolean phoneHidden() {
        return KotProxy.prefs().getBoolean(PHONE_HIDDEN, false);
    }

    // shows the number under the same animated "dust" as spoilers in messages, tap reveals it
    public static CharSequence maybeHide(CharSequence phone) {
        if (!phoneHidden() || phone == null || phone.length() == 0) return phone;
        SpannableString s = new SpannableString(phone);
        TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
        run.flags |= TextStyleSpan.FLAG_STYLE_SPOILER;
        s.setSpan(new TextStyleSpan(run), 0, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    // same as the "nobody" choice in privacy settings: number visible to nobody,
    // but people who have it in contacts can still find you (otherwise friends lose you)
    public static void hidePhone(int account, Runnable done) {
        KotProxy.prefs().edit().putBoolean(PHONE_HIDDEN, true).apply();
        TL_account.setPrivacy req = new TL_account.setPrivacy();
        req.key = new TLRPC.TL_inputPrivacyKeyPhoneNumber();
        req.rules.add(new TLRPC.TL_inputPrivacyValueDisallowAll());
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TL_account.privacyRules) {
                TL_account.privacyRules rules = (TL_account.privacyRules) response;
                MessagesController.getInstance(account).putUsers(rules.users, false);
                MessagesController.getInstance(account).putChats(rules.chats, false);
                ContactsController.getInstance(account).setPrivacyRules(rules.rules, ContactsController.PRIVACY_RULES_TYPE_PHONE);
            }
            if (done != null) done.run();
        }), ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    // only the local look, privacy stays as the user set it
    public static void showPhone() {
        KotProxy.prefs().edit().putBoolean(PHONE_HIDDEN, false).apply();
    }
}
