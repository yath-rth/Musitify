package com.yatharth.musitify.network

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.data.repository.SyncGateway
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.engine.DownloadLibrary
import com.yatharth.musitify.engine.DownloadQueue
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.engine.SyncDownloadItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class SyncManagerTest {

    private class GatedGateway : SyncGateway {
        val pushGate = CompletableDeferred<Unit>()
        override suspend fun pushActions(onProgress: (done: Int, total: Int) -> Unit): Int {
            onProgress(0, 100)
            onProgress(50, 100)
            pushGate.await()
            onProgress(100, 100)
            return 100
        }

        override suspend fun pullActions(onApplyProgress: (done: Int, total: Int) -> Unit): Int {
            onApplyProgress(3, 3)
            return 3
        }
    }

    private val noDownloader = object : SongDownloader {
        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?) = error("unused")
    }

    private val noLibrary = object : DownloadLibrary {
        override suspend fun isInLibrary(url: String) = false
        override suspend fun persistSong(song: DownloadedSong) = Unit
        override suspend fun persistPlaylist(name: String, songUrls: List<String>) = Unit
        override suspend fun persistSyncedSong(song: DownloadedSong, item: SyncDownloadItem) = Unit
    }

    @Test
    fun statusFollowsPhasesAndRunsAreSingleFlight() = runBlocking {
        val dir = Files.createTempDirectory("musitify-syncmgr-test").toFile()
        val db = MusitifyDatabase.build(dir.resolve("t.db"))
        val queue = DownloadQueue(noDownloader, noLibrary, { dir })
        try {
            val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
            val actions = ActionRepository(db.syncActionDao(), SettingsRepository(db.settingsDao()))
            val songs = SongRepository(db.songDao(), actions, noDownloader, paths)
            val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
            val reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
            val gateway = GatedGateway()
            val manager = SyncManager(gateway, reconciler, queue)
            val seen = Collections.synchronizedList(mutableListOf<SyncStatus>())

            val job = manager.sync()!!
            assertEquals(SyncStatus.Pushing(50, 100), withTimeout(5_000) { manager.status.first { it == SyncStatus.Pushing(50, 100) } })
            assertNull(manager.sync(), "ignored while running")
            assertNull(manager.fetch(), "ignored while running")
            val result = async(start = CoroutineStart.UNDISPATCHED) { manager.results.first() }
            gateway.pushGate.complete(Unit)
            job.join()
            seen += result.await()

            val done = assertIs<SyncStatus.Done>(manager.status.value)
            assertEquals(100, done.pushed)
            assertEquals(3, done.pulled)
            assertEquals(0, done.queuedDownloads)
            assertEquals(done, seen.single())
            assertEquals("Synced: pushed 100, pulled 3, downloading 0", SyncManager.messageFor(done))

            // A new run is accepted once the previous one finished.
            manager.fetch()!!.join()
            assertEquals(0, assertIs<SyncStatus.Done>(manager.status.value).pushed)
        } finally {
            queue.shutdown()
            db.close()
            dir.deleteRecursively()
        }
    }
}
