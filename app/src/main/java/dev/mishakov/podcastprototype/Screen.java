// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import static dev.mishakov.podcastprototype.Design.ALL;
import static dev.mishakov.podcastprototype.Design.AUTO;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Subscription library, per-show episodes and a combined, chronological feed. */
final class Screen {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM", new Locale("ru"));
    private final MainActivity app;
    private final LinearLayout shell;
    private final Design d;
    private final Map<Podcast.Episode,Design.Symbol> buttons = new HashMap<>();
    private final ArrayDeque<int[]> history = new ArrayDeque<>();
    private LinearLayout body;
    private ScrollView scroll;
    private PlayerPanel panel;
    private int limit = 25;
    private EditText address;
    private TextView message;
    private Button submit;
    private Design.Symbol refresh;

    Screen(MainActivity app, LinearLayout shell, Design design) {
        this.app = app;
        this.shell = shell;
        d = design;
    }

    void loading() {
        LinearLayout l = d.add(shell, d.box(false), ALL, 0, 1);
        l.setGravity(Gravity.CENTER);
        d.add(l, new ProgressBar(app), 36, 36, 0);
    }

    void storageError(Runnable retry) {
        shell.removeAllViews();
        LinearLayout l = d.add(shell, d.box(false), ALL, 0, 1);
        l.setGravity(Gravity.CENTER);
        d.pad(l,24,16);
        d.line(l, d.label("Не удалось открыть подписки. Записи остались на устройстве.",17,d.text,false));
        d.gap(l,16);
        d.line(l, d.cta("Повторить", retry));
    }

    void remember() {
        history.push(new int[]{scroll == null ? 0 : scroll.getScrollY(), limit});
        limit = 25;
    }

    void restore() {
        int[] last = history.isEmpty() ? new int[]{0,25} : history.pop();
        limit = last[1];
        show(last[0]);
    }

    void reset() { limit = 25; history.clear(); show(0); }

    void show(int y) {
        shell.removeAllViews();
        buttons.clear();
        submit = null; address = null; message = null; refresh = null;
        panel = new PlayerPanel(app,d);
        Podcast current = app.library.shows.get(app.channel);
        if (app.expanded && app.player.episode != null) {
            header("Сейчас играет", "down", null);
        } else if (app.adding) {
            header("Новый подкаст", "back", null);
        } else if (current != null) {
            header("Подкаст", "back", current);
        } else {
            header(app.timeline ? "Лента" : "Подписки", null, null);
        }
        scroll = d.add(shell, new ScrollView(app), ALL, 0, 1);
        scroll.setVerticalScrollBarEnabled(false);
        body = d.box(false);
        body.setPadding(d.dp(18), d.dp(8), d.dp(18), d.dp(20));
        scroll.addView(body, new ScrollView.LayoutParams(ALL,AUTO));
        if (app.expanded && app.player.episode != null) {
            panel.large(body);
        } else {
            if (app.adding || app.library.shows.isEmpty()) editor();
            else if (current != null) {
                details(current);
                episodes(current.episodes, false);
            } else if (app.timeline) {
                episodes(app.library.feed,true);
            } else {
                for (Podcast show : app.library.shows.values()) subscription(show);
            }
            if (!app.adding) {
                panel.small(shell);
                if (current == null && !app.library.shows.isEmpty()) navigation();
            }
        }
        bindPlayer(true);
        ScrollView target = scroll;
        if (y != 0) target.post(() -> target.scrollTo(0,y));
    }

