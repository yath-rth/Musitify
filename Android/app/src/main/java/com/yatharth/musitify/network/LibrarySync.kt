package com.yatharth.musitify.network

import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionListener
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.auth.SignInKind
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.service.SyncDownloadTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data class Running(val step: String) : SyncStatus
    data class Done(val pushed: Int, val pulled: Int) : SyncStatus
    data class Failed(val message: String) : SyncStatus
}

/** What the UI shows about sync; derived from the pass status, connectivity and the outbox. */
sealed interface SyncIndicator {
    data object SignedOut : SyncIndicator
    data object Synced : SyncIndicator
    data class Syncing(val step: String) : SyncIndicator
    data class Offline(val pending: Int) : SyncIndicator
    data class Retrying(val message: String, val pending: Int) : SyncIndicator
}

/**
 * Runs sync, one pass at a time, in the app's scope (it outlives screens). Sync isn't
 * user-driven: a pass is requested whenever a local change lands in the outbox (after a
 * short debounce), on sign-in, when the app comes to the foreground, every
 * [POLL_INTERVAL_MS] while it stays there (there's no server push), when the network comes
 * back, and after a failure (with backoff).
 * Requests made while a pass runs are coalesced into one more pass afterwards.
 *
 * A normal pass:
 *  1. push likes and new playlists,
 *  2. fetch the snapshot and adopt the server's ids for them (see SyncController),
 *  3. push everything else, now pointing at the right ids,
 *  4. pull other devices' actions, and adopt ids again if they added songs or playlists.
 *
 * The snapshot is only imported (songs downloaded) when a device joins an account, because
 * the server currently returns unliked songs and deleted playlists in it too; replaying the
 * action history from 0 right after the import removes those again.
 */
