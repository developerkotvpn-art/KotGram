package com.kotgram;

import org.telegram.messenger.BuildConfig;

// all kotgram constants in one place
public final class KotConfig {

    public static final String APP_NAME = "KotGram";
    // set in gradle.properties
    public static final String VERSION = BuildConfig.KOTGRAM_VERSION;

    // must match accountType in res/xml/auth.xml and sync_contacts.xml,
    // otherwise we clash with official telegram installed on the same phone
    public static final String ACCOUNT_TYPE = "com.kotgram.app";

    public static final String GROUP_USERNAME = "stingeria";
    public static final int GROUP_TOPIC_ID = 467;
    public static final String GROUP_LINK = "https://t.me/stingeria/467";

    // our vpn, the channel where it's posted
    public static final String VPN_USERNAME = "c4tvpn";
    public static final String VPN_LINK = "https://t.me/c4tvpn";
    // public repo, the row in settings is hidden while this is empty
    public static final String SOURCE_LINK = "https://github.com/developerkotvpn-art/KotGram";

    // public mtproto lists on github: "user/repo@branch/path", tier.
    // tier 0 = already checked from russia and masked as russian sites, 1 = checked, 2 = raw dump.
    // each one is tried on raw.githubusercontent first and jsdelivr second, some providers block one of them
    public static final Object[][] PROXY_SOURCES = {
            {"kort0881/telegram-proxy-collector@main/verified/proxy_ru_verified.txt", 0},
            {"kort0881/telegram-proxy-collector@main/verified/proxy_all_verified.txt", 1},
            {"kort0881/telegram-proxy-collector@main/verified/proxy_domain_verified.txt", 1},
            {"SoliSpirit/mtproto@master/all_proxies.txt", 2},
            {"Argh94/Proxy-List@main/MTProto.txt", 2},
            {"ALIILAPRO/MTProtoProxy@main/mtproto.txt", 2},
            {"Grim1313/mtproto-for-telegram@master/all_proxies.txt", 2},
            // socks5 checked by the collector. slower than mtproto as a rule, so they end up
            // as spares, but on some networks they are the only thing that gets through
            {"kort0881/telegram-proxy-collector@main/verified/socks5_proxies.txt", 1},
    };

    // pool = everything that passed a real check, visible = what goes into telegram's proxy list
    public static final int PROXY_POOL = 40;
    public static final int PROXY_VISIBLE = 20;
    // full rescan of the sources at most this often (on app start or when the pool runs dry)
    public static final long PROXY_RECHECK_MS = 3 * 60 * 60 * 1000L;

    private KotConfig() {
    }
}
