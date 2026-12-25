package com.music.bitchord

import com.music.bitchord.data.LikeState
import com.music.bitchord.data.model.LikeStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class RestoreLikeStateTest {

    @After
    fun tearDown() {
        LikeState.clear()
    }

    @Test
    fun `seedLiked does not overwrite a song unliked earlier in the session`() {
        LikeState.set("song", LikeStatus.INDIFFERENT)
        LikeState.seedLiked(setOf("song"))
        assertEquals(LikeStatus.INDIFFERENT, LikeState.overrides.value["song"])
    }

    @Test
    fun `an explicit restore marks the song liked again`() {
        LikeState.set("song", LikeStatus.INDIFFERENT)
        LikeState.set("song", LikeStatus.LIKE)
        assertEquals(LikeStatus.LIKE, LikeState.overrides.value["song"])
    }
}
