// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class Podcast {
    final String source, title;
    final List<Episode> episodes;

    Podcast(String source, String title, List<Episode> items) {
        this.source = source;
        this.title = title;
        episodes = Collections.unmodifiableList(new ArrayList<>(items));
    }

    static final class Episode {
        final String source, show, title, audio;
        final int seconds;
        final long published;

        Episode(String source, String show, String title, String audio, int seconds, long published) {
            this.source = source;
            this.show = show;
            this.title = title;
            this.audio = audio;
            this.seconds = seconds;
            this.published = published;
        }

        boolean same(Episode other) {
            return other != null && source.equals(other.source) && audio.equals(other.audio);
        }
    }
}
