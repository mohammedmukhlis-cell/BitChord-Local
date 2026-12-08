package com.music.bitchord.data

import android.content.Context
import android.util.Log
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.TrackEntry
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import com.music.bitchord.playback.smart.AnalysisStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

/**
 * On-device ranking engine for mood placards and offline AutoPlay queues.
 *
 * Combines MediaStore genre/path hints, stored AutoMix DSP analysis (BPM,
 * harmonic key, energy curve, vocal probability), and listening history without
 * touching the network.
 */
object LocalSmartEngine {

    private const val TAG = "BitChordLocal"
    private const val THIRTY_MINUTES_MS = 30L * 60L * 1000L
    private const val MISSING_FEATURE_TTL_MS = 60_000L

    private val TITLE_FEAT_REGEX = Regex(
        """(?:\(|\[)\s*(?:feat\.?|ft\.?|featuring|with)\s+([^\)\]]+)(?:\)|\])""",
        RegexOption.IGNORE_CASE,
    )
    private val KEY_INDEX = mapOf(
        "C" to 0, "C♯" to 1, "D♭" to 1, "C#" to 1, "Db" to 1,
        "D" to 2, "D♯" to 3, "E♭" to 3, "D#" to 3, "Eb" to 3,
        "E" to 4, "F" to 5, "F♯" to 6, "G♭" to 6, "F#" to 6, "Gb" to 6,
        "G" to 7, "G♯" to 8, "A♭" to 8, "G#" to 8, "Ab" to 8,
        "A" to 9, "A♯" to 10, "B♭" to 10, "A#" to 10, "Bb" to 10, "B" to 11,
    )

    @Volatile
    private var analysisStoreInstance: Pair<String, AnalysisStore>? = null

    private fun analysisStore(context: Context): AnalysisStore {
        val dir = context.filesDir
        val path = dir.absolutePath
        analysisStoreInstance?.takeIf { it.first == path }?.second?.let { return it }
        return synchronized(this) {
            analysisStoreInstance?.takeIf { it.first == path }?.second ?: run {
                val created = AnalysisStore { dir }
                analysisStoreInstance = path to created
                created
            }
        }
    }

    private data class AudioFeatures(
        val bpm: Double,
        val key: String,
        val keyConfidence: Double,
        val vocalProbability: Double,
        val headEnergy: Double?,
        val tailEnergy: Double?,
        val meanEnergy: Double?,
    )

    private val featureCache = ConcurrentHashMap<String, AudioFeatures>()
    private val missingCache = ConcurrentHashMap<String, Long>()

    private fun featuresFor(store: AnalysisStore, videoId: String, nowMs: Long): AudioFeatures? {
        featureCache[videoId]?.let { return it }
        val missedAt = missingCache[videoId]
        if (missedAt != null && nowMs - missedAt < MISSING_FEATURE_TTL_MS) return null
        val analysis = store.load(videoId)?.takeIf { it.isUsable }
        if (analysis == null) {
            missingCache[videoId] = nowMs
            return null
        }
        missingCache.remove(videoId)
        val curve = analysis.energyCurve
        val slice = (curve.size / 5).coerceAtLeast(1)
        return AudioFeatures(
            bpm = analysis.bpm,
            key = analysis.key,
            keyConfidence = analysis.keyConfidence,
            vocalProbability = analysis.vocalProbability,
            headEnergy = curve.takeIf { it.isNotEmpty() }?.take(slice)?.map { it.energy }?.average(),
            tailEnergy = curve.takeIf { it.isNotEmpty() }?.takeLast(slice)?.map { it.energy }?.average(),
            meanEnergy = curve.takeIf { it.isNotEmpty() }?.map { it.energy }?.average(),
        ).also { featureCache[videoId] = it }
    }

    private data class MoodProfile(
        val keywords: List<String>,
        val minBpm: Double,
        val maxBpm: Double,
        val preferLowVocals: Boolean = false,
        val preferHighEnergy: Boolean = false,
        val preferLowEnergy: Boolean = false,
    )

    private data class CandidateMeta(
        val song: Song,
        val primaryArtist: String,
        val artistTokens: Set<String>,
        val genre: String?,
        val folder: String?,
        val album: String?,
        val features: AudioFeatures?,
        val stat: TrackEntry?,
        val liked: Boolean,
    )

