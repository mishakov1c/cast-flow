// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/** The launcher entry point. User actions are the only source of network work. */
public class MainActivity extends Activity implements Playback.Listener {
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
    private final ExecutorService requests = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicInteger operation = new AtomicInteger();
    private Future<?> download;
    private Library store;
    private Transport transport;
    private AndroidEngine engine;
    private Screen screen;
    private boolean destroyed, visible, saving;
    private boolean progressWarning;
    private final BroadcastReceiver unplugged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) player.pause();
        }
    };
    Library.State library = new Library.State();
    Playback player;
    String channel;
    boolean ready, timeline, adding, expanded, fetching;

    Transport createTransport() { return new Transport(); }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        Design design = new Design(this);
        FrameLayout surface = new FrameLayout(this);
        surface.setBackgroundColor(design.bg);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            surface.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets edges = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
                return insets;
            });
        }
        LinearLayout shell = design.box(false);
        surface.addView(shell, new FrameLayout.LayoutParams(Design.ALL, Design.ALL, Gravity.CENTER_HORIZONTAL));
        shell.addOnLayoutChangeListener((view, left, top, right, bottom, l, t, r, b) -> {
            int side = Math.max(0, (right - left - design.dp(680)) / 2);
            if (view.getPaddingLeft() != side) view.setPadding(side, 0, side, 0);
        });
        setContentView(surface);
        if (!design.dark && Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController bars = getWindow().getInsetsController();
            int flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
            if (bars != null) bars.setSystemBarsAppearance(flags, flags);
        } else if (!design.dark && Build.VERSION.SDK_INT >= 27) {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else if (Build.VERSION.SDK_INT == 26) {
            getWindow().setNavigationBarColor(android.graphics.Color.BLACK);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        store = new Library(this);
        transport = createTransport();
        engine = new AndroidEngine(transport);
        player = new Playback(engine, AndroidEngine.focus(this, () -> player.pause()), this);
        screen = new Screen(this, shell, design);
        screen.loading();
        DISK.execute(() -> {
            try {
                Library.State current = store.load();
                post(() -> {
                    ready = true;
                    library = current;
                    // Restore the last selection and position, not play state.
                    if (current.last != null) player.select(current.last, current.position(current.last));
                    screen.show(0);
                });
            } catch (RuntimeException e) {
                post(() -> screen.storageError(this::recreate));
            }
        });
    }

    private void post(Runnable action) { ui.post(() -> { if (!destroyed) action.run(); }); }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(unplugged, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(unplugged, filter);
    }

    @Override protected void onStop() {
        visible = false;
        unregisterReceiver(unplugged);
        player.stop();
        changed(true);
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        cancel();
        engine.shutdown();
        requests.shutdownNow();
        DISK.execute(store::close);
        super.onDestroy();
    }

    // API 26–32 still dispatches this legacy entry point. API 33+ uses the
    // platform OnBackInvokedDispatcher registered in onCreate, not this method.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) goBack();
        else super.onBackPressed();
    }

    void goBack() {
        if (saving) return;
        if (fetching) { cancel(); screen.busy(false); return; }
        if (expanded) { expanded = false; screen.restore(); return; }
        if (adding) { adding = false; dismissKeyboard(); screen.restore(); return; }
        if (channel != null) { channel = null; screen.restore(); return; }
        if (timeline) { section(false); return; }
        finish();
    }

    private void dismissKeyboard() {
        View view = getCurrentFocus();
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null && view != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(),0);
    }

    void section(boolean feed) {
        if (!ready || fetching || saving) return;
        dismissKeyboard();
        timeline = feed;
        expanded = adding = false;
        channel = null;
        screen.reset();
    }

    void details(Podcast show) {
        if (fetching || saving) return;
        screen.remember();
        channel = show.source;
        screen.show(0);
    }

    void addScreen() {
        if (fetching || saving) return;
        screen.remember();
        adding = true;
        screen.show(0);
    }

    void fullPlayer() {
        if (player.episode == null || fetching || saving) return;
        dismissKeyboard();
        screen.remember();
        expanded = true;
        screen.show(0);
    }

    void request(String value, boolean refresh) {
        if (saving) return;
        if (fetching) { cancel(); screen.busy(false); return; }
        final String address;
        try { address = Link.https(value); }
        catch (Problem e) { screen.warning(e.getMessage()); return; }
        if (!refresh && library.shows.containsKey(address)) {
            screen.warning(Problem.DUPLICATE);
            return;
        }
        dismissKeyboard();
        int id = operation.incrementAndGet();
        fetching = true;
        screen.busy(true);
        download = requests.submit(() -> {
            try {
                Podcast next = transport.feed(address);
                post(() -> {
                    if (operation.get() != id) return;
                    saving = true;
                    DISK.execute(() -> {
                        try {
                            store.save(next, refresh);
                            Library.State updated = store.load();
                            post(() -> {
                                saving = fetching = false;
                                library = updated;
                                adding = false;
                                channel = address;
                                screen.reset();
                                if (refresh) toast("Выпуски обновлены");
                            });
                        } catch (IOException | RuntimeException e) {
                            failure(id, Problem.message(e, Problem.DB));
                        }
                    });
                });
            } catch (IOException | RuntimeException e) {
                failure(id, Problem.message(e, Problem.OFFLINE));
            }
        });
    }

    private void failure(int id, String message) {
        post(() -> {
            if (operation.get() != id) return;
            saving = fetching = false;
            screen.busy(false);
            screen.warning(message);
        });
    }

    private void cancel() {
        operation.incrementAndGet();
        if (download != null) download.cancel(true);
        fetching = false;
    }

    void unsubscribe(Podcast show) {
        if (fetching || saving) return;
        new AlertDialog.Builder(this).setTitle("Удалить подписку?")
                .setMessage("«" + show.title + "» и позиции прослушивания исчезнут с этого устройства.")
                .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (dialog, button) -> {
                    saving = true;
                    if (player.episode != null && player.episode.source.equals(show.source)) player.select(null,0);
                    DISK.execute(() -> {
                        try {
                            store.remove(show.source);
                            Library.State next = store.load();
                            post(() -> {
                                library = next;
                                saving = false;
                                section(false);
                            });
                        } catch (RuntimeException e) {
                            post(() -> { saving = false; screen.warning("Не удалось удалить подписку."); });
                        }
                    });
                }).show();
    }

    void play(Podcast.Episode episode) {
        if (!visible || saving) return;
        if (!episode.same(player.episode)) player.select(episode, library.position(episode));
        player.toggle();
    }

    @Override public void changed(boolean structural) { if (!destroyed) screen.bindPlayer(structural); }

    @Override public void save(Podcast.Episode episode, int ms) {
        library.positions.entrySet().removeIf(entry -> entry.getKey().same(episode));
        if (ms > 0) library.positions.put(episode, ms);
        DISK.execute(() -> {
            try { store.position(episode, ms); }
            catch (RuntimeException e) {
                post(() -> {
                    if (!progressWarning) toast("Не удалось сохранить позицию.");
                    progressWarning = true;
                });
            }
        });
    }

    private void toast(String message) {
        if (visible) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
