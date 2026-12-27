package com.yatharth.musitify.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class DownloadType { SONG, PLAYLIST, SYNC }

/**
 * One song a [DownloadType.SYNC] job must fetch: the server's song [url], the song's uuid from the
 * action log ([songUuid], null when unknown) and its original `downloaded_at`.
 * Plain values so the engine stays free of Room types.
 */
data class SyncDownloadItem(
    val url: String,
    val songUuid: String?,
    val downloadedAt: Long,
    /** Title / artist from the like's payload, shown until the download reports its own. */
    val title: String? = null,
    val artist: String? = null,
)

/** One song of a [DownloadType.SYNC] job as the UI shows it. */
data class SyncItemProgress(
    val url: String,
    val title: String?,
    val artist: String?,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    /** yt-dlp progress 0..1 while RUNNING, null = indeterminate. */
    val progress: Float? = null,
    val error: String? = null,
)

enum class DownloadStatus { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED }

data class DownloadJob(
    val id: Long,
    val url: String,
    val type: DownloadType,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val completed: Int = 0,
    val total: Int = 0,          // 0 = unknown / indeterminate
    val error: String? = null,
    /** Playlist / sync jobs: number of songs that failed (job can still be COMPLETED). */
    val failed: Int = 0,
    /** Single-song jobs: yt-dlp download progress 0..1, null = indeterminate. */
    val progress: Float? = null,
    /**
     * Song or playlist name once known, so the UI never has to show the URL.
     * Sync jobs: [DownloadQueue.SYNC_TITLE].
     */
    val title: String? = null,
    /** SYNC jobs: every song of the job, in queue order. */
    val items: List<SyncItemProgress> = emptyList(),
) {
    val isActive get() = status == DownloadStatus.QUEUED || status == DownloadStatus.RUNNING
}

/**
 * Persistence hooks the data layer plugs in (keeps the engine independent of Room entities).
 * All methods are called from background coroutines.
 */
interface DownloadLibrary {
    /** True if a song with this URL is already in the library (download is skipped). */
    suspend fun isInLibrary(url: String): Boolean

    /** Store a freshly downloaded song (Android: legacy merge + insert + sync action). */
    suspend fun persistSong(song: DownloadedSong)

    /**
     * Create (or reuse by name, as Android) the playlist [name] and append the songs identified by
     * [songUrls] — every playlist entry now in the library (pre-existing and newly downloaded),
     * in playlist order. Called only when [songUrls] is non-empty.
     */
    suspend fun persistPlaylist(name: String, songUrls: List<String>)

    /**
     * Store a song downloaded by a [DownloadType.SYNC] job (it came from the server: no new
     * SONG_LIKED action). [item] carries the server uuid and `downloaded_at`.
     */
    suspend fun persistSyncedSong(song: DownloadedSong, item: SyncDownloadItem)
}

/**
 * Port of Android `DownloadsManager`: in-memory job list, [maxParallel] workers (2), playlist
 * jobs download up to [playlistConcurrency] (5) songs concurrently, enqueue de-dupes identical
 * trimmed URLs that are QUEUED/RUNNING, cancel/retry/clearFinished.
 *
 * Fixes vs Android: single-song failures are FAILED (not COMPLETED); cancel kills yt-dlp/ffmpeg;
 * playlist progress counts already-owned songs as completed; playlist songs keep playlist order.
 */
