// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import static dev.mishakov.podcastprototype.Design.ALL;
import static dev.mishakov.podcastprototype.Design.AUTO;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.Locale;

final class PlayerPanel {
    private final MainActivity app;
    private final Playback player;
    private final Design d;
    private LinearLayout mini, artwork;
    private TextView title, caption, status, elapsed, length;
    private ProgressBar progress;
    private SeekBar seek;
    private Design.Symbol primary, back, ahead;
    private Podcast.Episode bound;
    private boolean dragging;

    PlayerPanel(MainActivity activity, Design design) {
        app = activity;
        player = activity.player;
        d = design;
    }

    static String glyph(Playback p) { return p.loading ? "stop" : p.playing ? "pause" : "play"; }
    static String action(Playback p) {
        return p.loading ? "Отменить загрузку" : p.playing ? "Пауза" : "Воспроизвести";
    }

    static String clock(int ms) {
        int seconds = Math.max(0,ms/1000);
        int h = seconds/3600;
        return h > 0 ? String.format(Locale.ROOT,"%d:%02d:%02d",h,seconds/60%60,seconds%60)
                : String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);
    }

    void small(LinearLayout shell) {
        mini = d.line(shell,d.box(false));
        mini.setBackgroundColor(d.tint);
        progress = new ProgressBar(app,null,android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(d.accent));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(d.outline));
        d.add(mini,progress,ALL,4,0);
        LinearLayout row = d.line(mini,d.box(true));
        d.pad(row,12,8);
        LinearLayout target = d.add(row,d.box(true),0,AUTO,1);
        d.tap(target,Color.TRANSPARENT,13,"Открыть плеер",app::fullPlayer);
        artwork = d.add(target,d.box(false),44,44,0);
        d.gap(target,12);
        LinearLayout info = d.add(target,d.box(false),0,AUTO,1);
        title = d.line(info,d.title("",15,d.text,1));
        d.gap(info,3);
        caption = d.line(info,d.title("",13,d.muted,1));
        d.gap(row,10);
        primary = d.add(row,d.action("play","Воспроизвести",d.buttonText,d.accent,player::toggle),48,48,0);
        status = d.line(mini,d.label("",14,d.error,false));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(d.dp(18),0,d.dp(18),d.dp(10));
    }

    void large(LinearLayout body) {
        Podcast.Episode ep = player.episode;
        int available = app.getResources().getConfiguration().screenWidthDp - 60;
        int height = app.getResources().getConfiguration().screenHeightDp;
        int size = Math.max(84,Math.min(available,Math.min(312,Math.round(height*.34f))));
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        d.gap(body,8);
        d.add(body,new Design.Artwork(app,ep.show,false),size,size,0);
        d.gap(body,22);
        title = d.line(body,d.title(ep.title,22,d.text,4));
        title.setGravity(Gravity.CENTER);
        d.gap(body,8);
        caption = d.line(body,d.label(ep.show,16,d.muted,false));
        caption.setGravity(Gravity.CENTER);
        d.gap(body,16);
        seek = d.add(body,new SeekBar(app),ALL,48,0);
        seek.setContentDescription("Позиция воспроизведения");
        seek.setProgressTintList(ColorStateList.valueOf(d.accent));
        seek.setThumbTintList(ColorStateList.valueOf(d.accent));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onProgressChanged(SeekBar bar,int ms,boolean user) {
                if (user) {
                    elapsed.setText(clock(ms));
                    if (!dragging) player.seek(ms); // Keyboard and assistive actions.
                }
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                player.seek(bar.getProgress());
            }
        });
        LinearLayout time = d.line(body,d.box(true));
        d.pad(time,14,0);
        elapsed = d.add(time,d.label("0:00",14,d.muted,false),0,AUTO,1);
        length = d.add(time,d.label("",14,d.muted,false),AUTO,AUTO,0);
        d.gap(body,18);
        LinearLayout controls = d.line(body,d.box(true));
        controls.setGravity(Gravity.CENTER);
        back = d.add(controls,d.action("back15","Назад на 15 секунд",d.text,Color.TRANSPARENT,
                () -> player.seek(player.position - 15000L)),60,60,0);
        d.gap(controls,18);
        primary = d.add(controls,d.action("play","Воспроизвести",d.buttonText,d.accent,player::toggle),76,76,0);
        d.gap(controls,18);
        ahead = d.add(controls,d.action("ahead30","Вперёд на 30 секунд",d.text,Color.TRANSPARENT,
                () -> player.seek(player.position + 30000L)),60,60,0);
        d.gap(body,20);
        status = d.line(body,d.label("",15,d.muted,false));
        status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    void bind(boolean structural) {
        if (primary == null) return;
        Podcast.Episode ep = player.episode;
        if (mini != null) mini.setVisibility(ep == null ? View.GONE : View.VISIBLE);
        if (ep == null) return;
        if (bound != ep && mini != null) {
            title.setText(ep.title);
            artwork.removeAllViews();
            d.add(artwork,new Design.Artwork(app,ep.show,false),44,44,0);
            ((View)artwork.getParent()).setContentDescription("Открыть плеер: " + ep.title);
        }
        bound = ep;
        if (structural) {
            primary.set(glyph(player),action(player));
            String note = player.error != null ? player.error : player.loading ? "Загрузка аудио…" : "";
            status.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
            status.setTextColor(player.error == null ? d.muted : d.error);
            status.setText(note);
        }
        if (progress != null) {
            progress.setIndeterminate(player.loading);
            progress.setMax(Math.max(1,player.duration));
            progress.setProgress(player.duration > 0 ? player.position : 0);
            caption.setText(app.getString(R.string.progress_line, clock(player.position), ep.show));
        }
        if (seek != null) {
            seek.setEnabled(player.duration > 0 && !player.loading);
            back.setEnabled(!player.loading); ahead.setEnabled(!player.loading);
            back.setAlpha(player.loading ? .45f : 1f); ahead.setAlpha(back.getAlpha());
            if (!dragging) {
                seek.setMax(Math.max(1,player.duration));
                seek.setProgress(player.position);
                elapsed.setText(clock(player.position));
            }
            length.setText(player.duration > 0 ? clock(player.duration) : "—:—");
        }
    }
}
