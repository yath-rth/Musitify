package com.yatharth.musitify.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

enum class SyncDownloadState {
    QUEUED, DOWNLOADING, DONE, FAILED;

    val isFinished get() = this == DONE || this == FAILED
}

data class SyncDownload(
    /** The song's url; unique within a batch. */
    val key: String,
    val title: String,
    val artist: String?,
    val state: SyncDownloadState = SyncDownloadState.QUEUED,
)

data class SyncDownloads(val items: List<SyncDownload> = emptyList()) {
    val total get() = items.size
    val finished get() = items.count { it.state.isFinished }
    val failed get() = items.count { it.state == SyncDownloadState.FAILED }
    val active get() = items.filter { it.state == SyncDownloadState.DOWNLOADING }
    val isActive get() = items.isNotEmpty() && finished < total
    val isEmpty get() = items.isEmpty()
}

/**
 * Songs that sync is downloading from the account (the first-sign-in import and songs other
 * devices liked), so the UI can show them. Entries stay until the whole batch is finished,
 * then clear a few seconds later; adding more meanwhile extends the batch.
 */
@Singleton
class SyncDownloadTracker @Inject constructor() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var clearJob: Job? = null

    private val _state = MutableStateFlow(SyncDownloads())
    val state: StateFlow<SyncDownloads> = _state.asStateFlow()

    fun enqueue(songs: List<SyncDownload>) {
        if (songs.isEmpty()) return
        synchronized(this) {
            clearJob?.cancel()
            _state.update { current ->
                val incoming = songs.associateBy { it.key }
                val known = current.items.map { it.key }.toSet()
                // A song that finished earlier in this batch and is queued again starts over.
                val kept = current.items.map { item ->
                    val again = incoming[item.key]
                    if (again != null && item.state.isFinished) again else item
                }
                current.copy(items = kept + songs.filter { it.key !in known })
            }
        }
    }

    fun started(key: String) = set(key, SyncDownloadState.DOWNLOADING)

    fun finished(key: String, success: Boolean) {
        set(key, if (success) SyncDownloadState.DONE else SyncDownloadState.FAILED)
        synchronized(this) {
            if (_state.value.isActive) return
            clearJob?.cancel()
            clearJob = scope.launch {
                delay(CLEAR_AFTER_MS)
                synchronized(this@SyncDownloadTracker) {
                    if (!_state.value.isActive) _state.value = SyncDownloads()
                }
            }
        }
    }

    /** Marks whatever of [keys] never finished (cancelled, or skipped) as failed. */
    fun abandon(keys: Collection<String>) {
        val unfinished = _state.value.items.filter {
            it.key in keys && !it.state.isFinished
        }
        unfinished.forEach { finished(it.key, success = false) }
    }

    /** Forgets everything at once (signing out). */
    fun clear() = synchronized(this) {
        clearJob?.cancel()
        _state.value = SyncDownloads()
    }

    private fun set(key: String, state: SyncDownloadState) = _state.update { current ->
        current.copy(items = current.items.map { if (it.key == key) it.copy(state = state) else it })
    }

    private companion object {
        const val CLEAR_AFTER_MS = 4_000L
    }
}
