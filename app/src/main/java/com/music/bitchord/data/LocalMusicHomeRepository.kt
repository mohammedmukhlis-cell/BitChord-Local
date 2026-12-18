package com.music.bitchord.data

import android.content.Context
import android.util.Log
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import kotlin.random.Random

class LocalMusicHomeRepository(private val context: Context) {

    data class HomeFeedResult(
        val shelves: List<HomeShelf>,
        val shelfSongs: Map<String, List<Song>>,
    )

    suspend fun buildLocalHomeFeed(): HomeFeedResult = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        Log.i("BitChordLocal", "buildLocalHomeFeed: retrieved ${allSongs.size} local songs")
        if (allSongs.isEmpty()) {
            return@withContext HomeFeedResult(emptyList(), emptyMap())
        }

        val songMap = allSongs.associateBy { it.videoId }
        val shelves = mutableListOf<HomeShelf>()
        val shelfSongs = mutableMapOf<String, List<Song>>()

        // 1. RECENTLY PLAYED ("Recents" shelf)
        runCatching {
            val recentEntries = ListeningStats.getRecentlyPlayed(limit = 24)
            val recentTracks = recentEntries.mapNotNull { entry ->
                songMap[entry.id] ?: allSongs.firstOrNull { s ->
                    s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
                }
            }.distinctBy { it.videoId }

            if (recentTracks.isNotEmpty()) {
                val title = "Recents"
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = recentTracks.map { it.toShelfItem() },
                        subtitle = "Jump back in",
                    ),
                )
                shelfSongs[title] = recentTracks
                Log.i("BitChordLocal", "Added shelf 'Recents' with ${recentTracks.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Recents shelf", it) }

        // 3. DAILY STATS: "Today's Highlights"
        runCatching {
            val dailyEntries = ListeningStats.getDailyListeningTracks(limit = 20)
            val dailyTracks = dailyEntries.mapNotNull { entry ->
                val song = songMap[entry.id] ?: allSongs.firstOrNull { s ->
                    s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
                }
                song?.let { entry to it }
            }.distinctBy { it.second.videoId }

            if (dailyTracks.isNotEmpty()) {
                val title = "Today's Highlights"
                val songs = dailyTracks.map { it.second }
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = dailyTracks.map { (entry, song) ->
                            val playLabel = if (entry.plays > 0) "${entry.plays} plays today • ${song.artist}" else "Played today • ${song.artist}"
                            song.toShelfItem(overrideSubtitle = playLabel)
                        },
                        subtitle = "Daily stats • Last 24 hours",
                    ),
                )
                shelfSongs[title] = songs
                Log.i("BitChordLocal", "Added shelf 'Today's Highlights' with ${songs.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Today's Highlights shelf", it) }

        // 4. WEEKLY STATS: "This Week's Heavy Rotation"
        runCatching {
            val weeklyEntries = ListeningStats.getWeeklyListeningTracks(limit = 24)
            val weeklyTracks = weeklyEntries.mapNotNull { entry ->
                val song = songMap[entry.id] ?: allSongs.firstOrNull { s ->
                    s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
                }
                song?.let { entry to it }
            }.distinctBy { it.second.videoId }.take(20)

            if (weeklyTracks.isNotEmpty()) {
                val title = "This Week's Heavy Rotation"
                val songs = weeklyTracks.map { it.second }
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = weeklyTracks.map { (entry, song) ->
                            val playLabel = if (entry.plays > 0) "${entry.plays} plays this week • ${song.artist}" else "Played this week • ${song.artist}"
                            song.toShelfItem(overrideSubtitle = playLabel)
                        },
                        subtitle = "Weekly stats • Last 7 days",
                    ),
                )
                shelfSongs[title] = songs
                Log.i("BitChordLocal", "Added shelf 'This Week\\'s Heavy Rotation' with ${songs.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Weekly Rotation shelf", it) }

        // 5. QUICK PICKS (Smart mix of top artists + liked + random seeds)
        runCatching {
            val quickPicks = generateQuickPicks(allSongs)
            if (quickPicks.isNotEmpty()) {
                val title = "Quick picks"
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = quickPicks.map { it.toShelfItem() },
                        subtitle = "Start radio from any song",
                    ),
                )
                shelfSongs[title] = quickPicks
                Log.i("BitChordLocal", "Added shelf 'Quick picks' with ${quickPicks.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Quick picks shelf", it) }

        val speedDialOn = com.music.bitchord.data.settings.AppSettings.homeSpeedDial.value

        // 5b. SPEED DIAL (Local 3xN grid: Weekly Heavy Rotation -> All-Time Most Played -> Recents -> Likes -> Shuffled library)
        if (speedDialOn) {
            runCatching {
                val speedDialSongs = mutableListOf<Song>()
                val speedDialSeen = mutableSetOf<String>()
                fun addIfPresent(song: Song?) {
                    if (song != null && speedDialSongs.size < 18 && speedDialSeen.add(song.videoId)) {
                        speedDialSongs.add(song)
                    }
                }

                fun findMatch(id: String, title: String, artist: String): Song? =
                    songMap[id] ?: allSongs.firstOrNull { s ->
                        s.title.equals(title, ignoreCase = true) && s.artist.equals(artist, ignoreCase = true)
                    }

                ListeningStats.getWeeklyListeningTracks(limit = 18).forEach { entry ->
                    addIfPresent(findMatch(entry.id, entry.title, entry.artist))
                }
                ListeningStats.getAllTimeTopTracks(limit = 18).forEach { entry ->
                    addIfPresent(findMatch(entry.id, entry.title, entry.artist))
                }
                ListeningStats.getRecentlyPlayed(limit = 12).forEach { entry ->
                    addIfPresent(findMatch(entry.id, entry.title, entry.artist))
                }
                LocalFavoritesStore.getLikedSongs(allSongs).forEach(::addIfPresent)
                if (speedDialSongs.size < 18) {
                    val daySeed = LocalDate.now().toEpochDay()
                    allSongs.asSequence()
                        .filter { it.videoId !in speedDialSeen }
                        .toList()
                        .shuffled(Random(daySeed))
                        .forEach(::addIfPresent)
                }

                if (speedDialSongs.isNotEmpty()) {
                    val title = "Speed dial"
                    shelves.add(
                        HomeShelf(
                            title = title,
                            items = speedDialSongs.map { it.toShelfItem() },
                            subtitle = "Your heavy rotation & favorites",
                        ),
                    )
                    shelfSongs[title] = speedDialSongs
                    Log.i("BitChordLocal", "Added shelf 'Speed dial' with ${speedDialSongs.size} tracks")
                }
            }.onFailure { Log.e("BitChordLocal", "Failed building Speed dial shelf", it) }
        }

        // 6. MOST PLAYED (All-time top tracks; suppressed while Speed dial covers heavy rotation/most played)
        if (!speedDialOn) {
            runCatching {
                val topEntries = ListeningStats.getAllTimeTopTracks(limit = 20)
                val topSongs = topEntries.mapNotNull { entry ->
                    songMap[entry.id] ?: allSongs.firstOrNull { s ->
                        s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
                    }
                }.distinctBy { it.videoId }

                if (topSongs.isNotEmpty()) {
                    val title = "Most Played"
                    shelves.add(
                        HomeShelf(
                            title = title,
                            items = topSongs.map { it.toShelfItem() },
                            subtitle = "Your all-time favorites",
                        ),
                    )
                    shelfSongs[title] = topSongs
                    Log.i("BitChordLocal", "Added shelf 'Most Played' with ${topSongs.size} tracks")
                }
            }.onFailure { Log.e("BitChordLocal", "Failed building Most Played shelf", it) }
        }

        // 7. FORGOTTEN FAVORITES
        runCatching {
            val forgottenEntries = ListeningStats.getForgottenFavorites(limit = 20, notPlayedDays = 14)
            val forgottenSongs = forgottenEntries.mapNotNull { entry ->
                songMap[entry.id] ?: allSongs.firstOrNull { s ->
                    s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
                }
            }.distinctBy { it.videoId }.take(16)

            if (forgottenSongs.isNotEmpty()) {
                val title = "Forgotten favorites"
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = forgottenSongs.map { it.toShelfItem() },
                        subtitle = "Rediscover old loves",
                    ),
                )
                shelfSongs[title] = forgottenSongs
                Log.i("BitChordLocal", "Added shelf 'Forgotten favorites' with ${forgottenSongs.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Forgotten favorites shelf", it) }

        // 8. RECENTLY ADDED
        runCatching {
            val recentlyAdded = allSongs
                .filter { (it.localDateAddedSeconds ?: 0L) > 0L || (it.localDateModifiedSeconds ?: 0L) > 0L }
                .sortedByDescending { it.localDateAddedSeconds ?: it.localDateModifiedSeconds ?: 0L }
                .take(20)
            if (recentlyAdded.isNotEmpty()) {
                val title = "Recently Added"
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = recentlyAdded.map { it.toShelfItem() },
                        subtitle = "Latest additions to your library",
                    ),
                )
                shelfSongs[title] = recentlyAdded
                Log.i("BitChordLocal", "Added shelf 'Recently Added' with ${recentlyAdded.size} tracks")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Recently Added shelf", it) }

        // 9. ALBUMS (Top local albums with 2+ tracks)
        runCatching {
            val albumsGrouped = groupByNormalizedLocalName(allSongs) { it.albumName }
                .filter { it.second.size >= 2 }
                .shuffled(Random(LocalDate.now().toEpochDay()))
                .take(12)

            if (albumsGrouped.isNotEmpty()) {
                val title = "Albums"
                val albumCards = albumsGrouped.map { (albumName, songs) ->
                    val leadArtist = songs.firstOrNull()?.artist.orEmpty()
                    ShelfItem(
                        title = albumName,
                        subtitle = "$leadArtist • ${songs.size} tracks",
                        thumbnailUrl = songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "local:album:$albumName",
                    )
                }
                shelves.add(
                    HomeShelf(
                        title = title,
                        items = albumCards,
                        subtitle = "From your library",
                    ),
                )
                Log.i("BitChordLocal", "Added shelf 'Albums' with ${albumCards.size} albums")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Albums shelf", it) }

        Log.i("BitChordLocal", "buildLocalHomeFeed completed: returning ${shelves.size} shelves")
        HomeFeedResult(shelves, shelfSongs)
    }

    private suspend fun generateQuickPicks(allSongs: List<Song>): List<Song> {
        val candidates = mutableListOf<Song>()
        val seen = mutableSetOf<String>()

        val topSummary = runCatching { ListeningStats.summary(ReplayPeriod.ALL_TIME) }.getOrNull()
        val topArtists = topSummary?.artists?.take(5)?.map { it.title.lowercase() }.orEmpty()

        if (topArtists.isNotEmpty()) {
            topArtists.forEach { artistName ->
                val artistSongs = allSongs.filter { it.artist.lowercase().contains(artistName) }
                artistSongs.take(2).forEach { song ->
                    if (seen.add(song.videoId)) candidates.add(song)
                }
            }
        }

        val topTracks = runCatching { ListeningStats.getAllTimeTopTracks(10) }.getOrNull().orEmpty()
        val songMap = allSongs.associateBy { it.videoId }
        topTracks.forEach { entry ->
            val song = songMap[entry.id] ?: allSongs.firstOrNull { s ->
                s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
            }
            if (song != null && seen.add(song.videoId)) {
                candidates.add(song)
            }
        }

        val liked = LocalFavoritesStore.getLikedSongs(allSongs)
        liked.take(5).forEach { song ->
            if (seen.add(song.videoId)) candidates.add(song)
        }

        val daySeed = LocalDate.now().toEpochDay()
        val remaining = allSongs.filter { it.videoId !in seen }.shuffled(Random(daySeed))
        for (song in remaining) {
            if (candidates.size >= 20) break
            if (seen.add(song.videoId)) {
                candidates.add(song)
            }
        }

        return candidates.shuffled(Random(daySeed))
    }

    private fun Song.toShelfItem(overrideSubtitle: String? = null): ShelfItem = ShelfItem(
        title = title,
        subtitle = overrideSubtitle ?: artist,
        thumbnailUrl = thumbnailUrl,
        videoId = videoId,
        browseId = null,
    )

    suspend fun buildLocalExploreSections(): List<MoodGenreSection> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext emptyList()

        val artPool = allSongs.filter { !it.thumbnailUrl.isNullOrBlank() }
        fun coverMatching(keywords: List<String>, fallbackIndex: Int): String? {
            if (keywords.isNotEmpty()) {
                val hit = artPool.firstOrNull { song ->
                    val genre = LocalMediaRepository.genreOf(song).orEmpty().lowercase()
                    val album = song.albumName.orEmpty().lowercase()
                    val title = song.title.lowercase()
                    keywords.any { kw -> genre.contains(kw) || album.contains(kw) || title.contains(kw) }
                }
                if (hit != null) return hit.thumbnailUrl
            }
            return artPool.getOrNull(fallbackIndex % artPool.size.coerceAtLeast(1))?.thumbnailUrl
        }

        val sections = mutableListOf<MoodGenreSection>()

        val moodSpecs = listOf(
            Triple(TopPickMood.CHILL, "Chill", 0xFF5D8AA8L),
            Triple(TopPickMood.ENERGY, "Energize", 0xFFD96B43L),
            Triple(TopPickMood.FOCUS, "Focus", 0xFF4F8A6EL),
            Triple(TopPickMood.FITNESS, "Workout", 0xFFB85450L),
            Triple(TopPickMood.FEEL_GOOD, "Feel good", 0xFFC78D4EL),
            Triple(TopPickMood.PARTY, "Party", 0xFF8C63A8L),
            Triple(TopPickMood.SLEEP, "Sleep", 0xFF4A6082L),
            Triple(TopPickMood.LOVE, "Romance", 0xFFB85D7BL),
            Triple(TopPickMood.COMMUTING, "Commute", 0xFF587B8CL),
            Triple(TopPickMood.FEELING_BLUE, "Melancholy", 0xFF6B718EL),
        )
        val moodItems = moodSpecs.mapIndexed { idx, (mood, label, color) ->
            MoodGenre(
                title = label,
                browseId = "local:mood:${mood.name}",
                params = null,
                thumbnailUrl = coverMatching(mood.shelfWords + label.lowercase(), idx * 3),
                stripeColor = color,
            )
        }
        sections.add(MoodGenreSection(title = "Moods", items = moodItems))

        val genreItems = groupByNormalizedLocalName(allSongs, LocalMediaRepository::genreOf)
            .sortedByDescending { it.second.size }
            .take(16)
            .map { (genre, songs) ->
                val art = songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
                MoodGenre(
                    title = genre,
                    browseId = "local:genre:$genre",
                    params = null,
                    thumbnailUrl = art ?: artPool.firstOrNull()?.thumbnailUrl,
                )
            }
        if (genreItems.isNotEmpty()) {
            sections.add(MoodGenreSection(title = "Your Genres", items = genreItems))
        }

        val collections = buildList {
            val hiResSongs = allSongs.filter { it.isHiResLocal() }
            if (hiResSongs.isNotEmpty()) {
                add(
                    MoodGenre(
                        title = "Hi-Res & Lossless",
                        browseId = "local:explore:hires",
                        params = null,
                        thumbnailUrl = hiResSongs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        stripeColor = 0xFFC2954AL,
                    ),
                )
            }
            val favorites = LocalFavoritesStore.getLikedSongs(allSongs)
            if (favorites.isNotEmpty()) {
                add(
                    MoodGenre(
                        title = "Favorites",
                        browseId = "local:explore:favorites",
                        params = null,
                        thumbnailUrl = favorites.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        stripeColor = 0xFFB8526EL,
                    ),
                )
            }
            add(
                MoodGenre(
                    title = "Most Played",
                    browseId = "local:explore:mostplayed",
                    params = null,
                    thumbnailUrl = artPool.getOrNull(1)?.thumbnailUrl ?: artPool.firstOrNull()?.thumbnailUrl,
                    stripeColor = 0xFF5A7FB8L,
                ),
            )
            add(
                MoodGenre(
                    title = "Recently Added",
                    browseId = "local:explore:recent",
                    params = null,
                    thumbnailUrl = allSongs.maxByOrNull { it.localDateAddedSeconds ?: it.localDateModifiedSeconds ?: 0L }?.thumbnailUrl
                        ?: artPool.firstOrNull()?.thumbnailUrl,
                    stripeColor = 0xFF598D74L,
                ),
            )
        }
        if (collections.isNotEmpty()) {
            sections.add(MoodGenreSection(title = "Collections", items = collections))
        }

        val vibeItems = listOf(
            MoodGenre(
                title = "Slow & Mellow",
                browseId = "local:vibe:slow",
                params = null,
                thumbnailUrl = coverMatching(listOf("acoustic", "ballad", "slow", "ambient", "piano"), 2),
                stripeColor = 0xFF536D88L,
            ),
            MoodGenre(
                title = "Mid-Tempo Groove",
                browseId = "local:vibe:groove",
                params = null,
                thumbnailUrl = coverMatching(listOf("r&b", "soul", "indie", "jazz", "chill"), 5),
                stripeColor = 0xFF7D6B9EL,
            ),
            MoodGenre(
                title = "High Energy",
                browseId = "local:vibe:high",
                params = null,
                thumbnailUrl = coverMatching(listOf("dance", "hip-hop", "rap", "rock", "electronic"), 7),
                stripeColor = 0xFFC95C42L,
            ),
            MoodGenre(
                title = "Late-Night Minor",
                browseId = "local:vibe:latenight",
                params = null,
                thumbnailUrl = coverMatching(listOf("night", "late", "after", "r&b", "dark"), 11),
                stripeColor = 0xFF434C6BL,
            ),
            MoodGenre(
                title = "Instrumental & Focus",
                browseId = "local:vibe:instrumental",
                params = null,
                thumbnailUrl = coverMatching(listOf("instrumental", "piano", "classical", "ambient", "score"), 13),
                stripeColor = 0xFF4A7C64L,
            ),
        )
        sections.add(MoodGenreSection(title = "By Tempo & Vibe", items = vibeItems))

        sections
    }

    suspend fun buildLocalExploreShelves(browseId: String): HomeFeedResult = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext HomeFeedResult(emptyList(), emptyMap())

        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val shelves = mutableListOf<HomeShelf>()
        val shelfSongs = mutableMapOf<String, List<Song>>()

        fun addCollectionShelves(trackShelfTitle: String, tracks: List<Song>, subtitle: String) {
            if (tracks.isEmpty()) return
            shelves.add(
                HomeShelf(
                    title = trackShelfTitle,
                    items = tracks.map { it.toShelfItem() },
                    subtitle = subtitle,
                ),
            )
            shelfSongs[trackShelfTitle] = tracks

            val albums = groupByNormalizedLocalName(tracks) { it.albumName }
                .sortedByDescending { it.second.size }
                .take(12)
                .map { (album, albumSongs) ->
                    ShelfItem(
                        title = album,
                        subtitle = "${LocalDailyMixStore.leadArtistOf(albumSongs.first().artist).ifBlank { albumSongs.first().artist }} • ${albumSongs.size} tracks",
                        thumbnailUrl = albumSongs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "local:album:$album",
                    )
                }
            if (albums.isNotEmpty()) {
                shelves.add(HomeShelf(title = "Albums", items = albums))
            }

            val artists = groupByNormalizedLocalName(tracks) { LocalDailyMixStore.leadArtistOf(it.artist) }
                .sortedByDescending { it.second.size }
                .take(12)
                .map { (artist, artistSongs) ->
                    ShelfItem(
                        title = artist,
                        subtitle = "${artistSongs.size} tracks",
                        thumbnailUrl = artistSongs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "local:artist:$artist",
                    )
                }
            if (artists.isNotEmpty()) {
                shelves.add(HomeShelf(title = "Artists", items = artists))
            }
        }

        when {
            browseId.startsWith("local:vibe:") -> {
                val vibeId = browseId.removePrefix("local:vibe:")
                val tracks = LocalSmartEngine.buildSonicVibeTracks(context, vibeId, limit = 35)
                val shelfLabel = when (vibeId) {
                    "slow" -> "Slow & Mellow"
                    "groove" -> "Mid-Tempo Groove"
                    "high" -> "High Energy"
                    "latenight" -> "Late-Night Minor"
                    "instrumental" -> "Instrumental & Focus"
                    else -> "Tempo Mix"
                }
                addCollectionShelves(shelfLabel, tracks, "${tracks.size} tempo & mood matched tracks")
            }
            browseId.startsWith("local:mood:") -> {
                val moodName = browseId.removePrefix("local:mood:")
                val mood = TopPickMood.entries.firstOrNull { it.name == moodName } ?: TopPickMood.FEEL_GOOD
                val tracks = LocalSmartEngine.buildMoodQueue(context, mood, limit = 30)
                addCollectionShelves("Mood Mix", tracks, "${tracks.size} matching tracks")
            }
            browseId.startsWith("local:genre:") -> {
                val genre = browseId.removePrefix("local:genre:")
                val tracks = allSongs
                    .filter { LocalMediaRepository.genreOf(it)?.normalizedLocalNameKey() == genre.normalizedLocalNameKey() }
                    .sortedWith(compareByDescending<Song> { stats[it.videoId]?.plays ?: 0 }.thenBy { it.title })
                addCollectionShelves("Top $genre Tracks", tracks.take(30), "${tracks.size} tracks in $genre")
            }
            browseId == "local:explore:hires" -> {
                val tracks = allSongs
                    .filter { it.isHiResLocal() }
                    .sortedWith(compareByDescending<Song> { stats[it.videoId]?.plays ?: 0 }.thenBy { it.title })
                addCollectionShelves("Hi-Res & Lossless", tracks, "${tracks.size} lossless files")
            }
            browseId == "local:explore:favorites" -> {
                val tracks = LocalFavoritesStore.getLikedSongs(allSongs)
                addCollectionShelves("Favorites", tracks, "${tracks.size} liked tracks")
            }
            browseId == "local:explore:mostplayed" -> {
                val tracks = mostPlayedLocalSongs(allSongs).ifEmpty { allSongs.take(25) }
                addCollectionShelves("Most Played", tracks, "Your all-time top tracks")
            }
            browseId == "local:explore:recent" -> {
                val tracks = allSongs
                    .sortedByDescending { it.localDateAddedSeconds ?: it.localDateModifiedSeconds ?: 0L }
                    .take(30)
                addCollectionShelves("Recently Added", tracks, "Latest files on your device")
            }
        }

        HomeFeedResult(shelves, shelfSongs)
    }

    suspend fun buildLocalMixes(): List<KeyedMix> = withContext(Dispatchers.IO) {
        val allSongs = LocalMediaRepository.getLocalMusic(context)
        if (allSongs.isEmpty()) return@withContext emptyList()

        val songMap = allSongs.associateBy { it.videoId }
        val mixes = mutableListOf<KeyedMix>()

        val weeklyTop = ListeningStats.getWeeklyListeningTracks(limit = 10).mapNotNull { e ->
            songMap[e.id] ?: allSongs.firstOrNull { it.title.equals(e.title, ignoreCase = true) && it.artist.equals(e.artist, ignoreCase = true) }
        }
        val mostPlayed = mostPlayedLocalSongs(allSongs)
        val forgotten = ListeningStats.getForgottenFavorites(limit = 16, notPlayedDays = 14).mapNotNull { e ->
            songMap[e.id] ?: allSongs.firstOrNull { it.title.equals(e.title, ignoreCase = true) && it.artist.equals(e.artist, ignoreCase = true) }
        }
        val recentAdded = allSongs.sortedByDescending { it.localDateAddedSeconds ?: it.localDateModifiedSeconds ?: 0L }

        val supermixLead = (weeklyTop + mostPlayed + allSongs).firstOrNull { !it.thumbnailUrl.isNullOrBlank() }
        mixes.add(
            KeyedMix(
                item = ShelfItem(
                    title = "Heavy Rotation Mix",
                    subtitle = "Your weekly heavy rotation",
                    thumbnailUrl = supermixLead?.thumbnailUrl,
                    videoId = null,
                    browseId = "local:heavyrotation",
                ),
                englishTitle = "My Supermix",
            ),
        )
        mixes.add(
            KeyedMix(
                item = ShelfItem(
                    title = "Most Played Mix",
                    subtitle = "All-time device favorites",
                    thumbnailUrl = (mostPlayed + allSongs).firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                    videoId = null,
                    browseId = "local:explore:mostplayed",
                ),
                englishTitle = "Replay Mix",
            ),
        )
        mixes.add(
            KeyedMix(
                item = ShelfItem(
                    title = "Forgotten & Gems",
                    subtitle = "Tracks you haven't spun lately",
                    thumbnailUrl = (forgotten + allSongs.shuffled(Random(LocalDate.now().toEpochDay()))).firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                    videoId = null,
                    browseId = "local:explore:discover",
                ),
                englishTitle = "Discover Mix",
            ),
        )
        mixes.add(
            KeyedMix(
                item = ShelfItem(
                    title = "Recently Added Mix",
                    subtitle = "Newest music in your library",
                    thumbnailUrl = recentAdded.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                    videoId = null,
                    browseId = "local:explore:recent",
                ),
                englishTitle = "Archive Mix",
            ),
        )

        val moodStations = listOf(
            TopPickMood.CHILL to "Chill Supermix",
            TopPickMood.FOCUS to "Focus Supermix",
            TopPickMood.FITNESS to "Workout Supermix",
            TopPickMood.FEEL_GOOD to "Feel Good Supermix",
        )
        moodStations.forEach { (mood, title) ->
            val moodQueue = LocalSmartEngine.buildMoodQueue(context, mood, limit = 12)
            if (moodQueue.isNotEmpty()) {
                mixes.add(
                    KeyedMix(
                        item = ShelfItem(
                            title = title,
                            subtitle = moodQueue.take(3).map { it.artist }.distinct().joinToString(", "),
                            thumbnailUrl = moodQueue.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                            videoId = null,
                            browseId = "local:mood-station:${mood.name}",
                        ),
                        englishTitle = title,
                    ),
                )
            }
        }

        val dailyMixes = LocalDailyMixStore.getDailyMixes(context)
        dailyMixes.forEach { mix ->
            mixes.add(
                KeyedMix(
                    item = ShelfItem(
                        title = mix.title,
                        subtitle = mix.subtitle,
                        thumbnailUrl = mix.coverArt ?: mix.songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "local:dailymix:${mix.id}",
                    ),
                    englishTitle = mix.title,
                ),
            )
        }

        val stats = runCatching { ListeningStats.allTrackEntriesSnapshot() }.getOrElse { emptyMap() }
        val topArtists = groupByNormalizedLocalName(allSongs) { LocalDailyMixStore.leadArtistOf(it.artist) }
            .filter { it.second.size >= 2 }
            .sortedByDescending { (_, artistSongs) ->
                artistSongs.sumOf { (stats[it.videoId]?.plays ?: 0) } * 10 + artistSongs.size
            }
            .take(6)

        topArtists.forEach { (artist, artistSongs) ->
            val art = artistSongs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            mixes.add(
                KeyedMix(
                    item = ShelfItem(
                        title = "$artist Radio",
                        subtitle = "${artistSongs.size} library tracks + similar",
                        thumbnailUrl = art,
                        videoId = null,
                        browseId = "local:artist-radio:$artist",
                    ),
                    englishTitle = "$artist Radio",
                ),
            )
        }

        mixes
    }

    private suspend fun mostPlayedLocalSongs(allSongs: List<Song>): List<Song> {
        val songMap = allSongs.associateBy { it.videoId }
        return ListeningStats.getAllTimeTopTracks(limit = 30).mapNotNull { entry ->
            songMap[entry.id] ?: allSongs.firstOrNull { s ->
                s.title.equals(entry.title, ignoreCase = true) && s.artist.equals(entry.artist, ignoreCase = true)
            }
        }.distinctBy { it.videoId }
    }

    private fun Song.isHiResLocal(): Boolean {
        val probe = (localPath ?: localUri ?: "").lowercase()
        return probe.endsWith(".flac") || probe.endsWith(".dsf") || probe.endsWith(".dff") || probe.endsWith(".alac") || probe.endsWith(".wav")
    }
}

internal fun String.normalizedLocalNameKey(): String = trim().lowercase(Locale.ROOT)

internal fun <T> groupByNormalizedLocalName(
    items: Iterable<T>,
    nameOf: (T) -> String?,
): List<Pair<String, List<T>>> {
    val groups = linkedMapOf<String, MutableList<Pair<String, T>>>()
    items.forEach { item ->
        val label = nameOf(item)?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
        groups.getOrPut(label.normalizedLocalNameKey()) { mutableListOf() }.add(label to item)
    }
    return groups.values.map { entries ->
        val displayName = entries.groupingBy { it.first }.eachCount().entries.maxByOrNull { it.value }!!.key
        displayName to entries.map { it.second }
    }
}
