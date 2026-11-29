package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import kotlin.random.Random

data class DailyMix(
    val id: Int,
    val title: String,
    val subtitle: String,
    val songs: List<Song>,
    val coverArt: String?,
)

object LocalDailyMixStore {
    private const val FILE_NAME = "daily_mixes.json"
    @Volatile private var cachedMixes: List<DailyMix>? = null
    @Volatile private var cachedEpochDay: Long = -1L

    suspend fun getDailyMixes(context: Context): List<DailyMix> = withContext(Dispatchers.IO) {
        val today = LocalDate.now().toEpochDay()
        cachedMixes?.takeIf { cachedEpochDay == today }?.let { return@withContext it }

        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext emptyList()

        // 1. Try reading disk cache for instant (<5ms) cold-start hydration
        val file = File(context.filesDir, FILE_NAME)
        if (file.exists()) {
            val restored = runCatching {
                val json = JSONObject(file.readText())
                val epochDay = json.optLong("epochDay", -1L)
                if (epochDay == today) {
                    val songMap = allSongs.associateBy { it.videoId }
                    val mixesArray = json.optJSONArray("mixes") ?: JSONArray()
                    val result = mutableListOf<DailyMix>()
                    for (i in 0 until mixesArray.length()) {
                        val obj = mixesArray.getJSONObject(i)
                        val id = obj.optInt("id", i + 1)
                        val title = obj.optString("title", "Daily Mix $id")
                        val subtitle = obj.optString("subtitle", "")
                        val coverArt = obj.optString("coverArt").takeIf { it.isNotBlank() }
                        val idsArray = obj.optJSONArray("songIds") ?: JSONArray()
                        val mixSongs = mutableListOf<Song>()
                        for (j in 0 until idsArray.length()) {
                            songMap[idsArray.optString(j)]?.let { mixSongs.add(it) }
                        }
                        if (mixSongs.isNotEmpty()) {
                            result.add(DailyMix(id, title, subtitle, mixSongs, coverArt))
                        }
                    }
                    result.takeIf { it.isNotEmpty() }
                } else null
            }.getOrNull()

            if (restored != null) {
                cachedMixes = restored
                cachedEpochDay = today
                return@withContext restored
            }
        }

        // 2. Generate new daily mixes based on user's play history and library
        val topSummary = runCatching { ListeningStats.summary(ReplayPeriod.ALL_TIME) }.getOrNull()
        val topArtistsFromStats = topSummary?.artists?.map { it.title.lowercase().trim() }?.filter { it.isNotBlank() }.orEmpty()

        // Group local songs by normalized artist
        val artistSongMap = mutableMapOf<String, MutableList<Song>>()
        allSongs.forEach { song ->
            val cleanArtist = song.artist.trim()
            if (cleanArtist.isNotBlank() && cleanArtist != "<unknown>") {
                artistSongMap.getOrPut(cleanArtist) { mutableListOf() }.add(song)
            }
        }

        // Rank artists: presence in ListeningStats first, then library count
        val rankedArtists = artistSongMap.keys.sortedWith(
            compareBy<String> { artist ->
                val statIndex = topArtistsFromStats.indexOfFirst { it.contains(artist.lowercase()) || artist.lowercase().contains(it) }
                if (statIndex >= 0) statIndex else 1000 + (1000 - (artistSongMap[artist]?.size ?: 0))
            }
        )

        val mixes = mutableListOf<DailyMix>()
        val usedSongIds = mutableSetOf<String>()
        val numMixes = minOf(6, (rankedArtists.size + 1) / 2).coerceAtLeast(1)

        for (mixIndex in 1..numMixes) {
            val anchorArtist = rankedArtists.getOrNull(mixIndex - 1) ?: break
            val seed = today * 7919L + mixIndex * 31L
            val rng = Random(seed)

            val mixSongs = mutableListOf<Song>()
            val mixArtists = LinkedHashSet<String>()

            // 1. Add songs from anchor artist
            val anchorSongs = artistSongMap[anchorArtist].orEmpty().shuffled(rng)
            anchorSongs.take(8).forEach { song ->
                if (usedSongIds.add(song.videoId)) {
                    mixSongs.add(song)
                    mixArtists.add(song.artist)
                }
            }

            // 2. Add songs from related artists
            val relatedCandidates = rankedArtists.filter { it != anchorArtist && it !in mixArtists }
            for (rel in relatedCandidates) {
                if (mixSongs.size >= 25) break
                val relSongs = artistSongMap[rel].orEmpty().shuffled(rng)
                relSongs.take(4).forEach { s ->
                    if (mixSongs.size < 25 && usedSongIds.add(s.videoId)) {
                        mixSongs.add(s)
                        mixArtists.add(s.artist)
                    }
                }
            }

            // 3. Filler from library if needed
            if (mixSongs.size < 15) {
                val filler = allSongs.filter { it.videoId !in usedSongIds }.shuffled(rng)
                for (s in filler) {
                    if (mixSongs.size >= 20) break
                    if (usedSongIds.add(s.videoId)) {
                        mixSongs.add(s)
                        mixArtists.add(s.artist)
                    }
                }
            }

            if (mixSongs.isNotEmpty()) {
                val artistSubtitle = mixArtists.take(3).joinToString(", ") + if (mixArtists.size > 3) ", and more" else ""
                val coverArt = mixSongs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
                mixes.add(
                    DailyMix(
                        id = mixIndex,
                        title = "Daily Mix $mixIndex",
                        subtitle = artistSubtitle,
                        songs = mixSongs.shuffled(rng),
                        coverArt = coverArt,
                    )
                )
            }
        }

        // Persist to disk for instant load on subsequent launches
        runCatching {
            val root = JSONObject()
            root.put("epochDay", today)
            val array = JSONArray()
            mixes.forEach { mix ->
                val obj = JSONObject()
                obj.put("id", mix.id)
                obj.put("title", mix.title)
                obj.put("subtitle", mix.subtitle)
                obj.put("coverArt", mix.coverArt.orEmpty())
                val songIds = JSONArray()
                mix.songs.forEach { songIds.put(it.videoId) }
                obj.put("songIds", songIds)
                array.put(obj)
            }
            root.put("mixes", array)
            file.writeText(root.toString())
        }

        cachedMixes = mixes
        cachedEpochDay = today
        mixes
    }

    suspend fun getDailyMix(context: Context, id: Int): DailyMix? {
        return getDailyMixes(context).firstOrNull { it.id == id }
    }
}
