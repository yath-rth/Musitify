package com.yatharth.musitify.network

import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.LibraryDownloadAdapter
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.engine.DownloadQueue
import com.yatharth.musitify.engine.DownloadType
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.Downloader
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.service.RemoteChangesManager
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Replays saved server responses (`sync.json` = GET /sync, `actions.json` = GET /actions?lastFetchedActionId=0)
 * through MockWebServer into a TEMP database with a fake downloader, and prints the final library. Opt-in:
 *
 *   MUSITIFY_REPLAY_DIR=<dir with both files> ./gradlew test --tests "*RealDataReplayTest*"
 *
 * Optional MUSITIFY_REPLAY_REUSE_DIR=<music folder>: each song is first looked up there with the real
 * yt-dlp metadata call ([Downloader.findExisting], read-only) to count how many would be reused.
 * Nothing is ever written to that folder (fake downloads go to the temp dir; reused files are never deleted).
 */
class RealDataReplayTest {
    @Test
    fun replayRealServerData() {
        val src = System.getenv("MUSITIFY_REPLAY_DIR")?.let(::File) ?: return
        val reuseDir = System.getenv("MUSITIFY_REPLAY_REUSE_DIR")?.let(::File)
        val syncJson = File(src, "sync.json").readText()
        val actionsJson = File(src, "actions.json").readText()
        val dir = Files.createTempDirectory("musitify-replay").toFile()
        val db = MusitifyDatabase.build(dir.resolve("t.db"))
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += "${request.method} ${request.url.encodedPath}?${request.url.query}"
                    val ok = { body: String -> MockResponse.Builder().code(200).body(body).build() }
                    return when {
                        request.method != "GET" -> MockResponse.Builder().code(405).build()
                        request.url.encodedPath == "/sync" -> ok(syncJson)
                        request.url.encodedPath == "/actions" && request.url.queryParameter("lastFetchedActionId") == "0" -> ok(actionsJson)
                        request.url.encodedPath == "/actions" -> ok("""{"actions":[]}""")
                        else -> MockResponse.Builder().code(404).build()
                    }
                }
            }
            start()
        }
        val reused = AtomicInteger()
        val fresh = AtomicInteger()
        val real = Downloader()
        val downloader = object : SongDownloader {
            override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
            override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?): DownloadedSong {
                reuseDir?.let { real.findExisting(url.trim(), it) }?.let { reused.incrementAndGet(); return it }
                fresh.incrementAndGet()
                outputDir.mkdirs()
                val name = url.substringAfterLast("=").replace(Regex("[^A-Za-z0-9_-]"), "_")
                val audio = File(outputDir, "$name.mp3").apply { writeText("x") }
                return DownloadedSong(url, "T $name", "T $name", "A", 1000, audio.absolutePath, null)
            }
        }
        val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        val queue: DownloadQueue
        try {
            runBlocking {
                val settings = SettingsRepository(db.settingsDao())
                val actions = ActionRepository(db.syncActionDao(), settings)
                val songs = SongRepository(db.songDao(), actions, downloader, paths)
                val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
                val reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
                queue = DownloadQueue(downloader, LibraryDownloadAdapter(songs, playlists, reconciler), { paths.songsDir })
                val remote = RemoteChangesManager(songs, playlists, db.songDao(), db.playlistDao(), db.songToPlaylistDao(), db.syncActionDao())
                val manager = SyncManager(ActionController(settings, actions, remote, OkHttpClient()), reconciler, queue)
                settings.insertSetting("server_url", server.url("/").toString())
                settings.insertSetting("device_id", "replay-device")
                try {
                    manager.sync()!!.join()
                    val done = manager.status.value
                    println("REPLAY status: $done")
                    println("REPLAY toast: ${SyncManager.messageFor(done)}")
                    withTimeout(60 * 60_000) {
                        queue.jobs.first { l -> l.none { it.isActive } }
                    }
                    println("REPLAY sync job: ${queue.jobs.value.lastOrNull { it.type == DownloadType.SYNC }}")
                    // Second run: must be a no-op (nothing merged, nothing queued, nothing pushed).
                    manager.sync()!!.join()
                    println("REPLAY second run: ${manager.status.value}")

                    val allSongs = db.songDao().getAllSongsSuspend()
                    val allPlaylists = db.playlistDao().getAllPlaylistsSuspend()
                    val entries = allPlaylists.sumOf { db.songToPlaylistDao().getSongsInPlaylist(it.id).size }
                    println("REPLAY songs=${allSongs.size} playlists=${allPlaylists.size} entries=$entries reused=${reused.get()} fresh=${fresh.get()}")
                    allPlaylists.sortedBy { it.name }.forEach {
                        println("REPLAY   playlist '${it.name}': ${db.songToPlaylistDao().getSongsInPlaylist(it.id).size}")
                    }
                    println("REPLAY requests: ${requests.toList()}")
                    assertTrue(requests.none { !it.startsWith("GET ") }, "only GETs")
                    assertTrue(db.syncActionDao().getUnsynced().isEmpty(), "nothing to push")
                } finally {
                    queue.shutdown()
                }
            }
        } finally {
            server.close()
            db.close()
            dir.deleteRecursively()
        }
    }
}
