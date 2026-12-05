package com.kotgram;

import org.json.JSONArray;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// translation for everyone. telegram translates single messages for free already, whole chats
// only with premium. we let the chat bar work without premium too, and send the texts the same
// way the single-message translation does. if telegram still says no (or is down), the texts go
// to google's free endpoint instead. formatting is lost there, the words are not
public final class KotTranslate {

    private static final ExecutorService pool = Executors.newFixedThreadPool(3);

    private KotTranslate() {
    }

    // everywhere telegram asks "is this premium?" about translation
    public static boolean unlocked(int account) {
        return true;
    }

    public static boolean isPremium(int account) {
        return UserConfig.getInstance(account).isPremium();
    }

    public static RequestDelegate wrap(TLObject object, RequestDelegate done) {
        if (!(object instanceof TLRPC.TL_messages_translateText) || done == null) return done;
        TLRPC.TL_messages_translateText req = (TLRPC.TL_messages_translateText) object;
        if (req.text == null || req.text.isEmpty()) return done; // by message ids, nothing to fall back with
        ArrayList<String> texts = new ArrayList<>();
        for (TLRPC.TL_textWithEntities t : req.text) texts.add(t != null && t.text != null ? t.text : "");
        String lang = req.to_lang;
        return (res, err) -> {
            if (err == null || "TO_LANG_INVALID".equals(err.text)) {
                done.run(res, err);
                return;
            }
            pool.execute(() -> {
                try {
                    TLRPC.TL_messages_translateResult out = new TLRPC.TL_messages_translateResult();
                    for (String s : texts) {
                        TLRPC.TL_textWithEntities t = new TLRPC.TL_textWithEntities();
                        t.text = s.trim().isEmpty() ? s : google(s, lang);
                        t.entities = new ArrayList<>();
                        out.result.add(t);
                    }
                    done.run(out, null);
                } catch (Throwable e) {
                    FileLog.e(e);
                    done.run(null, err);
                }
            });
        };
    }

    private static String google(String text, String lang) throws Exception {
        URL url = new URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl="
                + URLEncoder.encode(lang == null ? "ru" : lang, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(("q=" + URLEncoder.encode(text, "UTF-8")).getBytes("UTF-8"));
            }
            if (c.getResponseCode() != 200) throw new Exception("google " + c.getResponseCode());
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            }
            // [[["перевод","original",...], [...]], null, "en", ...] - the pieces are sentences
            JSONArray parts = new JSONArray(buf.toString("UTF-8")).getJSONArray(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONArray p = parts.optJSONArray(i);
                if (p != null && !p.isNull(0)) sb.append(p.getString(0));
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }
}
