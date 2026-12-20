package com.music.bitchord

import com.music.bitchord.data.settings.SongSort
import com.music.bitchord.data.settings.decodeDetailSongSorts
import com.music.bitchord.data.settings.decodePinnedPlaylists
import com.music.bitchord.data.settings.encodeDetailSongSorts
import com.music.bitchord.data.settings.encodePinnedPlaylists
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalSettingSerializationTest {

    @Test
    fun detailSongSorts_roundTripKeysWithDelimiters() {
        val sorts = mapOf(
            "local:artist:AC/DC, Inc.=Live" to SongSort.DATE_ADDED_DESC,
            "local:album:Rock, Pop=Vol. 2" to SongSort.TRACK_NUMBER,
        )

        assertEquals(sorts, decodeDetailSongSorts(encodeDetailSongSorts(sorts)))
    }

    @Test
    fun detailSongSorts_readsLegacyDelimitedValues() {
        assertEquals(
            mapOf("local:album:Rock" to SongSort.TITLE_ASC),
            decodeDetailSongSorts("local:album:Rock=TITLE_ASC"),
        )
    }

    @Test
    fun pinnedPlaylists_roundTripValuesWithCommasAndEquals() {
        val values = listOf("local:playlist:one,two=three", "playlist:four")

        assertEquals(values, decodePinnedPlaylists(encodePinnedPlaylists(values)))
    }

    @Test
    fun pinnedPlaylists_readsLegacyDelimitedValues() {
        assertEquals(listOf("local:playlist:one", "playlist:two"), decodePinnedPlaylists("local:playlist:one,playlist:two"))
    }
}
