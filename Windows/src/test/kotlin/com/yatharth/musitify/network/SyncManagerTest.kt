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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    /** Counts runs; the first [failFirst] pushes throw an IOException (server unreachable). */
    private class CountingGateway(private val failFirst: Int = 0) : SyncGateway {
        val pushes = AtomicInteger(0)
        val pulls = AtomicInteger(0)
        val merges = AtomicInteger(0)
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun pushActions(onProgress: (done: Int, total: Int) -> Unit): Int {
            gate?.await()
            if (pushes.incrementAndGet() <= failFirst) throw IOException("connect refused")
            return 1
        }
        override suspend fun pullActions(onApplyProgress: (done: Int, total: Int) -> Unit): Int {
            pulls.incrementAndGet()
            return 0
        }
        override suspend fun mergeSnapshot(onProgress: (done: Int, total: Int) -> Unit): Int {
            merges.incrementAndGet()
            return 0
        }
    }

    private fun withManager(
        gateway: SyncGateway,
        pending: MutableStateFlow<Int> = MutableStateFlow(0),
        block: suspend (SyncManager) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("musitify-syncmgr-auto").toFile()
        val db = MusitifyDatabase.build(dir.resolve("t.db"))
        val queue = DownloadQueue(noDownloader, noLibrary, { dir })
        try {
            val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
            val actions = ActionRepository(db.syncActionDao(), SettingsRepository(db.settingsDao()))
            val songs = SongRepository(db.songDao(), actions, noDownloader, paths)
            val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
            val reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
            val manager = SyncManager(
                gateway, reconciler, queue,
                pendingChanges = pending,
                pollInterval = 1.hours,
                pushDebounce = 100.milliseconds,
                retryBase = 100.milliseconds,
                retryMax = 200.milliseconds,
            )
            block(manager)
        } finally {
            queue.shutdown()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun startPollsAndLocalChangesArePushedAutomatically() {
        val gateway = CountingGateway()
        val pending = MutableStateFlow(0)
        withManager(gateway, pending) { manager ->
            manager.start()
            // Startup run (snapshot merged on the first automatic run).
            withTimeout(5_000) { while (gateway.pulls.get() < 1 || manager.status.value.isRunning) delay(10) }
            assertEquals(1, gateway.merges.get())
            assertIs<SyncStatus.Done>(manager.status.value)

            pending.value = 1
            pending.value = 2 // debounced into one run
            withTimeout(5_000) { while (gateway.pushes.get() < 2 || manager.status.value.isRunning) delay(10) }
            delay(300)
            assertEquals(2, gateway.pushes.get())
            assertEquals(1, gateway.merges.get(), "the snapshot is not re-merged on every run")
        }
    }

    @Test
    fun requestsDuringARunAreCoalescedIntoOneMoreRun() {
        val gateway = CountingGateway().apply { gate = CompletableDeferred() }
        withManager(gateway) { manager ->
            manager.requestSync()
            withTimeout(5_000) { manager.status.first { it.isRunning } }
            repeat(5) { manager.requestSync() }
            gateway.gate!!.complete(Unit)
            withTimeout(5_000) { while (gateway.pulls.get() < 2 || manager.status.value.isRunning) delay(10) }
            delay(300)
            assertEquals(2, gateway.pulls.get(), "one run, then exactly one coalesced run")
        }
    }

    @Test
    fun unreachableServerIsRetriedWithBackoff() {
        val gateway = CountingGateway(failFirst = 2)
        withManager(gateway) { manager ->
            manager.requestSync()
            val failed = withTimeout(5_000) { manager.status.first { it is SyncStatus.Failed } }
            assertIs<SyncStatus.Failed>(failed)
            assertTrue(failed.offline)
            assertTrue(failed.retryAt != null)
            withTimeout(5_000) { manager.status.first { it is SyncStatus.Done } }
            assertEquals(3, gateway.pushes.get())
        }
    }
}
