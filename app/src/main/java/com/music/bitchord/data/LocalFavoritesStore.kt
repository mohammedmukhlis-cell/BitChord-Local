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
    private val lock = Any()
    private val _likedSongIds = MutableStateFlow<Set<String>>(emptySet())
    val likedSongIds = _likedSongIds.asStateFlow()

    private val favoritesMap = LinkedHashMap<String, Long>()

    fun init(context: Context) {
        val snapshot = synchronized(lock) {
            prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            loadLocked()
            favoritesMap.keys.toSet()
        }
        LikeState.seedLiked(snapshot)
    }

    private fun loadLocked() {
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

    fun isLiked(videoId: String): Boolean = synchronized(lock) { videoId in favoritesMap }

    fun toggleLike(videoId: String): Boolean {
        val nowLiked = synchronized(lock) {
            val target = videoId !in favoritesMap
            if (target) {
                favoritesMap[videoId] = System.currentTimeMillis()
            } else {
                favoritesMap.remove(videoId)
            }
            _likedSongIds.value = favoritesMap.keys.toSet()
            persistLocked()
            target
        }
        LikeState.set(videoId, if (nowLiked) LikeStatus.LIKE else LikeStatus.INDIFFERENT)
        return nowLiked
    }

    fun setLiked(videoId: String, liked: Boolean) {
        synchronized(lock) {
            if (liked) {
                favoritesMap[videoId] = System.currentTimeMillis()
            } else {
                favoritesMap.remove(videoId)
            }
            _likedSongIds.value = favoritesMap.keys.toSet()
            persistLocked()
        }
        LikeState.set(videoId, if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT)
    }

    fun getLikedSongs(allSongs: List<Song>): List<Song> {
        val entries = synchronized(lock) { favoritesMap.entries.map { it.key to it.value } }
        val byId = allSongs.associateBy { it.videoId }
        return entries
            .sortedByDescending { it.second }
            .mapNotNull { byId[it.first] }
    }

    fun exportAll(): Map<String, Long> = synchronized(lock) { HashMap(favoritesMap) }

    fun importAll(entries: Map<String, Long>) {
        val (removed, keysSnapshot) = synchronized(lock) {
            val removedKeys = favoritesMap.keys - entries.keys
            favoritesMap.clear()
            favoritesMap.putAll(entries)
            val keys = favoritesMap.keys.toSet()
            _likedSongIds.value = keys
            persistLocked()
            removedKeys to keys
        }
        removed.forEach { LikeState.set(it, LikeStatus.INDIFFERENT) }
        // A restore replaces ratings. seedLiked would leave a song unliked
        // earlier in this session stuck at INDIFFERENT.
        keysSnapshot.forEach { LikeState.set(it, LikeStatus.LIKE) }
    }

    private fun persistLocked() {
        if (!this::prefs.isInitialized) return
        runCatching {
            val json = JSONObject()
            favoritesMap.forEach { (id, time) -> json.put(id, time) }
            prefs.edit().putString(KEY_FAVORITES, json.toString()).apply()
        }
    }
}
