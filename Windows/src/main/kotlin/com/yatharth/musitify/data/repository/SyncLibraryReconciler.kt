package com.yatharth.musitify.data.repository

import com.yatharth.musitify.data.dao.PlaylistDao
import com.yatharth.musitify.data.dao.SongDao
import com.yatharth.musitify.data.dao.SongToPlaylistDao
import com.yatharth.musitify.data.dao.SyncActionDao
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Playlist
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.entity.SongToPlaylist
import com.yatharth.musitify.data.entity.SyncAction
import com.yatharth.musitify.engine.SyncDownloadItem
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Works out what library sync still has to download from the local action log, so a pull never
 * waits on downloads and a failed download is retried on the next sync (the log is the source of
 * truth; nothing here depends on which pull delivered an action).
 *
 * Songs are identified by uuid, and also by the payload `url` of their SONG_LIKED actions (two
 * devices may use different uuids for the same url). For each song the latest SONG_LIKED /
 * SONG_UNLIKED by `createdAt` wins.
 */
class SyncLibraryReconciler(
    private val syncActionDao: SyncActionDao,
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
    private val songToPlaylistDao: SongToPlaylistDao,
    private val playlistRepository: PlaylistRepository,
) {
    private val tag = "SyncReconciler"

    /** Latest like state of one song (all uuids / urls seen for it). */
    private class LikeState {
        val uuids = mutableSetOf<String>()
        val urls = mutableSetOf<String>()
        var liked = false
        var url: String? = null
        var uuid: String? = null
        var downloadedAt: Long = 0
        var title: String? = null
        var artist: String? = null
    }

    /** Liked songs (latest state) that are not in the local library, oldest like first. */
    suspend fun missingLikedSongs(): List<SyncDownloadItem> =
        likeStates()
            .filter { it.liked && it.url != null }
            .filter { state -> !isLocal(state) }
            .map {
                SyncDownloadItem(
                    url = it.url!!, songUuid = it.uuid, downloadedAt = it.downloadedAt,
                    title = it.title, artist = it.artist,
                )
            }

    /** True unless the log's latest state for this song (by uuid or url) is UNLIKED. */
    suspend fun isLiked(songUuid: String?, url: String): Boolean {
        val uuid = songUuid.clean()
        val state = likeStates().lastOrNull { s -> (uuid != null && uuid in s.uuids) || url in s.urls }
        return state?.liked ?: true
    }

    /** Every uuid the log uses for this song (by [songUuid] or [url]), plus [songUuid] itself. */
    suspend fun aliasesOf(songUuid: String?, url: String): Set<String> {
        val uuid = songUuid.clean()
        val state = likeStates().lastOrNull { s -> (uuid != null && uuid in s.uuids) || url in s.urls }
        return buildSet {
            uuid?.let(::add)
            state?.uuids?.let(::addAll)
        }
    }

    /**
     * Replays the log's playlist membership for a song that was just downloaded by sync: for each
     * playlist the latest SONG_ADDED_TO_PLAYLIST / SONG_REMOVED_FROM_PLAYLIST wins; an ADDED whose
     * playlist exists locally and doesn't hold the song yet is inserted at the payload position
     * (clamped to the list end, later songs shift down) and the playlist cover is regenerated.
     * Returns the ids of the playlists that changed. Records nothing.
     */
    suspend fun replayPlaylistsFor(song: Song, songUuid: String?): Set<Int> {
        val aliases = aliasesOf(songUuid ?: song.uuid?.toString(), song.url) +
            setOfNotNull(song.uuid?.toString())
        val latest = LinkedHashMap<String, SyncAction>()
        syncActionDao.getByTypesOrdered(PLAYLIST_TYPES).forEach { action ->
            val playlistUuid = action.playlistUuid.clean() ?: return@forEach
            val matches = action.songUuid.clean()?.let { it in aliases } == true ||
                parse(action.payload).str("url") == song.url
            if (matches) latest[playlistUuid] = action
        }

        val changed = mutableSetOf<Int>()
        for ((playlistUuid, action) in latest) {
            if (action.type != ActionType.SONG_ADDED_TO_PLAYLIST) continue
            val playlist = resolvePlaylist(playlistUuid) ?: continue
            if (songToPlaylistDao.find(song.id, playlist.id) != null) continue
            val payload = parse(action.payload)
            val end = songToPlaylistDao.getLastPosition(playlist.id) + 1
            val position = (payload.str("position")?.toIntOrNull() ?: end).coerceIn(0, end)
            songToPlaylistDao.getSongsInPlaylist(playlist.id)
                .filter { it.position >= position }
                .forEach { songToPlaylistDao.updatePosition(it.songId, playlist.id, it.position + 1) }
            songToPlaylistDao.addSongToPlaylistIfAbsent(
                SongToPlaylist(
                    songId = song.id,
                    playListId = playlist.id,
                    position = position,
                    addedOn = payload.str("added_on")?.toLongOrNull() ?: action.createdAt,
                    song_uuid = song.uuid,
                    playlist_uuid = playlist.uuid,
                )
            )
            changed += playlist.id
        }
        for (playlistId in changed) {
            try {
                playlistRepository.generatePlaylistArt(playlistId, refresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                System.err.println("$tag: cover for playlist $playlistId failed: ${e.message}")
            }
        }
        return changed
    }

    /** By uuid, else by the name a PLAYLIST_CREATED action in the log gave that uuid. */
    private suspend fun resolvePlaylist(playlistUuid: String): Playlist? {
        playlistDao.getPlaylistByUuid(playlistUuid)?.let { return it }
        val name = syncActionDao.getByTypesOrdered(listOf(ActionType.PLAYLIST_CREATED.name))
            .lastOrNull { it.playlistUuid.clean() == playlistUuid }
            ?.let { parse(it.payload).str("name") }
            ?: return null
        return playlistDao.getPlaylistByName(name)
    }

    private suspend fun isLocal(state: LikeState): Boolean {
        if (state.uuids.any { songDao.getSongByUuid(it) != null }) return true
        return state.urls.any { songDao.getSongByUrl(it) != null }
    }

    private suspend fun likeStates(): List<LikeState> {
        val byUuid = HashMap<String, LikeState>()
        val byUrl = HashMap<String, LikeState>()
        val states = mutableListOf<LikeState>()
        for (action in syncActionDao.getByTypesOrdered(LIKE_TYPES)) {
            val uuid = action.songUuid.clean()
            val payload = parse(action.payload)
            val url = payload.str("url")?.trim()?.takeIf { it.isNotEmpty() }
            val state = uuid?.let(byUuid::get) ?: url?.let(byUrl::get)
                ?: LikeState().also { states += it }
            uuid?.let { state.uuids += it; byUuid[it] = state }
            url?.let { state.urls += it; byUrl[it] = state }
            when (action.type) {
                ActionType.SONG_LIKED -> {
                    state.liked = true
                    if (url != null) state.url = url
                    if (uuid != null) state.uuid = uuid
                    state.downloadedAt = payload.str("downloaded_at")?.toLongOrNull() ?: action.createdAt
                    payload.str("title")?.takeIf { it.isNotBlank() }?.let { state.title = it }
                    payload.str("artist")?.takeIf { it.isNotBlank() }?.let { state.artist = it }
                }
                else -> state.liked = false
            }
        }
        return states
    }

    private fun parse(payload: String?): JsonObject? =
        payload?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }

    private fun JsonObject?.str(key: String): String? =
        this?.get(key)?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    /** Android sometimes sends the literal "null" for a missing uuid. */
    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private companion object {
        val LIKE_TYPES = listOf(ActionType.SONG_LIKED.name, ActionType.SONG_UNLIKED.name)
        val PLAYLIST_TYPES = listOf(
            ActionType.SONG_ADDED_TO_PLAYLIST.name,
            ActionType.SONG_REMOVED_FROM_PLAYLIST.name,
        )
    }
}
