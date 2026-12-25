package com.music.bitchord

import com.music.bitchord.data.OfflinePlaylists
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflinePlaylistIdTest {

    @Test
    fun `generated ids are unique across a burst of creates`() {
        val ids = HashSet<String>()
        repeat(200) {
            val id = OfflinePlaylists.newPlaylistId(ids)
            assertTrue(id.startsWith("p"))
            assertFalse(id == OfflinePlaylists.LIKED_ID)
            assertTrue(ids.add(id))
        }
        assertEquals(200, ids.size)
    }

    @Test
    fun `an id already in use is not reused`() {
        val taken = OfflinePlaylists.newPlaylistId()
        val next = OfflinePlaylists.newPlaylistId(setOf(taken))
        assertFalse(taken == next)
    }
}
