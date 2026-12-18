package com.music.bitchord.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NormalizedTrackLookupTest {
    private data class Track(val id: String, val title: String, val artist: String)

    @Test
    fun matchesTitleAndArtistWithoutCaseSensitivity() {
        val track = Track("1", "Blue Moon", "The Artist")
        val lookup = NormalizedTrackLookup(listOf(track), Track::title, Track::artist)

        assertEquals(track, lookup["blue moon", "THE ARTIST"])
        assertNull(lookup["blue moon", "another artist"])
    }

    @Test
    fun keepsFirstEntryForDuplicateNormalizedIdentity() {
        val first = Track("1", "Blue Moon", "The Artist")
        val second = Track("2", "BLUE MOON", "THE ARTIST")
        val lookup = NormalizedTrackLookup(listOf(first, second), Track::title, Track::artist)

        assertEquals(first, lookup["blue moon", "the artist"])
    }
}
