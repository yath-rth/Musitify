package com.yatharth.musitify.service

import android.util.Log
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.SyncAction
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SongRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteChangesManager @Inject constructor(
    private val songRepository: SongRepository,
    private val playlistRepository: PlaylistRepository,
    private val syncDownloads: SyncDownloadTracker,
) {

    private val TAG = "RemoteChanges"

    suspend fun apply(actions: List<SyncAction>) {
        val downloads = trackDownloads(actions)
        try {
            applyAll(actions, downloads)
        } finally {
            syncDownloads.abandon(downloads.values)
        }
    }

    /**
     * Lists the songs these actions will download (likes of songs not on the device yet) in
     * the tracker up front, so the UI can show "3 of 12". Returns action uuid -> song url.
     */
    private suspend fun trackDownloads(actions: List<SyncAction>): Map<String, String> {
        val liked = actions.filter { it.type == ActionType.SONG_LIKED }
            .mapNotNull { action ->
                val fields = runCatching { Json.parseToJsonElement(action.payload ?: return@mapNotNull null).jsonObject }
                    .getOrNull() ?: return@mapNotNull null
                val url = fields["url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                action to SyncDownload(
                    key = url,
                    title = fields["title"]?.jsonPrimitive?.content?.ifBlank { null } ?: url,
                    artist = fields["artist"]?.jsonPrimitive?.content?.ifBlank { null },
                )
            }
        if (liked.isEmpty()) return emptyMap()
        val present = songRepository.getSongsByUrl(liked.map { it.second.key }).map { it.url }.toSet()
        val missing = liked.filter { it.second.key !in present }.distinctBy { it.second.key }
        syncDownloads.enqueue(missing.map { it.second })
        return missing.associate { (action, download) -> action.actionUuid to download.key }
    }

    private suspend fun applyAll(actions: List<SyncAction>, downloads: Map<String, String>) {
        val touchedPlaylists = mutableSetOf<String>()
        for (action in actions) {
            try {
                when (action.type) {
                    ActionType.SONG_LIKED -> {
                        Log.d(TAG, "Adding song from remote")
                        val url = downloads[action.actionUuid]
                        url?.let { syncDownloads.started(it) }
                        val song = try {
                            songRepository.addSongFromSync(
                                songUuid = action.songUuid,
                                payload = action.payload
                            )
                        } catch (e: Exception) {
                            url?.let { syncDownloads.finished(it, success = false) }
                            throw e
                        }
                        url?.let { syncDownloads.finished(it, success = song != null) }
                    }

                    ActionType.SONG_UNLIKED -> {
                        Log.d(TAG, "Removed song from remote")
                        songRepository.deleteSongByUUID(
                            id = action.songUuid.toString(),
                            record = false
                        )
                    }

                    ActionType.SONG_RENAMED -> {
                        Log.d(TAG, "Song renamed from remote - not yet implemented")
                        // TODO: Implement song rename from remote sync
                    }

                    ActionType.PLAYLIST_CREATED -> {
                        playlistRepository.createPlaylistFromSync(
                            playlistUuid = action.playlistUuid,
                            payload = action.payload
                        )
                    }

                    ActionType.PLAYLIST_DELETED -> {
                        playlistRepository.deletePlaylistByUuid(
                            uuid = action.playlistUuid,
                            record = false
                        )
                    }

                    ActionType.PLAYLIST_RENAMED -> {
                        Log.d(TAG, "Playlist renamed from remote - not yet implemented")
                        // TODO: Implement playlist rename from remote sync
                    }

                    ActionType.SONG_ADDED_TO_PLAYLIST -> {
                        playlistRepository.addSongToPlaylistSync(
                            songUuid = action.songUuid,
                            playlistUuid = action.playlistUuid,
                            payload = action.payload
                        )
                        action.playlistUuid?.let { touchedPlaylists += it }
                    }

                    ActionType.SONG_REMOVED_FROM_PLAYLIST -> {
                        playlistRepository.removeSongFromPlaylistSync(
                            songUuid = action.songUuid,
                            playlistUuid = action.playlistUuid
                        )
                        action.playlistUuid?.let { touchedPlaylists += it }
                    }

                    ActionType.PLAYLIST_SONG_REORDERED -> {
                        Log.d(TAG, "Reordering playlist song from remote")
                        playlistRepository.reorderSongInPlaylistSync(
                            songUuid = action.songUuid,
                            playlistUuid = action.playlistUuid,
                            payload = action.payload
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, e.message.toString())
            }
        }
        // Covers depend on the playlist's songs, so re-render once per touched playlist.
        for (playlistUuid in touchedPlaylists) {
            try {
                playlistRepository.refreshPlaylistArtByUuid(playlistUuid)
            } catch (e: Exception) {
                Log.d(TAG, "Cover for playlist $playlistUuid failed: ${e.message}")
            }
        }
    }

    /** Backfills covers for playlists that have songs but no cover file. Never throws. */
    suspend fun generateMissingCovers() {
        try {
            playlistRepository.generateMissingPlaylistArt()
        } catch (e: Exception) {
            Log.d(TAG, "Cover backfill failed: ${e.message}")
        }
    }

}