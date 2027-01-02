// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import static dev.mishakov.podcastprototype.Samples.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.AudioManager;
import android.media.MediaDataSource;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.net.UnknownHostException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowMediaPlayer;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w320dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LaunchTest {
    public static class SampleActivity extends MainActivity {
        final AtomicInteger feedHits = new AtomicInteger(), mediaHits = new AtomicInteger();
        boolean deferPlayback;
        Intent pending;
        ServiceController<EpisodePlaybackService> service;
        int starts;

        @Override protected boolean requestPlaybackService(Intent intent) {
            if (deferPlayback) pending = intent;
            else deliver(intent);
            return true;
        }

        void deliver(Intent intent) {
            if (service == null) service = Robolectric.buildService(EpisodePlaybackService.class).create();
            service.get().onStartCommand(intent,0,++starts);
        }

        @Override protected void onDestroy() {
            if (service != null) service.destroy();
            super.onDestroy();
        }

        @Override protected Transport createTransport() {
            return new Transport(url -> {
                if (url.toString().equals(FEED)) {
                    feedHits.incrementAndGet();
                    return new Connection(url, rss(SONG+SONG.replace("1.mp3","2.mp3")
                            .replace("Звук & город","Как слышат друг друга подкастеры в разных городах")));
                }
                if (url.toString().equals(TRACK)) {
                    mediaHits.incrementAndGet();
                    Connection c = new Connection(url,"Synthetic media source");
                    c.mime = "audio/mpeg";
                    return c;
                }
                if (url.getPath().equals("/offline")) throw new UnknownHostException("private URL");
                return new Connection(url, rss().replace("</rss>", ""));
            });
        }
    }

    private static void waitFor(BooleanSupplier done) throws Exception {
        for (int i=0; i<500; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(20,TimeUnit.MILLISECONDS);
            if (done.getAsBoolean()) return;
            Thread.sleep(6);
        }
        fail("Android UI condition timed out");
    }

    private static View find(View view, Predicate<View> test) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (test.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i=0;i<group.getChildCount();i++) {
                View result = find(group.getChildAt(i),test);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static View root(MainActivity a) { return a.findViewById(android.R.id.content); }
    private static View tag(MainActivity a,String description) {
        return find(root(a),v->description.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription()));
    }
    private static View dialogRoot() {
        android.app.Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        return dialog != null && dialog.isShowing() ? dialog.getWindow().getDecorView() : null;
    }
    private static View label(MainActivity a,String text) {
        View sheet = dialogRoot();
        View hit = sheet == null ? null : find(sheet,v->v instanceof TextView && v.isClickable() && text.contentEquals(((TextView)v).getText()));
        if (hit == null && sheet != null) hit = find(sheet,v->v instanceof TextView && text.contentEquals(((TextView)v).getText()));
        return hit != null ? hit : find(root(a),v->v instanceof TextView && text.contentEquals(((TextView)v).getText()));
    }
    private static EditText field(MainActivity a) {
        if (dialogRoot() == null) tap(tag(a,"Добавить подкаст"));
        View sheet = dialogRoot();
        assertNotNull("RSS bottom sheet was not displayed",sheet);
        return (EditText)find(sheet,v->v instanceof EditText);
    }
    private static void tap(View view) {
        assertNotNull("View not found",view);
        while (!view.isClickable() && view.getParent() instanceof View) view=(View)view.getParent();
        assertTrue(view.performClick());
    }

    // Synthetic UI snapshots only when deliberately requested via a local test property.
    private static void snapshot(MainActivity a, String name) throws Exception {
        String directory = System.getProperty("podcast.test.snapshots");
        if (directory == null) return;
        shadowOf(Looper.getMainLooper()).idleFor(75,TimeUnit.MILLISECONDS);
        View root = root(a);
        Bitmap bmp = Bitmap.createBitmap(root.getWidth(),root.getHeight(),Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bmp));
        try(FileOutputStream file = new FileOutputStream(new File(directory,name+".png"))) {
            assertTrue(bmp.compress(Bitmap.CompressFormat.PNG,100,file));
        }
        bmp.recycle();
    }

    @SuppressWarnings("deprecation")
    @Test @Config(sdk=28,qualifiers="w320dp-h568dp-mdpi")
    public void olderAndroidBackReturnsToSubscriptions() throws Exception {
        try(ActivityController<SampleActivity> controller = Robolectric.buildActivity(SampleActivity.class).setup()) {
            SampleActivity a = controller.get();
            waitFor(()->a.ready);
            field(a).setText(FEED);
            tap(label(a,"Добавить подкаст"));
            waitFor(()->label(a,"Выпуски")!=null);
            assertNotNull(a.channel);
            a.onBackPressed();
            assertNull(a.channel);
            assertNotNull(label(a,"Подписки"));
            assertFalse(a.isFinishing());
        }
    }

    @Test public void actualEntryRejectsInvalidLink() throws Exception {
        try(ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            waitFor(()->a.ready);
            assertNotNull(label(a,"Подписки"));
            snapshot(a,"01-empty");
            field(a).setText("http://example.org/not-a-feed");
            tap(label(a,"Добавить подкаст"));
            assertNotNull(label(a,Problem.LINK));
            assertTrue(a.library.shows.isEmpty());
            assertNull(a.getPlayer().episode);
        }
    }

    @Test public void transportErrorsHaveNoUrlAndDoNotCreateSubscriptions() throws Exception {
        try(ActivityController<SampleActivity> controller = Robolectric.buildActivity(SampleActivity.class).setup()) {
            SampleActivity a = controller.get();
            waitFor(()->a.ready);
            field(a).setText("https://example.org/offline?token=redacted");
            tap(label(a,"Добавить подкаст"));
            waitFor(()->label(a,Problem.OFFLINE)!=null);
            assertTrue(a.library.shows.isEmpty());
            field(a).setText("https://example.org/incomplete");
            tap(label(a,"Добавить подкаст"));
            waitFor(()->label(a,Problem.XML)!=null);
            assertTrue(a.library.shows.isEmpty());
            assertEquals(0,a.mediaHits.get());
        }
    }

    @Test @Config(qualifiers="w360dp-h720dp-night-mdpi")
    public void addPlayPauseSeekAndRestartDoNotAutoFetch() throws Exception {
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(600000,20));
        try(ActivityController<SampleActivity> controller = Robolectric.buildActivity(SampleActivity.class).setup()) {
            SampleActivity a = controller.get();
            waitFor(()->a.ready);
            shadowOf(a.getApplicationContext().getSystemService(AudioManager.class)).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            assertEquals(0,a.feedHits.get());
            assertEquals(0,a.mediaHits.get());
            field(a).setText(FEED);
            tap(label(a,"Добавить подкаст"));
            waitFor(()->label(a,"Выпуски")!=null);
            assertEquals(1,a.feedHits.get());
            assertEquals(2,a.library.feed.size());
            assertEquals(0,a.mediaHits.get());
            assertNull(a.getPlayer().episode);
            snapshot(a,"02-episodes");
            assertNull(tag(a,"Воспроизвести: Звук & город"));
            tap(label(a,"Звук & город"));
            assertNull(a.getPlayer().episode);
            assertEquals(0,a.mediaHits.get());
            tap(tag(a,"Воспроизвести: Звук & город"));
            waitFor(()->a.getPlayer().playing || a.getPlayer().error!=null);
            assertNull(a.getPlayer().error);
            assertEquals(1,a.mediaHits.get());
            tap(tag(a,"Назад"));
            NotificationManager notices = a.service.get().getSystemService(NotificationManager.class);
            assertEquals(1,notices.getActiveNotifications().length);
            android.service.notification.StatusBarNotification active = notices.getActiveNotifications()[0];
            assertEquals("Пауза",active.getNotification().actions[1].title.toString());
            tap(tag(a,"Пауза"));
            assertFalse(a.getPlayer().playing);
            // Reproduce a late write of the detached foreground notification.
            notices.notify(active.getId(),active.getNotification());
            assertEquals("Пауза",notices.getActiveNotifications()[0].getNotification().actions[1].title.toString());
            shadowOf(Looper.getMainLooper()).idleFor(750,TimeUnit.MILLISECONDS);
            assertEquals("Воспроизвести",notices.getActiveNotifications()[0].getNotification().actions[1].title.toString());
            snapshot(a,"03-mini");
            tap(tag(a,"Открыть плеер: Звук & город"));
            tap(tag(a,"Вперёд на 30 секунд"));
            assertEquals(30000,a.getPlayer().position,1000);
            tap(tag(a,"Назад на 15 секунд"));
            assertEquals(15000,a.getPlayer().position,1000);
            SeekBar seek=(SeekBar)tag(a,"Позиция воспроизведения");
            assertEquals(a.getPlayer().position,seek.getProgress());
            assertEquals(600000,seek.getMax());
            snapshot(a,"04-player");
            tap(tag(a,"Воспроизвести"));
            assertTrue(a.getPlayer().playing);
            tap(tag(a,"Пауза"));
            notices.cancel(active.getId());
            shadowOf(Looper.getMainLooper()).idleFor(750,TimeUnit.MILLISECONDS);
            assertEquals("Do not recreate a dismissed player",0,notices.getActiveNotifications().length);
            tap(tag(a,"Назад"));
            tap(tag(a,"Назад"));
            tap(tag(a,"Лента"));
            assertNotNull(label(a,"Звук & город"));
            snapshot(a,"05-timeline");
            tap(tag(a,"Подписки"));
            tap(tag(a,"Добавить подкаст"));
            field(a).setText(FEED);
            tap(label(a,"Добавить подкаст"));
            assertNotNull(label(a,Problem.DUPLICATE));
            assertEquals(1,a.feedHits.get());
        }
        try(ActivityController<SampleActivity> reopened = Robolectric.buildActivity(SampleActivity.class).setup()) {
            SampleActivity a = reopened.get();
            waitFor(()->a.ready);
            assertEquals(1,a.library.shows.size());
            assertNotNull(label(a,"Студия & тест"));
            assertEquals(0,a.feedHits.get());
            assertEquals(0,a.mediaHits.get());
            assertFalse(a.getPlayer().playing);
            assertEquals(15000,a.getPlayer().position,1000);
            snapshot(a,"06-reopened");
        }
    }

    @Test public void cancelledStartCannotFetchOrStartFromAStaleServiceIntent() throws Exception {
        try(ActivityController<SampleActivity> controller = Robolectric.buildActivity(SampleActivity.class).setup()) {
            SampleActivity a = controller.get();
            waitFor(()->a.ready);
            field(a).setText(FEED);
            tap(label(a,"Добавить подкаст"));
            waitFor(()->label(a,"Выпуски")!=null);
            assertNull(a.service);
            a.deferPlayback = true;
            assertNull(tag(a,"Воспроизвести: Звук & город"));
            tap(label(a,"Звук & город"));
            assertNull(a.getPlayer().episode);
            assertEquals(0,a.mediaHits.get());
            tap(tag(a,"Воспроизвести: Звук & город"));
            assertNotNull(a.pending);
            assertEquals(0,a.mediaHits.get());
            tap(tag(a,"Отменить запуск воспроизведения: Звук & город"));
            a.deliver(a.pending);
            shadowOf(Looper.getMainLooper()).idleFor(400,TimeUnit.MILLISECONDS);
            assertEquals(0,a.mediaHits.get());
            assertFalse(a.getPlayer().playing);
            assertFalse(a.getPlayer().loading);
        }
    }

    @Test public void bytesReachAndroidMediaDataSource() throws Exception {
        Transport net=new Transport(url->{
            Connection c=new Connection(url,"0123456789ABCDEF");c.mime="audio/mpeg";return c;
        });
        try(MediaDataSource s=AndroidEngine.dataSource(net.audio(TRACK))) {
            byte[] data=new byte[4];
            assertEquals(16,s.getSize());
            assertEquals(4,s.readAt(5,data,0,4));
            assertArrayEquals("5678".getBytes("UTF-8"),data);
            assertEquals(4,s.readAt(0,data,0,4));
            assertArrayEquals("0123".getBytes("UTF-8"),data);
            assertEquals(-1,s.readAt(16,data,0,4));
        }
    }
}
