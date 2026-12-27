package com.yatharth.musitify.network

import com.yatharth.musitify.auth.AuthApi
import com.yatharth.musitify.auth.AuthInterceptor
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionExpiredAuthenticator
import com.yatharth.musitify.auth.SessionListener
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.auth.SignInKind
import com.yatharth.musitify.auth.TokenStore
import com.yatharth.musitify.data.MusitifyDatabase
import com.yatharth.musitify.data.entity.Playlist
import com.yatharth.musitify.data.entity.Song
import com.yatharth.musitify.data.entity.SongToPlaylist
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.LibraryDownloadAdapter
import com.yatharth.musitify.data.repository.PlaylistRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SongRepository
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.engine.DownloadQueue
import com.yatharth.musitify.engine.DownloadedSong
import com.yatharth.musitify.engine.EnginePaths
import com.yatharth.musitify.engine.PlaylistInfo
import com.yatharth.musitify.engine.SongDownloader
import com.yatharth.musitify.service.RemoteChangesManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * End to end against a real Musitify server: two "computers" (own database, token file and
 * device id) share one account. Skipped unless MUSITIFY_LIVE_SERVER is set, e.g.
 * `MUSITIFY_LIVE_SERVER=http://127.0.0.1:8091 gradlew test --tests '*LiveServerTest'`
 * (the server needs ALLOW_SIGNUP=true; the test creates a throwaway account).
 */
class LiveServerTest {
    private val server = System.getenv("MUSITIFY_LIVE_SERVER")
    private val devices = mutableListOf<Device>()

    private val fakeDownloader = object : SongDownloader {
        override suspend fun fetchPlaylist(playlistUrl: String): PlaylistInfo = error("unused")
        override suspend fun downloadSong(url: String, outputDir: File, onProgress: ((Float) -> Unit)?): DownloadedSong {
            outputDir.mkdirs()
            val audio = File(outputDir, "${url.hashCode()}.mp3").apply { writeText("x") }
            return DownloadedSong(url, "T", "T", "A", 1000, audio.absolutePath, null)
        }
    }

