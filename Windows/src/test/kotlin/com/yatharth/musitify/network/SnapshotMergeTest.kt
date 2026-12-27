package com.yatharth.musitify.network

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.entity.SyncAction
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
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET /sync` snapshot merge: MockWebServer → ActionController → SyncManager → DownloadQueue → DB. */
class SnapshotMergeTest {
    private lateinit var dir: File
    private lateinit var db: MusitifyDatabase
    private lateinit var server: MockWebServer
    private lateinit var queue: DownloadQueue
    private lateinit var reconciler: SyncLibraryReconciler
    private lateinit var manager: SyncManager
    private lateinit var actions: ActionRepository
    private val downloader = FakeDownloader()

    private val actionResponses = ConcurrentLinkedQueue<MockResponse>()
    private val snapshotResponses = ConcurrentLinkedQueue<MockResponse>()
    private val requests = Collections.synchronizedList(mutableListOf<String>())

    private class FakeDownloader : SongDownloader {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        @Volatile var gate: CompletableDeferred<Unit>? = null

        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?): DownloadedSong {
            calls += url
            gate?.await()
            outputDir.mkdirs()
            val name = url.substringAfterLast("/").replace(Regex("[^A-Za-z0-9_-]"), "_")
            val audio = File(outputDir, "$name.mp3").apply { writeText("x") }
            return DownloadedSong(url, "Title $name", "Title $name", "Artist", 1000, audio.absolutePath, null)
        }
    }

    @BeforeTest
    fun setUp(): Unit = runBlocking {
        dir = Files.createTempDirectory("musitify-snapshot-test").toFile()
        db = MusitifyDatabase.build(dir.resolve("t.db"))
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += "${request.method} ${request.url.encodedPath}"
                    return when (request.url.encodedPath) {
                        "/sync" -> snapshotResponses.poll() ?: ok("{}")
                        "/actions" -> if (request.method == "GET") actionResponses.poll() ?: ok("""{"actions":[]}""") else ok("saved")
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }
            start()
        }
        val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        val settings = SettingsRepository(db.settingsDao())
        actions = ActionRepository(db.syncActionDao(), settings)
        val songs = SongRepository(db.songDao(), actions, downloader, paths)
        val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
        reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
        queue = DownloadQueue(downloader, LibraryDownloadAdapter(songs, playlists, reconciler), { paths.songsDir })
        val remote = RemoteChangesManager(songs, playlists, db.songDao(), db.playlistDao(), db.songToPlaylistDao(), db.syncActionDao())
        manager = SyncManager(ActionController(settings, actions, remote, OkHttpClient()), reconciler, queue)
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

    private fun action(id: Int, type: ActionType, song: String? = null, playlist: String? = null, payload: String? = null, at: Long): String {
        val p = payload?.let { "\"" + it.replace("\"", "\\\"") + "\"" } ?: "null"
        return """{"localId":$id,"actionUuid":"${UUID.randomUUID()}","type":"$type",""" +
            """"songUuid":${song?.let { "\"$it\"" } ?: "null"},"playlistUuid":${playlist?.let { "\"$it\"" } ?: "null"},""" +
            """"payload":$p,"createdAt":$at}"""
    }

    private fun actions(vararg a: String) = ok("""{"actions":[${a.joinToString(",")}]}""")

    private fun song(id: String, url: String, at: Long) =
        """{"id":"$id","title":"T $id","artist":"A","url":"$url","downloaded_at":$at}"""

    private fun playlist(id: String, name: String, at: Long) = """{"id":"$id","name":"$name","created_on":$at}"""

    private fun entry(playlist: String, song: String, pos: Int, at: Long) =
        """{"playlist_id":"$playlist","song_id":"$song","position":$pos,"added_on":$at}"""

    private suspend fun runFetch(): SyncStatus.Done {
        manager.fetch()!!.join()
        return assertIs<SyncStatus.Done>(manager.status.value)
    }

    private suspend fun awaitSyncJobDone() = withTimeout(10_000) {
        queue.jobs.first { l -> l.any { it.type == DownloadType.SYNC } && l.none { it.type == DownloadType.SYNC && it.isActive } }
    }.last { it.type == DownloadType.SYNC }

    private suspend fun playlistUrls(uuid: String): List<String> {
        val p = db.playlistDao().getPlaylistByUuid(uuid) ?: return emptyList()
        return db.songToPlaylistDao().getSongsInPlaylist(p.id).sortedBy { it.position }
            .map { db.songDao().getSongById(it.songId)!!.url }
    }

    @Test
    fun snapshotMergeHonoursLaterUnlikeDeleteAndRemove() = runBlocking {
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        val c = UUID.randomUUID().toString()
        val dServer = UUID.randomUUID().toString()
        val p1 = UUID.randomUUID().toString()
        val p2 = UUID.randomUUID().toString()
        // D is already local under another uuid: the server reused its own id for the url.
        db.songDao().addSong(
            Song(name = "d", artist = "a", length = 1, filePath = "f", artPath = "g", timeHeard = 0, downloadedAt = 1, url = "https://y/d", uuid = UUID.randomUUID())
        )
        val snapshot = """{"likedSongs":[${song(a, "https://y/a", 100)},${song(b, "https://y/b", 200)},""" +
            """${song(c, "https://y/c", 300)},${song(dServer, "https://y/d", 50)}],""" +
            """"playlists":[${playlist(p1, "Gym", 10)},${playlist(p2, "Old", 20)}],""" +
            """"playlist_songs":[${entry(p1, a, 0, 400)},${entry(p1, c, 1, 400)},${entry(p1, dServer, 2, 400)},${entry(p2, a, 0, 400)}],""" +
            """"extra":"ignored"}"""
        snapshotResponses += ok(snapshot)
        actionResponses += actions(
            action(1, ActionType.SONG_UNLIKED, song = b, at = 1_000),
            action(2, ActionType.PLAYLIST_DELETED, playlist = p2, at = 2_000),
            action(3, ActionType.SONG_REMOVED_FROM_PLAYLIST, song = c, playlist = p1, at = 3_000),
        )
        downloader.gate = CompletableDeferred()

        val done = runFetch()
        assertEquals(10, done.merged)
        assertEquals(3, done.pulled)
        assertNull(done.snapshotError)
        assertEquals(2, done.queuedDownloads)
        assertEquals("Fetched: pulled 3, merged 10 from library, downloading 2", SyncManager.messageFor(done))
        assertEquals(setOf("https://y/a", "https://y/c"), reconciler.missingLikedSongs().map { it.url }.toSet())
        // The local song joined its playlist during the merge (resolved by url).
        assertEquals(listOf("https://y/d"), playlistUrls(p1))
        assertNull(db.playlistDao().getPlaylistByUuid(p2), "deleted playlist hidden")

        downloader.gate!!.complete(Unit)
        assertEquals(DownloadStatus.COMPLETED, awaitSyncJobDone().status)
        assertEquals(setOf("https://y/a", "https://y/c"), downloader.calls.toSet())

        assertEquals(setOf("https://y/a", "https://y/c", "https://y/d"), db.songDao().getAllSongsSuspend().map { it.url }.toSet())
        assertEquals(listOf("https://y/a", "https://y/d"), playlistUrls(p1), "C was removed later; order kept")
        assertEquals(listOf(p1), db.playlistDao().getAllPlaylistsSuspend().map { it.uuid.toString() })

        // Re-merge (same snapshot, nothing new) is a no-op.
        snapshotResponses += ok(snapshot)
        val again = runFetch()
        assertEquals(0, again.merged)
        assertEquals(0, again.queuedDownloads)
        assertNull(db.playlistDao().getPlaylistByUuid(p2))
        assertEquals(listOf("https://y/a", "https://y/d"), playlistUrls(p1))

        // Snapshot actions are never pushed: everything is synced, a full sync sends no POST.
        assertTrue(db.syncActionDao().getUnsynced().isEmpty())
        assertTrue(db.syncActionDao().getAll().count { it.actionUuid.startsWith("snapshot:") } == 10)
        manager.sync()!!.join()
        assertTrue(requests.none { it.startsWith("POST") }, "no push: $requests")
    }

    @Test
    fun snapshotDoesNotResurrectPlaylistDeletedInTheLog() = runBlocking {
        val p = UUID.randomUUID().toString()
        actionResponses += actions(
            action(1, ActionType.PLAYLIST_CREATED, playlist = p, payload = """{"name":"Gone","created_at":10}""", at = 10),
            action(2, ActionType.PLAYLIST_DELETED, playlist = p, at = 20),
        )
        runFetch()
        assertNull(db.playlistDao().getPlaylistByUuid(p))

        snapshotResponses += ok("""{"likedSongs":[],"playlists":[${playlist(p, "Gone", 10)}],"playlist_songs":[]}""")
        assertEquals(1, runFetch().merged)
        assertNull(db.playlistDao().getPlaylistByUuid(p), "older snapshot create must not undo the delete")
    }

    @Test
    fun snapshotUuidsAreNeverPushedEvenIfUnsynced() = runBlocking {
        db.syncActionDao().insert(SyncAction(actionUuid = "snapshot:like:x", type = ActionType.SONG_LIKED, payload = "{}", isSynced = false))
        val done = assertIs<SyncStatus.Done>(manager.sync()!!.let { it.join(); manager.status.value })
        assertEquals(0, done.pushed)
        assertTrue(requests.none { it.startsWith("POST") })
    }

    @Test
    fun failedSnapshotStillPullsActions() = runBlocking {
        snapshotResponses += MockResponse.Builder().code(500).body("Error while fetching library").build()
        val s = UUID.randomUUID().toString()
        actionResponses += actions(
            action(1, ActionType.SONG_LIKED, song = s, payload = """{"url":"https://y/x","title":"t","artist":"a","downloaded_at":1}""", at = 5),
        )
        val done = runFetch()
        assertEquals(1, done.pulled)
        assertEquals(1, done.queuedDownloads)
        val error = assertNotNull(done.snapshotError)
        assertTrue(error.startsWith("Library snapshot failed: 500"), error)
        assertTrue(SyncManager.messageFor(done)!!.endsWith("($error)"))
    }
}
