package com.yatharth.musitify.network

import android.util.Log
import com.yatharth.musitify.data.dao.PlaylistDao
import com.yatharth.musitify.data.dao.SongDao
import com.yatharth.musitify.data.dao.SongToPlaylistDao
import com.yatharth.musitify.data.entity.SongToPlaylist
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.network.model.FetchLibraryPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Works with the server's whole-library snapshot (GET /sync).
 *
 * Songs are shared across accounts on the server and keyed by url: liking a url the server
 * already knows links the account to the existing song id, not to the id this device made.
 * Playlists with a duplicate name are likewise ignored in favour of the existing one. Later
 * actions must use the server's ids, so [adoptServerIds] rewrites local ids to match.
 *
 * POST /sync/bootstrap is deliberately not used: it fails as a whole when any song url is
 * already on the server, which is normal once several accounts exist. A local library is
 * merged in with ordinary actions instead ([recordLocalLibraryMissingFrom]).
 */
@Singleton
class SyncController @Inject constructor(
    private val songRepository: SongRepository,
    private val playlistRepository: PlaylistRepository,
    private val actionRepository: ActionRepository,
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
    private val songToPlaylistDao: SongToPlaylistDao,
    private val client: OkHttpClient,
    private val serverConfig: ServerConfig
) {
    private val TAG = "SyncController"

    suspend fun fetchSnapshot(): FetchLibraryPayload {
        val request = Request.Builder().url(serverConfig.endpoint("sync")).get().build()
        return withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw response.toApiException("Library fetch")
                NetworkJson.decodeFromString<FetchLibraryPayload>(response.body.string())
            }
        }
    }

    /**
     * Gives local songs (matched by url) and playlists (matched by name) the server's ids,
     * including in their playlist relations and in actions still waiting to be pushed.
     * Returns how many rows changed.
     */
    suspend fun adoptServerIds(snapshot: FetchLibraryPayload): Int = withContext(Dispatchers.IO) {
        var changed = 0

        val remoteSongByUrl = snapshot.likedSongs.associateBy { it.url }
        val localSongs = songDao.getAllSongsSuspend()
        val usedSongIds = localSongs.mapNotNull { it.uuid?.toString() }.toMutableSet()
        for (local in localSongs) {
            val remote = remoteSongByUrl[local.url] ?: continue
            val serverId = remote.id.toUuidOrNull() ?: continue
            if (local.uuid == serverId || remote.id in usedSongIds) continue
            songDao.updateUuid(local.id, serverId)
            songToPlaylistDao.updateSongUuid(local.id, serverId)
            local.uuid?.let { actionRepository.remapSongUuid(it.toString(), remote.id) }
            usedSongIds += remote.id
            changed++
        }

        val remotePlaylistByName = snapshot.playlists.associateBy { it.name }
        val localPlaylists = playlistDao.getAllPlaylistsSuspend()
        val usedPlaylistIds = localPlaylists.mapNotNull { it.uuid?.toString() }.toMutableSet()
        for (local in localPlaylists) {
            val remote = remotePlaylistByName[local.name] ?: continue
            val serverId = remote.id.toUuidOrNull() ?: continue
            if (local.uuid == serverId || remote.id in usedPlaylistIds) continue
            playlistDao.updateUuid(local.id, serverId)
            songToPlaylistDao.updatePlaylistUuid(local.id, serverId)
            local.uuid?.let { actionRepository.remapPlaylistUuid(it.toString(), remote.id) }
            usedPlaylistIds += remote.id
            changed++
        }

        if (changed > 0) Log.d(TAG, "Adopted $changed server id(s)")
        changed
    }

    /**
     * Adds what the snapshot has and this device lacks: downloads missing songs, creates
     * playlists and fills in playlist entries. Records no actions (it's the server's data).
     * Call [adoptServerIds] first so existing rows are matched.
     */
    suspend fun importSnapshot(
        snapshot: FetchLibraryPayload,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val localUrls = songDao.getAllSongsSuspend().map { it.url }.toSet()
        val missingSongs = snapshot.likedSongs.filter { it.url !in localUrls }
        if (missingSongs.isNotEmpty()) {
            Log.d(TAG, "Downloading ${missingSongs.size} song(s) from the server library")
            songRepository.downloadSongsFromSync(
                nSongs = missingSongs,
                record = false,
                trackAsSync = true,
                onProgress = onProgress
            )
        }

        val localPlaylists = playlistDao.getAllPlaylistsSuspend()
        val localPlaylistIds = localPlaylists.mapNotNull { it.uuid?.toString() }.toSet()
        val localPlaylistNames = localPlaylists.map { it.name }.toSet()
        snapshot.playlists
            .filter { it.id !in localPlaylistIds && it.name !in localPlaylistNames }
            .forEach { remote ->
                val id = remote.id.toUuidOrNull() ?: return@forEach
                playlistRepository.createPlaylist(
                    name = remote.name,
                    uuid = id,
                    record = false,
                    createdAt = remote.created_on
                )
            }

        val songsById = songDao.getAllSongsSuspend().associateBy { it.uuid?.toString() }
        val playlistsById = playlistDao.getAllPlaylistsSuspend().associateBy { it.uuid?.toString() }
        val relations = snapshot.playlist_songs.mapNotNull { relation ->
            val song = songsById[relation.song_id] ?: return@mapNotNull null
            val playlist = playlistsById[relation.playlist_id] ?: return@mapNotNull null
            SongToPlaylist(
                songId = song.id,
                playListId = playlist.id,
                position = relation.position,
                addedOn = relation.added_on,
                song_uuid = song.uuid,
                playlist_uuid = playlist.uuid
            )
        }
        playlistRepository.addSongPlaylistRelations(relations)
        relations.map { it.playListId }.toSet().forEach {
            playlistRepository.generatePlaylistArt(it, refresh = true)
        }
    }

    /**
     * Queues actions for everything on this device that the account doesn't have yet, so the
     * next push uploads it. Used once, when this device first joins an account.
     * Returns how many actions were queued.
     */
    suspend fun recordLocalLibraryMissingFrom(snapshot: FetchLibraryPayload): Int =
        withContext(Dispatchers.IO) {
            // Songs from before sync existed may lack an id; the server needs one.
            songDao.getAllSongsSuspend().filter { it.uuid == null }.forEach {
                val id = UUID.randomUUID()
                songDao.updateUuid(it.id, id)
                songToPlaylistDao.updateSongUuid(it.id, id)
            }
            playlistDao.getAllPlaylistsSuspend().filter { it.uuid == null }.forEach {
                val id = UUID.randomUUID()
                playlistDao.updateUuid(it.id, id)
                songToPlaylistDao.updatePlaylistUuid(it.id, id)
            }

            val remoteUrls = snapshot.likedSongs.map { it.url }.toSet()
            val remoteNames = snapshot.playlists.map { it.name }.toSet()
            val remoteRelations = snapshot.playlist_songs.map { it.song_id to it.playlist_id }.toSet()

            val songs = songDao.getAllSongsSuspend()
            val newSongs = songs.filter { it.url !in remoteUrls }
            actionRepository.likedSongs(newSongs)

            val playlists = playlistDao.getAllPlaylistsSuspend()
            val newPlaylists = playlists.filter { it.name !in remoteNames }
            newPlaylists.forEach {
                actionRepository.recordPlaylistCreated(it.uuid.toString(), it.name, it.createdAt)
            }

            val songsByRowId = songs.associateBy { it.id }
            val playlistsByRowId = playlists.associateBy { it.id }
            var relationCount = 0
            for (relation in songToPlaylistDao.getAll().sortedBy { it.position }) {
                val song = songsByRowId[relation.songId] ?: continue
                val playlist = playlistsByRowId[relation.playListId] ?: continue
                if ((song.uuid.toString() to playlist.uuid.toString()) in remoteRelations) continue
                actionRepository.recordSongAddedToPlaylist(
                    song = song,
                    playlistUuid = playlist.uuid.toString(),
                    position = relation.position,
                    added_on = relation.addedOn
                )
                relationCount++
            }

            val total = newSongs.size + newPlaylists.size + relationCount
            Log.d(TAG, "Queued $total action(s) to merge this device's library into the account")
            total
        }

    private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()
}
