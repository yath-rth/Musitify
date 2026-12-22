package com.yatharth.musitify.network

import android.util.Log
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionListener
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.auth.SignInKind
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.repository.ActionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data class Running(val step: String) : SyncStatus
    data class Done(val pushed: Int, val pulled: Int) : SyncStatus
    data class Failed(val message: String) : SyncStatus
}

/**
 * Runs sync, one pass at a time, in the app's scope (it outlives screens).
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
@Singleton
class LibrarySync @Inject constructor(
    private val sessionManager: SessionManager,
    private val syncController: SyncController,
    private val actionController: ActionController,
    private val actionRepository: ActionRepository,
) : SessionListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    @Volatile private var current: Job? = null

    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Each finished pass (Done or Failed), once, for toasts. Not replayed to new screens. */
    private val _results = MutableSharedFlow<SyncStatus>(extraBufferCapacity = 4)
    val results: SharedFlow<SyncStatus> = _results.asSharedFlow()

    init {
        sessionManager.listener = this
    }

    private val signedIn get() = sessionManager.state.value is AuthState.SignedIn

    /** Starts a normal sync unless one is already running. Does nothing when signed out. */
    fun sync() {
        if (!signedIn || current?.isActive == true) return
        launchExclusive { regularPass() }
    }

    override fun onSignedIn(kind: SignInKind) {
        launchExclusive { firstPass(kind) }
    }

    override fun onSignedOut() {
        current?.cancel()
        _status.value = SyncStatus.Idle
    }

    private fun launchExclusive(block: suspend () -> SyncStatus) {
        current = scope.launch {
            mutex.withLock {
                val result = try {
                    block()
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
                if (result !is SyncStatus.Idle) _results.tryEmit(result)
            }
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
        step("Uploading changes")
        val created = actionController.pushActions(types = CREATES)
        if (created > 0) syncController.adoptServerIds(syncController.fetchSnapshot())
        val rest = actionController.pushActions()

        step("Fetching changes")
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
        val CREATES = setOf(ActionType.SONG_LIKED, ActionType.PLAYLIST_CREATED)
    }
}
