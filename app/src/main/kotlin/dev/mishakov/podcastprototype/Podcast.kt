// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.util.Collections

class Podcast(@JvmField val source: String, @JvmField val title: String, items: List<Episode>) {
    @JvmField val episodes: List<Episode> = Collections.unmodifiableList(ArrayList(items))

    // Identity is scoped to a feed even when two feeds point to the same file.
    class Episode(
        @JvmField val source: String,
        @JvmField val show: String,
        @JvmField val title: String,
        @JvmField val audio: String,
        @JvmField val seconds: Int,
        @JvmField val published: Long
    ) {
        fun same(other: Episode?): Boolean = other != null && source == other.source && audio == other.audio
    }
}
