package com.kotgram;

import android.content.Context;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

import org.telegram.messenger.BuildVars;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.ProxyListActivity;

import java.util.ArrayList;

public class KotSettingsActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ID_PROXY = 1;
    private static final int ID_PROXY_LIST = 2;
    private static final int ID_GROUP = 3;
    private static final int ID_RECHECK = 4;

    private static final int ID_GHOST_READ = 10;
    private static final int ID_GHOST_TYPING = 11;
    private static final int ID_GHOST_ONLINE = 12;
    private static final int ID_GHOST_STORIES = 13;

    private static final int ID_PAGE_UP = 20;
    private static final int ID_LOCK_BIO = 21;
    private static final int ID_LOCK_CODE = 22;

    private static final int ID_SHOW_ID = 30;
    private static final int ID_SHOW_REG = 31;
    private static final int ID_SHOW_FIRST = 32;

    private static final int ID_FAST_DL = 40;
    private static final int ID_HD = 41;
    private static final int ID_UPDATE = 50;
    private static final int ID_VPN = 51;
    private static final int ID_KEEP_DELETED = 60;
    private static final int ID_KEEP_EDITS = 61;
    private static final int ID_HIDE_STORIES = 70;
    private static final int ID_SYSTEM_FONT = 71;

    private boolean checkingUpdate;

    private UniversalRecyclerView listView;

    @Override
    public boolean onFragmentCreate() {
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged);
        super.onFragmentDestroy();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) finishFragment();
            }
        });
        simpleActionBar.setTitle(KotConfig.APP_NAME);

        FrameLayout contentView = new FrameLayout(context);
        listView = new UniversalRecyclerView(this, this::fillItems, this::onItemClick, null);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        contentView.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
        return fragmentView = contentView;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader("Кот-прокси"));
        items.add(UItem.asCheck(ID_PROXY, "Использовать Кот-прокси").setChecked(KotProxy.isEnabled()));
        if (KotProxy.isEnabled()) {
            int n = KotProxy.count();
            items.add(UItem.asButton(ID_PROXY_LIST, "Все прокси", n > 0 ? String.valueOf(n) : ""));
            items.add(UItem.asButton(ID_RECHECK, "Найти рабочие заново", KotProxy.isChecking() ? "проверяю…" : ""));
        }
        items.add(UItem.asShadow("Ничего настраивать не нужно. KotGram сам собирает прокси из нескольких источников, проверяет их из твоей сети и держит несколько запасных наготове. Если соединение подвисло хотя бы на пару секунд или прокси стал тормозить, он сразу переключается на рабочий. Переписка остаётся зашифрованной, прокси видит только твой IP."));

        items.add(UItem.asHeader("Режим призрака"));
        items.add(UItem.asCheck(ID_GHOST_READ, "Не отмечать прочитанным").setChecked(KotGhost.on(KotGhost.READ)));
        items.add(UItem.asCheck(ID_GHOST_TYPING, "Не показывать «печатает»").setChecked(KotGhost.on(KotGhost.TYPING)));
        items.add(UItem.asCheck(ID_GHOST_ONLINE, "Не показывать «в сети»").setChecked(KotGhost.on(KotGhost.ONLINE)));
        items.add(UItem.asCheck(ID_GHOST_STORIES, "Смотреть истории незаметно").setChecked(KotGhost.on(KotGhost.STORIES)));
        items.add(UItem.asShadow("Если ответишь в чате, собеседник всё равно увидит, что ты прочитал: так устроен сам Telegram."));

        items.add(UItem.asHeader("Чаты"));
        items.add(UItem.asCheck(ID_PAGE_UP, "Кнопка «В начало чата»").setChecked(KotChat.pageUpEnabled()));
        if (KotLock.hasCode()) {
            items.add(UItem.asButton(ID_LOCK_CODE, "Сменить код закрытых чатов", String.valueOf(KotLock.lockedCount())));
            items.add(UItem.asCheck(ID_LOCK_BIO, "Открывать по отпечатку").setChecked(KotProxy.prefs().getBoolean(KotLock.USE_BIO, true)));
        }
        items.add(UItem.asShadow("Чтобы закрыть чат паролем, зажми его в списке, нажми три точки сверху и выбери «Пароль»."));

        items.add(UItem.asHeader("История сообщений"));
        items.add(UItem.asCheck(ID_KEEP_DELETED, "Сохранять удалённые").setChecked(KotHistory.keepDeleted()));
        items.add(UItem.asCheck(ID_KEEP_EDITS, "Сохранять историю изменений").setChecked(KotHistory.keepEdits()));
        items.add(UItem.asShadow("Если собеседник удалит сообщение, у тебя оно останется с пометкой «удалено». Старые версии изменённых сообщений видны в меню сообщения, пункт «История изменений». Всё хранится только на этом телефоне."));

        items.add(UItem.asHeader("Внешний вид"));
        items.add(UItem.asCheck(ID_HIDE_STORIES, "Скрыть истории над чатами").setChecked(KotChat.hideStories()));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            items.add(UItem.asCheck(ID_SYSTEM_FONT, "Системный шрифт для заголовков").setChecked(SharedConfig.useSystemBoldFont));
        }
        items.add(UItem.asShadow("Шрифт поменяется полностью после перезапуска приложения."));

        items.add(UItem.asHeader("Профиль"));
        items.add(UItem.asCheck(ID_SHOW_ID, "Показывать ID").setChecked(KotProfile.on(KotProfile.SHOW_ID)));
        items.add(UItem.asCheck(ID_SHOW_REG, "Примерная дата регистрации").setChecked(KotProfile.on(KotProfile.SHOW_REG)));
        items.add(UItem.asCheck(ID_SHOW_FIRST, "Первое сообщение в чате").setChecked(KotProfile.on(KotProfile.SHOW_FIRST)));
        items.add(UItem.asShadow("Свой номер можно спрятать: открой свой профиль, нажми на номер и выбери «Скрыть номер»."));

        items.add(UItem.asHeader("Медиа"));
        items.add(UItem.asCheck(ID_FAST_DL, "Быстрая загрузка файлов").setChecked(KotChat.fastDownloads()));
        items.add(UItem.asCheck(ID_HD, "Отправлять фото в HD").setChecked(KotChat.hdPhotos()));
        items.add(UItem.asShadow("Быстрая загрузка качает файлы крупными частями в несколько потоков."));

        items.add(UItem.asHeader("Сообщество"));
        items.add(UItem.asButton(ID_GROUP, "Группа KotGram", "@" + KotConfig.GROUP_USERNAME));
        items.add(UItem.asButton(ID_UPDATE, "Проверить обновления", checkingUpdate ? "проверяю…" : KotConfig.VERSION));
        items.add(UItem.asButton(ID_VPN, "KOT VPN", "@" + KotConfig.VPN_USERNAME));
        items.add(UItem.asShadow("Новости и поддержка. Новые версии выходят в группе, KotGram сам их находит и предлагает поставить. KOT VPN — наш бесплатный VPN для всего телефона, от тех же авторов."));

        items.add(UItem.asShadow(KotConfig.APP_NAME + " " + KotConfig.VERSION + ", основан на Telegram " + BuildVars.BUILD_VERSION_STRING));
    }

    private void onItemClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_PROXY: {
                boolean on = !KotProxy.isEnabled();
                KotProxy.setEnabled(on);
                ((TextCheckCell) view).setChecked(on);
                listView.adapter.update(true);
                break;
            }
            case ID_PROXY_LIST:
                presentFragment(new ProxyListActivity());
                break;
            case ID_RECHECK:
                KotProxy.recheck();
                listView.adapter.update(true);
                break;
            case ID_GROUP:
                Browser.openUrl(getParentActivity(), KotConfig.GROUP_LINK);
                break;
            case ID_UPDATE: {
                if (checkingUpdate || !(getParentActivity() instanceof LaunchActivity)) break;
                Browser.Progress progress = new Browser.Progress(() -> {
                    checkingUpdate = true;
                    listView.adapter.update(true);
                }, () -> {
                    checkingUpdate = false;
                    if (listView != null) listView.adapter.update(true);
                });
                ((LaunchActivity) getParentActivity()).checkAppUpdate(true, progress);
                break;
            }
            case ID_GHOST_READ:
                flip(view, KotGhost.on(KotGhost.READ), v -> KotGhost.set(KotGhost.READ, v));
                break;
            case ID_GHOST_TYPING:
                flip(view, KotGhost.on(KotGhost.TYPING), v -> KotGhost.set(KotGhost.TYPING, v));
                break;
            case ID_GHOST_ONLINE:
                flip(view, KotGhost.on(KotGhost.ONLINE), v -> KotGhost.set(KotGhost.ONLINE, v));
                break;
            case ID_GHOST_STORIES:
                flip(view, KotGhost.on(KotGhost.STORIES), v -> KotGhost.set(KotGhost.STORIES, v));
                break;
            case ID_PAGE_UP:
                flip(view, KotChat.pageUpEnabled(), v -> KotChat.set(KotChat.PAGE_UP, v));
                break;
            case ID_LOCK_BIO:
                flip(view, KotProxy.prefs().getBoolean(KotLock.USE_BIO, true), v -> KotProxy.prefs().edit().putBoolean(KotLock.USE_BIO, v).apply());
                break;
            case ID_LOCK_CODE:
                // old code first, otherwise anyone holding the phone could reset it
                KotLock.ask(this, "Текущий код", null, () -> KotLock.createCode(this, () -> listView.adapter.update(true)), null);
                break;
            case ID_SHOW_ID:
                flip(view, KotProfile.on(KotProfile.SHOW_ID), v -> KotProfile.set(KotProfile.SHOW_ID, v));
                break;
            case ID_SHOW_REG:
                flip(view, KotProfile.on(KotProfile.SHOW_REG), v -> KotProfile.set(KotProfile.SHOW_REG, v));
                break;
            case ID_SHOW_FIRST:
                flip(view, KotProfile.on(KotProfile.SHOW_FIRST), v -> KotProfile.set(KotProfile.SHOW_FIRST, v));
                break;
            case ID_FAST_DL:
                flip(view, KotChat.fastDownloads(), v -> KotChat.set(KotChat.FAST_DOWNLOADS, v));
                break;
            case ID_HD:
                flip(view, KotChat.hdPhotos(), KotChat::setHdPhotos);
                break;
            case ID_VPN:
                Browser.openUrl(getParentActivity(), KotConfig.VPN_LINK);
                break;
            case ID_KEEP_DELETED:
                flip(view, KotHistory.keepDeleted(), KotHistory::setKeepDeleted);
                break;
            case ID_KEEP_EDITS:
                flip(view, KotHistory.keepEdits(), KotHistory::setKeepEdits);
                break;
            case ID_HIDE_STORIES:
                flip(view, KotChat.hideStories(), v -> {
                    KotChat.set(KotChat.HIDE_STORIES, v);
                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.storiesUpdated);
                });
                break;
            case ID_SYSTEM_FONT:
                flip(view, SharedConfig.useSystemBoldFont, v -> SharedConfig.toggleUseSystemBoldFont());
                break;
        }
    }

    // flips a switch row: saves the new value and animates the checkbox
    private void flip(View view, boolean current, Utilities.Callback<Boolean> save) {
        boolean on = !current;
        save.run(on);
        if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(on);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.proxySettingsChanged && listView != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }
}