    private void header(String name, String back, Podcast show) {
        LinearLayout bar = d.line(shell,d.box(true));
        bar.setPadding(d.dp(back == null ? 20 : 6),d.dp(8),d.dp(12),d.dp(6));
        bar.setMinimumHeight(d.dp(68));
        if (back != null) {
            d.add(bar, d.action(back,"Назад",d.text,Color.TRANSPARENT,app::goBack),48,48,0);
            d.gap(bar,4);
        }
        TextView heading = d.add(bar,d.title(name,back == null ? 28 : 21,d.text,2),0,AUTO,1);
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        if (show != null) {
            refresh = d.add(bar,d.action("refresh","Обновить выпуски",d.accent,Color.TRANSPARENT,
                    () -> app.request(show.source,true)),48,48,0);
            d.add(bar,d.action("more","Управление подпиской",d.text,Color.TRANSPARENT,() -> {
                if (app.fetching) return;
                new android.app.AlertDialog.Builder(app).setTitle(show.title)
                        .setItems(new String[]{"Удалить подписку"},(dlg,which) -> app.unsubscribe(show))
                        .setNegativeButton("Отмена",null).show();
            }),48,48,0);
        } else if (back == null && !app.library.shows.isEmpty()) {
            d.add(bar,d.action("add","Добавить подкаст",d.buttonText,d.accent,app::addScreen),48,48,0);
        }
    }

    private void editor() {
        if (!app.adding) {
            int height = app.getResources().getConfiguration().screenHeightDp;
            if (height >= 450) {
                d.add(body,new Design.Artwork(app,null,true),ALL,height < 640 ? 106 : 158,0);
                d.gap(body,24);
            }
            d.line(body,d.title("Что послушаем?",24,d.text,2));
            d.gap(body,8);
            d.line(body,d.label("Скопируйте RSS-ссылку на сайте подкаста и вставьте её сюда.",16,d.muted,false));
            d.gap(body,22);
        }
        TextView caption = d.line(body,d.title("Ссылка на RSS",15,d.text,2));
        d.gap(body,9);
        address = d.line(body,new EditText(app));
        address.setId(View.generateViewId());
        caption.setLabelFor(address.getId());
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setSingleLine(true);
        address.setSaveEnabled(false);
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        address.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setHint("https://…");
        address.setTextColor(d.text);
        address.setHintTextColor(d.muted);
        address.setTextSize(17);
        address.setMinHeight(d.dp(56));
        d.pad(address,15,12);
        GradientDrawable field = d.rounded(d.card,16);
        field.setStroke(d.dp(1),d.outline);
        address.setBackground(field);
        address.setOnFocusChangeListener((v,focus) -> field.setStroke(d.dp(focus ? 2 : 1),focus ? d.accent : d.outline));
        d.gap(body,10);
        message = note(body);
        submit = d.line(body,d.cta("Добавить подкаст",() -> app.request(address.getText().toString(),false)));
        address.setOnEditorActionListener((v,action,event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            if (!app.fetching) submit.performClick();
            return true;
        });
        d.gap(body,14);
        d.line(body,d.label("Только RSS 2.0 по HTTPS. Выпуски не начнут играть сами.",13,d.muted,false));
    }

    private TextView note(LinearLayout parent) {
        TextView line = d.line(parent,d.label("",14,d.error,false));
        line.setPadding(0,0,0,d.dp(12));
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        line.setVisibility(View.GONE);
        return line;
    }

