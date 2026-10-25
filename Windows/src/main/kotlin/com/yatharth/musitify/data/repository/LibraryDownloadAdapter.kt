package com.yatharth.musitify.data.repository

import com.yatharth.musitify.engine.DownloadLibrary
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.SyncDownloadItem
import java.io.File
import java.util.UUID

/**
 * Engine [DownloadLibrary] backed by the repositories (replaces the persistence half of Android's
 * `SongRepository.downloadSong` / `PlaylistRepository.downloadPlaylist`).
 *
 * - [persistSong]: fresh UUID, downloadedAt = now, legacy-name merge, SONG_LIKED action.
 * - [persistPlaylist]: create-or-reuse the playlist by name, append the songs in playlist order
 *   (SONG_ADDED_TO_PLAYLIST per song, PLAYLIST_CREATED if new) and generate the cover.
 * - [persistSyncedSong]: a song library sync downloaded (see the function).
 */
class LibraryDownloadAdapter(
    private val songRepository: SongRepository,
    private val playlistRepository: PlaylistRepository,
    private val reconciler: SyncLibraryReconciler,
) : DownloadLibrary {

    override suspend fun isInLibrary(url: String): Boolean =
        songRepository.getSongsByUrl(listOf(url)).isNotEmpty()

    override suspend fun persistSong(song: DownloadedSong) {
        songRepository.persistDownloadedSong(song)
    }

    override suspend fun persistPlaylist(name: String, songUrls: List<String>) {
        val byUrl = songRepository.getSongsByUrl(songUrls).associateBy { it.url }
        val ordered = LinkedHashMap<Int, com.yatharth.musitify.data.entity.Song>()
        songUrls.forEach { url -> byUrl[url]?.let { ordered[it.id] = it } }
        if (ordered.isEmpty()) return
        val playlistName = name.trim().ifEmpty { "Unknown Playlist" }
        playlistRepository.createPlaylistAndAddSongs(playlistName, ordered)
    }

    /**
     * Stores a song downloaded by library sync:
     *  - the log is checked again: if the song was unliked meanwhile, the fresh files are deleted;
     *  - a song with the same url already in the library (the user downloaded it meanwhile) counts
     *    as success and the fresh files are dropped;
     *  - otherwise it is inserted with the server uuid and `downloaded_at`, recording nothing
     *    (the like came from the server);
     *  - then the log's playlist membership for the song is replayed (positions + covers).
     */
    override suspend fun persistSyncedSong(song: DownloadedSong, item: SyncDownloadItem) {
        if (!reconciler.isLiked(item.songUuid, item.url)) {
            deleteFiles(song)
            return
        }
        val existing = songRepository.getSongsByUrl(listOf(song.url)).firstOrNull()
        val stored = if (existing != null) {
            if (existing.filePath != song.audioPath) deleteFiles(song)
            existing
        } else {
            val uuid = item.songUuid
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?.takeIf { songRepository.getSongByUuid(it.toString()) == null }
                ?: UUID.randomUUID()
            songRepository.persistDownloadedSong(song, downloadedAt = item.downloadedAt, songUUID = uuid, record = false)
                ?: throw IllegalStateException("Could not store ${song.url}")
        }
        reconciler.replayPlaylistsFor(stored, item.songUuid)
    }

    /** Never deletes files that were already in the folder ([DownloadedSong.reused]). */
    private fun deleteFiles(song: DownloadedSong) {
        if (song.reused) return
        val art = song.artPath ?: (song.audioPath.substringBeforeLast('.', song.audioPath) + ".webp")
        listOf(song.audioPath, art).filter { it.isNotBlank() }.forEach { File(it).takeIf(File::isFile)?.delete() }
    }
}
