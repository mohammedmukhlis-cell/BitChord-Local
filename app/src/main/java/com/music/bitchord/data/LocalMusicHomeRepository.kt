package com.music.bitchord.data

import android.content.Context
import android.util.Log
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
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

        // 2. DAILY MIXES ("Daily Mixes" shelf)
        runCatching {
            val dailyMixes = LocalDailyMixStore.getDailyMixes(context)
            if (dailyMixes.isNotEmpty()) {
                val mixCards = dailyMixes.map { mix ->
                    ShelfItem(
                        title = mix.title,
                        subtitle = mix.subtitle,
                        thumbnailUrl = mix.coverArt ?: mix.songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        videoId = null,
                        browseId = "local:dailymix:${mix.id}",
                    )
                }
                shelves.add(
                    HomeShelf(
                        title = "Daily Mixes",
                        items = mixCards,
                        subtitle = "Made for you • Refreshed daily",
                    ),
                )
                dailyMixes.forEach { mix ->
                    shelfSongs[mix.title] = mix.songs
                }
                shelfSongs["Daily Mixes"] = dailyMixes.first().songs
                Log.i("BitChordLocal", "Added shelf 'Daily Mixes' with ${dailyMixes.size} mixes")
            }
        }.onFailure { Log.e("BitChordLocal", "Failed building Daily Mixes shelf", it) }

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

        // 6. MOST PLAYED (All-time top tracks)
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
            val albumsGrouped = allSongs
                .filter { !it.albumName.isNullOrBlank() }
                .groupBy { it.albumName!! }
                .filter { it.value.size >= 2 }
                .toList()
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
}
