package com.yatharth.musitify.network

import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.SyncAction
import com.yatharth.musitify.data.repository.ActionRepository
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.data.repository.SyncGateway
import com.yatharth.musitify.network.model.FetchActionsPayload
import com.yatharth.musitify.network.model.LibrarySnapshot
import com.yatharth.musitify.network.model.NAction
import com.yatharth.musitify.network.model.PushActionsPayload
import com.yatharth.musitify.service.RemoteChangesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Port of Android `network.ActionController` (action-log sync). Wire format is identical:
 *  - `POST {base}/actions` with `{"deviceId", "actions":[SyncAction...]}` (default Json, so
 *    defaults such as `isSynced=false` and null uuids are omitted, `payload` is a JSON string);
 *  - `GET {base}/actions?lastFetchedActionId=N` → `{"actions":[NAction...]}`.
 *
 * Desktop fixes:
 *  - base URL comes from setting `server_url` (default `http://localhost:8080`);
 *  - the outbox is pushed in [pushBatchSize] chunks (oldest `createdAt` first) and each chunk is
 *    marked synced right after its 2xx: the server rejects a whole batch that contains any
 *    already-seen `actionUuid`, so a failure later on never re-sends accepted actions. Nothing to
 *    push → no request;
 *  - the pull cursor (max server `localId` received) is persisted in `sync_cursor` and sent;
 *  - echoes are skipped: actions whose `actionUuid` already exists locally, and actions that carry
 *    this device's id; new remote actions are stored (isSynced = true) so they are applied once;
 *  - responses are decoded with `ignoreUnknownKeys = true`;
 *  - a literal `"null"` song/playlist uuid is never sent (the field is omitted instead);
 *  - failures are thrown as [IOException] instead of only being logged.
 */
