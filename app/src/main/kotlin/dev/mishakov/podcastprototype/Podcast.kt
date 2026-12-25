// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.util.Collections

class Podcast(
    @JvmField val source: String,
    @JvmField val title: String,
    items: List<Episode>,
    @JvmField val artwork: String,
    @JvmField val description: String
) {
    constructor(source: String, title: String, items: List<Episode>, artwork: String) : this(source, title, items, artwork, "")
    // The in-place upgrade probe runs this constructor in the historical APK.
    constructor(source: String, title: String, items: List<Episode>) : this(source, title, items, "")

    /** Set only by Transport after parsing a valid RSS through exclusively permanent redirects. */
    internal var confirmedRssAlias: String? = null
        set(value) { field = value?.takeIf { it != source } }

    @JvmField val episodes: List<Episode> = Collections.unmodifiableList(ArrayList(items))

    // Identity is scoped to a feed even when two feeds point to the same file.
    class Episode @JvmOverloads constructor(
        @JvmField val source: String,
        @JvmField val show: String,
        @JvmField val title: String,
        @JvmField val audio: String,
        @JvmField val seconds: Int,
        @JvmField val published: Long,
        @JvmField val description: String,
        @JvmField val artwork: String,
        @JvmField val page: String = "",
        @JvmField val guid: String = "",
        internal val storageAudio: String = audio,
        internal val alternateAudio: List<String> = emptyList()
    ) {
        @JvmOverloads constructor(
            source: String, show: String, title: String, audio: String, seconds: Int, published: Long,
            description: String = ""
        ) : this(source, show, title, audio, seconds, published, description, "")

        internal fun anchors(): List<String> = listOf(storageAudio) + alternateAudio
        fun same(other: Episode?): Boolean = other != null && source == other.source &&
            (storageAudio == other.storageAudio || storageAudio in other.alternateAudio ||
                other.storageAudio in alternateAudio || alternateAudio.any { it in other.alternateAudio })
    }
}
