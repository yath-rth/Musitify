package com.yatharth.musitify.engine

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [Downloader.findExisting]: reuse `<base>.mp3` already in the folder, with a fake process runner. */
class DownloaderReuseTest {
    private lateinit var dir: File
    private val commands = Collections.synchronizedList(mutableListOf<List<String>>())

    /** The name yt-dlp computes for this (Windows-sanitised) title with the download template. */
    private val base = "ARE YOU OK？-Daniel Caesar-NA"

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("musitify-reuse-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun info(ext: String) = buildJsonObject {
        put("title", "ARE YOU OK?")
        put("uploader", "Daniel Caesar")
        putJsonArray("artists") { add("Daniel Caesar") }
        put("duration", 395)
        putJsonArray("requested_downloads") {
            addJsonObject { put("filepath", File(dir, "$base.$ext").absolutePath) }
        }
    }.toString()

    /** Metadata call → info with a .webm name; download call → writes `<base>.mp3` (so no ffmpeg). */
    private fun downloader(probe: Long?) = Downloader(
        ytDlp = { File("yt-dlp.exe") },
        ffmpeg = { throw IllegalStateException("no ffmpeg in tests") },
        retries = 1,
        retryDelayMs = 0,
        runProcess = { cmd, _ ->
            commands += cmd
            assertEquals(Downloader.OUTPUT_TEMPLATE, cmd[cmd.indexOf("-o") + 1])
            assertEquals(dir.absolutePath, cmd[cmd.indexOf("-P") + 1])
            if ("--skip-download" in cmd) {
                ProcessResult(0, info("webm") + "\n", "")
            } else {
                File(dir, "$base.mp3").writeText("fresh")
                ProcessResult(0, info("mp3") + "\n", "")
            }
        },
        probeDuration = { probe },
    )

    private fun downloads() = commands.count { "--no-simulate" in it }

    @Test
    fun existingMp3IsReusedWithoutDownloading() = runBlocking {
        File(dir, "$base.mp3").writeText("old audio")
        File(dir, "$base.webp").writeText("art")
        val song = downloader(probe = 395_123).downloadSong(" https://y/ok ", dir)
        assertTrue(song.reused)
        assertEquals(0, downloads())
        assertEquals(1, commands.size)
        assertEquals("https://y/ok", song.url)
        assertEquals(File(dir, "$base.mp3").absolutePath, song.audioPath)
        assertEquals(File(dir, "$base.webp").absolutePath, song.artPath)
        assertEquals("Daniel Caesar", song.artist)
        assertEquals(395_123, song.durationMs)
        assertEquals("old audio", File(dir, "$base.mp3").readText(), "file untouched")
    }

    @Test
    fun withoutFfprobeTheMetadataDurationIsUsed() = runBlocking {
        File(dir, "$base.mp3").writeText("old audio")
        val song = downloader(probe = null).downloadSong("https://y/ok", dir)
        assertTrue(song.reused)
        assertEquals(395_000, song.durationMs)
        assertEquals(null, song.artPath)
    }

    @Test
    fun missingEmptyOrUnreadableMp3IsDownloaded() = runBlocking {
        val missing = downloader(probe = 1).downloadSong("https://y/ok", dir)
        assertFalse(missing.reused)
        assertEquals(1, downloads())

        File(dir, "$base.mp3").writeText("")
        assertFalse(downloader(probe = 1).downloadSong("https://y/ok", dir).reused)
        assertEquals(2, downloads())

        File(dir, "$base.mp3").writeText("corrupt")
        assertFalse(downloader(probe = 0).downloadSong("https://y/ok", dir).reused)
        assertEquals(3, downloads())
    }

    @Test
    fun failingMetadataCallFallsBackToDownload() = runBlocking {
        File(dir, "$base.mp3").writeText("old audio")
        val d = Downloader(
            ytDlp = { File("yt-dlp.exe") },
            ffmpeg = { throw IllegalStateException("no ffmpeg") },
            retries = 1,
            retryDelayMs = 0,
            runProcess = { cmd, _ ->
                commands += cmd
                if ("--skip-download" in cmd) ProcessResult(1, "", "ERROR: offline") else ProcessResult(0, info("mp3"), "")
            },
            probeDuration = { 1 },
        )
        assertFalse(d.downloadSong("https://y/ok", dir).reused)
        assertEquals(1, downloads())
    }

    @Test
    fun reuseCanBeDisabled() = runBlocking {
        File(dir, "$base.mp3").writeText("old audio")
        val d = Downloader(
            ytDlp = { File("yt-dlp.exe") }, ffmpeg = { error("no") }, retries = 1, retryDelayMs = 0,
            runProcess = { cmd, _ -> commands += cmd; ProcessResult(0, info("mp3"), "") },
            reuseExisting = false,
        )
        assertFalse(d.downloadSong("https://y/ok", dir).reused)
        assertTrue(commands.none { "--skip-download" in it })
    }
}