    private fun profileFor(mood: TopPickMood): MoodProfile = when (mood) {
        TopPickMood.ENERGY,
        TopPickMood.FITNESS,
        TopPickMood.MOTIVATION,
        TopPickMood.PARTY,
        TopPickMood.SPORTS,
        TopPickMood.GAMING,
        TopPickMood.WEEKEND,
        TopPickMood.OUTDOORS,
        -> MoodProfile(
            keywords = listOf(
                "hip-hop", "hip hop", "rap", "trap", "edm", "electronic",
                "dance", "house", "rock", "metal", "punk", "pop", "drill",
                "afrobeat", "phonk", "hype", "workout", "remix", "rage", "afro",
            ),
            minBpm = 115.0,
            maxBpm = 200.0,
            preferHighEnergy = true,
        )

        TopPickMood.CHILL,
        TopPickMood.AFTER_HOURS,
        TopPickMood.EVENING,
        TopPickMood.HOME,
        TopPickMood.EATING_COOKING,
        TopPickMood.LOVE,
        TopPickMood.ALONE_TIME,
        -> MoodProfile(
            keywords = listOf(
                "r&b", "rnb", "soul", "jazz", "indie", "alt", "acoustic",
                "lofi", "lo-fi", "chill", "neo-soul", "bedroom", "reggae",
                "ambient", "night", "late", "blues", "art pop", "alt z", "afrofuturism",
            ),
            minBpm = 72.0,
            maxBpm = 118.0,
        )

        TopPickMood.SLEEP,
        TopPickMood.RELAX,
        TopPickMood.WELLBEING,
        TopPickMood.FEELING_BLUE,
        TopPickMood.HEARTBREAK,
        -> MoodProfile(
            keywords = listOf(
                "acoustic", "ambient", "folk", "ballad", "piano", "classical",
                "indie", "slow", "sad", "chill", "dream", "sleep", "calm",
                "new age", "cinematic", "blues",
            ),
            minBpm = 45.0,
            maxBpm = 105.0,
            preferLowEnergy = true,
        )

        TopPickMood.FOCUS,
        TopPickMood.WORK,
        -> MoodProfile(
            keywords = listOf(
                "instrumental", "classical", "ambient", "lofi", "lo-fi",
                "electronic", "soundtrack", "jazz", "study", "piano", "score",
                "new age", "cinematic",
            ),
            minBpm = 80.0,
            maxBpm = 125.0,
            preferLowVocals = true,
        )

        TopPickMood.MORNING,
        TopPickMood.FEEL_GOOD,
        TopPickMood.SUMMERTIME,
        TopPickMood.COMMUTING,
        TopPickMood.SOCIAL,
        TopPickMood.HOLIDAY,
        -> MoodProfile(
            keywords = listOf(
                "pop", "indie", "afrobeat", "dance", "funk", "soul",
                "r&b", "reggae", "hip-hop", "happy", "summer", "upbeat",
                "uk pop", "art pop", "afro",
            ),
            minBpm = 98.0,
            maxBpm = 136.0,
        )
    }

