package com.yatharth.musitify.engine

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Real yt-dlp check that [Downloader.findExisting] computes the same names as earlier downloads.
 * Read-only (metadata only, nothing is written). Opt-in:
 *
 *   MUSITIFY_REUSE_DIR=<folder with earlier downloads> MUSITIFY_REUSE_URLS=<url>,<url> ./gradlew test --tests "*DownloaderReuseSmokeTest*"
 */
class DownloaderReuseSmokeTest {
    @Test
    fun findsEarlierDownloads() {
        val dir = System.getenv("MUSITIFY_REUSE_DIR") ?: return // skipped unless opted in
        val urls = System.getenv("MUSITIFY_REUSE_URLS")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return
        val before = File(dir).list()?.toSet()
        val downloader = Downloader()
        val results = runBlocking { urls.map { it to downloader.findExisting(it, File(dir)) } }
        results.forEach { (url, song) -> println("REUSE $url -> ${song?.audioPath} art=${song?.artPath} ms=${song?.durationMs}") }
        assertTrue(results.all { it.second?.reused == true }, "not all found: $results")
        assertTrue(File(dir).list()?.toSet() == before, "folder must be untouched")
    }
}
