package com.music.bitchord.data.stats

import android.content.ContextWrapper
import com.music.bitchord.data.model.Song
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ListeningStatsSnapshotTest {

    @Test
    fun allTrackEntriesSnapshotCountsTheOpenMonthOnceAfterFlush() = runBlocking {
        val filesDir = Files.createTempDirectory("listening-stats-test").toFile()
        try {
            ListeningStats.init(object : ContextWrapper(null) {
                override fun getFilesDir(): File = filesDir
            })

            val song = Song(
                videoId = "local-snapshot-test",
                title = "Snapshot Test",
                artist = "",
                thumbnailUrl = null,
            )
            ListeningStats.record(song, playedMs = 67_000L, countsAsPlay = true)

            val entry = ListeningStats.allTrackEntriesSnapshot().getValue(song.videoId)

            assertEquals(1, entry.plays)
            assertEquals(67_000L, entry.ms)
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
