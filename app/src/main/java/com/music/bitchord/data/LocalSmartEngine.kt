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

    data class ArtistSonicProfile(
        val avgBpm: Double,
        val avgEnergy: Double?,
        val avgVocals: Double,
        val minorRatio: Double,
        val analyzedCount: Int,
    )

    private data class EffectiveFeatures(
        val features: AudioFeatures,
        val isDirect: Boolean,
    )

    private data class MoodProfile(
        val keywords: List<String>,
        val minBpm: Double,
        val maxBpm: Double,
        val preferLowVocals: Boolean = false,
        val preferHighEnergy: Boolean = false,
        val preferLowEnergy: Boolean = false,
        val preferMinorKey: Boolean = false,
        val preferMajorKey: Boolean = false,
    )

    /** Extracts all unique artist credits (primary, featured, title credits) preserving order. */
    fun allArtistCreditsOf(song: Song): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>(4)
        fun addToken(raw: String) {
            LocalDailyMixStore.splitArtistCredits(raw).forEach { token ->
                val clean = token.trim()
                if (clean.isNotBlank() && seen.add(clean.lowercase(Locale.ROOT))) {
                    result.add(clean)
                }
            }
        }
        addToken(song.artist)
        song.artists.forEach { addToken(it.name) }
        TITLE_FEAT_REGEX.findAll(song.title).forEach { match ->
            match.groupValues.getOrNull(1)?.let(::addToken)
        }
        return result
    }

    private fun isMinorKey(key: String): Boolean =
        key.contains("minor", ignoreCase = true) ||
            (key.isNotBlank() && key.trim().endsWith("m", ignoreCase = true) && !key.contains("maj", ignoreCase = true))

    private fun isMajorKey(key: String): Boolean =
        key.contains("major", ignoreCase = true) ||
            (key.trim().let { KEY_INDEX.containsKey(it) && !it.endsWith("m", ignoreCase = true) })

    private fun buildArtistProfiles(
        allSongs: List<Song>,
        store: AnalysisStore,
        nowMs: Long,
    ): Map<String, ArtistSonicProfile> {
        val grouped = HashMap<String, MutableList<AudioFeatures>>()
        for (song in allSongs) {
            val f = featuresFor(store, song.videoId, nowMs) ?: continue
            if (f.bpm <= 0.0) continue
            val lead = LocalDailyMixStore.leadArtistOf(song.artist).lowercase(Locale.ROOT)
            if (lead.isNotBlank()) {
                grouped.getOrPut(lead) { ArrayList() }.add(f)
            }
        }
        return grouped.mapValues { (_, list) ->
            val avgBpm = list.map { it.bpm }.average()
            val energies = list.mapNotNull { it.meanEnergy }
            val avgEnergy = energies.takeIf { it.isNotEmpty() }?.average()
            val avgVocals = list.map { it.vocalProbability }.average()
            val keyTotal = list.count { it.key.isNotBlank() && it.keyConfidence >= 0.35 }.coerceAtLeast(1)
            val minorRatio = list.count { it.keyConfidence >= 0.35 && isMinorKey(it.key) }.toDouble() / keyTotal
            ArtistSonicProfile(
                avgBpm = avgBpm,
                avgEnergy = avgEnergy,
                avgVocals = avgVocals,
                minorRatio = minorRatio,
                analyzedCount = list.size,
            )
        }
    }

    internal suspend fun buildArtistSonicProfiles(
        context: Context,
        allSongs: List<Song>,
    ): Map<String, ArtistSonicProfile> = withContext(Dispatchers.IO) {
        if (allSongs.isEmpty()) return@withContext emptyMap()
        buildArtistProfiles(allSongs, analysisStore(context), System.currentTimeMillis())
    }

    private fun effectiveFeaturesFor(
        song: Song,
        store: AnalysisStore,
        profiles: Map<String, ArtistSonicProfile>,
        nowMs: Long,
    ): EffectiveFeatures? {
        featuresFor(store, song.videoId, nowMs)?.let { direct ->
            if (direct.bpm > 0.0 || direct.meanEnergy != null) {
                return EffectiveFeatures(direct, isDirect = true)
            }
        }
        val lead = LocalDailyMixStore.leadArtistOf(song.artist).lowercase(Locale.ROOT)
        val profile = profiles[lead] ?: return null
        val synthKey = if (profile.minorRatio >= 0.6) "A minor" else if (profile.minorRatio <= 0.3) "C major" else ""
        return EffectiveFeatures(
            features = AudioFeatures(
                bpm = profile.avgBpm,
                key = synthKey,
                keyConfidence = 0.5,
                vocalProbability = profile.avgVocals,
                headEnergy = profile.avgEnergy,
                tailEnergy = profile.avgEnergy,
                meanEnergy = profile.avgEnergy,
            ),
            isDirect = false,
        )
    }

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
            preferMajorKey = mood == TopPickMood.PARTY,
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
            preferMinorKey = mood == TopPickMood.AFTER_HOURS || mood == TopPickMood.ALONE_TIME,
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
            preferMinorKey = mood == TopPickMood.FEELING_BLUE || mood == TopPickMood.HEARTBREAK || mood == TopPickMood.SLEEP,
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
            preferMajorKey = mood == TopPickMood.MORNING || mood == TopPickMood.FEEL_GOOD || mood == TopPickMood.SUMMERTIME,
        )
    }

    /** Builds a local track queue scored for [mood], capped to [limit] tracks. */
    suspend fun buildMoodQueue(
        context: Context,
        mood: TopPickMood,
        limit: Int = 30,
        artistProfiles: Map<String, ArtistSonicProfile>? = null,
    ): List<Song> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty() || limit <= 0) return@withContext emptyList()

        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val likedIds = runCatching {
            LocalFavoritesStore.getLikedSongs(allSongs).mapTo(HashSet()) { it.videoId }
        }.getOrElse { emptySet() }
        val titleArtistStats = NormalizedTrackLookup(stats.values, TrackEntry::title, TrackEntry::artist)
        val store = analysisStore(context)
        val profile = profileFor(mood)
        val nowMs = System.currentTimeMillis()
        val rng = Random(nowMs / 60_000L + mood.ordinal)
        val sharedArtistProfiles = artistProfiles ?: buildArtistProfiles(allSongs, store, nowMs)

        var analysisHits = 0
        var inferredHits = 0
        var genreHits = 0

        val featureBySongId = HashMap<String, AudioFeatures>(allSongs.size)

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

            val eff = effectiveFeaturesFor(song, store, sharedArtistProfiles, nowMs)
            if (eff != null) {
                featureBySongId[song.videoId] = eff.features
                if (eff.isDirect) {
                    analysisHits++
                    score += scoreAnalysisForMood(eff.features, profile)
                } else {
                    inferredHits++
                    score += scoreAnalysisForMood(eff.features, profile) * 0.55
                }
            }

            if (song.videoId in likedIds) score += 8.0
            val stat = findTrackStat(stats, titleArtistStats, song)
            if (stat != null && (stat.plays > 0 || stat.ms > 30_000L)) {
                score += 5.0
            }

            song to score
        }.sortedByDescending { it.second }

        val pool = selectWithArtistCap(scored.map { it.first }, limit = minOf(allSongs.size, limit * 2), maxPerArtist = 3)
        val selected = chainFlowOrder(pool, limit, featureBySongId)
        Log.i(
            TAG,
            "LocalSmartEngine.buildMoodQueue($mood): ${selected.size}/${allSongs.size} tracks " +
                "(directDsp=$analysisHits, artistInferred=$inferredHits, genreHits=$genreHits)",
        )
        selected
    }

    /** Builds tempo, harmonic, and energy curated Explore playlists without touching network. */
    suspend fun buildSonicVibeTracks(
        context: Context,
        vibeId: String,
        limit: Int = 35,
    ): List<Song> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty() || limit <= 0) return@withContext emptyList()

        val store = analysisStore(context)
        val nowMs = System.currentTimeMillis()
        val artistProfiles = buildArtistProfiles(allSongs, store, nowMs)
        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val titleArtistStats = NormalizedTrackLookup(stats.values, TrackEntry::title, TrackEntry::artist)
        val rng = Random(nowMs / 120_000L + vibeId.hashCode())
        val featureBySongId = HashMap<String, AudioFeatures>()

        val scored = allSongs.map { song ->
            val genre = LocalMediaRepository.genreOf(song)?.lowercase(Locale.ROOT).orEmpty()
            val text = "${song.title} ${song.albumName.orEmpty()} $genre".lowercase(Locale.ROOT)
            val eff = effectiveFeaturesFor(song, store, artistProfiles, nowMs)
            val f = eff?.features
            if (f != null) featureBySongId[song.videoId] = f
            val weight = if (eff?.isDirect == true) 1.0 else 0.55

            var score = rng.nextDouble(0.0, 6.0)
            when (vibeId.lowercase(Locale.ROOT)) {
                "slow" -> {
                    if (f != null && f.bpm in 40.0..92.0) score += 32.0 * weight
                    if (f?.meanEnergy != null && f.meanEnergy <= 0.45) score += 10.0 * weight
                    if (listOf("acoustic", "ballad", "ambient", "slow", "piano", "folk", "sleep").any { text.contains(it) }) score += 18.0
                }
                "groove" -> {
                    if (f != null && f.bpm in 92.0..118.0) score += 32.0 * weight
                    if (f?.meanEnergy != null && f.meanEnergy in 0.35..0.68) score += 10.0 * weight
                    if (listOf("r&b", "rnb", "soul", "indie", "jazz", "lofi", "pop", "chill").any { text.contains(it) }) score += 16.0
                }
                "high" -> {
                    if (f != null && f.bpm >= 120.0) score += 32.0 * weight
                    if (f?.meanEnergy != null && f.meanEnergy >= 0.58) score += 12.0 * weight
                    if (listOf("dance", "hip-hop", "hip hop", "rap", "trap", "rock", "electronic", "workout", "remix").any { text.contains(it) }) score += 18.0
                }
                "latenight" -> {
                    if (f != null && f.keyConfidence >= 0.4 && isMinorKey(f.key)) score += 26.0 * weight
                    if (f?.meanEnergy != null && f.meanEnergy <= 0.55) score += 10.0 * weight
                    if (listOf("night", "late", "after", "dark", "chill", "r&b", "blues", "ambient").any { text.contains(it) }) score += 18.0
                }
                "instrumental" -> {
                    if (f != null && f.vocalProbability <= 0.35) score += 34.0 * weight
                    if (listOf("instrumental", "piano", "classical", "ambient", "score", "soundtrack", "lofi", "lo-fi").any { text.contains(it) }) score += 22.0
                }
            }
            if ((findTrackStat(stats, titleArtistStats, song)?.plays ?: 0) > 0) score += 4.0
            song to score
        }.sortedByDescending { it.second }

        val maxArtist = if (vibeId.equals("instrumental", ignoreCase = true)) 4 else 3
        val pool = selectWithArtistCap(scored.map { it.first }, limit = minOf(allSongs.size, limit * 2), maxPerArtist = maxArtist)
        chainFlowOrder(pool, limit, featureBySongId)
    }

    /** Finds other artists in the local library matching [artistName] by BPM, energy, vocals, genres, and collabs. */
    suspend fun findSimilarLocalArtists(
        context: Context,
        artistName: String,
        limit: Int = 10,
    ): List<Pair<String, List<Song>>> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext emptyList()

        val targetLower = artistName.trim().lowercase(Locale.ROOT)
        val store = analysisStore(context)
        val nowMs = System.currentTimeMillis()
        val profiles = buildArtistProfiles(allSongs, store, nowMs)

        val genresByArtist = HashMap<String, MutableSet<String>>()
        val collabPartners = HashSet<String>()
        val songsByArtist = groupByNormalizedLocalName(allSongs) {
            allArtistCreditsOf(it).firstOrNull()
        }

        for (song in allSongs) {
            val credits = allArtistCreditsOf(song)
            val hasTarget = credits.any { it.normalizedLocalNameKey() == targetLower }
            if (hasTarget) {
                credits.forEach { c ->
                    if (c.normalizedLocalNameKey() != targetLower) {
                        collabPartners.add(c.normalizedLocalNameKey())
                    }
                }
            }
            val lead = credits.firstOrNull() ?: continue
            val genre = LocalMediaRepository.genreOf(song)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
            if (genre != null) genresByArtist.getOrPut(lead.normalizedLocalNameKey()) { HashSet() }.add(genre)
        }

        val targetProfile = profiles[targetLower]
        val targetGenres = genresByArtist[targetLower].orEmpty()

        songsByArtist
            .filter { (name, songs) -> name.normalizedLocalNameKey() != targetLower && songs.size >= 2 }
            .map { (name, songs) ->
                val lower = name.normalizedLocalNameKey()
                val p = profiles[lower]
                var score = minOf(songs.size, 8) * 1.0
                if (lower in collabPartners) score += 40.0

                val theirGenres = genresByArtist[lower].orEmpty()
                if (targetGenres.isNotEmpty() && theirGenres.isNotEmpty()) {
                    val overlap = targetGenres.count { tg -> theirGenres.any { it.contains(tg) || tg.contains(it) } }
                    score += overlap * 18.0
                }
                if (targetProfile != null && p != null) {
                    val ratio = p.avgBpm / targetProfile.avgBpm
                    score += when {
                        abs(ratio - 1.0) <= 0.10 -> 28.0
                        isBpmCompatible(targetProfile.avgBpm, p.avgBpm) -> 16.0
                        else -> maxOf(-8.0, 12.0 - abs(p.avgBpm - targetProfile.avgBpm) * 0.4)
                    }
                    if (targetProfile.avgEnergy != null && p.avgEnergy != null) {
                        score += (1.0 - abs(targetProfile.avgEnergy - p.avgEnergy)).coerceAtLeast(0.0) * 18.0
                    }
                    score += (1.0 - abs(targetProfile.avgVocals - p.avgVocals)).coerceAtLeast(0.0) * 10.0
                }
                Triple(name, songs, score)
            }
            .sortedByDescending { it.third }
            .take(limit)
            .map { it.first to it.second }
    }

    private fun chainFlowOrder(
        pool: List<Song>,
        limit: Int,
        featuresMap: Map<String, AudioFeatures>,
    ): List<Song> {
        if (pool.size <= 2 || featuresMap.isEmpty()) return pool.take(limit)
        val remaining = pool.toMutableList()
        val ordered = ArrayList<Song>(minOf(limit, pool.size))
        ordered.add(remaining.removeAt(0))
        while (ordered.size < limit && remaining.isNotEmpty()) {
            val prev = ordered.last()
            val prevArtist = LocalDailyMixStore.leadArtistOf(prev.artist).lowercase(Locale.ROOT)
            val prevFeatures = featuresMap[prev.videoId]
            var bestIdx = 0
            var bestFlow = Double.NEGATIVE_INFINITY
            val inspectWindow = minOf(remaining.size, 16)
            for (i in 0 until inspectWindow) {
                val cand = remaining[i]
                var flow = -(i * 1.2)
                val candArtist = LocalDailyMixStore.leadArtistOf(cand.artist).lowercase(Locale.ROOT)
                if (prevArtist.isNotBlank() && candArtist == prevArtist) flow -= 24.0
                val candFeatures = featuresMap[cand.videoId]
                if (prevFeatures != null && candFeatures != null && prevFeatures.bpm > 0 && candFeatures.bpm > 0) {
                    val ratio = candFeatures.bpm / prevFeatures.bpm
                    flow += when {
                        abs(ratio - 1.0) <= 0.08 -> 18.0
                        isBpmCompatible(prevFeatures.bpm, candFeatures.bpm) -> 10.0
                        else -> -4.0
                    }
                    val pKey = trustedKey(prevFeatures)
                    val cKey = trustedKey(candFeatures)
                    if (pKey.isNotEmpty() && cKey.isNotEmpty() && harmonicallyCompatible(pKey, cKey)) {
                        flow += 12.0
                    }
                    if (prevFeatures.tailEnergy != null && candFeatures.headEnergy != null) {
                        flow += (1.0 - abs(prevFeatures.tailEnergy - candFeatures.headEnergy)).coerceAtLeast(0.0) * 8.0
                    }
                }
                if (flow > bestFlow) {
                    bestFlow = flow
                    bestIdx = i
                }
            }
            ordered.add(remaining.removeAt(bestIdx))
        }
        return ordered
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
        val titleArtistStats = NormalizedTrackLookup(stats.values, TrackEntry::title, TrackEntry::artist)
        val likedIds = runCatching {
            LocalFavoritesStore.getLikedSongs(allSongs).mapTo(HashSet()) { it.videoId }
        }.getOrElse { emptySet() }
        val store = analysisStore(context)
        val nowMs = System.currentTimeMillis()

        val seedMeta = buildCandidateMeta(seedSong, store, stats, titleArtistStats, likedIds, nowMs)
        val sessionAnchorGenre = (existing.takeLast(3) + seedSong)
            .distinctBy { it.videoId }
            .mapNotNull { LocalMediaRepository.genreOf(it)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key

        val remaining = candidates.mapTo(ArrayList(candidates.size)) {
            buildCandidateMeta(it, store, stats, titleArtistStats, likedIds, nowMs)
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
        titleArtistStats: NormalizedTrackLookup<TrackEntry>,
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
            stat = findTrackStat(stats, titleArtistStats, song),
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
        fun pitchClass(key: String): Int? {
            val parts = key.trim().split(Regex("\\s+"), limit = 2)
            val root = parts.firstOrNull()?.let {
                if (isMinorKey(key) && it.endsWith("m", ignoreCase = true)) it.dropLast(1) else it
            } ?: return null
            return KEY_INDEX.entries.firstOrNull { it.key.equals(root, ignoreCase = true) }?.value
        }

        val leftMinor = isMinorKey(left)
        val rightMinor = isMinorKey(right)
        val leftMajor = isMajorKey(left)
        val rightMajor = isMajorKey(right)
        if (leftMinor == leftMajor || rightMinor == rightMajor) return false

        val leftIndex = pitchClass(left) ?: return false
        val rightIndex = pitchClass(right) ?: return false
        val leftMajorEquivalent = if (leftMinor) (leftIndex + 3) % 12 else leftIndex
        val rightMajorEquivalent = if (rightMinor) (rightIndex + 3) % 12 else rightIndex
        val distance = min(
            (leftMajorEquivalent - rightMajorEquivalent + 12) % 12,
            (rightMajorEquivalent - leftMajorEquivalent + 12) % 12,
        )
        return distance == 0 || distance == 5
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
            bonus += 8.0
        }
        if (meanEnergy != null) {
            if (profile.preferHighEnergy && meanEnergy >= 0.55) bonus += 6.0
            if (profile.preferLowEnergy && meanEnergy <= 0.45) bonus += 6.0
        }
        if (features.key.isNotBlank() && features.keyConfidence >= 0.45) {
            if (profile.preferMinorKey && isMinorKey(features.key)) bonus += 9.0
            if (profile.preferMajorKey && isMajorKey(features.key)) bonus += 9.0
        }
        return bonus.coerceAtMost(36.0)
    }

    private fun isBpmCompatible(seedBpm: Double, candBpm: Double): Boolean {
        if (seedBpm <= 0.0 || candBpm <= 0.0) return false
        val ratio = candBpm / seedBpm
        return abs(ratio - 1.0) <= 0.12 ||
            abs(ratio / 0.5 - 1.0) <= 0.10 ||
            abs(ratio / 2.0 - 1.0) <= 0.10
    }

    private fun findTrackStat(
        stats: Map<String, TrackEntry>,
        titleArtistStats: NormalizedTrackLookup<TrackEntry>,
        song: Song,
    ): TrackEntry? {
        stats[song.videoId]?.let { return it }
        return titleArtistStats[song.title, song.artist]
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
