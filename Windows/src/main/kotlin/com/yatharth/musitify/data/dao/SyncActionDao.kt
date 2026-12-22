package com.yatharth.musitify.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy.Companion.IGNORE
import androidx.room.Query
import com.yatharth.musitify.data.entity.SyncAction
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncActionDao {

    @Query("SELECT * FROM Actions WHERE isSynced = 0 ORDER BY localId ASC")
    suspend fun getUnsynced(): List<SyncAction>

    @Query("SELECT * FROM Actions ORDER BY localId ASC")
    suspend fun getAll(): List<SyncAction>

    @Query("SELECT * FROM Actions WHERE actionUuid = :actionUuid")
    suspend fun getByActionUuid(actionUuid: String): SyncAction?

    @Query("SELECT * FROM Actions WHERE actionUuid in (:actionUuids)")
    suspend fun getByActionUuids(actionUuids: List<String>): List<SyncAction?>

    @Insert(onConflict = IGNORE)
    suspend fun insert(action: SyncAction): Long

    @Insert(onConflict = IGNORE)
    suspend fun insertAll(actions: List<SyncAction>)

    @Query("UPDATE Actions SET isSynced = 1 WHERE actionUuid IN (:actionUuids)")
    suspend fun markSynced(actionUuids: List<String>)

    @Query("DELETE FROM Actions WHERE isSynced = 1")
    suspend fun pruneSynced()

    // ---- Desktop additions (sync fixes) ----
    // markSynced above is wired up on desktop (Android's ActionRepository call is commented out).

    @Query("SELECT COUNT(*) FROM Actions WHERE isSynced = 0")
    fun getUnsyncedCount(): Flow<Int>

    /** Of the given action uuids, returns the ones that already exist locally (used to drop echoed actions on pull). */
    @Query("SELECT actionUuid FROM Actions WHERE actionUuid in (:actionUuids)")
    suspend fun getExistingActionUuids(actionUuids: List<String>): List<String>

    /**
     * Every action whose type is one of [types] (enum names, e.g. "SONG_LIKED"), oldest first by
     * `createdAt` (ties: insertion order). Used to replay the log (latest action wins).
     */
    @Query("SELECT * FROM Actions WHERE type IN (:types) ORDER BY createdAt ASC, localId ASC")
    suspend fun getByTypesOrdered(types: List<String>): List<SyncAction>

    /** Unsynced actions in the order they happened (push order). */
    @Query("SELECT * FROM Actions WHERE isSynced = 0 ORDER BY createdAt ASC, localId ASC")
    suspend fun getUnsyncedByCreatedAt(): List<SyncAction>

    // ---- Accounts ----

    /** Forgets the whole outbox and history (account switch). */
    @Query("DELETE FROM Actions")
    suspend fun deleteAll()

    /** Points queued actions at the server's id for a song (see AccountLibrary.adoptServerIds). */
    @Query("UPDATE Actions SET songUuid = :newUuid WHERE songUuid = :oldUuid AND isSynced = 0")
    suspend fun remapSongUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE Actions SET playlistUuid = :newUuid WHERE playlistUuid = :oldUuid AND isSynced = 0")
    suspend fun remapPlaylistUuid(oldUuid: String, newUuid: String)
}
