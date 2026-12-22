package com.yatharth.musitify.network

import com.yatharth.musitify.data.dao.PlaylistDao
import com.yatharth.musitify.data.dao.SongDao
import com.yatharth.musitify.data.dao.SongToPlaylistDao
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.network.model.LibrarySnapshot
import java.util.UUID

/**
 * Keeps this device's ids in line with the account's library on the server.
 *
 * Songs are shared across accounts on the server and keyed by url: liking a url the server
 * already knows links the account to the existing song id, not to the id this device made.
 * A playlist with a name the account already has is ignored in favour of the existing one.
 * Later actions must use the server's ids, so [adoptServerIds] rewrites local ids to match.
 */
class AccountLibrary(
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
    private val songToPlaylistDao: SongToPlaylistDao,
    private val actionRepository: ActionRepository,
) {
    /**
     * Gives local songs (matched by url) and playlists (matched by name) the server's ids,
     * including in their playlist entries and in actions still waiting to be pushed.
     * Returns how many rows changed.
     */
    suspend fun adoptServerIds(snapshot: LibrarySnapshot): Int {
        var changed = 0

        val remoteSongByUrl = snapshot.likedSongs.orEmpty()
            .filter { !it.url.isNullOrBlank() && !it.id.isNullOrBlank() }
            .associateBy { it.url!!.trim() }
        val localSongs = songDao.getAllSongsSuspend()
        val usedSongIds = localSongs.mapNotNull { it.uuid?.toString() }.toMutableSet()
        for (local in localSongs) {
            val remoteId = remoteSongByUrl[local.url]?.id ?: continue
            val serverId = remoteId.toUuidOrNull() ?: continue
            if (local.uuid == serverId || remoteId in usedSongIds) continue
            songDao.updateUuid(local.id, serverId)
            songToPlaylistDao.updateSongUuid(local.id, serverId)
            local.uuid?.let { actionRepository.remapSongUuid(it.toString(), remoteId) }
            usedSongIds += remoteId
            changed++
        }

        val remotePlaylistByName = snapshot.playlists.orEmpty()
            .filter { !it.name.isNullOrBlank() && !it.id.isNullOrBlank() }
            .associateBy { it.name!! }
        val localPlaylists = playlistDao.getAllPlaylistsSuspend()
        val usedPlaylistIds = localPlaylists.mapNotNull { it.uuid?.toString() }.toMutableSet()
        for (local in localPlaylists) {
            val remoteId = remotePlaylistByName[local.name]?.id ?: continue
            val serverId = remoteId.toUuidOrNull() ?: continue
            if (local.uuid == serverId || remoteId in usedPlaylistIds) continue
            playlistDao.updateUuid(local.id, serverId)
            songToPlaylistDao.updatePlaylistUuid(local.id, serverId)
            local.uuid?.let { actionRepository.remapPlaylistUuid(it.toString(), remoteId) }
            usedPlaylistIds += remoteId
            changed++
        }
        if (changed > 0) println("AccountLibrary: adopted $changed server id(s)")
        return changed
    }

    /**
     * Queues actions for everything on this device that the account doesn't have yet, so the
     * next push uploads it. Used once, when this device first joins an account; call
     * [adoptServerIds] first. Returns how many actions were queued.
     */
    suspend fun recordLocalLibraryMissingFrom(snapshot: LibrarySnapshot): Int {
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

        val remoteUrls = snapshot.likedSongs.orEmpty().mapNotNull { it.url?.trim() }.toSet()
        val remoteNames = snapshot.playlists.orEmpty().mapNotNull { it.name }.toSet()
        val remoteEntries = snapshot.playlist_songs.orEmpty().map { it.song_id to it.playlist_id }.toSet()

        val songs = songDao.getAllSongsSuspend()
        val newSongs = songs.filter { it.url !in remoteUrls }
        if (newSongs.isNotEmpty()) actionRepository.likedSongs(newSongs)

        val playlists = playlistDao.getAllPlaylistsSuspend()
        val newPlaylists = playlists.filter { it.name !in remoteNames }
        newPlaylists.forEach { actionRepository.recordPlaylistCreated(it.uuid.toString(), it.name, it.createdAt) }

        val songsByRowId = songs.associateBy { it.id }
        val playlistsByRowId = playlists.associateBy { it.id }
        var entries = 0
        for (entry in songToPlaylistDao.getAll().sortedBy { it.position }) {
            val song = songsByRowId[entry.songId] ?: continue
            val playlist = playlistsByRowId[entry.playListId] ?: continue
            if ((song.uuid.toString() to playlist.uuid.toString()) in remoteEntries) continue
            actionRepository.recordSongAddedToPlaylist(song, playlist.uuid.toString(), entry.position, entry.addedOn)
            entries++
        }
        return newSongs.size + newPlaylists.size + entries
    }

    private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()
}