    private inner class Device(name: String) {
        val dir: File = Files.createTempDirectory("musitify-live-$name").toFile()
        val db = MusitifyDatabase.build(dir.resolve("t.db"))
        val settings = SettingsRepository(db.settingsDao())
        val actions = ActionRepository(db.syncActionDao(), settings)
        private val paths = EnginePaths(dir.resolve("songs"), dir.resolve("engine"), dir.resolve("covers"))
        private val songs = SongRepository(db.songDao(), actions, fakeDownloader, paths)
        private val playlists = PlaylistRepository(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), songs, actions, paths)
        private val reconciler = SyncLibraryReconciler(db.syncActionDao(), db.songDao(), db.playlistDao(), db.songToPlaylistDao(), playlists)
        val queue = DownloadQueue(fakeDownloader, LibraryDownloadAdapter(songs, playlists, reconciler), { paths.songsDir })
        private val tokens = TokenStore(dir.resolve("session.json"))
        lateinit var sessions: SessionManager
        private val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(tokens))
            .authenticator(SessionExpiredAuthenticator(lazy { sessions }))
            .build()
        private val remote = RemoteChangesManager(songs, playlists, db.songDao(), db.playlistDao(), db.songToPlaylistDao(), db.syncActionDao())
        val controller = ActionController(
            settings, actions, remote, client,
            accountLibrary = AccountLibrary(db.songDao(), db.playlistDao(), db.songToPlaylistDao(), actions),
        )
        val sync = SyncManager(controller, reconciler, queue, isSignedIn = { sessions.state.value is AuthState.SignedIn })
        var firstSync: Job? = null
        var kind: SignInKind? = null

        init {
            runBlocking { settings.insertSetting(SyncConfig.SERVER_URL_KEY, server!!) }
            sessions = SessionManager(tokens, AuthApi(client, settings), settings)
            sessions.listener = object : SessionListener {
                override fun onSignedIn(kind: SignInKind) {
                    this@Device.kind = kind
                    firstSync = sync.onSignedIn(kind)
                }
                override fun onSignedOut() = sync.onSignedOut()
            }
            devices += this
        }

        suspend fun addLocal(url: String, playlist: String?): Song {
            val id = db.songDao().addSong(
                Song(name = url, artist = "A", length = 1, filePath = "f", artPath = "a", timeHeard = 0,
                    downloadedAt = 1L, url = url, uuid = UUID.randomUUID())
            ).toInt()
            if (playlist != null) {
                val p = db.playlistDao().getPlaylistByName(playlist)
                    ?: db.playlistDao().addPlaylist(Playlist(name = playlist, createdAt = 1L, uuid = UUID.randomUUID()))
                        .let { db.playlistDao().getPlaylistById(it.toInt())!! }
                db.songToPlaylistDao().addSongToPlaylist(
                    SongToPlaylist(songId = id, playListId = p.id, position = 0, addedOn = 2L, song_uuid = db.songDao().getSongById(id)!!.uuid, playlist_uuid = p.uuid)
                )
            }
            return db.songDao().getSongById(id)!!
        }

        suspend fun awaitFirstSync(): SyncStatus {
            withTimeout(30_000) { firstSync!!.join() }
            return sync.status.value
        }
    }

    @AfterTest
    fun tearDown() {
        devices.forEach { it.queue.shutdown(); it.db.close(); it.dir.deleteRecursively() }
    }

    @Test
    fun twoComputersShareOneAccount(): Unit = runBlocking {
        assumeTrue("set MUSITIFY_LIVE_SERVER to run", !server.isNullOrBlank())
        val user = "live_" + UUID.randomUUID().toString().take(8)
        val password = "correct horse battery"
        val sharedUrl = "https://www.youtube.com/watch?v=live${UUID.randomUUID().toString().take(6)}"

        // Computer A: library made offline, then the account is created here.
        val a = Device("a")
        a.addLocal(sharedUrl, playlist = "Mix")
        a.addLocal("$sharedUrl-a-only", playlist = null)
        a.sessions.signUp(user, password)
        assertEquals(SignInKind.FIRST_ON_DEVICE, a.kind)
        val aDone = assertIs<SyncStatus.Done>(a.awaitFirstSync(), "A: ${a.sync.status.value}")
        assertEquals(4, aDone.pushed) // 2 likes, 1 playlist, 1 entry

        val snapshot = a.controller.fetchSnapshot()
        assertEquals(setOf(sharedUrl, "$sharedUrl-a-only"), snapshot.likedSongs.orEmpty().mapNotNull { it.url }.toSet())
        assertEquals(listOf("Mix"), snapshot.playlists.orEmpty().map { it.name })
        assertEquals(1, snapshot.playlist_songs.orEmpty().size)
        val serverSongId = snapshot.likedSongs!!.first { it.url == sharedUrl }.id

        // Computer B already has the shared song (its own id) and a playlist with the same name.
        val b = Device("b")
        b.addLocal(sharedUrl, playlist = "Mix")
        b.sessions.logIn(user, password)
        assertEquals(SignInKind.FIRST_ON_DEVICE, b.kind)
        assertIs<SyncStatus.Done>(b.awaitFirstSync(), "B: ${b.sync.status.value}")
        assertEquals(serverSongId, b.db.songDao().getSongByUrl(sharedUrl)!!.uuid.toString(), "B adopted the server's song id")
        assertEquals(1, b.db.playlistDao().getAllPlaylistsSuspend().size, "no duplicate Mix")
        assertTrue(b.actions.getUnsyncedActions().isEmpty(), "B's outbox drained: ${b.actions.getUnsyncedActions()}")
        assertEquals(2, b.sessions.devices().size)

        // A signs B out; B's next sync ends its session.
        val bId = b.sessions.devices().first { it.current }.device_id
        a.sessions.revokeDevice(bId)
        b.sync.sync()?.join()
        val bState = assertIs<AuthState.SignedOut>(b.sessions.state.value)
        assertTrue(bState.message != null)
        assertEquals(1, a.sessions.devices().size)

        a.sessions.logOut()
        assertIs<AuthState.SignedOut>(a.sessions.state.value)
    }
}
