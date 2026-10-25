package com.yatharth.musitify.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.util.UUID

enum class ActionType {
    SONG_LIKED,
    SONG_UNLIKED,
    SONG_RENAMED,
    PLAYLIST_CREATED,
    PLAYLIST_DELETED,
    PLAYLIST_RENAMED,
    SONG_ADDED_TO_PLAYLIST,
    SONG_REMOVED_FROM_PLAYLIST,
    PLAYLIST_SONG_REORDERED
}

@Entity(
    tableName = "Actions",
    indices = [
        Index(value = ["actionUuid"], unique = true),
        Index(value = ["isSynced"])
    ]
)
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SyncAction(
    @PrimaryKey(autoGenerate = true) val localId: Int = 0,
    val actionUuid: String = UUID.randomUUID().toString(),
    val type: ActionType,
    val songUuid: String? = null,
    val playlistUuid: String? = null,
    val payload: String? = null,
    /**
     * Always encoded: the default is re-evaluated at encode time, so an action pushed in the same
     * millisecond it was created would otherwise be sent without `createdAt` (the server's
     * conflict clock).
     */
    @EncodeDefault val createdAt: Long = System.currentTimeMillis(),
    val isSynced: Boolean = false
)