    /** Builds a local track queue scored for [mood], capped to [limit] tracks. */
    suspend fun buildMoodQueue(
        context: Context,
        mood: TopPickMood,
        limit: Int = 30,
    ): List<Song> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty() || limit <= 0) return@withContext emptyList()

        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val likedIds = runCatching {
            LocalFavoritesStore.getLikedSongs(allSongs).mapTo(HashSet()) { it.videoId }
        }.getOrElse { emptySet() }
        val store = analysisStore(context)
        val profile = profileFor(mood)
        val nowMs = System.currentTimeMillis()
        val rng = Random(nowMs / 60_000L + mood.ordinal)

        var analysisHits = 0
        var genreHits = 0

        val scored = allSongs.map { song ->
            var score = rng.nextDouble(0.0, 10.0)

            val genre = LocalMediaRepository.genreOf(song)?.lowercase(Locale.ROOT).orEmpty()
            val folderName = song.localPath?.let { File(it).parentFile?.name }?.lowercase(Locale.ROOT).orEmpty()
            val album = song.albumName?.lowercase(Locale.ROOT).orEmpty()
            val title = song.title.lowercase(Locale.ROOT)
            val haystack = "$genre $folderName $album $title"

            if (genre.isNotBlank() && profile.keywords.any { genre.contains(it) }) {
                score += 26.0
                genreHits++
            } else if (profile.keywords.any { haystack.contains(it) }) {
                score += 14.0
            }

            val features = featuresFor(store, song.videoId, nowMs)
            if (features != null) {
                analysisHits++
                score += scoreAnalysisForMood(features, profile)
            }

            if (song.videoId in likedIds) score += 8.0
            val stat = findTrackStat(stats, song)
            if (stat != null && (stat.plays > 0 || stat.ms > 30_000L)) {
                score += 5.0
            }

            song to score
        }.sortedByDescending { it.second }

        val selected = selectWithArtistCap(scored.map { it.first }, limit = limit, maxPerArtist = 3)
        Log.i(
            TAG,
            "LocalSmartEngine.buildMoodQueue($mood): ${selected.size}/${allSongs.size} tracks " +
                "(analysisHits=$analysisHits, genreHits=$genreHits)",
        )
        selected
    }

    /**
     * Builds an offline AutoPlay continuation batch seeded by [seedSong],
     * chaining tracks sequentially for smooth BPM, harmonic key, and energy flow.
     */
    suspend fun buildLocalAutoplayQueue(
        context: Context,
        existing: List<Song>,
        seedSong: Song,
        limit: Int = 10,
    ): List<Song> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext emptyList()

        val candidates = selectCandidatesWithWrapAround(allSongs, existing, seedSong)
        if (candidates.isEmpty()) return@withContext emptyList()

        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val likedIds = runCatching {
            LocalFavoritesStore.getLikedSongs(allSongs).mapTo(HashSet()) { it.videoId }
        }.getOrElse { emptySet() }
        val store = analysisStore(context)
        val nowMs = System.currentTimeMillis()

        val seedMeta = buildCandidateMeta(seedSong, store, stats, likedIds, nowMs)
        val sessionAnchorGenre = (existing.takeLast(3) + seedSong)
            .distinctBy { it.videoId }
            .mapNotNull { LocalMediaRepository.genreOf(it)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key

        val remaining = candidates.mapTo(ArrayList(candidates.size)) {
            buildCandidateMeta(it, store, stats, likedIds, nowMs)
        }
        val rng = Random(nowMs / 10_000L + seedSong.videoId.hashCode())

        val picked = ArrayList<CandidateMeta>(minOf(limit, remaining.size))
        val artistBatchCounts = HashMap<String, Int>()
        var prevMeta = seedMeta
        var twoBackArtist: String? = null

        val steps = minOf(limit, remaining.size)
        for (step in 0 until steps) {
            val uncappedAvailable = remaining.any { cand ->
                cand.primaryArtist.isBlank() || (artistBatchCounts[cand.primaryArtist] ?: 0) < 2
            }

            var chosen: CandidateMeta? = null
            var bestScore = Double.NEGATIVE_INFINITY
            for (cand in remaining) {
                if (uncappedAvailable &&
                    cand.primaryArtist.isNotBlank() &&
                    (artistBatchCounts[cand.primaryArtist] ?: 0) >= 2
                ) {
                    continue
                }
                val score = scoreSequentialCandidate(
                    cand = cand,
                    prevMeta = prevMeta,
                    seedMeta = seedMeta,
                    twoBackArtist = twoBackArtist,
                    sessionAnchorGenre = sessionAnchorGenre,
                    nowMs = nowMs,
                    jitter = rng.nextDouble(0.0, 14.0),
                )
                if (score > bestScore) {
                    bestScore = score
                    chosen = cand
                }
            }
            val pickedMeta = chosen ?: break
            picked.add(pickedMeta)
            remaining.remove(pickedMeta)
            if (pickedMeta.primaryArtist.isNotBlank()) {
                artistBatchCounts[pickedMeta.primaryArtist] =
                    (artistBatchCounts[pickedMeta.primaryArtist] ?: 0) + 1
            }
            twoBackArtist = prevMeta.primaryArtist.takeIf { it.isNotBlank() }
            prevMeta = pickedMeta
        }

        val result = picked.map {
            it.song.copy(
                radioName = seedSong.radioName,
                playbackSource = seedSong.playbackSource,
                playbackSourceType = seedSong.playbackSourceType,
                playbackSourceId = seedSong.playbackSourceId,
            ).asQueueEntry(QueueTier.AUTOPLAY)
        }
        val analyzedHits = picked.count { it.features != null }
        val preview = picked.take(3).joinToString(" -> ") { meta ->
            val bpmLabel = meta.features?.bpm?.takeIf { it > 0 }?.toInt()?.let { " (${it}bpm)" }.orEmpty()
            "${meta.song.title}$bpmLabel"
        }
        Log.i(
            TAG,
            "LocalSmartEngine.buildLocalAutoplayQueue(seed='${seedSong.title}'): " +
                "queued=${result.size}, analyzedHits=$analyzedHits, preview=[$preview]",
        )
        result
    }

    private fun selectCandidatesWithWrapAround(
        allSongs: List<Song>,
        existing: List<Song>,
        seedSong: Song,
    ): List<Song> {
        fun filterExcluding(excluded: List<Song>): List<Song> {
            val excludedIds = excluded.mapTo(HashSet()) { it.videoId }
            val excludedKeys = excluded.mapTo(HashSet()) { it.normalizedKey() }
            excludedIds.add(seedSong.videoId)
            excludedKeys.add(seedSong.normalizedKey())
            return allSongs.filter { song ->
                song.videoId !in excludedIds && song.normalizedKey() !in excludedKeys
            }
        }

        val strict = filterExcluding(existing)
        if (strict.isNotEmpty()) return strict

        val recentTail = existing.takeLast(minOf(existing.size, 8))
        val relaxed = filterExcluding(recentTail)
        if (relaxed.isNotEmpty()) return relaxed

        return filterExcluding(emptyList())
    }

    private fun buildCandidateMeta(
        song: Song,
        store: AnalysisStore,
        stats: Map<String, TrackEntry>,
        likedIds: Set<String>,
        nowMs: Long,
    ): CandidateMeta {
        val primaryArtist = LocalDailyMixStore.leadArtistOf(song.artist).lowercase(Locale.ROOT)
        val tokens = HashSet<String>()
        LocalDailyMixStore.splitArtistCredits(song.artist).forEach {
            tokens.add(it.lowercase(Locale.ROOT))
        }
        song.artists.forEach { ref ->
            LocalDailyMixStore.splitArtistCredits(ref.name).forEach {
                tokens.add(it.lowercase(Locale.ROOT))
            }
        }
        TITLE_FEAT_REGEX.findAll(song.title).forEach { match ->
            match.groupValues.getOrNull(1)
                ?.let(LocalDailyMixStore::splitArtistCredits)
                ?.forEach { tokens.add(it.lowercase(Locale.ROOT)) }
        }

        return CandidateMeta(
            song = song,
            primaryArtist = primaryArtist,
            artistTokens = tokens,
            genre = LocalMediaRepository.genreOf(song)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() },
            folder = song.localPath?.let { File(it).parent },
            album = song.albumName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() },
            features = featuresFor(store, song.videoId, nowMs),
            stat = findTrackStat(stats, song),
            liked = song.videoId in likedIds,
        )
    }

    private fun scoreSequentialCandidate(
        cand: CandidateMeta,
        prevMeta: CandidateMeta,
        seedMeta: CandidateMeta,
        twoBackArtist: String?,
        sessionAnchorGenre: String?,
        nowMs: Long,
        jitter: Double,
    ): Double {
        var score = jitter

        if (cand.primaryArtist.isNotEmpty()) {
            when {
                cand.primaryArtist == prevMeta.primaryArtist -> score -= 35.0
                cand.primaryArtist == twoBackArtist -> score -= 12.0
                cand.primaryArtist == seedMeta.primaryArtist -> score += 18.0
            }
        }

        val sharedCollab = cand.primaryArtist != prevMeta.primaryArtist && (
            cand.artistTokens.any { it in prevMeta.artistTokens } ||
                cand.artistTokens.any { it in seedMeta.artistTokens }
            )
        if (sharedCollab) score += 28.0

        if (prevMeta.genre != null && cand.genre == prevMeta.genre) {
            score += 24.0
        }
        if (sessionAnchorGenre != null && cand.genre == sessionAnchorGenre) {
            score += 12.0
        }
        if ((prevMeta.folder != null && cand.folder == prevMeta.folder) ||
            (seedMeta.folder != null && cand.folder == seedMeta.folder)
        ) {
            score += 16.0
        }

        val prevFeatures = prevMeta.features
        val candFeatures = cand.features
        if (prevFeatures != null && prevFeatures.bpm > 0.0 && candFeatures != null && candFeatures.bpm > 0.0) {
            val ratio = candFeatures.bpm / prevFeatures.bpm
            score += when {
                abs(ratio - 1.0) <= 0.08 -> 30.0
                isBpmCompatible(prevFeatures.bpm, candFeatures.bpm) -> 18.0
                abs(ratio - 1.0) > 0.25 -> -8.0
                else -> 0.0
            }
        }

        val prevKey = trustedKey(prevFeatures)
        val candKey = trustedKey(candFeatures)
        if (prevKey.isNotEmpty() && candKey.isNotEmpty()) {
            score += if (harmonicallyCompatible(prevKey, candKey)) 22.0 else -10.0
        }

        if (prevFeatures?.tailEnergy != null && candFeatures?.headEnergy != null) {
            val diff = abs(prevFeatures.tailEnergy - candFeatures.headEnergy)
            score += when {
                diff <= 0.15 -> 14.0
                diff <= 0.30 -> 6.0
                diff >= 0.55 -> -8.0
                else -> 0.0
            }
        }

        if (candFeatures != null) score += 6.0
        if (prevMeta.album != null && cand.album == prevMeta.album) score -= 6.0

        if (cand.liked || (cand.stat != null && (cand.stat.plays > 0 || cand.stat.ms > 30_000L))) {
            score += 8.0
        }
        if (cand.stat != null && cand.stat.last > nowMs - THIRTY_MINUTES_MS) {
            score -= 22.0
        }

        return score
    }

    private fun trustedKey(features: AudioFeatures?): String =
        if (features == null || features.key.isBlank() || features.keyConfidence < 0.25) "" else features.key

    private fun harmonicallyCompatible(left: String, right: String): Boolean {
        val partsL = left.trim().split(' ')
        val partsR = right.trim().split(' ')
        val leftIndex = KEY_INDEX[partsL.firstOrNull()] ?: return false
        val rightIndex = KEY_INDEX[partsR.firstOrNull()] ?: return false
        val leftMode = partsL.getOrNull(1)
        val rightMode = partsR.getOrNull(1)
        val distance = min((leftIndex - rightIndex + 12) % 12, (rightIndex - leftIndex + 12) % 12)
        if (leftMode != null && rightMode != null && leftMode != rightMode) return distance <= 1
        return distance <= 2 || distance == 5
    }

    private fun scoreAnalysisForMood(features: AudioFeatures, profile: MoodProfile): Double {
        var bonus = 0.0
        val bpm = features.bpm
        if (bpm in profile.minBpm..profile.maxBpm) {
            bonus += 20.0
        } else {
            val dist = if (bpm < profile.minBpm) profile.minBpm - bpm else bpm - profile.maxBpm
            if (dist <= 15.0) bonus += 8.0
        }

        val meanEnergy = features.meanEnergy
        if (profile.preferLowVocals && features.vocalProbability in 0.0..0.35) {
            bonus += 6.0
        }
        if (meanEnergy != null) {
            if (profile.preferHighEnergy && meanEnergy >= 0.55) bonus += 5.0
            if (profile.preferLowEnergy && meanEnergy <= 0.45) bonus += 5.0
        }
        return bonus.coerceAtMost(30.0)
    }

    private fun isBpmCompatible(seedBpm: Double, candBpm: Double): Boolean {
        if (seedBpm <= 0.0 || candBpm <= 0.0) return false
        val ratio = candBpm / seedBpm
        return abs(ratio - 1.0) <= 0.12 ||
            abs(ratio / 0.5 - 1.0) <= 0.10 ||
            abs(ratio / 2.0 - 1.0) <= 0.10
    }

    private fun findTrackStat(stats: Map<String, TrackEntry>, song: Song): TrackEntry? {
        stats[song.videoId]?.let { return it }
        return stats.values.firstOrNull { entry ->
            entry.title.equals(song.title, ignoreCase = true) &&
                entry.artist.equals(song.artist, ignoreCase = true)
        }
    }

    private fun selectWithArtistCap(
        ranked: List<Song>,
        limit: Int,
        maxPerArtist: Int,
    ): List<Song> {
        val chosen = ArrayList<Song>(minOf(limit, ranked.size))
        val overflow = ArrayList<Song>()
        val artistCounts = HashMap<String, Int>()

        for (song in ranked) {
            if (chosen.size >= limit) break
            val key = LocalDailyMixStore.leadArtistOf(song.artist).lowercase(Locale.ROOT)
            val count = artistCounts[key] ?: 0
            if (count < maxPerArtist || key.isBlank()) {
                chosen.add(song)
                artistCounts[key] = count + 1
            } else {
                overflow.add(song)
            }
        }
        for (song in overflow) {
            if (chosen.size >= limit) break
            chosen.add(song)
        }
        return chosen
    }

    private fun Song.normalizedKey(): String =
        "${title.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"
}