class DownloadQueue(
    private val downloader: SongDownloader,
    private val library: DownloadLibrary,
    private val songsDir: () -> File,
    private val maxParallel: Int = 2,
    private val playlistConcurrency: Int = 5,
    /** Optional: runs before each job (e.g. YtDlpUpdater.updateIfDue). Errors are ignored. */
    private val beforeJob: (suspend () -> Unit)? = null,
    /**
     * A sync song that failed is not queued again by [enqueueSync] for this long (automatic sync
     * polls often; [retry] bypasses it). 0 = no cooldown.
     */
    private val syncFailureCooldownMs: Long = 0,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _jobs = MutableStateFlow<List<DownloadJob>>(emptyList())
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    private val queue = Channel<Long>(Channel.UNLIMITED)
    private val running = ConcurrentHashMap<Long, Job>()
    private val nextId = AtomicLong(1)

    /** Items of each SYNC job (by job id). Guarded by [syncLock]. */
    private val syncWork = HashMap<Long, SyncWork>()
    private val syncLock = Any()

    /** url → when its last sync download failed. Guarded by [syncLock]. */
    private val syncFailedAt = HashMap<String, Long>()

    private class SyncWork(items: List<SyncDownloadItem>) {
        val items = items.toMutableList()
        val urls = items.mapTo(HashSet()) { it.url }
        var next = 0
        var inFlight = 0
        /** Set when the job stopped taking items; later [enqueueSync] calls start a new job. */
        var closed = false
        /** Poked whenever items are appended or one finishes. */
        val signal = Channel<Unit>(Channel.CONFLATED)
    }

    init {
        repeat(maxParallel) {
            scope.launch { for (id in queue) process(id) }
        }
    }

    /** Returns false if the same URL is already queued or running (or blank). */
    fun enqueueSong(url: String): Boolean = enqueue(url, DownloadType.SONG)

    fun enqueuePlaylist(url: String): Boolean = enqueue(url, DownloadType.PLAYLIST)

    /**
     * Queues songs pulled by library sync. At most one SYNC job is active: while one is
     * QUEUED/RUNNING the items it doesn't have yet (by url) are appended to it and its total grows.
     * Returns the id of the job holding the items, or null when there is nothing to download.
     * Songs whose download failed less than [syncFailureCooldownMs] ago are left out. A new job
     * replaces the finished SYNC jobs before it (their missing songs are in the new one anyway).
     */
    fun enqueueSync(items: List<SyncDownloadItem>): Long? {
        synchronized(syncLock) {
            val now = System.currentTimeMillis()
            syncFailedAt.values.removeAll { now - it >= syncFailureCooldownMs }
            val clean = items
                .map { it.copy(url = it.url.trim()) }
                .filter { it.url.isNotEmpty() && it.url !in syncFailedAt }
                .distinctBy { it.url }
            return enqueueSyncLocked(clean)
        }
    }

    /** Holds (re-entrant) [syncLock]. */
    private fun enqueueSyncLocked(clean: List<SyncDownloadItem>): Long? {
        synchronized(syncLock) {
            val active = _jobs.value.firstOrNull { it.type == DownloadType.SYNC && it.isActive }
            val work = active?.let { syncWork[it.id] }
            if (active != null && work != null && !work.closed) {
                val added = clean.filter { work.urls.add(it.url) }
                if (added.isNotEmpty()) {
                    work.items += added
                    update(active.id) { it.copy(total = work.items.size, items = it.items + added.map(::progressOf)) }
                    work.signal.trySend(Unit)
                }
                return active.id
            }
            if (clean.isEmpty()) return null
            val id = nextId.getAndIncrement()
            syncWork[id] = SyncWork(clean)
            _jobs.update { list ->
                val superseded = list.filter { it.type == DownloadType.SYNC && !it.isActive }.map { it.id }.toSet()
                syncWork.keys.removeAll(superseded)
                list.filter { it.id !in superseded } + DownloadJob(
                    id = id, url = SYNC_URL, type = DownloadType.SYNC, total = clean.size, title = SYNC_TITLE,
                    items = clean.map(::progressOf),
                )
            }
            queue.trySend(id)
            return id
        }
    }

    fun cancel(id: Long) {
        synchronized(syncLock) { syncWork[id]?.closed = true }
        // QUEUED → CANCELLED directly (worker skips it); RUNNING → cancel the task, whose catch
        // block flips it to CANCELLED after killing the subprocess.
        update(id) { if (it.status == DownloadStatus.QUEUED) it.copy(status = DownloadStatus.CANCELLED) else it }
        running[id]?.cancel()
    }

    fun retry(id: Long) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        if (job.type == DownloadType.SYNC) {
            retrySync(job)
            return
        }
        if (job.status != DownloadStatus.FAILED && job.status != DownloadStatus.CANCELLED) return
        update(id) {
            it.copy(status = DownloadStatus.QUEUED, completed = 0, total = 0, error = null, failed = 0, progress = null)
        }
        queue.trySend(id)
    }

    /**
     * SYNC jobs can also be retried when they COMPLETED with failures. Items already in the
     * library are skipped when it runs again, so only the missing ones are downloaded. If another
     * SYNC job is active, the items are merged into it instead.
     */
    private fun retrySync(job: DownloadJob) {
        val retryable = job.status == DownloadStatus.FAILED || job.status == DownloadStatus.CANCELLED ||
            (job.status == DownloadStatus.COMPLETED && job.failed > 0)
        if (!retryable) return
        synchronized(syncLock) {
            val work = syncWork[job.id] ?: return
            work.items.forEach { syncFailedAt.remove(it.url) }
            val other = _jobs.value.any { it.type == DownloadType.SYNC && it.isActive && it.id != job.id }
            if (other) {
                syncWork.remove(job.id)
                _jobs.update { list -> list.filter { it.id != job.id } }
                enqueueSyncLocked(work.items.toList())
                return
            }
            syncWork[job.id] = SyncWork(work.items)
            update(job.id) {
                it.copy(
                    status = DownloadStatus.QUEUED, completed = 0, total = work.items.size,
                    error = null, failed = 0, progress = null, items = work.items.map(::progressOf),
                )
            }
        }
        queue.trySend(job.id)
    }

    /** Removes one finished job, e.g. after the UI has announced it. */
    fun dismiss(id: Long) {
        _jobs.update { list -> list.filter { it.id != id || it.isActive } }
        synchronized(syncLock) {
            if (_jobs.value.none { it.id == id }) syncWork.remove(id)
        }
    }

    fun clearFinished() {
        _jobs.update { list -> list.filter { it.isActive } }
        synchronized(syncLock) {
            val live = _jobs.value.mapTo(HashSet()) { it.id }
            syncWork.keys.retainAll(live)
        }
    }

    /** Cancels everything (app shutdown). */
    fun shutdown() {
        scope.cancel()
    }

    private fun enqueue(url: String, type: DownloadType): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        var newId = -1L
        _jobs.update { list ->
            if (list.any { it.url == trimmed && it.isActive }) {
                newId = -1L
                list
            } else {
                newId = nextId.getAndIncrement()
                list + DownloadJob(id = newId, url = trimmed, type = type)
            }
        }
        if (newId < 0) return false
        queue.trySend(newId)
        return true
    }

    private suspend fun process(id: Long) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        if (job.status != DownloadStatus.QUEUED) return // cancelled while waiting

        // Register the task before flipping to RUNNING so cancel() can never miss it.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                beforeJob?.let { runCatching { it() }.onFailure { e -> if (e is CancellationException) throw e } }
                when (job.type) {
                    DownloadType.SONG -> downloadSingle(id, job.url)
                    DownloadType.PLAYLIST -> downloadPlaylist(id, job.url)
                    DownloadType.SYNC -> downloadSync(id)
                }
                update(id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        completed = if (it.total > 0) it.total else 1,
                        total = if (it.total > 0) it.total else 1,
                        progress = null,
                    )
                }
            } catch (e: CancellationException) {
                synchronized(syncLock) { syncWork[id]?.closed = true }
                update(id) { it.copy(status = DownloadStatus.CANCELLED, progress = null) }
                throw e
            } catch (e: Exception) {
                synchronized(syncLock) { syncWork[id]?.closed = true }
                update(id) {
                    it.copy(status = DownloadStatus.FAILED, error = e.message ?: "Unknown error", progress = null)
                }
            }
        }
        running[id] = task
        var startIt = false
        _jobs.update { list ->
            startIt = false
            list.map {
                if (it.id == id && it.status == DownloadStatus.QUEUED) {
                    startIt = true
                    it.copy(status = DownloadStatus.RUNNING)
                } else it
            }
        }
        if (startIt) {
            task.start()
            task.join()
        } else {
            task.cancel() // cancelled between the check above and now
        }
        running.remove(id)
    }

    private suspend fun downloadSingle(id: Long, url: String) {
        if (library.isInLibrary(url)) return
        val song = downloader.downloadSong(url, songsDir()) { p ->
            update(id) { if (it.status == DownloadStatus.RUNNING) it.copy(progress = p) else it }
        }
        library.persistSong(song)
        update(id) { it.copy(title = song.normalizedName) }
    }

    private suspend fun downloadPlaylist(id: Long, url: String) {
        val info = downloader.fetchPlaylist(url)
        val urls = info.urls.distinct()
        val total = urls.size
        val owned = urls.filter { library.isInLibrary(it) }.toSet()
        val completed = AtomicInteger(owned.size)
        val failed = AtomicInteger(0)
        update(id) { it.copy(title = info.name, completed = completed.get(), total = total) }

        val semaphore = Semaphore(playlistConcurrency)
        val outDir = songsDir()
        val ok: List<String?> = coroutineScope {
            urls.map { u ->
                async {
                    if (u in owned) return@async u
                    semaphore.withPermit {
                        try {
                            library.persistSong(downloader.downloadSong(u, outDir))
                            u
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failed.incrementAndGet()
                            null
                        } finally {
                            val c = completed.incrementAndGet()
                            update(id) { it.copy(completed = c, total = total, failed = failed.get()) }
                        }
                    }
                }
            }.awaitAll()
        }
        val present = ok.filterNotNull()
        if (present.isEmpty()) {
            if (total == 0) throw IllegalStateException("Playlist is empty")
            throw IllegalStateException("All ${failed.get()} songs failed to download")
        }
        library.persistPlaylist(info.name, present)
    }

    companion object {
        /** Title shown for [DownloadType.SYNC] jobs. */
        const val SYNC_TITLE = "Downloading from your library"

        /** Placeholder [DownloadJob.url] of SYNC jobs (they have no single URL). */
        const val SYNC_URL = "musitify://library-sync"
    }

    /**
     * Downloads every item of SYNC job [id] (up to [playlistConcurrency] at once), including
     * items appended while it runs. Items already in the library count as completed. Some
     * failures → COMPLETED with `failed > 0`; FAILED only when every item failed.
     */
    private suspend fun downloadSync(id: Long) {
        val work = synchronized(syncLock) { syncWork[id] }
            ?: throw IllegalStateException("Sync job has no items")
        val completed = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val initialTotal = synchronized(syncLock) { work.items.size }
        update(id) { it.copy(title = SYNC_TITLE, completed = 0, failed = 0, total = initialTotal) }

        val semaphore = Semaphore(playlistConcurrency)
        val outDir = songsDir()
        coroutineScope {
            while (true) {
                val item: SyncDownloadItem? = synchronized(syncLock) {
                    if (work.next < work.items.size) {
                        work.items[work.next++]
                    } else {
                        if (work.inFlight == 0) work.closed = true
                        null
                    }
                }
                if (item == null) {
                    if (synchronized(syncLock) { work.closed }) break
                    work.signal.receive()
                    continue
                }
                semaphore.acquire()
                synchronized(syncLock) { work.inFlight++ }
                launch {
                    try {
                        if (!library.isInLibrary(item.url)) {
                            updateItem(id, item.url) { it.copy(status = DownloadStatus.RUNNING) }
                            val song = downloader.downloadSong(item.url, outDir) { p ->
                                updateItem(id, item.url) { if (it.status == DownloadStatus.RUNNING) it.copy(progress = p) else it }
                            }
                            library.persistSyncedSong(song, item)
                            updateItem(id, item.url) {
                                it.copy(
                                    status = DownloadStatus.COMPLETED, progress = null,
                                    title = it.title ?: song.normalizedName, artist = it.artist ?: song.artist,
                                )
                            }
                        } else {
                            updateItem(id, item.url) { it.copy(status = DownloadStatus.COMPLETED, progress = null) }
                        }
                    } catch (e: CancellationException) {
                        updateItem(id, item.url) { it.copy(status = DownloadStatus.CANCELLED, progress = null) }
                        throw e
                    } catch (e: Exception) {
                        System.err.println("DownloadQueue: sync download failed for ${item.url}: ${e.message}")
                        failed.incrementAndGet()
                        if (syncFailureCooldownMs > 0) {
                            synchronized(syncLock) { syncFailedAt[item.url] = System.currentTimeMillis() }
                        }
                        updateItem(id, item.url) {
                            it.copy(status = DownloadStatus.FAILED, progress = null, error = e.message ?: "Download failed")
                        }
                    } finally {
                        val c = completed.incrementAndGet()
                        val total = synchronized(syncLock) {
                            work.inFlight--
                            work.items.size
                        }
                        update(id) { it.copy(completed = c, total = total, failed = failed.get()) }
                        semaphore.release()
                        work.signal.trySend(Unit)
                    }
                }
            }
        }
        val f = failed.get()
        if (f > 0 && f == synchronized(syncLock) { work.items.size }) {
            throw IllegalStateException(if (f == 1) "The song failed to download" else "All $f songs failed to download")
        }
    }

    private fun progressOf(item: SyncDownloadItem) =
        SyncItemProgress(url = item.url, title = item.title, artist = item.artist)

    private fun updateItem(id: Long, url: String, transform: (SyncItemProgress) -> SyncItemProgress) {
        update(id) { job -> job.copy(items = job.items.map { if (it.url == url) transform(it) else it }) }
    }

    private fun update(id: Long, transform: (DownloadJob) -> DownloadJob) {
        _jobs.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }
}