class ActionController(
    private val settingsRepository: SettingsRepository,
    private val actionRepository: ActionRepository,
    private val remoteChangesManager: RemoteChangesManager,
    private val client: OkHttpClient = OkHttpClient(),
    private val pushBatchSize: Int = PUSH_BATCH_SIZE,
) : SyncGateway {

    private val tag = "ActionController"

    override suspend fun pushActions(onProgress: (done: Int, total: Int) -> Unit): Int {
        // Snapshot actions are stored as synced; this is a second guard so they never reach the server.
        val unsyncedActions = actionRepository.getUnsyncedActionsInOrder().filterNot { isSnapshotUuid(it.actionUuid) }
        if (unsyncedActions.isEmpty()) return 0
        val deviceId = SyncConfig.deviceId(settingsRepository)
        val url = SyncConfig.endpoint(settingsRepository, ACTIONS_PATH)
        val total = unsyncedActions.size
        var pushed = 0
        onProgress(0, total)

        for (chunk in unsyncedActions.chunked(pushBatchSize.coerceAtLeast(1))) {
            val actionPayload = PushActionsPayload(
                deviceId = deviceId,
                actions = chunk.map { it.withoutNullUuids() }
            )
            val request = Request.Builder()
                .url(url)
                .post(SyncConfig.encodeJson.encodeToString(actionPayload).toRequestBody(SyncConfig.JSON))
                .build()

            withContext(Dispatchers.IO) {
                try {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw IOException("Sync failed: ${response.code} ${response.body.string()}")
                        }
                        println("$tag: Server response: ${response.body.string()}")
                    }
                } catch (e: IOException) {
                    val base = if (e.message?.startsWith("Sync failed") == true) e.message!!
                    else "Sync failed: ${e.message ?: e.javaClass.simpleName}"
                    val msg = if (pushed > 0) "$base (pushed $pushed of $total)" else base
                    throw if (msg == e.message) e else IOException(msg, e)
                }
            }

            actionRepository.markSynced(chunk.map { it.actionUuid })
            pushed += chunk.size
            onProgress(pushed, total)
        }
        return pushed
    }

    override suspend fun pullActions(onApplyProgress: (done: Int, total: Int) -> Unit): Int {
        val lastFetchedId = actionRepository.getLastCursor()
        val url = SyncConfig.endpoint(settingsRepository, ACTIONS_PATH).newBuilder()
            .addQueryParameter("lastFetchedActionId", lastFetchedId.toString())
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val body = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Fetch failed: ${response.code} ${response.body.string()}")
                    }
                    response.body.string()
                }
            } catch (e: IOException) {
                throw if (e.message?.startsWith("Fetch failed") == true) e
                else IOException("Fetch failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
        }

        val payload = try {
            SyncConfig.decodeJson.decodeFromString<FetchActionsPayload>(body)
        } catch (e: SerializationException) {
            throw IOException("Fetch failed: bad response (${e.message})", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("Fetch failed: bad response (${e.message})", e)
        }

        val nActions = payload.actions
        val deviceId = settingsRepository.getSettingByName(SyncConfig.DEVICE_ID_KEY)?.value

        val newActions = mutableListOf<SyncAction>()
        val seen = HashSet<String>()
        for (nAction in nActions) {
            if (deviceId != null && nAction.originDeviceId() == deviceId) continue
            val uuid = nAction.uuid
            if (uuid.isNotBlank()) {
                if (!seen.add(uuid) || actionRepository.hasAction(uuid)) continue
            }
            newActions += nAction.toSyncAction()
        }

        // Stored as synced so later pulls (or a lost cursor) never apply them twice.
        actionRepository.insertRemoteActions(newActions.filter { it.actionUuid.isNotBlank() })
        if (newActions.isNotEmpty()) {
            remoteChangesManager.apply(newActions, onApplyProgress)
        }
        remoteChangesManager.generateMissingCovers()

        val maxId = nActions.maxOfOrNull { it.localId }
        if (maxId != null && maxId.toLong() > lastFetchedId) {
            actionRepository.setCursor(maxId.toLong())
        }
        return newActions.size
    }

    /**
     * `GET {base}/sync`, merged as synthesised REMOTE actions (see [snapshotActions]) so the normal
     * pipeline (RemoteChangesManager, SyncLibraryReconciler, SYNC download job, playlist replay)
     * handles the songs / playlists that never went through `/actions` (e.g. an Android
     * `POST /sync/bootstrap`). Deterministic `snapshot:` uuids make re-merging a no-op; they are
     * stored as synced and never pushed. Soft-deleted rows are hidden by latest-wins: snapshot
     * actions carry the rows' original timestamps, the real unlike / delete / remove is newer.
     */
    override suspend fun mergeSnapshot(onProgress: (done: Int, total: Int) -> Unit): Int {
        val url = SyncConfig.endpoint(settingsRepository, SYNC_PATH)
        val request = Request.Builder().url(url).get().build()
        val body = withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Library snapshot failed: ${response.code} ${response.body.string().take(200)}")
                    }
                    response.body.string()
                }
            } catch (e: IOException) {
                throw if (e.message?.startsWith("Library snapshot failed") == true) e
                else IOException("Library snapshot failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
        }
        val snapshot = try {
            SyncConfig.decodeJson.decodeFromString<LibrarySnapshot>(body)
        } catch (e: SerializationException) {
            throw IOException("Library snapshot failed: bad response (${e.message})", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("Library snapshot failed: bad response (${e.message})", e)
        }

        val newActions = snapshotActions(snapshot)
            .chunked(INSERT_CHUNK)
            .flatMap { actionRepository.insertRemoteActions(it) }
        onProgress(0, newActions.size)
        if (newActions.isNotEmpty()) remoteChangesManager.apply(newActions, onProgress)
        return newActions.size
    }

    private fun SyncAction.withoutNullUuids(): SyncAction = copy(
        songUuid = songUuid.takeUnless { it == "null" },
        playlistUuid = playlistUuid.takeUnless { it == "null" }
    )

    /** The device the action came from: the action field, else a `deviceId`/`device_id` payload key. */
    private fun NAction.originDeviceId(): String? = deviceId ?: payload?.let { raw ->
        runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            (obj["deviceId"] ?: obj["device_id"])?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    companion object {
        private const val ACTIONS_PATH = "actions"
        private const val SYNC_PATH = "sync"
        private const val INSERT_CHUNK = 500

        /** Small batches: one already-seen actionUuid makes the server reject the whole batch. */
        private const val PUSH_BATCH_SIZE = 50

        /** Prefix of the actionUuids synthesised from `GET /sync`; such actions are never pushed. */
        const val SNAPSHOT_PREFIX = "snapshot:"

        fun isSnapshotUuid(actionUuid: String): Boolean = actionUuid.startsWith(SNAPSHOT_PREFIX)

        /**
         * The snapshot as REMOTE actions (isSynced = true), likes first, then playlists, then
         * entries; each with the row's own timestamp (0 when missing) and a deterministic uuid:
         *  - `snapshot:like:<songId>` SONG_LIKED {url, title, artist, downloaded_at};
         *  - `snapshot:playlist:<id>` PLAYLIST_CREATED {name, created_at};
         *  - `snapshot:add:<playlistId>:<songId>` SONG_ADDED_TO_PLAYLIST {position, added_on}
         *    (+ the song's `url` when the snapshot has it, so a local song with another uuid
         *    still matches).
         * Rows without an id (or a song without a url, a playlist without a name) are skipped.
         */
        fun snapshotActions(snapshot: LibrarySnapshot): List<SyncAction> {
            val songs = snapshot.likedSongs.orEmpty()
                .filter { !it.id.isNullOrBlank() && !it.url.isNullOrBlank() }
                .distinctBy { it.id }
            val urlById = songs.associate { it.id!! to it.url!!.trim() }
            val likes = songs.map { s ->
                SyncAction(
                    actionUuid = "${SNAPSHOT_PREFIX}like:${s.id}",
                    type = ActionType.SONG_LIKED,
                    songUuid = s.id,
                    payload = buildJsonObject {
                        put("url", s.url!!.trim())
                        put("title", s.title.orEmpty())
                        put("artist", s.artist.orEmpty())
                        put("downloaded_at", s.downloaded_at ?: 0L)
                    }.toString(),
                    createdAt = s.downloaded_at ?: 0L,
                    isSynced = true,
                )
            }
            val playlists = snapshot.playlists.orEmpty()
                .filter { !it.id.isNullOrBlank() && !it.name.isNullOrBlank() }
                .distinctBy { it.id }
                .map { p ->
                    SyncAction(
                        actionUuid = "${SNAPSHOT_PREFIX}playlist:${p.id}",
                        type = ActionType.PLAYLIST_CREATED,
                        playlistUuid = p.id,
                        payload = buildJsonObject {
                            put("name", p.name!!)
                            put("created_at", p.created_on ?: 0L)
                        }.toString(),
                        createdAt = p.created_on ?: 0L,
                        isSynced = true,
                    )
                }
            val entries = snapshot.playlist_songs.orEmpty()
                .filter { !it.playlist_id.isNullOrBlank() && !it.song_id.isNullOrBlank() }
                .distinctBy { it.playlist_id to it.song_id }
                .sortedWith(compareBy({ it.playlist_id }, { it.position ?: Int.MAX_VALUE }))
                .map { e ->
                    SyncAction(
                        actionUuid = "${SNAPSHOT_PREFIX}add:${e.playlist_id}:${e.song_id}",
                        type = ActionType.SONG_ADDED_TO_PLAYLIST,
                        songUuid = e.song_id,
                        playlistUuid = e.playlist_id,
                        payload = buildJsonObject {
                            e.position?.let { put("position", it) }
                            put("added_on", e.added_on ?: 0L)
                            urlById[e.song_id]?.let { put("url", it) }
                        }.toString(),
                        createdAt = e.added_on ?: 0L,
                        isSynced = true,
                    )
                }
            return likes + playlists + entries
        }
    }
}
