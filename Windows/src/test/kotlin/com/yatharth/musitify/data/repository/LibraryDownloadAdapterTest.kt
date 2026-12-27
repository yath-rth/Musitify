package com.yatharth.musitify.data.repository

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.engine.SyncDownloadItem
import com.yatharth.musitify.data.entity.Playlist
import com.yatharth.musitify.data.entity.SongToPlaylist
import com.yatharth.musitify.data.entity.SyncAction
import java.util.UUID
import kotlin.test.assertNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibraryDownloadAdapterTest {
    private lateinit var dir: File
    private lateinit var db: MusitifyDatabase
    private lateinit var paths: EnginePaths
    private lateinit var songs: SongRepository
    private lateinit var playlists: PlaylistRepository
    private lateinit var adapter: LibraryDownloadAdapter
    private lateinit var reconciler: SyncLibraryReconciler

    private val noDownloader = object : SongDownloader {
        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?) = error("unused")
    }

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("musitify-lib-test").toFile()
        db = MusitifyDatabase.build(dir.resolve("test.db"))
        paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        val actions = ActionRepository(db.syncActionDao(), SettingsRepository(db.settingsDao()))
        songs = SongRepository(db.songDao(), actions, noDownloader, paths)
        playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
        reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
        adapter = LibraryDownloadAdapter(songs, playlists, reconciler)
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.deleteRecursively()
    }

    private fun downloaded(n: Int, name: String = "song $n"): DownloadedSong {
        paths.songsDir.mkdirs()
        val audio = File(paths.songsDir, "s$n.mp3").apply { writeText("x") }
        return DownloadedSong(
            url = "https://y/$n", title = name, normalizedName = name, artist = "a$n",
            durationMs = 1000L * n, audioPath = audio.absolutePath, artPath = null,
        )
    }

    @Test
    fun persistsSongsAndPlaylistWithActionsAndCover() = runBlocking {
        adapter.persistSong(downloaded(1))
        adapter.persistSong(downloaded(2))
        assertTrue(adapter.isInLibrary("https://y/1"))
        assertFalse(adapter.isInLibrary("https://y/9"))

        val s1 = db.songDao().getSongByUrl("https://y/1")!!
        assertNotNull(s1.uuid)
        assertTrue(s1.artPath.endsWith("s1.webp"))
        assertEquals(1000L, s1.length)

        adapter.persistPlaylist("  Mix ", listOf("https://y/2", "https://y/1"))
        val playlist = db.playlistDao().getPlaylistByName("Mix")!!
        assertEquals(
            listOf("https://y/2", "https://y/1"),
            db.playlistDao().getSongsForPlaylist(playlist.id).first().map { it.url }
        )
        assertTrue(File(playlist.artPath!!).isFile)
        assertEquals(File(paths.playlistCoversDir, "playlist_${playlist.id}.png").path, playlist.artPath)

        // Re-running the playlist download does not duplicate relations or actions.
        adapter.persistPlaylist("Mix", listOf("https://y/2", "https://y/1"))
        assertEquals(2, db.songToPlaylistDao().getSongsInPlaylist(playlist.id).size)

        val types = db.syncActionDao().getAll().map { it.type }
        assertEquals(
            listOf(
                ActionType.SONG_LIKED, ActionType.SONG_LIKED, ActionType.PLAYLIST_CREATED,
                ActionType.SONG_ADDED_TO_PLAYLIST, ActionType.SONG_ADDED_TO_PLAYLIST
            ),
            types
        )
    }

    @Test
    fun legacySongIsMergedByName() = runBlocking {
        db.songDao().addSong(
            Song(
                name = "old", artist = "x", length = 5, filePath = "keep.mp3", artPath = "keep.webp",
                timeHeard = 0, downloadedAt = 1, url = "legacy-123"
            )
        )
        val d = downloaded(3, name = "old")
        adapter.persistSong(d)
        val merged = db.songDao().getSongByName("old")!!
        assertEquals("https://y/3", merged.url)
        assertEquals("keep.mp3", merged.filePath)
        assertFalse(File(d.audioPath).exists())
        assertTrue(db.syncActionDao().getAll().isEmpty())
    }

    @Test
    fun reorderAndRemoveRecordActions() = runBlocking {
        (1..3).forEach { adapter.persistSong(downloaded(it)) }
        val all = db.songDao().getAllSongsSuspend()
        playlists.createPlaylistAndAddSongs("P", all.associateBy { it.id })
        val p = db.playlistDao().getPlaylistByName("P")!!
        playlists.reorderSongsInPlaylist(p.id, 0, 2)
        assertEquals(listOf("https://y/2", "https://y/3", "https://y/1"),
            db.playlistDao().getSongsForPlaylistSuspend(p.id).map { it.url })
        playlists.removeSong(all[0].id, p.id)
        val last = db.syncActionDao().getAll().takeLast(2).map { it.type }
        assertEquals(listOf(ActionType.PLAYLIST_SONG_REORDERED, ActionType.SONG_REMOVED_FROM_PLAYLIST), last)
    }

    private suspend fun logAction(type: ActionType, song: String?, playlist: String? = null, payload: String? = null, at: Long) {
        db.syncActionDao().insert(
            SyncAction(type = type, songUuid = song, playlistUuid = playlist, payload = payload, createdAt = at, isSynced = true)
        )
    }

    @Test
    fun syncedSongIsStoredWithoutActionAndJoinsItsPlaylists() = runBlocking {
        val songUuid = UUID.randomUUID().toString()
        val pUuid = UUID.randomUUID()
        val qUuid = UUID.randomUUID()
        val pId = db.playlistDao().addPlaylist(Playlist(name = "P", createdAt = 1, uuid = pUuid)).toInt()
        val qId = db.playlistDao().addPlaylist(Playlist(name = "Q", createdAt = 1, uuid = qUuid)).toInt()
        // P already has two songs; the synced one goes to position 1 between them.
        (10..11).forEach { n ->
            adapter.persistSong(downloaded(n))
            val s = db.songDao().getSongByUrl("https://y/$n")!!
            db.songToPlaylistDao().addSongToPlaylistIfAbsent(
                SongToPlaylist(songId = s.id, playListId = pId, position = n - 10, addedOn = 1, song_uuid = s.uuid, playlist_uuid = pUuid)
            )
        }
        val before = db.syncActionDao().getAll().size
        logAction(ActionType.SONG_LIKED, songUuid, payload = """{"url":"https://y/1","title":"t","artist":"a","downloaded_at":42}""", at = 100)
        logAction(ActionType.SONG_ADDED_TO_PLAYLIST, songUuid, pUuid.toString(), """{"position":1,"added_on":77}""", at = 101)
        // Q: added then removed → stays out. Unknown playlist → ignored.
        logAction(ActionType.SONG_ADDED_TO_PLAYLIST, songUuid, qUuid.toString(), """{"position":0}""", at = 102)
        logAction(ActionType.SONG_REMOVED_FROM_PLAYLIST, songUuid, qUuid.toString(), at = 103)
        logAction(ActionType.SONG_ADDED_TO_PLAYLIST, songUuid, UUID.randomUUID().toString(), """{"position":0}""", at = 104)

        adapter.persistSyncedSong(downloaded(1), SyncDownloadItem("https://y/1", songUuid, 42))

        val song = db.songDao().getSongByUrl("https://y/1")!!
        assertEquals(songUuid, song.uuid.toString())
        assertEquals(42L, song.downloadedAt)
        assertEquals(before + 5, db.syncActionDao().getAll().size, "no new SONG_LIKED recorded")
        val rels = db.songToPlaylistDao().getSongsInPlaylist(pId)
        assertEquals(listOf("https://y/10", "https://y/1", "https://y/11"), rels.map { db.songDao().getSongById(it.songId)!!.url })
        assertEquals(listOf(0, 1, 2), rels.map { it.position })
        assertEquals(77L, rels[1].addedOn)
        assertTrue(File(db.playlistDao().getPlaylistById(pId)!!.artPath!!).isFile, "cover regenerated")
        assertTrue(db.songToPlaylistDao().getSongsInPlaylist(qId).isEmpty())

        // Same url downloaded again (race with a user download) → success, no duplicate.
        val dup = downloaded(1)
        adapter.persistSyncedSong(dup, SyncDownloadItem("https://y/1", songUuid, 42))
        assertEquals(1, db.songDao().getSongsByUrls(listOf("https://y/1")).size)
        assertEquals(3, db.songToPlaylistDao().getSongsInPlaylist(pId).size)
    }

    @Test
    fun syncedSongUnlikedMeanwhileIsDiscarded() = runBlocking {
        logAction(ActionType.SONG_LIKED, "s", payload = """{"url":"https://y/2","downloaded_at":1}""", at = 1)
        logAction(ActionType.SONG_UNLIKED, "s", at = 2)
        val d = downloaded(2)
        File(d.audioPath.removeSuffix(".mp3") + ".webp").writeText("art")
        adapter.persistSyncedSong(d, SyncDownloadItem("https://y/2", "s", 1))
        assertNull(db.songDao().getSongByUrl("https://y/2"))
        assertFalse(File(d.audioPath).exists())
        assertFalse(File(d.audioPath.removeSuffix(".mp3") + ".webp").exists())
    }

    @Test
    fun reusedFilesAreNeverDeleted() = runBlocking {
        // Unliked meanwhile: the reused (pre-existing) files stay on disk.
        logAction(ActionType.SONG_LIKED, "s", payload = """{"url":"https://y/4","downloaded_at":1}""", at = 1)
        logAction(ActionType.SONG_UNLIKED, "s", at = 2)
        val unliked = downloaded(4).copy(reused = true)
        adapter.persistSyncedSong(unliked, SyncDownloadItem("https://y/4", "s", 1))
        assertNull(db.songDao().getSongByUrl("https://y/4"))
        assertTrue(File(unliked.audioPath).exists())

        // Same url already in the library under another file: the reused file stays too.
        adapter.persistSong(downloaded(5))
        val other = File(paths.songsDir, "other.mp3").apply { writeText("y") }
        val dup = downloaded(5).copy(audioPath = other.absolutePath, reused = true)
        adapter.persistSyncedSong(dup, SyncDownloadItem("https://y/5", null, 1))
        assertTrue(other.exists())

        // Legacy merge keeps the reused file as well.
        db.songDao().addSong(
            Song(name = "legacy", artist = "x", length = 5, filePath = "keep.mp3", artPath = "keep.webp", timeHeard = 0, downloadedAt = 1, url = "legacy-9")
        )
        val legacy = downloaded(6, name = "legacy").copy(reused = true)
        adapter.persistSong(legacy)
        assertTrue(File(legacy.audioPath).exists())
    }

    @Test
    fun syncedSongPositionIsClampedToListEnd() = runBlocking {
        val pUuid = UUID.randomUUID()
        val pId = db.playlistDao().addPlaylist(Playlist(name = "P", createdAt = 1, uuid = pUuid)).toInt()
        logAction(ActionType.SONG_ADDED_TO_PLAYLIST, null, pUuid.toString(), """{"url":"https://y/3","position":9}""", at = 1)
        adapter.persistSyncedSong(downloaded(3), SyncDownloadItem("https://y/3", null, 1))
        assertEquals(listOf(0), db.songToPlaylistDao().getSongsInPlaylist(pId).map { it.position })
    }
}
