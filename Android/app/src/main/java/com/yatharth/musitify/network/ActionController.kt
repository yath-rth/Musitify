package com.yatharth.musitify.network

import android.util.Log
import com.yatharth.musitify.auth.DeviceIdentity
import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.SyncAction
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.network.model.FetchActionsPayload
import com.yatharth.musitify.network.model.PushActionsPayload
import com.yatharth.musitify.network.model.toPushAction
import com.yatharth.musitify.service.RemoteChangesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pushes the local outbox to POST /actions and pulls other devices' actions from
 * GET /actions. Both throw [ApiException] (or [SessionExpiredException]) on failure so the
 * caller can stop the sync; nothing is marked synced unless the server stored it.
 */
@Singleton
class ActionController @Inject constructor(
    private val actionRepository: ActionRepository,
    private val remoteChangesManager: RemoteChangesManager,
    private val deviceIdentity: DeviceIdentity,
    private val client: OkHttpClient,
    private val serverConfig: ServerConfig
) {
    private val TAG = "ActionController"

    /**
     * Pushes queued actions, optionally only those of [types]. Returns how many the server stored.
     */
    suspend fun pushActions(types: Set<ActionType>? = null): Int {
        val pending = actionRepository.getUnsyncedActions()
            .filter { types == null || it.type in types }
        if (pending.isEmpty()) return 0

        // The server rejects a whole batch over a type it doesn't know; renames aren't synced yet.
        val (sendable, unsupported) = pending.partition { it.type !in UNSUPPORTED_BY_SERVER }
        if (unsupported.isNotEmpty()) {
            Log.d(TAG, "Not syncing ${unsupported.size} rename action(s); the server has no such type")
            actionRepository.markSynced(unsupported.map { it.actionUuid })
        }

        var stored = 0
        for (chunk in sendable.chunked(PUSH_BATCH_SIZE)) {
            stored += pushChunk(chunk)
        }
        return stored
    }

    /**
     * A batch is stored all-or-nothing. If the server refuses it (404 = an actionUuid it already
     * has, 400 = an action it can't read), retry one by one so a single bad action can't block
     * the queue forever; such an action is dropped.
     */
    private suspend fun pushChunk(chunk: List<SyncAction>): Int {
        try {
            post(chunk)
            actionRepository.markSynced(chunk.map { it.actionUuid })
            return chunk.size
        } catch (e: ApiException) {
            if (e.code != 404 && e.code != 400) throw e
            if (chunk.size == 1) {
                Log.w(TAG, "Dropping action ${chunk[0].type} ${chunk[0].actionUuid}: ${e.message}")
                actionRepository.markSynced(listOf(chunk[0].actionUuid))
                return 0
            }
        }
        return chunk.sumOf { pushChunk(listOf(it)) }
    }

    private suspend fun post(actions: List<SyncAction>) {
        val body = NetworkJson.encodeToString(
            PushActionsPayload(
                deviceId = deviceIdentity.deviceId(),
                actions = actions.map { it.toPushAction() }
            )
        )
        val request = Request.Builder()
            .url(serverConfig.endpoint("actions"))
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw response.toApiException("Push")
            }
        }
    }

    /**
     * Pulls every action after the saved cursor (or after [fromCursor]) and applies the ones
     * this device hasn't seen. The server returns this device's own actions too; those are
     * skipped by actionUuid. Returns the actions that were applied.
     */
    suspend fun pullActions(fromCursor: Long? = null): List<SyncAction> {
        val cursor = fromCursor ?: actionRepository.getLastCursor()
        val url = serverConfig.endpoint("actions").newBuilder()
            .addQueryParameter("lastFetchedActionId", cursor.toString())
            .build()
        val request = Request.Builder().url(url).get().build()

        val payload = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw response.toApiException("Pull")
                NetworkJson.decodeFromString<FetchActionsPayload>(response.body.string())
            }
        }

        val remote = payload.actions
        // Sorted by createdAt on the server, so the next cursor is the largest id, not the last.
        val nextCursor = remote.maxOfOrNull { it.localId }

        val newActions = actionRepository.insertRemoteActions(
            remote.sortedBy { it.createdAt }.map { it.toSyncAction() }
        )
        if (newActions.isNotEmpty()) {
            Log.d(TAG, "Applying ${newActions.size} remote action(s)")
            remoteChangesManager.apply(newActions)
        }
        remoteChangesManager.generateMissingCovers()

        if (nextCursor != null && nextCursor > cursor) actionRepository.setCursor(nextCursor)
        return newActions
    }

    companion object {
        const val PUSH_BATCH_SIZE = 50
        val UNSUPPORTED_BY_SERVER = setOf(ActionType.SONG_RENAMED, ActionType.PLAYLIST_RENAMED)
    }
}
