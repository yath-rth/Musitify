package com.yatharth.musitify.network

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Playlist
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.entity.SongToPlaylist
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.network.model.LibrarySnapshot
import com.yatharth.musitify.network.model.SnapshotPlaylist
import com.yatharth.musitify.network.model.SnapshotPlaylistSong
import com.yatharth.musitify.network.model.SnapshotSong
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Server-id adoption and "merge this device's library into the account". */
class AccountLibraryTest {
    private lateinit var dir: File
    private lateinit var db: MusitifyDatabase
    private lateinit var actions: ActionRepository
    private lateinit var library: AccountLibrary

    private val localSong = UUID.randomUUID()
    private val serverSong = UUID.randomUUID()
    private val localPlaylist = UUID.randomUUID()
    private val serverPlaylist = UUID.randomUUID()

    @BeforeTest
    fun setUp(): Unit = runBlocking {
        dir = Files.createTempDirectory("musitify-account-test").toFile()
        db = MusitifyDatabase.build(dir.resolve("t.db"))
        actions = ActionRepository(db.syncActionDao(), SettingsRepository(db.settingsDao()))
        library = AccountLibrary(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), actions)

        val songId = db.songDao().addSong(song("https://y/a", localSong)).toInt()
        db.songDao().addSong(song("https://y/only-here", UUID.randomUUID()))
        val playlistId = db.playlistDao().addPlaylist(Playlist(name = "Gym", createdAt = 1L, uuid = localPlaylist)).toInt()
        db.songToPlaylistDao().addSongToPlaylist(
            SongToPlaylist(songId = songId, playListId = playlistId, position = 0, addedOn = 2L, song_uuid = localSong, playlist_uuid = localPlaylist)
        )
        actions.recordSongAddedToPlaylist(db.songDao().getSongById(songId), localPlaylist.toString(), 0, 2L)
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.deleteRecursively()
    }

    private fun song(url: String, uuid: UUID) = Song(
        name = url, artist = "A", length = 1, filePath = "f", artPath = "a", timeHeard = 0,
        downloadedAt = 1L, url = url, uuid = uuid,
    )

    private val snapshot = LibrarySnapshot(
        likedSongs = listOf(SnapshotSong(id = serverSong.toString(), url = "https://y/a")),
        playlists = listOf(SnapshotPlaylist(id = serverPlaylist.toString(), name = "Gym")),
        playlist_songs = emptyList(),
    )

    @Test
    fun adoptsServerIdsEverywhere() = runBlocking {
        assertEquals(2, library.adoptServerIds(snapshot))

        assertEquals(serverSong, db.songDao().getSongByUrl("https://y/a")!!.uuid)
        assertEquals(serverPlaylist, db.playlistDao().getPlaylistByName("Gym")!!.uuid)
        val entry = db.songToPlaylistDao().getAll().single()
        assertEquals(serverSong, entry.song_uuid)
        assertEquals(serverPlaylist, entry.playlist_uuid)
        val queued = actions.getUnsyncedActions().single()
        assertEquals(serverSong.toString(), queued.songUuid)
        assertEquals(serverPlaylist.toString(), queued.playlistUuid)

        assertEquals(0, library.adoptServerIds(snapshot)) // nothing left to change
    }

    @Test
    fun queuesOnlyWhatTheAccountLacks() = runBlocking {
        actions.resetForNewAccount()
        val withEntry = snapshot.copy(
            playlist_songs = listOf(SnapshotPlaylistSong(playlist_id = serverPlaylist.toString(), song_id = serverSong.toString()))
        )
        library.adoptServerIds(withEntry)
        assertEquals(1, library.recordLocalLibraryMissingFrom(withEntry))

        val queued = actions.getUnsyncedActions().single()
        assertEquals(ActionType.SONG_LIKED, queued.type)
        assertEquals(db.songDao().getSongByUrl("https://y/only-here")!!.uuid.toString(), queued.songUuid)
    }
}