    void busy(boolean busy) {
        if (address != null) address.setEnabled(!busy);
        if (submit != null) submit.setText(busy ? "Отменить" : "Добавить подкаст");
        if (refresh != null) refresh.set(busy ? "stop" : "refresh",busy ? "Отменить обновление" : "Обновить выпуски");
        if (message != null) {
            message.setTextColor(d.muted);
            message.setText(busy ? "Загружаем выпуски…" : "");
            message.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
    }

    void warning(String reason) {
        if (message != null) {
            message.setTextColor(d.error);
            message.setText(reason);
            message.setVisibility(View.VISIBLE);
            message.post(() -> message.requestRectangleOnScreen(new android.graphics.Rect(0,0,message.getWidth(),message.getHeight())));
        }
    }

    static String count(int n) {
        String suffix = n%100 >= 11 && n%100 <= 14 ? "ов" :
                n%10 == 1 ? "" : (n%10 >= 2 && n%10 <= 4 ? "а" : "ов");
        return n + " выпуск" + suffix;
    }

    private void subscription(Podcast show) {
        LinearLayout row = d.line(body,d.box(true));
        d.tap(row,d.card,22,null,()->app.details(show));
        d.pad(row,14,14);
        d.add(row,new Design.Artwork(app,show.title,false),64,64,0);
        d.gap(row,14);
        LinearLayout names = d.add(row,d.box(false),0,AUTO,1);
        d.line(names,d.title(show.title,18,d.text,2));
        d.gap(names,5);
        d.line(names,d.label(count(show.episodes.size()),14,d.muted,false));
        d.add(row,d.symbol("right",d.muted),24,24,0);
        d.gap(body,12);
    }

    private void details(Podcast show) {
        LinearLayout hero = d.line(body,d.box(true));
        d.add(hero,new Design.Artwork(app,show.title,false),84,84,0);
        d.gap(hero,16);
        LinearLayout names = d.add(hero,d.box(false),0,AUTO,1);
        d.line(names,d.title(show.title,21,d.text,4));
        d.gap(names,7);
        d.line(names,d.label(count(show.episodes.size()),14,d.muted,false));
        d.gap(body,21);
        message = note(body);
        d.line(body,d.title("Выпуски",19,d.text,2));
        d.gap(body,13);
    }

    private void episodes(List<Podcast.Episode> items, boolean showPodcast) {
        int end = Math.min(limit, items.size());
        for (int i=0;i<end;i++) {
            Podcast.Episode ep = items.get(i);
            LinearLayout row = d.line(body,d.box(true));
            d.tap(row,d.card,19,null,()->app.play(ep));
            row.setPadding(d.dp(15),d.dp(14),d.dp(11),d.dp(14));
            LinearLayout labels = d.add(row,d.box(false),0,AUTO,1);
            if (showPodcast) {
                d.line(labels,d.title(ep.show,13,d.accent,1));
                d.gap(labels,4);
            }
            d.line(labels,d.title(ep.title,16,d.text,3));
            String date = ep.published == 0 ? "" : DATE.format(Instant.ofEpochMilli(ep.published)
                    .atZone(ZoneId.systemDefault()));
            String length = ep.seconds <= 0 ? "" : PlayerPanel.clock(ep.seconds*1000);
            String details = date + (!date.isEmpty() && !length.isEmpty() ? "   ·   " : "") + length;
            if (!details.isEmpty()) {
                d.gap(labels,7);
                d.line(labels,d.label(details,13,d.muted,false));
            }
            d.gap(row,10);
            Design.Symbol button = d.add(row,d.action("play","Воспроизвести: " + ep.title,
                    d.accent,d.tint,()->app.play(ep)),48,48,0);
            buttons.put(ep,button);
            d.gap(body,10);
        }
        if (end < items.size()) d.line(body,d.cta("Ещё выпуски", () -> {
            limit += 25;
            show(scroll.getScrollY());
        }));
    }

    private void navigation() {
        LinearLayout nav = d.line(shell,d.box(true));
        nav.setBackgroundColor(d.card);
        d.pad(nav,16,6);
        for (int i=0;i<2;i++) {
            boolean feed = i == 1, active = feed == app.timeline;
            String name = feed ? "Лента" : "Подписки";
            LinearLayout tab = d.add(nav,d.box(false),0,AUTO,1);
            d.tap(tab,Color.TRANSPARENT,22,name,()->app.section(feed));
            tab.setGravity(Gravity.CENTER);
            tab.setSelected(active);
            Design.Symbol icon = d.add(tab,d.symbol(feed ? "feed" : "subscriptions",active ? d.accent : d.muted),64,32,0);
            if (active) icon.setBackground(d.rounded(d.tint,18));
            d.gap(tab,3);
            d.add(tab,d.label(name,13,active ? d.accent : d.muted,active),AUTO,AUTO,0);
        }
    }

    void bindPlayer(boolean structural) {
        if (panel == null) return;
        panel.bind(structural);
        if (!structural) return;
        for (Map.Entry<Podcast.Episode,Design.Symbol> b : buttons.entrySet()) {
            boolean selected = b.getKey().same(app.player.episode);
            String name = selected ? PlayerPanel.action(app.player) : "Воспроизвести";
            b.getValue().set(selected ? PlayerPanel.glyph(app.player) : "play",name + ": " + b.getKey().title);
        }
    }
}
