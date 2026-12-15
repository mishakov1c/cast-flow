// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Private, no-backup, device-only data. All access is serialized off the UI thread. */
final class Library extends SQLiteOpenHelper {
    private static final String DB = "subscriptions.db";

    static final class State {
        final Map<String, Podcast> shows = new LinkedHashMap<>();
        final List<Podcast.Episode> feed = new ArrayList<>();
        final Map<Podcast.Episode, Integer> positions = new LinkedHashMap<>();
        Podcast.Episode last;
        int position(Podcast.Episode episode) {
            for (Map.Entry<Podcast.Episode,Integer> e : positions.entrySet())
                if (e.getKey().same(episode)) return e.getValue();
            return 0;
        }
    }

    Library(Context context) {
        super(context.getApplicationContext(), new File(context.getNoBackupFilesDir(), DB).getAbsolutePath(), null, 1);
    }

    @Override public void onConfigure(SQLiteDatabase db) { db.setForeignKeyConstraintsEnabled(true); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE podcasts(url TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)");
        db.execSQL("CREATE TABLE episodes(channel TEXT NOT NULL REFERENCES podcasts(url) ON DELETE CASCADE,"
                + " audio TEXT NOT NULL, name TEXT NOT NULL, seconds INTEGER NOT NULL, published INTEGER NOT NULL,"
                + " lastMs INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(channel, audio))");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
        throw new IllegalStateException("Unsupported library version");
    }

    State load() {
        SQLiteDatabase db = getReadableDatabase();
        State result = new State();
        long latest = 0;
        try (Cursor channels = db.rawQuery("SELECT url,name FROM podcasts ORDER BY rowid DESC", null)) {
            while (channels.moveToNext()) {
                String url = channels.getString(0), title = channels.getString(1);
                ArrayList<Podcast.Episode> entries = new ArrayList<>();
                try (Cursor episodes = db.rawQuery("SELECT name,audio,seconds,published,lastMs,touched FROM episodes "
                        + "WHERE channel=? ORDER BY rowid", new String[]{url})) {
                    while (episodes.moveToNext()) {
                        Podcast.Episode e = new Podcast.Episode(url, title, episodes.getString(0), episodes.getString(1),
                                episodes.getInt(2), episodes.getLong(3));
                        entries.add(e);
                        if (episodes.getInt(4) > 0) result.positions.put(e, episodes.getInt(4));
                        if (episodes.getLong(5) > latest) {
                            latest = episodes.getLong(5);
                            result.last = e;
                        }
                    }
                }
                result.shows.put(url, new Podcast(url, title, entries));
                result.feed.addAll(entries);
            }
        }
        result.feed.sort((a, b) -> Long.compare(b.published, a.published));
        return result;
    }

    void save(Podcast show, boolean refresh) throws Problem {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Map<String, long[]> previous = new LinkedHashMap<>();
            String[] where = new String[]{show.source};
            try (Cursor c = db.rawQuery("SELECT audio,lastMs,touched FROM episodes WHERE channel=?", where)) {
                while (c.moveToNext()) previous.put(c.getString(0), new long[]{c.getLong(1), c.getLong(2)});
            }
            if (!previous.isEmpty() && !refresh) throw new Problem(Problem.DUPLICATE);
            if (previous.isEmpty() && refresh) throw new Problem("Подписка больше не доступна.");
            if (show.episodes.isEmpty()) throw new Problem(Problem.EMPTY);
            ContentValues row = new ContentValues();
            row.put("name", show.title);
            if (refresh) {
                db.update("podcasts", row, "url=?", where);
                db.delete("episodes", "channel=?", where);
            } else {
                row.put("url", show.source);
                db.insertOrThrow("podcasts", null, row);
            }
            for (Podcast.Episode episode : show.episodes) {
                row.clear();
                row.put("channel", show.source);
                row.put("name", episode.title);
                row.put("published", episode.published);
                row.put("seconds", episode.seconds);
                row.put("audio", episode.audio);
                long[] progress = previous.get(episode.audio);
                if (progress != null) {
                    row.put("lastMs", progress[0]);
                    row.put("touched", progress[1]);
                }
                db.insertOrThrow("episodes", null, row);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void position(Podcast.Episode episode, int positionMs) {
        ContentValues values = new ContentValues();
        values.put("lastMs", Math.max(0, positionMs));
        values.put("touched", System.currentTimeMillis());
        getWritableDatabase().update("episodes", values, "channel=? AND audio=?",
                new String[]{episode.source, episode.audio});
    }

    void remove(String source) {
        getWritableDatabase().delete("podcasts", "url=?", new String[]{source});
    }
}