@OptIn(FlowPreview::class)
@Singleton
class LibrarySync @Inject constructor(
    private val sessionManager: SessionManager,
    private val syncController: SyncController,
    private val actionController: ActionController,
    private val actionRepository: ActionRepository,
    private val networkMonitor: NetworkMonitor,
    private val syncDownloads: SyncDownloadTracker,
) : SessionListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Conflated: any number of requests during a pass become exactly one pass after it. */
    private val requests = Channel<Unit>(Channel.CONFLATED)

    /** Set by sign-in; the next pass is a first pass. Kept until one succeeds. */
    private val pendingFirstPass = AtomicReference<SignInKind?>(null)

    @Volatile private var current: Job? = null
    @Volatile private var retryJob: Job? = null
    @Volatile private var failures = 0
    @Volatile private var started = false

    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Local changes not on the server yet. */
    val pendingChanges: StateFlow<Int> =
        actionRepository.pendingCount.stateIn(scope, SharingStarted.Eagerly, 0)

    val online: StateFlow<Boolean> get() = networkMonitor.online

    /** One passive status for the UI ("Synced", "Offline · 3 pending", ...). */
    val indicator: StateFlow<SyncIndicator> = combine(
        sessionManager.state, _status, networkMonitor.online, pendingChanges
    ) { auth, status, online, pending ->
        when {
            auth !is AuthState.SignedIn -> SyncIndicator.SignedOut
            status is SyncStatus.Running -> SyncIndicator.Syncing(status.step)
            !online -> SyncIndicator.Offline(pending)
            status is SyncStatus.Failed -> SyncIndicator.Retrying(status.message, pending)
            pending > 0 -> SyncIndicator.Syncing("Sending ${pending} change${if (pending == 1) "" else "s"}")
            status is SyncStatus.Idle -> SyncIndicator.Syncing("Connecting")
            else -> SyncIndicator.Synced
        }
    }.stateIn(scope, SharingStarted.Eagerly, SyncIndicator.SignedOut)

    init {
        sessionManager.listener = this
    }

    private val signedIn get() = sessionManager.state.value is AuthState.SignedIn

    @Volatile private var pollJob: Job? = null

    /** Foreground: pull now and keep polling; background: stop polling (pushes still go out). */
    private val foregroundObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            requestSync()
            pollJob?.cancel()
            pollJob = scope.launch {
                while (true) {
                    delay(POLL_INTERVAL_MS)
                    requestSync()
                }
            }
        }

        override fun onStop(owner: LifecycleOwner) {
            pollJob?.cancel()
            pollJob = null
        }
    }

    /**
     * Starts listening for changes, connectivity and the app's foreground state.
     * Call once, on the main thread, from Application.onCreate.
     */
    fun start() {
        if (started) return
        started = true
        networkMonitor.start()

        scope.launch {
            for (request in requests) runNextPass()
        }
        // Push local changes shortly after they're made (debounced so a burst goes as one).
        scope.launch {
            actionRepository.pendingCount
                .filter { it > 0 }
                .debounce(PUSH_DEBOUNCE_MS)
                .collect { requestSync() }
        }
        // Back online: whatever queued up while offline goes out now.
        scope.launch {
            networkMonitor.online
                .drop(1)
                .filter { it }
                .collect {
                    failures = 0
                    requestSync()
                }
        }
        // Its first onStart also covers app start.
        ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundObserver)
    }

    /** Asks for a pass. Cheap and safe to call often; does nothing when signed out. */
    fun requestSync() {
        if (signedIn) requests.trySend(Unit)
    }

    override fun onSignedIn(kind: SignInKind) {
        failures = 0
        pendingFirstPass.set(kind)
        requestSync()
    }

    override fun onSignedOut() {
        pendingFirstPass.set(null)
        retryJob?.cancel()
        current?.cancel()
        syncDownloads.clear()
        failures = 0
        _status.value = SyncStatus.Idle
    }

    /** Runs on the single worker coroutine, so passes never overlap. */
    private suspend fun runNextPass() {
        if (!signedIn) return
        if (!networkMonitor.online.value) return // the reconnect trigger brings us back
        retryJob?.cancel()
        val kind = pendingFirstPass.getAndSet(null)
        val job = scope.launch {
            val result = try {
                if (kind != null) firstPass(kind) else regularPass()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SessionExpiredException) {
                SyncStatus.Idle // SessionManager already moved to signed-out
            } catch (e: IOException) {
                Log.w(TAG, "Sync failed: ${e.message}")
                SyncStatus.Failed(friendly(e))
            } catch (e: Exception) {
                Log.e(TAG, "Sync crashed", e)
                SyncStatus.Failed("Sync failed: ${e.message}")
            }
            _status.value = result
            when (result) {
                is SyncStatus.Failed -> {
                    if (kind != null) pendingFirstPass.compareAndSet(null, kind)
                    scheduleRetry()
                }
                is SyncStatus.Done -> failures = 0
                else -> {}
            }
        }
        current = job
        job.join()
    }

    private fun scheduleRetry() {
        failures++
        val delayMs = (RETRY_BASE_MS shl (failures - 1).coerceAtMost(6)).coerceAtMost(RETRY_MAX_MS)
        Log.d(TAG, "Retrying sync in ${delayMs / 1000}s")
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            requestSync()
        }
    }

    /** The first sync after signing in; what it does depends on whose library is on the device. */
    private suspend fun firstPass(kind: SignInKind): SyncStatus {
        if (kind == SignInKind.SAME_ACCOUNT) return regularPass()

        // Either the old queue belongs to another account, or (first account here) it's
        // offline history we replace by diffing the library itself. Start from the top.
        actionRepository.resetForNewAccount()

        step("Fetching your library")
        val snapshot = syncController.fetchSnapshot()
        syncController.adoptServerIds(snapshot)
        step("Downloading your library")
        syncController.importSnapshot(snapshot) { done, total ->
            _status.value = SyncStatus.Running("Downloading songs $done/$total")
        }
        step("Catching up")
        val pulled = actionController.pullActions(fromCursor = 0L)

        if (kind == SignInKind.FIRST_ON_DEVICE) {
            // This device's own songs and playlists join the account.
            syncController.recordLocalLibraryMissingFrom(snapshot)
            val done = regularPass()
            return if (done is SyncStatus.Done) done.copy(pulled = done.pulled + pulled.size) else done
        }
        // A different account: its library is now on the device; the old one isn't uploaded.
        return SyncStatus.Done(pushed = 0, pulled = pulled.size)
    }

    private suspend fun regularPass(): SyncStatus {
        // Only say so when there's something to send; quiet passes leave the status alone.
        if (actionRepository.getUnsyncedActions().isNotEmpty()) step("Uploading changes")
        val created = actionController.pushActions(types = CREATES)
        if (created > 0) syncController.adoptServerIds(syncController.fetchSnapshot())
        val rest = actionController.pushActions()

        val pulled = actionController.pullActions()
        if (pulled.any { it.type in CREATES }) {
            syncController.adoptServerIds(syncController.fetchSnapshot())
        }
        return SyncStatus.Done(pushed = created + rest, pulled = pulled.size)
    }

    private fun step(label: String) {
        _status.value = SyncStatus.Running(label)
    }

    private fun friendly(e: IOException): String = when {
        e is ApiException && e.code in 500..599 -> "The server had a problem. Try again later."
        e is ApiException && e.code == 413 -> "Too much to upload at once."
        e is ApiException -> e.message ?: "Sync failed"
        else -> "Can't reach the server. Check the address and your connection."
    }

    private companion object {
        const val TAG = "LibrarySync"
        const val PUSH_DEBOUNCE_MS = 1_500L
        const val RETRY_BASE_MS = 5_000L
        const val RETRY_MAX_MS = 5 * 60_000L
        const val POLL_INTERVAL_MS = 45_000L
        val CREATES = setOf(ActionType.SONG_LIKED, ActionType.PLAYLIST_CREATED)
    }
}
