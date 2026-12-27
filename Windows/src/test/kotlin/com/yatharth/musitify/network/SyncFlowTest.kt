package com.yatharth.musitify.network

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.LibraryDownloadAdapter
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.engine.DownloadQueue
import com.yatharth.musitify.engine.DownloadStatus
import com.yatharth.musitify.engine.DownloadType
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.service.RemoteChangesManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** End-to-end: MockWebServer → ActionController → SyncManager → DownloadQueue (fake downloader) → DB. */
class SyncFlowTest {
    private lateinit var dir: File
    private lateinit var db: MusitifyDatabase
    private lateinit var server: MockWebServer
    private lateinit var queue: DownloadQueue
    private lateinit var reconciler: SyncLibraryReconciler
    private lateinit var manager: SyncManager
    private val downloader = FakeDownloader()

    private class FakeDownloader : SongDownloader {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val failing = Collections.synchronizedSet(mutableSetOf<String>())
        @Volatile var gate: CompletableDeferred<Unit>? = null

        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?): DownloadedSong {
            calls += url
            gate?.await()
            if (url in failing) throw IOException("yt-dlp failed")
            outputDir.mkdirs()
            val name = url.substringAfterLast("/").replace(Regex("[^A-Za-z0-9_-]"), "_")
            val audio = File(outputDir, "$name.mp3").apply { writeText("x") }
            return DownloadedSong(url, "Title $name", "Title $name", "Artist", 1000, audio.absolutePath, null)
        }
    }

    @BeforeTest
    fun setUp(): Unit = runBlocking {
        dir = Files.createTempDirectory("musitify-syncflow-test").toFile()
        db = MusitifyDatabase.build(dir.resolve("t.db"))
        server = MockWebServer().apply {
            dispatcher = routes
            start()
        }
        val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        val settings = SettingsRepository(db.settingsDao())
        val actions = ActionRepository(db.syncActionDao(), settings)
        val songs = SongRepository(db.songDao(), actions, downloader, paths)
        val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
        reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
        queue = DownloadQueue(downloader, LibraryDownloadAdapter(songs, playlists, reconciler), { paths.songsDir })
        val remote = RemoteChangesManager(songs, playlists, db.songDao(), db.playlistDao(), db.songToPlaylistDao(), db.syncActionDao())
        val controller = ActionController(settings, actions, remote, OkHttpClient())
        manager = SyncManager(controller, reconciler, queue)
        settings.insertSetting("server_url", server.url("/").toString())
        settings.insertSetting("device_id", "dev-1")
    }

    @AfterTest
    fun tearDown() {
        queue.shutdown()
        server.close()
        db.close()
        dir.deleteRecursively()
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    /** Responses by path: `/actions` from [actionResponses] (FIFO), `/sync` from [snapshotResponses] (default: empty library). */
    private val actionResponses = java.util.concurrent.ConcurrentLinkedQueue<MockResponse>()
    private val snapshotResponses = java.util.concurrent.ConcurrentLinkedQueue<MockResponse>()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val routes = object : mockwebserver3.Dispatcher() {
        override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
            requests += "${request.method} ${request.url.encodedPath}"
            return when (request.url.encodedPath) {
                "/sync" -> snapshotResponses.poll() ?: ok("{}")
                "/actions" -> actionResponses.poll() ?: MockResponse.Builder().code(500).body("unexpected").build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    private fun enqueueActions(response: MockResponse) {
        actionResponses += response
    }

    private fun action(id: Int, type: ActionType, song: String? = null, playlist: String? = null, payload: String? = null, at: Long = 1000L + id): String {
        val p = payload?.let { "\"" + it.replace("\"", "\\\"") + "\"" } ?: "null"
        return """{"localId":$id,"actionUuid":"${UUID.randomUUID()}","type":"$type",""" +
            """"songUuid":${song?.let { "\"$it\"" } ?: "null"},"playlistUuid":${playlist?.let { "\"$it\"" } ?: "null"},""" +
            """"payload":$p,"createdAt":$at}"""
    }

    private fun actions(vararg a: String) = ok("""{"actions":[${a.joinToString(",")}]}""")

    private fun liked(url: String) = """{"url":"$url","title":"t","artist":"a","downloaded_at":42}"""

    private suspend fun runFetch(): SyncStatus {
        val job = manager.fetch()!!
        job.join()
        return manager.status.value
    }

    private suspend fun awaitSyncJobDone() = withTimeout(10_000) {
        queue.jobs.first { l -> l.any { it.type == DownloadType.SYNC } && l.none { it.type == DownloadType.SYNC && it.isActive } }
    }.last { it.type == DownloadType.SYNC }

    @Test
    fun pullFinishesBeforeDownloadsAndSongJoinsItsPlaylist() = runBlocking {
        val existing = db.songDao().addSong(
            Song(name = "old", artist = "a", length = 1, filePath = "f", artPath = "g", timeHeard = 0, downloadedAt = 1, url = "https://y/old", uuid = UUID.randomUUID())
        ).toInt()
        val playlistUuid = UUID.randomUUID().toString()
        val songUuid = UUID.randomUUID().toString()
        downloader.gate = CompletableDeferred()

        enqueueActions(actions(
            action(1, ActionType.PLAYLIST_CREATED, playlist = playlistUuid, payload = """{"name":"Gym","created_at":1}"""),
            action(2, ActionType.SONG_ADDED_TO_PLAYLIST, song = db.songDao().getSongById(existing)!!.uuid.toString(),
                playlist = playlistUuid, payload = """{"position":0}"""),
            action(3, ActionType.SONG_LIKED, song = songUuid, payload = liked("https://y/new")),
            action(4, ActionType.SONG_ADDED_TO_PLAYLIST, song = songUuid, playlist = playlistUuid, payload = """{"position":0,"added_on":9}"""),
        ))

        // The run completes while the download is still blocked.
        val done = assertIs<SyncStatus.Done>(withTimeout(10_000) { runFetch() })
        assertEquals(4, done.pulled)
        assertEquals(1, done.queuedDownloads)
        assertEquals("Fetched: pulled 4, downloading 1", SyncManager.messageFor(done))
        val job = queue.jobs.value.single()
        assertEquals(DownloadType.SYNC, job.type)
        assertEquals(DownloadQueue.SYNC_TITLE, job.title)
        assertTrue(job.isActive)
        assertNull(db.songDao().getSongByUrl("https://y/new"))

        downloader.gate!!.complete(Unit)
        assertEquals(DownloadStatus.COMPLETED, awaitSyncJobDone().status)

        val song = db.songDao().getSongByUrl("https://y/new")!!
        assertEquals(songUuid, song.uuid.toString())
        assertEquals(42L, song.downloadedAt)
        val playlist = db.playlistDao().getPlaylistByUuid(playlistUuid)!!
        val rels = db.songToPlaylistDao().getSongsInPlaylist(playlist.id)
        assertEquals(listOf(song.id to 0, existing to 1), rels.map { it.songId to it.position })
        assertTrue(db.syncActionDao().getUnsynced().isEmpty(), "no local action recorded for the synced song")
        assertTrue(reconciler.missingLikedSongs().isEmpty())
    }

    @Test
    fun likeThenUnlikeDownloadsNothing() = runBlocking {
        val s = UUID.randomUUID().toString()
        enqueueActions(actions(
            action(1, ActionType.SONG_LIKED, song = s, payload = liked("https://y/gone")),
            action(2, ActionType.SONG_UNLIKED, song = s),
        ))
        val done = assertIs<SyncStatus.Done>(runFetch())
        assertEquals(0, done.queuedDownloads)
        assertTrue(queue.jobs.value.isEmpty())
        assertTrue(downloader.calls.isEmpty())
    }

    @Test
    fun failedDownloadIsQueuedAgainOnNextSync() = runBlocking {
        downloader.failing += "https://y/flaky"
        enqueueActions(actions(
            action(1, ActionType.SONG_LIKED, song = UUID.randomUUID().toString(), payload = liked("https://y/flaky")),
            action(2, ActionType.SONG_LIKED, song = UUID.randomUUID().toString(), payload = liked("https://y/fine")),
        ))
        runFetch()
        val first = awaitSyncJobDone()
        assertEquals(DownloadStatus.COMPLETED, first.status)
        assertEquals(1, first.failed)
        assertEquals(listOf("https://y/flaky"), reconciler.missingLikedSongs().map { it.url })

        // Next sync (nothing new on the server; empty outbox → no push request) re-queues it.
        downloader.failing.clear()
        enqueueActions(actions())
        val job = manager.sync()!!
        job.join()
        val done = assertIs<SyncStatus.Done>(manager.status.value)
        assertEquals(0, done.pushed)
        assertEquals(1, done.queuedDownloads)
        assertEquals(listOf("GET /sync", "GET /actions", "GET /sync", "GET /actions"), requests.toList(), "only GETs were sent")
        withTimeout(10_000) { while (db.songDao().getSongByUrl("https://y/flaky") == null) kotlinx.coroutines.delay(20) }
        assertTrue(reconciler.missingLikedSongs().isEmpty())
    }

    @Test
    fun failedPullReportsFailure() = runBlocking {
        enqueueActions(MockResponse.Builder().code(503).body("down").build())
        val failed = assertIs<SyncStatus.Failed>(runFetch())
        assertTrue(failed.message.startsWith("Fetch failed: 503"))
        assertTrue(!manager.status.value.isRunning)
    }
}
