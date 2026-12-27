package com.yatharth.musitify.network

import com.yatharth.musitify.auth.SignInKind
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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
    /**
     * A run failed. [offline] = the server could not be reached (no HTTP answer); [retryAt] = when
     * the automatic retry is due (null when none is scheduled). Queued changes stay in the outbox.
     */
    data class Failed(
        val message: String,
        val at: Long,
        val offline: Boolean = false,
        val retryAt: Long? = null,
    ) : SyncStatus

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
 *
 * Automatic sync ([start]): every change recorded in the outbox ([pendingChanges]) is pushed
 * after a short debounce, and the server is polled every [pollInterval] (plus [onAppFocused]).
 * Requests made while a run is in progress are coalesced into one more run after it. A failed
 * run keeps the outbox and is retried with exponential backoff. The library snapshot is merged
 * on the first automatic run, whenever new likes/playlists were pushed, and every
 * [snapshotInterval]; the other automatic runs only push and pull actions.
 */
class SyncManager(
    private val gateway: SyncGateway,
    private val reconciler: SyncLibraryReconciler,
    private val downloadQueue: DownloadQueue,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Sync talks to a per-account server: nothing runs while this is false. */
    private val isSignedIn: () -> Boolean = { true },
    /** Number of outbox actions not yet pushed (SyncActionDao.getUnsyncedCount). */
    pendingChanges: Flow<Int> = flowOf(0),
    private val pollInterval: Duration = 45.seconds,
    private val pushDebounce: Duration = 1500.milliseconds,
    private val snapshotInterval: Duration = 10.minutes,
    private val retryBase: Duration = 5.seconds,
    private val retryMax: Duration = 5.minutes,
) {
    /** Outbox actions waiting to be pushed. */
    val pending: StateFlow<Int> = pendingChanges.stateIn(scope, SharingStarted.Eagerly, 0)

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

    /** False while signed out: [sync] and [fetch] then do nothing. */
    fun canSync(): Boolean = isSignedIn()

    private val running = AtomicBoolean(false)
    @Volatile private var current: Job? = null

    /** An automatic run was asked for and hasn't started yet. */
    private val requested = AtomicBoolean(false)
    /** Set while onSignedIn waits for its turn: no automatic run may go first. */
    @Volatile private var signInPending = false
    private val started = AtomicBoolean(false)
    @Volatile private var lastMergeAt = 0L
    @Volatile private var lastRunAt = 0L
    @Volatile private var failures = 0
    @Volatile private var retryJob: Job? = null

    /**
     * Starts automatic sync (idempotent): pushes outbox changes [pushDebounce] after they are
     * recorded and polls the server now and every [pollInterval]. Nothing runs while signed out.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            pending.debounce(pushDebounce).filter { it > 0 }.collect { requestSync() }
        }
        scope.launch {
            while (true) {
                requestSync()
                delay(pollInterval)
            }
        }
    }

    /**
     * Asks for an automatic push + pull. Runs now when idle; while a run is in progress one more
     * run is scheduled after it (any number of requests coalesce into that one run).
     */
    fun requestSync() {
        requested.set(true)
        drain()
    }

    /** The window came back to the front: pull unless a run finished moments ago. */
    fun onAppFocused() {
        if (System.currentTimeMillis() - lastRunAt >= FOCUS_MIN_GAP_MS) requestSync()
    }

    private fun drain() {
        if (!requested.get() || signInPending) return
        if (!isSignedIn()) {
            requested.set(false)
            return
        }
        launchRun {
            requested.set(false)
            val now = System.currentTimeMillis()
            run(push = true, mergeSnapshot = now - lastMergeAt >= snapshotInterval.inWholeMilliseconds)
        }
    }

    /** Push, pull and queue missing downloads. Returns the run's job, or null if one is already running. */
    fun sync(): Job? = launchRun { run(push = true) }

    /** Pull only (plus queueing missing downloads). Null if a run is already in progress. */
    fun fetch(): Job? = launchRun { run(push = false) }

    /**
     * The first sync after signing in. What it does depends on whose library is on this device:
     *  - same account as last time: a normal sync;
     *  - another account: the old outbox and cursor are dropped and the account's library is
     *    merged in from scratch; the previous account's library is not uploaded;
     *  - the first account ever here: as above, then this device's own library is queued as
     *    actions and pushed, so it joins the account.
     * Waits for a run already in progress (it is cancelled on sign-out anyway).
     */
    fun onSignedIn(kind: SignInKind): Job {
        signInPending = true
        return scope.launch {
            try {
                while (true) {
                    current?.join()
                    val job = signedInRun(kind)
                    if (job != null) {
                        job.join()
                        break
                    }
                    if (!isSignedIn()) break
                    delay(50)
                }
            } finally {
                signInPending = false
                drain()
            }
        }
    }

    private fun signedInRun(kind: SignInKind): Job? =
        launchRun {
            if (kind != SignInKind.SAME_ACCOUNT) {
                gateway.resetForAccount()
                _status.value = SyncStatus.Merging(0, 0)
                val merged = gateway.mergeSnapshot { done, total -> _status.value = SyncStatus.Merging(done, total) }
                lastMergeAt = System.currentTimeMillis()
                _status.value = SyncStatus.Pulling
                val pulled = gateway.pullActions { done, total -> _status.value = SyncStatus.Applying(done, total) }
                if (kind == SignInKind.FIRST_ON_DEVICE) {
                    gateway.recordLocalLibraryMissing()
                    val done = run(push = true)
                    done.copy(pulled = done.pulled + pulled, merged = done.merged + merged)
                } else {
                    val missing = reconciler.missingLikedSongs()
                    val queued = if (missing.isNotEmpty() && downloadQueue.enqueueSync(missing) != null) missing.size else 0
                    SyncStatus.Done(0, pulled, queued, System.currentTimeMillis(), merged = merged)
                }
            } else run(push = true)
        }

    /** Stops a run in progress and any pending retry: the session it was using has ended. */
    fun onSignedOut() {
        requested.set(false)
        retryJob?.cancel()
        failures = 0
        current?.cancel()
        _status.value = SyncStatus.Idle
    }

    private fun launchRun(block: suspend () -> SyncStatus.Done): Job? {
        if (!isSignedIn()) return null
        if (!running.compareAndSet(false, true)) return null
        return scope.launch {
            try {
                val result = try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SessionExpiredException) {
                    // SessionManager has already moved to signed-out; the sign-in screen says why.
                    _status.value = SyncStatus.Idle
                    return@launch
                } catch (e: Exception) {
                    failed(e)
                }
                if (result is SyncStatus.Done) failures = 0
                lastRunAt = System.currentTimeMillis()
                _status.value = result
                _results.tryEmit(result)
            } catch (e: CancellationException) {
                _status.value = SyncStatus.Idle
                throw e
            } finally {
                running.set(false)
                drain()
            }
        }.also { current = it }
    }

    /** Builds the Failed status and schedules the retry (exponential backoff up to [retryMax]). */
    private fun failed(e: Exception): SyncStatus.Failed {
        val now = System.currentTimeMillis()
        failures++
        val factor = 1L shl (failures - 1).coerceAtMost(16)
        val wait = (retryBase.inWholeMilliseconds * factor).coerceAtMost(retryMax.inWholeMilliseconds)
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(wait)
            requestSync()
        }
        val offline = e is IOException && e !is ApiException
        val message = if (offline) "Can't reach the server" else e.message ?: e.javaClass.simpleName
        System.err.println("SyncManager: run failed (${e.message}); retrying in ${wait / 1000}s")
        return SyncStatus.Failed(message, now, offline = offline, retryAt = now + wait)
    }

    /**
     * New likes and playlists are pushed first: the server may keep its own id for them (a song
     * url it already knows, a playlist name the account already has). The snapshot merge then
     * adopts those ids locally, so the rest of the outbox (playlist entries, removals) is sent
     * with ids the server knows.
     */
    private suspend fun run(push: Boolean, mergeSnapshot: Boolean = true): SyncStatus.Done {
        var pushed = if (push) {
            _status.value = SyncStatus.Pushing(0, 0)
            gateway.pushCreates { done, total -> _status.value = SyncStatus.Pushing(done, total) }
        } else 0

        var snapshotError: String? = null
        val merged = if (!mergeSnapshot && pushed == 0) 0 else try {
            _status.value = SyncStatus.Merging(0, 0)
            gateway.mergeSnapshot { done, total -> _status.value = SyncStatus.Merging(done, total) }
                .also { lastMergeAt = System.currentTimeMillis() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionExpiredException) {
            throw e
        } catch (e: Exception) {
            snapshotError = e.message ?: e.javaClass.simpleName
            System.err.println("SyncManager: $snapshotError")
            0
        }

        if (push) {
            pushed += gateway.pushActions { done, total -> _status.value = SyncStatus.Pushing(done, total) }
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
        /** A focus change within this long after a run doesn't trigger another. */
        private const val FOCUS_MIN_GAP_MS = 10_000L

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
