package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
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
    private const val CACHE_VERSION = 4
    private val SINGLE_ARTIST_EXCEPTIONS = setOf(
        "ac/dc",
        "tyler, the creator",
        "the army/ the navy",
    )
    private val CREDIT_SPLIT = Regex(
        """\s*,\s*|\s*;\s*|\s*/\s*|\s+&\s+|\s+[x×]\s+|\s+(?:feat\.?|ft\.?|featuring|with)\s+""",
        RegexOption.IGNORE_CASE,
    )

    @Volatile private var cachedMixes: List<DailyMix>? = null
    @Volatile private var cachedEpochDay: Long = -1L
    @Volatile private var cacheFile: File? = null
    @Volatile private var diskCacheFile: File? = null
    private val generationMutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheGeneration = AtomicLong()
    private val cacheLock = Any()

    /** Splits an artist credit string into individual normalized artist names. */
    fun splitArtistCredits(rawArtist: String): List<String> {
        val trimmed = rawArtist.trim()
        if (trimmed.isBlank() || trimmed == "<unknown>" || trimmed.equals("Unknown Artist", ignoreCase = true)) {
            return emptyList()
        }
        if (trimmed.lowercase(Locale.ROOT) in SINGLE_ARTIST_EXCEPTIONS) {
            return listOf(trimmed)
        }
        return trimmed.split(CREDIT_SPLIT)
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "<unknown>" && !it.equals("Unknown Artist", ignoreCase = true) }
    }

    /** Extracts the normalized lead artist from a track's artist credit string. */
    fun leadArtistOf(rawArtist: String): String = splitArtistCredits(rawArtist).firstOrNull().orEmpty()

    fun invalidateCache() {
        val generation = synchronized(cacheLock) {
            val next = cacheGeneration.incrementAndGet()
            cachedMixes = null
            cachedEpochDay = -1L
            cacheFile = null
            next
        }
        // Disk delete stays off the caller and under the same mutex as reads,
        // and only removes a file written before this invalidation.
        ioScope.launch {
            generationMutex.withLock {
                val file = diskCacheFile ?: return@withLock
                if (!file.exists()) return@withLock
                val stored = runCatching { JSONObject(file.readText()).optLong("generation", 0L) }.getOrDefault(0L)
                if (stored < generation && !file.delete()) {
                    DebugLog.w("BitChord", "Could not delete the stale daily mix cache")
                }
            }
        }
    }

    suspend fun getDailyMixes(context: Context): List<DailyMix> = withContext(Dispatchers.IO) {
        generationMutex.withLock {
        val generation = cacheGeneration.get()
        val today = LocalDate.now().toEpochDay()
        cachedMixes?.takeIf { cachedEpochDay == today }?.let { return@withLock it }

        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withLock emptyList()

        // 1. Try reading disk cache for instant (<5ms) cold-start hydration
        val file = File(context.filesDir, FILE_NAME).also {
            cacheFile = it
            diskCacheFile = it
        }
        if (file.exists()) {
            val restored = runCatching {
                val json = JSONObject(file.readText())
                val version = json.optInt("version", 1)
                val epochDay = json.optLong("epochDay", -1L)
                val storedGeneration = json.optLong("generation", 0L)
                if (version == CACHE_VERSION && epochDay == today && storedGeneration == generation) {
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
                val published = synchronized(cacheLock) {
                    if (generation != cacheGeneration.get()) false else {
                        cachedMixes = restored
                        cachedEpochDay = today
                        true
                    }
                }
                if (published) return@withLock restored
            }
        }

        // 2. Generate new daily mixes based on user's play history and library
        val topSummary = runCatching { ListeningStats.summary(ReplayPeriod.ALL_TIME) }.getOrNull()
        val topArtistsFromStats = topSummary?.artists
            ?.map { leadArtistOf(it.title).lowercase(Locale.ROOT) }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        // Group local songs by normalized case-insensitive lead artist
        val artistSongMap = mutableMapOf<String, MutableList<Song>>()
        val artistDisplayMap = mutableMapOf<String, String>()
        allSongs.forEach { song ->
            val lead = leadArtistOf(song.artist)
            if (lead.isNotBlank()) {
                val key = lead.lowercase(Locale.ROOT)
                artistSongMap.getOrPut(key) { mutableListOf() }.add(song)
                artistDisplayMap.putIfAbsent(key, lead)
            }
        }

        // Rank artists: presence in ListeningStats first, then library count
        val rankedArtists = artistSongMap.keys.sortedWith(
            compareBy<String> { artistKey ->
                val statIndex = topArtistsFromStats.indexOfFirst {
                    it.contains(artistKey) || artistKey.contains(it)
                }
                if (statIndex >= 0) statIndex else 1000 + (1000 - (artistSongMap[artistKey]?.size ?: 0))
            }
        )
        val rankedArtistIndex = rankedArtists.withIndex().associate { it.value to it.index }

        // Precompute dominant genre & parent folder per artist for vibe clustering
        val artistGenreMap = artistSongMap.mapValues { (_, songs) ->
            songs.mapNotNull { LocalMediaRepository.genreOf(it)?.lowercase(Locale.ROOT)?.trim()?.takeIf(String::isNotBlank) }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        }
        val artistFolderMap = artistSongMap.mapValues { (_, songs) ->
            songs.mapNotNull { s -> s.localPath?.let { File(it).parent } }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        }

        val mixes = mutableListOf<DailyMix>()
        val usedSongIds = mutableSetOf<String>()
        val usedArtists = mutableSetOf<String>()
        val numMixes = minOf(6, (rankedArtists.size / 2).coerceAtLeast(1)).coerceAtMost(rankedArtists.size.coerceAtLeast(1))

        for (mixIndex in 1..numMixes) {
            val anchorArtist = rankedArtists.firstOrNull { it !in usedArtists } ?: break
            usedArtists.add(anchorArtist)
            val anchorGenre = artistGenreMap[anchorArtist]
            val anchorFolder = artistFolderMap[anchorArtist]

            val seed = today * 7919L + mixIndex * 31L
            val rng = Random(seed)

            val mixSongs = mutableListOf<Song>()
            val mixArtists = LinkedHashSet<String>()
            val mixArtistKeys = LinkedHashSet<String>()

            fun addMixSong(song: Song): Boolean {
                if (!usedSongIds.add(song.videoId)) return false
                mixSongs.add(song)
                val lead = leadArtistOf(song.artist).ifBlank { song.artist.trim() }
                val key = lead.lowercase(Locale.ROOT)
                if (key.isNotBlank() && key != "<unknown>" && mixArtistKeys.add(key)) {
                    mixArtists.add(artistDisplayMap[key] ?: lead)
                }
                return true
            }

            // 1. Add songs from anchor artist
            val anchorSongs = artistSongMap[anchorArtist].orEmpty().shuffled(rng)
            anchorSongs.take(8).forEach { addMixSong(it) }

            // 2. Add songs from related unused artists, scored by genre + folder affinity
            val futureReserve = (numMixes - mixIndex).coerceAtLeast(0)
            val relatedCandidates = rankedArtists
                .filter { it !in usedArtists }
                .sortedWith(
                    compareByDescending<String> { cand ->
                        var affinity = 0
                        if (anchorGenre != null && artistGenreMap[cand] == anchorGenre) affinity += 3
                        if (anchorFolder != null && artistFolderMap[cand] == anchorFolder) affinity += 2
                        affinity
                    }.thenBy { cand ->
                        rankedArtistIndex.getValue(cand)
                    }
                )
            for (rel in relatedCandidates) {
                if (mixSongs.size >= 25) break
                val remainingUnused = rankedArtists.size - usedArtists.size
                if (mixSongs.size >= 10 && remainingUnused <= futureReserve) break

                val relSongs = artistSongMap[rel].orEmpty().shuffled(rng)
                var addedFromRel = 0
                relSongs.take(5).forEach { s ->
                    if (mixSongs.size < 25 && addMixSong(s)) {
                        addedFromRel++
                    }
                }
                if (addedFromRel > 0) {
                    usedArtists.add(rel)
                }
            }

            // 3. Filler from remaining library only if mix is still thin
            if (mixSongs.size < 12) {
                val filler = allSongs.filter { it.videoId !in usedSongIds }.shuffled(rng)
                for (s in filler) {
                    if (mixSongs.size >= 18) break
                    addMixSong(s)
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

        // Persist to disk for instant load on subsequent launches.
        if (generation != cacheGeneration.get()) return@withLock mixes
        runCatching {
            val root = JSONObject()
            root.put("version", CACHE_VERSION)
            root.put("epochDay", today)
            root.put("generation", generation)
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
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(root.toString())
            if (!temporary.renameTo(file)) throw IOException("Could not atomically replace ${file.name}")
        }.onFailure { DebugLog.w("BitChord", "Could not write daily mix cache: ${it.message}") }

        val published = synchronized(cacheLock) {
            if (generation != cacheGeneration.get()) false else {
                cachedMixes = mixes
                cachedEpochDay = today
                true
            }
        }
        if (!published) file.delete()
        mixes
        }
    }

    suspend fun getDailyMix(context: Context, id: Int): DailyMix? {
        return getDailyMixes(context).firstOrNull { it.id == id }
    }
}
