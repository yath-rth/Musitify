package com.yatharth.musitify.data.repository

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.entity.SyncAction
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.engine.SyncDownloadItem
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncLibraryReconcilerTest {
    private lateinit var dir: File
    private lateinit var db: MusitifyDatabase
    private lateinit var reconciler: SyncLibraryReconciler

    private val noDownloader = object : SongDownloader {
        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?) = error("unused")
    }

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("musitify-reconcile-test").toFile()
        db = MusitifyDatabase.build(dir.resolve("t.db"))
        val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        val actions = ActionRepository(db.syncActionDao(), SettingsRepository(db.settingsDao()))
        val songs = SongRepository(db.songDao(), actions, noDownloader, paths)
        val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
        reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.deleteRecursively()
    }

    private suspend fun log(type: ActionType, song: String?, at: Long, url: String? = null, downloadedAt: Long = 5) {
        val payload = url?.let { """{"url":"$it","title":"t","artist":"a","downloaded_at":$downloadedAt}""" }
        db.syncActionDao().insert(SyncAction(type = type, songUuid = song, payload = payload, createdAt = at, isSynced = true))
    }

    @Test
    fun latestLikeStateWinsByUuidAndUrl() = runBlocking {
        log(ActionType.SONG_LIKED, "s1", at = 10, url = "https://y/1", downloadedAt = 111)
        // like then unlike (inserted out of order: createdAt decides)
        log(ActionType.SONG_UNLIKED, "s2", at = 30)
        log(ActionType.SONG_LIKED, "s2", at = 20, url = "https://y/2")
        // unlike then like again
        log(ActionType.SONG_UNLIKED, "s3", at = 15)
        log(ActionType.SONG_LIKED, "s3", at = 5, url = "https://y/3")
        log(ActionType.SONG_LIKED, "s3b", at = 40, url = "https://y/3")
        // already local under a different uuid (matched by url)
        log(ActionType.SONG_LIKED, "remote-4", at = 50, url = "https://y/4")
        db.songDao().addSong(
            Song(name = "4", artist = "a", length = 1, filePath = "f", artPath = "g", timeHeard = 0,
                downloadedAt = 1, url = "https://y/4", uuid = java.util.UUID.randomUUID())
        )

        assertEquals(
            listOf(
                SyncDownloadItem("https://y/3", "s3b", 5, title = "t", artist = "a"),
                SyncDownloadItem("https://y/1", "s1", 111, title = "t", artist = "a"),
            ),
            reconciler.missingLikedSongs()
        )
        assertFalse(reconciler.isLiked("s2", "https://y/2"))
        assertTrue(reconciler.isLiked(null, "https://y/3"))
        assertTrue(reconciler.isLiked("unknown", "https://unknown"))
    }
}
