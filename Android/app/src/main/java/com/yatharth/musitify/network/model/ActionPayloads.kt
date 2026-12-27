package com.yatharth.musitify.network.model

import com.yatharth.musitify.data.entity.ActionType
import com.yatharth.musitify.data.entity.SyncAction
import kotlinx.serialization.Serializable

/** The server ignores deviceId now (the token says which device), but still accepts it. */
@Serializable
data class PushActionsPayload(
    val deviceId: String,
    val actions: List<PushAction>
)

/** One action as POST /actions expects it (camelCase, payload as a JSON string). */
@Serializable
data class PushAction(
    val actionUuid: String,
    val type: ActionType,
    val songUuid: String? = null,
    val playlistUuid: String? = null,
    val payload: String? = null,
    val createdAt: Long,
)

fun SyncAction.toPushAction() = PushAction(
    actionUuid = actionUuid,
    type = type,
    songUuid = songUuid,
    playlistUuid = playlistUuid,
    payload = payload,
    createdAt = createdAt,
)

@Serializable
data class FetchActionsPayload(
    val actions: List<NAction> = emptyList()
)
