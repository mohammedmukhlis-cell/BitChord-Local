package com.music.bitchord.data

import java.util.Locale

internal class NormalizedTrackLookup<T>(
    entries: Iterable<T>,
    titleOf: (T) -> String,
    artistOf: (T) -> String,
) {
    private val byTitleAndArtist = HashMap<Pair<String, String>, T>()

    init {
        entries.forEach { entry ->
            val key = key(titleOf(entry), artistOf(entry))
            if (key !in byTitleAndArtist) {
                byTitleAndArtist[key] = entry
            }
        }
    }

    operator fun get(title: String, artist: String): T? =
        byTitleAndArtist[key(title, artist)]

    private fun key(title: String, artist: String): Pair<String, String> =
        title.lowercase(Locale.ROOT) to artist.lowercase(Locale.ROOT)
}
