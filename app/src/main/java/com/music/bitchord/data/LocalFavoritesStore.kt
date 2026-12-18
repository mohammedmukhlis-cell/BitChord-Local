package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

object LocalFavoritesStore {
    private const val PREF_NAME = "bitchord_local_favorites"
    private const val KEY_FAVORITES = "favorites_json"

    private lateinit var prefs: SharedPreferences
    private val _likedSongIds = MutableStateFlow<Set<String>>(emptySet())
    val likedSongIds = _likedSongIds.asStateFlow()

    private val favoritesMap = LinkedHashMap<String, Long>()

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        load()
        LikeState.seedLiked(favoritesMap.keys)
    }

    private fun load() {
        if (!this::prefs.isInitialized) return
        val raw = prefs.getString(KEY_FAVORITES, null) ?: return
        runCatching {
            val json = JSONObject(raw)
            favoritesMap.clear()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                favoritesMap[key] = json.optLong(key, 0L)
            }
            _likedSongIds.value = favoritesMap.keys.toSet()
        }
    }

    fun isLiked(videoId: String): Boolean = videoId in favoritesMap

    fun toggleLike(videoId: String): Boolean {
        return if (isLiked(videoId)) {
            setLiked(videoId, false)
            false
        } else {
            setLiked(videoId, true)
            true
        }
    }

    fun setLiked(videoId: String, liked: Boolean) {
        if (liked) {
            favoritesMap[videoId] = System.currentTimeMillis()
            LikeState.set(videoId, LikeStatus.LIKE)
        } else {
            favoritesMap.remove(videoId)
            LikeState.set(videoId, LikeStatus.INDIFFERENT)
        }
        _likedSongIds.value = favoritesMap.keys.toSet()
        persist()
    }

    fun getLikedSongs(allSongs: List<Song>): List<Song> {
        val byId = allSongs.associateBy { it.videoId }
        return favoritesMap.entries
            .sortedByDescending { it.value }
            .mapNotNull { byId[it.key] }
    }

    fun exportAll(): Map<String, Long> = HashMap(favoritesMap)

    fun importAll(entries: Map<String, Long>) {
        favoritesMap.clear()
        favoritesMap.putAll(entries)
        _likedSongIds.value = favoritesMap.keys.toSet()
        LikeState.seedLiked(favoritesMap.keys)
        persist()
    }

    private fun persist() {
        if (!this::prefs.isInitialized) return
        runCatching {
            val json = JSONObject()
            favoritesMap.forEach { (id, time) -> json.put(id, time) }
            prefs.edit().putString(KEY_FAVORITES, json.toString()).apply()
        }
    }
}
