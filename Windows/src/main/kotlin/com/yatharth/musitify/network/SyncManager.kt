package com.yatharth.musitify.network

import com.yatharth.musitify.data.repository.SyncGateway
import com.yatharth.musitify.data.repository.SyncLibraryReconciler
import com.yatharth.musitify.engine.DownloadJob
import com.yatharth.musitify.engine.DownloadQueue
import com.yatharth.musitify.engine.DownloadType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Where library sync is. [Pushing]/[Merging]/[Pulling]/[Applying] mean a run is in progress. */
sealed interface SyncStatus {
    data object Idle : SyncStatus
    data class Pushing(val done: Int, val total: Int) : SyncStatus

    /** Merging the server's library snapshot (`GET /sync`); total 0 while it is being fetched. */
    data class Merging(val done: Int, val total: Int) : SyncStatus
    data object Pulling : SyncStatus
    data class Applying(val done: Int, val total: Int) : SyncStatus

    /**
     * [queuedDownloads] = liked songs still missing locally that were handed to the download queue.
     * [merged] = new actions synthesised from the library snapshot; [snapshotError] is set when
     * `GET /sync` failed (actions were still pulled).
     */
    data class Done(
        val pushed: Int,
        val pulled: Int,
        val queuedDownloads: Int,
        val at: Long,
        val pushedFirst: Boolean = true,
        val merged: Int = 0,
        val snapshotError: String? = null,
    ) : SyncStatus
    data class Failed(val message: String, val at: Long) : SyncStatus

    val isRunning: Boolean get() = this is Pushing || this is Merging || this is Pulling || this is Applying
}

/**
 * Runs library sync outside any screen or dialog (own [scope], so closing Settings or recreating
 * a ViewModel never cancels it) and publishes its progress in [status].
 *
 * A run is push (batched) → merge the server's library snapshot (`GET /sync`, as REMOTE actions;
 * a failure is reported in [SyncStatus.Done.snapshotError] but doesn't stop the run) → pull +
 * apply → enqueue the liked songs still missing locally as one
 * SYNC download job. Songs are never downloaded inline, so a run finishes as soon as the action
 * log is applied; downloads progress in the queue ([syncJob]). Single-flight: [sync] / [fetch]
 * are ignored while a run is in progress.
 */
class SyncManager(
    private val gateway: SyncGateway,
    private val reconciler: SyncLibraryReconciler,
    private val downloadQueue: DownloadQueue,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Final status of every run (Done / Failed), emitted once per run; no replay. */
    private val _results = MutableSharedFlow<SyncStatus>(extraBufferCapacity = 8)
    val results: SharedFlow<SyncStatus> = _results.asSharedFlow()

    /** The active SYNC download job, else the most recent one; null when there is none. */
    val syncJob: StateFlow<DownloadJob?> = downloadQueue.jobs
        .map { jobs ->
            val sync = jobs.filter { it.type == DownloadType.SYNC }
            sync.lastOrNull { it.isActive } ?: sync.lastOrNull()
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val running = AtomicBoolean(false)

    /** Push, pull and queue missing downloads. Returns the run's job, or null if one is already running. */
    fun sync(): Job? = launchRun(push = true)

    /** Pull only (plus queueing missing downloads). Null if a run is already in progress. */
    fun fetch(): Job? = launchRun(push = false)

    private fun launchRun(push: Boolean): Job? {
        if (!running.compareAndSet(false, true)) return null
        return scope.launch {
            try {
                val result = try {
                    run(push)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SyncStatus.Failed(e.message ?: e.javaClass.simpleName, System.currentTimeMillis())
                }
                _status.value = result
                _results.tryEmit(result)
            } catch (e: CancellationException) {
                _status.value = SyncStatus.Idle
                throw e
            } finally {
                running.set(false)
            }
        }
    }

    private suspend fun run(push: Boolean): SyncStatus.Done {
        val pushed = if (push) {
            _status.value = SyncStatus.Pushing(0, 0)
            gateway.pushActions { done, total -> _status.value = SyncStatus.Pushing(done, total) }
        } else 0

        _status.value = SyncStatus.Merging(0, 0)
        var snapshotError: String? = null
        val merged = try {
            gateway.mergeSnapshot { done, total -> _status.value = SyncStatus.Merging(done, total) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            snapshotError = e.message ?: e.javaClass.simpleName
            System.err.println("SyncManager: $snapshotError")
            0
        }

        _status.value = SyncStatus.Pulling
        val pulled = gateway.pullActions { done, total -> _status.value = SyncStatus.Applying(done, total) }

        val missing = reconciler.missingLikedSongs()
        val queued = if (missing.isNotEmpty() && downloadQueue.enqueueSync(missing) != null) missing.size else 0
        return SyncStatus.Done(
            pushed, pulled, queued, System.currentTimeMillis(), pushedFirst = push,
            merged = merged, snapshotError = snapshotError,
        )
    }

    companion object {
        /** Toast text for a finished run (kept from the old HomeScreenViewModel messages). */
        fun messageFor(status: SyncStatus): String? = when (status) {
            is SyncStatus.Done -> buildString {
                append(if (status.pushedFirst) "Synced: pushed ${status.pushed}, pulled ${status.pulled}" else "Fetched: pulled ${status.pulled}")
                if (status.merged > 0) append(", merged ${status.merged} from library")
                append(", downloading ${status.queuedDownloads}")
                status.snapshotError?.let { append(" ($it)") }
            }
            is SyncStatus.Failed -> status.message
            else -> null
        }
    }
}
