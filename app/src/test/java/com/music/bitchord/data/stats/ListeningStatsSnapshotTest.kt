package com.music.bitchord.data.stats

import android.content.ContextWrapper
import com.music.bitchord.data.model.Song
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test
    fun forDaysSumsOnlyTheRequestedWindowAndCopiesDayStats() {
        val entry = TrackEntry(
            id = "window-test",
            ms = 90_000L,
            plays = 3,
            days = mutableMapOf(
                "2026-03-01" to DayStats(ms = 20_000L, plays = 1),
                "2026-03-03" to DayStats(ms = 30_000L, plays = 1),
                "2026-03-10" to DayStats(ms = 40_000L, plays = 1),
            ),
        )

        val window = entry.forDays(LocalDate.parse("2026-03-02"), LocalDate.parse("2026-03-09"))

        assertNotNull(window)
        assertEquals(30_000L, window?.ms)
        assertEquals(1, window?.plays)
        entry.days.getValue("2026-03-03").ms = 1L
        assertEquals(30_000L, window?.days?.getValue("2026-03-03")?.ms)
    }

    @Test
    fun forDaysReturnsNullForAnEmptyWindow() {
        val entry = TrackEntry(
            id = "empty-window-test",
            days = mutableMapOf("2026-03-01" to DayStats(ms = 20_000L, plays = 1)),
        )

        assertEquals(null, entry.forDays(LocalDate.parse("2026-03-02"), LocalDate.parse("2026-03-09")))
    }
}
